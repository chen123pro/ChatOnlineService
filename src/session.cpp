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

void Session::reply(const std::string& status) {
    enqueue({{"status",status}});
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
    if (op != "send" && op != "ping" && op != "change_password") { reply("invalid_request"); return; }
    auto supplied = field(doc, "token");
    if (user_.empty() || supplied.size() != token_.size()
        || CRYPTO_memcmp(supplied.data(), token_.data(), token_.size()) != 0) {
        record(Level::warn, "authorization_denied", {{"conn",id_}});
        reply("unauthorized");
        return;
    }
    if (op == "ping") { reply("ok"); return; }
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
    auto recipient = server_.lookup(to);
    if (!recipient) {
        record(Level::debug, "route_offline", {{"conn",id_}});
        reply("offline");
        return;
    }
    if (!recipient->enqueue({{"event","message"},{"from",user_},{"text",text}})) {
        reply("recipient_unavailable");
        return;
    }
    record(Level::debug, "message_queued", {{"conn",id_},{"recipient_conn",recipient->id_}});
    reply("queued");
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
