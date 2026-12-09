#pragma once
#include <string>

enum class AuthResult { ok, exists, invalid };
enum class AccountAction { register_user, login, change_password };
// Called once at startup; each worker uses its own SQLite connection.
void initialize_accounts(const std::string& path);
AuthResult authenticate(const std::string& path, bool registering,
                        const std::string& user, const std::string& password);
AuthResult change_password(const std::string& path, const std::string& user,
                           const std::string& current_password, const std::string& new_password);
std::string create_token();
