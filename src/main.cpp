#include "server.hpp"
#include "log.hpp"
#include <csignal>
#include <sys/stat.h>

int main(int argc, char** argv) {
    try {
        if (argc != 2) throw std::runtime_error("usage: chat-server <config.json>");
        umask(0077);
        std::signal(SIGPIPE, SIG_IGN);
        auto config = load_config(argv[1]);
        set_log_level(config.log_level);
        asio::io_context io;
        Server server(io, std::move(config));
        asio::signal_set signals(io, SIGINT, SIGTERM);
        signals.async_wait([&](asio::error_code ec, int) { if (!ec) server.stop(); });
        server.start();
        io.run();
        record(Level::info, "server_stopped");
    } catch (const std::exception& e) {
        record(Level::error, "server_failed", {{"reason",e.what()}});
        return 1;
    }
    return 0;
}
