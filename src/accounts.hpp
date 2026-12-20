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
struct GroupBoundary { std::int64_t group_id; std::int64_t after_id; };
std::vector<GroupBoundary> group_boundaries(const std::string& path, const std::string& user);
std::vector<std::string> list_group_members(const std::string& path, std::int64_t group_id);
struct GroupInfo {
    std::string name;
    std::string owner;
    std::int64_t count = 0;
    std::vector<std::string> members;
};
GroupInfo get_group_info(const std::string& path, std::int64_t group_id, const std::string& user,
                         const std::string& after);
SocialResult rename_group(const std::string& path, std::int64_t group_id, const std::string& owner,
                          const std::string& name);

struct PendingMessage {
    std::int64_t id;
    std::int64_t group_id;
    std::string sender;
    std::string text;
    std::int64_t message_id;
    std::int64_t created_at;
};
struct ChatMessage {
    std::int64_t id;
    std::int64_t group_id;
    std::int64_t created_at;
    std::string sender;
    std::string text;
    std::string recipient;
    std::string client_msg_id;
    bool retracted = false;
    std::int64_t retracted_id = 0;
    std::string asset_id;
    std::string asset_name;
    std::int64_t asset_size = 0;
};
struct SyncPage {
    std::vector<ChatMessage> messages;
    std::int64_t next_cursor = 0;
    bool has_more = false;
};
struct SendResult {
    std::string status;
    std::int64_t id = 0;
    std::int64_t created_at = 0;
    std::vector<std::string> audience;
    bool replay = false;
    std::string asset_name;
    std::int64_t asset_size = 0;
};
SendResult save_chat(const std::string& path, const std::string& sender,
                     const std::string& recipient, std::int64_t group_id,
                     const std::string& text, const std::string& client_msg_id, const std::string& asset_id);
constexpr std::int64_t max_asset_bytes = 5 * 1024 * 1024;
struct AssetWrite { std::string status; std::int64_t next_offset = 0; };
AssetWrite upload_asset_chunk(const std::string& path, const std::string& user, const std::string& id,
                              const std::string& name, std::int64_t size, std::int64_t offset,
                              const std::string& bytes);
struct AssetRead { bool found = false; std::int64_t size = 0; std::string bytes; };
AssetRead download_asset_chunk(const std::string& path, const std::string& user,
                                std::int64_t message_id, std::int64_t offset);
void clear_delivered(const std::string& path, const std::string& recipient, std::int64_t message_id);
SyncPage sync_chat(const std::string& path, const std::string& user,
                   std::int64_t after, unsigned limit);
struct Receipt {
    std::int64_t received = 0;
    std::int64_t read = 0;
};
Receipt load_receipt(const std::string& path, const std::string& user, const std::string& peer);
struct ReceiptSnapshot { std::string peer; Receipt remote; std::int64_t own_read; };
std::vector<ReceiptSnapshot> list_receipts(const std::string& path, const std::string& user,
                                           const std::string& after);
bool save_receipt(const std::string& path, const std::string& user, const std::string& peer,
                  std::int64_t through, bool read);
struct RetractResult {
    std::int64_t marker = 0;
    std::int64_t group = 0;
    std::string recipient;
    std::vector<std::string> audience;
};
RetractResult retract_chat(const std::string& path, const std::string& sender, std::int64_t id);
std::vector<ChatMessage> list_chat_messages(const std::string& path,
                                            const std::string& user,
                                            const std::string& peer,
                                            std::int64_t group_id,
                                            unsigned limit, std::int64_t before = 0);
void store_pending_message(const std::string& path, const std::string& recipient,
                           const std::string& sender, std::int64_t group_id,
                           const std::string& text);
std::vector<PendingMessage> load_pending_messages(const std::string& path,
                                                  const std::string& recipient,
                                                  unsigned limit);
bool remove_pending_message(const std::string& path, std::int64_t id,
                            const std::string& recipient);
