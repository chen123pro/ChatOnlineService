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

CTest 包含 GoogleTest 单元测试、备份工具测试、Python TLS 集成测试和小规模负载冒烟测试。TLS 测试使用临时证书、临时数据库和本机网卡上的临时端口，不需要正式部署配置；其中包含在线备份后启动独立数据库副本，以及旧库恢复后升级两项演练。多网卡或无默认路由时，用 `CHAT_TEST_IP=<本机真实IPv4> ctest --test-dir build --output-on-failure` 指定测试网卡。只构建服务端时可传 `-DBUILD_TESTING=OFF`，无需 GoogleTest 和 Python；备份工具运行时仍需要 Python 3（标准库即可）。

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

若未出现 `server_ready`，先看 `server_failed.reason`，核对网卡、端口占用、证书/私钥和数据库目录权限。若手机无法登录，先检查网络和证书链，再按 `conn` 关联 `login`、`authorization_denied`、`disconnected`。账户库应使用 SQLite 在线备份或停服备份；其中包含账号、社交关系、聊天历史和待取消息，备份应按敏感数据保护。在线状态和会话 token 不持久化。

## 目标机验收

先运行 [CI 验证流程](../.github/workflows/verify.yml)中的 Linux 和 Android 检查。再用两台真机双向私聊、第三个独立账号验证隔离；验证两台设备同账号登录、收件人全部断线后的补拉、移出群后的访问、撤回和附件。重启服务，确认原账号可重登、旧 token 无效、journal 能找到本次启停记录。记录 APK、构建提交、系统版本和未覆盖项。

### 备份、恢复与升级

安装服务时会同时安装 `chat-online-db`。以下示例假设 `accounts_db` 指向 `/var/lib/chat-online/accounts.db`；自定义部署请使用配置中的实际路径。

```sh
sudo install -d -m 0700 -o chat-online -g chat-online /var/lib/chat-online/backups
db=/var/lib/chat-online/accounts.db
backup="/var/lib/chat-online/backups/accounts-$(date -u +%Y%m%dT%H%M%SZ).db"
sudo -u chat-online /usr/local/bin/chat-online-db backup "$db" "$backup"
sudo -u chat-online /usr/local/bin/chat-online-db verify "$backup"
sudo -u chat-online /usr/local/bin/chat-online-db restore "$backup" /var/lib/chat-online/accounts-rehearsal.db
```

- **在线备份**：使用 SQLite Backup API 生成包含已提交 WAL 数据的独立数据库文件，包含账号、历史、附件、发送意图、撤回和回执；不需要复制 `-wal` 或 `-shm`。工具通过完整性检查后才发布文件，在 Linux 上新文件权限为 0600。目标目录须已存在并支持硬链接；如果目标文件或 SQLite 伴生文件已存在，工具拒绝写入。
- **恢复演练**：使用独立配置、不同端口和恢复后的新数据库路径启动服务。验证登录、好友、群组、历史、撤回、附件和旧发送标识重试。备份保留原样；启动新版服务迁移的是恢复副本，不是备份文件。
- **正式升级与回退**：先演练，再停止旧实例写入并做一份停服快照；然后部署新版服务端，启动并核对数据后再升级 Android。服务启动时创建缺失表及待取历史引用列，旧客户端可继续使用未扩展的 v1。需要切换恢复库时，先停服务并保留现库，然后修改配置的 `accounts_db` 指向验证过的新文件；不要覆盖旧路径。旧快照不包含备份后写入的新消息，已使用附件或撤回后优先前滚。

### 本机负载演练

在目标型号机器上使用待发布的 Linux 二进制，从仓库根目录运行：

```sh
python3 tests/load_rehearsal.py build/chat-server --clients 8 --messages 80 \
  --idle-seconds 5 --attachment-kib 128 > load-report.json
```

脚本启动自己的 TLS 服务进程，只使用临时端口、证书、账号和数据库。不指定目标服务器；如需选择本机网卡，沿用 `CHAT_TEST_IP`。客户端数为 2–8，初次注册、登录和集中重连都遵守现有单 IP 鉴权限制。

报告包含空闲后并发 ping、环形并发私聊、群发扇出、附件上传与下载，以及离线后的分页补拉。每个阶段记录总用时、吞吐量、样本数和 p50/p95/p99 延迟；私聊和群发的延迟是**发送确认**，收件正确性另按消息 ID、顺序和内容核对。重连延迟从建立 TLS 连接计至补拉完成，不含提前造出的离线消息。发现错误时保留已完成阶段，标明失败阶段并以非零状态退出。记录机器配置、系统版本、提交号和参数后再比较结果；此演练用于回归对比，不代表生产容量或跨网延迟。

正式发布仍需单独的 Android 发布签名、真机验收和目标机负载记录。调试 APK 用于联调；证书与签名密钥不进入 Git。
