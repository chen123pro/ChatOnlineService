# ChatOnline Android 客户端

此目录是独立的 Android Studio 工程，不编译 Linux 服务端。0.3 支持密码显示、可选的本机加密记住密码，以及登录后修改密码（需新版服务端）。消息、草稿、未读数和 token 只保存在当前会话的内存中；退出登录、断线或重建 Activity 时会清空。不提供后台推送、离线投递或自动重连。

## 在 Windows 上运行

1. 用 Android Studio 打开本目录，准备 Android SDK Platform 36 和可运行 Android Gradle Plugin 的 JDK（17 或以上），同步 Gradle。
2. 连接 Android 7.0（API 24）或以上的手机，选择 app 并运行。命令行也可在本目录运行 `gradlew.bat :app:assembleDebug`；已有 ADB 设备时可运行 `gradlew.bat :app:installDebug`。
3. 启动 [Linux 服务端](../README.md)。客户端使用固定的公网地址 `139.199.83.216:8888` 并会自动连接；服务端证书的 IP SAN 必须包含该公网 IP。服务端自身仍监听内网地址 `10.1.0.4:8888`。
4. 两台设备分别连接、登录不同账号。一方点击“新建私聊”，输入另一方用户名并发送；另一方应看到新会话和未读数，打开会话后可以回复。断开收件人后再发，发送方应看到离线提示，且输入内容应保留。

正式构建使用系统信任链，不跳过证书校验。内网测试如使用私有 CA，可在测试设备安装该 CA 的**公钥证书**；只有 debug 构建额外信任用户安装的 CA，仍然校验服务器 IP。不要把服务端私钥复制到手机。

协议及错误码见 [协议说明](../docs/protocol.md)。
