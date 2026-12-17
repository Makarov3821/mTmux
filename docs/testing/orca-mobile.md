# Orca Mobile 协议验证

独立 JVM 模块 `:orca` 通过 `:core` 的最终 SSH 会话建立 direct-tcpip 通道。Standard 和 Voice 均依赖此模块。`-Pmtmux.orcaProbe=true` 只为 Android 测试添加 Orca 探针。请只在独立测试实例上运行。正式界面的验证步骤见 [P0 回归记录](orca-p0-validation.md)。

## 运行条件

`./gradlew :orca:test` 验证上游密钥派生向量、请求长度限制、帧方向和序号。未提供测试环境时，真实连接用例显示为跳过。

真实测试需要 Linux、OpenSSH、tmux、项目的 JDK 17 和一个单独运行的 Orca Server。将所有临时文件放入项目已忽略的私有目录，设置 TMPDIR。使用独立 HOME、独立配置目录和空白项目，固定监听 127.0.0.1。启动时关闭自动邀请。确认实际版本和监听地址，使用这个实例生成的 CLI 入口。检查入口脚本是否覆盖 ORCA_USER_DATA_PATH。

| 环境变量 | 内容 |
| --- | --- |
| MTMUX_ORCA_TEST_CLI | 实例专用 orca-ide 的绝对路径 |
| MTMUX_ORCA_TEST_ID | 该 CLI 执行 status --environment local --json 返回的 result.runtime.runtimeId |
| MTMUX_ORCA_TEST_PORT | 该实例的实际 WebSocket 端口 |
| MTMUX_ORCA_TEST_TERMINAL | 测试终端 handle。未指定时仅验证连接、认证、清单及撤销 |

在隔离项目中创建名为 `mtmux-g0` 的普通 Bash 终端。执行以下指令，保留 shell，等待其输出后再运行测试。

```sh
export MTMUX_RUN=$$
echo "G0-START-$MTMUX_RUN"
sleep 3
echo "G0-OFFLINE-$MTMUX_RUN"
```

在仓库根目录运行 `python3 scripts/test_ssh.py --orca`。脚本创建临时 OpenSSH 服务。测试校验 Runtime ID，获取 Mobile 邀请，注册 Ed25519 设备密钥，以设备密钥重复登录，再通过两个跳板通道读取清单。终端用例核对 handle、名称和快照标记，发送带随机标记的中文命令，用实时输出检查原 PID 和 stty size。用例结束时恢复桌面模式、撤销测试设备并核实重新认证被拒绝。

测试结束后，通过实例专用 CLI 核对设备列表、终端 PID 和恢复的行列数。关闭测试终端和实例，确认其守护进程已释放。中断时仅清理此次测试创建的设备与进程。邀请和密钥不得进入报告。

## 2026-12-15 验证记录

使用本机独立 orcad，CLI 与 status 均报告 1.4.309。通过真实 OpenSSH 直连及同机两级转发完成 E2EE v2、AES-256-GCM、设备注册、重连、状态及项目和终端清单读取。撤销后同一密钥重新认证被拒绝。关闭 Orca 通道后 SSH 仍可执行命令。

Mobile 订阅声明 terminalBinaryStream，按 streamId 接收二进制快照和增量。设备密钥认证后的终端 client.id 使用注册设备 ID。严格输入会话连续提交三条命令，均收到 accepted 和实际回显，PID 保持一致。

| 操作 | 远端实际列数 × 行数 |
| --- | --- |
| 初始桌面模式 | 120 × 40 |
| 开启自动适配并更新视口 | 60 × 32 |
| 横向调整 | 104 × 20 |
| 再次调整 | 80 × 24 |
| 恢复 desktop 后由 CLI 检查 | 120 × 40 |

独立服务保持桌面尺寸时，视口更新可能返回 updated=true、applied=false。仅在用户主动选择手机适配时设置 auto。普通尺寸变化无需设置 claim。确认 applied 后仍通过远端实际尺寸验证效果。

本次使用单台机器和一个服务实例。

### 2026-12-15 G0 补充验证（1.4.300 和 1.4.309、同机多实例与 Android 8/15）

在同机隔离目录 `.tools/t/ga`、`gb`、`gc`（均 1.4.309）与 `.tools/t/ge`（1.4.300）上执行了以下验证。接回端使用 CLI，仍需单独验证 Desktop 往返。

- **双实例隔离与突发输出（`ServerIsolationTest`）**：`ga` + `gb` 并行连接同名 `mtmux-g0` 终端；跨实例密钥被拒；撤销 `ga` 不影响 `gb`；40,000 行中文/Emoji + alternate screen（600,454 字符经 30 帧 `0x7a` 压缩仅传 13,796 B）期间 `terminal.list` 正常响应、800 KiB 超限请求客户端拦截、12s 空闲流量 0 B 且收到 Pong。
- **超 15 分钟全离线接管（G0-02）**：`gc`（1.4.309，空闲 1033s）经 Android 15 接管后由 CLI 接回，原 `incarnationId`、`PID=131`、守护进程托管（`daemon-v74` + `pty-host-v1`）与离线/手机输出完整保留；`ge`（1.4.300，空闲 1190s）接管与接回确认原 `incarnationId`、`PID=125`、`daemon-v73`；本机 `Linger=yes`。
- **双版本协议与边缘场景（`G0ProtocolVerificationTest`）**：1.4.300（447 caps）与 1.4.309（463 caps）均通过闭口端口转发失败、取消、权限边界（`pairing.revokeDevice`/`orchestration.dispatch` 返回 `forbidden`）、R-07 注册后邀请自动轮换、重复 `inputSequence` 幂等（`bytesWritten=0, hits=1`）、双设备并发与手机异常断连观察、嵌套 `tmux` 缩放与 SGR 滚轮 copy-mode、以及清单/终端/Chat/文件/Git RPC 探测。
- **Android 8 与 Android 15 真环境探针（`OrcaProbeTest`）**：在 `g0-26`（Android 8.0 / API 26）与 `g0-35`（Android 15 / API 35）模拟器上均 1/1 通过，保持 `usesCleartextTraffic="false"` 且未开放手机本地监听端口。
- **离线回归与包体**：`./gradlew :core:test :orca:test :app:assembleStandardDebug` 通过；包含 `:orca` 时 DEX 压缩增量 `+453.4 KiB`（0 新增 `.so`）。

详细协议矩阵与架构决策见 [protocol-matrix.md](../orca/protocol-matrix.md) 与 [g0-decisions.md](../orca/g0-decisions.md)。
