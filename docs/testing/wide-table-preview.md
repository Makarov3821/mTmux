# 宽表预览验证

点按终端表格时，应用检查点按位置附近的框线和列分隔符。链接优先处理。表格候选通过现有 SSH 连接查询绑定的 tmux pane，核对实际显示位置和历史位置。查询以一次 SSH 执行请求读取物理行和拼接后的逻辑行，在返回前再次核对 pane 和画面。检查范围以当前可见区域为中心，不下载整段滚动历史。

匹配成功后，应用使用独立的只读终端网格展示表格。横向滑动移动该网格的可见区域，不调整远端 pane 的尺寸或滚动位置。完整的单线边框表格可恢复软换行。当终端写入的是独立短行、边框缺失，或者有多段相同可见内容时，应用无法可靠定位表格。

本次使用 tmux 3.4、隔离的 OpenSSH 夹具，以及 API 35 的专用 Android 模拟器验证。

- 核心 78 项通过，覆盖从真实历史恢复表格，以及切换活跃 pane 后拒绝读取旧目标。
- Standard 的定向 Android 用例实际执行并通过。用例从宽终端生成中英混排表格，缩到手机宽度后先点按表格中的文件链接，再直接点按折行文字打开宽表预览。验证了横向滑动、键盘保持收起，以及关闭后远端历史位置和 pane 宽度不变。
- Standard 和 Voice 各 50 项应用单元测试、两个 Debug 构建及 lint 通过。Web 单元测试及 Chromium 终端和文件预览检查通过。

Android 用例可用以下命令在配置好的测试设备运行：

```bash
python3 scripts/test_ssh.py --android --android-variant standard \
  --test-class 'dev.mtmux.TerminalUiTest#wideTablePreviewRecoversWrappedHistoryAndScrollsHorizontally'
```

Android 验证范围为 Standard 定向用例，未运行全量 Android 矩阵。原始 XML 和截图保存在本地测试输出目录。
