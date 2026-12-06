#pragma once
#include <cstdint>
#include <filesystem>
#include <string>

struct Config {
    std::string ip;
    std::uint16_t port;
    std::string certificate, private_key, accounts_db;
    std::string log_level;
    unsigned max_connections;
};

Config load_config(const std::filesystem::path& path);
