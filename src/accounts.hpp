#pragma once
#include <string>

enum class AuthResult { ok, exists, invalid };
// Called once at startup; each worker uses its own SQLite connection.
void initialize_accounts(const std::string& path);
AuthResult authenticate(const std::string& path, bool registering,
                        const std::string& user, const std::string& password);
std::string create_token();
