# ChatOnline Android 客户端

此目录是独立的 Android Studio 工程，不编译 Linux 服务端。配合新版服务端支持历史分页、草稿和待发箱、断线补拉、私聊回执、聊天室管理及附件；连接旧服务端时禁用未协商功能。账号和服务器分别隔离本机 SQLite 数据。请求 token 和自动重连使用的凭据只保留在当前登录会话内存中；重启应用后须重新登录，可选的加密记住密码仍只用于预填。

- 从「聊天室」创建群、查看成员，房主可管理成员和改名。打开聊天可加载更早历史；向上翻阅时，新消息不会把列表拉到底部。
- 私聊和群聊顶部的「搜索」可查找当前会话已加载的消息。点结果会定位并标出原消息；点「回到最新」可返回聊天底部。要搜索更早的记录，请先加载相应的历史页。
- 重新登录后，「消息」也会找回只有草稿或待发消息的会话，包括尚未成功发送过消息的私聊。只显示当前账号和服务器的数据；没有活动的群组仍可在「聊天室」找到。
- 待发消息会区分「等待发送」「发送中」「结果待确认」和「发送失败」。未在发送中的条目可移出待发箱；这只会停止本机发送或重试，不会撤回一条可能已经提交的消息。升级前的旧待发记录会保留，并按可能已经尝试发送处理。
- 长按消息可复制、引用到输入框、转发文本、本机删除，或撤回自己用新服务端发送的消息。引用是文本引用，不是可跳转的消息链接。
- 编辑区按「＋」选图片或文件，单文件最多 5 MiB。上传完成后消息进入持久待发箱。长按有附件的消息可保存文件，传输中断需重新选择文件。
- 在「我」中打开消息通知。通知仅在进程仍存活且 TLS 连接有效时可用；进程被系统终止或服务断开期间的消息在下次登录补拉。

## 在 Windows 上运行

1. 用 Android Studio 打开本目录，准备 Android SDK Platform 36 和可运行 Android Gradle Plugin 的 JDK（17 或以上），同步 Gradle。
2. 连接 Android 7.0（API 24）或以上的手机，选择 app 并运行。命令行也可在本目录运行 `gradlew.bat :app:assembleDebug`；已有 ADB 设备时可运行 `gradlew.bat :app:installDebug`。
3. 启动 [Linux 服务端](../README.md)。客户端使用固定的公网地址 `139.199.83.216:8888` 并会自动连接；服务端证书的 IP SAN 必须包含该公网 IP。服务端自身仍监听内网地址 `10.1.0.4:8888`。
4. 两台设备分别连接、登录不同账号。一方点击“新建私聊”，输入另一方用户名并发送；另一方应看到新会话和未读数，打开会话后可以回复。断开收件人的全部连接后再发，服务端写入待取表并返回 `queued`；收件人重新登录后检查补发和历史。

正式构建使用系统信任链，不跳过证书校验。内网测试如使用私有 CA，可在测试设备安装该 CA 的**公钥证书**；只有 debug 构建额外信任用户安装的 CA，仍然校验服务器 IP。不要把服务端私钥复制到手机。

## 发布候选构建与升级

Android 发布候选为 `1.0.0-rc.3`（`versionCode 6`），包名仍是 `org.chatonline.client`。普通 `:app:assembleRelease` 生成 `app/build/outputs/apk/release/app-release-unsigned.apk`，不能直接安装。CI 检查 Debug 和未签名 Release，不需要发布密钥。

生成可安装的正式签名包时，由本地安全存储或 CI Secret 注入以下环境变量，不要写入仓库，也不要作为命令行参数传入：

| 环境变量 | 用途 |
| --- | --- |
| `CHAT_RELEASE_STORE_FILE` | 发布 keystore 的绝对路径 |
| `CHAT_RELEASE_STORE_PASSWORD` | keystore 密码 |
| `CHAT_RELEASE_KEY_ALIAS` | 发布密钥别名 |
| `CHAT_RELEASE_KEY_PASSWORD` | 发布密钥密码 |

在 Android 工程目录运行：

```powershell
.\gradlew.bat :app:assembleRelease -PchatReleaseSigning=true --no-configuration-cache
```

Linux 上将 `.\gradlew.bat` 替换为 `./gradlew`。开启签名后，任何缺失的配置都会使构建失败，不会退回调试签名或静默生成未签名包。构建结果为 `app/build/outputs/apk/release/app-release.apk`；发布前使用 Android SDK 的 `apksigner verify --print-certs` 检查证书指纹。

覆盖安装要求包名不变、使用与已安装版本相同的发布签名，并提高版本号。已安装的 Debug 包通常不能被正式签名 APK 直接覆盖，卸载又会清除本地数据；不要通过卸载来代替升级验收。请在测试设备上用同一签名先装旧版，留存草稿和待发消息，再覆盖安装候选包，检查数据是否仍在，随后再做真机收发回归。

协议及错误码见 [协议说明](../docs/protocol.md)。
