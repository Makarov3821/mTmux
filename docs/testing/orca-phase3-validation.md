# Phase 3 · Native Chat 协议验证

2026-12-17 · 对应[路线图 N1–N4](../orca/roadmap.md) · 复用 [Mobile 传输与配对](orca-mobile.md)

**结论**　已有会话接入的实现和 Android 复测结果见 [3A 验证记录](orca-phase3a.md)。两个基线版本上的独立 Server 都能创建结构化会话。原先的 `structured_agent_session_unsupported` 可以通过更正客户端能力声明消除。首版仍按计划先交付已有会话接管，新建入口保留在 3C。

## 实测条件

- 真正运行了本机 OpenSSH、独立无头 `orcad`、Codex CLI 0.177.4 和 OpenCode 1.19.5。分别在 1.4.300 和 1.4.309 的独立 HOME、数据目录、目录型工作区和回环端口上执行。未使用日常会话、个人模型账号或远程推理服务。
- 客户端是 mTmux JVM `:orca` 模块。用两个独立注册的 Mobile 设备密钥，经 SSH 转发与 E2EE 登录同一服务。A 新建会话并断开，B 从清单按 ID 核实目标。随后用两条连接验证订阅和并发操作。两个身份共享一台测试机。
- 本地 HTTP 端点模拟 Responses 和 Chat Completions 的流式输出。用固定消息、延迟与工具请求触发真实 CLI 和 Orca 的消息、审批、取消、恢复流程。以 `permissionMode=ask` 显式启动。仅对本轮创建的会话操作，命令限定为 `printf P3_FIXTURE`，从未选择长期允许。
- 未运行 Desktop 与 Android 正式界面的跨端流程。本机没有连接可用的图形桌面，历史隔离启动记录显示 Electron 沙箱不可用。此次没有验证真实云模型、业务会话、跨机器掉线或推送送达。

## 验证结果

| 范围 | 1.4.300 | 1.4.309 | 证据 |
| --- | --- | --- | --- |
| N1 · 清单、历史、持续订阅 | Codex、OpenCode 通过 | Codex、OpenCode 通过 | 新设备按工作区精确找到唯一绑定。先收到快照和事件批次，再比对历史。尾页、向前翻页和断线补读均取到预期标记 |
| N2 · 发送、排队、停止、继续 | 两类通过 | 两类通过 | 重复操作返回 `replayed=true`，历史只有一次。未读取回包后重新连接可核对。忙时排队一条，断连后可查，出队后只出现一次。取消后用原会话继续得到回复 |
| N3 · Agent 提问 | Codex 通过 | Codex 通过 | 不同设备选择不同答案，只有一个生效。另测自由文本回复。OpenCode 提问未测 |
| N3 · 工具审批 | 两类通过 | 两类通过 | Codex 为 `accept / cancel`，OpenCode 为 `once / always / reject`。分别验证停止或拒绝、单次允许、并发同意和迟到回复。两端返回同一决定，历史只有一个对应请求且不再待处理 |
| N4 · 结构化创建 | 两类通过 | 两类通过 | 每个组合均获得有效 ID 并完成实际交互。未验证高级启动选项、附件及端到端 Desktop 接管 |

每个版本运行一次完整 JVM 集成用例，包含两个 Agent 分支。上表中的协议结论不能代替[首版跨端验收](../orca/roadmap.md#首版发布检查)。

## N4 · 能力声明的对照实验

| 客户端附加声明 | 两个版本的 Codex 结果 |
| --- | --- |
| 无结构化能力 | `agentSession.agents` 和 `createSupport` 被拒 |
| 仅 `agent-session.structured.v1` | Agent 清单可读，`createSupport` 返回 `runtime_error / structured_agent_session_unsupported` |
| 上一行再加 `agent-session.structured.client-launch-mode.v1` | `createSupport.supported=true`。测试环境提供的初始权限选项为 `full-access`，创建时明确改用 `ask` |
| 完整测试声明及本地 CLI | 通过 `agentSession.create` 建立 Codex 与 OpenCode 会话，返回服务端确认的会话 ID 和 fence |

旧探针中的 `agent-launch.v1` 不能替代客户端启动模式声明。注册 Agent 对应的能力名为 `agent-session.structured.registered-agents.v1`。完整测试还声明 `agent-session.current-requests.v1`、`agent-session.turn-item.v1`、`agent-session.queued-messages.v2` 和 `agent-session.accepted-send.v1`。以上组合只在探针连接使用，正式客户端应按已实现的能力声明。

**支持查询与实际启动分别验收。** 未提供 CLI 的对照组中，1.4.300 对 OpenCode 返回 `supported=false, reason=agent`，提供 CLI 后变为支持。1.4.309 在无 CLI 对照中也能返回支持。1.4.300 缺少 Codex 时出现过 `createSupport=true`、`create.ok=false`、`ownerVerdict=exited`，但用原 ID 已能读取空历史。创建失败时先核对原 ID 与历史，不能直接生成新 ID 重建。Kiro 在本轮环境中 1.4.300 返回 `reason=agent`，1.4.309 返回支持。Claude 两版均返回支持。Kiro、Claude 均未启动验证。

## N1–N3 · 接入约束

1. **清单与历史**。核对 `session.tabs.listAll` 对应工作区的 `agentSenderAssociations.associations`，用结构化 `sessionId` 查询 `agentSession.history`。不存在的 ID 会得到 `agent_session_identity_required`。`nativeChat.readSession` 对不存在的 ID 却可能返回成功 RPC 内的 `notFound=true`，不能据此判断历史存在。底层 Provider 的 transcript ID 与 Orca 会话 ID 分开处理。
2. **事件与恢复**。`agentSession.subscribe` 先返回 `snapshot`，后续 `batch` 带来消息。使用 `history(direction=tail, limit=1)` 覆盖分页边界，按 `window.nextCursor` 向前读。离开前保存 `liveCursor`，重连后用 `after` 补读。游标由 epoch 与 sequence 组成，界面按条目 ID 和 revision 合并。`MobileClient.Rpc.call` 只读一份响应，探针为订阅使用单独连接。3A 通过 `followChat` 持续分发事件，关闭对应的 SSH 连接取消订阅。
3. **发送与确认**。写操作 envelope 含会话 ID、客户端操作 ID、预期 fence 和指纹。创建用空 fence，后续从服务端读取。操作 ID 使用 13 位毫秒时间戳、连字符和 32 位小写十六进制随机串。指纹为 `{method,sessionId,fields}` 递归键排序后紧凑 JSON 的 SHA-256。普通 UUID 曾触发 `operationIdInvalid`。协议层成功后仍需检查业务 `ok` 和 `refusal`。
4. **排队与断线**。首次发送前 `sendRecorded=false`。相同操作重复提交验证服务端去重，生产路径遇到不确定结果禁止自动重发。另一路测试在服务端已记录时丢弃发送连接的回包，再重连核对。忙时用 `delivery=queue-if-active`，排队中 `sendRecorded` 已经为真。必须同时核对队列、历史和轮次。停止用 `cancel`，继续通过原 ID 发送新轮次，未验证 `continueInterrupted`。
5. **请求与竞争处理**。`currentRequests` 需要版本号。旧版本会返回 `restart=true` 和新的 `marker.version`，用新版本重读 `json`。样本均为单页。审批和提问需要 `itemId`、`expectedRevision` 和服务端选项或回答。指纹方法名分别为 `agentSession.respondTo:approval` 和 `agentSession.respondTo:question`。两端提交不同答案时观察到 `agent_session_item_revision_stale`。相同答案可以同时收到成功回执，甚至返回不同修订号。验收以同一个决定、最终历史和请求消失为准。不能用成功回包数推断副作用次数。

## 复测

使用项目 JDK 17、已缓存 Gradle 依赖、OpenSSH、tmux 及对应发行包。`NODE` 为发行包的 Node 二进制，`ORCAD` 为对应的 `orcad.js`，`CODEX` 与 `OPENCODE` 指向本地 CLI 二进制。选择空闲端口和未使用的目录，每个版本单独运行。不要复制日常账号、CLI 配置或真实聊天记录。

```sh
PROFILE=.tools/t/phase3-309
python3 scripts/orca_fixture.py "$NODE" "$ORCAD" "$PROFILE" 29909 \
  --chat-codex "$CODEX" --chat-opencode "$OPENCODE"
```

显示 ready 后另开终端。OpenCode 1.19.5 首次启动可能等待插件依赖，导致首个 ACP 会话没有回复。本轮预先在隔离目录准备好与二进制匹配的 `@opencode-ai/plugin`，复用了此前测试目录的 `package.json`、`package-lock.json` 和 `node_modules`。全新环境可在启动测试前用下面的命令安装相同版本。只测 Codex 时省略 `--chat-opencode` 和安装步骤。

```sh
PROFILE=.tools/t/phase3-309
npm install --prefix "$PROFILE/.config/opencode" --no-audit --no-fund --save-exact @opencode-ai/plugin@1.19.5
python3 scripts/test_ssh.py --orca-fixture "$PROFILE" --orca-chat
touch "$PROFILE/stop"
```

[测试入口](../../scripts/test_ssh.py)只在显式选择 `--orca-chat` 时运行[协议用例](../../orca/src/test/kotlin/dev/mtmux/orca/Phase3ChatTest.kt)。[模型夹具](../../scripts/orca_chat_fixture.py)只监听回环端口。每轮使用随机新会话，结束后撤销两台测试设备。即使测试失败也要写入 `stop`，等待服务退出。只保存脱敏结果，勿提交测试目录、设备凭据、原始日志或对话。

## 仍待验证

- Desktop A 在独立 Server 创建、退出后由 Android 接管，再由 Desktop B 接回。重复同一审批的 Desktop 与 Android 并发提交，核实工具实际只执行一次。当前并发结论限于两个 Mobile 身份和服务端最终记录。
- 真实在线模型、跨主机与网络切换、正在生成时断线的增量合并、超长对话、请求多页及换版、真正跨端的权限差异。OpenCode 原生提问、Kiro 与 Claude 的实际运行分别补测。
- 本轮协议探针只覆盖 JVM，后续 [3A](orca-phase3a.md) 已接入 Android。3B 仍需处理请求版本与选项、队列和丢失回执，G3 仍待验收。
