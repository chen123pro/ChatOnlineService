#include "accounts.hpp"
#include "config.hpp"
#include "log.hpp"
#include <gtest/gtest.h>
#include <algorithm>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <set>

class AccountsTest : public ::testing::Test {
protected:
    void SetUp() override {
        char pattern[] = "/tmp/chat-unit-XXXXXX";
        const char* dir = mkdtemp(pattern);
        ASSERT_NE(dir, nullptr);
        directory = dir;
        path = (directory / "accounts.db").string();
        initialize_accounts(path);
    }
    void TearDown() override {
        if (!directory.empty()) std::filesystem::remove_all(directory);
    }
    std::filesystem::path directory;
    std::string path;
};

TEST_F(AccountsTest, DuplicateRegistrationDoesNotReplacePassword) {
    EXPECT_EQ(authenticate(path, true, "alice", "first password"), AuthResult::ok);
    EXPECT_EQ(authenticate(path, true, "alice", "different password"), AuthResult::exists);
    initialize_accounts(path);
    EXPECT_EQ(authenticate(path, false, "alice", "first password"), AuthResult::ok);
    EXPECT_EQ(authenticate(path, false, "alice", "different password"), AuthResult::invalid);
}

TEST_F(AccountsTest, UnknownUserCannotLogin) {
    EXPECT_EQ(authenticate(path, false, "unknown", "unknown password"), AuthResult::invalid);
}

TEST_F(AccountsTest, FriendshipsAndGroupsSurviveReinitialization) {
    ASSERT_EQ(authenticate(path, true, "alice", "alice password"), AuthResult::ok);
    ASSERT_EQ(authenticate(path, true, "bob", "bob password"), AuthResult::ok);
    EXPECT_EQ(add_friend(path, "alice", "bob"), SocialResult::ok);
    EXPECT_EQ(add_friend(path, "bob", "alice"), SocialResult::exists);
    EXPECT_EQ(list_friends(path, "alice"), std::vector<std::string>({"bob"}));

    std::int64_t group = 0;
    EXPECT_EQ(create_group(path, "alice", "friends", group), SocialResult::ok);
    ASSERT_GT(group, 0);
    EXPECT_EQ(add_group_member(path, group, "alice", "bob"), SocialResult::ok);
    EXPECT_EQ(add_group_member(path, group, "alice", "bob"), SocialResult::exists);
    EXPECT_EQ(list_groups(path, "bob"), std::vector<std::string>({"1:friends"}));

    initialize_accounts(path);
    EXPECT_EQ(list_friends(path, "bob"), std::vector<std::string>({"alice"}));
    EXPECT_EQ(list_groups(path, "alice"), std::vector<std::string>({"1:friends"}));
}

TEST_F(AccountsTest, PendingMessagesAreStoredAndRemovedAfterDelivery) {
    ASSERT_EQ(authenticate(path, true, "alice", "alice password"), AuthResult::ok);
    ASSERT_EQ(authenticate(path, true, "bob", "bob password"), AuthResult::ok);
    store_pending_message(path, "bob", "alice", 0, "hello while offline");
    auto pending = load_pending_messages(path, "bob", 100);
    ASSERT_EQ(pending.size(), 1u);
    EXPECT_EQ(pending.front().group_id, 0);
    EXPECT_EQ(pending.front().sender, "alice");
    EXPECT_EQ(pending.front().text, "hello while offline");
    EXPECT_TRUE(remove_pending_message(path, pending.front().id, "bob"));
    EXPECT_TRUE(load_pending_messages(path, "bob", 100).empty());
}

TEST(Token, UsesDistinct256BitValues) {
    std::set<std::string> tokens;
    for (int i = 0; i < 16; ++i) {
        auto token = create_token();
        EXPECT_EQ(token.size(), 64u);
        EXPECT_EQ(token.find_first_not_of("0123456789abcdef"), std::string::npos);
        EXPECT_TRUE(tokens.insert(token).second);
    }
}

TEST(Config, MissingFileDoesNotFallBackToDefaults) {
    EXPECT_THROW(load_config("/dev/null/no-config.json"), std::runtime_error);
}

TEST(Log, FiltersLevelsAndEscapesMultilineFields) {
    set_log_level("warn");
    testing::internal::CaptureStderr();
    record(Level::info, "hidden");
    record(Level::warn, "example", {{"reason","line1\nline2"}});
    const auto output = testing::internal::GetCapturedStderr();
    set_log_level("info");
    EXPECT_EQ(std::count(output.begin(), output.end(), '\n'), 1);
    auto entry = nlohmann::json::parse(output);
    EXPECT_EQ(entry["level"], "warn");
    EXPECT_EQ(entry["event"], "example");
    EXPECT_EQ(entry["reason"], "line1\nline2");
}

TEST(Log, RejectsInvalidLevel) {
    EXPECT_THROW(set_log_level("silent"), std::runtime_error);
}
