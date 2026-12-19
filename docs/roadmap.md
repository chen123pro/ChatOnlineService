# ChatOnlineService · 从能聊天到断线可恢复

> 本文保留 V0.7 基线的设计对照和验收目标，不是功能清单。现行实现和兼容范围以[协议说明](protocol.md)和[项目首页](../README.md)为准。

> 2026-12-17 · 基于 `5708cb8` 的源码、配置和测试断言审阅，不是线上运行或压测结论。**V0.7 是功能基线；V0.7.1 起均为提案。** [版本总览](../README.md#版本规划) · [前后端联调计划](integration-plan.md) · [现行协议 v1](protocol.md) · [Android 设计与验收](android-ui.md)

**定位：给一群认识的人自建的移动聊天室。** 在同一个 Linux 节点上，房主组织讨论，成员能在聊天室和私聊间切换，换网或重启后能找回没看完、没发完的内容。先做好这个场景，不把朋友圈、陌生人广场、通话或多机部署设为 1.0 的条件。

**第一件事：让每个响应找对请求、每条消息找回原件，再打开自动重试。** 例如 Alice 发出“收到”，服务端已入库，但回包前手机断网。当前再发一次会新增一条消息；只按正文去重又会吞掉用户真的连发的第二个“收到”。解决办法是首次点击时持久化发送意图，重试沿用它的 ID，第二次主动发送则分配新 ID。

## 1. 什么保留，什么改变

- **保留** C++17、standalone Asio、OpenSSL、SQLite、每行一个 JSON 对象、单进程和 Android Java Views；保留 TLS 主机验证、连接级 token、可选 Keystore 凭据、非 root 部署及单账号多连接。现有组件能支撑下一步，不以换栈代替可靠性工作。
- **改变** 在线推送从“唯一通知机会”变成低延迟提示。历史正文只写一次；离线、多端、重连通过可回放的索引找回同一条消息。承诺范围是留存期内可补取、重复到达只显示一次，不是网络恰好传输一次。
- **聊天室就是已有群组**：协议仍用 `group_id`，先做“我加入的房间”和房主管理，不建第二套群表。消息页按最近活动找聊天，聊天室页按成员关系找房间，通讯录只列好友。公开房间需先有入群、举报、禁言、封禁与历史可见性规则，单独评估。

### 代码审阅：按对用户的影响排序

| 优先级 | 现状与定位 | 会发生什么 → 下一步 |
| --- | --- | --- |
| P0 · 回包 | [服务端](../src/session.cpp#L141)给输入提示、已读也回 `ok`；[客户端](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1603)没有把这两种操作放进 [pending](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1684) | 先输入再快速发送，前一个 `ok` 可能消耗发送请求。先把所有请求串行排队并绑定目标，再协商 `rid`。 |
| P0 · 退群后的访问 | [移除成员](../src/accounts.cpp#L346)只删除成员行，未拒绝房主移除自己；[登录补发](../src/server.cpp#L213)不再检查群成员资格 | 离线成员被移除后，重登仍可能收到群消息。先阻止移除唯一房主；移除成员时在同一事务中清理该成员在该群的待取记录，补发时再次检查。 |
| P0 · 离线 | [两张表](../src/accounts.cpp#L119)各自生成 ID；[登录补发](../src/server.cpp#L213)只取首批 100 条，不附历史 ID，入队就删待取行 | 入队后断线可能错过通知，剩余消息也不一定在本次登录出现；不等于历史正文已丢。新记录引用原 ID，增加可续拉的同步路径。 |
| P0 · 写入 | [私聊](../src/session.cpp#L295)和[群聊](../src/session.cpp#L241)先写历史、再分别投递或另开连接写待取；私聊未先确认目标账号存在 | 部分写入后报错再发会重写历史。统一校验、事务内写正文和收件索引、提交后再广播；不存在的目标明确拒绝。 |
| P0 · 帧大小 | [历史](../src/server.cpp#L205)最多 100 条合成一帧；[服务端](../src/session.cpp#L372)积压上限 64 KiB，[Android](../android-client/app/src/main/java/org/chatonline/client/ChatConnection.java#L92)单帧上限 16 KiB | 仅 4 条 4096 字节正文加 JSON 就超过客户端上限。**按序列化字节和条数双限分页**，不能只调小条数。 |
| P0 · 消息归属 | [历史响应](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1007)清空当前选中列表；[实时群消息](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1662)未留 ID；若干收发路径用 0 秒构造时间 | 切会话时迟到响应可能写错对象，实时消息会被覆盖，时间可能显示为纪元时间。按请求携带的会话键合并，统一 ID、发送人和服务端时间。 |
| P1 · 已读 | [已读事件](../src/session.cpp#L150)只有用户名；[客户端](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1649)将全部外发标已读，加载私聊历史时也直接设为已读 | 不能推断某一条已读。没有可信水位时最多显示“已发送”；送达与阅读分别建模。 |
| P1 · 状态 | [断线清空内存](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1778)，[界面销毁关连接](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1861)；私聊有 80 个会话、80 条消息的内存限制，群聊追加策略不同 | 旋转、换网和主动退出不应等价。会话、草稿、待发箱入本地库；连接生命周期独立于页面。 |
| P1 · 关系 | [通讯录](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L462)遍历会话；[新的朋友](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L993)在通讯录/发现分支只刷新数量；[旧入口](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1104)仍可能直接加好友 | 陌生会话不等于好友。拆好友快照和最近会话；区分刷新数量与打开申请页；新 UI 只走申请。 |
| P1 · 关系写入 | [接受申请](../src/accounts.cpp#L262)写好友后再删申请，[创建群组](../src/accounts.cpp#L313)写群后再加房主，均未显式开启事务 | 第二步失败会留下已是好友的申请或没有房主成员记录的群。两组操作各自原子提交，Android 只在成功后刷新关系快照。 |
| P1 · 主循环 | [工作线程](../src/server.cpp#L94)处理鉴权和改密，但好友、群、历史等仍同步访问 SQLite；[连接](../src/accounts.cpp#L23)的 busy timeout 为 3 秒 | 写锁等待可能拖住其他连接。把存储移入有界队列，记录等待和 I/O 延迟，再决定是否换库。 |
| P1 · 回归 | [集成测试](../tests/integration.py#L105)仍预期第二次登录 `already_online`、无 ID 的事件和离线 `offline`；[在线表](../src/server.cpp#L72)实际允许多连接。[单测](../tests/unit.cpp#L59)验证待取表增删，不验证客户端收取 | 先把现行行为与目标行为分开测试，不能以旧断言为验收依据。Android 工程未见已跟踪的测试源集。 |

版本也需分层：[CMake](../CMakeLists.txt#L2) 为 `0.1.0`、[Android](../android-client/app/build.gradle#L12) 为 `0.3 / code 3`，README 的 V0.7 不等于已发布的安装包。下次发版记录服务端版本、APK 版本及递增 code、协议主版本与能力集合、数据库版本、提交号；不要只改展示文字。

## 2. GitHub 对照：哪些设计值得拿来

下表链接固定到查阅时的 GitHub 提交。源码、协议和项目自述分别标明；没有据此推断性能或使用规模。

| 对照材料 | 实际看到的做法 | 在这里的取舍 |
| --- | --- | --- |
| [llfcchat · 课程索引](https://github.com/secondtonone1/llfcchat/blob/4a01c4f2538e7b12e5da293556bac43a2c1c3b6d/README.md#L36) | 分开讲登录与状态服务、聊天主界面、好友申请 | 学职责划分和可演示的小步骤，不复制 Qt 界面或整套 RPC。 |
| [myClusterChatServer · oneChat 源码](https://github.com/Chen-yusheng/myClusterChatServer/blob/d710be501335d5c9c58075d1f7c933633058b8ba/src/server/chatservice.cpp#L178) | 先查本机连接，再按在线状态走 Redis 发布或离线存储 | 抽出在线路由接口；保留本项目一人多连接。将来 Redis 只做唤醒，不能当作持久回执。 |
| [oatpp 聊天室 · 连接进出](https://github.com/oatpp/example-websocket/blob/e15f44969158d6b89a1adb66c886d84d627218fb/async-server-rooms/src/rooms/Lobby.cpp#L17) / [房间广播](https://github.com/oatpp/example-websocket/blob/e15f44969158d6b89a1adb66c886d84d627218fb/async-server-rooms/src/rooms/Room.cpp#L14) | 建连时加入房间，断开时移除连接，广播遍历当前连接 | 只借鉴在线分发。先按 SQLite 成员资格确定收件账号，再查每人全部连接；断线不退群，在线也不等于有权读群消息。 |
| [Distributed-Instant-Messaging · 架构说明](https://github.com/loong-J/Distributed-Instant-Messaging/blob/01e18ae4aef04c3c6fe8350e8219fdf9804bfd5e/README.md#L13) | 聊天与文件传输职责分离，资源端异步写盘 | 大文件不塞 JSON 行。先预留附件引用和独立传输接口，是否独立进程由负载决定。 |
| [Matrix · 事务标识](https://github.com/matrix-org/matrix-spec/blob/a083d4eb7dc245f7eab5517326971be1b27a227d/content/client-server-api/_index.md#L305) / [增量与回翻](https://github.com/matrix-org/matrix-spec/blob/a083d4eb7dc245f7eab5517326971be1b27a227d/content/client-server-api/_index.md#L3438)（规范） | 客户端事务 ID 识别重发；同步和向前查询历史用不同游标 | 采纳语义，自己定义 JSON 字段和作用域，不引入 Matrix 联邦或改用 HTTP 聊天。 |
| [Tinode · 协议](https://github.com/tinode/chat/blob/fd8801cdea3f2984008b0cdf38a253060515ce04/docs/API.md#L1140) / [查询边界](https://github.com/tinode/chat/blob/fd8801cdea3f2984008b0cdf38a253060515ce04/docs/API.md#L880) | 区分 `recv` 与 `read`，按序号取历史 | 借鉴水位，不照抄序号算术：本项目 ID 跨会话，全局 ID 之差不是未读条数。 |
| [Tindroid · Java 消息列表源码](https://github.com/tinode/tindroid/blob/54046eff8fd7c8dcc8eb25e2fe478fd9e494137e/app/src/main/java/co/tinode/tindroid/MessagesFragment.java#L352) | RecyclerView 监听滚动，靠近历史边界加载上一页，显示回到最新入口 | 与现有 Java 工程最接近。先替换消息列表，不必全量迁移 Compose。 |
| [Tindroid · 本地消息状态](https://github.com/tinode/tindroid/blob/54046eff8fd7c8dcc8eb25e2fe478fd9e494137e/app/src/main/java/co/tinode/tindroid/db/SqlStore.java#L335) / [发送确认事务](https://github.com/tinode/tindroid/blob/54046eff8fd7c8dcc8eb25e2fe478fd9e494137e/app/src/main/java/co/tinode/tindroid/db/SqlStore.java#L390) | 区分草稿、排队、发送和失败，按本地行 ID 更新消息和会话 | 保持气泡的本地行 ID 不变；另存发送意图和服务端 ID。服务端接收与收件设备已收是不同状态。 |
| [Tindroid · 创建群聊](https://github.com/tinode/tindroid/blob/54046eff8fd7c8dcc8eb25e2fe478fd9e494137e/app/src/main/java/co/tinode/tindroid/CreateGroupFragment.java#L225) | 订阅成功后再逐个邀请用户 | 本项目房主直接添加成员，不引入邀请协议。先保存 `group_id`，部分添加失败只重试失败成员，不重建群。 |
| [Element X Android · 消息页面源码](https://github.com/element-hq/element-x-android/blob/66a88b7708720b35e0232e06309c7645498cb7b8/features/messages/impl/src/main/kotlin/io/element/android/features/messages/impl/MessagesPresenter.kt#L450) | 针对选中事件的事件 ID 或事务 ID 发起重试 | 重试属于原气泡，不是重新把正文粘回输入框。 |
| [Zulip Flutter · 首页源码](https://github.com/zulip/zulip-flutter/blob/e822dcfcf15d6ec4b1cc5aa53a0e42aa439cd31f/lib/widgets/home.dart#L115) / [未读模型](https://github.com/zulip/zulip-flutter/blob/e822dcfcf15d6ec4b1cc5aa53a0e42aa439cd31f/lib/widgets/inbox.dart#L67) | 收件箱、订阅列表和私信是不同视图，未读来自账号模型 | 消息和聊天室使用同一会话数据的两种视图；暂不加频道下的二级话题。 |

## 3. 版本与验收：按依赖顺序交付

| 版本 | 用户能感知的变化 | 服务端 / 客户端交付 | 进入下一阶段的条件 |
| --- | --- | --- | --- |
| **V0.7.1 · 收发与权限** | 快速输入后能发出；切会话不串消息；申请能处理 | 修正回归断言；保护房主与待取消息；全请求 FIFO；时间、群消息 ID、群发完成态、历史合并；分离好友与会话；隐藏不可信的逐条已读 | 旧端与新端各测一次；快速输入→发送、切页、双端登录、群发失败后继续输入、移除离线成员均可复验 |
| **V0.8.0 · 可靠发送** | 发送失败留在原位，重试不会多发 | 协商能力；幂等发送、事务写入、统一 ID/时间；本地消息库与待发箱；有字节上限的历史分页 | 回包丢失后多次重试总共只有一行；两次主动发送同文产生两行；长消息可逐页取完 |
| **V0.8.1 · 断线恢复** | 保留原页和草稿；回来后看见漏掉的会话 | 账号增量流、设备本地游标、重连再鉴权、补拉、去重、重放待发；消息/聊天室/通讯录/我导航 | 离线 250 条含陌生会话、多设备、一端崩溃后恢复，重放无重复气泡；不依赖多次手动登录排空 |
| **V0.8.2 · 阅读与房间** | 同账号未读一致；私聊状态可信 | 已收、已读水位和会话摘要；聊天室详情、房主权限、房间名更新 | A 两台设备，B 一台；B 已读至某条，不误标之后消息；被移除成员不能再补取受限内容 |
| **V0.9 · 日常交流** | 先复制、引用、搜索，再撤回、转发、通知和附件 | 分批发布：本机操作 → 可回放的变更事件 → 通知与资源传输。补头像、昵称、房间角色 | 本机删除与全员撤回不同；离线端不会恢复已撤回正文；通知可定位，文件失败可取消重试 |
| **V1.0 · 可运维** | 可以安装、升级、恢复 | Linux CI、真机回归、版本矩阵、备份恢复演练、负载报告、权限与日志检查 | 新机器从文档部署，旧库升级及恢复演练通过；记录可承载的实测负载、延迟和限制 |
| **V1.x · 按需扩展** | 仅在容量或可用性要求超过单机时启动 | 先定位 I/O、写锁、扇出或网络瓶颈，再选数据库、跨节点路由或资源拆分 | 节点失效后另一节点能从持久记录补齐；未达到触发条件则继续单机 |

### 第一批可直接拆出的变更

按[首轮任务与验收](integration-plan.md#首轮任务)拆分。后端的回归和权限修复可与 Android 请求调度并行，不必等待新协议。

1. **协议回归**：[集成测试](../tests/integration.py)的读取器将事件与响应分流。双登录用独立 token，第三个用户继续验证隔离；断开其中一端不影响另一端。离线用实际已注册的 Bob，重登读事件、查历史，不再循环发消息探测下线。对不存在账号单列目标测试，不把它当离线。
2. **群组边界**：先在旧协议修正房主保护与移除后的补发权限。建群和自动加入、接受申请和删除申请分别入事务；注入第二条 SQL 失败，核对没有部分写入。
3. **Android 请求调度**：从 Activity 抽出请求描述（连接代次、操作、会话键、发起目的、回调）。旧服务端每次仅一个在途请求，包含 `ping/typing/message_read`；临时输入事件可合并，业务操作不可悄悄丢弃。超时废弃连接代次，不把迟到响应给下一个请求。
4. **统一消息对象**：`sender` 与正文分开；接收、发送回包、历史走同一合并函数。保存群消息 ID；缺时间用本地估计，回补后校正。群发成功或失败都释放 pending、恢复编辑。测试：A 历史很慢，切到 B 后 A 的内容只进 A。
5. **第一屏改造**：先独立好友列表与申请列表、修复打开路径，再让私聊/群聊共用消息行、输入框及时间线，最后连接本地库。没有房间详情能力时只显示已知群名、编号，不伪造成员数。
6. **首个跨端闭环**：先做私聊，复用同一事务和幂等契约扩至群聊；再上线补拉与自动重放。每步同时提交新旧端用例、对应协议变更和真机验收记录，未通过时关闭对应能力。

## 4. 技术设计草案（尚不能直接调用）

### 单体内分工

```mermaid
flowchart TB
  subgraph Android
    UI["页面与状态"] <--> Repo["ChatRepository"]
    Repo <--> Cache[("本地消息、草稿、待发箱、游标")]
    Repo <--> Conn["请求调度与连接管理"]
  end
  Conn <-->|TLS · JSON v1| Session
  subgraph Linux
    Session["Session · 分帧、校验、响应"] --> Chat["ChatService · 权限与事务"]
    Chat --> Store[("有界队列 → SQLite")]
    Store -->|提交后回到 I/O 线程| Route["OnlineRegistry · 用户到多个连接"]
    Route -->|按连接排队推送| Session
  end
```

把 [Session](../src/session.cpp) 的请求分支逐步移到聊天、关系、同步三个处理器；[Server](../src/server.cpp) 留连接所有权及在线路由；从 [accounts.cpp](../src/accounts.cpp) 先抽消息存储和迁移，再抽关系存储。保留鉴权线程，另用有界单写队列串行提交，读任务限并发。工作线程不直接操作 socket 或在线表；提交成功即使发送方已断线也可同步找回结果。队列满时给临时错误，保留原请求的幂等键。

### 四种标识不要混用

| 名称（拟议） | 作用域与规则 |
| --- | --- |
| `rid` | 单连接内一次请求；每个响应（包括错误）原样返回。事件帧不消费请求。重连换新值。 |
| `client_msg_id` | 发送方每次主动发送生成 UUID，首次写待发箱即固定。服务端唯一约束 `(sender, client_msg_id)`；同键同目标同内容返回原结果，不重复广播；同键不同内容或目标报冲突。 |
| `message_id` / `id` | 同一历史记录的全局整数；保留现有响应与事件字段名。按服务器实例和账号隔离缓存；跨会话间隙合法。 |
| `cursor` | 每台设备针对本账号保存的同步位置，由服务端返回；只随已落盘的连续同步页推进，不以看到的最大推送 ID 代替。 |

**写路径**：检查会话身份、目标账号、房间成员资格与输入上限 → 同一数据库连接、同一事务写 `chat_messages`、发送意图唯一键和 `account_events(account, seq, kind, message_id)` → 提交 → 通知收件人的所有在线连接与发送者其他设备。直接消息双方、群消息发送时的成员各有索引，不复制正文。新群仅自己时明确“已保存，暂无其他成员”，不声称送达。对已有键先验证归属及请求一致性，不能用重复发送绕过现行可见性校验。

**例：给 Lin 发送一条私聊，提交后回包丢失。** 下列字段为扩展示意，省略 token；不能拿来当作现行 v1 联调样例。

```mermaid
sequenceDiagram
    participant A as 发送端
    participant S as 服务端
    participant B as Lin
    A->>A: 本地写入待发箱，生成意图 K
    A->>S: send(rid=7, client_msg_id=K)
    S->>S: 原子提交正文 42 与双方同步索引
    S--xA: queued(rid=7, message_id=42) 回包丢失
    S-->>B: message(id=42)
    A->>S: 重新鉴权后核对同步结果
    Note over A,S: 若仍未确认，重试原意图，换请求号
    A->>S: send(rid=12, client_msg_id=K)
    S-->>A: queued(rid=12, message_id=42)，不重复投递
    A->>A: 原位更新气泡，清除待发项
```

发送者自己的同步记录应回显 `client_msg_id`，让“同步先到、原回包后到”也能匹配同一气泡。接收者只需要服务端 ID。撤回等后续变更用新的事件序号引用旧消息 ID，不能靠重新扫描最近的消息 ID 发现变更。

**读路径**：首次登录先取所有可见会话的摘要、最近预览和起始游标，分多页时固定同一快照。已有缓存直接按 `sync(after_cursor, limit) → events, next_cursor, has_more` 续拉。每页的消息、摘要和新游标在本机同一事务提交；推送只能合并消息，不能推进游标。V0.8.1 未读先按本机阅读位置统计，V0.8.2 再把账号阅读位置和未读数加入快照与增量。

老消息由 `history(peer | group_id, before_id, limit)` 向前查，`before_id` 为排他上界，按 ID 升序展示。游标失效显式重建快照，保留本地草稿和未决发送。回到前台、断线恢复和发现缺页时都补拉；临时输入状态不进增量流。

**边界**：初始建议每页至多 30 条且整帧序列化后不超过 12 KiB（含包头和 LF，取先到者），以实际写入的最后一项生成下一游标。单条也放不下必须明确报错或改引用，不得原地返回空页死循环。请求仍限 8192 字节，正文仍限 4096 字节；客户端同时检查编码后的整帧。每次只请求下一页，避免把 64 KiB 积压当分页缓存。

**回执**：设备持久化消息页后才上报已收；前台可见、阅读位置已覆盖时才上报已读。服务端验证水位属于该会话且允许该用户读取，再单调取最大值；已读蕴含已收。按账号聚合，私聊任一接收设备确认即可显示“已送达”。未读按实际可见的他人消息计数；自己其他设备发出的消息不计未读。群聊先只显示服务端接收，不用一个成员的状态代表全群。

**权限和留存**：当前私聊不要求好友，先保留已注册用户可私聊，非好友明确标注；旧 `friend_add` 在兼容期记录使用量，新 UI 不再调用，收紧需公告和版本切换。当前群历史按现成员校验，建议私密房间从入群起可读，离群后停止补取，重入生成新成员区间。老库没有入群时刻，不伪造；现有成员保留原可见历史，切换后的新成员按区间限制。旧端请求也必须执行同一权限策略；待取、推送和历史共用检查。

### 升级、降级和运维

- **先服务端再客户端**：客户端在 `login` 请求中声明 `capabilities`，服务端在[登录成功响应](integration-plan.md#能力协商)中返回本连接启用的交集，随后再决定是否补发旧队列。未协商保持 v1 顺序响应、旧字段和待取路径。支持同步的会话只走新补拉。无幂等能力时超时显示“发送结果待确认”，先核对历史，不自动重发；无回执能力不显示送达/已读。
- **迁移不猜 ID**：先使用 SQLite 一致性备份并记录 schema 版本；新表和可空列增量创建。新待取行引用历史 ID，旧行没有可证明的映射时保留独立的旧待取标识和兼容消费记录，不按正文、时间或两个自增值强行合并。历史快照与未归档旧提示分开，旧数据不承诺精确去重。旧端入队删除不能删除新同步索引。
- **降级**：关闭新能力并保留可读旧结构，验证旧端仍可登录和收发。已产生新写入时不能直接恢复旧快照覆盖新消息；先停写、保留增量、校验再回放或前滚修复。只有无新写入的演练才直接还原备份。
- **连接**：区分暂时断网、凭据失效、主动退出、证书错误。断网退避加随机抖动，前台恢复可立即尝试；旧 token 不能跨连接复用。自动恢复需另行授权的可撤销设备凭据，否则重新验证；“记住密码”仍只授权预填。退出停止重连，切换账号隔离缓存与待发箱。
- **运维**：维持[网卡地址校验](../src/config.cpp)、[配置模板](../config/server.example.json)、[systemd](../deploy/chat-online.service) 和 [JSON 日志](../src/log.cpp)；[前台脚本](../scripts/start-server.sh)只用于开发。配置里的 256 是连接上限示例，不是吞吐承诺。先测空闲连接、持续私聊、群扇出、慢收件人、集中重连五种负载，记录机器、消息大小、并发、P95/P99 确认延迟、DB 排队时间、事件循环延迟、断线与补拉成功率。禁止记录正文、密码、token 和设备凭据。

## 5. 发布前需要复验的场景

| 场景 | 期望结果 | 建议落点 |
| --- | --- | --- |
| A、B、旁观者 C；B 双端；群含离线成员 | 同一消息的响应、在线事件、补拉和历史 ID 相同；C 收不到；某端退出不踢另一端 | Linux TLS 集成 |
| 请求已提交但回包丢失；重发 3 次，再主动发一次同文 | 共两条历史；首次意图只展示一次；重放不新增未读 | SQLite 单测 + TLS + 本地库 |
| 写正文后写收件索引失败；并发创建同一意图 | 失败全回滚，无部分广播；并发只提交一次 | 存储事务测试 |
| 250 条积压、长中文/表情/转义字符、分页中实时插入、入库前杀进程 | 全部可见消息最终可找回，每页有进展、无重复、滚动锚点不跳 | TLS + Android 仪器测试 |
| A→B 快速切换、旋转、离线写草稿、换账号、回前台 | 无串屏或跨账号显示；退出不重连；超时不误报成功 | Android 状态单测 + 真机 |
| 旧端/新端与旧服/新服四组合；空库、旧库、备份恢复 | 无能力的组合明确降级；新旧库均能启动，权限一致，日志无敏感数据 | Linux CI + 发布演练 |

以上是待验收清单，不是通过记录。每次发版把测试环境、版本组合、实测结果和未覆盖项附到发布记录中。
