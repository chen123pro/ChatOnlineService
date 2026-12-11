# 单节点私聊协议 v1

使用 TLS 1.2 或更高版本的 TCP 长连接。每帧为一个 UTF-8 JSON 对象，以 LF 结束，客户端请求含换行符最多 8192 字节。JSON 字符串内的换行按 JSON 规则转义。客户端验证证书链及连接 IP，服务端从已认证会话取得发送者身份，不接受客户端声明的发件人。

| 操作 | 请求字段 | 成功响应 |
| --- | --- | --- |
| `register` | `user`、`password` | `{"status":"ok"}`，随后另行登录 |
| `login` | `user`、`password` | `{"status":"ok","token":"…"}` |
| `change_password` | `token`、`current_password`、`new_password` | `{"status":"ok"}` |
| `send` | `token`、`to`、`text` | `{"status":"queued"}` |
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
| `group_send` | `token`、`group_id`、`text` | `{"status":"queued","message_id":42}`（无成员在线时为 `offline`） |
| `history` | `token`、`peer` 或 `group_id` | `{"status":"ok","messages":[{"id":42,"from":"alice","text":"你好","time":1710000000}]}` |

在线目标用户收到好友申请时，服务端会异步推送 `{"event":"friend_request","from":"alice"}`；离线期间的申请保存在账号数据库中，目标用户可通过 `friend_requests` 查询。

私聊输入框发生变化时，客户端可以发送 `typing`，服务端向目标用户异步推送 `{"event":"typing","from":"alice","active":true}`；输入状态不写入历史消息。

用户打开私聊后，客户端可以发送 `message_read` 通知对方消息已读；服务端推送 `{"event":"message_read","from":"alice"}`，用于更新发送方的已读状态。

例如登录请求为 `{"op":"login","user":"alice","password":"<password>"}`。用户名区分大小写，限 1–32 个 ASCII 字母、数字或下划线；密码限 12–128 个 UTF-8 字节，正文限 1–4096 个 UTF-8 字节。token 是服务端随机生成的 256 位值，仅当前连接有效。一个账号可以同时登录多个连接，每个连接拥有独立 token。

`change_password` 只修改当前已登录账号，必须验证当前密码，新旧密码不能相同。修改成功后当前连接和 token 继续有效；后续登录必须使用新密码。兼容原有账号数据库和旧客户端；旧服务端不识别该操作并返回 `invalid_request`。

好友关系是双向持久关系。新客户端先用 `friend_request` 发起申请，目标用户通过 `friend_requests` 查看，并用 `friend_accept` 或 `friend_reject` 处理；目标账号必须存在，重复申请返回 `already_exists`。`friend_add` 保留用于兼容旧客户端。群组创建者是群主，只有群主可以添加或移除成员；创建群组时群主自动加入。好友、好友申请和群组关系保存在账号数据库中，服务重启后仍然有效。

收件人在同一连接上异步收到 `{"event":"message","id":42,"from":"alice","text":"你好"}`，群成员收到 `{"event":"group_message","id":43,"group_id":1,"from":"alice","text":"大家好"}`。`send` 和 `group_send` 成功时返回 `{"status":"queued","message_id":42}`；`message_id` 是服务端持久化消息 ID，可用于后续重试、撤回和已读扩展。带 `event` 的帧不是请求响应；服务端按连接内请求顺序返回带 `status` 的响应。发送方的 `queued` 表示消息已进入在线收件人的发送队列，或已写入离线消息表；不代表客户端已读或已确认。群组中没有其他在线成员且成员均已写入离线消息表时同样返回 `queued`。登录成功后，服务端会先推送最多 100 条待取消息，成功进入连接发送队列后删除对应记录。

| 状态 | 含义 |
| --- | --- |
| `invalid_request` | 请求格式、操作或字段不合法 |
| `name_taken` / `invalid_credentials` | 用户名已注册 / 登录凭据或修改密码时的当前密码不正确 |
| `already_online` / `already_authenticated` | 账号在另一连接登录 / 本连接已登录 |
| `unauthorized` | 未登录、token 错误或不属于当前连接 |
| `offline` / `recipient_unavailable` | 无在线收件人 / 对方发送队列无法接受消息 |
| `not_found` / `already_exists` | 账号、关系或群组不存在 / 关系或成员已经存在 |
| `busy` / `unavailable` | 鉴权限流或队列已满 / 账户存储不可用 |

握手期限 10 秒，未登录连接读帧期限 30 秒，已登录连接为 5 分钟；客户端应每 60 秒发送带 token 的 `ping` 保活。超过帧上限或积压超过 64 KiB 的连接会关闭。鉴权在两条工作线程处理，全局最多八项执行或等待；每个来源 IP 每分钟最多受理 30 次注册、登录或修改密码请求。
