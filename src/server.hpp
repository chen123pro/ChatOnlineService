#pragma once
#include "accounts.hpp"
#include "config.hpp"
#include <asio.hpp>
#include <asio/ssl.hpp>
#include <chrono>
#include <memory>
#include <unordered_map>

class Session;
class Server {
public:
    Server(asio::io_context& io, Config config);
    void start();
    void stop();
    void remove(std::uint64_t id, const std::string& user);
    bool mark_online(const std::string& user, std::uint64_t id);
    std::shared_ptr<Session> lookup(const std::string& user);
    void auth(std::shared_ptr<Session> session, AccountAction action, std::string user,
              std::string password, std::string replacement = {});
private:
    struct AuthWork {
        unsigned jobs = 0;
        unsigned revision = 0;
        bool changing = false;
    };
    void accept();
    asio::io_context& io_;
    Config config_;
    asio::ssl::context tls_{asio::ssl::context::tls_server};
    asio::ip::tcp::acceptor acceptor_;
    asio::steady_timer retry_;
    std::unordered_map<std::uint64_t, std::shared_ptr<Session>> clients_;
    std::unordered_map<std::string, std::uint64_t> online_;
    std::unordered_map<std::string, unsigned> attempts_;
    std::unordered_map<std::string, AuthWork> account_work_;
    std::chrono::steady_clock::time_point window_end_{};
    std::uint64_t next_id_ = 0;
    unsigned auth_jobs_ = 0;
    asio::thread_pool workers_{2}; // Joined before any state used by the jobs is destroyed.
};
