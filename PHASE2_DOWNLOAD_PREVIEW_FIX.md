# 下载慢 / 预览出不来 / 播放无画面：排查结论与修复计划

> [审查·Claude 12-11] 范围只含下载、预览、播放无画面，搜索不在本文范围。
> 依据：`btplayer-patch-d-full-logcat.txt`（vivo / MTK，sdk=36，19:18:11 至 19:22:38，PID 27477）和源码阅读。
> 标记：【事实】日志或代码直接可见；【推断】基于事实的判断，需要 Codex 验证；【待测】需要真机数据。

---

## 1. 日志事实

1. 【事实】BTPlayer 进程没有崩溃、ANR 或 FATAL。日志里的 ClassNotFound 等异常来自 QQ（PID 12062）。
2. 【事实】预览共 4 次，全部以 `Preview cancelled stage=缓冲头尾索引` 结束，从未进入「打开解码器」和「抽帧」：
   - 19:19:16 到 19:19:29，13 秒
   - 19:20:17 到 19:20:20，3 秒
   - 19:20:58 到 19:21:05，7 秒
   - 19:22:29 到 19:22:37，8 秒
   - 4 次的 `Closed preview ticket` 都记在主线程。25 秒无进度看门狗和 5 分钟上限都没触发，所以是 UI 或生命周期取消。
3. 【事实】文件是 MP4，moov 在文件头，`bytes=32..5946041`（约 5.67 MiB）。分片 256 KiB，启动分片 `0..22`（23 片）。预览要等这 23 片全部验证后才会打开解码器。
4. 【事实】预览进度会保留在磁盘上。第 3 次只缺 `16-21`，第 4 次只缺 `17-18,21`。第 4 次离开时只差 3 片。
5. 【事实】swarm 很小：peer 4 到 10，seed 1 到 3。`downBps` 从 20K 到 912K 波动，多数在 50K 到 500K。`upBps` 经常高于 `downBps`，最高 685K。
6. 【事实】应用没有限速：`downloadLimitKbps` 默认 0，上传默认 16000 kbps（约 2 MB/s）。`APPLY_V7_27_TUNING=false`，其余参数全是 libtorrent 默认值。
7. 【事实】起步慢：19:18:50 开始，peer 从 0 到 5 用了约 5 秒，到 19:19:02 才拿到第 1 片。
8. 【事实】19:21:06 到 19:21:40，`downBps=0`，peer 掉到 1 到 5，期间 `Resume saved` 连续出现 3 次。这个时间点紧跟预览关闭。
9. 【事实】19:19:21 到 19:19:26 和 19:22:31 到 19:22:36，`downBps` 有 20K 到 128K 的流量，但 `verifiedBytes` 5 秒不增长，请求的分片迟迟不完成。
10. 【事实】日志里没有任何 `BtPlayer` 或 mpv 日志，这份日志没有覆盖播放。播放问题只能靠代码判断，需要新日志。

## 2. 代码事实

| 位置 | 内容 |
| --- | --- |
| `FramePreviewEngine.kt` prepare / awaitDecoder | 先等 `headTailReady`（启动分片全部 `havePiece` 且索引探测结束），再开解码器，再抽 10 帧 |
| `TorrentCoordinator.kt` planPreview | 每个采样点要主片加下一片，约 20 片，在 moov 之外另算 |
| `BtPlayerRoot.kt` 约 502 到 511 | `LaunchedEffect` 启动预览，`DisposableEffect.onDispose` 调 `cancelPreview()`：离开页面即取消 |
| `PieceScheduler.kt` deadline() | 第 0 到 4 片依次 0、100、200、350、500 ms，其后全是 500 ms。23 片全是 time-critical |
| `PiecePriorityPlan.kt` priority() | focus 时，非 urgent、非 playback 的分片全降为 LOW |
| `TorrentCoordinator.kt` applyTask 约 2056 到 2068 | `needed = missingDemand 或 hasPlaybackSession 或 (PINNED 且 RUN 且...)`，不满足就 `handle.pause()` |
| `PieceScheduler.kt` 约 45 与 126 到 133 | PROBE 读取每个任务最多 `max(2, 4MiB/pieceLength)` = 16 个未到分片，超出抛 `PieceUnavailable(BUDGET)`。`videoBookends` 也按 4 MiB |
| `mpv_bridge.cpp` 184 到 222 | `vo=gpu`、`gpu-context=android`、`gpu-api=opengl`、`hwdec=mediacodec-copy`、`pause=yes`，`mpv_initialize` 之后才设置 `wid`。没有 `opengl-es` |
| `MpvPlayerController.startBackend` | surface 为空时静默 `return`，没有日志和状态。只有 `open` 抛 `IOException` 才降级，打开成功后无画面不会降级 |

## 3. 问题清单

按推断可信度排序。

- **D5【推断，最高优先验证】PROBE 预算小于 moov。**
  - 预算是 16 片（4 MiB），moov 是 23 片（约 5.67 MiB）。
  - 播放时 mpv 顺序读 moov，读取速度远快于 swarm 下载。每次读到未到的分片都计一次预算，第 17 片就会抛 `BUDGET`。
  - 结果是打开失败或一直黑屏。这和「播放都没有画面」吻合，但必须用测试和日志确认。
- **D1【推断】预览本身要 2 到 3 分钟，而页面没有反馈。**
  - 23 片 moov 加约 20 片采样，在约 100 KB/s 的 swarm 上需要 2 到 3 分钟。
  - 用户在 3 到 13 秒后离开，离开即取消。第 4 次差 3 片就成功了。
- **D2【事实加推断】离开后临时任务立刻 pause，peer 全断。**
  - 下次进入要重新等 5 到 12 秒找 peer，第 1 片 12 秒才到。
  - 19:21:06 到 19:21:40 的断流应该就是这个原因，需要日志确认。
- **D3【待测】time-critical deadline 可能降低并行度。**
  - 现象是有流量但分片 5 秒不完成。需要 A/B 对比，不能直接下结论。
- **D4【待测】swarm 本身质量。**
  - 只有 1 到 3 个 seed，调参开关全关，peer 来源（tracker、DHT）不清楚。不能把所有慢都归因到代码。
- **D6【事实】播放无画面的静默路径。**
  - surface 无效时直接返回；硬解输出无画面不降级；没有首帧监测。
- **D7【事实】日志缺口。**
  - 没有取消原因、pause 原因、启动分片进度、播放全程日志。

## 4. 修复方案


### 批次 B：播放无画面（D5、D6）

- B1 为 D5 写 JVM 单测：构造 moov 超过 4 MiB 的 MP4，模拟 PROBE 顺序读取、分片到达慢于读取，确认现在会抛 `BUDGET`。再修复。
- B2 修复方向：PROBE 预算按索引的实际字节范围计算，或使用 `max(4 MiB, 索引范围 + 余量)`，并设一个合理上限，防止恶意文件无限读取。
- B3 `startBackend` 在 surface 无效时写日志和状态，不要静默返回。
- B4 首帧看门狗：`open` 后 8 秒内没有视频帧而音频在播时，记录日志并降级到 `LIBMPV_SOFTWARE`。
- B5 核对 mpv 初始化：对照 mpv-android 的做法检查 `opengl-es` 选项和 `wid` 时序。这条属于【待查】，不要凭记忆直接改。

### 批次 C：预览（D1、D2）

- C1 预览页显示「索引分片 x/23 · 速度 · 预计剩余」，让用户知道在等什么。
- C2 进入详情页或选中视频文件时就预取启动分片，不等进预览页。
- C3 离开预览页后，临时任务延迟 pause（建议 60 秒宽限），保持 peer 连接。
- C4 先出的帧立即显示，不要等 10 帧齐了再显示。
- C5 评估 deadline 策略：A/B 比较「全部 500ms」「阶梯递增」「只给前 N 片 deadline」。


## 5. 验收

1. 批次 A 完成后，用同一个文件再测一次，导出日志。需要能回答：谁取消了预览、任务何时 pause 及原因、启动分片进度、播放时 surface 和 mpv 的状态。
2. B1 的单测先红后绿，另附 moov 小于 4 MiB 的回归用例。
3. 真机：moov 约 5.7 MiB 的文件，播放必须出画面；预览页有进度，等待足够久后能出帧；离开再进入时不会从零开始。
4. 下载：A/B 数据写进本文件，没有数据支持的改动不合入。
5. 回归：BT 播放、本地历史、下载任务、设置页、P2-00 的四个 Tab。
