#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>
#include <unistd.h>

namespace {

constexpr const char* kPidFile = "/data/local/tmp/perf_monitor.pid";
constexpr const char* kStateFile = "/data/local/tmp/perf_fps.txt";
std::atomic<bool> g_running{true};

void on_signal(int) {
    g_running.store(false);
}

std::string run_cmd(const std::string& cmd) {
    std::string result;
    FILE* pipe = popen(cmd.c_str(), "r");
    if (!pipe) return result;
    char buf[512];
    while (fgets(buf, sizeof(buf), pipe) != nullptr) {
        result += buf;
    }
    pclose(pipe);
    return result;
}

std::string trim(const std::string& s) {
    size_t start = s.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return "";
    size_t end = s.find_last_not_of(" \t\r\n");
    return s.substr(start, end - start + 1);
}

std::string extract_clean_layer(const std::string& raw) {
    std::string t = trim(raw);
    const std::string prefix = "RequestedLayerState{";
    if (t.rfind(prefix, 0) == 0 && !t.empty() && t.back() == '}') {
        t = t.substr(prefix.size(), t.size() - prefix.size() - 1);
    }
    size_t hash_pos = t.rfind('#');
    if (hash_pos != std::string::npos && hash_pos > 0) {
        t = t.substr(0, hash_pos);
    }
    return trim(t);
}

std::string find_foreground_pkg() {
    std::string out = run_cmd("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'");
    std::istringstream iss(out);
    std::string line;
    std::string last_pkg;
    while (std::getline(iss, line)) {
        size_t slash = line.find('/');
        if (slash == std::string::npos) continue;
        size_t start = line.rfind(' ', slash);
        std::string token = (start == std::string::npos)
            ? line.substr(0, slash)
            : line.substr(start + 1, slash - start - 1);
        if (token.find('.') != std::string::npos &&
            token.find("perfmonitor") == std::string::npos &&
            token != "com.android.systemui") {
            last_pkg = token;
        }
    }
    return last_pkg;
}

std::string resolve_layer(const std::string& pkg) {
    std::string list_out = run_cmd("dumpsys SurfaceFlinger --list");
    std::istringstream iss(list_out);
    std::string raw_line;
    std::vector<std::string> layers;
    while (std::getline(iss, raw_line)) {
        std::string name = extract_clean_layer(raw_line);
        if (name.empty()) continue;
        if (name.find("ActivityRecordInputSink") != std::string::npos ||
            name.find("transition-leash") != std::string::npos ||
            name.find("animation-leash") != std::string::npos ||
            name.find("StatusBar") != std::string::npos ||
            name.find("NavigationBar") != std::string::npos ||
            name.find("InputMethod") != std::string::npos ||
            name.find("perfmonitor") != std::string::npos) {
            continue;
        }
        layers.push_back(name);
    }

    for (auto it = layers.rbegin(); it != layers.rend(); ++it) {
        if (!pkg.empty() && it->find(pkg) != std::string::npos &&
            (it->find("SurfaceView") != std::string::npos || it->find("BLAST") != std::string::npos)) {
            return *it;
        }
    }
    for (auto it = layers.rbegin(); it != layers.rend(); ++it) {
        if (!pkg.empty() && it->find(pkg) != std::string::npos) {
            return *it;
        }
    }
    for (auto it = layers.rbegin(); it != layers.rend(); ++it) {
        if (it->find('/') != std::string::npos) {
            return *it;
        }
    }
    return "";
}

double compute_fps_from_latency(const std::string& lat_out) {
    std::istringstream iss(lat_out);
    std::string line;
    std::vector<long long> timestamps_ns;
    bool skipped_header = false;

    while (std::getline(iss, line)) {
        std::string t = trim(line);
        if (t.empty()) continue;
        if (!skipped_header) {
            skipped_header = true;
            continue;
        }
        std::istringstream lss(t);
        long long desired = 0, actual = 0, flip = 0;
        if (lss >> desired >> actual >> flip) {
            long long ts = (actual > 0) ? actual : desired;
            if (ts > 0) {
                timestamps_ns.push_back(ts);
            }
        }
    }

    if (timestamps_ns.size() < 2) return -1.0;

    size_t start_idx = (timestamps_ns.size() > 60) ? (timestamps_ns.size() - 60) : 0;
    long long span_ns = timestamps_ns.back() - timestamps_ns[start_idx];
    size_t intervals = (timestamps_ns.size() - 1) - start_idx;
    if (span_ns <= 0 || intervals == 0) return -1.0;

    return (static_cast<double>(intervals) * 1e9) / static_cast<double>(span_ns);
}

void write_state(const std::string& pkg, const std::string& layer, double fps) {
    long long now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()
    ).count();

    std::ofstream ofs(kStateFile, std::ios::trunc);
    if (!ofs.is_open()) return;
    ofs << "ts_ms=" << now_ms << "\n";
    ofs << "pkg=" << pkg << "\n";
    ofs << "layer=" << layer << "\n";
    ofs << "fps=" << fps << "\n";
}

void write_pid() {
    std::ofstream ofs(kPidFile, std::ios::trunc);
    if (ofs.is_open()) {
        ofs << getpid() << "\n";
    }
}

void stop_existing_daemon() {
    std::ifstream ifs(kPidFile);
    pid_t old_pid = 0;
    if (ifs >> old_pid && old_pid > 1) {
        kill(old_pid, SIGTERM);
        usleep(150000);
        if (kill(old_pid, 0) == 0) {
            kill(old_pid, SIGKILL);
        }
    }
    std::remove(kPidFile);
}

int run_daemon_loop(int period_ms) {
    if (period_ms < 250) period_ms = 250;

    pid_t pid = fork();
    if (pid < 0) return 1;
    if (pid > 0) {
        return 0;
    }

    setsid();
    std::signal(SIGTERM, on_signal);
    std::signal(SIGINT, on_signal);
    write_pid();

    std::string cached_pkg;
    std::string cached_layer;
    auto last_meta_refresh = std::chrono::steady_clock::now() - std::chrono::seconds(10);

    while (g_running.load()) {
        auto now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::milliseconds>(now - last_meta_refresh).count() >= 1200) {
            cached_pkg = find_foreground_pkg();
            cached_layer = resolve_layer(cached_pkg);
            last_meta_refresh = now;
        }

        double fps = -1.0;
        if (!cached_layer.empty()) {
            std::string cmd = "dumpsys SurfaceFlinger --latency \"" + cached_layer + "\"";
            fps = compute_fps_from_latency(run_cmd(cmd));
        }

        write_state(cached_pkg, cached_layer, fps);
        std::this_thread::sleep_for(std::chrono::milliseconds(period_ms));
    }

    std::remove(kPidFile);
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "Usage: perf_daemon <start [period_ms]|stop|status>\n");
        return 1;
    }

    std::string mode = argv[1];
    if (mode == "stop") {
        stop_existing_daemon();
        return 0;
    }
    if (mode == "status") {
        std::ifstream ifs(kPidFile);
        pid_t p = 0;
        if (ifs >> p && p > 1 && kill(p, 0) == 0) {
            std::printf("running pid=%d\n", p);
            return 0;
        }
        std::printf("stopped\n");
        return 1;
    }
    if (mode == "start") {
        int period_ms = (argc >= 3) ? std::atoi(argv[2]) : 500;
        stop_existing_daemon();
        return run_daemon_loop(period_ms);
    }

    std::fprintf(stderr, "Unknown mode: %s\n", mode.c_str());
    return 1;
}
