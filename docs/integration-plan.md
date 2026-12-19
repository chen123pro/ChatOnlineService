# 前后端联调计划

[版本总览](../README.md#版本规划) · [架构与 GitHub 对照](roadmap.md) · [Android 页面与交互](android-ui.md) · [现行协议 v1](protocol.md)

**先走完整群聊，再验证断线重试。** 本文保留原任务拆分和验收场景；操作名、能力和兼容方式请以[当前协议](protocol.md)为准。示例中的标识、token 和返回时序均为测试数据，生产实例须先更新并协商对应能力。

## 首轮任务

测试用三个已注册的账号：`alice`（A）是房主，`bob`（B）用两台设备 B1、B2 登录，`carol`（C）是群外用户。各连接使用独立 token。以下用 G 表示创建响应返回的 `group_id`，不要假定它等于 1。

| V0.7.1 任务 | 修改入口与交付物 | 验收方法 |
| --- | --- | --- |
| S1 · 校准回归 | [TLS 测试客户端](../tests/integration.py#L21)分别收集事件和响应，改掉单端登录、无 ID 在线事件和离线私聊返回 `offline` 的旧断言 | A 私聊 B，B1、B2 的事件 ID 都等于发送响应 ID；C 无事件；关闭 B1 后 B2 仍能收发，B1 的 token 不能在 B2 使用 |
| S2 · 保证关系完整 | [关系存储](../src/accounts.cpp#L262)把“建立好友并删除申请”“建群并加入房主”分别放入事务；[单测](../tests/unit.cpp)覆盖中途失败 | 第二次写入失败后，申请仍在且无好友关系，或群和成员行都不存在；恢复后只需重做一次 |
| S3 · 阻止越权补发 | [移除成员](../src/accounts.cpp#L346)拒绝移除唯一房主；事务清理指定用户在指定群的待取记录；[补发](../src/server.cpp#L213)再次检查成员资格 | B 全部下线，A 发群消息和私信，再从 G 移除 B。B 重登只收到私信，查询 G 历史返回 `not_found`。旧库残留的 G 待取行也不能发出 |
| F1 · 匹配请求与响应 | [连接读写](../android-client/app/src/main/java/org/chatonline/client/ChatConnection.java)只负责帧；从 [Activity](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1638)抽出串行调度器，保存连接代次、操作、会话键和回调 | 按下方时序注入帧；输入提示、已读、心跳的 `ok` 都不能完成发送。超时后旧连接的迟到响应不能更新新连接 |
| F2 · 合并时间线 | [历史加载](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L1007)、在线事件和发送结果按原会话与消息 ID 合并；群发失败恢复输入，保留未提交的字 | 请求 G 历史后切到 B 私聊，期间再收到 G 新消息；返回 G 后新旧消息各一条、B 页面无群消息。无 ID 的旧补发不按正文猜重 |
| F3 · 分开好友和会话 | [通讯录](../android-client/app/src/main/java/org/chatonline/client/ChatActivity.java#L462)只展示好友；区分刷新申请数和用户点开申请页 | C 可以发私信但不会自动成为好友。拒绝不新增好友，接受只新增一项；删除好友不删除聊天记录 |

**依赖**：后端 S1 与前端 F1 可以同时开始。S2、S3 复用 S1 的测试客户端，F2、F3 复用 F1 的调度器。最后让新 Android 连旧服验证请求兼容，再让新旧 Android 分别连新服验证群权限。旧服不具备 S3 的保护，不能用客户端隐藏按钮替代服务端修复。

### 首轮演示：建群、讨论、移除成员

1. A 发出 `friend_request`，B 在「新的朋友」接受。双方的 `friends` 各新增一项，没有自动生成空白私聊。
2. A 用 `group_create` 建群，保存 G，再用 `group_add` 添加 B。B 刷新 `groups` 后能进入 G；C 的目录中没有 G，也不能凭编号查询群历史或发送消息。
3. A 在 G 发第一条消息。比较 `group_send` 响应的 `message_id`、B1 和 B2 收到的 `group_message.id`、双方 `history` 中的 `id`，应全部一致。B1 断线后 B2 仍在群内，可以回复。
4. 让 B2 也离线，按 S3 验证移除后的补发权限。A 此时单独在群里发送，`offline` 加 `message_id` 表示已保存、暂无其他收件成员，不应提示重试。

### 第一个联调样例：输入后立即发送

Alice 在 Bob 的私聊里输入“收到”后立即点发送。此时 `typing` 已写出，`send` 先留在客户端队列。测试中安排 Bob 同时发来一条私信：

| 顺序 | Alice 连接上的帧 | Android 应发生什么 |
| --- | --- | --- |
| 1 → | `{"op":"typing","token":"<A>","to":"bob","active":true}` | 只有输入提示在等回包 |
| 2 ← | `{"event":"message","id":41,"from":"bob","text":"在吗"}` | 显示来信，不取走任何请求 |
| 3 ← | `{"status":"ok"}` | 仅结束输入提示，现在才能写出排队的私信 |
| 4 → | `{"op":"send","token":"<A>","to":"bob","text":"收到"}` | 等待这一次发送的响应 |
| 5 ← | `{"status":"queued","message_id":42}` | 将“收到”关联到 42；不能标为已送达或已读 |

再以相反顺序安排历史响应和实时事件：两种顺序都只显示一个 ID 为 41 的气泡。若第 5 步超时，v1 显示“结果待确认”，不自动再发。

## 能力协商

**V0.8 草案。** [当前服务端登录后马上执行待取补发](../src/session.cpp#L361)，所以不能等登录成功后再发第二条请求来选择同步方式。客户端在 `login` 中列出支持的能力，服务端在入队补发前确定交集，成功响应只返回本次连接实际启用的能力。以下示例中服务端尚未开放同步：

```jsonl
{"op":"login","user":"alice","password":"<password-placeholder>","capabilities":["rid","idempotent_send","history_page","account_sync"]}
{"status":"ok","token":"<A>","capabilities":["rid","idempotent_send","history_page"]}
```

登录本身仍按 v1 顺序匹配。之后启用 `rid` 时，每个请求带连接内唯一请求号，成功和错误响应均回显，事件不消费请求。每次重连重新协商；任一端缺少能力列表时按 v1 处理。只有双方确认 `account_sync` 的连接才跳过旧待取补发；旧端消费待取行不删除同步记录。

| 版本 / 能力 | 后端接口草案 | Android 使用方式与降级 |
| --- | --- | --- |
| 0.8.0 · `idempotent_send` | `send` / `group_send` 增加 `client_msg_id`；同一发送者同键同负载返回原结果，改正文或目标返回 `id_conflict`。目标账号不存在返回 `not_found`，不写历史 | 一次点击生成一个 UUID，先写本地行与待发箱再清输入；重试只换 `rid`。无此能力时，不自动重发结果未知的消息 |
| 0.8.0 · `history_page` | `history` 指定 `peer` 或 `group_id`，可带 `before_id` 和 `limit`；返回升序 `messages` 和 `has_more`。按条数与编码字节双限截页 | 上拉时用上一页最小 ID 作排他上界，保留滚动位置；旧服仅展示最近一批，不显示可继续回翻 |
| 0.8.1 · `account_sync` | `snapshot` 分页返回同一时点的会话摘要和起始游标；`sync(after_cursor, limit)` 返回 `events`、`next_cursor`、`has_more`。过期返回 `cursor_expired` | 先复原缓存、重新鉴权，再补拉，最后处理仍未确认的待发项。游标失效重建快照，不清空草稿；只有同时支持幂等发送才自动重试 |
| 0.8.2 · `receipts` | `receipt` 指定会话、`kind=recv/read` 和 `through_id`。验证可见性，按账号和会话单调更新并同步；已读包含已收 | 持久化后报已收，前台确实读到才报已读。有缺页不越过缺口。旧 `message_read` 仍只是提示，群聊不显示“全员已读” |
| 0.8.2 · `group_info` | `group_info(group_id)` 返回群名、房主、成员数和分页成员；`group_add`、`group_remove` 仍由服务端校验房主 | 从「聊天室」和「消息」进入同一群详情。没有能力时只列 `groups` 返回的编号和群名；部分添加失败只重试对应成员 |

### 第二个联调样例：数据库已提交，回包丢失

以下四行依次是首次发送、丢失的响应、重新登录后重试原消息、重试响应。假设新连接也确认了 `rid` 与 `idempotent_send`，且同步还没确认这条消息。

```jsonl
{"op":"send","token":"<A>","rid":7,"to":"bob","client_msg_id":"d18adb26-5da7-4bdb-a803-3adb6afcd2ad","text":"收到"}
{"status":"queued","rid":7,"message_id":42,"time":1797508800}
{"op":"send","token":"<A2>","rid":12,"to":"bob","client_msg_id":"d18adb26-5da7-4bdb-a803-3adb6afcd2ad","text":"收到"}
{"status":"queued","rid":12,"message_id":42,"time":1797508800}
```

- **后端查库**：只有一条历史正文，Alice、Bob 各一条消息同步索引；重试不重复广播。改用 `group_send` 再测，索引按发送时的成员账号生成，不按在线设备数生成。注入索引写入失败时整笔回滚，任何连接都不应收到事件。
- **前端查库和界面**：确认时原位补全 ID、时间，更新摘要并删除待发项，三步同一事务。若自己的同步事件先到，按其 `client_msg_id` 完成同一操作，取消尚未发出的重试。再主动发一次“收到”，应有两个不同 ID 的气泡。
- **反例**：同一个 UUID 改发给 Carol，必须得到 `id_conflict`，Carol 收不到消息；同一个群重试前已被移除，不能通过旧键读到受限正文。

## 跨版本验收

| 场景 | 操作与通过标准 |
| --- | --- |
| V0.8.0 · 超长历史 | 连发四条各 4096 字节的普通文本，再加中文、表情和需转义的内容；每页最多 30 条且序列化整帧含 LF 不超过 12 KiB。翻完与数据库可见 ID 集合一致，不能返回不前进的空页 |
| V0.8.1 · 断线与崩溃 | B1、B2 保存各自游标后离线；向 B 发送 100 条私信、149 条群消息、1 条来自新会话的私信。B1 在一页落库中途被终止，B2 先同步完。B1 重启后仍能取得全部 250 条，每端各 250 个不同 ID，重放不增加未读 |
| V0.8.1 · 权限变化 | B 离线期间 G 有新消息，随后 B 被移除。同步只传必要的关系变更，不传受限正文或摘要；游标能越过不可见记录，其他会话不被卡住。重入后按新成员区间取历史 |
| V0.8.2 · 多端已读 | A 发给 B 两条私信，中间插入另一会话的消息。B1 只读第一条，B2 仍显示一条未读。再上报较旧水位不倒退，其他会话的 ID 被拒绝 |

验收记录包括提交号、服务端和 APK 版本、数据库版本、协商结果、设备、实际结果及未测项。服务端用[本地 TLS 测试环境](linux-deployment.md)；前端先用固定帧做调度和合并测试，再按 [Android 真机清单](android-ui.md#ui-验收样例)复验。记录中不放真实密码、token 或聊天正文。
