# BT Player — Phase 1 工作记录（备选与暂缓项留档）

> Phase 1（v7）批次 1、2、3 已全部实现并通过真机验收，历史实现与审查记录查 git。本文件仅保留备选方案排查清单与暂缓项的技术前置报告。

---

## 1. V7-39 备选方案（REOPEN）与 CUT 剩余风险留档
- **CUT 剩余风险**：落在 mpv 缓冲内的短跳如果超过 1 s 还没出画，旧连接被切断后 demuxer 可能把切断点当成文件末尾（实测未触发；若遇到，给触发条件加第 5 条「目标字节不在旧响应已读范围内」并查 `BtRange Rejected stale reconnect offset=…`）。
- **REOPEN 启用排查清单**（调试切换：`adb shell "run-as com.btplayer.app sh -c 'echo REOPEN > files/stale_committed_read_mode'"`，缺省与 Release 均为 `CUT`）：
  1. 重开耗时异常：查 `BtSeek Reopen for seek generation=…` 与 `Playback ready` 差值（预期约 0.55–0.95 s）。
  2. 状态丢失（未实机验证）：音轨/内封字幕/外挂字幕/倍速/画面比例/暂停状态若重置，查 `MpvPlayerController.reopenForSeek`。
  3. 误判播放结束：旧文件 `END_FILE` 被 `started == false` 跳过仅为代码推演。
  4. 异常类型：`reopenForSeek` 里 `check(...)` 抛 `IllegalStateException`，调用方只接 `IOException`，启用前先改。
  5. 重开期间 `saveProgress` 直接返回，重开失败时可能留下旧位置。

---

## 2. 待复测观察项
- **正常下载时开预览是否拖慢下载**：12-09 日志测预览时任务为暂停态，无法对比；需在任务正常下载时对比「不开预览 / 开预览 / 关预览」各 1 分钟速度，若稳定下降 30% 以上再立项。

---

## 3. V7-27 会话参数调优（暂缓）
- `engine/bt/NativeTorrentSession.kt` 已新增 `SessionTuning`，总开关 `APPLY_V7_27_TUNING = false`，保持 libtorrent 默认值，待需要调优并补测速后再定值。

---

## 4. V7-22 已校验分片直读（前置验证报告，暂缓）
> 结论：**有条件通过**（基于 libtorrent4j `v2.1.0-39` 固定 libtorrent 提交 `24a3adf` 且本项目使用 `setPosixDiskIO()`）。
- **核心结论**：posix 路径无用户态 store buffer，payload 写完即关句柄交给内核页缓存，`havePiece` 为真时字节已在内核页缓存或 `.parts`；边界片与优先级 0 文件可能落在 `.parts`，不可整片直读。
- **实现时必须加的 7 项防护**：① 默认关闭的运行时开关；② 仅在 `havePiece == true`、所有文件切片已应用优先级 >0（收到 `FILE_PRIO` 后确认）且任务无错时直读；③ 跨文件边界片、含 pad 文件或优先级 0 切片一律回退 `readPiece`；④ `FileChannel` 按 64–256 KiB 读，任何异常回退；⑤ 抽样与 `readPiece` 逐字节比对，不一致则本会话关闭直读；⑥ `HASH_FAILED` 或重检片不直读；⑦ 注释禁止把 `setPosixDiskIO()` 改回 mmap 默认值。
- **后续需补实验**：验证未选文件在 `.parts`、切播放收到 `FILE_PRIO` 后 payload 与 `readPiece` 一致、V7-30 移出再加回、跨文件边界片、强杀冷启动后直读、刚完成即直读及 32 MiB 内存对比。
