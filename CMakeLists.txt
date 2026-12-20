cmake_minimum_required(VERSION 3.22)
project(ChatOnlineService VERSION 0.1.0 LANGUAGES CXX)

find_package(OpenSSL 1.1.1 REQUIRED)
find_package(SQLite3 REQUIRED)
find_package(Threads REQUIRED)
find_package(nlohmann_json 3.7 REQUIRED)
find_path(ASIO_INCLUDE_DIR asio.hpp)
if(NOT ASIO_INCLUDE_DIR)
    message(FATAL_ERROR "Missing standalone Asio headers (libasio-dev / asio-dev)")
endif()

add_library(chat-core STATIC src/config.cpp src/log.cpp src/accounts.cpp)
target_compile_features(chat-core PUBLIC cxx_std_17)
target_compile_options(chat-core PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(chat-core PUBLIC nlohmann_json::nlohmann_json
    PRIVATE OpenSSL::Crypto SQLite::SQLite3 Threads::Threads)
add_executable(chat-server src/main.cpp src/server.cpp src/session.cpp)
target_compile_options(chat-server PRIVATE -Wall -Wextra -Wpedantic)
target_compile_definitions(chat-server PRIVATE ASIO_STANDALONE)
target_include_directories(chat-server SYSTEM PRIVATE ${ASIO_INCLUDE_DIR})
target_link_libraries(chat-server PRIVATE chat-core OpenSSL::SSL Threads::Threads)
install(TARGETS chat-server RUNTIME DESTINATION bin)
install(PROGRAMS scripts/chat-online-db.py DESTINATION bin RENAME chat-online-db)

include(CTest)
if(BUILD_TESTING)
    find_package(GTest REQUIRED)
    add_executable(chat-unit tests/unit.cpp)
    target_include_directories(chat-unit PRIVATE src)
    target_link_libraries(chat-unit PRIVATE chat-core GTest::gtest_main)
    include(GoogleTest)
    gtest_discover_tests(chat-unit)
    find_package(Python3 REQUIRED COMPONENTS Interpreter)
    add_test(NAME chat-integration COMMAND ${Python3_EXECUTABLE}
        ${CMAKE_CURRENT_SOURCE_DIR}/tests/integration.py $<TARGET_FILE:chat-server>)
    add_test(NAME chat-db-tool COMMAND ${Python3_EXECUTABLE}
        ${CMAKE_CURRENT_SOURCE_DIR}/tests/db_tool.py)
    add_test(NAME chat-load-smoke COMMAND ${Python3_EXECUTABLE}
        ${CMAKE_CURRENT_SOURCE_DIR}/tests/load_rehearsal.py $<TARGET_FILE:chat-server>
        --clients 4 --messages 9 --idle-seconds 0 --attachment-kib 8)
    set_tests_properties(chat-integration PROPERTIES TIMEOUT 180)
    set_tests_properties(chat-load-smoke PROPERTIES TIMEOUT 90)
endif()
