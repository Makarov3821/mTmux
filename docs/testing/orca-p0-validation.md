# Orca P0 回归记录

2026-12-16，基于 `feat/orca-integration` 的 `8106040` 和本次工作区修改。[修复前的复现记录](orca-p0-review.md)保留原始结果。当前范围是 SSH 接入、多主机清单和交互终端。Native Chat、审批和项目管理留在后续阶段。

## RC2 后的终端回归（2026-12-19）

下文 12 月 16 日的只读默认值适用于当时的版本。当前打开可写终端时，先按源尺寸解析首帧，再开启有序输入并请求手机适配。适配失败时保留已开启的输入。仅查看和初始适配失败的画面按屏幕宽度缩放，手动选择「接管输入」可查看原始尺寸。断线或后台恢复沿用当前会话的选择。重新从首页打开按新会话处理。

在独立 Orca Server、临时 OpenSSH 和开启绘制的 Android 15 模拟器上运行下方 Android 用例。Standard × 1.4.309 和 Voice × 1.4.300 各通过 2 项。两组都检查了首次打开时的键盘、中文直接输入、编辑器与回车、远端 `stty size` 和 WebView 行列数一致、历史 Markdown 链接、切换目录后点开相对路径的 Markdown、SVG 和 PNG，以及手动只读后返回前台仍禁止输入。Standard 另验证断开 SSH 和终止 WebView 渲染进程后的原终端恢复。

Web 测试先复现了刷新时丢失点击、文件 URI 带入右括号和句号。修复后 18 项 Node 测试和 Chromium 终端、Markdown 与 HTML 预览通过。终端用例包含 320 px 窄屏、缩放后的 OSC 8 和图片路径、跨行路径、鼠标坐标与触摸期间链接被替换时取消打开。本轮未实测用户真机、桌面客户端同时操作或服务端拒绝适配的场景。

共用终端另跑了 4 项 Android 回归，使用临时 SSH 和 tmux，全部通过且没有跳过。覆盖直接输入、编辑后粘贴、键盘弹出时的历史和备用屏、文件预览及全屏程序鼠标事件。Standard 和 Voice 各 69 项单测通过。Orca 单测 32 项通过，另有 6 项环境用例跳过。Standard Debug Lint 为 0 错误、116 条警告。

## 2026-12-16 用户可以观察到的变化

- 自动生成邀请前核对 CLI、Runtime、进程、WebSocket 端口和固定回环监听。无法确认进程以固定回环地址启动时，可手动导入已有邀请。手动流程只连接 SSH 目标机的回环端口。已配置端口时可以跳过 CLI 发现。
- 注册后先保存加密设备密钥，再读回并认证。验证中断或目标变更时，授权页可以用原密钥重新验证。远端撤销需要 CLI 核实 Runtime、设备及操作结果。远端结果不明确时保留本机记录，可重试或单独移除本机授权。
- 首页按项目和工作区标识区分同名对象。请求从 200 条开始，扩大到足够覆盖清单，最大请求 10,000 条。截断或辅助查询被拒时标注部分结果，保留上一份完整缓存。过期状态不计入运行和待处理数。
- 打开和重连先查看，首个快照经 WebView 解析后才记入最近任务。工具里可选择输入或适配手机。普通查看、输入和自动重连不写显示模式。手机适配要求服务端确认已应用，正常离开时仅释放本会话取得的尺寸控制。
- WebSocket 依靠心跳判断静默，RPC 单独超时。快照、尺寸和增量按同一订阅顺序交给 WebView。队列最多等待 256 个事件、2,097,152 个 UTF-16 代码单元，解析超时 15 秒。解析确认在后台合并，失败后不重复发放额度。
- 前台恢复和短暂掉线时按原终端实例重新订阅。默认网络变化会触发存活检查，为此使用 Android 普通权限 `ACCESS_NETWORK_STATE`。空闲停止、授权失效、身份变化时停止自动重试。输入结果不明确时保留草稿，不重发输入或新建请求。
- 相对路径交给 Orca 的终端路径接口解析，无法确认时由用户确认路径。固定尺寸平移保留手势接收区域。系统缺少 WebView 提供程序时提示启用或更新并可重新加载。

## 如何复测

使用项目 JDK 17 和 Android SDK。三份隔离实例均由 `scripts/orca_fixture.py` 创建，各用独立 HOME、数据目录、工作区和回环端口。下例的 A、B、C 指向 `.tools/t` 下的不同夹具目录。每个目录生成 `fixture.json` 后再运行测试，结束后向相应目录写入 `stop` 文件，等待夹具退出。只使用临时设备、测试项目与临时密钥。请勿将邀请、凭据或未脱敏的仪器测试日志纳入提交。

```sh
python3 scripts/test_ssh.py --orca-fixture "$A" --second-orca "$B" --third-orca "$C" --long-orca-idle
python3 scripts/test_ssh.py --android --orca-fixture "$A"
python3 scripts/test_ssh.py --android --orca-fixture "$A" --orca-recovery
python3 scripts/test_ssh.py --android --orca-fixture "$A" --orca-stress
python3 scripts/test_ssh.py --probe-pty
python3 scripts/test_tmux.py
npm --prefix web test
npm --prefix web run test:browser
./gradlew --offline -Pkotlin.incremental=false -Pmtmux.orcaProbe=true \
  :app:testStandardDebugUnitTest :app:testVoiceDebugUnitTest \
  :app:assembleStandardDebug :app:assembleVoiceDebug \
  :app:assembleStandardDebugAndroidTest :app:lintStandardDebug
```

每轮 Android 用例单独启动一台测试模拟器，设置 `ADB` 和 `ANDROID_SERIAL`，使用新建的隔离夹具。恢复测试需要 API 29 以上的专用模拟器，会主动中断测试 SSH 并终止该应用的 WebView 渲染进程。持续输出测试需要保持屏幕常亮。正式界面测试在 `--android --orca-fixture` 下启用，协议探针可以独立运行。构建与 JVM 测试顺序执行，避免另一轮构建替换测试进程正在读取的 JAR。未提供真实夹具时的跳过项不计入通过数。

## 本轮结果

| 环境 | 已验证范围 |
| --- | --- |
| Orca 1.4.300 和 1.4.309 | 每个版本 17 项通过，0 跳过。三套同机隔离实例同时刷新、第四个端口不可达、克隆身份、撤销隔离、错误端口拒绝自动配对、75 秒无业务输入后回显、尺寸切换、文件路径和新建终端。201 条清单与同名项目用构造回包验证。 |
| Android 构建 | StandardDebug 与 VoiceDebug 构建成功，单测各 58 项通过。StandardDebug lint 为 0 错误、121 条警告。 |
| Android 15 模拟器 | API 35，WebView 124.0.6367.219，Orca 1.4.309。Standard 和 Voice 均通过协议探针与正式界面流程。另在独立 API 35 模拟器上中断 SSH 并终止 WebView 渲染进程，两次恢复后均校验原实例 ID 和命令回显。 |
| Android 8 模拟器 | API 26，Google APIs x86_64，Chrome WebView 69.0.3497.100，Orca 1.4.300。Standard 通过协议探针和正式界面流程。原 AOSP 镜像没有可用的 WebView 提供程序，单独验证了配对、提示和撤销。 |
| Web | 17 项 Node 测试通过。Chrome 中终端和 Markdown、HTML 预览通过，包括连续横移、最右侧链接、快照自动应答抑制。使用锁文件重新安装依赖并重建资产。 |
| 既有功能 | OpenSSH 回环下 core 83 项通过，PTY 可分配。独立 tmux 4 项通过。 |
| Android 共用终端 | API 35 开启绘制后，TerminalUiTest 两组共 14 项通过。覆盖像素与键盘、中文右边界、历史、最近任务和草稿、文件预览与宽表、渲染恢复、鼠标与触摸、选区、直接输入与粘贴、快捷回复和焦点绑定。 |

正式界面用例从已有 SSH 配置开始，经过 Keystore 保存和密钥认证，修改端口配置后用同一设备 ID 重新验证。随后从清单打开终端，检查只读默认值，切换输入、手机适配和恢复，在编辑器中输入算式并按回车，检查 WebView 快照出现运行结果。应用切至后台再恢复后，比对实例 ID、回显和只读状态。通过菜单撤销，要求服务端验证成功，清除本地授权和最近任务。模拟器只使用本地 OpenSSH 和测试实例。Voice 验证覆盖同一界面流程，未录音。

在 API 35 的专用 ATD 上，`debug.hwui.drawing_enabled` 默认是 0。第一次像素断言读取到空白画面。按[测试流程](webview-and-release-runbook.md)临时开启绘制后重跑两组用例，并再次验证 Orca 的断连和 WebView 渲染进程重建。测试后恢复本机设置。Android 8 的旧 WebView 无法直接解析上游脚本的可选链等语法。终端打包增加了面向 Chromium 69 的语法转换及少量 DOM 兼容处理。旧系统上的文档预览和宽表仍需专项回归。

## 十分钟持续输出

Android 15 的 StandardDebug 连接 1.4.309 隔离实例。真实编辑器提交命令后进入备用屏，循环 600 轮，每轮写入 2,400 行中文、Emoji 和数字，再输出轮次标记并等待一秒。命令生成 144 万行负载。首个阶段在 WebView 中检查轮次标记，每 10 秒断言输入仍可用且最近任务时间戳未改变，最后核对算式回显、后台恢复后的实例与回显、撤销及清理。两项仪器测试合计 632.171 秒，均通过。未观察到断线、重连或 ANR。

| 主进程 PSS，共 60 次采样 | MiB |
| --- | ---: |
| 最小 / 最大 | 192.9 / 205.7 |
| 首次 / 末次 | 196.4 / 198.0 |
| 前 10 次 / 后 10 次中位数 | 196.2 / 196.1 |

本轮使用 ATD 默认的关闭绘制设置，覆盖真实 SSH、加密、WebView 脚本、xterm 解析及额度确认。PSS 只统计应用主进程，未包含独立渲染进程。标记检查没有逐行比对 144 万行输出。实际像素、触摸和 WebView 恢复另在开启绘制的模拟器上检查。

## 仍需独立环境的发布验收

- **G0-02 与 G2**。Desktop A 创建，关闭全部客户端和 SSH，等待超过 15 分钟及实际空闲期限。正式 App 接管并发送标记，再次全部离线后由 Desktop B 接回。逐次比对 PID、启动标记、incarnationId 与离线输出。前期 CLI 接回记录保留在 [Mobile 验证记录](orca-mobile.md)。
- **G0-15**。已有加密、压缩、分段读、超限拒绝和 40,000 行突发输出证据。共享流、分段回复过期、逐帧缺口、开启绘制时的持续帧率及真机耗电仍需验证。
- **G0-16 与 G1**。需跨真实主机与无 systemd Pod 检查网络切换、SSH 半开、被动清单、空闲停止、Runtime 与 PTY 宿主分别重启、Pod 重建。确认不同主机离线不影响其他入口。
- **G2 设备体验**。需要真机强杀、旋转、输入法、真机 WebView 进程重建、真实 Agent、长语音草稿和不确定提交。无头服务在手机适配后异常断线可能保留手机尺寸。只读重连不会主动替其他客户端更改尺寸。旧式非 UTF-8 二进制鼠标序列在 Orca 文本通道会被拒绝。
