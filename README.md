# ChatOnlineService

ChatOnlineService 是一个用 C++ 从零开发的即时通讯服务端程序，目标运行环境为 **Linux 服务器**。第一个可运行版本的目标是让两个用户登录同一台服务器并互发文本消息；后续再支持好友、群聊、离线消息和多端在线状态。

**当前状态：单节点服务端 + Android 客户端 0.5。** Linux 服务端支持 TLS 注册与登录、连接级 token、在线私聊、好友关系、群组成员管理、离线消息和多连接广播。[Android 客户端](android-client/README.md) 提供会话列表、未读数、私聊、好友和群组管理、心跳保活，以及可选的本机加密记住密码。账号、好友、群组关系和待取消息持久化；聊天正文仍不作为历史记录保存。

## 从开发到联调

| 任务 | 入口 |
| --- | --- |
| 在 Windows 开发 Android 客户端 | 用 Android Studio 打开 [android-client](android-client/)，构建 APK；不需要在 Windows 安装服务端 |
| 在 Linux 编译、测试并部署 | [Linux 部署与验收](docs/linux-deployment.md)：CMake、GoogleTest、TLS 集成测试、systemd 和 journal 日志 |
| 配置真实 IP 和端口 | 复制 [配置模板](config/server.example.json)，填写服务器网卡 IPv4、监听端口、证书和数据库路径 |
| Android 客户端连接与排障 | [客户端使用教程](docs/client-usage.md)：公网地址、TLS 证书、安装和日志判断 |
| 接入其他客户端 | [协议 v1](docs/protocol.md)：请求、推送事件、错误码以及“进入发送队列”的语义 |

## 第一条消息如何送达

首版采用**单进程、分模块**的架构。以用户 A 给在线用户 B 发私信为例：

1. **接入（gateway）**：A 登录后，接入模块将连接与已验证的用户身份关联。收到私信时，它从连接中取得发送方身份，从请求中读取收件人 B。
2. **路由（chat）**：聊天模块向状态模块（status）查询 B 的在线会话，决定消息应交给哪个连接。状态模块负责维护用户与活跃会话的对应关系。
3. **投递（gateway）**：接入模块通过 B 的连接发送消息。若 B 不在线，最初的在线私聊版本向 A 返回明确结果，而不报告投递成功；离线存储与拉取见后续里程碑。

以上是职责而非独立进程：[连接和协议处理](src/session.cpp)负责 TLS、鉴权后的请求和发送队列，[服务端](src/server.cpp)维护在线表并调度鉴权线程，[账户模块](src/accounts.cpp)负责密码派生和持久化。[配置](src/config.cpp)与[日志](src/log.cpp)独立，便于单元测试。

## 技术选择：方向与待定项

| 事项 | 当前取向 | 选择依据或待定问题 |
| --- | --- | --- |
| 服务架构 | 自研模块化单体，不直接 fork 参考项目 | 优先验证单节点路由正确性；出现实测瓶颈后再决定是否拆分服务 |
| 网络与传输 | standalone Asio + OpenSSL，TCP 上使用 TLS 1.2 或更高版本 | 单个异步 I/O 循环维护在线路由，耗时的密码派生和数据库访问交给有上限的工作队列 |
| 消息格式 | v1 使用按行分帧的 UTF-8 JSON | 便于首版联调；后续引入 Protobuf 需版本协商，不能直接改变 v1 帧格式 |
| 数据存储 | SQLite 保存账号、独立盐、PBKDF2-HMAC-SHA256 派生值及迭代次数 | 首版不依赖外部数据库；MySQL 关系数据和 Redis 跨节点通知仍是后续规划 |
| 语言与构建 | C++17、CMake、GoogleTest | Android 子工程独立使用 Java 和 Gradle |
| 跨节点通信 | 拆分时再评估 Asio 与 gRPC | 先确定在线路由和故障处理需求，不把分布式组件列为首版依赖 |

### 监听地址与客户端连接地址

**服务端必须在启动时从配置文件读取监听 IP 和端口**，并使用这两个值建立监听。部署和联调时，配置文件中的 IP 必须是 Linux 服务器网卡上实际分配的地址，端口填写该服务使用的监听端口。两项均不得硬编码；更换服务器或端口时，修改配置文件并重启服务即可，无需重新编译。

同一内网中，客户端直接连接服务器的内网 IP 和监听端口。若云服务器的公网 IP 通过 NAT 映射到内网网卡，服务端仍绑定网卡上的内网 IP，外网客户端则连接映射后的公网 IP 和对外端口。

## 开发路线与验收

M1 至 M5 的核心链路已有实现和自动化用例，目标机部署后可按下表复验；M6 仍为规划。

| 里程碑 | 如何验证 |
| --- | --- |
| M1 · 连接与鉴权 | 测试客户端可注册并登录；有效 token 能关联用户会话，无效 token 不能访问聊天功能。 |
| M2 · 在线私聊 | A、B 登录后可以互发文本，第三个用户不会收到消息；向不在线的用户发送时，发送方得到明确结果。 |
| M3 · 好友与群组 | 可添加或删除好友、创建群组并管理成员；服务重启后，从 MySQL 读取的关系与重启前一致。 |
| M4 · 群聊投递 | 群消息送达应接收的在线成员，非成员不会收到；为离线成员保留待取消息。 |
| M5 · 离线与多端 | 离线期间的消息可在重新登录后拉取；未读数与会话状态一致。心跳超时后清理失效会话，不误删同一用户的其他有效连接。 |
| M6 · 跨节点路由 | 当压测表明单节点连接数或吞吐成为瓶颈时，再引入节点注册与状态路由；连接到不同节点的两个用户仍能互发消息。 |

当前优先保证**消息发给正确的人、在线状态与实际连接一致**，不以“百万并发”为验收指标。音视频通话等富媒体能力不在当前范围，文件传输也不作为首版聊天链路的前置条件。

## Git 提交规范

本仓库采用 Conventional Commits。标题说明**改了什么**，正文必须写清**提交原因、影响范围和自测结果**。互不相关的改动应分开提交。

### 标题

格式为 `type(scope): subject`。`type` 使用小写；`scope` 建议填写受影响的模块（如 `android`、`server`、`protocol`、`deploy`），没有合适的模块时可省略。`subject` 用一句话描述具体改动，避免只写 `update` 或 `fix bug`。

| 类型 | 何时使用 | 标题示例 |
| --- | --- | --- |
| `feat` | 新增功能 | `feat(android): add native chat interface` |
| `fix` | 修复错误或行为回归 | `fix(android): retain the draft when sending fails` |
| `docs` | 仅修改文档 | `docs(repo): document commit message conventions` |
| `refactor` | 重构代码，不改变对外行为 | `refactor(server): simplify session lifecycle` |
| `test` | 仅增加或调整测试 | `test(protocol): cover offline recipients` |
| `build` | 修改依赖或构建流程 | `build(android): update the Gradle wrapper` |
| `ci` | 修改 CI 配置或流水线 | `ci(server): run integration tests on Linux` |
| `chore` | 不改变功能的仓库维护，不用来代替 `fix` | `chore(repo): ignore local editor files` |

如有不兼容变更，在冒号前加 `!`（例如 `feat(protocol)!: ...`），并在末尾添加 `BREAKING CHANGE:`，说明受影响的调用方和迁移方法。

### 正文模板

标题与正文之间留一个空行，正文包含以下三项：

```text
type(scope): subject

提交原因：说明原有问题或需求，以及为什么要改。
影响范围：说明受影响的模块和行为；如涉及协议、数据、部署或兼容性，写明影响。
自测：写明实际执行的命令或验证场景及结果；未测或只测了一部分时，说明原因和未覆盖项。
```

完整示例：

```text
feat(android): add native chat interface for v0.2

提交原因：首版将连接、登录和私聊放在同一页，无法按联系人查看消息和未读数。
影响范围：Android 连接、注册登录、会话列表和私聊界面，以及使用文档；服务端和协议 v1 不变。
自测：Debug APK 构建和签名验证通过，Lint 无错误；Android 16 模拟器连接本地 TLS 测试服务，验证注册、登录、消息收发、未读和离线草稿保留。未做真机和实际服务器联调。
```

## 设计参考

| 参考项目 | 借鉴点 |
| --- | --- |
| [BeyondESH/WeChat](https://github.com/BeyondESH/WeChat)、[secondtonone1/llfcchat](https://github.com/secondtonone1/llfcchat) | 比较网关、状态服务与聊天节点的分工，尤其是用户上线后如何定位其所在节点。借鉴职责边界，不照搬部署拓扑。 |
| [loong-J/Distributed-Instant-Messaging](https://github.com/loong-J/Distributed-Instant-Messaging) | 参考聊天服务与资源服务的边界，为后续文件传输等需求保留独立演进空间。 |
| [Chen-yusheng/myClusterChatServer](https://github.com/Chen-yusheng/myClusterChatServer)、[Darling-123456/chatserver](https://github.com/Darling-123456/chatserver) | 参考基于 muduo 的私聊、群聊与离线消息流程；这些项目的 JSON 协议不是本项目的协议约定。 |
| [oatpp/example-websocket](https://github.com/oatpp/example-websocket) 的 async-server-rooms 示例、Symple | 参考 WebSocket 的连接管理、在线状态和房间广播。房间广播解决的是在线分发，不等同于持久化的群成员关系。 |

## 许可证

本项目采用 [Apache License 2.0](./LICENSE)。
