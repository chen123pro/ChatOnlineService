#pragma once
#include <nlohmann/json.hpp>
#include <string>

enum class Level { debug, info, warn, error };
void set_log_level(const std::string& name);
void record(Level level, const char* event, nlohmann::json fields = nlohmann::json::object());
