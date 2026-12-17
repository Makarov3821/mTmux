# Orca P0 集成评审与回归记录

> 这份记录保留修复前的复现步骤和结论。当前修复范围、运行方法和待验收场景见 [P0 回归记录](orca-p0-validation.md)。

2026-12-16，评审范围为 `feat/orca-integration` 上从 `73984d4` 到 `8106040` 的六个提交。验收依据是本地集成计划 v0.3 第 5、7、10、11 节，以及仓库的 [G0 决策](../orca/g0-decisions.md)和[协议矩阵](../orca/protocol-matrix.md)。

**建议保留现有协议栈，暂缓 G2 发布。** SSH 接入、加密、设备密钥、清单和实时终端已经在真实服务上贯通。当前最需要验证的是用户打开、离开、重连时是否仍在看同一进程，是否会改变别人的终端，以及输入和输出是否可靠。

## 项目结构和主要调用路径

- `:core` 管 SSH、跳板、指纹、空闲池、SFTP 和 tmux。新增的 [openLoopback](../../core/src/main/kotlin/dev/mtmux/core/SshClient.kt#L170) 在最终 SSH 会话里开通道。活动通道计入 commands，影响 isReusable。保留这个边界。
- `:orca` 是纯 JVM 模块。OrcaDiscovery 通过 SSH CLI 发现、生成邀请和撤销。OrcaSocket 与 MobileEncryption 处理流和加密。MobileClient 负责注册、短请求及早期探针，OrcaSessionBackend 拉清单，OrcaLiveTerminal 负责正式长连接。两套客户端重复实现握手、RPC 和分段读取，探针与正式应用的验证范围不同。
- `:app` 通过 ServerProfiles 保存双后端配置，OrcaAuthStore 使用独立 Keystore 密钥和 AAD。ServerHome 按主机刷新，只有 Orca 路径实际注册到 BackendRegistry。tmux 仍走原有探测与交接代码。MainActivity 直接管理终端会话、重试、输入和草稿。
- `web/` 的 xterm.js 通过 TerminalView 与 Android 通信。两种构建共用该路径。`:voice` 只随 Voice 引入，`test-audio/` 独立。新用例要验证语音生成的草稿最终发往哪个实例。
- `scripts/` 提供隔离实例与 SSH 夹具。默认 CI 不传 Orca 夹具变量，真实连接用例会跳过。

## 发布前应先处理

### 1. 配对必须先证明监听范围固定

[OrcaDiscovery.kt](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaDiscovery.kt#L74) 把 CLI 状态与另读的 metadata 拼接，配置端口可以覆盖探测端口。没有核对两处是否属于同一实例。[自动配对](../../app/src/main/java/dev/mtmux/OrcaPairingDialog.kt#L91) 仅判断当前监听是否为回环。当前地址无法证明服务启动时已固定 bind。本地 1.4.300 服务包的 createMobilePairingOffer 在特定条件下会调用 ensureNetworkExposure，未固定时存在扩大监听的风险。本次仅运行固定回环实例，未在非固定服务上尝试改变监听。

先比对 CLI、实例目录、Runtime、端口和固定监听证据。无法确认时禁止自动生成，提供手动邀请。导入路径当前仍依赖 CLI 的 runtimeId。补上已知端点的只读身份确认，注册前核对目标，保存后用新设备密钥重新认证。增加注册成功但本地写盘失败、重复配对和端口指向另一实例的用例。

### 2. 打开终端不应隐式接管尺寸

[MainActivity.kt](../../app/src/main/java/dev/mtmux/MainActivity.kt#L473) 在首页、重试和 WebView 恢复路径都传 PHONE_FIT。[attachExisting](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaLiveTerminal.kt#L476) 在订阅前就调用 setDisplayMode，连 VIEW_ONLY 也会写 desktop。切换模式时未基于 resize 的 applied 结果决定 UI 成功状态。G0 已记录无桌面订阅时异常退出可能让远端停留在手机尺寸。

默认按远端行列数查看。只在用户显式选择且确认有权限后切换控制状态。仅释放本会话实际取得的尺寸控制。验证首次打开、恢复、只读和输入模式都不主动改尺寸，拒绝适配时保持原几何。用第二个客户端检查所有路径下的实际 stty size。

### 3. 正式终端的空闲和重连

**已复现。** 使用临时 JVM 探针，经真实 OpenSSH 连接固定回环的 1.4.300，调用正式 OrcaLiveTerminal.attachExisting，使用 PHONE_FIT，收到首屏后不输入、不发业务 RPC，观察上限 72 秒。订阅在 89 ms 返回，95 ms 收到快照，60,095 ms 收到 Closed，原因为 `Orca reply timed out`。期间有 6 个 Pong。[readLoop](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaLiveTerminal.kt#L85) 对每次业务帧等待设了 60 秒期限。[Pong](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaSocket.kt#L78) 只更新活跃时间，不会唤醒业务帧队列。现有 ServerIsolationTest 只观察 12 秒空闲，使用 MobileClient。应把上述场景补成正式长连接测试，等待至少 75 秒后再发带标记的输入并检查回显。

[onStop](../../app/src/main/java/dev/mtmux/MainActivity.kt#L215) 会断开，onResume 只恢复连接池等本地状态。Closed 分支直接断开，普通网络中断没有自动重连。建议由心跳判断连接是否存活，将 RPC 请求期限和订阅等待分开。前台恢复或网络变化后先核实授权、实例和可写性，再订阅完整快照。明确空闲停止、撤销、身份不符时停止重试。禁止自动重放输入和创建。

### 4. 快照、增量与确认要经过同一条有序队列

- [事件分发](../../app/src/main/java/dev/mtmux/MainActivity.kt#L379) 对快照先切主线程，再由 renderAsync 投递一次。增量直接调用 renderAsync。主线程忙时，后来的增量可能先进入 JS，然后被快照 reset 擦掉。Output 还读取当前全局 wireToken，缺少快照分支的会话检查。切换 A → B 时 A 的迟到数据有机会进入 B。早期事件切换到实时派发时也没有保证先排空积压。
- [终端订阅](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaLiveTerminal.kt#L265) 发送后才设置 subscriptionId，极快的响应存在丢失窗口。正式页面在确认订阅和首个快照之前已开放输入、保存最近任务。应先登记请求，收到订阅与首屏确认后再进入可交互状态。
- [TerminalView.ack](../../app/src/main/java/dev/mtmux/TerminalView.kt#L298) 将回调投递到 UI 线程。[acknowledgeParsed](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaLiveTerminal.kt#L269) 累积 64 Ki 个 UTF-16 单元后直接调用 sendAckAsync，内部同步等待 RPC 最多 5 秒。失败后这批额度被丢弃。250 ms 定时分支才在后台执行。
- 每次订阅捕获不可变的会话标识，串行处理快照、尺寸和增量，限制等待解析的字节及事件数。确认统一交给后台串行发送，解析超时或缺口触发重新同步。用慢 WebView、延迟确认、切换主机及渲染进程重建测试顺序和隔离。

### 5. 固定尺寸横向平移会把触摸区域移出屏幕

在打包后的终端页面用 Chrome 复现。视口 412 × 500，调用 setConnection 后设置 120 × 40，写入 120 个字符，等待快照确认。沿 y=120 从 x=375 拖到 x=110。实际屏幕宽 1008 px，panX 变为 265，终端容器右边界从 412 变为 147。用 elementFromPoint 检查，x=210、400 从命中终端变为未命中。

[容器](../../web/index.html#L11) 固定为视口大小且裁切溢出，[平移代码](../../web/terminal.js#L170) 移动了整个容器。应固定视口和手势层，只移动内部网格。验证连续往返拖动、最右列链接、选区、鼠标坐标和键盘遮挡，重建应用资产后在 Android WebView 复测。

### 6. 授权撤销与清单写入存在锁顺序冲突

[首页写缓存](../../app/src/main/java/dev/mtmux/ServerHome.kt#L222) 时，[writeIfCurrent](../../app/src/main/java/dev/mtmux/OrcaInventoryCache.kt#L44) 持有缓存锁并调用 generation 取得授权锁。[移除本机授权](../../app/src/main/java/dev/mtmux/OrcaPairingDialog.kt#L359) 时，[clearLocal](../../app/src/main/java/dev/mtmux/OrcaAuthStore.kt#L213) 持有授权锁再取缓存锁。两者并发时 UI 线程可能死锁。这项为静态审查结论，现有单测只覆盖先清除、后写入。

建议按配置串行化授权变更与缓存发布，将文件读写和同步提交移出主线程。清除时取消在途任务，递增代次，并在发布 UI 前检查代次和写入结果。对多个 Store 实例共享同一份状态的场景也要验证。同步修复以下问题。

- [撤销流程](../../app/src/main/java/dev/mtmux/OrcaPairingDialog.kt#L210) 未先核实 CLI 所属 Runtime 和设备列表。失败也会清空本地记录，NOT_FOUND 被当作两端成功。保留待核实的设备标识，分别显示本机清理和远端结果。
- markRevoked 只标记并更新代次，保留加密密钥。clearLocal 未清理最近任务和内存草稿。草稿键缺少 profileId、授权代次和 incarnationId。确认撤销后清理相关数据，迟到的旧认证失败不得撤销新授权。
- [sshRouteRevision](../../app/src/main/java/dev/mtmux/ServerProfiles.kt#L26) 只描述 SSH。修改 Orca 端口、数据目录或 CLI 后，刷新和接入仍使用旧 record.port。增加独立的 Orca 目标修订，变更后先重新核实。最近任务和重试入口也要查 enableOrca。保存 tmux 路径变化时当前会删掉该主机所有最近任务，应保留 Orca 记录。

## G1/G2 其余缺口

| 项目 | 现状与应补用例 |
| --- | --- |
| 清单与实例身份 | [OrcaInventory.fetch](../../orca/src/main/kotlin/dev/mtmux/orca/OrcaInventory.kt#L41) 吞掉部分查询异常并固定 complete=true。1.4.300 本地服务包的 terminal.list 默认上限 200，返回 truncated 和 totalCount，支持 handles。打开时同样只查默认列表，可能误报目标消失。增加 201 个终端、部分失败及相同名称用例。接入时按能力定向核实实例，已有 incarnationId 而新结果缺失时禁止直接接管。 |
| 首页与能力 | 可创建和可接入被写死为 true，首页未使用 writable、orphaned 控制操作。项目视图按工作区名分组，可能合并同名工作区。agent.list 在 1.4.300 有 paneKey，现有 parseStates 只查 handle 一类字段。用真实脱敏回包验证 Agent 状态映射、项目 ID、缓存过期与嵌套 tmux 计数。 |
| 连接并发 | [ServerHome](../../app/src/main/java/dev/mtmux/ServerHome.kt#L95) 的 clients 是普通可变集合，Orca 在 IO 线程增删，tmux 和页面退出在主线程访问。将连接所有权集中到一个调度器或同步管理。三个服务器同时刷新期间进入终端、切后台、删除其中一台，核实其他连接和池中资源。 |
| 输入与预览 | 断连先清 wireToken 时，迟到的投递未知回调可能被忽略。切换模式可解除冻结，却沿用原输入会话和序号。验证长语音、粘贴和回车在断线时不重放。二进制鼠标输入通过 UTF-8 字符串转换可能丢失字节。预览基于工作区根目录，应补充 cd 到子目录后同名文件解析。 |
| 测试边界 | [Android 探针](../../app/src/orcaProbe/kotlin/dev/mtmux/OrcaProbeTest.kt#L30) 走 MobileClient，未经过 Compose、Keystore 和 WebView。ThreeServerG1Test 在 runBlocking 下使用默认 async 和阻塞调用，未证明真实并发及离线主机的等待时间。应加并发屏障和计时。 |

## 本次验证

| 测试 | 结果 |
| --- | --- |
| Gradle 离线全量重编，禁用 Kotlin 增量编译 | StandardDebug、VoiceDebug 均构建成功。两种 App 单测各 54 项通过。Voice 首轮增量构建有 8 项旧构造函数 NoSuchMethodError，全量重编后未复现。 |
| 原有 SSH、SFTP、PTY 和 tmux | `python3 scripts/test_ssh.py --probe-pty`，PTY 可用，core 83 项通过、0 跳过。`python3 scripts/test_tmux.py` 4 项通过。 |
| Orca JVM | 三个独立 HOME、数据目录、端口和工作区，同机运行 1.4.300，OpenSSH 回环。用 scripts/orca_fixture.py 启动，在 MTMUX_ORCA_G1_SERVERS 传入逗号分隔的三个目录，运行 `python3 scripts/test_ssh.py --orca-fixture <A> --second-orca <B>`。14 项通过、0 跳过。无夹具时有 5 项跳过。 |
| Web | npm test 的 4 个测试文件通过，npm run test:browser 的终端与预览检查通过。web/terminal.js 与打包资产一致。额外横移检查失败，结果见上。 |
| 正式长连接专项 | 1.4.300 静默 60 秒断开，结果见上。 |
| 未在本轮执行 | 1.4.309 复测、Android 8/15 正式界面与真机、跨机器和无 systemd Pod、Desktop 往返、长时压力、网络切换、真实 Agent 和语音交互。 |

## 后续提交顺序与验收

1. **先修连接和授权。** 将 60 秒静默、非固定监听、目标切换、撤销并发写缓存设为回归。统一配对和重试的身份检查，先修用户打开终端就改变远端尺寸的问题。
2. **再修终端数据流。** 抽出会话控制器，统一事件排序、解析确认、退出、断线恢复和输入结果。保留 tmux 原有交接和首屏保护。修复横移并补浏览器及 Android 交互测试。
3. **补 G1。** 处理截断、状态聚合和过期缓存。使用三台真实 Server，至少一台为无 systemd Pod。验证同名对象、局部故障、旧配置升级、双后端、普通 shell 和 tmux。
4. **补 G0/G2 发布证据。** G0 记录以 CLI 接回，未证明另一台 Desktop 接回。记录还缺 G0-15、G0-16 完整结论。用 Desktop A 创建，全部客户端和 SSH 离线超过 15 分钟及实际空闲期限，正式 App 进入并输入，再全部离线，Desktop B 接回。对比 PID、唯一标记、incarnationId 和离线输出。补手机强杀、键盘旋转、十分钟高密度输出、延迟确认和 WebView 重建。同步更新仍写着 APK 尚未依赖 Orca 的旧测试说明。根目录计划被 Git 忽略，建议将验收状态放入受版本管理的 docs/orca。
5. **G2 通过后单独交付终端版。** G3 先在独立 Server 上验证真实已有 Chat 的读取、发送、审批与恢复，再决定新建入口。协议矩阵已列出 structured_agent_session_unsupported，能力声明无法代替成功调用。G4 的项目管理、协作和通知后置。
