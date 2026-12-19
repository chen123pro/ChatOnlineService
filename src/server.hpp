#pragma once
#include "accounts.hpp"
#include "config.hpp"
#include <asio.hpp>
#include <asio/ssl.hpp>
#include <chrono>
#include <cstdint>
#include <memory>
#include <unordered_map>
#include <unordered_set>
#include <vector>

class Session;
class Server {
public:
    Server(asio::io_context& io, Config config);
    void start();
    void stop();
    void remove(std::uint64_t id, const std::string& user);
    bool mark_online(const std::string& user, std::uint64_t id);
    std::shared_ptr<Session> lookup(const std::string& user);
    std::vector<std::shared_ptr<Session>> lookup_all(const std::string& user);
    void auth(std::shared_ptr<Session> session, AccountAction action, std::string user,
              std::string password, std::string replacement = {});
    SocialResult add_friend(const std::string& user, const std::string& other);
    SocialResult request_friend(const std::string& user, const std::string& other);
    std::vector<std::string> friend_requests(const std::string& user);
    SocialResult accept_friend_request(const std::string& user, const std::string& requester);
    SocialResult reject_friend_request(const std::string& user, const std::string& requester);
    SocialResult remove_friend(const std::string& user, const std::string& other);
    std::vector<std::string> friends(const std::string& user);
    SocialResult create_group(const std::string& owner, const std::string& name, std::int64_t& id);
    SocialResult add_group_member(std::int64_t id, const std::string& owner, const std::string& member);
    SocialResult remove_group_member(std::int64_t id, const std::string& owner, const std::string& member);
    std::vector<std::string> groups(const std::string& user);
    std::vector<GroupBoundary> room_boundaries(const std::string& user);
    std::vector<std::string> group_members(std::int64_t id);
    GroupInfo group_info(std::int64_t id, const std::string& user, const std::string& after);
    SocialResult rename_group(std::int64_t id, const std::string& owner, const std::string& name);
    SendResult send_chat(Session& source, const std::string& sender, const std::string& recipient,
                         std::int64_t group_id, const std::string& text, const std::string& client_msg_id,
                         const std::string& asset_id);
    AssetWrite upload(const std::string& user,const std::string& id,const std::string& name,
                      std::int64_t size,std::int64_t offset,const std::string& bytes);
    AssetRead download(const std::string& user,std::int64_t message_id,std::int64_t offset);
    std::vector<ChatMessage> chat_history(const std::string& user, const std::string& peer,
                                          std::int64_t group_id, unsigned limit, std::int64_t before);
    std::vector<ChatMessage> sync(const std::string& user, std::int64_t after, unsigned limit);
    Receipt receipt(const std::string& user, const std::string& peer);
    std::vector<ReceiptSnapshot> receipts(const std::string& user, const std::string& after);
    bool update_receipt(const std::string& user, const std::string& peer, std::int64_t id, bool read);
    std::int64_t retract(const std::string& user, std::int64_t id);
    void deliver_pending(std::shared_ptr<Session> session, const std::string& user);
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
    std::unordered_map<std::string, std::unordered_set<std::uint64_t>> online_;
    std::unordered_map<std::string, unsigned> attempts_;
    std::unordered_map<std::string, AuthWork> account_work_;
    std::chrono::steady_clock::time_point window_end_{};
    std::uint64_t next_id_ = 0;
    unsigned auth_jobs_ = 0;
    asio::thread_pool workers_{2}; // Joined before any state used by the jobs is destroyed.
};
