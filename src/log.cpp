#include "log.hpp"

#include <chrono>
#include <cstdlib>
#include <ctime>
#include <iostream>
#include <mutex>

namespace {
const char* names[] = {"debug", "info", "warn", "error"};
const char* priorities[] = {"<7>", "<6>", "<4>", "<3>"};
Level threshold = Level::info; // Set once at startup, before worker threads.
std::mutex sink;
}

void set_log_level(const std::string& name) {
    for (int i = 0; i < 4; ++i)
        if (name == names[i]) { threshold = static_cast<Level>(i); return; }
    throw std::runtime_error("invalid log_level (use debug, info, warn or error)");
}

void record(Level level, const char* event, nlohmann::json fields) {
    if (level < threshold) return;
    const auto now = std::chrono::system_clock::now();
    const auto seconds = std::chrono::system_clock::to_time_t(now);
    std::tm utc{};
    gmtime_r(&seconds, &utc);
    char stamp[32];
    std::strftime(stamp, sizeof stamp, "%Y-%m-%dT%H:%M:%SZ", &utc);
    const int i = static_cast<int>(level);
    fields["ts"] = stamp;
    fields["level"] = names[i];
    fields["event"] = event;
    auto line = fields.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace);
    std::lock_guard<std::mutex> lock(sink);
    if (std::getenv("CHAT_JOURNAL_PREFIX")) std::cerr << priorities[i];
    std::cerr << line << '\n';
}
