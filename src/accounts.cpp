#include "accounts.hpp"

#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <sqlite3.h>
#include <algorithm>
#include <array>
#include <memory>
#include <stdexcept>

namespace {
using Db = std::unique_ptr<sqlite3, decltype(&sqlite3_close)>;
using Stmt = std::unique_ptr<sqlite3_stmt, decltype(&sqlite3_finalize)>;
using Salt = std::array<unsigned char, 16>;
using Digest = std::array<unsigned char, 32>;
constexpr int iterations = 600000;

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
}

void initialize_accounts(const std::string& path) {
    auto db = connect(path, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE);
    const char* sql = "CREATE TABLE IF NOT EXISTS accounts (name TEXT PRIMARY KEY NOT NULL,"
                      "salt BLOB NOT NULL, hash BLOB NOT NULL, rounds INTEGER NOT NULL)";
    if (sqlite3_exec(db.get(), sql, nullptr, nullptr, nullptr) != SQLITE_OK)
        throw std::runtime_error("account schema initialization failed");
}

AuthResult authenticate(const std::string& path, bool registering, const std::string& user,
                        const std::string& password) {
    auto db = connect(path, SQLITE_OPEN_READWRITE);
    auto stmt = prepare(db.get(), registering
        ? "INSERT INTO accounts(name,salt,hash,rounds) VALUES(?,?,?,?)"
        : "SELECT salt,hash,rounds FROM accounts WHERE name=?");
    auto* s = stmt.get();
    sqlite3_bind_text(s, 1, user.c_str(), -1, SQLITE_STATIC);
    Salt salt{};
    if (registering) {
        random_bytes(salt.data(), salt.size());
        auto hash = derive(password, salt, iterations);
        sqlite3_bind_blob(s, 2, salt.data(), salt.size(), SQLITE_TRANSIENT);
        sqlite3_bind_blob(s, 3, hash.data(), hash.size(), SQLITE_TRANSIENT);
        sqlite3_bind_int(s, 4, iterations);
        const int rc = sqlite3_step(s);
        if (rc == SQLITE_DONE) return AuthResult::ok;
        if (sqlite3_extended_errcode(db.get()) == SQLITE_CONSTRAINT_PRIMARYKEY) return AuthResult::exists;
        throw std::runtime_error("account write failed");
    }
    const int rc = sqlite3_step(s);
    if (rc == SQLITE_DONE) {
        derive(password, salt, iterations); // Avoid a cheap missing-user timing path.
        return AuthResult::invalid;
    }
    if (rc != SQLITE_ROW || sqlite3_column_bytes(s, 0) != static_cast<int>(salt.size())
        || sqlite3_column_bytes(s, 1) != 32) throw std::runtime_error("account data unavailable");
    std::copy_n(static_cast<const unsigned char*>(sqlite3_column_blob(s, 0)), salt.size(), salt.begin());
    const int rounds = sqlite3_column_int(s, 2);
    if (rounds <= 0 || rounds > 5000000) throw std::runtime_error("invalid account hash parameters");
    auto actual = derive(password, salt, rounds);
    return CRYPTO_memcmp(actual.data(), sqlite3_column_blob(s, 1), actual.size()) == 0
        ? AuthResult::ok : AuthResult::invalid;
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
