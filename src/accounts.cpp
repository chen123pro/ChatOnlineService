#include "accounts.hpp"

#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <sqlite3.h>
#include <algorithm>
#include <array>
#include <memory>
#include <optional>
#include <stdexcept>
#include <utility>

namespace {
using Db = std::unique_ptr<sqlite3, decltype(&sqlite3_close)>;
using Stmt = std::unique_ptr<sqlite3_stmt, decltype(&sqlite3_finalize)>;
using Salt = std::array<unsigned char, 16>;
using Digest = std::array<unsigned char, 32>;
constexpr int iterations = 600000;

struct Credential { Salt salt; Digest hash; int rounds; };

Db connect(const std::string& path, int flags) {
    sqlite3* raw = nullptr;
    const int rc = sqlite3_open_v2(path.c_str(), &raw, flags, nullptr);
    Db db(raw, sqlite3_close);
    if (rc != SQLITE_OK) throw std::runtime_error("account database open failed");
    sqlite3_busy_timeout(db.get(), 3000);
    return db;
}

Stmt prepare(sqlite3* db, const char* sql) {
    sqlite3_stmt* s = nullptr;
    if (sqlite3_prepare_v2(db, sql, -1, &s, nullptr) != SQLITE_OK)
        throw std::runtime_error("account statement preparation failed");
    return Stmt(s, sqlite3_finalize);
}

void random_bytes(unsigned char* data, int n) {
    if (RAND_bytes(data, n) != 1) throw std::runtime_error("secure random generator failed");
}

Digest derive(const std::string& password, const Salt& salt, int rounds) {
    Digest hash{};
    if (PKCS5_PBKDF2_HMAC(password.data(), static_cast<int>(password.size()), salt.data(),
                         salt.size(), rounds, EVP_sha256(), hash.size(), hash.data()) != 1)
        throw std::runtime_error("password hashing failed");
    return hash;
}

Credential new_credential(const std::string& password) {
    Salt salt{};
    random_bytes(salt.data(), salt.size());
    return {salt, derive(password, salt, iterations), iterations};
}

std::optional<Credential> load_credential(sqlite3* db, const std::string& user) {
    auto stmt = prepare(db, "SELECT salt,hash,rounds FROM accounts WHERE name=?");
    auto* s = stmt.get();
    sqlite3_bind_text(s, 1, user.c_str(), -1, SQLITE_STATIC);
    Credential credential{};
    const int rc = sqlite3_step(s);
    if (rc == SQLITE_DONE) return std::nullopt;
    if (rc != SQLITE_ROW || sqlite3_column_bytes(s, 0) != static_cast<int>(credential.salt.size())
        || sqlite3_column_bytes(s, 1) != static_cast<int>(credential.hash.size()))
        throw std::runtime_error("account data unavailable");
    std::copy_n(static_cast<const unsigned char*>(sqlite3_column_blob(s, 0)),
                credential.salt.size(), credential.salt.begin());
    std::copy_n(static_cast<const unsigned char*>(sqlite3_column_blob(s, 1)),
                credential.hash.size(), credential.hash.begin());
    credential.rounds = sqlite3_column_int(s, 2);
    if (credential.rounds <= 0 || credential.rounds > 5000000)
        throw std::runtime_error("invalid account hash parameters");
    return credential;
}

bool verifies(const std::optional<Credential>& credential, const std::string& password) {
    if (!credential) {
        derive(password, Salt{}, iterations); // Avoid a cheap missing-user timing path.
        return false;
    }
    auto actual = derive(password, credential->salt, credential->rounds);
    return CRYPTO_memcmp(actual.data(), credential->hash.data(), actual.size()) == 0;
}

void bind_credential(sqlite3_stmt* stmt, int first, const Credential& credential) {
    if (sqlite3_bind_blob(stmt, first, credential.salt.data(), credential.salt.size(), SQLITE_TRANSIENT) != SQLITE_OK
        || sqlite3_bind_blob(stmt, first + 1, credential.hash.data(), credential.hash.size(), SQLITE_TRANSIENT) != SQLITE_OK
        || sqlite3_bind_int(stmt, first + 2, credential.rounds) != SQLITE_OK)
        throw std::runtime_error("account parameters unavailable");
}

bool account_exists(sqlite3* db, const std::string& user) {
    auto stmt = prepare(db, "SELECT 1 FROM accounts WHERE name=?");
    sqlite3_bind_text(stmt.get(), 1, user.c_str(), -1, SQLITE_TRANSIENT);
    return sqlite3_step(stmt.get()) == SQLITE_ROW;
}

std::pair<std::string, std::string> ordered_pair(const std::string& left, const std::string& right) {
    return left < right ? std::make_pair(left, right) : std::make_pair(right, left);
}
}

void initialize_accounts(const std::string& path) {
    auto db = connect(path, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE);
    const char* sql = "CREATE TABLE IF NOT EXISTS accounts (name TEXT PRIMARY KEY NOT NULL,"
                      "salt BLOB NOT NULL, hash BLOB NOT NULL, rounds INTEGER NOT NULL)";
    const char* social =
        "CREATE TABLE IF NOT EXISTS friendships (user_a TEXT NOT NULL, user_b TEXT NOT NULL,"
        "PRIMARY KEY(user_a,user_b), FOREIGN KEY(user_a) REFERENCES accounts(name),"
        "FOREIGN KEY(user_b) REFERENCES accounts(name));"
        "CREATE TABLE IF NOT EXISTS friend_requests (requester TEXT NOT NULL REFERENCES accounts(name),"
        "target TEXT NOT NULL REFERENCES accounts(name), created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')) ,"
        "PRIMARY KEY(requester,target));"
        "CREATE TABLE IF NOT EXISTS groups (id INTEGER PRIMARY KEY AUTOINCREMENT,"
        "name TEXT NOT NULL, owner TEXT NOT NULL REFERENCES accounts(name));"
        "CREATE TABLE IF NOT EXISTS group_members (group_id INTEGER NOT NULL REFERENCES groups(id)"
        ",user TEXT NOT NULL REFERENCES accounts(name), PRIMARY KEY(group_id,user));";
    const char* history =
        "CREATE TABLE IF NOT EXISTS chat_messages (id INTEGER PRIMARY KEY AUTOINCREMENT,"
        "sender TEXT NOT NULL, recipient TEXT NOT NULL DEFAULT '', group_id INTEGER NOT NULL DEFAULT 0,"
        "text TEXT NOT NULL, created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')));"
        "CREATE INDEX IF NOT EXISTS chat_messages_direct ON chat_messages(sender,recipient,id);"
        "CREATE INDEX IF NOT EXISTS chat_messages_group ON chat_messages(group_id,id);";
    const char* messages =
        "CREATE TABLE IF NOT EXISTS pending_messages (id INTEGER PRIMARY KEY AUTOINCREMENT,"
        "recipient TEXT NOT NULL REFERENCES accounts(name), sender TEXT NOT NULL REFERENCES accounts(name),"
        "group_id INTEGER NOT NULL DEFAULT 0, text TEXT NOT NULL,"
        "created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')));"
        "CREATE INDEX IF NOT EXISTS pending_messages_recipient ON pending_messages(recipient,id);";
    if (sqlite3_exec(db.get(), sql, nullptr, nullptr, nullptr) != SQLITE_OK
        || sqlite3_exec(db.get(), social, nullptr, nullptr, nullptr) != SQLITE_OK
        || sqlite3_exec(db.get(), history, nullptr, nullptr, nullptr) != SQLITE_OK
        || sqlite3_exec(db.get(), messages, nullptr, nullptr, nullptr) != SQLITE_OK)
        throw std::runtime_error("account schema initialization failed");
}

AuthResult authenticate(const std::string& path, bool registering, const std::string& user,
                        const std::string& password) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    if (!registering) {
        return verifies(load_credential(db.get(), user), password) ? AuthResult::ok : AuthResult::invalid;
    }
    auto stmt = prepare(db.get(), "INSERT INTO accounts(name,salt,hash,rounds) VALUES(?,?,?,?)");
    auto* s = stmt.get();
    sqlite3_bind_text(s, 1, user.c_str(), -1, SQLITE_STATIC);
    bind_credential(s, 2, new_credential(password));
    if (sqlite3_step(s) == SQLITE_DONE) return AuthResult::ok;
    if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return AuthResult::exists;
    throw std::runtime_error("account write failed");
}

AuthResult change_password(const std::string& path, const std::string& user,
                           const std::string& current_password, const std::string& new_password) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto current = load_credential(db.get(), user);
    if (!verifies(current, current_password)) return AuthResult::invalid;

    // Compare against the credential we verified; never overwrite another successful rotation.
    auto stmt = prepare(db.get(), "UPDATE accounts SET salt=?2,hash=?3,rounds=?4 "
                                 "WHERE name=?1 AND salt=?5 AND hash=?6 AND rounds=?7");
    auto* s = stmt.get();
    sqlite3_bind_text(s, 1, user.c_str(), -1, SQLITE_STATIC);
    bind_credential(s, 2, new_credential(new_password));
    bind_credential(s, 5, *current);
    if (sqlite3_step(s) != SQLITE_DONE) throw std::runtime_error("account update failed");
    return sqlite3_changes(db.get()) == 1 ? AuthResult::ok : AuthResult::invalid;
}

std::string create_token() {
    Digest bytes{};
    random_bytes(bytes.data(), bytes.size());
    constexpr char hex[] = "0123456789abcdef";
    std::string token;
    token.reserve(bytes.size() * 2);
    for (auto byte : bytes) { token += hex[byte >> 4]; token += hex[byte & 15]; }
    return token;
}

std::int64_t store_chat_message(const std::string& path, const std::string& sender,
                                const std::string& recipient, std::int64_t group_id,
                                const std::string& text) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), "INSERT INTO chat_messages(sender,recipient,group_id,text) VALUES(?,?,?,?)");
    sqlite3_bind_text(stmt.get(), 1, sender.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, recipient.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(stmt.get(), 3, group_id);
    sqlite3_bind_text(stmt.get(), 4, text.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("chat history write failed");
    return sqlite3_last_insert_rowid(db.get());
}

std::vector<ChatMessage> list_chat_messages(const std::string& path, const std::string& user,
                                            const std::string& peer, std::int64_t group_id,
                                            unsigned limit) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    const char* sql = group_id > 0
        ? "SELECT id,group_id,created_at,sender,text FROM chat_messages WHERE group_id=? ORDER BY id DESC LIMIT ?"
        : "SELECT id,group_id,created_at,sender,text FROM chat_messages WHERE group_id=0 AND "
          "((sender=? AND recipient=?) OR (sender=? AND recipient=?)) ORDER BY id DESC LIMIT ?";
    auto stmt = prepare(db.get(), sql);
    int index = 1;
    if (group_id > 0) sqlite3_bind_int64(stmt.get(), index++, group_id);
    else {
        sqlite3_bind_text(stmt.get(), index++, user.c_str(), -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(stmt.get(), index++, peer.c_str(), -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(stmt.get(), index++, peer.c_str(), -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(stmt.get(), index++, user.c_str(), -1, SQLITE_TRANSIENT);
    }
    sqlite3_bind_int(stmt.get(), index, static_cast<int>(std::min(limit, 100u)));
    std::vector<ChatMessage> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW)
        result.push_back({sqlite3_column_int64(stmt.get(), 0), sqlite3_column_int64(stmt.get(), 1),
                            sqlite3_column_int64(stmt.get(), 2),
                            reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 3)),
                            reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 4))});
    std::reverse(result.begin(), result.end());
    return result;
}

SocialResult add_friend(const std::string& path, const std::string& user, const std::string& other) {
    if (user.empty() || user == other) return SocialResult::invalid;
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    if (!account_exists(db.get(), user) || !account_exists(db.get(), other)) return SocialResult::not_found;
    auto [a, b] = ordered_pair(user, other);
    auto stmt = prepare(db.get(), "INSERT INTO friendships(user_a,user_b) VALUES(?,?)");
    sqlite3_bind_text(stmt.get(), 1, a.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, b.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) == SQLITE_DONE) return SocialResult::ok;
    if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return SocialResult::exists;
    throw std::runtime_error("friend write failed");
}

SocialResult request_friend(const std::string& path, const std::string& requester,
                            const std::string& target) {
    if (requester.empty() || requester == target) return SocialResult::invalid;
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    if (!account_exists(db.get(), requester) || !account_exists(db.get(), target)) return SocialResult::not_found;
    auto [a, b] = ordered_pair(requester, target);
    auto existing = prepare(db.get(), "SELECT 1 FROM friendships WHERE user_a=? AND user_b=?");
    sqlite3_bind_text(existing.get(), 1, a.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(existing.get(), 2, b.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(existing.get()) == SQLITE_ROW) return SocialResult::exists;
    auto stmt = prepare(db.get(), "INSERT INTO friend_requests(requester,target) VALUES(?,?)");
    sqlite3_bind_text(stmt.get(), 1, requester.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, target.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) == SQLITE_DONE) return SocialResult::ok;
    if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return SocialResult::exists;
    throw std::runtime_error("friend request write failed");
}

std::vector<std::string> list_friend_requests(const std::string& path, const std::string& target) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT requester FROM friend_requests WHERE target=? ORDER BY created_at");
    sqlite3_bind_text(stmt.get(), 1, target.c_str(), -1, SQLITE_TRANSIENT);
    std::vector<std::string> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW)
        result.emplace_back(reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 0)));
    return result;
}

SocialResult accept_friend_request(const std::string& path, const std::string& target,
                                   const std::string& requester) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto request = prepare(db.get(), "SELECT 1 FROM friend_requests WHERE requester=? AND target=?");
    sqlite3_bind_text(request.get(), 1, requester.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(request.get(), 2, target.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(request.get()) != SQLITE_ROW) return SocialResult::not_found;
    auto [a, b] = ordered_pair(requester, target);
    auto friendship = prepare(db.get(), "INSERT OR IGNORE INTO friendships(user_a,user_b) VALUES(?,?)");
    sqlite3_bind_text(friendship.get(), 1, a.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(friendship.get(), 2, b.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(friendship.get()) != SQLITE_DONE) throw std::runtime_error("friend accept failed");
    auto remove = prepare(db.get(), "DELETE FROM friend_requests WHERE requester=? AND target=?");
    sqlite3_bind_text(remove.get(), 1, requester.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(remove.get(), 2, target.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(remove.get()) != SQLITE_DONE) throw std::runtime_error("friend request delete failed");
    return SocialResult::ok;
}

SocialResult reject_friend_request(const std::string& path, const std::string& target,
                                   const std::string& requester) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), "DELETE FROM friend_requests WHERE requester=? AND target=?");
    sqlite3_bind_text(stmt.get(), 1, requester.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, target.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("friend request delete failed");
    return sqlite3_changes(db.get()) == 1 ? SocialResult::ok : SocialResult::not_found;
}

SocialResult remove_friend(const std::string& path, const std::string& user, const std::string& other) {
    if (user.empty() || user == other) return SocialResult::invalid;
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto [a, b] = ordered_pair(user, other);
    auto stmt = prepare(db.get(), "DELETE FROM friendships WHERE user_a=? AND user_b=?");
    sqlite3_bind_text(stmt.get(), 1, a.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, b.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("friend delete failed");
    return sqlite3_changes(db.get()) == 1 ? SocialResult::ok : SocialResult::not_found;
}

std::vector<std::string> list_friends(const std::string& path, const std::string& user) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT CASE WHEN user_a=? THEN user_b ELSE user_a END "
                                 "FROM friendships WHERE user_a=? OR user_b=? ORDER BY 1");
    for (int i = 1; i <= 3; ++i) sqlite3_bind_text(stmt.get(), i, user.c_str(), -1, SQLITE_TRANSIENT);
    std::vector<std::string> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW)
        result.emplace_back(reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 0)));
    return result;
}

SocialResult create_group(const std::string& path, const std::string& owner,
                          const std::string& name, std::int64_t& group_id) {
    if (name.empty() || name.size() > 64) return SocialResult::invalid;
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    if (!account_exists(db.get(), owner)) return SocialResult::not_found;
    auto stmt = prepare(db.get(), "INSERT INTO groups(name,owner) VALUES(?,?)");
    sqlite3_bind_text(stmt.get(), 1, name.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("group write failed");
    group_id = sqlite3_last_insert_rowid(db.get());
    auto member = prepare(db.get(), "INSERT INTO group_members(group_id,user) VALUES(?,?)");
    sqlite3_bind_int64(member.get(), 1, group_id);
    sqlite3_bind_text(member.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(member.get()) != SQLITE_DONE) throw std::runtime_error("group owner write failed");
    return SocialResult::ok;
}

SocialResult add_group_member(const std::string& path, std::int64_t group_id,
                              const std::string& owner, const std::string& member) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    if (!account_exists(db.get(), member)) return SocialResult::not_found;
    auto group = prepare(db.get(), "SELECT 1 FROM groups WHERE id=? AND owner=?");
    sqlite3_bind_int64(group.get(), 1, group_id);
    sqlite3_bind_text(group.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(group.get()) != SQLITE_ROW) return SocialResult::not_found;
    auto stmt = prepare(db.get(), "INSERT INTO group_members(group_id,user) VALUES(?,?)");
    sqlite3_bind_int64(stmt.get(), 1, group_id);
    sqlite3_bind_text(stmt.get(), 2, member.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) == SQLITE_DONE) return SocialResult::ok;
    if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return SocialResult::exists;
    throw std::runtime_error("group member write failed");
}

SocialResult remove_group_member(const std::string& path, std::int64_t group_id,
                                 const std::string& owner, const std::string& member) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto group = prepare(db.get(), "SELECT 1 FROM groups WHERE id=? AND owner=?");
    sqlite3_bind_int64(group.get(), 1, group_id);
    sqlite3_bind_text(group.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(group.get()) != SQLITE_ROW) return SocialResult::not_found;
    auto stmt = prepare(db.get(), "DELETE FROM group_members WHERE group_id=? AND user=?");
    sqlite3_bind_int64(stmt.get(), 1, group_id);
    sqlite3_bind_text(stmt.get(), 2, member.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("group member delete failed");
    return sqlite3_changes(db.get()) == 1 ? SocialResult::ok : SocialResult::not_found;
}

std::vector<std::string> list_groups(const std::string& path, const std::string& user) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT CAST(g.id AS TEXT) || ':' || g.name FROM groups g "
                                 "JOIN group_members m ON m.group_id=g.id WHERE m.user=? ORDER BY g.id");
    sqlite3_bind_text(stmt.get(), 1, user.c_str(), -1, SQLITE_TRANSIENT);
    std::vector<std::string> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW)
        result.emplace_back(reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 0)));
    return result;
}

std::vector<std::string> list_group_members(const std::string& path, std::int64_t group_id) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT user FROM group_members WHERE group_id=? ORDER BY user");
    sqlite3_bind_int64(stmt.get(), 1, group_id);
    std::vector<std::string> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW)
        result.emplace_back(reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 0)));
    return result;
}

void store_pending_message(const std::string& path, const std::string& recipient,
                           const std::string& sender, std::int64_t group_id,
                           const std::string& text) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), "INSERT INTO pending_messages(recipient,sender,group_id,text) "
                                 "VALUES(?,?,?,?)");
    sqlite3_bind_text(stmt.get(), 1, recipient.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, sender.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(stmt.get(), 3, group_id);
    sqlite3_bind_text(stmt.get(), 4, text.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("pending message write failed");
}

std::vector<PendingMessage> load_pending_messages(const std::string& path,
                                                  const std::string& recipient,
                                                  unsigned limit) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT id,group_id,sender,text FROM pending_messages "
                                 "WHERE recipient=? ORDER BY id LIMIT ?");
    sqlite3_bind_text(stmt.get(), 1, recipient.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_int(stmt.get(), 2, static_cast<int>(std::min(limit, 1000u)));
    std::vector<PendingMessage> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW) {
        result.push_back({sqlite3_column_int64(stmt.get(), 0), sqlite3_column_int64(stmt.get(), 1),
                            reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 2)),
                            reinterpret_cast<const char*>(sqlite3_column_text(stmt.get(), 3))});
    }
    return result;
}

bool remove_pending_message(const std::string& path, std::int64_t id,
                            const std::string& recipient) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), "DELETE FROM pending_messages WHERE id=? AND recipient=?");
    sqlite3_bind_int64(stmt.get(), 1, id);
    sqlite3_bind_text(stmt.get(), 2, recipient.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("pending message delete failed");
    return sqlite3_changes(db.get()) == 1;
}
