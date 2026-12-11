#include "server.hpp"
#include "session.hpp"
#include "log.hpp"
#include <openssl/ssl.h>

using asio::ip::tcp;
using namespace std::chrono_literals;

Server::Server(asio::io_context& io, Config config)
    : io_(io), config_(std::move(config)), acceptor_(io), retry_(io) {
    tls_.set_options(asio::ssl::context::default_workarounds | asio::ssl::context::no_compression);
    if (SSL_CTX_set_min_proto_version(tls_.native_handle(), TLS1_2_VERSION) != 1)
        throw std::runtime_error("cannot set minimum TLS version");
    tls_.use_certificate_chain_file(config_.certificate);
    tls_.use_private_key_file(config_.private_key, asio::ssl::context::pem);
    if (SSL_CTX_check_private_key(tls_.native_handle()) != 1)
        throw std::runtime_error("TLS key and certificate do not match");
    initialize_accounts(config_.accounts_db);
    tcp::endpoint endpoint(asio::ip::make_address_v4(config_.ip), config_.port);
    acceptor_.open(endpoint.protocol());
    acceptor_.set_option(tcp::acceptor::reuse_address(true));
    acceptor_.bind(endpoint);
    acceptor_.listen();
}

void Server::start() {
    record(Level::info, "server_ready", {{"ip",config_.ip},{"port",config_.port},
                                        {"max_connections",config_.max_connections}});
    accept();
}

void Server::accept() {
    acceptor_.async_accept([this](asio::error_code ec, tcp::socket socket) {
        if (!acceptor_.is_open()) return;
        if (ec) {
            record(Level::error, "accept_failed", {{"reason",ec.message()}});
            retry_.expires_after(1s);
            retry_.async_wait([this](asio::error_code err) { if (!err) accept(); });
            return;
        }
        if (clients_.size() < config_.max_connections) {
            auto session = std::make_shared<Session>(*this, std::move(socket), tls_, ++next_id_);
            clients_.emplace(next_id_, session);
            session->start();
        } else {
            record(Level::warn, "connection_limit");
        }
        accept();
    });
}

void Server::stop() {
    if (!acceptor_.is_open()) return;
    record(Level::info, "server_stopping", {{"connections",clients_.size()}});
    acceptor_.close();
    retry_.cancel();
    while (!clients_.empty()) {
        auto client = clients_.begin()->second;
        client->close("server_shutdown");
    }
}

void Server::remove(std::uint64_t id, const std::string& user) {
    auto pos = online_.find(user);
    if (pos != online_.end()) {
        pos->second.erase(id);
        if (pos->second.empty()) online_.erase(pos);
    }
    clients_.erase(id);
}

bool Server::mark_online(const std::string& user, std::uint64_t id) {
    online_[user].insert(id);
    return true;
}

std::shared_ptr<Session> Server::lookup(const std::string& user) {
    auto it = online_.find(user);
    if (it == online_.end() || it->second.empty()) return nullptr;
    return clients_.at(*it->second.begin());
}

std::vector<std::shared_ptr<Session>> Server::lookup_all(const std::string& user) {
    std::vector<std::shared_ptr<Session>> result;
    auto it = online_.find(user);
    if (it == online_.end()) return result;
    for (auto id : it->second) {
        auto client = clients_.find(id);
        if (client != clients_.end()) result.push_back(client->second);
    }
    return result;
}

void Server::auth(std::shared_ptr<Session> session, AccountAction action, std::string user,
                  std::string password, std::string replacement) {
    auto now = std::chrono::steady_clock::now();
    if (now >= window_end_) {
        attempts_.clear();
        window_end_ = now + 1min;
    }
    auto it = attempts_.find(session->peer());
    if (it == attempts_.end() && attempts_.size() < 4096)
        it = attempts_.emplace(session->peer(), 0).first;
    if (it == attempts_.end() || it->second >= 30 || auth_jobs_ >= 8) {
        session->auth_result(action, user, "busy");
        return;
    }
    ++it->second;
    auto& work = account_work_[user];
    if (work.changing) {
        session->auth_result(action, user, "busy");
        return;
    }
    if (action == AccountAction::change_password) {
        // A login verified before a rotation must not complete after it with the old password.
        work.changing = true;
        ++work.revision;
    }
    ++work.jobs;
    ++auth_jobs_;
    // Connections may close while hashing. Only the event loop owns session and routing state.
    asio::post(workers_, [this, weak = std::weak_ptr<Session>(session), action, revision = work.revision,
                          user = std::move(user), password = std::move(password),
                          replacement = std::move(replacement)] {
        std::string result;
        try {
            auto outcome = action == AccountAction::change_password
                ? change_password(config_.accounts_db, user, password, replacement)
                : authenticate(config_.accounts_db, action == AccountAction::register_user, user, password);
            switch (outcome) {
                case AuthResult::ok: result = "ok"; break;
                case AuthResult::exists: result = "name_taken"; break;
                case AuthResult::invalid: result = "invalid_credentials"; break;
            }
        } catch (const std::exception& e) {
            record(Level::error, "account_store_error", {{"reason",e.what()}});
            result = "unavailable";
        }
        asio::post(io_, [this, weak, action, revision, user, result = std::move(result)]() mutable {
            --auth_jobs_;
            auto& work = account_work_.at(user);
            if (action == AccountAction::change_password) work.changing = false;
            if (action == AccountAction::login && revision != work.revision && result == "ok") result = "busy";
            if (--work.jobs == 0) account_work_.erase(user);
            if (auto client = weak.lock()) client->auth_result(action, user, result);
        });
    });
}

SocialResult Server::add_friend(const std::string& user, const std::string& other) {
    return ::add_friend(config_.accounts_db, user, other);
}

SocialResult Server::request_friend(const std::string& user, const std::string& other) {
    return ::request_friend(config_.accounts_db, user, other);
}

std::vector<std::string> Server::friend_requests(const std::string& user) {
    return ::list_friend_requests(config_.accounts_db, user);
}

SocialResult Server::accept_friend_request(const std::string& user, const std::string& requester) {
    return ::accept_friend_request(config_.accounts_db, user, requester);
}

SocialResult Server::reject_friend_request(const std::string& user, const std::string& requester) {
    return ::reject_friend_request(config_.accounts_db, user, requester);
}

SocialResult Server::remove_friend(const std::string& user, const std::string& other) {
    return ::remove_friend(config_.accounts_db, user, other);
}

std::vector<std::string> Server::friends(const std::string& user) {
    return ::list_friends(config_.accounts_db, user);
}

SocialResult Server::create_group(const std::string& owner, const std::string& name, std::int64_t& id) {
    return ::create_group(config_.accounts_db, owner, name, id);
}

SocialResult Server::add_group_member(std::int64_t id, const std::string& owner, const std::string& member) {
    return ::add_group_member(config_.accounts_db, id, owner, member);
}

SocialResult Server::remove_group_member(std::int64_t id, const std::string& owner, const std::string& member) {
    return ::remove_group_member(config_.accounts_db, id, owner, member);
}

std::vector<std::string> Server::groups(const std::string& user) {
    return ::list_groups(config_.accounts_db, user);
}

std::vector<std::string> Server::group_members(std::int64_t id) {
    return ::list_group_members(config_.accounts_db, id);
}

std::int64_t Server::store_chat_message(const std::string& sender, const std::string& recipient,
                                        std::int64_t group_id, const std::string& text) {
    return ::store_chat_message(config_.accounts_db, sender, recipient, group_id, text);
}

std::vector<ChatMessage> Server::chat_history(const std::string& user, const std::string& peer,
                                              std::int64_t group_id) {
    return ::list_chat_messages(config_.accounts_db, user, peer, group_id, 100);
}

void Server::store_message(const std::string& recipient, const std::string& sender,
                           std::int64_t group_id, const std::string& text) {
    ::store_pending_message(config_.accounts_db, recipient, sender, group_id, text);
}

void Server::deliver_pending(std::shared_ptr<Session> session, const std::string& user) {
    for (const auto& message : ::load_pending_messages(config_.accounts_db, user, 100)) {
        nlohmann::json event = message.group_id == 0
            ? nlohmann::json{{"event", "message"}, {"from", message.sender}, {"text", message.text}}
            : nlohmann::json{{"event", "group_message"}, {"group_id", message.group_id},
                             {"from", message.sender}, {"text", message.text}};
        if (!session->enqueue(event)) break;
        ::remove_pending_message(config_.accounts_db, message.id, user);
    }
}
