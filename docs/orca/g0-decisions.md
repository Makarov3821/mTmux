# Phase 0（G0）技术验证结论与架构决策记录

- 日期：2026-12-15
- 2026-12-16 复核认为当前证据支持继续开发 G1 和 G2。独立 Desktop 往返、G0-15 与 G0-16 的完整验收仍待完成，详见 [P0 回归记录](../testing/orca-p0-validation.md)。
- 2026-12-17 [路线图](roadmap.md)将 G3 限定为已有会话的接管与交互。下表保留原探针结果，真实会话与新建能力分开验收。
- 验证基线：mTmux `0.9.8`（`73984d4`）、Orca `1.4.300` 与 `1.4.309`、Android 8（API 26）与 Android 15（API 35）模拟器
- 协议矩阵见 [protocol-matrix.md](protocol-matrix.md)，运行步骤见 [orca-mobile.md](../testing/orca-mobile.md)

## 1. 关键架构决策

| 决策项 | 选定方案 | 实测依据 |
| --- | --- | --- |
| 官方客户端授权身份 | **仅使用 `mobile` scope**，配对后立即通过 `pairing.registerDeviceKey` 注册 Ed25519 设备密钥并废弃初始 bearer token | 全部 P0/P1 核心终端与清单方法均在 `mobile` 白名单内；注册后服务端自动轮换下一次邀请 token（R-07）；撤销设备走本机 SSH CLI |
| 维持固定监听范围 | 仅接入 `--bind 127.0.0.1` 的独立 Server；配对仅调用 `orca-ide pair --environment local --mobile --address 127.0.0.1 --json`，绝不调用 `--mobile-pairing` | `ServerIsolationTest` 核对配对前后 `orca-runtime.json` 监听器列表完全不变，不会扩大为全网卡监听（R-03） |
| 传输与身份校验 | 使用 `:core` 的 SSH `direct-tcpip`（`SshClient.openLoopback`）+ 纯 JVM `Java-WebSocket` 直接读写 channel 流，不绑定手机 `127.0.0.1` 监听端口 | 彻底避免手机上其他 App 访问未鉴权本地端口（R-06），同时保持 `AndroidManifest.xml` 的 `usesCleartextTraffic="false"` 不变（R-10）；每次握手严格校验 Curve25519 `publicKeyB64` 与 `_meta.runtimeId` |
| 终端流模式取舍 | **G1/G2 采用 `terminal.subscribe` + `terminalBinaryStream: 1` + `outputAck: 1`**（单连接单活动终端二进制流）；`terminal.multiplex`（`0x6d` 通道）留作后续多终端并发按需扩展 | 40,000 行（600,454 UTF-16 units）爆发输出经 `0x7a` gzip 仅占 13,796 B，期间控制 RPC 正常响应，协议实现简洁可控 |
| 全客户端离线存活条件 | 独立 `orcad` 由终端守护进程托管 PTY（1.4.300：`daemon-v73`；1.4.309：`daemon-v74` + `pty-host-v1`），Linux systemd user service 需开启 `loginctl enable-linger` | 1.4.309 无客户端空闲 **1033 秒（17 分 13 秒）**、1.4.300 空闲 **1190 秒（19 分 50 秒）** 均未触发空闲停止；重连后 `handle`、`incarnationId`、`PID` 与离线输出完整保留 |
| 模块边界与依赖 | 协议与加密实现放在独立纯 JVM 模块 `:orca`（依赖 `:core`、`Java-WebSocket 1.6.0`、`okio 3.12.0`、`kotlinx-serialization-json 1.9.0`、`tweetnacl-java 1.1.2`、`bcprov-jdk18on 1.83`） | 纯 JVM 可直接对真实 SSH + Orca 跑集成测试；`app` 仅在 Phase 1 正式接入；新增依赖均为 MIT/Apache-2.0（GPL-3.0 兼容）且 **0 新增原生 `.so` 库** |

## 2. G0-01 ～ G0-16 验收证据汇总

| 编号 | 结果 | 实测证据 |
| --- | --- | --- |
| G0-01 | 通过 | 4 台非默认端口实例（27851–27854），在 `ORCA_ENVIRONMENT=missing` 条件下通过 `--environment local` 准确发现本机 `runtimeId` 与监听器 |
| G0-02 | 部分通过 | 1.4.309（`.tools/t/gc`，空闲 **1033s**）经 Android 15 接管并执行双尺寸中文回显，CLI 接回确认原 `incarnationId`、`PID=131`、守护进程托管（`daemon-v74` + `pty-host-v1`）与离线/手机输出完整；1.4.300（`.tools/t/ge`，空闲 **1190s**）确认原 `incarnationId`、`PID=125`、`daemon-v73`；本机 `Linger=yes` |
| G0-03 | 通过 | SSH 直连、两级跳板转发、闭口端口拒绝转发、活跃流中途关闭 SSH 取消均通过，关闭通道后 `ssh.isReusable() == true` 且后续 `exec` 正常 |
| G0-04 | 通过 | 1.4.300 与 1.4.309 完成 `mobile` 配对、Ed25519 注册、重连、错误服务端公钥拒绝、CLI 撤销后重连拒绝；`pairing.revokeDevice`/`listDevices`/`orchestration.dispatch` 返回 `forbidden` 且不破坏连接 |
| G0-05 | 通过 | 配对前后 `orca-runtime.json` 的 `transports` 数组完全一致，未扩大监听范围 |
| G0-06 | 通过 | 40,000 行中文 + Emoji + SGR + alternate screen（`\x1b[?1049h`/`l`）快照与增量连续，`outputAck` 精确匹配 600,454 字符无偏差 |
| G0-07 | 通过 | `openInputSession` + `inputSequence` 首次返回 `accepted=true, writeSettlement.outcome=accepted`，重发同一 `seq=1` 返回 `bytesWritten=0` 且磁盘标记仅写入 1 次（`hits=1`）；断线重连后快照保留此前输出 |
| G0-08 | 通过 | 顺序缩放（`120×40` → `60×32` → `104×20` → `80×24` → `120×40`）通过；双设备并发下手机异常断开时第二客户端持续可用，**并发现**：无头端在无桌面订阅者时不会自动恢复尺寸（停留在 `28×64`），需显式 `setDisplayMode("desktop")` 或由桌面客户端接回 |
| G0-09 | 通过 | Orca PTY 内运行隔离 `tmux`（`mouse on`），缩放传播至 `62×19`，发送 SGR 滚轮上移（`\x1b[<64;5;5M`）成功进入 copy-mode（`pane_in_mode=1`） |
| G0-10 | 通过 | 40k 行大输出期间 `terminal.list` RPC 正常返回；接收队列有界（12 MiB 帧队列 / 2 MiB + 256 事件流队列）；800 KiB 入站请求在客户端拦截；12s 空闲收到 RFC 6455 Pong |
| G0-11 | RPC 探针及双设备协议验证通过 | 2026-12-17 补测两类 Agent 的历史、事件、发送和审批，提问验证 Codex。见 [Phase 3 验证](../testing/orca-phase3-validation.md)，Desktop 与 Android 往返仍待验收 |
| G0-12 | 通过 | 两个 1.4.309 实例（`ga`、`gb`）并行连接且存在同名 `mtmux-g0` 终端；跨实例密钥被拒；撤销 A 机设备不影响 B 机实时流与查询 |
| G0-13 | 通过 | 见第 3 节资源与包体实测 |
| G0-14 | 通过 | `OrcaProbeTest` 在 **Android 8（API 26，`g0-26`）** 与 **Android 15（API 35，`g0-35`）** 模拟器上均 1/1 通过，完成配对、接管、双尺寸调整、断线重连快照衔接与撤销。2026-12-16 补测 [正式界面](../testing/orca-p0-validation.md) |
| G0-15 | 部分通过 | 设备密钥、v2 握手、独立终端流、压缩与未压缩帧、超限请求、分段读取已覆盖。共享流与分段过期仍需验证。 |
| G0-16 | 部分通过 | 75 秒静默、前台恢复、主动中断测试 SSH 及 WebView 重载后确认原实例。仍需验证 SSH 半开、空闲停止、被动清单与宿主重启。 |

## 3. 资源与包体实测（G0-13）

- **连接数**：每台活跃 Orca Server 复用 1 条 SSH `direct-tcpip` 通道承载 1 条 WebSocket 控制+终端连接。
- **突发与空闲流量**（`ServerIsolationTest`，1.4.309）：
  - 40,000 行中文/Emoji 突发输出（600,454 字符）：下行 `13,796 B`（30 帧 `0x7a` gzip 压缩），上行 `4,512 B`。
  - 12 秒空闲期：应用层收发 `0 B`，RFC 6455 Ping/Pong `1` 次。
- **独立服务端内存参考**（空工作区 + 1 活跃终端，运行 >25 分钟）：
  - `orcad-server.js`：RSS 约 `414–496 MiB`（1.4.309 414–486 MiB；1.4.300 496 MiB）
  - 终端守护进程 `daemon-entry.js`：RSS 约 `94–99 MiB`
  - `orca-terminal-host`（1.4.309）：RSS 约 `0.8–1.3 MiB`
- **APK 体积增量**（`standardDebug`，`isMinifyEnabled = false`）：
  - 无 `:orca` 基线：6 个 DEX，DEX 压缩总计 `13,604,819 B`（12.97 MiB），APK `22,745,567 B`（21.69 MiB）
  - 含 `:orca`（`-Pmtmux.orcaProbe=true`）：7 个 DEX，DEX 压缩总计 `14,069,076 B`（13.42 MiB），APK `22,770,162 B`（21.72 MiB）
  - **净增量**：DEX 压缩增量 **`+464,257 B`（+453.4 KiB）**，APK 总增量 `+24.0 KiB`，新增原生 `.so` 文件数为 **`0`**（不影响 Standard / Voice ABI）。

## 4. 纳入 G2 / G3 / G4 的已知限制与待跟进项

1. **异常断连后的尺寸恢复（G2）**：独立无头端在手机于 `phone-fit` 模式下异常断连后，若无桌面端接管不会自动切回 `desktop` 尺寸。mTmux 正常离开终端须调用 `terminal.setDisplayMode("desktop")`，并在 UI 明确提供“恢复桌面尺寸”操作。
2. **历史滚动条接口（G2）**：`session.readTerminalScrollback` 在独立无头 `orcad` 上返回 `method_not_found`，终端历史以 `terminal.subscribe` 快照预算为准。
3. **无头端结构化 Agent 启动（3C）**。原探针未声明 `agent-session.structured.client-launch-mode.v1`。补充后，两个版本均能在隔离环境新建 Codex 和 OpenCode 会话。按[协议矩阵](protocol-matrix.md)逐项校验实际可用性，不能仅依据支持查询开放创建入口。
4. **协作能力边界（G4 范围收窄）**：`mobile` scope 禁止 `orchestration.dispatch` 及 Worker 停止/清理，仅开放只读 Worker 列表与审批回复；`pairing.revokeDevice` 亦不开放给 `mobile`，服务端撤销走 SSH CLI。
5. **WebView 消费确认与高密度渲染（G2）**：G0 探针已验证协议层 `outputAck` 与 Android 8/15 加密/传输，2026-12-16 已完成正式界面的固定尺寸与十分钟持续输出回归。关闭绘制的 ATD 压测与开启绘制的像素验证分开记录，见 [P0 回归记录](../testing/orca-p0-validation.md)。
