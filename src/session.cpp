#include "session.hpp"
#include "server.hpp"
#include "log.hpp"
#include <openssl/crypto.h>
#include <algorithm>

using namespace std::chrono_literals;
using json = nlohmann::json;

namespace {
std::string field(const json& doc, const char* key) {
    auto it = doc.find(key);
    return it != doc.end() && it->is_string() ? it->get<std::string>() : "";
}
bool valid_user(const std::string& user) {
    return !user.empty() && user.size() <= 32 && std::all_of(user.begin(),user.end(),[](char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    });
}
bool valid_password(const std::string& password) { return password.size() >= 12 && password.size() <= 128; }
bool valid_group_name(const std::string& name) {
    return !name.empty() && name.size() <= 64
        && name.find('\n') == std::string::npos && name.find('\r') == std::string::npos;
}
std::string social_status(SocialResult result) {
    switch (result) {
        case SocialResult::ok: return "ok";
        case SocialResult::invalid: return "invalid_request";
        case SocialResult::not_found: return "not_found";
        case SocialResult::exists: return "already_exists";
        case SocialResult::unavailable: return "unavailable";
    }
    return "unavailable";
}
}

Session::Session(Server& server, asio::ip::tcp::socket socket, asio::ssl::context& tls, std::uint64_t id)
    : server_(server), stream_(std::move(socket), tls), timer_(stream_.get_executor()), id_(id) {
    asio::error_code ec;
    auto endpoint = stream_.lowest_layer().remote_endpoint(ec);
    peer_ = ec ? "unknown" : endpoint.address().to_string();
}

void Session::deadline(std::chrono::seconds duration) {
    timer_.expires_after(duration);
    timer_.async_wait([self = shared_from_this()](asio::error_code ec) {
        if (!ec) self->close("timeout");
    });
}

void Session::start() {
    deadline(10s);
    stream_.async_handshake(asio::ssl::stream_base::server, [self = shared_from_this()](asio::error_code ec) {
        if (ec) {
            record(Level::warn, "tls_handshake_failed", { {"conn",self->id_}, {"peer",self->peer_},
                                                            {"reason",ec.message()} });
            self->close("tls_handshake_failed");
            return;
        }
        record(Level::info, "connected", {{"conn",self->id_},{"peer",self->peer_}});
        self->read();
    });
}

void Session::close(const char* reason) {
    if (closed_) return;
    closed_ = true;
    timer_.cancel();
    asio::error_code ignored;
    stream_.lowest_layer().close(ignored);
    server_.remove(id_, user_);
    record(Level::info, "disconnected", {{"conn",id_},{"peer",peer_},{"reason",reason}});
}

void Session::read() {
    if (closed_) return;
    deadline(user_.empty() ? 30s : 300s);
    asio::async_read_until(stream_, asio::dynamic_buffer(input_, 8192), '\n',
        [self = shared_from_this()](asio::error_code ec, std::size_t bytes) {
            if (ec) {
                self->close(ec == asio::error::not_found ? "frame_too_large" : "read_ended");
                return;
            }
            if (self->closed_) return;
            const auto doc = json::parse(self->input_.begin(), self->input_.begin() + bytes, nullptr, false);
            self->input_.erase(0, bytes);
            if (!doc.is_object()) {
                self->reply("invalid_request");
                return;
            }
            self->request(doc);
        });
}

void Session::reply(const char* status) {
    reply(std::string(status));
}

void Session::reply(const std::string& status) {
    enqueue({{"status",status}});
    read();
}

void Session::reply(const Json& response) {
    enqueue(response);
    read();
}

void Session::request(const json& doc) {
    auto op = field(doc, "op");
    if (op == "register" || op == "login") {
        if (!user_.empty()) { reply("already_authenticated"); return; }
        auto user = field(doc,"user");
        auto password = field(doc,"password");
        if (!valid_user(user) || !valid_password(password)) {
            reply("invalid_request");
            return;
        }
        auto action = op == "register" ? AccountAction::register_user : AccountAction::login;
        server_.auth(shared_from_this(), action, std::move(user), std::move(password));
        return; // Resume reading after authentication completes, preserving request order.
    }
    if (op != "send" && op != "ping" && op != "change_password"
        && op != "friend_add" && op != "friend_remove" && op != "friends"
        && op != "friend_request" && op != "friend_requests"
        && op != "friend_accept" && op != "friend_reject"
        && op != "friend_status"
        && op != "typing"
        && op != "message_read"
        && op != "group_create" && op != "group_add" && op != "group_remove"
        && op != "group_send"
        && op != "groups" && op != "history") { reply("invalid_request"); return; }
    auto supplied = field(doc, "token");
    if (user_.empty() || supplied.size() != token_.size()
        || CRYPTO_memcmp(supplied.data(), token_.data(), token_.size()) != 0) {
        record(Level::warn, "authorization_denied", {{"conn",id_}});
        reply("unauthorized");
        return;
    }
    if (op == "ping") { reply("ok"); return; }
    if (op == "typing") {
        auto to = field(doc, "to");
        if (!valid_user(to) || to == user_) { reply("invalid_request"); return; }
        const bool active = doc.value("active", true);
        for (const auto& recipient : server_.lookup_all(to))
            recipient->enqueue(Json{{"event", "typing"}, {"from", user_}, {"active", active}});
        reply("ok");
        return;
    }
    if (op == "message_read") {
        auto to = field(doc, "to");
        if (!valid_user(to) || to == user_) { reply("invalid_request"); return; }
        for (const auto& recipient : server_.lookup_all(to))
            recipient->enqueue(Json{{"event", "message_read"}, {"from", user_}});
        reply("ok");
        return;
    }
    try {
        if (op == "friend_add" || op == "friend_remove") {
            auto other = field(doc, "user");
            if (!valid_user(other)) { reply("invalid_request"); return; }
            auto result = op == "friend_add" ? server_.add_friend(user_, other)
                                              : server_.remove_friend(user_, other);
            reply(social_status(result));
            return;
        }
        if (op == "friend_request" || op == "friend_accept" || op == "friend_reject") {
            auto other = field(doc, "user");
            if (!valid_user(other)) { reply("invalid_request"); return; }
            SocialResult result = op == "friend_request"
                ? server_.request_friend(user_, other)
                : (op == "friend_accept" ? server_.accept_friend_request(user_, other)
                                          : server_.reject_friend_request(user_, other));
            reply(social_status(result));
            if (op == "friend_request" && result == SocialResult::ok) {
                for (const auto& recipient : server_.lookup_all(other))
                    recipient->enqueue(Json{{"event", "friend_request"}, {"from", user_}});
            }
            return;
        }
        if (op == "friend_requests") {
            reply(Json{{"status", "ok"}, {"requests", server_.friend_requests(user_)}});
            return;
        }
        if (op == "friends") {
            reply(Json{{"status", "ok"}, {"friends", server_.friends(user_)}});
            return;
        }
        if (op == "friend_status") {
            Json statuses = Json::array();
            for (const auto& friend_name : server_.friends(user_))
                statuses.push_back(Json{{"user", friend_name},
                                        {"online", server_.lookup(friend_name) != nullptr}});
            reply(Json{{"status", "ok"}, {"friends", statuses}});
            return;
        }
        if (op == "group_create") {
            auto name = field(doc, "name");
            if (!valid_group_name(name)) { reply("invalid_request"); return; }
            std::int64_t group_id = 0;
            auto result = server_.create_group(user_, name, group_id);
            if (result == SocialResult::ok)
                reply(Json{{"status", "ok"}, {"group_id", group_id}});
            else reply(social_status(result));
            return;
        }
        if (op == "group_add" || op == "group_remove") {
            auto member = field(doc, "user");
            auto id = doc.value("group_id", static_cast<std::int64_t>(0));
            if (!valid_user(member) || id <= 0) { reply("invalid_request"); return; }
            auto result = op == "group_add" ? server_.add_group_member(id, user_, member)
                                             : server_.remove_group_member(id, user_, member);
            reply(social_status(result));
            return;
        }
        if (op == "groups") {
            reply(Json{{"status", "ok"}, {"groups", server_.groups(user_)}});
            return;
        }
        if (op == "history") {
            auto group_id = doc.value("group_id", static_cast<std::int64_t>(0));
            auto peer = field(doc, "peer");
            if ((group_id > 0 && !peer.empty()) || (group_id <= 0 && !valid_user(peer))) {
                reply("invalid_request");
                return;
            }
            if (group_id > 0) {
                auto members = server_.group_members(group_id);
                if (std::find(members.begin(), members.end(), user_) == members.end()) {
                    reply("not_found");
                    return;
                }
            }
            Json messages = Json::array();
            for (const auto& message : server_.chat_history(user_, peer, group_id))
                messages.push_back(Json{{"id", message.id}, {"from", message.sender},
                                        {"text", message.text}, {"time", message.created_at}});
            reply(Json{{"status", "ok"}, {"messages", messages}});
            return;
        }
        if (op == "group_send") {
            auto id = doc.value("group_id", static_cast<std::int64_t>(0));
            auto text = field(doc, "text");
            if (id <= 0 || text.empty() || text.size() > 4096) {
                reply("invalid_request");
                return;
            }
            auto members = server_.group_members(id);
            if (std::find(members.begin(), members.end(), user_) == members.end()) {
                reply("not_found");
                return;
            }
            auto message_id = server_.store_chat_message(user_, "", id, text);
            unsigned delivered = 0;
            unsigned stored = 0;
            for (const auto& member : members) {
                if (member == user_) continue;
                auto recipients = server_.lookup_all(member);
                bool sent = false;
                for (const auto& recipient : recipients) {
                    if (recipient->enqueue({{"event", "group_message"}, {"id", message_id},
                                            {"group_id", id}, {"from", user_}, {"text", text}})) {
                        ++delivered;
                        sent = true;
                    }
                }
                if (!sent) {
                    server_.store_message(member, user_, id, text);
                    ++stored;
                }
            }
            record(Level::debug, "group_message_queued", {{"conn", id_},
                                                            {"group_id", id},
                                                            {"delivered", delivered}, {"stored", stored}});
            reply(Json{{"status", delivered + stored == 0 ? "offline" : "queued"},
                       {"message_id", message_id}});
            return;
        }
    } catch (const std::exception& e) {
        record(Level::error, "social_store_error", {{"conn", id_}, {"reason", e.what()}});
        reply("unavailable");
        return;
    }
    if (op == "change_password") {
        auto current = field(doc, "current_password");
        auto replacement = field(doc, "new_password");
        if (!valid_password(current) || !valid_password(replacement) || current == replacement) {
            reply("invalid_request");
            return;
        }
        server_.auth(shared_from_this(), AccountAction::change_password, user_,
                     std::move(current), std::move(replacement));
        return;
    }
    auto to = field(doc, "to");
    auto text = field(doc, "text");
    if (!valid_user(to) || text.empty() || text.size() > 4096) { reply("invalid_request"); return; }
    std::int64_t message_id = 0;
    auto reply_queued = [&] {
        reply(Json{{"status", "queued"}, {"message_id", message_id}});
    };
    try {
        message_id = server_.store_chat_message(user_, to, 0, text);
    } catch (const std::exception& e) {
        record(Level::error, "chat_history_error", {{"conn", id_}, {"reason", e.what()}});
        reply("unavailable");
        return;
    }
    auto recipients = server_.lookup_all(to);
    if (recipients.empty()) {
        try {
            server_.store_message(to, user_, 0, text);
            record(Level::debug, "message_stored", {{"conn", id_}});
            reply_queued();
        } catch (const std::exception& e) {
            record(Level::error, "message_store_error", {{"conn", id_}, {"reason", e.what()}});
            reply("unavailable");
        }
        return;
    }
    unsigned delivered = 0;
    for (const auto& recipient : recipients) {
        if (recipient->enqueue({{"event", "message"}, {"id", message_id},
                                {"from", user_}, {"text", text}})) ++delivered;
    }
    if (delivered == 0) {
        try {
            server_.store_message(to, user_, 0, text);
            reply_queued();
        } catch (const std::exception& e) {
            record(Level::error, "message_store_error", {{"conn", id_}, {"reason", e.what()}});
            reply("unavailable");
        }
        return;
    }
    record(Level::debug, "message_queued", {{"conn", id_}, {"recipient_connections", delivered}});
    reply_queued();
}

void Session::auth_result(AccountAction action, const std::string& user, const std::string& result) {
    if (closed_) return;
    if (action == AccountAction::change_password) {
        record(result == "ok" ? Level::info : Level::warn, "change_password", {{"conn",id_},{"result",result}});
        reply(result);
        return;
    }
    const bool registering = action == AccountAction::register_user;
    std::string status = result;
    if (!registering && status == "ok") {
        auto token = create_token();
        if (server_.mark_online(user, id_)) {
            user_ = user;
            token_ = std::move(token);
        } else status = "already_online";
    }
    record(status == "ok" ? Level::info : Level::warn, registering ? "register" : "login",
           {{"conn",id_},{"result",status}});
    if (!token_.empty()) {
        enqueue({{"status","ok"},{"token",token_}});
        try {
            server_.deliver_pending(shared_from_this(), user_);
        } catch (const std::exception& e) {
            record(Level::error, "pending_delivery_error", {{"conn", id_}, {"reason", e.what()}});
        }
        read();
    } else reply(status);
}

bool Session::enqueue(const json& event) {
    if (closed_) return false;
    auto line = event.dump() + "\n";
    if (queued_bytes_ + line.size() > 65536) {
        close("slow_consumer");
        return false;
    }
    queued_bytes_ += line.size();
    output_.push_back(std::move(line));
    if (output_.size() == 1) write();
    return true;
}

void Session::write() {
    asio::async_write(stream_, asio::buffer(output_.front()),
        [self = shared_from_this()](asio::error_code ec, std::size_t) {
            if (ec) { self->close("write_failed"); return; }
            self->queued_bytes_ -= self->output_.front().size();
            self->output_.pop_front();
            if (!self->closed_ && !self->output_.empty()) self->write();
        });
}
