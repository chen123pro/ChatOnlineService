#pragma once
#include "accounts.hpp"
#include <asio.hpp>
#include <asio/ssl.hpp>
#include <nlohmann/json.hpp>
#include <deque>
#include <memory>

class Server;
class Session : public std::enable_shared_from_this<Session> {
public:
    Session(Server& server, asio::ip::tcp::socket socket, asio::ssl::context& tls, std::uint64_t id);
    void start();
    void close(const char* reason);
    void auth_result(AccountAction action, const std::string& user, const std::string& result);
    const std::string& peer() const { return peer_; }
private:
    friend class Server;
    using Json = nlohmann::json;
    void deadline(std::chrono::seconds duration);
    void read();
    void request(const Json& doc);
    void reply(const char* status);
    void reply(const std::string& status);
    void reply(const Json& response);
    bool enqueue(const Json& event);
    void write();
    Server& server_;
    asio::ssl::stream<asio::ip::tcp::socket> stream_;
    asio::steady_timer timer_;
    const std::uint64_t id_;
    std::string peer_, user_, token_, input_;
    std::deque<std::string> output_;
    std::size_t queued_bytes_ = 0;
    Json request_id_;
    bool echo_rid_ = false;
    bool reliable_send_ = false;
    bool history_page_ = false;
    bool account_sync_ = false;
    bool receipts_ = false;
    bool group_info_ = false;
    bool retractions_ = false;
    bool attachments_ = false;
    bool closed_ = false;
};
