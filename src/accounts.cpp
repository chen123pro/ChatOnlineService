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
#include <ctime>

namespace {
using Db = std::unique_ptr<sqlite3, decltype(&sqlite3_close)>;
using Stmt = std::unique_ptr<sqlite3_stmt, decltype(&sqlite3_finalize)>;
using Salt = std::array<unsigned char, 16>;
using Digest = std::array<unsigned char, 32>;
constexpr int iterations = 600000;

struct Credential { Salt salt; Digest hash; int rounds; };

class Transaction {
public:
    explicit Transaction(sqlite3* db) : db_(db) {
        if (sqlite3_exec(db_, "BEGIN IMMEDIATE", nullptr, nullptr, nullptr) != SQLITE_OK)
            throw std::runtime_error("transaction begin failed");
    }
    ~Transaction() { if (!committed_) sqlite3_exec(db_, "ROLLBACK", nullptr, nullptr, nullptr); }
    Transaction(const Transaction&) = delete;
    Transaction& operator=(const Transaction&) = delete;
    void commit() {
        if (sqlite3_exec(db_, "COMMIT", nullptr, nullptr, nullptr) != SQLITE_OK)
            throw std::runtime_error("transaction commit failed");
        committed_ = true;
    }
private:
    sqlite3* db_;
    bool committed_ = false;
};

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

void execute(sqlite3* db, const char* sql) {
    if (sqlite3_exec(db, sql, nullptr, nullptr, nullptr) != SQLITE_OK)
        throw std::runtime_error("database statement failed");
}

void bind_text(sqlite3_stmt* stmt, int index, const std::string& value) {
    if (sqlite3_bind_text(stmt, index, value.data(), static_cast<int>(value.size()), SQLITE_TRANSIENT) != SQLITE_OK)
        throw std::runtime_error("database binding failed");
}

std::string read_text(sqlite3_stmt* stmt, int column) {
    const auto* bytes = reinterpret_cast<const char*>(sqlite3_column_text(stmt, column));
    return bytes ? std::string(bytes, sqlite3_column_bytes(stmt, column)) : std::string{};
}

void write_row(sqlite3_stmt* stmt) {
    if (sqlite3_step(stmt) != SQLITE_DONE) throw std::runtime_error("database write failed");
}

std::vector<ChatMessage> read_messages(sqlite3_stmt* stmt) {
    std::vector<ChatMessage> result;
    int rc;
    while ((rc = sqlite3_step(stmt)) == SQLITE_ROW)
        result.push_back({sqlite3_column_int64(stmt, 0), sqlite3_column_int64(stmt, 1),
                          sqlite3_column_int64(stmt, 2), read_text(stmt, 3), read_text(stmt, 4),
                          read_text(stmt, 5), read_text(stmt, 6), sqlite3_column_int(stmt, 7) != 0,
                          sqlite3_column_int64(stmt, 8), read_text(stmt, 9), read_text(stmt, 10),
                          sqlite3_column_int64(stmt, 11)});
    if (rc != SQLITE_DONE) throw std::runtime_error("message lookup failed");
    return result;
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
    Transaction migration(db.get());
    auto columns = prepare(db.get(), "PRAGMA table_info(pending_messages)");
    bool has_message_id = false;
    int rc;
    while ((rc = sqlite3_step(columns.get())) == SQLITE_ROW)
        has_message_id |= read_text(columns.get(), 1) == "message_id";
    if (rc != SQLITE_DONE) throw std::runtime_error("pending schema lookup failed");
    if (!has_message_id) execute(db.get(), "ALTER TABLE pending_messages ADD COLUMN message_id INTEGER");
    execute(db.get(),
        "CREATE INDEX IF NOT EXISTS pending_message_ref ON pending_messages(recipient,message_id);"
        "CREATE TABLE IF NOT EXISTS message_intents (sender TEXT NOT NULL, intent TEXT NOT NULL,"
        "message_id INTEGER NOT NULL UNIQUE REFERENCES chat_messages(id), PRIMARY KEY(sender,intent));"
        "CREATE TABLE IF NOT EXISTS message_audience (account TEXT NOT NULL, message_id INTEGER NOT NULL,"
        "PRIMARY KEY(account,message_id));"
        "CREATE INDEX IF NOT EXISTS message_audience_by_id ON message_audience(message_id);"
        "CREATE TABLE IF NOT EXISTS group_join_boundary (group_id INTEGER NOT NULL,user TEXT NOT NULL,"
        "after_id INTEGER NOT NULL,PRIMARY KEY(group_id,user));"
        "CREATE TABLE IF NOT EXISTS receipts (account TEXT NOT NULL,peer TEXT NOT NULL,"
        "received INTEGER NOT NULL,seen INTEGER NOT NULL,PRIMARY KEY(account,peer));"
        "CREATE INDEX IF NOT EXISTS receipts_by_peer ON receipts(peer,account);"
        "CREATE TABLE IF NOT EXISTS retractions (original_id INTEGER PRIMARY KEY,marker_id INTEGER NOT NULL UNIQUE);"
        "CREATE TABLE IF NOT EXISTS assets (id TEXT PRIMARY KEY, owner TEXT NOT NULL,name TEXT NOT NULL,"
        "total INTEGER NOT NULL,uploaded INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL);"
        "CREATE INDEX IF NOT EXISTS assets_owner ON assets(owner);"
        "CREATE TABLE IF NOT EXISTS asset_parts (asset_id TEXT NOT NULL,offset INTEGER NOT NULL,part BLOB NOT NULL,"
        "PRIMARY KEY(asset_id,offset));"
        "CREATE TABLE IF NOT EXISTS message_assets (message_id INTEGER PRIMARY KEY,asset_id TEXT NOT NULL);"
        "CREATE INDEX IF NOT EXISTS message_assets_by_asset ON message_assets(asset_id);"
        "CREATE TABLE IF NOT EXISTS indexed_messages (message_id INTEGER PRIMARY KEY);");
    migration.commit();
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

SendResult save_chat(const std::string& path, const std::string& sender,
                     const std::string& recipient, std::int64_t group_id,
                     const std::string& text, const std::string& client_msg_id, const std::string& asset_id) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    Transaction transaction(db.get());
    auto members = std::vector<std::string>{sender};
    if (group_id != 0) {
        members.clear();
        auto rows = prepare(db.get(), "SELECT user FROM group_members WHERE group_id=?");
        sqlite3_bind_int64(rows.get(), 1, group_id);
        int rc;
        while ((rc = sqlite3_step(rows.get())) == SQLITE_ROW) members.push_back(read_text(rows.get(), 0));
        if (rc != SQLITE_DONE) throw std::runtime_error("group membership lookup failed");
        if (std::find(members.begin(), members.end(), sender) == members.end())
            return {"not_found", 0, 0, {}, false, {}, 0};
    } else {
        if (!account_exists(db.get(), recipient)) return {"not_found", 0, 0, {}, false, {}, 0};
        if (recipient != sender) members.push_back(recipient);
    }
    const std::string status = group_id && members.size() == 1 ? "offline" : "queued";
    std::string asset_name;
    std::int64_t asset_size = 0;
    if (!asset_id.empty()) {
        auto asset = prepare(db.get(),"SELECT name,total FROM assets WHERE owner=? AND id=? AND total=uploaded");
        bind_text(asset.get(),1,sender);
        bind_text(asset.get(),2,asset_id);
        const int rc = sqlite3_step(asset.get());
        if (rc == SQLITE_DONE) return {"not_found",0,0,{},false,{},0};
        if (rc != SQLITE_ROW) throw std::runtime_error("asset lookup failed");
        asset_name = read_text(asset.get(),0);
        asset_size = sqlite3_column_int64(asset.get(),1);
    }
    if (!client_msg_id.empty()) {
        auto prior = prepare(db.get(),
            "SELECT m.id,m.created_at,m.recipient,m.group_id,m.text,"
            "EXISTS(SELECT 1 FROM retractions r WHERE r.original_id=m.id),"
            "(SELECT count(*) FROM message_audience WHERE message_id=m.id),"
            "COALESCE((SELECT asset_id FROM message_assets WHERE message_id=m.id),'') "
            "FROM message_intents i JOIN chat_messages m ON m.id=i.message_id WHERE i.sender=? AND i.intent=?");
        bind_text(prior.get(), 1, sender);
        bind_text(prior.get(), 2, client_msg_id);
        const int rc = sqlite3_step(prior.get());
        if (rc == SQLITE_ROW) {
            if (sqlite3_column_int(prior.get(), 5) ||
                read_text(prior.get(), 2) != recipient || sqlite3_column_int64(prior.get(), 3) != group_id ||
                read_text(prior.get(), 4) != text || read_text(prior.get(),7) != asset_id)
                return {"id_conflict", 0, 0, {}, false, {}, 0};
            const char* original = group_id && sqlite3_column_int64(prior.get(), 6) == 1 ? "offline" : "queued";
            return {original, sqlite3_column_int64(prior.get(), 0), sqlite3_column_int64(prior.get(), 1),
                    {}, true, std::move(asset_name), asset_size};
        }
        if (rc != SQLITE_DONE) throw std::runtime_error("send intent lookup failed");
    }
    const auto created_at = static_cast<std::int64_t>(std::time(nullptr));
    auto stmt = prepare(db.get(), "INSERT INTO chat_messages(sender,recipient,group_id,text,created_at) VALUES(?,?,?,?,?)");
    bind_text(stmt.get(), 1, sender);
    bind_text(stmt.get(), 2, recipient);
    sqlite3_bind_int64(stmt.get(), 3, group_id);
    bind_text(stmt.get(), 4, text);
    sqlite3_bind_int64(stmt.get(), 5, created_at);
    write_row(stmt.get());
    const auto id = sqlite3_last_insert_rowid(db.get());
    if (!asset_id.empty()) {
        auto asset = prepare(db.get(),"INSERT INTO message_assets VALUES(?,?)");
        sqlite3_bind_int64(asset.get(),1,id);
        bind_text(asset.get(),2,asset_id);
        write_row(asset.get());
    }
    auto indexed = prepare(db.get(), "INSERT INTO indexed_messages VALUES(?)");
    sqlite3_bind_int64(indexed.get(), 1, id);
    write_row(indexed.get());
    if (!client_msg_id.empty()) {
        auto intent = prepare(db.get(), "INSERT INTO message_intents VALUES(?,?,?)");
        bind_text(intent.get(), 1, sender);
        bind_text(intent.get(), 2, client_msg_id);
        sqlite3_bind_int64(intent.get(), 3, id);
        write_row(intent.get());
    }
    auto audience = prepare(db.get(), "INSERT INTO message_audience VALUES(?,?)");
    auto pending = prepare(db.get(),
        "INSERT INTO pending_messages(recipient,sender,group_id,text,message_id,created_at) VALUES(?,?,?,?,?,?)");
    for (const auto& member : members) {
        sqlite3_reset(audience.get());
        bind_text(audience.get(), 1, member);
        sqlite3_bind_int64(audience.get(), 2, id);
        write_row(audience.get());
        if (member == sender && (group_id != 0 || recipient != sender)) continue;
        sqlite3_reset(pending.get());
        bind_text(pending.get(), 1, member);
        bind_text(pending.get(), 2, sender);
        sqlite3_bind_int64(pending.get(), 3, group_id);
        // Retain the legacy payload for servers rolled back before message_id existed.
        bind_text(pending.get(), 4, text);
        sqlite3_bind_int64(pending.get(), 5, id);
        sqlite3_bind_int64(pending.get(), 6, created_at);
        write_row(pending.get());
    }
    transaction.commit();
    return {status, id, created_at, std::move(members), false, std::move(asset_name), asset_size};
}

void clear_delivered(const std::string& path, const std::string& recipient, std::int64_t id) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), "DELETE FROM pending_messages WHERE recipient=? AND message_id=?");
    bind_text(stmt.get(), 1, recipient);
    sqlite3_bind_int64(stmt.get(), 2, id);
    write_row(stmt.get());
}

AssetWrite upload_asset_chunk(const std::string& path, const std::string& user, const std::string& id,
                              const std::string& name, std::int64_t size, std::int64_t offset,
                              const std::string& bytes) {
    auto db = connect(path,SQLITE_OPEN_READWRITE);
    Transaction transaction(db.get());
    if (offset == 0) {
        // Unpublished uploads may be abandoned if the app closes or the network drops.
        const char* expired = "SELECT id FROM assets a WHERE created_at < strftime('%s','now')-86400 "
                              "AND NOT EXISTS(SELECT 1 FROM message_assets WHERE asset_id=a.id)";
        execute(db.get(),(std::string("DELETE FROM asset_parts WHERE asset_id IN (") + expired + ")").c_str());
        execute(db.get(),(std::string("DELETE FROM assets WHERE id IN (") + expired + ")").c_str());
        auto quota = prepare(db.get(),"SELECT COALESCE(sum(total),0) FROM assets WHERE owner=?");
        bind_text(quota.get(),1,user);
        if (sqlite3_step(quota.get()) != SQLITE_ROW) throw std::runtime_error("asset quota lookup failed");
        if (sqlite3_column_int64(quota.get(),0) + size > 50 * 1024 * 1024)
            return {"storage_full",0};
        auto create = prepare(db.get(),"INSERT OR IGNORE INTO assets(id,owner,name,total,created_at) "
                                      "VALUES(?,?,?,?,strftime('%s','now'))");
        bind_text(create.get(),1,id);
        bind_text(create.get(),2,user);
        bind_text(create.get(),3,name);
        sqlite3_bind_int64(create.get(),4,size);
        write_row(create.get());
    }
    auto asset = prepare(db.get(),"SELECT name,total,uploaded FROM assets WHERE id=? AND owner=?");
    bind_text(asset.get(),1,id);
    bind_text(asset.get(),2,user);
    const int rc = sqlite3_step(asset.get());
    if (rc == SQLITE_DONE) return {"not_found",0};
    if (rc != SQLITE_ROW) throw std::runtime_error("upload lookup failed");
    const auto expected = sqlite3_column_int64(asset.get(),2);
    if (read_text(asset.get(),0) != name || sqlite3_column_int64(asset.get(),1) != size)
        return {"id_conflict",expected};
    if (offset != expected) return {"offset_mismatch",expected};
    auto chunk = prepare(db.get(),"INSERT INTO asset_parts VALUES(?,?,?)");
    bind_text(chunk.get(),1,id);
    sqlite3_bind_int64(chunk.get(),2,offset);
    if (sqlite3_bind_blob(chunk.get(),3,bytes.data(),static_cast<int>(bytes.size()),SQLITE_TRANSIENT) != SQLITE_OK)
        throw std::runtime_error("upload binding failed");
    write_row(chunk.get());
    auto update = prepare(db.get(),"UPDATE assets SET uploaded=uploaded+? WHERE id=?");
    sqlite3_bind_int64(update.get(),1,bytes.size());
    bind_text(update.get(),2,id);
    write_row(update.get());
    transaction.commit();
    return {"ok",offset+static_cast<std::int64_t>(bytes.size())};
}

AssetRead download_asset_chunk(const std::string& path, const std::string& user,
                                std::int64_t message_id, std::int64_t offset) {
    auto db = connect(path,SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(),
        "SELECT a.total,p.part FROM chat_messages m JOIN message_assets ma ON ma.message_id=m.id "
        "JOIN assets a ON a.id=ma.asset_id JOIN asset_parts p ON p.asset_id=a.id AND p.offset=?3 "
        "WHERE m.id=?2 AND NOT EXISTS(SELECT 1 FROM retractions WHERE original_id=m.id) AND "
        "((m.group_id=0 AND (m.sender=?1 OR m.recipient=?1)) OR "
        "(m.group_id>0 AND EXISTS(SELECT 1 FROM group_members WHERE group_id=m.group_id AND user=?1) "
        "AND m.id>COALESCE((SELECT after_id FROM group_join_boundary WHERE group_id=m.group_id AND user=?1),0)))");
    bind_text(stmt.get(),1,user);
    sqlite3_bind_int64(stmt.get(),2,message_id);
    sqlite3_bind_int64(stmt.get(),3,offset);
    const int rc = sqlite3_step(stmt.get());
    if (rc == SQLITE_DONE) return {};
    if (rc != SQLITE_ROW) throw std::runtime_error("download lookup failed");
    const auto* data = static_cast<const char*>(sqlite3_column_blob(stmt.get(),1));
    return {true,sqlite3_column_int64(stmt.get(),0),std::string(data,sqlite3_column_bytes(stmt.get(),1))};
}

std::vector<ChatMessage> list_chat_messages(const std::string& path, const std::string& user,
                                            const std::string& peer, std::int64_t group_id,
                                            unsigned limit, std::int64_t before) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    const char* sql =
        "SELECT m.id,m.group_id,m.created_at,m.sender,m.text,m.recipient,COALESCE(i.intent,''),"
        "EXISTS(SELECT 1 FROM retractions r WHERE r.original_id=m.id),0,"
        "COALESCE(a.id,''),COALESCE(a.name,''),COALESCE(a.total,0) "
        "FROM chat_messages m LEFT JOIN message_intents i ON i.message_id=m.id AND i.sender=?1 "
        "LEFT JOIN message_assets ma ON ma.message_id=m.id LEFT JOIN assets a ON a.id=ma.asset_id "
        "WHERE m.group_id=?3 AND (?4=0 OR m.id<?4) "
        "AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.marker_id=m.id) AND "
        "((?3=0 AND ((m.sender=?1 AND m.recipient=?2) OR (m.sender=?2 AND m.recipient=?1))) OR "
        "(?3>0 AND EXISTS(SELECT 1 FROM group_members g WHERE g.group_id=?3 AND g.user=?1) "
        "AND m.id>COALESCE((SELECT after_id FROM group_join_boundary WHERE group_id=?3 AND user=?1),0))) "
        "ORDER BY m.id DESC LIMIT ?5";
    auto stmt = prepare(db.get(), sql);
    bind_text(stmt.get(), 1, user);
    bind_text(stmt.get(), 2, peer);
    sqlite3_bind_int64(stmt.get(), 3, group_id);
    sqlite3_bind_int64(stmt.get(), 4, before);
    sqlite3_bind_int(stmt.get(), 5, static_cast<int>(std::min(limit, 100u)));
    auto result = read_messages(stmt.get());
    std::reverse(result.begin(), result.end());
    return result;
}

SyncPage sync_chat(const std::string& path, const std::string& user,
                   std::int64_t after, unsigned limit) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto latest = prepare(db.get(), "SELECT COALESCE(MAX(id),?1) FROM chat_messages WHERE id>?1");
    sqlite3_bind_int64(latest.get(), 1, after);
    if (sqlite3_step(latest.get()) != SQLITE_ROW) throw std::runtime_error("sync cursor lookup failed");
    const auto latest_id = sqlite3_column_int64(latest.get(), 0);
    auto stmt = prepare(db.get(),
        "SELECT m.id,m.group_id,m.created_at,m.sender,m.text,m.recipient,COALESCE(i.intent,''),"
        "EXISTS(SELECT 1 FROM retractions r WHERE r.original_id=m.id),COALESCE(mark.original_id,0),"
        "COALESCE(a.id,''),COALESCE(a.name,''),COALESCE(a.total,0) "
        "FROM chat_messages m LEFT JOIN message_intents i ON i.message_id=m.id AND i.sender=?1 "
        "LEFT JOIN retractions mark ON mark.marker_id=m.id "
        "LEFT JOIN message_assets ma ON ma.message_id=m.id LEFT JOIN assets a ON a.id=ma.asset_id "
        "WHERE m.id>?2 AND ((m.group_id=0 AND (EXISTS(SELECT 1 FROM message_audience a "
        "WHERE a.account=?1 AND a.message_id=m.id) OR "
        "(NOT EXISTS(SELECT 1 FROM indexed_messages x WHERE x.message_id=m.id) "
        "AND (m.sender=?1 OR m.recipient=?1)))) OR "
        "(m.group_id>0 AND EXISTS(SELECT 1 FROM group_members g WHERE g.group_id=m.group_id AND g.user=?1) "
        "AND COALESCE(mark.original_id,m.id)>COALESCE((SELECT after_id FROM group_join_boundary "
        "WHERE group_id=m.group_id AND user=?1),0))) "
        "ORDER BY m.id LIMIT ?3");
    bind_text(stmt.get(), 1, user);
    sqlite3_bind_int64(stmt.get(), 2, after);
    sqlite3_bind_int(stmt.get(), 3, static_cast<int>(std::min(limit + 1, 100u)));
    auto messages = read_messages(stmt.get());
    const bool more = messages.size() > limit;
    if (more) messages.pop_back();
    auto next_cursor = after;
    if (!messages.empty()) next_cursor = messages.back().id;
    if (!more) next_cursor = latest_id;
    return {std::move(messages), next_cursor, more};
}

Receipt load_receipt(const std::string& path, const std::string& user, const std::string& peer) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(), "SELECT received,seen FROM receipts WHERE account=? AND peer=?");
    bind_text(stmt.get(), 1, user);
    bind_text(stmt.get(), 2, peer);
    const int rc = sqlite3_step(stmt.get());
    if (rc == SQLITE_DONE) return {};
    if (rc != SQLITE_ROW) throw std::runtime_error("receipt lookup failed");
    return {sqlite3_column_int64(stmt.get(),0),sqlite3_column_int64(stmt.get(),1)};
}

std::vector<ReceiptSnapshot> list_receipts(const std::string& path, const std::string& user,
                                           const std::string& after) {
    auto db = connect(path,SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(),
        "WITH peers(name) AS (SELECT peer FROM receipts WHERE account=?1 AND peer>?2 "
        "UNION SELECT account FROM receipts WHERE peer=?1 AND account>?2) "
        "SELECT p.name,COALESCE(r.received,0),COALESCE(r.seen,0),COALESCE(l.seen,0) FROM peers p "
        "LEFT JOIN receipts r ON r.account=p.name AND r.peer=?1 "
        "LEFT JOIN receipts l ON l.account=?1 AND l.peer=p.name ORDER BY p.name LIMIT 31");
    bind_text(stmt.get(),1,user);
    bind_text(stmt.get(),2,after);
    std::vector<ReceiptSnapshot> results;
    int rc;
    while ((rc = sqlite3_step(stmt.get())) == SQLITE_ROW)
        results.push_back({read_text(stmt.get(),0),
                           {sqlite3_column_int64(stmt.get(),1),sqlite3_column_int64(stmt.get(),2)},
                           sqlite3_column_int64(stmt.get(),3)});
    if (rc != SQLITE_DONE) throw std::runtime_error("receipts snapshot failed");
    return results;
}

bool save_receipt(const std::string& path, const std::string& user, const std::string& peer,
                  std::int64_t through, bool read) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(),
        "INSERT INTO receipts(account,peer,received,seen) SELECT ?1,?2,?3,?4 "
        "WHERE EXISTS(SELECT 1 FROM chat_messages WHERE id=?3 AND group_id=0 AND recipient=?1 AND sender=?2) "
        "AND NOT EXISTS(SELECT 1 FROM retractions WHERE marker_id=?3) "
        "ON CONFLICT(account,peer) DO UPDATE SET received=MAX(received,excluded.received),seen=MAX(seen,excluded.seen)");
    bind_text(stmt.get(), 1, user);
    bind_text(stmt.get(), 2, peer);
    sqlite3_bind_int64(stmt.get(), 3, through);
    sqlite3_bind_int64(stmt.get(), 4, read ? through : 0);
    write_row(stmt.get());
    return sqlite3_changes(db.get()) == 1;
}

RetractResult retract_chat(const std::string& path, const std::string& sender, std::int64_t id) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    Transaction transaction(db.get());
    auto original = prepare(db.get(),
        "SELECT group_id,recipient,COALESCE((SELECT marker_id FROM retractions WHERE original_id=m.id),0) "
        "FROM chat_messages m WHERE m.id=?1 AND m.sender=?2 "
        "AND EXISTS(SELECT 1 FROM indexed_messages WHERE message_id=m.id) "
        "AND NOT EXISTS(SELECT 1 FROM retractions WHERE marker_id=m.id) "
        "AND (m.group_id=0 OR EXISTS(SELECT 1 FROM group_members g WHERE g.group_id=m.group_id AND g.user=?2 "
        "AND m.id>COALESCE((SELECT after_id FROM group_join_boundary WHERE group_id=g.group_id AND user=g.user),0)))");
    sqlite3_bind_int64(original.get(),1,id);
    bind_text(original.get(),2,sender);
    const int found = sqlite3_step(original.get());
    if (found == SQLITE_DONE) return {};
    if (found != SQLITE_ROW) throw std::runtime_error("retract lookup failed");
    RetractResult result{sqlite3_column_int64(original.get(),2),sqlite3_column_int64(original.get(),0),
                         read_text(original.get(),1),{}};
    if (result.marker) return result;
    auto insert = prepare(db.get(),"INSERT INTO chat_messages(sender,recipient,group_id,text) VALUES(?,?,?,'')");
    bind_text(insert.get(),1,sender);
    bind_text(insert.get(),2,result.recipient);
    sqlite3_bind_int64(insert.get(),3,result.group);
    write_row(insert.get());
    result.marker = sqlite3_last_insert_rowid(db.get());
    auto marker = prepare(db.get(),"INSERT INTO retractions VALUES(?,?)");
    sqlite3_bind_int64(marker.get(),1,id);
    sqlite3_bind_int64(marker.get(),2,result.marker);
    write_row(marker.get());
    auto indexed = prepare(db.get(),"INSERT INTO indexed_messages VALUES(?)");
    sqlite3_bind_int64(indexed.get(),1,result.marker);
    write_row(indexed.get());
    auto copy_audience = prepare(db.get(),
        "INSERT OR IGNORE INTO message_audience SELECT account,?1 FROM message_audience WHERE message_id=?2");
    sqlite3_bind_int64(copy_audience.get(),1,result.marker);
    sqlite3_bind_int64(copy_audience.get(),2,id);
    write_row(copy_audience.get());
    if (result.group == 0) {
        auto direct = prepare(db.get(),"INSERT OR IGNORE INTO message_audience VALUES(?1,?3),(?2,?3)");
        bind_text(direct.get(),1,sender);
        bind_text(direct.get(),2,result.recipient);
        sqlite3_bind_int64(direct.get(),3,result.marker);
        write_row(direct.get());
    }
    auto clear = prepare(db.get(),"UPDATE chat_messages SET text='' WHERE id=?");
    sqlite3_bind_int64(clear.get(),1,id);
    write_row(clear.get());
    auto pending = prepare(db.get(),"DELETE FROM pending_messages WHERE message_id=?");
    sqlite3_bind_int64(pending.get(),1,id);
    write_row(pending.get());
    auto accounts = prepare(db.get(),
        "SELECT account FROM message_audience a WHERE message_id=?1 AND (?2=0 OR "
        "(EXISTS(SELECT 1 FROM group_members WHERE group_id=?2 AND user=a.account) "
        "AND ?3>COALESCE((SELECT after_id FROM group_join_boundary WHERE group_id=?2 AND user=a.account),0)))");
    sqlite3_bind_int64(accounts.get(),1,result.marker);
    sqlite3_bind_int64(accounts.get(),2,result.group);
    sqlite3_bind_int64(accounts.get(),3,id);
    int rc;
    while ((rc = sqlite3_step(accounts.get())) == SQLITE_ROW) result.audience.push_back(read_text(accounts.get(),0));
    if (rc != SQLITE_DONE) throw std::runtime_error("retract audience lookup failed");
    transaction.commit();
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
    Transaction transaction(db.get());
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
    transaction.commit();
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
    Transaction transaction(db.get());
    auto stmt = prepare(db.get(), "INSERT INTO groups(name,owner) VALUES(?,?)");
    sqlite3_bind_text(stmt.get(), 1, name.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("group write failed");
    group_id = sqlite3_last_insert_rowid(db.get());
    auto member = prepare(db.get(), "INSERT INTO group_members(group_id,user) VALUES(?,?)");
    sqlite3_bind_int64(member.get(), 1, group_id);
    sqlite3_bind_text(member.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(member.get()) != SQLITE_DONE) throw std::runtime_error("group owner write failed");
    transaction.commit();
    return SocialResult::ok;
}

SocialResult add_group_member(const std::string& path, std::int64_t group_id,
                              const std::string& owner, const std::string& member) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    Transaction transaction(db.get());
    if (!account_exists(db.get(), member)) return SocialResult::not_found;
    auto group = prepare(db.get(), "SELECT 1 FROM groups WHERE id=? AND owner=?");
    sqlite3_bind_int64(group.get(), 1, group_id);
    sqlite3_bind_text(group.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(group.get()) != SQLITE_ROW) return SocialResult::not_found;
    auto stmt = prepare(db.get(), "INSERT INTO group_members(group_id,user) VALUES(?,?)");
    sqlite3_bind_int64(stmt.get(), 1, group_id);
    sqlite3_bind_text(stmt.get(), 2, member.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) {
        if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return SocialResult::exists;
        throw std::runtime_error("group member write failed");
    }
    auto boundary = prepare(db.get(),
        "INSERT OR REPLACE INTO group_join_boundary SELECT ?,?,COALESCE(MAX(id),0) FROM chat_messages");
    sqlite3_bind_int64(boundary.get(), 1, group_id);
    bind_text(boundary.get(), 2, member);
    write_row(boundary.get());
    transaction.commit();
    return SocialResult::ok;
}

SocialResult remove_group_member(const std::string& path, std::int64_t group_id,
                                 const std::string& owner, const std::string& member) {
    if (owner == member) return SocialResult::invalid;
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    Transaction transaction(db.get());
    auto group = prepare(db.get(), "SELECT 1 FROM groups WHERE id=? AND owner=?");
    sqlite3_bind_int64(group.get(), 1, group_id);
    sqlite3_bind_text(group.get(), 2, owner.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(group.get()) != SQLITE_ROW) return SocialResult::not_found;
    auto stmt = prepare(db.get(), "DELETE FROM group_members WHERE group_id=? AND user=?");
    sqlite3_bind_int64(stmt.get(), 1, group_id);
    sqlite3_bind_text(stmt.get(), 2, member.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(stmt.get()) != SQLITE_DONE) throw std::runtime_error("group member delete failed");
    if (sqlite3_changes(db.get()) != 1) return SocialResult::not_found;
    auto pending = prepare(db.get(), "DELETE FROM pending_messages WHERE group_id=? AND recipient=?");
    sqlite3_bind_int64(pending.get(), 1, group_id);
    sqlite3_bind_text(pending.get(), 2, member.c_str(), -1, SQLITE_TRANSIENT);
    if (sqlite3_step(pending.get()) != SQLITE_DONE) throw std::runtime_error("group pending delete failed");
    transaction.commit();
    return SocialResult::ok;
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

std::vector<GroupBoundary> group_boundaries(const std::string& path, const std::string& user) {
    auto db = connect(path,SQLITE_OPEN_READONLY);
    auto stmt = prepare(db.get(),"SELECT b.group_id,b.after_id FROM group_join_boundary b "
        "JOIN group_members m ON m.group_id=b.group_id AND m.user=b.user WHERE b.user=? AND b.after_id>0");
    bind_text(stmt.get(),1,user);
    std::vector<GroupBoundary> result;
    int rc;
    while ((rc = sqlite3_step(stmt.get())) == SQLITE_ROW)
        result.push_back({sqlite3_column_int64(stmt.get(),0),sqlite3_column_int64(stmt.get(),1)});
    if (rc != SQLITE_DONE) throw std::runtime_error("group boundary lookup failed");
    return result;
}

GroupInfo get_group_info(const std::string& path, std::int64_t group_id, const std::string& user,
                         const std::string& after) {
    auto db = connect(path, SQLITE_OPEN_READONLY);
    auto info = prepare(db.get(), "SELECT g.name,g.owner,(SELECT count(*) FROM group_members WHERE group_id=g.id) "
                                 "FROM groups g JOIN group_members m ON m.group_id=g.id WHERE g.id=? AND m.user=?");
    sqlite3_bind_int64(info.get(),1,group_id);
    bind_text(info.get(),2,user);
    const int rc = sqlite3_step(info.get());
    if (rc == SQLITE_DONE) return {};
    if (rc != SQLITE_ROW) throw std::runtime_error("group lookup failed");
    GroupInfo result{read_text(info.get(),0),read_text(info.get(),1),sqlite3_column_int64(info.get(),2),{}};
    auto members = prepare(db.get(),"SELECT user FROM group_members WHERE group_id=? AND user>? ORDER BY user LIMIT 31");
    sqlite3_bind_int64(members.get(),1,group_id);
    bind_text(members.get(),2,after);
    int step;
    while ((step = sqlite3_step(members.get())) == SQLITE_ROW) result.members.push_back(read_text(members.get(),0));
    if (step != SQLITE_DONE) throw std::runtime_error("group members lookup failed");
    return result;
}

SocialResult rename_group(const std::string& path, std::int64_t group_id, const std::string& owner,
                          const std::string& name) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(),"UPDATE groups SET name=? WHERE id=? AND owner=?");
    bind_text(stmt.get(),1,name);
    sqlite3_bind_int64(stmt.get(),2,group_id);
    bind_text(stmt.get(),3,owner);
    write_row(stmt.get());
    return sqlite3_changes(db.get()) ? SocialResult::ok : SocialResult::not_found;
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
    auto stmt = prepare(db.get(), "SELECT p.id,p.group_id,p.sender,COALESCE(m.text,p.text),"
                                 "COALESCE(m.id,0),COALESCE(m.created_at,p.created_at) FROM pending_messages p "
                                 "LEFT JOIN chat_messages m ON m.id=p.message_id "
                                 "WHERE p.recipient=? ORDER BY p.id LIMIT ?");
    sqlite3_bind_text(stmt.get(), 1, recipient.c_str(), -1, SQLITE_TRANSIENT);
    sqlite3_bind_int(stmt.get(), 2, static_cast<int>(std::min(limit, 1000u)));
    std::vector<PendingMessage> result;
    while (sqlite3_step(stmt.get()) == SQLITE_ROW) {
        result.push_back({sqlite3_column_int64(stmt.get(), 0), sqlite3_column_int64(stmt.get(), 1),
                            read_text(stmt.get(), 2), read_text(stmt.get(), 3),
                            sqlite3_column_int64(stmt.get(), 4), sqlite3_column_int64(stmt.get(), 5)});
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
