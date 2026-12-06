# ChatOnline Android 客户端

此目录是独立的 Android Studio 工程，不编译 Linux 服务端。当前包含注册、登录、在线私聊和断线提示；不含后台推送、聊天历史或自动重连。退出页面或重建 Activity 时会关闭会话，密码和 token 不写入本机存储。

## 在 Windows 上运行

1. 用 Android Studio 打开本目录，准备 Android SDK Platform 36 和可运行 Android Gradle Plugin 的 JDK（17 或以上），同步 Gradle。
2. 连接 Android 7.0（API 24）或以上的手机，选择 app 并运行。命令行也可在本目录运行 `gradlew.bat :app:assembleDebug`；已有 ADB 设备时可运行 `gradlew.bat :app:installDebug`。
3. 启动 [Linux 服务端](../README.md)，在手机填写可达的服务器 IPv4 地址和对外端口。不要填写手机自己的回环地址。服务端证书的 IP SAN 必须包含手机填写的 IP。
4. 两台设备分别连接、注册、登录不同账号。一方填写另一方用户名并发送，另一方应看到发送人的用户名和正文。断开收件人后再发，发送方应看到离线提示。

正式构建使用系统信任链，不跳过证书校验。内网测试如使用私有 CA，可在测试设备安装该 CA 的**公钥证书**；只有 debug 构建额外信任用户安装的 CA，仍然校验服务器 IP。不要把服务端私钥复制到手机。

协议及错误码见 [协议说明](../docs/protocol.md)。
