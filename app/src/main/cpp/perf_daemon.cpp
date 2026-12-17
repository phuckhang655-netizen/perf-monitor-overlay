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
#include <ctime>
#include <unistd.h>

#include "fps_parse.h"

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

using fpsparse::FpsResult;
using fpsparse::trim;

long long mono_now_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);   // same clock SurfaceFlinger uses for present times
    return static_cast<long long>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

std::string find_foreground_pkg() {
    auto pick = [](const std::string& out) {
        std::istringstream iss(out);
        std::string line, last_pkg;
        while (std::getline(iss, line)) {
            size_t slash = line.find('/');
            if (slash == std::string::npos) continue;
            size_t start = line.find_last_of(" {", slash);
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
    };
    std::string pkg = pick(run_cmd("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'"));
    if (pkg.empty()) {
        // Newer Android builds: ask the activity manager instead.
        pkg = pick(run_cmd("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'"));
    }
    return pkg;
}

bool is_ignored_layer(const std::string& name) {
    static const char* kIgnore[] = {
        "ActivityRecordInputSink", "transition-leash", "animation-leash", "StatusBar",
        "NavigationBar", "InputMethod", "perfmonitor", "WallpaperWindowToken",
        "Wallpaper", "Dim Layer", "ScreenDecor", "Bounds for", "Background for",
    };
    for (const char* k : kIgnore) {
        if (name.find(k) != std::string::npos) return true;
    }
    return false;
}

// All layers that belong to `pkg`, game surfaces (SurfaceView / BLAST) first.
std::vector<std::string> list_candidate_layers(const std::string& pkg) {
    std::istringstream iss(run_cmd("dumpsys SurfaceFlinger --list"));
    std::string raw_line;
    std::vector<std::string> surf, other;
    while (std::getline(iss, raw_line)) {
        std::string name = fpsparse::extract_layer_exact(raw_line);
        if (name.empty() || is_ignored_layer(name)) continue;
        if (pkg.empty() || name.find(pkg) == std::string::npos) continue;
        bool is_surface = name.find("SurfaceView") != std::string::npos ||
                          name.find("BLAST") != std::string::npos;
        (is_surface ? surf : other).push_back(name);
    }
    std::vector<std::string> out;
    for (auto it = surf.rbegin(); it != surf.rend(); ++it) out.push_back(*it);
    for (auto it = other.rbegin(); it != other.rend(); ++it) out.push_back(*it);
    if (out.size() > 6) out.resize(6);
    return out;
}

// Runs `--latency` for one layer; if the exact name (with #id) yields nothing, retries without the id.
FpsResult sample_layer(const std::string& layer) {
    auto run = [](const std::string& name) {
        std::string out = run_cmd("dumpsys SurfaceFlinger --latency " + fpsparse::shell_quote(name));
        return fpsparse::compute_fps(fpsparse::parse_latency(out), mono_now_ns());
    };
    FpsResult r = run(layer);
    if (r.fps < 0) {
        std::string bare = fpsparse::strip_layer_id(layer);
        if (bare != layer) {
            FpsResult r2 = run(bare);
            if (r2.fps >= 0) return r2;
        }
    }
    return r;
}

// Picks the layer that is actually presenting frames right now (highest fresh FPS).
std::string choose_layer(const std::vector<std::string>& cands, FpsResult* best_out) {
    std::string best;
    FpsResult best_r;
    for (const auto& c : cands) {
        FpsResult r = sample_layer(c);
        if (r.fps > best_r.fps || (best.empty() && r.fps >= 0)) {
            best = c;
            best_r = r;
        }
    }
    if (best_out) *best_out = best_r;
    return best;
}

void write_state(const std::string& pkg, const std::string& layer, const FpsResult& r,
                 int period_ms, const char* status) {
    long long now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()
    ).count();

    // Write to a temp file and rename so the app never reads a half-written state.
    std::string tmp = std::string(kStateFile) + ".tmp";
    {
        std::ofstream ofs(tmp, std::ios::trunc);
        if (!ofs.is_open()) return;
        ofs << "ts_ms=" << now_ms << "\n";
        ofs << "period_ms=" << period_ms << "\n";
        ofs << "pkg=" << pkg << "\n";
        ofs << "layer=" << layer << "\n";
        ofs << "frames=" << r.frames << "\n";
        ofs << "status=" << status << "\n";
        ofs << "fps=" << r.fps << "\n";
    }
    std::rename(tmp.c_str(), kStateFile);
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
    auto last_probe = last_meta_refresh;

    while (g_running.load()) {
        auto now = std::chrono::steady_clock::now();
        auto since_meta = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_meta_refresh).count();
        if (since_meta >= 1200) {
            std::string pkg = find_foreground_pkg();
            if (pkg != cached_pkg) {
                cached_pkg = pkg;
                cached_layer.clear();          // app switched -> re-resolve right away
            }
            last_meta_refresh = now;
        }

        FpsResult res;
        const char* status = "nolayer";

        if (!cached_layer.empty()) {
            res = sample_layer(cached_layer);
            status = res.fps > 0 ? "ok" : (res.fps == 0 ? "idle" : "nodata");
        }

        // Re-pick the layer when the cached one is missing/silent, or every 5s to follow
        // the window <-> SurfaceView switch that many games do.
        auto since_probe = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_probe).count();
        if (!cached_pkg.empty() && (cached_layer.empty() || res.fps <= 0 || since_probe >= 5000) &&
            since_probe >= 800) {
            FpsResult best;
            std::string layer = choose_layer(list_candidate_layers(cached_pkg), &best);
            last_probe = std::chrono::steady_clock::now();
            if (!layer.empty()) {
                cached_layer = layer;
                if (best.fps >= res.fps) {
                    res = best;
                    status = res.fps > 0 ? "ok" : (res.fps == 0 ? "idle" : "nodata");
                }
            }
        }

        write_state(cached_pkg, cached_layer, res, period_ms, status);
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
