#pragma once
#include <cstdint>
#include <string>
#include <vector>

enum class AuthResult { ok, exists, invalid };
enum class AccountAction { register_user, login, change_password };
// Called once at startup; each worker uses its own SQLite connection.
void initialize_accounts(const std::string& path);
AuthResult authenticate(const std::string& path, bool registering,
                        const std::string& user, const std::string& password);
AuthResult change_password(const std::string& path, const std::string& user,
                           const std::string& current_password, const std::string& new_password);
std::string create_token();

enum class SocialResult { ok, invalid, not_found, exists, unavailable };
SocialResult add_friend(const std::string& path, const std::string& user,
                        const std::string& other);
SocialResult request_friend(const std::string& path, const std::string& requester,
                            const std::string& target);
std::vector<std::string> list_friend_requests(const std::string& path, const std::string& target);
SocialResult accept_friend_request(const std::string& path, const std::string& target,
                                   const std::string& requester);
SocialResult reject_friend_request(const std::string& path, const std::string& target,
                                   const std::string& requester);
SocialResult remove_friend(const std::string& path, const std::string& user,
                           const std::string& other);
std::vector<std::string> list_friends(const std::string& path, const std::string& user);
SocialResult create_group(const std::string& path, const std::string& owner,
                          const std::string& name, std::int64_t& group_id);
SocialResult add_group_member(const std::string& path, std::int64_t group_id,
                              const std::string& owner, const std::string& member);
SocialResult remove_group_member(const std::string& path, std::int64_t group_id,
                                 const std::string& owner, const std::string& member);
std::vector<std::string> list_groups(const std::string& path, const std::string& user);
std::vector<std::string> list_group_members(const std::string& path, std::int64_t group_id);

struct PendingMessage {
    std::int64_t id;
    std::int64_t group_id;
    std::string sender;
    std::string text;
};
struct ChatMessage {
    std::int64_t id;
    std::int64_t group_id;
    std::int64_t created_at;
    std::string sender;
    std::string text;
};
std::int64_t store_chat_message(const std::string& path, const std::string& sender,
                                const std::string& recipient, std::int64_t group_id,
                                const std::string& text);
std::vector<ChatMessage> list_chat_messages(const std::string& path,
                                            const std::string& user,
                                            const std::string& peer,
                                            std::int64_t group_id,
                                            unsigned limit);
void store_pending_message(const std::string& path, const std::string& recipient,
                           const std::string& sender, std::int64_t group_id,
                           const std::string& text);
std::vector<PendingMessage> load_pending_messages(const std::string& path,
                                                  const std::string& recipient,
                                                  unsigned limit);
bool remove_pending_message(const std::string& path, std::int64_t id,
                            const std::string& recipient);
