# Orca Mobile 协议兼容矩阵（G0 实测）

- 传输及原始探针记录于 2026-12-15。2026-12-17 依照 [Phase 3 实测](../testing/orca-phase3-validation.md)更新结构化会话结论，依照 [4A 实测](../testing/orca-phase4a.md)补充状态订阅和只读变更。
- 客户端身份：`mobile` scope（Ed25519 设备密钥 + E2EE v2 + AES-256-GCM，经 SSH `direct-tcpip` 直连远端 `127.0.0.1`）
- 实测独立无头服务端版本：
  - **Orca 1.4.300**（`4599350580d7208ee13806f40d7f7c573b025147`，`protocolVersion = 3`，服务端声明 `447` 项 capability，终端宿主 `daemon-v73`）
  - **Orca 1.4.309**（`6c21a7f1b26fa222553c9dbaffd73342982b6369`，`protocolVersion = 3`，服务端声明 `463` 项 capability，终端宿主 `daemon-v74` + `pty-host-v1`）
- 复现入口：`python3 scripts/test_ssh.py --orca-fixture <fixture>`（执行 `MobileEncryptionTest`、`MobileIntegrationTest`、`G0ProtocolVerificationTest`、`ServerIsolationTest`）

> 说明：本矩阵记录独立无头 `orcad` 在真实 `mobile` 会话下的三项结果：**服务端声明**（路由表/capability）、**权限允许**（mobile 白名单放行）、**真实执行成功**（无头 `orcad` 实际返回 `ok: true`）。凭据、邀请和用户目录均已脱敏。

## 1. 传输、握手与能力基线

| 项目 | 1.4.300 实测 | 1.4.309 实测 | 关键细节与约束 |
| --- | --- | --- | --- |
| E2EE v2 + AES-256-GCM | 通过 | 通过 | X25519 + HSalsa20 + HKDF-SHA256，与上游 `MOBILE_E2EE_V2_VECTOR` 一致 |
| `pairing.registerDeviceKey` | 通过 | 通过 | 依赖 E2EE v2 `transcriptHashB64`；注册后服务端自动轮换下一次 `orca pair --mobile` 的 token |
| `transport.compressed-frames.v1` | 通过 | 通过 | `0x7a` 6 字节头 + 单 member gzip，40k 行爆发输出经 30 帧压缩至 13.8 KiB |
| `rpc.staged-reply.v1` | 已声明 | 已声明 | 单帧出站 >4 MiB 返回 `reply_staged`，客户端通过 `rpc.readStagedReply` 分段读取 |
| 入站单帧上限 | 1 MiB | 1 MiB | 封包前 JSON 限制 768 KiB - 128 B；超限在客户端拦截，防止服务端以 WS 1009 断开整条连接 |
| RFC 6455 Ping/Pong 保活 | 通过 | 通过 | 10s Ping / 25s 无入站判死；12s 空闲应用载荷 0 B，收到 Pong |
| 关键服务端 capability | `send-recorded.v1`、`binary-channels.v1`、`e2ee-v2-aes256gcm.v1`、`mobile-write-if-unchanged.v1` 均存在 | 同左（共 463 项） | 客户端必须在 `e2ee_auth` 声明对应 `clientCapabilities`，否则部分结构化接口返回降级格式或拒绝 |

## 2. Mobile RPC 方法实测矩阵

### 2.1 认证、清单与安全边界

| 方法 | 1.4.300 | 1.4.309 | 服务端声明 / 权限允许 / 真实执行 | 备注与错误 |
| --- | --- | --- | --- | --- |
| `status.get` | `ok` | `ok` | 是 / 是 / 是 | 返回 `appVersion`、`protocolVersion`、`capabilities`；每个回复均校验 `_meta.runtimeId` |
| `project.list` | `ok` | `ok` | 是 / 是 / 是 | 返回工作区所属项目列表 |
| `worktree.list` | `ok` | `ok` | 是 / 是 / 是 | 返回工作树列表 |
| `worktree.ps` | `ok` | `ok` | 是 / 是 / 是 | 返回工作树内运行进程与活动状态 |
| `session.tabs.listAll` | `ok` | `ok` | 是 / 是 / 是 | 返回标签与窗格清单 |
| `terminal.list` | `ok` | `ok` | 是 / 是 / 是 | 返回 `handle`、`incarnationId`、`ptyId`、`tabId`、`leafId`、`worktreeId`、`executionHostId`、`writable` |
| `agent.list` | `ok` | `ok` | 是 / 是 / 是 | 返回当前 Agent 列表 |
| `pairing.revokeDevice` | `forbidden` | `forbidden` | 否（仅 owner） / 否 / 否 | `Method 'pairing.revokeDevice' is not available to mobile clients`；连接保持可用。撤销须走 SSH CLI |
| `pairing.listDevices` | `forbidden` | `forbidden` | 否（仅 owner） / 否 / 否 | 同上 |

### 2.2 实时终端与控制

| 方法 | 1.4.300 | 1.4.309 | 服务端声明 / 权限允许 / 真实执行 | 备注、事件与幂等语义 |
| --- | --- | --- | --- | --- |
| `terminal.subscribe` | `ok` | `ok` | 是 / 是 / 是 | 声明 `terminalBinaryStream: 1` 与 `outputAck: 1`；接收 `0x74` 二进制帧（`SnapshotStart/Chunk/End`、`Output`、`OutputSpan`、`Resized`、`Metadata`） |
| `terminal.ackOutput` | `ok` | `ok` | 是 / 是 / 是 | 按 `streamToken` 与已解析 UTF-16 code units 累计确认 |
| `terminal.setDisplayMode` | `ok` | `ok` | 是 / 是 / 是 | 独立无头端默认 `desktop`。RC2 后可写终端打开时请求 `auto`，正常离开时恢复 `desktop`。仅查看时不请求适配 |
| `terminal.updateViewport` | `ok` | `ok` | 是 / 是 / 是 | 桌面模式下可能返回 `updated=true, applied=false`；开启 `auto` 后 `applied=true` 并真实调整远端 `stty size` |
| `terminal.openInputSession` | `ok` | `ok` | 是 / 是 / 是 | 返回 `inputSessionId`，绑定 `client.id = deviceId` |
| `terminal.send` | `ok` | `ok` | 是 / 是 / 是 | 携带 `inputSequence { sessionId, seq }`：首次返回 `accepted=true, writeSettlement.outcome=accepted, bytesWritten>0`；重复同 `seq` 返回 `accepted=true, bytesWritten=0`，命令仅执行一次 |
| `terminal.inspectProcess` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ terminal }`，只读查询进程状态 |
| `session.tabs.createTerminal` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree, title }`，在指定工作区新建普通终端 |
| `terminal.close` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ terminal }`，显式关闭终端（独立于断开连接） |
| `session.readTerminalScrollback` | 未在无头注册 | `method_not_found` | 白名单有 / — / 否 | 独立无头 `orcad` 未注册该 handler；历史读取以 `terminal.subscribe` 快照为准 |

### 2.3 Native Chat、Agent、文件、Git 与协作（G3/G4 实测探针）

| 方法 | 1.4.300 | 1.4.309 | 服务端声明 / 权限允许 / 真实执行 | 备注与 G3/G4 限制 |
| --- | --- | --- | --- | --- |
| `agentSession.agents` | `ok` | `ok` | 是 / 是 / 是 | 声明 `agent-session.structured.v1` 后可查。注册 Agent 的能力名为 `agent-session.structured.registered-agents.v1` |
| `nativeChat.readSession` | `notFound` | `notFound` | 是 / 是 / 仅测不存在的 ID | RPC 成功但结果为 `notFound=true`。原探针没有读到真实 transcript |
| `agentSession.history`、`subscribe` | 通过 | 通过 | 是 / 是 / 是 | 真实会话的 tail、before、after、snapshot、batch。不存在的会话返回 `agent_session_identity_required` |
| `agentSession.create` | 通过 | 通过 | 是 / 是 / 是 | [3C](../testing/orca-phase3c.md) 两类 Agent 可带首条消息。丢失回执按原 ID 查清单和历史，创建失败也可能留下记录 |
| `agentSession.modelCatalog`、`options` | 通过 | 通过 | 是 / 是 / 是 | Codex 核对模型和推理档位，OpenCode 测试模型无推理档位。两者均核对询问权限 |
| `agentSessionAttachment.uploadStart`、`uploadAppend`、`uploadCommit`、`uploadAbort` | 通过 | 通过 | 是 / 是 / 是 | 测试文档与 PNG。取消未提交的上传和删除已提交附件是不同操作 |
| `agentSession.rename`、`delete` | 通过 | 通过 | 是 / 是 / 是 | 仅在测试会话操作。删除对话后服务端可能保留已上传附件 |
| `agentSession.send`、`sendRecorded`、`cancel` | 通过 | 通过 | 是 / 是 / 是 | 同 ID 去重、回执丢失核对、忙时排队、停止和原会话续发。排队中已可查询到记录 |
| `agentSession.currentRequests`、`respondToApproval` | 通过 | 通过 | 是 / 是 / 是 | Codex 和 OpenCode 的单次允许及停止或拒绝，双设备核对最终决定 |
| `agentSession.respondToQuestion` | Codex 通过 | Codex 通过 | 是 / 是 / 是 | 选项、自由文本与不同答案竞争。OpenCode 未测 |
| `agentSession.createSupport` | 按环境 | 按环境 | 是 / 是 / 是 | 原探针缺少 `agent-session.structured.client-launch-mode.v1`，两版都返回 `structured_agent_session_unsupported`。补充后本轮 Codex 与 OpenCode 返回支持。仅查询支持不能证明可启动 |
| `files.readDir` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree, relativePath }` |
| `files.resolveTerminalPath` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree, pathText, terminal }` |
| `files.readPreview` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree, relativePath }` |
| `files.stat` | `ok` | `ok` | 是 / 是 / 是 | 返回 `size`、`isDirectory`、`mtime`、`mode`、`ctime` |
| `files.readDocPreview` | 需附加预览上下文 | 需附加预览上下文 | 是 / 是 / 需完整入参 | 除 `worktree`/`relativePath`/`entryRelativePath` 外还校验路径上下文；G4 按完整契约接入 |
| `agentSession.subscribeStatus` | `ok` | `ok` | 是 / 是 / 是 | [4A 实测](../testing/orca-phase4a.md)。首包可为空，收到事件再核对历史和当前请求 |
| `git.status` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree }`，同一路径可同时出现在暂存区和工作区 |
| `git.diff` | `ok` | `ok` | 是 / 是 / 是 | 入参 `{ worktree, filePath, staged }` |
| `orchestration.workerDockRead` | 路由存在 | 路由存在 | 是 / 是 / 需字符串 `party` | 入参 `party` 为字符串地址（非对象）；仅只读 |
| `orchestration.dispatch` | `forbidden` | `forbidden` | 否（mobile 不允许） / 否 / 否 | `Method 'orchestration.dispatch' is not available to mobile clients`。G4 协作范围收窄为只读 Worker 列表与审批回复 |

## 3. 上游源码参考

- 路由与手机白名单：`src/main/runtime/rpc/server/runtime-rpc-mobile-method-routing.ts`、`runtime-rpc-mobile-paired-desktop-methods.ts`、`runtime-rpc-mobile-agent-session-methods.ts`
- 帧限额与分段响应：`src/shared/remote-runtime/remote-runtime-memory-limits.ts`、`src/shared/remote-runtime/rpc/runtime-rpc-staged-reply.ts`
- E2EE v2 与压缩帧：`src/shared/remote-runtime/e2ee/paired-e2ee-v2-key-schedule.ts`、`paired-e2ee-compressed-frame.ts`
- 终端二进制流：`src/shared/terminal/stream/terminal-stream-protocol.ts`
