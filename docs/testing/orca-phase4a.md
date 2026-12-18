# Orca 4A · 提醒与工作区变更

2026-12-17 · [首版路线图](../orca/roadmap.md#phase-4a-提前交付) · [审批与回答](orca-phase3b.md)

## 在手机上使用

1. 在「设置 → Orca 提醒」中打开对应主机的开关。仅列出已配对且验证通过的主机。默认关闭。开启后，该主机在应用前台单独建立 SSH 订阅。折叠所在文件夹或离开应用会断开订阅。返回前台时检查当前待审批请求及最新一轮的完成状态。首次开启只提醒仍需审批的事项，已结束的历史任务不会刷屏。
2. 首页点击对应的提醒。隐私显示开启时可按主机别名或编号、Agent 和会话短编号辨认。点击时重新核实身份和当前状态。过期、已处理、已删除或无法验证的提醒不会进入其他会话。审批仍需在原会话里查看详情、选择选项并提交。
3. Android 13 及以上可另选「允许系统通知」。系统通知只提示事件类型，不携带主机、路径、会话标题、工具参数或正文。拒绝权限或关闭通知渠道后仍可用首页入口。离线、后台和进程被杀期间不保证推送，恢复时只展示当前有效事项。
4. 在原生对话标题栏点文件图标，或在 Orca 终端工具里点「工作区变更」。先选暂存区、未暂存或未跟踪的文件，再看差异或切换预览。已删除文件可看原文。这里展示整个工作区的变更，不能据此判定由哪个 Agent 写入。没有 Git 写操作。

## 实现边界

- [状态订阅](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaActivityFeed.kt)使用已配对 Mobile 身份。首个 `agentSession.subscribeStatus` 快照可能为空，状态帧也缺少轮次标识。事件只触发复查。每次订阅、周期补查和点击时结合清单、`history` 的最新轮次及 `currentRequests` 判断。问题、取消、失败和正在运行的轮次不会冒充待审批或成功完成。
- [Android 提醒](../../app/src/main/java/dev/mtmux/OrcaAlerts.kt)用主机、授权代次、Runtime、工作区、Agent、会话、类型及请求或轮次标识计算摘要。只持久化开关和去重、未读摘要。通知使用不可变的 PendingIntent。撤销、解绑、路由变化和身份冲突使订阅失效。处理后会移除旧审批，已查看的完成提醒不会因重连重复弹出。
- [只读变更](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaReview.kt)核对本机执行主机、工作区、原会话或终端实例。文件清单按路径和区域分开，最多显示 2,000 条。读取 `git.diff` 前后检查分支、HEAD、索引和文件条目。预览来自同一份差异的原文或新文，避免把工作区内容当成暂存内容。`files.readPreview` 仅用于验证工作区内容。若中途修改未改变这些元数据，客户端不能证明它与打开清单时的内容完全相同。需要最新内容时刷新重读。
- 二进制和截断结果不渲染为文本。两侧合计超过 524,288 个 UTF-16 单元、12,000 个换行或单行超过 16,384 个单元时提示在桌面查看。行差异计算限制在一百万个矩阵单元，超出后以整段替换显示。内容只保留在当前界面内存中。

## 复测

使用 [3A 复测流程](orca-phase3a.md#复测)的隔离目录与本地固定模型响应，启动夹具时增加 `--changes`。每个版本使用独立目录和端口。使用专用 API 35 模拟器，初始通知权限未授予。测试期间会给测试包授权。不要连接个人账号或日常设备。

```sh
python3 scripts/orca_fixture.py "$NODE" "$ORCAD" "$PROFILE" 29909 \
  --chat-codex "$CODEX" --chat-opencode "$OPENCODE" --changes
```

另开终端，先准备 OpenCode 的测试依赖。第一条命令写入两类测试会话标识。测试结束后停止夹具。

```sh
python3 scripts/test_ssh.py --orca-fixture "$PROFILE" --orca-chat
python3 scripts/test_ssh.py --android --orca-fixture "$PROFILE" --orca-chat
python3 scripts/test_ssh.py --android --orca-fixture "$PROFILE" --orca-chat --android-variant voice
touch "$PROFILE/stop"
```

## 结果与待验收项

- 两个独立无头 Server 1.4.300 和 1.4.309 经真实 OpenSSH 各通过一组双设备测试。Codex 和 OpenCode 均验证了状态事件、审批识别、另一台 Mobile 处理后旧请求消失和最新完成标识。Git 对照覆盖同一文件的 HEAD、暂存和工作区三个版本、中文空格文件名、未跟踪、删除、二进制、文件预览、文件改写、超限文件与失效会话。
- Android 15（API 35）只读模拟器，Standard × 1.4.309 与 Voice × 1.4.300 各有一组完整界面用例通过。每组覆盖两类 Agent 的前后台切换、原会话审批、完成提醒、草稿、差异和暂存区预览。Codex 路径在通知权限未授予时使用应用内入口。OpenCode 路径由测试框架授予通知权限，检查系统通知的可见性并触发通知携带的 PendingIntent。Voice 版另跑通了从只读终端打开两种差异和预览、返回后仍为只读的检查。未实测系统权限弹窗点拒绝、锁屏通知栏操作或 Voice 录音。
- JVM 的 Orca 单元测试 23 项通过，6 项环境用例默认跳过，专用夹具的运行结果单列。Standard 和 Voice 单元测试各 64 项通过，其中包括跨主机同名、授权和轮次变化、首次启用、重复提醒与重新连接。两种 Debug 应用包和测试包构建成功。Standard Debug Lint 0 错误、114 条警告。
- 待补 Desktop A 发起、手机接管、Desktop B 接回的实机对照，以及跨主机同名目标、真实断网、服务端撤销后点击旧通知、真机通知策略和真实项目中的变更核对。未运行桌面浏览器或 Android WebView 专项回归。模拟器结果不代表真机或 Desktop 已验收。
