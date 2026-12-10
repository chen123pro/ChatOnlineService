#!/usr/bin/env bash

set -Eeuo pipefail

project_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
server_binary="${CHAT_SERVER_BIN:-${project_root}/build/chat-server}"
config_file="${CHAT_SERVER_CONFIG:-${project_root}/run/server.json}"

if [[ ! -x "${server_binary}" ]]; then
    printf 'server binary not found or not executable: %s\n' "${server_binary}" >&2
    printf 'Build it first, for example: cmake --build %s --parallel 2\n' "${project_root}/build" >&2
    exit 1
fi

if [[ ! -r "${config_file}" ]]; then
    printf 'server configuration not found or not readable: %s\n' "${config_file}" >&2
    exit 1
fi

server_binary="$(readlink -f -- "${server_binary}")"
config_file="$(readlink -f -- "${config_file}")"
config_dir="$(dirname -- "${config_file}")"

if ! command -v python3 >/dev/null 2>&1; then
    printf 'python3 is required to read the server listen address and port\n' >&2
    exit 1
fi

if ! command -v ss >/dev/null 2>&1; then
    printf 'ss is required to find an existing server on the configured address and port\n' >&2
    exit 1
fi

listen_endpoint="$(python3 - "${config_file}" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as config_file:
    config = json.load(config_file)

print(config["listen_ip"], config["listen_port"])
PY
)"
read -r listen_ip listen_port <<<"${listen_endpoint}"
target_command="${server_binary} ${config_file}"

is_target_process() {
    local process_pid="$1"
    [[ -r "/proc/${process_pid}/cmdline" ]] || return 1
    [[ "$(tr '\0' ' ' < "/proc/${process_pid}/cmdline" | sed 's/ $//')" == "${target_command}" ]]
}

listening_pids="$(ss -ltnpH "src ${listen_ip}:${listen_port}" 2>/dev/null \
    | grep -oE 'pid=[0-9]+' \
    | cut -d= -f2 \
    | sort -u || true)"

for process_pid in ${listening_pids}; do
    if ! is_target_process "${process_pid}"; then
        printf 'refusing to stop an unknown process on %s:%s (pid %s)\n' \
            "${listen_ip}" "${listen_port}" "${process_pid}" >&2
        exit 1
    fi

    printf 'stopping previous server (pid %s) on %s:%s\n' \
        "${process_pid}" "${listen_ip}" "${listen_port}"
    kill -TERM "${process_pid}"

    for ((attempt = 0; attempt < 50; attempt++)); do
        is_target_process "${process_pid}" || break
        sleep 0.1
    done

    if is_target_process "${process_pid}"; then
        printf 'server did not stop gracefully; forcing it to exit (pid %s)\n' "${process_pid}" >&2
        kill -KILL "${process_pid}"
    fi
done

cd -- "${config_dir}"
exec "${server_binary}" "${config_file}"