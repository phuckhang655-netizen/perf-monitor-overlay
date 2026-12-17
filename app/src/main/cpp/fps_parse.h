// Pure parsing / FPS math helpers for perf_daemon (no Android deps, unit-testable on a host).
#pragma once

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstdint>
#include <string>
#include <vector>

namespace fpsparse {

inline std::string trim(const std::string& s) {
    size_t start = s.find_first_not_of(" \t\r\n");
    if (start == std::string::npos) return "";
    size_t end = s.find_last_not_of(" \t\r\n");
    return s.substr(start, end - start + 1);
}

// `dumpsys SurfaceFlinger --list` prints either
//   "Name#123"                                   (Android <= 13/14)
//   "RequestedLayerState{Name#123 parentId=5 ...}" (newer builds)
// `--latency <layer>` needs the layer name INCLUDING the "#<id>" suffix, so keep it.
inline std::string extract_layer_exact(const std::string& raw) {
    std::string t = trim(raw);
    const std::string prefix = "RequestedLayerState{";
    if (t.rfind(prefix, 0) == 0) {
        t = t.substr(prefix.size());
        if (!t.empty() && t.back() == '}') t.pop_back();
    }
    for (size_t pos = t.find('#'); pos != std::string::npos; pos = t.find('#', pos + 1)) {
        size_t j = pos + 1;
        while (j < t.size() && std::isdigit(static_cast<unsigned char>(t[j]))) j++;
        if (j > pos + 1 && (j == t.size() || t[j] == ' ')) {
            return trim(t.substr(0, j));
        }
    }
    size_t cut = t.find(" parentId=");
    if (cut != std::string::npos) t = t.substr(0, cut);
    return trim(t);
}

inline std::string strip_layer_id(const std::string& name) {
    size_t pos = name.rfind('#');
    if (pos == std::string::npos || pos == 0) return name;
    for (size_t i = pos + 1; i < name.size(); i++) {
        if (!std::isdigit(static_cast<unsigned char>(name[i]))) return name;
    }
    return name.substr(0, pos);
}

inline std::string shell_quote(const std::string& s) {
    std::string out = "'";
    for (char c : s) {
        if (c == '\'') out += "'\\''";
        else out += c;
    }
    out += "'";
    return out;
}

struct FpsResult {
    double fps = -1.0;      // -1: no data, 0: layer idle (no fresh frames), >0: real FPS
    int frames = 0;         // frames inside the measurement window
    long long last_ts = 0;  // newest valid present timestamp (ns)
};

// Parses `dumpsys SurfaceFlinger --latency <layer>`:
//   line 1: refresh period (ns)
//   then rows "desiredPresent actualPresent frameReady" (ns, CLOCK_MONOTONIC).
// Rows for frames not presented yet hold INT64_MAX and must be ignored.
inline std::vector<long long> parse_latency(const std::string& out) {
    std::vector<long long> ts;
    size_t i = 0;
    bool header = true;
    while (i <= out.size()) {
        size_t e = out.find('\n', i);
        if (e == std::string::npos) e = out.size();
        std::string line = trim(out.substr(i, e - i));
        i = e + 1;
        if (line.empty()) continue;
        if (header) { header = false; continue; }
        long long a = 0, b = 0, c = 0;
        if (std::sscanf(line.c_str(), "%lld %lld %lld", &a, &b, &c) != 3) continue;
        const long long kPending = INT64_MAX;
        long long t = 0;
        if (b > 0 && b != kPending) t = b;        // actual present time
        else if (c > 0 && c != kPending) t = c;   // frame-ready fallback
        if (t > 0) ts.push_back(t);
    }
    std::sort(ts.begin(), ts.end());
    ts.erase(std::unique(ts.begin(), ts.end()), ts.end());
    return ts;
}

inline FpsResult compute_fps(const std::vector<long long>& ts, long long now_ns) {
    FpsResult r;
    if (ts.empty()) return r;
    // Drop bogus future stamps (defensive).
    size_t n_all = ts.size();
    while (n_all > 0 && ts[n_all - 1] > now_ns + 1000000000LL) n_all--;
    if (n_all == 0) return r;

    r.last_ts = ts[n_all - 1];
    if (now_ns - r.last_ts > 1500000000LL) {   // nothing presented for >1.5s -> idle
        r.fps = 0.0;
        return r;
    }

    const long long kWindowNs = 1000000000LL;
    size_t first = n_all - 1;
    while (first > 0 && r.last_ts - ts[first - 1] <= kWindowNs) first--;
    int n = static_cast<int>(n_all - first);
    r.frames = n;

    double fps = -1.0;
    if (n >= 3) {
        long long span = r.last_ts - ts[first];
        if (span > 0) fps = (n - 1) * 1e9 / static_cast<double>(span);
    } else if (n_all >= 2) {
        long long d = ts[n_all - 1] - ts[n_all - 2];
        if (d > 0) fps = 1e9 / static_cast<double>(d);
    }
    if (fps > 480.0) fps = 480.0;
    r.fps = fps;
    return r;
}

} // namespace fpsparse
