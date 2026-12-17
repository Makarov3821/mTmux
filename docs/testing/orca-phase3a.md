# Orca 3A · 在 Android 上接管已有对话

> 本文记录 3A 交付时的行为。后续审批、提问、队列和转写见 [3B 使用与验证](orca-phase3b.md)。

2026-12-17 · [A1–A4 验收目标](../orca/roadmap.md#phase-3a-接管已有会话) · [协议验证与隔离环境](orca-phase3-validation.md)

## 使用范围

1. 在已配对的 Orca 主机上刷新清单。从首页或项目视图点开带“对话”标记的 Codex 或 OpenCode 会话。开启隐私显示时，标题显示 Agent 和会话短标识。首页提供最近一次成功打开的对话快捷入口。
2. 在对话顶部加载更早的消息。向上阅读时新消息不会主动跳到底部。长按文字可选择，消息和代码块可分别复制。支持标题、项目符号、粗体、斜体、行内代码和围栏代码块。不会自动加载远程图片。
3. 空闲时可继续发送。正在执行的轮次有明确标识时可停止。后台或返回首页会断开本机订阅，远端继续执行。再次打开只连接原会话。缺失、重复或归属变化时拒绝接管。
4. 等待提问或审批时请在 Desktop 处理。发送结果不明时先核对服务端记录，未确认前保留草稿。点击“已核对，继续编辑”只解除编辑锁。草稿只存在当前 Activity 内存中，结束进程或重建 Activity 后不会保留。
5. 当前支持已验证的 1.4.300 和 1.4.309。未验证版本在读取能力可用时只读。Agent 运行在终端里的任务仍走终端。手机端新建 Agent、主动恢复中断轮次的专用 RPC、排队及审批操作均未开放。

## 实现与约束

- **A1**　以服务器配置、授权代次、Runtime、工作区、Agent 和会话 ID 隔离。打开和提交操作时重新验证清单，禁止按标题回退。最近任务和清单缓存使用脱敏标题，不写入消息正文。
- **A2**　[OrcaChat](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaChat.kt) 使用独立订阅通道。[ChatJournal](../../orca/src/main/kotlin/dev/mtmux/orca/ChatHistory.kt) 按条目 ID、修订和序号合并。重连或序号跳跃时使用 `after` 补读。版本代次变化、游标过期或补读不完整时，重读尾页并提示可能有缺口。
- **A3**　[原生页面](../../app/src/main/java/dev/mtmux/OrcaChatScreen.kt) 分开显示远程状态、最后同步时间和连接状态。识别运行、空闲、等待输入、等待审批、完成、失败、停止、未知。停止后旧轮次仍可能显示成功，因此还要检查最新停止记录。
- **A4**　[连接控制](../../app/src/main/java/dev/mtmux/OrcaChatController.kt) 在切换和退后台时废弃旧连接。发送和停止核对运行时版本标记，停止还需匹配原轮次。断线后按操作 ID 查询 `sendRecorded`，不自动重放。继续发送在原 ID 上发起下一轮。

## 验证

真实 OpenSSH、独立无头 Orca Server、Codex CLI 0.177.4 与 OpenCode 1.19.5。模型回复由本地回环端点提供。两台 Mobile 客户端使用不同密钥。测试会话由协议夹具创建，生产代码只接手已有会话。

| 环境 | 验证内容 | 结果 |
| --- | --- | --- |
| JVM 单元测试 | 同名与重复标识、乱序、同游标多批、删除、翻页、失效游标、状态与控制、草稿隔离、Markdown、缓存脱敏 | ChatJournal 4 项通过。Standard 和 Voice 应用测试各 61 项通过 |
| Server 1.4.300 和 1.4.309 | 两类 Agent，翻页、发送、订阅、拒绝过期停止、正常停止、SSH 断开、另一端发送、重连、中文续发、最终历史逐条对照 | 两版各 1 组通过，每组覆盖两个 Agent |
| API 35 Android 模拟器，Standard × 1.4.300、Voice × 1.4.309 | 从主机清单打开、发送、停止、前后台、续发、最近任务重开、两类 Agent 草稿隔离、撤销授权 | 两组通过。Voice 未测试语音录制 |

默认单元测试覆盖 core 56 项与 orca 16 项，其中包括上表的 ChatJournal 4 项。另有 core 27 项和 orca 6 项需要专用环境，默认跳过，单独执行的夹具结果另计。1.4.309 的单服务回归通过 19 项，包括 16 项单元测试和 G0、Mobile、终端三项真实服务测试。多服务隔离、三服务清单和 Chat 专项在该命令下跳过，Chat 专项另见上表。Standard 与 Voice Debug APK 均构建成功。Standard Android Lint 报告 0 个错误，114 条警告。两版 Android 测试各运行一条覆盖两种 Agent 的界面用例。此次没有运行桌面浏览器或 Android WebView 专项回归。

## 复测

按[隔离夹具说明](orca-phase3-validation.md#复测)准备两个版本的运行目录、CLI 与模型端点。每次只连接一台可清理的测试模拟器。在创建 `stop` 文件之前，依次运行以下命令。第一条写入本次独立生成的会话 ID，后续测试从同一实例清单打开这些会话。

```sh
python3 scripts/test_ssh.py --orca-fixture "$PROFILE" --orca-chat
python3 scripts/test_ssh.py --android --orca-fixture "$PROFILE" --orca-chat
python3 scripts/test_ssh.py --android --orca-fixture "$PROFILE" --orca-chat --android-variant voice
touch "$PROFILE/stop"
```

## 尚需跨端验收

在独立部署的 Server 上由 Desktop 创建同名长对话。用 Android 真机进入、切网、停止和继续，检查 Desktop 退出并重启后仍是同一会话。在手机向上阅读时让另一端连续发送，核对阅读位置、最终历史、审批状态和最后同步时间。另测远程撤销、会话被删除和路由变化。以上未计为通过。3B 的审批和提问仍是 G3 的必要部分。
