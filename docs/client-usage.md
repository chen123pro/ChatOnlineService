# ChatOnline 客户端使用教程

本文适用于当前首版客户端：Linux 服务端监听 TLS TCP，Android 客户端使用按行分帧的 JSON 协议。客户端不支持明文 TCP、WebSocket、HTTP，也不会自动重连。

## 1. 先确认服务端

在服务端执行：

```sh
cd /path/to/ChatOnlineService
ss -ltnp | grep ':8888'
```

应看到服务监听在配置中的地址和端口。当前这台服务器的配置是 `10.1.0.4:8888`，其中 `10.1.0.4` 是内网网卡地址，不是手机应该填写的地址。云服务器存在公网 NAT 时：

- 服务端 `listen_ip` 填本机真实内网地址，例如 `10.1.0.4`；
- 手机填写云平台映射后的公网 IP，例如当前证书使用的 `139.199.83.216`；
- 云安全组、主机防火墙和 NAT 都必须放行同一个 TCP 端口 `8888`。

服务端必须在修改配置后重启：

```sh
sudo systemctl restart chat-online
sudo systemctl status chat-online --no-pager
```

前台运行时也可以直接观察日志：

```sh
journalctl -u chat-online -f -o cat
```

看到 `server_ready` 才表示服务已成功启动。看到 `tls_handshake_failed` 表示手机已经到达 TCP 端口，但 TLS 握手没有完成，不是普通的“端口未启动”。

## 2. 验证端口和证书

在另一台能访问服务器的 Linux/macOS 主机执行。把地址替换成手机实际要使用的公网 IP：

```sh
nc -vz 139.199.83.216 8888
openssl s_client -connect 139.199.83.216:8888 \
  -servername 139.199.83.216 \
  -CAfile server.crt \
  -verify_ip 139.199.83.216 \
  -verify_return_error </dev/null
```

第二条命令最后应出现 `Verify return code: 0 (ok)`。如果 `nc` 失败，先处理公网端口、安全组、防火墙或 NAT；如果 `nc` 成功但证书校验失败，检查证书的 IP SAN：

```sh
openssl x509 -in server.crt -noout -subject -issuer -dates -ext subjectAltName
```

手机填写的 IP 必须出现在 `Subject Alternative Name` 的 `IP Address` 中。不能只看证书的 `CN`，也不能填写证书没有覆盖的域名或 IP。

## 3. 构建和安装 Android 客户端

用 Android Studio 打开 `android-client` 目录，使用 JDK 17 或更高版本，并安装 Android SDK Platform 36。连接 Android 7.0（API 24）或更高版本的设备后运行 `app` 的 **debug** 变体。

Linux 命令行构建可使用：

```sh
cd android-client
bash ./gradlew :app:assembleDebug
```

如果 `gradlew` 已有可执行权限，也可以使用 `./gradlew :app:assembleDebug`。APK 通常位于 `app/build/outputs/apk/debug/app-debug.apk`。

当前 debug 客户端会额外信任 `app/src/debug/res/raw/server_cert.pem` 和设备用户安装的 CA，但仍会校验服务器 IP。这个证书必须和服务端当前证书一致；更换证书后要同步更新 debug 证书并重新安装 APK。正式构建使用系统信任链，生产环境应使用受系统信任的 CA 证书，不要把服务端私钥复制到手机。

## 4. 在手机中填写连接参数

按下面顺序操作：

1. `服务器 IPv4 地址` 填公网 IP，例如 `139.199.83.216`，不要填 `127.0.0.1`、`localhost` 或服务端内网 IP `10.1.0.4`，除非手机和服务器确实在同一内网且该地址可路由。
2. `对外端口` 填公网映射端口。若没有端口映射，就是 `8888`。
3. 点击“连接”，状态应变为“已加密连接，请登录”。
4. 输入用户名和至少 12 个字符的密码，先注册，再登录。
5. 两台设备分别登录不同账号。一台填写另一台的用户名并发送消息。

密码只在内存中使用，账号写入服务端 SQLite；消息正文、token、在线状态不会持久化。客户端退出页面后会关闭连接，也不会后台推送或自动重连。

## 5. 按服务端日志定位失败

```sh
journalctl -u chat-online --since '10 minutes ago' -o cat
```

根据最后一条事件判断：

| 日志现象 | 含义和处理 |
| --- | --- |
| 没有新的 `conn` | 请求没有到达该进程。检查手机地址、端口、云安全组、防火墙、NAT 和服务是否监听。 |
| `tls_handshake_failed` | TCP 已到达，但 TLS 失败。检查 APK 是否为 debug、证书是否受信任、证书 IP SAN 是否包含手机填写的 IP；日志中的 `reason` 可提供 OpenSSL 的具体原因。 |
| `connected` 后马上 `read_ended` | TLS 已成功，客户端随后主动关闭或进程被系统回收。检查 Android 客户端界面状态和 logcat。 |
| `connected` 但没有 `login` | 客户端尚未发送登录 JSON，或请求没有以换行符结尾。使用本项目客户端时检查手机日志和连接状态。 |
| `login` 的 `result` 为 `invalid_credentials` | 网络和 TLS 已正常，检查用户名和密码。 |
| `login` 的 `result` 为 `already_online` | 账号已有连接，先关闭另一台设备上的旧会话。 |

手机端可用以下命令查看异常，需先启用 USB 调试并连接 ADB：

```sh
adb logcat -c
adb logcat | grep -E 'AndroidRuntime|chatonline|SSL|Conscrypt|拒绝|失败|超时'
```

客户端现在会把常见错误区分为“端口不可达”“连接超时”和“TLS 握手失败”。其中 TLS 握手失败通常意味着证书校验、证书 IP SAN 或 APK 变体不匹配。

## 6. 当前环境的结论

当前服务端已监听 `10.1.0.4:8888`，本机 TCP 端口可达；服务端证书的 IP SAN 包含 `139.199.83.216` 和 `10.1.0.4`，debug 客户端内置证书与服务端证书一致。已有日志同时出现过 `tls_handshake_failed` 和成功的 `connected`，所以服务端并非完全不可连接。

优先检查手机是否填写了公网地址和正确的对外端口，以及安装的是否是 debug APK。若服务端新增的 `tls_handshake_failed.reason` 显示证书校验错误，则按第 2、3 节更新证书或 APK；若完全没有新的连接日志，则按第 1、5 节检查公网链路。