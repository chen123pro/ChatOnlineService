# 单节点聊天协议 v1

本文描述当前服务端。未声明能力的连接继续使用下方基础操作；新增能力见[扩展协议](#扩展协议)。现有生产实例是否已经更新取决于实际部署。

使用 TLS 1.2 或更高版本的 TCP 长连接。每帧为一个 UTF-8 JSON 对象，以 LF 结束，客户端请求含换行符最多 8192 字节。JSON 字符串内的换行按 JSON 规则转义。客户端验证证书链及连接 IP，服务端从已认证会话取得发送者身份，不接受客户端声明的发件人。

| 操作 | 请求字段 | 成功响应 |
| --- | --- | --- |
| `register` | `user`、`password` | `{"status":"ok"}`，随后另行登录 |
| `login` | `user`、`password` | `{"status":"ok","token":"…"}` |
| `change_password` | `token`、`current_password`、`new_password` | `{"status":"ok"}` |
| `send` | `token`、`to`、`text` | `{"status":"queued","message_id":42}` |
| `ping` | `token` | `{"status":"ok"}` |
| `typing` | `token`、`to`、`active` | `{"status":"ok"}` |
| `message_read` | `token`、`to` | `{"status":"ok"}` |
| `friend_request` | `token`、`user` | `{"status":"ok"}` |
| `friend_requests` | `token` | `{"status":"ok","requests":["alice"]}` |
| `friend_accept` / `friend_reject` | `token`、`user` | `{"status":"ok"}` |
| `friend_add` / `friend_remove` | `token`、`user` | `{"status":"ok"}`（兼容旧客户端） |
| `friends` | `token` | `{"status":"ok","friends":["…"]}` |
| `friend_status` | `token` | `{"status":"ok","friends":[{"user":"alice","online":true}]}` |
| `group_create` | `token`、`name` | `{"status":"ok","group_id":1}` |
| `group_add` / `group_remove` | `token`、`group_id`、`user` | `{"status":"ok"}` |
| `groups` | `token` | `{"status":"ok","groups":["1:群组名"]}` |
| `group_send` | `token`、`group_id`、`text` | `{"status":"queued","message_id":42}`（没有其他收件成员时为 `offline`，仍返回历史 ID） |
| `history` | `token`、`peer` 或 `group_id` | `{"status":"ok","messages":[{"id":42,"from":"alice","text":"你好","time":1710000000}]}` |

在线目标用户收到好友申请时，服务端会异步推送 `{"event":"friend_request","from":"alice"}`；离线期间的申请保存在账号数据库中，目标用户可通过 `friend_requests` 查询。

私聊输入框发生变化时，客户端可以发送 `typing`，服务端向目标用户异步推送 `{"event":"typing","from":"alice","active":true}`；输入状态不写入历史消息。

用户打开私聊后，客户端可以发送 `message_read`；服务端推送 `{"event":"message_read","from":"alice"}`。这是在线提示，没有消息 ID 或持久水位，不能证明某条消息已读。`typing` 和 `message_read` 均有响应，客户端也要按序消费。

例如登录请求为 `{"op":"login","user":"alice","password":"<password>"}`。用户名区分大小写，限 1–32 个 ASCII 字母、数字或下划线；密码限 12–128 个 UTF-8 字节，正文限 1–4096 个 UTF-8 字节。token 是服务端随机生成的 256 位值，仅当前连接有效。一个账号可以同时登录多个连接，每个连接拥有独立 token。

`change_password` 只修改当前已登录账号，必须验证当前密码，新旧密码不能相同。修改成功后当前连接和 token 继续有效；后续登录必须使用新密码。兼容原有账号数据库和旧客户端；旧服务端不识别该操作并返回 `invalid_request`。

好友关系是双向持久关系。新客户端先用 `friend_request` 发起申请，目标用户通过 `friend_requests` 查看，并用 `friend_accept` 或 `friend_reject` 处理；目标账号必须存在，重复申请返回 `already_exists`。`friend_add` 保留用于兼容旧客户端。群组创建者是群主，只有群主可以添加或移除成员；创建群组时群主自动加入。好友、好友申请和群组关系保存在账号数据库中，服务重启后仍然有效。

收件人在同一连接上异步收到 `{"event":"message","id":42,"from":"alice","text":"你好"}`，群成员收到 `{"event":"group_message","id":43,"group_id":1,"from":"alice","text":"大家好"}`。`send` 和 `group_send` 成功时返回 `{"status":"queued","message_id":42}`；`message_id` 是服务端持久化消息 ID，可用于后续重试、撤回和已读扩展。带 `event` 的帧不是请求响应；服务端按连接内请求顺序返回带 `status` 的响应。发送方的 `queued` 表示消息已进入在线收件人的发送队列，或已写入离线消息表；不代表客户端已读或已确认。群组中没有其他在线成员且成员均已写入离线消息表时同样返回 `queued`。登录成功后，服务端会先推送最多 100 条待取消息，成功进入连接发送队列后删除对应记录。

新消息的在线和补发事件均含同一个历史 `id` 与服务端 `time`；旧库中未能关联历史的待取项不伪造 `id`。未启用增量同步时，首次登录仍只尝试补发首批待取记录，入队不等于对端收取。历史响应按 12 KiB 序列化预算截页。私聊目标必须是已注册账号；移除群成员会在同一事务内清理其待取群消息。

| 状态 | 含义 |
| --- | --- |
| `invalid_request` | 请求格式、操作或字段不合法 |
| `name_taken` / `invalid_credentials` | 用户名已注册 / 登录凭据或修改密码时的当前密码不正确 |
| `already_online` / `already_authenticated` | 前者为旧版单连接语义，当前允许多端；后者为本连接已登录 |
| `unauthorized` | 未登录、token 错误或不属于当前连接 |
| `offline` / `recipient_unavailable` | 当前群发无其他收件成员 / 旧版队列不可用状态；不是当前正常离线私聊的结果 |
| `not_found` / `already_exists` | 账号、关系或群组不存在 / 关系或成员已经存在 |
| `busy` / `unavailable` | 鉴权限流或队列已满 / 账户存储不可用 |

握手期限 10 秒，未登录连接读帧期限 30 秒，已登录连接为 5 分钟；客户端应每 60 秒发送带 token 的 `ping` 保活。超过帧上限或积压超过 64 KiB 的连接会关闭。鉴权在两条工作线程处理，全局最多八项执行或等待；每个来源 IP 每分钟最多受理 30 次注册、登录或修改密码请求。

## 扩展协议

客户端在 `login` 请求提供 `capabilities` 数组，服务端在登录成功响应返回已启用的交集。每个连接独立协商，未协商使用兼容路径。

| 能力 | 请求与响应 |
| --- | --- |
| `rid` | 登录后的请求携带正整数 `rid`，响应回显。事件不占用请求；官方 Android 当前仍用顺序响应。 |
| `idempotent_send` | `send` 或 `group_send` 增加 UUID 格式 `client_msg_id`；同发送者同键同内容返回原 `message_id` 和 `time`，更改目标、文本或附件会返回 `id_conflict`。 |
| `history_page` | `history` 可带排他的 `before_id` 和 `limit`（最多 30）。按 ID 升序返回最近的一页，并带 `has_more`。 |
| `account_sync` | `sync(after_cursor,limit)` 依消息与撤回事件 ID 升序返回 `events`、`next_cursor`、`has_more`；从 0 开始引导新设备。登录时不走旧待取推送。`groups` 扩展提供 `room_starts`，客户端过滤不属于当前成员区间的缓存。 |
| `receipts` | `receipt(peer,kind,through_id)`：`kind` 为 `recv` 或 `read`；只接受对方发给本账号的消息 ID，水位单调更新。`receipts_state(after_peer)` 分页校准双向水位；`receipt` 事件同步给双方。 |
| `group_info` | `group_info(group_id,after_member)` 查询房主、成员计数和分页成员。`group_rename(group_id,name)` 仅房主可调用。 |
| `retractions` | `retract(message_id)` 仅发送者可撤回新版消息，成功返回撤回事件 ID。同步标记通过 `target_id` 引用原消息，历史只返回占位。客户端旧缓存和已导出的副本无法远程删除。 |
| `attachments` | `asset_put(asset_id,name,size,offset,data)` 按 3072 原始字节传输，最后一块可短；`data` 为 Base64，响应返回 `next_offset`。上传完整后用 `send` / `group_send` 的 `asset_id` 发布。`asset_get(message_id,offset)` 查询同样大小的块，只允许当前可访问该消息的账号读取。单文件 5 MiB，每账号最多 50 MiB；未发布的上传在超过 24 小时后的新上传时回收。 |

`account_sync`、`receipts`、`retractions`、`attachments` 递进启用；附件还依赖幂等发送。新版当前通过从游标 0 分页建立本地视图，不另设快照请求。同步只在页写入本机后推进游标，实时事件只做低延迟提示。历史和同步页同时限制条数和整帧字节数。
