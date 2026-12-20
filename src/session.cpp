#include "session.hpp"
#include "server.hpp"
#include "log.hpp"
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <algorithm>
#include <utility>

using namespace std::chrono_literals;
using json = nlohmann::json;

namespace {
std::string field(const json& doc, const char* key) {
    auto it = doc.find(key);
    return it != doc.end() && it->is_string() ? it->get<std::string>() : "";
}
std::int64_t integer_field(const json& doc, const char* key, std::int64_t fallback = 0) {
    auto it = doc.find(key);
    if (it == doc.end()) return fallback;
    if (!it->is_number_integer() ||
        (it->is_number_unsigned() && it->get<std::uint64_t>() > INT64_MAX))
        return -1;
    return it->get<std::int64_t>();
}

json message_row(const ChatMessage& message) {
    json row{{"id",message.id},{"from",message.sender},{"text",message.text},{"time",message.created_at}};
    if (!message.client_msg_id.empty()) row["client_msg_id"] = message.client_msg_id;
    if (message.retracted) {
        row["text"] = "消息已撤回";
        row["retracted"] = true;
    }
    if (!message.retracted && !message.asset_id.empty())
        row["attachment"] = {{"name",message.asset_name},{"size",message.asset_size}};
    return row;
}
bool valid_user(const std::string& user) {
    return !user.empty() && user.size() <= 32 && std::all_of(user.begin(),user.end(),[](char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    });
}
bool valid_password(const std::string& password) { return password.size() >= 12 && password.size() <= 128; }
bool valid_id(const std::string& id) {
    if (id.size() != 36) return false;
    for (std::size_t i = 0; i < id.size(); ++i) {
        const char c = id[i];
        const bool separator = i == 8 || i == 13 || i == 18 || i == 23;
        if (separator ? c != '-' : !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}
std::string encode_chunk(const std::string& bytes) {
    std::string encoded(4 * ((bytes.size() + 2) / 3) + 1, '\0');
    const int size = EVP_EncodeBlock(reinterpret_cast<unsigned char*>(encoded.data()),
        reinterpret_cast<const unsigned char*>(bytes.data()),static_cast<int>(bytes.size()));
    encoded.resize(size);
    return encoded;
}
std::string decode_chunk(const std::string& encoded) {
    if (encoded.empty() || encoded.size() > 4096 || encoded.size() % 4) return {};
    std::string bytes(encoded.size()/4*3,'\0');
    int size = EVP_DecodeBlock(reinterpret_cast<unsigned char*>(bytes.data()),
        reinterpret_cast<const unsigned char*>(encoded.data()),static_cast<int>(encoded.size()));
    if (size < 0) return {};
    if (encoded.back() == '=') --size;
    if (encoded[encoded.size()-2] == '=') --size;
    if (size <= 0) return {};
    bytes.resize(size);
    return encode_chunk(bytes) == encoded ? bytes : std::string{};
}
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
    reply(Json{{"status",status}});
}

void Session::reply(const Json& response) {
    if (!request_id_.is_null()) {
        auto correlated = response;
        correlated["rid"] = std::exchange(request_id_, nullptr);
        enqueue(correlated);
    } else enqueue(response);
    read();
}

void Session::request(const json& doc) {
    auto op = field(doc, "op");
    if (echo_rid_ && !user_.empty()) {
        const auto rid = integer_field(doc, "rid");
        if (rid <= 0) { reply("invalid_request"); return; }
        request_id_ = rid;
    }
    if (op == "register" || op == "login") {
        if (!user_.empty()) { reply("already_authenticated"); return; }
        auto user = field(doc,"user");
        auto password = field(doc,"password");
        if (!valid_user(user) || !valid_password(password)) {
            reply("invalid_request");
            return;
        }
        auto action = op == "register" ? AccountAction::register_user : AccountAction::login;
        if (action == AccountAction::login) {
            auto offered = doc.find("capabilities");
            auto supports = [&](const char* cap) {
                return offered != doc.end() && offered->is_array()
                    && std::find(offered->begin(), offered->end(), Json(cap)) != offered->end();
            };
            echo_rid_ = supports("rid");
            reliable_send_ = supports("idempotent_send");
            history_page_ = supports("history_page");
            account_sync_ = supports("account_sync");
            receipts_ = supports("receipts") && account_sync_;
            group_info_ = supports("group_info");
            retractions_ = supports("retractions") && account_sync_;
            attachments_ = supports("attachments") && reliable_send_ && account_sync_;
        }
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
        && op != "groups" && op != "history" && op != "sync" && op != "receipt"
        && op != "group_info" && op != "group_rename" && op != "retract"
        && op != "asset_put" && op != "asset_get" && op != "receipts_state") {
        reply("invalid_request"); return;
    }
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
        if (doc.contains("active") && !doc["active"].is_boolean()) { reply("invalid_request"); return; }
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
        if (op == "receipts_state") {
            auto after = field(doc,"after_peer");
            if (!receipts_ || (!after.empty() && !valid_user(after))) { reply("invalid_request"); return; }
            auto results = server_.receipts(user_,after);
            bool more = results.size() > 30;
            if (more) results.pop_back();
            Json states = Json::array();
            for (const auto& item : results)
                states.push_back({{"peer",item.peer},{"received",item.remote.received},
                                  {"read",item.remote.read},{"local_read",item.own_read}});
            reply(Json{{"status","ok"},{"states",states},{"has_more",more}});
            return;
        }
        if (op == "asset_put" || op == "asset_get") {
            auto offset = integer_field(doc,"offset",-1);
            if (!attachments_ || offset < 0 || offset % 3072 != 0 || offset >= max_asset_bytes) {
                reply("invalid_request"); return;
            }
            if (op == "asset_put") {
                auto id = field(doc,"asset_id");
                auto name = field(doc,"name");
                auto size = integer_field(doc,"size");
                auto data = decode_chunk(field(doc,"data"));
                const bool valid_name = !name.empty() && name.size() <= 160 && name != "." && name != ".." &&
                    std::none_of(name.begin(),name.end(),[](unsigned char c) {
                        return c < 32 || c == 127 || c == '/' || c == '\\';
                    });
                if (!valid_id(id) || !valid_name || size <= offset || size > max_asset_bytes ||
                    data.size() != static_cast<std::size_t>(std::min<std::int64_t>(3072,size-offset))) {
                    reply("invalid_request"); return;
                }
                auto result = server_.upload(user_,id,name,size,offset,data);
                reply(Json{{"status",result.status},{"next_offset",result.next_offset}});
            } else {
                auto id = integer_field(doc,"message_id");
                if (id <= 0) { reply("invalid_request"); return; }
                auto asset = server_.download(user_,id,offset);
                if (!asset.found) { reply("not_found"); return; }
                reply(Json{{"status","ok"},{"data",encode_chunk(asset.bytes)},{"size",asset.size},
                           {"next_offset",offset+asset.bytes.size()}});
            }
            return;
        }
        if (op == "retract") {
            auto id = integer_field(doc,"message_id");
            if (!retractions_ || id <= 0) { reply("invalid_request"); return; }
            auto marker = server_.retract(user_,id);
            if (!marker) reply("not_found");
            else reply(Json{{"status","ok"},{"event_id",marker},{"message_id",id}});
            return;
        }
        if (op == "group_info" || op == "group_rename") {
            auto id = integer_field(doc,"group_id");
            if (id <= 0) { reply("invalid_request"); return; }
            if (op == "group_rename") {
                auto name = field(doc,"name");
                if (!valid_group_name(name)) { reply("invalid_request"); return; }
                reply(social_status(server_.rename_group(id,user_,name)));
                return;
            }
            auto after = field(doc,"after_member");
            if (!after.empty() && !valid_user(after)) { reply("invalid_request"); return; }
            auto group = server_.group_info(id,user_,after);
            if (group.owner.empty()) { reply("not_found"); return; }
            bool more = group.members.size() > 30;
            if (more) group.members.pop_back();
            reply(Json{{"status","ok"},{"group_id",id},{"name",group.name},{"owner",group.owner},
                       {"member_count",group.count},{"members",group.members},{"has_more",more}});
            return;
        }
        if (op == "receipt") {
            auto peer = field(doc,"peer");
            auto kind = field(doc,"kind");
            auto id = integer_field(doc,"through_id");
            if (!receipts_ || !valid_user(peer) || peer == user_ || id <= 0 ||
                (kind != "recv" && kind != "read")) { reply("invalid_request"); return; }
            reply(server_.update_receipt(user_,peer,id,kind == "read") ? "ok" : "not_found");
            return;
        }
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
            auto id = integer_field(doc, "group_id");
            if (!valid_user(member) || id <= 0) { reply("invalid_request"); return; }
            auto result = op == "group_add" ? server_.add_group_member(id, user_, member)
                                             : server_.remove_group_member(id, user_, member);
            reply(social_status(result));
            if (result == SocialResult::ok) {
                for (const auto& connection : server_.lookup_all(member))
                    if (connection->account_sync_)
                        connection->enqueue({{"event","groups_changed"},{"group_id",id},
                                             {"member",op == "group_add"}});
            }
            return;
        }
        if (op == "groups") {
            Json response{{"status","ok"},{"groups",server_.groups(user_)}};
            if (account_sync_) {
                Json boundaries = Json::array();
                for (const auto& boundary : server_.room_boundaries(user_))
                    boundaries.push_back({{"group_id",boundary.group_id},{"after_id",boundary.after_id}});
                response["room_starts"] = std::move(boundaries);
            }
            reply(response);
            return;
        }
        if (op == "history") {
            auto group_id = integer_field(doc, "group_id");
            auto peer = field(doc, "peer");
            auto before = history_page_ ? integer_field(doc,"before_id") : 0;
            auto limit = history_page_ ? integer_field(doc,"limit",30) : 99;
            if (group_id < 0 || before < 0 || limit < 1 ||
                (group_id > 0 ? doc.contains("peer") : !valid_user(peer))) {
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
            const auto page_limit = static_cast<unsigned>(std::min<std::int64_t>(limit, history_page_ ? 30 : 99));
            const auto history = server_.chat_history(user_, peer, group_id, page_limit + 1, before);
            Json response{{"status","ok"},{"messages",Json::array()},{"has_more",false}};
            auto& messages = response["messages"];
            std::size_t bytes = 256; // Envelope, delimiters and echoed request ID.
            for (auto it = history.rbegin(); it != history.rend(); ++it) {
                auto row = message_row(*it);
                bytes += row.dump().size() + 1;
                if (messages.size() == page_limit || bytes > 12 * 1024) {
                    response["has_more"] = true;
                    break;
                }
                messages.push_back(std::move(row));
            }
            if (messages.empty() && !history.empty()) { reply("frame_too_large"); return; }
            std::reverse(messages.begin(), messages.end());
            if (receipts_ && group_id == 0) {
                auto remote = server_.receipt(peer,user_);
                auto local = server_.receipt(user_,peer);
                response["received_through"] = remote.received;
                response["read_through"] = remote.read;
                response["local_read_through"] = local.read;
            }
            reply(response);
            return;
        }
        if (op == "sync") {
            if (!account_sync_) { reply("invalid_request"); return; }
            auto after = integer_field(doc,"after_cursor");
            auto limit = integer_field(doc,"limit",30);
            if (after < 0 || limit < 1) { reply("invalid_request"); return; }
            const auto page_limit = static_cast<unsigned>(std::min<std::int64_t>(limit,30));
            const auto page = server_.sync(user_, after, page_limit);
            Json response{{"status","ok"},{"events",Json::array()},{"has_more",page.has_more},
                          {"next_cursor",page.next_cursor}};
            auto& events = response["events"];
            std::size_t bytes = 256;
            bool truncated = false;
            for (const auto& message : page.messages) {
                auto row = message_row(message);
                row["event"] = message.retracted_id ? "retracted" : (message.group_id ? "group_message" : "message");
                if (message.retracted_id) row["target_id"] = message.retracted_id;
                if (message.group_id) row["group_id"] = message.group_id;
                else row["to"] = message.recipient;
                bytes += row.dump().size() + 1;
                if (bytes > 12 * 1024) {
                    response["has_more"] = true;
                    response["next_cursor"] = events.empty() ? after : events.back()["id"];
                    truncated = true;
                    break;
                }
                events.push_back(std::move(row));
            }
            if (truncated && events.empty()) { reply("frame_too_large"); return; }
            reply(response);
            return;
        }
        if (op == "group_send" || op == "send") {
            const bool group = op == "group_send";
            auto id = group ? integer_field(doc, "group_id") : 0;
            auto recipient = group ? std::string{} : field(doc, "to");
            auto text = field(doc, "text");
            auto intent = reliable_send_ ? field(doc,"client_msg_id") : std::string{};
            auto asset_id = field(doc,"asset_id");
            if ((group ? id <= 0 : !valid_user(recipient)) || text.empty() || text.size() > 4096 ||
                (reliable_send_ && !valid_id(intent)) ||
                (doc.contains("asset_id") && (!attachments_ || !valid_id(asset_id)))) {
                reply("invalid_request");
                return;
            }
            const auto result = server_.send_chat(*this,user_,recipient,id,text,intent,asset_id);
            if (!result.id) reply(result.status);
            else {
                Json response{{"status",result.status},{"message_id",result.id},{"time",result.created_at}};
                if (!result.asset_name.empty()) response["attachment"] = {{"name",result.asset_name},{"size",result.asset_size}};
                reply(response);
            }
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
    reply("invalid_request");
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
        Json capabilities = Json::array();
        if (echo_rid_) capabilities.push_back("rid");
        if (reliable_send_) capabilities.push_back("idempotent_send");
        if (history_page_) capabilities.push_back("history_page");
        if (account_sync_) capabilities.push_back("account_sync");
        if (receipts_) capabilities.push_back("receipts");
        if (group_info_) capabilities.push_back("group_info");
        if (retractions_) capabilities.push_back("retractions");
        if (attachments_) capabilities.push_back("attachments");
        enqueue({{"status","ok"},{"token",token_},{"capabilities",capabilities}});
        try {
            if (!account_sync_) server_.deliver_pending(shared_from_this(), user_);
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
