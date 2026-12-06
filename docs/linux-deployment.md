# Linux 单节点部署与验收

以下示例适用于使用 systemd 的 Linux 服务器。源码可以在 Windows 编辑，服务端在 Linux 构建，不能把 Android APK 或 Windows 可执行文件当作服务端部署。下列命令在仓库根目录运行。

## 构建与测试

Ubuntu 22.04 或更高版本可使用以下依赖：

```sh
sudo apt-get install build-essential cmake libasio-dev libssl-dev libsqlite3-dev nlohmann-json3-dev libgtest-dev python3 openssl
cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build --parallel 2
ctest --test-dir build --output-on-failure
```

CTest 包含 GoogleTest 单元测试及独立的 Python TLS 集成测试。集成测试使用临时证书、临时数据库和本机网卡上的临时端口，不需要正式部署配置。多网卡或无默认路由时，用 `CHAT_TEST_IP=<本机真实IPv4> ctest --test-dir build --output-on-failure` 指定测试网卡。只构建服务端时可传 `-DBUILD_TESTING=OFF`，无需 GoogleTest 和 Python。

## 安装和配置

1. 运行 `sudo cmake --install build --prefix /usr/local`。首次部署时创建专用系统账号：`sudo useradd --system --user-group --no-create-home --shell /usr/sbin/nologin chat-online`。
2. 创建配置目录：`sudo install -d -m 0750 -o root -g chat-online /etc/chat-online`。首次部署时将 [配置模板](../config/server.example.json) 复制为 `/etc/chat-online/server.json`；升级时保留现场配置。
3. 用 `ip -4 addr show scope global` 确认网卡地址，填写 `listen_ip` 和实际 `listen_port`。服务端不接受回环、通配或非本机地址，缺少配置不会改用默认值。相对文件路径相对于配置文件目录解析。
4. 将证书链和 PEM 私钥放到配置指定的位置，并使服务账号可读（私钥属主 root、属组 chat-online，模式 0640）。证书的 IP SAN 应覆盖客户端实际使用的 IP；NAT 场景下该 IP 可能不同于内网监听地址。证书更新后重启服务。只对预期客户端网络开放选定的 TCP 端口。
5. 安装 [systemd 单元](../deploy/chat-online.service) 并启动。服务以非 root 用户运行，systemd 自动创建可写状态目录，SQLite 账户库默认保存在其中：

```sh
sudo install -m 0644 deploy/chat-online.service /etc/systemd/system/chat-online.service
sudo systemctl daemon-reload
sudo systemctl enable --now chat-online
systemctl status chat-online
ss -ltn
```

## 日志和故障定位

每条应用日志是单行 JSON，包含 UTC 时间 `ts`、级别 `level` 和稳定事件名 `event`。连接事件还带进程内连接编号 `conn`；使用启动时间或 systemd invocation ID 区分不同进程。默认 info 记录启动、连接、鉴权结果及停止；warn 记录拒绝或限流，error 记录监听或持久化故障。debug 额外记录私聊路由结果，不记录聊天正文。日志不输出密码、token 或私钥。配置文件的 `log_level` 支持 debug、info、warn、error，重启后生效。

```sh
journalctl -u chat-online -f -o cat
journalctl -u chat-online --since today -p warning
journalctl -u chat-online -o cat --since '1 hour ago' | jq -Rc 'fromjson? | select(.conn == 7)'
```

前台运行写 stderr；systemd 部署将级别映射到 journal 的 priority。日志的持久化、轮转、压缩和磁盘上限由 journald 管理，不由应用重复写文件；按主机保留策略配置 `Storage=persistent`、`SystemMaxUse` 和 `MaxRetentionSec`，用 `journalctl --disk-usage` 检查占用。journal 自身的限流可能丢弃高频日志，不应把 debug 路由记录当作可靠送达凭据。

若未出现 `server_ready`，先看 `server_failed.reason`，核对网卡、端口占用、证书/私钥和数据库目录权限。若手机无法登录，先检查网络和证书链，再按 `conn` 关联 `login`、`authorization_denied`、`disconnected`。账户备份应使用 SQLite 在线备份或停服备份；消息、在线状态和会话 token 都不持久化。

## 目标机验收

先运行 CTest，再用两台设备双向私聊、第三个登录账号验证隔离，断开一端后确认另一端收到离线结果。重启服务，确认原账号可以重新登录、旧 token 无效、journal 中可以找到本次启停记录。真实网络、移动设备信任链、日志保留和目标负载仍须在部署环境实测。
