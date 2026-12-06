#include "config.hpp"

#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <nlohmann/json.hpp>
#include <fstream>
#include <memory>
#include <set>

using nlohmann::json;

namespace {
unsigned number(const json& doc, const char* key, unsigned max) {
    if (!doc.contains(key) || !doc.at(key).is_number_unsigned())
        throw std::runtime_error(std::string("expected positive integer: ") + key);
    const auto n = doc.at(key).get<std::uint64_t>();
    if (n == 0 || n > max) throw std::runtime_error(std::string("out of range: ") + key);
    return static_cast<unsigned>(n);
}

bool assigned_address(const std::string& ip) {
    in_addr requested{};
    if (inet_pton(AF_INET, ip.c_str(), &requested) != 1) return false;
    const auto host = ntohl(requested.s_addr);
    if (host == 0 || (host >> 24) == 127 || (host >> 28) >= 14) return false;
    ifaddrs* list = nullptr;
    if (getifaddrs(&list) != 0) throw std::runtime_error("cannot enumerate local interfaces");
    std::unique_ptr<ifaddrs, decltype(&freeifaddrs)> owner(list, freeifaddrs);
    for (auto* it = list; it; it = it->ifa_next) {
        if (!it->ifa_addr || it->ifa_addr->sa_family != AF_INET || !(it->ifa_flags & IFF_UP)
            || (it->ifa_flags & IFF_LOOPBACK)) continue;
        if (reinterpret_cast<const sockaddr_in*>(it->ifa_addr)->sin_addr.s_addr == requested.s_addr)
            return true;
    }
    return false;
}
}

Config load_config(const std::filesystem::path& path) {
    std::ifstream file(path);
    if (!file) throw std::runtime_error("cannot open configuration file");
    const auto doc = json::parse(file, nullptr, false);
    if (!doc.is_object()) throw std::runtime_error("configuration must be a JSON object");
    const std::set<std::string> keys{"listen_ip","listen_port","tls_certificate","tls_private_key",
                                     "accounts_db","log_level","max_connections"};
    for (auto it = doc.begin(); it != doc.end(); ++it)
        if (!keys.count(it.key())) throw std::runtime_error("unknown configuration key");
    auto field = [&](const char* key) {
        if (!doc.contains(key) || !doc.at(key).is_string())
            throw std::runtime_error(std::string("expected string: ") + key);
        auto value = doc.at(key).get<std::string>();
        if (value.empty() || value.find('\0') != std::string::npos)
            throw std::runtime_error(std::string("invalid value: ") + key);
        return value;
    };
    auto resolve = [&](const char* key) { return (path.parent_path() / field(key)).string(); };
    auto ip = field("listen_ip");
    if (!assigned_address(ip)) throw std::runtime_error("listen_ip is not an active non-loopback local IPv4 address");
    return {ip, static_cast<std::uint16_t>(number(doc, "listen_port", 65535)),
            resolve("tls_certificate"), resolve("tls_private_key"), resolve("accounts_db"),
            field("log_level"), number(doc, "max_connections", 65535)};
}
