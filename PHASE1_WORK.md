# BT Player — Phase 1 工作记录（实现留言、三方审查、测速与分析）

> 条目内容、负责人、依赖和状态见 [PHASE1_PLAN.md](PHASE1_PLAN.md)；本文件按条目记录实现留言、审查意见、回复、断点、测速与日志分析。留言格式与规则见 [DESIGN.md](DESIGN.md) 第三部分 §3：写在对应小节下，不删别人的留言，结论变了就追加一条，状态变化同步改 PHASE1_PLAN.md。
>
> **旧编号对照**（留言保持原文，里面的章节号指整理前的文件）：
> - 留言里提到的 PROGRESS.md / REVIEW_PLAN.md / PITFALLS_AND_FLOWS.md 都指整理前的文件（12-10 已拆并，见 DESIGN.md 顶部整理说明）。
> - 「旧版 PROGRESS.md」以及 §4.1 / §4.2 / §4.3-1 / §4.10：指提交 `6da127e` 的 PROGRESS.md（git 可查）。旧 §4.1（测速分析）→ 本文 §1 与 PHASE1_PLAN.md §4.1；旧 §4.2（条目实现与审查留言）→ 本文 §2–§5，其中批次 1、2 部分只在 git；旧 §4.3-1 → 本文 §5 末尾；旧 §4.10 批次 3 提示词已删（批次 3 已实现，原文见 git）。
> - 留言里单写的 §4.5 / §5 / §6：指整理前的 REVIEW_PLAN.md。§4.5 对应本文 §6（分析）和 PHASE1_PLAN.md §5.5（方案），§5 对应 PHASE1_PLAN.md §6，§6 对应 PHASE1_PLAN.md §7。
> - CLAUDE.md（B1–B14、M1–M8、§2.x、§6、§8.1）：当前工作区和 git 历史里都没有这个文件。

---

## 1. 测速记录

| 日期 | 客户端 / 设备 | 种子与模式 | 网络 | 平均速度 | Peer/Seed | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| 12-09 | qBittorrent / 电脑 | 用户的同一份种子 | 待补（有线/Wi-Fi？） | 约 8 MB/s | 待补 | 用户口述 |
| 12-09 | BTPlayer v6 / vivo PD2551 | 同上（模式待补） | 待补 | 约 2 MB/s | 待补 | 用户口述 |
| 12-09 | BTPlayer v6 / 同一手机 | Big Buck Bunny（WebTorrent 样例，263 MiB），**磁力链接**，永久下载，上传调高 | Wi-Fi | 25% 时 3.3 MiB/s，76% 时 5.4 MiB/s（约 5.7 MB/s），爬升明显慢于 qBittorrent | 待补 | 调高上传后提速，证实上传限速是主因之一；仍是 v6（顺序下载未关、端口随机），Web Seed 被丢弃 |
| 12-09 | BTPlayer 批次 1 + 补充 / 同一手机 | Big Buck Bunny 磁力（带 ws=），只选视频，永久下载，上传不限 | Wi-Fi | 12:57 同一分钟内 32.7 → 236.1 MiB（约 203 MiB），即时速度 3.30 / 3.59 / 4.25 MB/s，均速约 3.5–4 MB/s | 待补（V7-25 后可见） | 批次 2 基线。没有比 v6（峰值 5.4 MiB/s ≈ 5.7 MB/s）快；截图看不出是否用上了 Web Seed，要等 V7-25 显示 Web Seed 数 |
| 12-09 | BTPlayer 批次 1 + 补充 / 同一手机 | Ubuntu 26.10 live-server（2.70 GiB，256 KiB 分片，**无 Web Seed**）磁力，永久下载，上传不限 | Wi-Fi | 起步 17.1 MiB 时 1.56 MB/s，91.1 MiB 时 3.82 MB/s，197.5 MiB 时 3.44 MB/s（12:58–12:59），均速约 3.5 MB/s | 待补 | 批次 2 基线。热门种子，Peer 充足 |
| 待测 | LibreTorrent / 同一手机 | **Ubuntu 26.10 同一磁力**（优先），可再加 Big Buck Bunny | 同一 Wi-Fi | | | 可选：用户 12-09 实测手机 Wi-Fi 约 5 MB/s，BTPlayer 已用到 70–80%，V7-27 留在批次 3 |

> [结论·Claude 12-09] 手机 Wi-Fi 实测约 5 MB/s，BTPlayer 的 3.5–4 MB/s 已用到 70–80%，下载上限主要在网络；LibreTorrent 对照为可选。详细分析见旧版 PROGRESS.md §4.1（git）。

---

## 2. 批次 3：预览、播放与任务管理（V7-17 … V7-40）

> [验证·Codex 12-10] **V7-39 + Phase 2 步骤 1a** · `:app:assembleDebug --no-daemon` 通过，`zipalign -c -P 16 4` 与 `apksigner verify` 均通过。APK 仅含 `arm64-v8a`，已复制到 `D:\Antifravity_download\BTPlayer-debug.apk`，SHA-256 为 `C3341D2950ACA60BB1E5D10F6EAEA526A316D86DCF61458C5A3E77E337F7D633`。

> [实现·Codex 12-10] **V7-39** · `LocalRangeServer.kt`、`CommittedSeekRecovery.kt`、`PieceReader.kt`、`TorrentCoordinator.kt`、`MpvPlayerController.kt`、`PlaybackBackends.kt`、`CommittedSeekRecoveryTest.kt`、`EngineJvmChecks.kt` / Kotlin、arm64 原生合并和 JVM 测试编译通过，EngineJvmChecks **39 项全绿** / CUT 对切断偏移在 2 s 内的重连回 **410 Gone**。410 不匹配 FFmpeg 的 503 重试名单，也不使用可能被解释成 EOF 的 416。A′ 核对：原生默认已有 `reconnect=1,reconnect_streamed=1,reconnect_on_http_error=503`；BT 回环仍允许一次旧连接续读尝试，用 `reconnect_max_retries=1` 限制外层读重试。在线流仍使用原生设置。REOPEN 在同一会话用已核对的 mpv 0.42 `loadfile … replace -1 start=…`，保留音轨、字幕和当前选项，重开期间走现有缓冲界面及保留历史位置 / Debug 通过 ADB 写 `adb shell "run-as com.btplayer.app sh -c 'echo REOPEN > files/stale_committed_read_mode'"`，将值改为 `CUT` 或 `OFF` 同理，下一次拖动读取。缺省与 Release 均为 CUT。未改设置仓库或设置页 / 【待验证】真机各跳 20 次、CUT 后队列中的 seek 是否顺利完成、REOPEN 的音轨字幕选择及真实出画耗时；当前复用播放器现有缓冲提示。

> [审查·Claude 12-10] **V7-39 通过，转「待真机」**。核对结果：
> - **触发**：主轮询走 `refresh(allowRetry = true)`，恢复分支会执行；四个条件抽成纯函数 `shouldRecoverCommittedRead`，宽限 1 s（`STALE_BLOCKED_READ_GRACE_NS`）；每个 generation 只出手一次（`OncePerSeekGeneration`，在 `ticketsLock` 内 claim）；出手前还向协调器确认那一片仍未校验。
> - **CUT**：每个 slice 写完都 `flush`，记下的偏移就是已发出字节的末尾，等于 ffmpeg 重连时的 Range 起点；410 不在 FFmpeg 的 503 重试名单里，也没有 416 的 EOF 含义；被拒的请求不更新 `latestGetGeneration`、不调 `advanceSeek`；`PieceReader.withPiece` 在 `finally` 里用 `NonCancellable` 执行 `releaseRead`，切断后等待者会被移除。
> - **A′**：原生默认的 `stream-lavf-o` 是全局选项，但 mpv handle 每次打开都新建（`PlaybackBackends.kt:247`），只给 `/bt/` 回环加的 `reconnect_max_retries=1` 不会带到在线流；打包的 FFmpeg 是 Lavf 63.1.102，认识这个选项。
> - **REOPEN**：libmpv 是 v0.42.0，`loadfile <url> replace -1 <options>` 的第 3 个参数是 index，用法正确；旧文件的 END_FILE 在新文件 START_FILE 之前到达，被 `started == false` 跳过，不会当成播放结束；重开的 GET 带新 generation，`cancelPreviousResponses` 会清掉卡住的旧响应；重开期间 `saveProgress` 直接返回，历史不会被写坏；界面保持缓冲。
> - **风险 1（真机重点看）**：落在 mpv 缓冲内的短跳，如果超过 1 s 还没出画，CUT 会切掉正在往前读的旧连接；410 之后 demuxer 可能把切断点当成文件末尾，播完缓冲就进入「已结束」。缓冲内跳转一般远小于 1 s，所以先不改，真机实验加几次 5–10 s 的短跳。出现了就加第 5 个条件：跳转目标的字节位置（现有 `SeekHint`）不在旧响应已读到的范围之内。
> - **风险 2（小）**：`reopenForSeek` 里的 `check(...)` 抛 `IllegalStateException`，调用方只接 `IOException`。前置条件保证不会触发，下次改这个文件时顺手改掉。
> - **风险 3（小）**：「Blocked committed read」在下载慢的正常播放中也会频繁出现，日志太多时再降级。

> [真机·用户 12-10] **V7-39 真机结论**（默认 CUT，同一个 BBB 任务：暂停、只下载一部分，往远处已下载位置跳 20 次）：
> - **CUT：通过**。20 次跳转效果不错，没有出现「被当成播放结束」的问题。每次点下到出画的具体秒数，以及字幕、倍速、画面比例是否丢失，本次没有逐项记数，只有「无异常」的总体结论。上面「风险 1」的短跳（5–10 s）这轮也没有触发问题。
> - **REOPEN：本轮没测**。CUT 已够用，REOPEN 保留为备选，代码和开关不删。
> - **留档：REOPEN 以后若启用，可能出现的问题**（遇到时按这里排查）：
>   1. 重开期间的卡顿：一次 `loadfile … replace -1 start=<目标>` 约 0.25 s，加起播 0.3–0.7 s；若明显更久，先看 `BtSeek Reopen for seek generation=… targetMs=…` 与 `Playback ready` 的时间差。
>   2. 状态丢失（计划里要求保住但**从没在真机验证**）：音轨和内封字幕选择、外挂字幕、倍速、画面比例、暂停状态。重开后任何一项回到默认值，都从 `MpvPlayerController.reopenForSeek` 查起。
>   3. 误判播放结束：审查时认为旧文件的 END_FILE 先于新文件 START_FILE 到达，会被 `started == false` 跳过，**只是代码推演**。若出现「重开后直接显示已结束」，先查这一条。
>   4. 异常类型：`reopenForSeek` 里的 `check(...)` 抛 `IllegalStateException`，调用方只接 `IOException`（风险 2），REOPEN 下可能直接崩溃，启用前先改。
>   5. 重开期间 `saveProgress` 直接返回，历史位置不会更新；重开失败时可能留下旧位置。
> - **切换方法**：Debug 包用 `adb shell "run-as com.btplayer.app sh -c 'echo REOPEN > files/stale_committed_read_mode'"`，下一次拖动读取生效，改回 `CUT` / `OFF` 同理；缺省与 Release 均为 CUT。
> - **遗留**：CUT 的剩余风险仍是「缓冲内短跳超过 1 s 还没出画，旧连接被切断后 demuxer 可能把切断点当文件末尾」。目前没遇到。遇到时按风险 1 加第 5 个条件，并看 `BtRange Rejected stale reconnect offset=…` 日志。

> [实现·Codex 12-09] **V7-17** · PieceScheduler.kt、TorrentCoordinator.kt、FramePreviewEngine.kt、PreviewModels.kt / Kotlin 编译、JVM 头尾预算单测 / 至少首尾各一片和 4 MiB，只豁免超额的头尾全片字节，抽帧预算不变 / 大片串行保护仍启用。
> 共享契约 · PreviewJobState.expandedHeadTailBudgetBytes: Long?（非空表示头尾专用预算已自动放宽）。

> [实现·Codex 12-09] **V7-19** · PreviewFrameCache.kt、FramePreviewEngine.kt、TorrentCoordinator.kt / Kotlin 编译 / 按已验证 infohash、文件索引、大小和采样版本持久化，清理下载文件时删对应缓存，删除任务保留缓存 / 系统仍可能清理应用缓存目录，未在真机验证重启命中。

> [实现·Codex 12-09] **V7-20** · PreviewBackend.kt、FramePreviewEngine.kt、TorrentCoordinator.kt / Kotlin 编译 / 抽帧以视频轨同步采样时间戳为准，系统提取器或 10-bit HEVC 失败给出直接播放提示 / 容器支持和抽帧行为依设备而异，待真机。
> 共享契约 · PreviewState.Failed.error.code 可为 PREVIEW_UNSUPPORTED。

> [实现·Codex 12-09] **V7-29** · PieceScheduler.kt、TorrentCoordinator.kt、FramePreviewEngine.kt / Kotlin 编译 / 逐帧记录实际和计划的相对片号；每个目标多排一片，缺片访问补排后两片并在排程时计费 / 真机日志需确认 VBR 命中率。

> [实现·Codex 12-09] **V7-30** · TorrentCoordinator.kt、TorrentCoordinatorApi.kt、TorrentRepository.kt、PiecePriorityPlan.kt / Kotlin 编译与 JVM 文件选择单测 / 移出保留共享边界片和已有数据，移出最后一项暂停并保留选择 / 真机单文件续传待验证。
> 共享契约 · TorrentCoordinatorApi.setFileSelected(torrentId: String, fileIndex: Int, selected: Boolean)。

> [实现·Codex 12-09] **V7-31** · TorrentCoordinator.kt、PiecePriorityPlan.kt、PiecePriorityPlanTest.kt / Kotlin 编译、JVM 播放焦点与基线恢复单测 / 播放窗口最高，其余播放文件片高于同任务其他文件，结束时恢复；任务暂停只下播放窗口等需求 / 真机配额及带宽待验证。

> [实现·Codex 12-09] **V7-32** · TorrentCoordinator.kt、TorrentRepository.kt、LegacyTorrentSelection.kt、TorrentModels.kt / Kotlin 编译、JVM 已校验片→文件选择单测 / 首次播放加入视频和同名伴随文件并开始下载；已主动暂停的任务仍只下播放需要的片；旧试看迁移为已暂停且仅选择有校验数据的文件 / 缺少可信快照的旧任务暂停且选择留空，待用户选择。
> 共享契约 · TorrentCardUiModel.downloadingForPlaybackWhilePaused: Boolean。

> [实现·Codex 12-09] **V7-34** · TorrentCoordinator.kt、TorrentCoordinatorApi.kt、BtPlayerDatabase.kt、Entities.kt、TorrentRepository.kt、Room schema 2 / Kotlin 编译、SQLite v1→v2 迁移与删种子验证 / 历史位置保留，删除前归档下载目录中的历史封面及 infohash 别名；从历史重新解析后返回原文件与续播位置 / 真机验证删除、重加及封面。
> 共享契约 · TorrentCoordinatorApi.readdFromHistory(mediaKey: String): HistoryTorrentPlayback（file: TorrentFileRef，positionMs: Long）。

> [实现·Codex 12-09] **V7-35** · TorrentCoordinator.kt、PosterCover.kt、PieceReader.kt、PieceScheduler.kt、FramePreviewEngine.kt / Kotlin 编译、JVM 亮度方差单测 / 图片按标签、同名、顺序选；适格小图后台高优先；纯视频优先复用缓存帧，再仅访问已校验开头截帧 / 依赖尾部索引的格式可能需要下载更多才能正常取封面。

> [实现·Sonnet（代 Codex）12-09] **V7-33（引擎侧，补写）** · ContainerSeekIndex.kt、PlaybackByteTime.kt、PlaybackByteTimeTest.kt、MpvPlayerController.kt、PlaybackAndPreview.kt、PieceScheduler.kt、TorrentCoordinator.kt / 逐项核对 §4.10 第 6 项 a/b/c 的现有代码，a/b/c 均已实现，本次未新增逻辑；单测 playbackInterpolationIsMonotonic、readsContainerKeyframePositions 已登记在 EngineJvmChecks / **a**：MP4（stss + stco/co64 + stsz + stts + ctts，只支持简单编辑列表）与 MKV/WebM（Cues，只取视频轨）的索引只通过 VERIFIED_ONLY 读已校验字节，8 秒超时，失败 15 秒后重试。没有索引时用 mpv 的 time-pos / stream-pos 采样（最多 512 点，相邻间隔 ≥ 500 ms）做分段线性插值；采样不足 2 点或没有时长时退回字节比例，并带 estimated = true。**b**：跳转时取索引里目标时间之前最近的关键帧偏移作为提示，PieceScheduler 在该片未下完时先排该片（缺片才排，已有则清除），窗口代数前进后清除；没有索引时只按时长比例估算位置，不触发关键帧优先。**c**：BtSeek 日志含 Seek（目标时间）、Hint（偏移、是否有索引）、Range（每次跳转前 4 次范围读：偏移、片号、是否已校验、用途）、Playback ready（目标与实际位置、耗时）/ 风险：Hint 日志本身没有片号，片号和已校验状态要看随后的 Range 行；采样只在非缓冲且无跳转追踪时记录；fMP4 与首个 stsc 条目 first_chunk ≠ 1 的 MP4 不出索引，只能走采样；mpv 实际落点（关键帧）与采样点的关系未真机验证【待验证】。
> 共享契约 · PlaybackState.cachedTimeRanges: CachedTimeRanges?（segments: List<CachedRangeSegment> 为占时长 0–1 的时间比例区间；estimated: Boolean，容器索引不足 2 个点或没有时长时为 true；非 BT 播放为 null）。

> [实现·Antigravity 12-09] **V7-34（UI 侧）** · `HomeDownloadsScreen.kt`、`HistoryScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt` / `.\gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon` 编译通过，26 项 `EngineJvmChecks` 全通过（未打 APK） / 首页卡片（含已清理卡片）操作菜单仅保留唯一「删除任务」入口（移除「清理下载文件」），二次确认弹窗写明「删除下载文件和任务；观看历史保留，可在历史页单独删除」，调用 `viewModel.forgetTorrent` 并提示「已删除任务」；详情页不加删除；历史页对已删除任务显示「任务已删除 · 点击重新添加并续播」，接入 `coordinator.readdFromHistory` 并在恢复后自动续播。

> [实现·Antigravity 12-09] **V7-30（UI 侧）** · `TorrentDetailScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt` / 同上编译与单测通过 / 详情页已选组（视频、图片、字幕与其他）提供「移出下载」，未选组提供「加入下载」，统一接入 `coordinator.setFileSelected`；移出最后一个已选文件前弹窗提示「将暂停整个任务」后再执行。

> [实现·Antigravity 12-09] **V7-32（UI 与设置侧）** · `AppSettingsStore.kt`、`SettingsScreen.kt`、`StorageCleanupScreen.kt`、`HomeDownloadsScreen.kt`、`TorrentDetailScreen.kt`、`PlayerActivity.kt`、`PlayerScreen.kt`、`PreviewFramesScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt` / 同上编译与单测通过 / 移除全仓 UI「临时试看」措辞、清理页「清理临时试看」行与 `clearEphemeralPayloads`、设置页临时流播配额及 `AppSettingsStore.tempStreamMaxBytes`（忽略旧 DataStore 键）；首页卡片、详情页与播放页接入 `downloadingForPlaybackWhilePaused` 并明确显示「已暂停 · 只下载播放需要的部分」。

> [实现·Antigravity 12-09] **V7-35（UI 占位）** · `CommonComponents.kt`、`HomeDownloadsScreen.kt`、`TorrentDetailScreen.kt`、`HistoryScreen.kt`、`SearchRankScreen.kt` / 同上编译与单测通过 / `PosterCoverBox` 无封面时按 `torrentId` 哈希从深/浅双套高对比调色板取渐变底色并居中显示标题或番号文字。

> [实现·Antigravity 12-09] **V7-33（UI 侧）** · `PlayerActivity.kt`、`PlayerScreen.kt` / 同上编译与单测通过 / 播放进度条优先使用 `PlaybackState.cachedTimeRanges`（时间比例区间），未就绪时回退字节比例并标记 `estimated`；`estimated == true` 时在进度条上方 HUD、拖动气泡和吸附提示中明确标注「位置为估算」。

> [实现·Antigravity 12-09] **V7-17 / V7-19 / V7-20（UI 侧）** · `PreviewFramesScreen.kt`、`StorageCleanupScreen.kt` / 同上编译与单测通过 / 预览页接入 `expandedHeadTailBudgetBytes` 展示「已自动放宽预算以下载头尾，约 N MB」；存储清理页「预览帧图与封面缓存」清理入口明确覆盖持久化预览帧、封面及删除任务后的孤立缓存；预览失败为 `PREVIEW_UNSUPPORTED` 时说明容器/编码限制并提供「直接播放」主按钮。

> [断点·Antigravity 代记 Codex 12-09] Codex 在完成批次 3 第 1–6 项（含 V7-33 的 `ContainerSeekIndex.kt`、`PlaybackByteTime.kt`、`PlaybackByteTimeTest.kt`、`MpvPlayerController.kt`、`PlaybackAndPreview.kt`）以及第 7 项 `FramePreviewEngine` 主构造注入 `AppSettingsStore` 后，于开始处理第 8 项 V7-27（查看 `NativeTorrentSession.kt`）时触发额度上限（提示 16:51 恢复）。当前仓库已可正常编译（`:app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin` 全绿）且 26 项 `EngineJvmChecks` 全通过。待 Codex 额度恢复后继续补完：① 补写 V7-33 引擎留言；② 删 `UserPreferencesRepository` 适配层并切换 `BTPlayerApp.kt` 注入 `settings`；③ V7-27 参数集中/调优；④ V7-22 前置验证报告及（若通过）直读与 V7-18。

> [断点·Sonnet（代 Codex）12-09] Sonnet 接续 Codex。已完成：**①** 补写 V7-33 引擎侧留言（见 V7-33 条目下，a/b/c 均已实现，未新增逻辑）；**②** 删除 `UserPreferencesRepository` 适配层：`FramePreviewEngine.kt` 删去旧次构造与 import，`BTPlayerApp.kt` 删去 `preferences` 属性与 import，`previewEngine` 改为直接传入 `settings`（`AppSettingsStore`）；`UserPreferencesRepository.kt` 与空目录 `data/prefs` 已删除。全仓 `app/src`（不含 `build/m2-isolated-gfffrx8y/`）grep 无 `UserPreferencesRepository`、`UserPreferences`、`data.prefs`、`legacyPreferences`、`container.preferences` 残留。**未编译验证**：Sonnet 会话的 shell 是 Linux 沙箱，没有 Windows、JDK 17 和 Android SDK，无法运行 `gradlew.bat`，所以 ② 的编译与 26 项 `EngineJvmChecks` 要在 Windows 上复跑。**未开始**：③ V7-27、④ V7-22 前置验证（编译不能确认就不往后做）；V7-27 仍为「待测速」，V7-22、V7-18 代码未动。

> [断点·Sonnet（代 Codex）12-09 续] ③ V7-27 和 ④ V7-22 前置验证已由 Sonnet 完成，均**未编译**（Linux 沙箱无 JDK 和 Android SDK），要在 Windows 上统一编译并复跑 26 项 `EngineJvmChecks`。③ 只做了参数集中，开关 `APPLY_V7_27_TUNING = false`，没有改任何数值，详见 V7-27 留言；④ 只交报告，结论「有条件通过」，V7-22、V7-18 状态和代码都没动，详见 V7-22 留言。**等待 Windows 编译的全部改动文件**：`app/src/main/java/com/btplayer/app/engine/bt/NativeTorrentSession.kt`（本轮，新增 `SessionTuning`）、`app/src/main/java/com/btplayer/app/BTPlayerApp.kt`（上一轮 ②，删 `preferences` 属性和 import，`previewEngine` 直接传 `settings`）、`app/src/main/java/com/btplayer/app/engine/preview/FramePreviewEngine.kt`（上一轮 ②，删旧次构造和 import）、`UserPreferencesRepository.kt`（上一轮 ②，已删除，空目录 `data/prefs` 一并删除）、`PROGRESS.md`（V7-33 留言补写、V7-27 与 V7-22 留言、本条断点）。另外审查意见：`FramePreviewEngine.kt` 的 finally 块强制转换，结论见我返回给用户的报告，按要求没有写进 PROGRESS。

> [调整·Claude 12-09] 用户 12-09 真机反馈新增 V7-32–V7-35，并拍板 V7-30「移出最后一个文件 = 暂停整个任务」。V7-29 随批次 3 执行（先做 ③ 诊断日志，① ② 改动小，一起做）。V7-31 12-09 用户拍板要做，已加进 §4.10。V7-34 按用户意见改为首页只留「删除任务」且保留观看历史，V7-35 不为截帧额外下载。提示词见 §4.10。

> [分析·Claude 12-09 11:10] 批次 3 APK 真机日志（`BT 引擎实时诊断(1).txt`，种子 MIRD-281，约 7 GB、时长约 2.7 h、32 MiB 分片，测试时任务为「用户暂停」；对照 Big Buck Bunny 已下完）。用户反馈与结论：
> 1. **冷启动起播约 10 s**：32 MiB 分片，头尾至少要 2 片（64 MiB），按当时的速度 10 s 属于正常。记作基线，不改。
> 2. **已缓存位置跳转，画面往回跳**：原因确定，是 keyframes 跳转（见 V7-36）。跳转耗时只有 105–409 ms，问题不在速度，在落点。
> 3. **大跨度跳转慢、跳转后下载速度下降**：用户 12-09 决定**不做无缝（搁置）**。原因留档：① 这个文件的容器索引为空（`Container index unsupported attempt=0 · no index entries`，所有跳转都是 `indexed=false`），跳转提示只能按字节比例估算，偏了 2–5 片：估算第 49 片、实际读第 51 片；估算第 205 片、实际读第 210 片，相当于 64–150 MiB；② 任务处于暂停状态，只下播放需要的片；聚焦后同时只要 1–3 片，种群里有这些片的 Peer 少，所以速度会降；③ 32 MiB 一片按 1.15 MB/s 要约 28 s，接近 30 s 的 Range 超时。唯一值得修的是「后一次跳转要等前一次的读取超时」（见 V7-37）。为什么索引为空没有查（需要文件扩展名和容器结构），以后需要再查。
> 4. **预览拖慢下载**：这份日志测预览时任务是暂停的，没法和不开预览时比，**待复测**。推测的机制【待验证】：开着预览时聚焦在 V7-29 排的少数几片上（每帧 2 片，缺片时再补 2 片），其余片降为 LOW，能帮上忙的 Peer 变少。复测方法：任务在下载（不暂停），同一个种子，先不开预览记 1 分钟速度，再开预览记 1 分钟，再关掉记 1 分钟，重复 2 轮。如果开预览时稳定低 30% 以上，再立条目处理。
> 5. 日志里其他正常的地方：预览第 0、1、2 帧都命中预排的片（hits=1），V7-29 生效；监听端口固定（31481），入站 463、DHT 355，V7-08、V7-25 生效。

> [实现·Sonnet（代 Codex）12-09] **V7-36** · `PlaybackBackends.kt`（`MpvBackend.seekLoaded`；companion object 新增 `private const val EXACT_HTTP_SEEK = true`） / 未编译，需 Windows 复跑；仅做静态检查（符号、常量可见性、LF 换行） / HTTP 跳转与本地文件一样走 `absolute+exact`，不区分有没有缓存；开关设为 false 时回到 `absolute+keyframes`。已查 mpv 初始化选项（`cpp/mpv_bridge.cpp` 的 options 数组和 `EXPANDED_PLAYBACK_CACHE` 分支）与 Kotlin 侧 `setting` 调用，没有 `hr-seek` 相关设置，没有会让 exact 失效的配置，未改动任何 mpv 选项 / 风险【待验证】：已缓存区跳转多花的解码时间（估计几十到几百 ms），看真机 BtSeek 日志的跳转耗时；一行改动，没有可抽出的纯逻辑，未新增单测，EngineJvmChecks 总数不变。

> [实现·Sonnet（代 Codex）12-09] **V7-37** · `LocalRangeServer.kt`（`updatePlaybackDemand` 收到更大的 seekGeneration 后启动 `watchStaleBlockedReads`；`stream()` 在 `withPiece` 前记录开始等片的时间、拿到片后清除；`Session` 新增 `waitingSince`；新增纯函数 `shouldCancelStaleBlockedRead`）、`EngineJvmChecks.kt`、新文件 `StaleBlockedReadTest.kt` / 未编译，需 Windows 复跑；仅做静态检查，新单测未运行 / 只取消「正阻塞在等片」的旧响应：每 250 ms 检查一次，宽限 1 s 从「新 generation 发布」和「本次等片开始」中较晚者算起，之后仍在等片、且没有 generation 不小于新值的 GET 接手，就 `job.cancel()`（与 `cancelPreviousResponses` 同一种取消）并写 `BtRange` 日志 `Cancelled stale blocked response generation=旧 → 新`；正在写 socket 的旧响应不动，仍由新 GET 到达时的 `cancelPreviousResponses` 处理。开关 `CANCEL_STALE_BLOCKED_READS = true`（`LocalRangeServer` 的 private companion）；新增单测 `staleBlockedReadCancelsOnlyWhenWaitingPastGrace`，EngineJvmChecks 34 → 35 项（V7-38 再加 1 项，最终 36 项） / 风险【待验证】：mpv 的 `stream-lavf-o` 设了 `reconnect=1,reconnect_streamed=1,reconnect_on_http_error=503`，旧连接被中途关闭后 ffmpeg 可能先按旧偏移自动重连一次，该 GET 带新 generation 却指向旧位置，会再卡在同一片未校验片上，等于没修好；真机要看取消日志之后的下一条 Range 起点是旧位置还是新位置。另外取消点只覆盖等片，不覆盖 socket 写超时（12 s）。

> [实现·Sonnet（代 Codex）12-09] **V7-38** · 新文件 `SeekSnap.kt`（把 `SeekSnapResult`、`snapSeekFractionToCached` 及其常量从 `PlayerScreen.kt` 原样搬出，算法未改，为了不依赖 Compose、能被 JVM 单测加载；新增 `QUICK_JUMP_STEP_MS = 10_000L`、`QuickJumpTarget`、`snapQuickJumpTarget`）、`PlayerScreen.kt`（`quickJump` 改调 `snapQuickJumpTarget`，两个按钮改用 `QUICK_JUMP_STEP_MS`）、新文件 `QuickJumpSnapTest.kt`、`EngineJvmChecks.kt` / 未编译，需 Windows 复跑；另用 Python float32 把吸附算法和新函数移植后核对了 9 组单测期望值，结果一致 / 按钮跳转复用同一个 `snapSeekFractionToCached`，只有「方向不变（+10 s 结果必须大于当前位置，−10 s 必须小于）」和「离原始目标不超过一步（10 s）」同时满足才用吸附位置，否则跳原始目标；吸附位置与原始目标不同时弹「已吸附至已缓冲片段 mm:ss」（估算模式加「· 位置为估算」），原始目标已在安全区内不提示。双击手势目前是暂停/播放，没有双击快进快退，所以只改了 ±10 s 按钮。新增单测 `quickJumpSnapKeepsDirectionAndStepLimit`，EngineJvmChecks 35 → 36 项 / 风险：提示条件用「位置是否被移动」，而不是拖动用的 `snap.snapped`（要移动至少时长的 0.1% 才为 true，2.7 h 视频约 9.7 s，按钮几乎永远不会弹提示），请审查是否接受；V7-38 未标【待验证】，没有加回退开关。

> [修正·Sonnet（代 Codex）12-09] **V7-37** · 按 Claude 审查返工：`PieceReader.kt`（`withPiece` 新增可选参数 `onWaiting: ((CompletableDeferred<PieceSlice>) -> Unit)? = null`，放在 `consume` 之前，在创建 waiter 之后、`withTimeout`/`registerRead` 之前调用，传入 `waiter.result`；参数类型用公开的 `CompletableDeferred<PieceSlice>` 而不是 `PieceWaiter`，因为 `PieceWaiter` 是 internal，出现在 public 函数签名里会触发 EXPOSED_PARAMETER_TYPE；全部 4 处调用方 TorrentCoordinator.kt:620/734、PosterCover.kt:55、LocalRangeServer.stream 已 grep 确认，前 3 处不传该参数且用尾随 lambda 或 `consume =`，行为不变）、`LocalRangeServer.kt`（`stream()` 只在 `!committed` 时通过 `onWaiting` 登记，`Session.waitingSince` 换成 `blockedReads: ConcurrentHashMap<Job, BlockedRead>`，`BlockedRead(sinceNs, result)`；consume lambda 开头和 `serveRequest` 的 finally 都会移除；`watchStaleBlockedReads` 不再 `job.cancel()`，改为 `result.completeExceptionally(PieceUnavailable("Superseded by seek generation N"))`；同步改了 `updatePlaybackDemand`、`shouldCancelStaleBlockedRead` 的 KDoc 和 Session 字段注释；新增 import `CompletableDeferred`，其余 import 仍在用）。 / 未编译，需 Windows 复跑；仅做静态检查；纯函数 `shouldCancelStaleBlockedRead` 和 `StaleBlockedReadTest` 签名没变，未改。 / 新语义：被取代的等待和 PieceReader 超时走完全相同的路径——await 抛 `PieceUnavailable`，`stream` 的 catch 走 `!committed && error is PieceUnavailable` 分支回 503，再由 `releaseRead` 清理，不再直接关 socket。只针对还没发头的响应；已发头的等待不登记，保持原样，原因：中途关连接会触发 `reconnect_streamed=1`，ffmpeg 按旧偏移重连、带新 generation，`advanceSeek` 会把下载优先级拉回旧位置。竞态：watcher 只在 `completeExceptionally` 返回 true 时才写日志；返回 false 说明片已经到达或等待已结束，什么都不做，所以不会截断正在写的 body。 / coordinator 核对：`result` 被外部 `completeExceptionally` 后，`deliver`（2133–2140）里的 `result.complete(...)` 只会返回 false，不抛异常；`abortWaiter`（2142）同样用返回值判断；`pumpReads`（2096）和策略循环（2059）都用 `!result.isCompleted` 跳过已完成的 waiter；`releaseRead`（869–880）在 finally 里从 `pending`、scheduler 和 `slot.consumers` 移除，并 `retainIdle`，没有假设 result 只能由 coordinator 完成，和「超时后 coordinator 才交付」是同一种情形，没有泄漏或重复释放。 / 风险【待验证】：真机要看 `Cancelled stale blocked response` 日志之后 503 的耗时，以及下一条 Range 的起点是否在新偏移（应与 11:02:27.613/.622 的超时路径一致）。

> [修正·Sonnet（代 Codex）12-09] **V7-38** · 提示阈值 `QUICK_JUMP_HINT_MIN_MS = 1 s`：`SeekSnap.kt`（新增 `internal const val QUICK_JUMP_HINT_MIN_MS = 1_000L`；`snapQuickJumpTarget` 方向和步长都满足时返回 `QuickJumpTarget(candidate, snapped = abs(candidate - raw) >= QUICK_JUMP_HINT_MIN_MS)`，吸附后的目标照常使用，只是挪动不足 1 s 不再弹「已吸附」提示；更新 KDoc）、`QuickJumpSnapTest.kt`（`quickJumpSnapKeepsDirectionAndStepLimit` 新增 1 组：position=4_890_500、delta=+10_000，raw=4_900_500 吸附到 4_900_000，只挪 500 ms，期望 `QuickJumpTarget(4_900_000L, false)`；先用 Python float32 核对 `0.49f * 1e7 = 4900000.0`，取整 4_900_000；原有 9 条断言不变，其中 2 条吸附位移 5 s ≥ 1 s，`snapped` 仍为 true）。 / 未编译，需 Windows 复跑；EngineJvmChecks 未新增注册，总数仍为 36。

> [审查·Claude 12-09 11:45] **V7-36/37/38** · 结论：三项均通过，未编译，待 Windows 编译 + 真机。**V7-36**：一行改动 + 开关 `EXACT_HTTP_SEEK`；mpv_bridge.cpp 没有 hr-seek 设置，不会让 exact 失效。通过。**V7-37**：首版用 `job.cancel()` 结束旧响应，审查退回，问题有三处：① 未发头时不回任何响应就关 socket，这条路径没有验证过；② 已发头时 body 中途断开，ffmpeg（`reconnect_streamed=1`）会在同一次 read 里按旧偏移重连，带新 generation 的 GET 会让 advanceSeek 把优先级拉回旧位置；③ 与 writeSlice 有竞态，可能截断 body。返工版改为对 PieceReader 的 `waiter.result` 调 `completeExceptionally(PieceUnavailable)`，和 30 s 超时走同一路径回 503。11:02:27 的日志证实走这条路径后，9 ms 内 mpv 就在新偏移发出 GET。只登记还没发头的等待；completeExceptionally 是原子的，片已到达时返回 false，没有竞态。coordinator 的 deliver / abortWaiter / pumpReads / releaseRead 已核对，外部完成 result 是安全的。`withPiece` 另外 3 处调用（TorrentCoordinator 620、734，PosterCover 55）用的是尾随 lambda 或命名 `consume =`，不受新参数影响。返工后通过。已知缺口：已发头、在 body 中途等片的响应，仍要等替换 GET 或 30 s 超时（有意不处理，原因见 ②）。**真机看点**：`Cancelled stale blocked response` 之后应该紧跟 `Range read unavailable … Superseded`，然后是新偏移的 `Range generation=新`；如果出现旧偏移的 Range，说明 ffmpeg 先按 503 在旧偏移重试了，需要再处理。**V7-38**：SeekSnap.kt 是从 PlayerScreen 逐字搬过来的，三处拖动调用不变，PlayerScreen 的 abs / roundToLong import 仍在用。方向约束、步长约束和 1 s 提示阈值逐条用 float32 核对过，10 组用例的期望值都对。通过。EngineJvmChecks 预期 36 项。

> [回复·Antigravity 12-09] 批次 4（V7-17、V7-18、V7-19、V7-20）全部同意，V7-21 按用户拍板搁置。V7-17 届时需由 Codex 在 `PreviewJobState`（共享契约）补自动放宽后的头尾预算字段，我再同步接进预览页提示文案。

---

## 3. V7-24 进度条吸附

> [实现·Antigravity 12-09] **V7-24** · `PlayerScreen.kt`、`PlayerActivity.kt` / `.\gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon` 编译通过（未打 APK） / 拖动与点击进度条时在已缓存高亮段边界 `±3.5%` 内或高亮段右边缘危险区内自动吸附，吸附点从右边缘向内保留至少 1 片比例余量（由 `pieceLength / fileSizeBytes` 计算，缺省 1.5%），并在拖动气泡与顶部 HUD 弹出「已吸附至已缓冲片段 mm:ss」（估算模式下附加「· 位置为估算」）。

---

## 4. V7-27 会话参数调优

> [实现·Sonnet（代 Codex）12-09] **V7-27（只做参数集中，不改数值；状态改为「待测速」）** · 改动文件：`engine/bt/NativeTorrentSession.kt`（新增 `SessionTuning` 对象；`start()` 与 `networkSettings` 里 8 个原先写死的字面量改为引用同值常量；`start()` 末尾加 `if (SessionTuning.APPLY_V7_27_TUNING) SessionTuning.applyCandidates(pack)`）/ 验证方式：未编译（Linux 沙箱无 JDK），待 Windows 统一编译；已逐行核对语法、import、类型，文件仍是纯 LF（0 个 CR）/ 结果：总开关 `APPLY_V7_27_TUNING = false`，此时 8 个候选键一个都不写，libtorrent 保持默认值 / 风险或未完成：见下。

---

## 5. V7-22 已校验分片直读

> [回复·Antigravity 12-09] V7-22 同意。认同先通过 V7-02 + V7-03 拿到低风险收益，再严格验证 `.parts` 与 libtorrent 写缓冲落盘语义后带开关+抽样比对上直读。

> [实现·Sonnet（代 Codex）12-09] **V7-22 前置验证报告（只读静态调研；未改任何代码；V7-22、V7-18 的状态和代码都没动）** · 改动文件：无（只写入本留言）/ 验证方式：读 libtorrent 与 libtorrent4j 源码，未运行、未上真机 / **结论：有条件通过**（条件见最后）/ 风险或未完成：见「还需要在 Windows 和真机上做的实验」。
> **先修正一个版本前提**：libtorrent4j `v2.1.0-39` 的子模块 `swig/deps/libtorrent` 固定在提交 `24a3adf`，该提交的 `include/libtorrent/version.hpp` 是 2.1.0.0，即 libtorrent 2.1 开发线，不是 RC_2_0。下面的结论以这个提交为准。我先读了 RC_2_0 的最新代码，再逐个文件对比这个提交：`posix_disk_io.cpp`、`part_file.cpp`、`file_pointer.hpp` 只有版权头、类型名和返回类型差异；`posix_storage.cpp` 的读写分流和 `set_file_priority` 的搬运逻辑相同，差异在 renamed_files、part_file_dir 和零长度文件分支。`torrent.cpp` 相差约两千行，我只核对了下面引用的函数。本地副本在本会话 outputs 目录的 `lt_pin` 文件夹（均为下载来的第三方源码，只读不执行）。
> **本项目用的是 posix disk IO**：`NativeTorrentSession.kt` 的 `start()` 调用 `params.setPosixDiskIO()`；libtorrent4j v2.1.0-39 的 `SessionParams.java:92-93` 里它调用 `set_posix_disk_io_constructor()`。libtorrent 默认在 64 位上选 mmap（`src/session.cpp` 的 `default_disk_io_constructor`，491-505 行），本项目不走这条路，下面所有结论只对 posix 路径成立。
> **(a) havePiece 为真时，字节在 payload 还是 .parts**：由「每个文件切片所在文件的存储层优先级」决定，不由分片优先级决定。`posix_storage::read` 和 `write` 对每个切片判断 `m_file_priority[file] == dont_download && use_partfile(file)`，成立就走 .parts，否则走 payload；切片由 `aux::readwrite_impl`（`include/libtorrent/aux_/readwrite.hpp`）按 `file_index_at_offset` 逐文件拆分，空文件跳过。
> - 优先级为 0 的文件里，被显式提高分片优先级而下载的片：写进 .parts（只看文件优先级），payload 里没有这些数据。这类片不能直读。
> - V7-30 把文件从 >0 改回 0 之后：`posix_storage::set_file_priority` 的「>0 变 0」分支**不搬数据**，只做 `use_partfile(i, !file_exists)`。文件已经存在于磁盘：继续写 payload，已有数据也在 payload。文件还不存在：之后的数据进 .parts。因此同一个文件在同一状态下整体在 payload 或整体在 .parts，不会拆成两半；重启时 `posix_storage::initialize` 用同一规则（存在就不用 part file）重新判断。
> - 跨文件的边界片：每个切片各自判断。邻居文件是未选（优先级 0）且尚不存在时，它那一段在 .parts，选中文件那一段在 payload。**边界片不能整片直读**，`readPiece` 才能把两处拼对。
> - 文件从 0 改回 >0：`set_file_priority` 同步调用 `part_file::export_file`，把该文件范围内 .parts 的数据写回 payload，之后才更新存储层的优先级。posix 下这一步在网络线程里同步完成。app 侧 `handle.prioritizeFiles` 是异步投递：`torrent::prioritize_files` 立即更新分片优先级，但 `m_file_priority` 要等磁盘任务回来（`torrent::on_file_priority`）才更新；成功才发 `file_prio_alert`，失败则发 `file_error_alert`、置任务错误并 `pause()`（`torrent.cpp` 的 `prioritize_files`、`on_file_priority`）。在 `file_prio_alert` 到达之前不能认为数据已经在 payload。
> - **结合本项目：「V7-32 之后播放文件一定在 selected 里」这个前提不足以保证直读安全。** `refreshFilePriorities` 里 `storageWanted = wanted + playing`，播放文件的存储层优先级本来就 >0（`baselinePriority` 返回 DEFAULT 或 TOP_PRIORITY），这一点 V7-32 之前就成立，所以前提「播放文件 >0」大体成立。但它保证不了：① 时序，刚改选择或刚开始播放时优先级尚未应用，或搬运失败；② 边界片，邻居是未选文件时那一段在 .parts；③ 预览、封面等非播放文件的片在 .parts；④ 任务已处于错误状态。所以必须按切片逐个判断，不能只看「文件在不在 selected」。
> **(b) piece_finished / havePiece 为真时，数据是否可能还在写缓冲里**：posix 路径下不会。① `posix_disk_io.cpp` 里没有 store buffer，`async_write` 同步调用 `posix_storage::write` 并返回 false。② `posix_storage::write` 对 payload 是 `open_file`（`fopen` 模式 `rb+`，不存在则 `wb+`）、`fwrite`，离开作用域时 `file_pointer` 析构函数 `fclose`（`aux_/file_pointer.hpp`），用户态缓冲交给内核；对 .parts 是 `part_file::write` 里的 `pwrite_all` 系统调用。③ 一片收齐后 `torrent::verify_piece`（`torrent.cpp:11483`）调用 `async_hash`，posix 的 `async_hash` 用同一个 `posix_storage::read` 把整片读回来算哈希，哈希通过才进入 `on_piece_verified`（`:4184`）→ `piece_passed` / `we_have` → `piece_finished_alert`（`:4381-4382`）。所以 havePiece 为真时字节至少已经在内核页缓存（未必 fsync 到盘）；同一进程用 `FileChannel` 读 payload 能读到属于操作系统语义，不是源码结论【待真机验证】。mmap 共享映射的可见性我没有查。
> - **mmap_disk_io 不同**：`mmap_disk_io.cpp` 有 `m_store_buffer`（写入先放进缓冲，写任务完成才 erase，哈希读取也先查缓冲）。如果以后有人改成 `setDefaultDiskIO()`（64 位上选 mmap），havePiece 与「字节已在文件里」之间可能有窗口，必须重新验证。我只确认了 store buffer 的存在位置，没有精读 mmap 的 flush 语义【待验证】。直读代码旁要写注释，禁止把 `setPosixDiskIO()` 改回默认。
> - **V7-04 去掉周期性 FLUSH_DISK_CACHE 的影响**：`torrent.cpp:9747-9749` 的 `flush_disk_cache` 只触发 `async_release_files`，posix 下就是 `posix_storage::release_files()`，作用是关闭文件并 `flush_metadata`（写 .parts 的槽位表）。posix 没有写缓冲，所以它不影响 payload 的可见性，对直读前提没有影响。副作用在另一件事上：.parts 槽位表落盘变少（`set_file_priority` 末尾和析构仍会 flush），崩溃后 .parts 里的数据能否恢复我没有验证【待验证】。
> **(c) 跨文件边界、重命名、移动、sparse**：
> - 跨文件边界：直读要复刻 `readwrite_impl` 的拆分。用 `task.files` 里的 offset 和 size 把一片拆成若干文件切片，每段独立读；pad 文件的切片读出全 0（`posix_storage::read` 对 pad 文件调用 `read_zeroes`）；每段是否可直读按上面 (a) 判断，只要有一段不满足就整片回退 `readPiece`。
> - 重命名与移动存储：路径由 `m_renamed_files.file_path(m_files, idx, m_save_path)` 在每次打开文件时计算。`app/src/main` 下没有 `renameFile`、`moveStorage`、`move_storage` 的任何调用（grep 无命中），所以路径等于 `dirs.payload` 加布局里的相对路径。以后若加入这些调用，直读必须改用 libtorrent 的路径。part file 在 `m_save_path`（或 `part_file_dir`）下，名为 `.<infohash>.parts`。
> - sparse 与 allocate：RC_2_0 的 `posix_storage.cpp` 里没有 allocate 或 sparse 分支（grep 无命中），固定提交的差异也没涉及，所以 `params.storageMode = STORAGE_MODE_SPARSE` 在 posix 路径上看起来没有作用【待验证】。payload 文件是稀疏的：没写过的区域读出全 0 且不报错，所以只能读 havePiece 为真的片。`initialize_storage` 跳过优先级为 0 的文件（`storage_utils.cpp:527-532`），其余文件创建细节没有读完【待验证】。
> **结论：有条件通过。实现 V7-22 时必须加的防护**：
> 1. 运行时开关，默认关闭，不进用户设置页。
> 2. 只对同时满足下面三条的片直读：havePiece 为真；该片每个文件切片所在文件的**已应用**优先级都 >0（收到 `FILE_PRIO` 之后再确认，可自己记录，也可读回 handle 的文件优先级，libtorrent4j 里对应接口名需要核对【待验证】；`FILE_PRIO` 目前只在 `TorrentCoordinator.kt:1992` 触发 `applyWindow`）；任务没有 file error 或暂停原因。
> 3. 跨两个及以上文件的边界片、含 pad 文件的片、含优先级 0 文件切片的片，一律回退 `readPiece`。
> 4. 每个切片用 `FileChannel` 按 64–256 KiB 读；读不满、文件不存在、长度不符、任何异常，都回退 `readPiece`。
> 5. 抽样比对：前若干次，以及之后每隔若干次，同时走 `readPiece` 逐字节比对；一旦不一致，本会话关闭直读并写诊断日志。
> 6. 哈希失败或强制重检的片不直读（`HASH_FAILED` 已在 `alertTypes` 里）。
> 7. 保持 `setPosixDiskIO()`，并加注释说明直读的前提依赖 posix 的同步写入。
> **还需要在 Windows 和真机上用 libtorrent4j 做的实验**：A. 预览一个未选文件（或临时任务），用 adb 看 payload 与 `.parts`，确认数据在 .parts、payload 无数据或文件不存在。B. 随后播放该文件，等 `FILE_PRIO` 之后，把 payload 字节与 `readPiece` 逐片比对（含边界片），并确认 .parts 对应槽位已释放。C. V7-30 移出再加回：已存在的文件移出后继续写 payload，不存在的文件移出后写 .parts。D. 多文件种子的边界片：两段各在哪里，与上面推断是否一致。E. 暂停、强杀、冷启动后，对已校验片直读与 `readPiece` 比对。F. 分片刚好完成后立即直读，确认 `FileChannel` 能读到刚写入的数据。G. 32 MiB 大分片下，直读与 `readPiece` 的耗时和内存峰值对比。H. 确认 APK 里打包的 libtorrent4j 原生库确实对应 `24a3adf`。

**旧 §4.3-1 · Claude 对 Antigravity 草案（原 A1 直读）的审查意见**
1. **原 A1 直读**：方向对，但数据不一定在 payload 文件里。(a) 临时试看任务的文件优先级全是 IGNORE，libtorrent 会把数据写进 .parts，payload 文件里没有真实数据；(b) havePiece 为真时，数据可能还在 libtorrent 的写缓冲里没落盘【待验证】，V7-04 去掉周期 flush 后更要验证；(c) 跨文件边界的分片要拆成多段读。做法：试看时把当前播放文件设为非 IGNORE，下载量靠分片优先级控制（设置文件优先级会重置分片优先级，要先设文件再设分片）；先用 V7-02 拿到大部分收益，再做直读并加抽样比对。
   > [回复·Antigravity 12-09] 已同意。确实是我原草案漏考虑了临时任务文件优先级全 `IGNORE` 时数据落在 `.parts` 以及 `havePiece` 与磁盘写缓冲落盘时机的问题；按「先 V7-02/V7-03 → 批次 5 前置验证后再带开关+抽样比对上 V7-22」推进更稳妥。

---

## 6. V7-39 / V7-40 大跨度跳转偶尔卡很久（12-10）

> [分析·Claude 12-10] 真机日志 `BT 引擎实时诊断(3).txt`：Big Buck Bunny 263 MiB，未下完（已校验约 110 MB → 274 MB），任务「用户暂停」，↓0.16 MB/s。**结论：数据都在手机上，时间全花在 mpv 发出新请求之前。**
> 1. **证据**：所有跳转的 Range 都是 `verified=true`、`indexed=true`，提示偏移和实际请求偏移基本一致。卡住的几次，「点下跳转 → 新 Range」分别是 17.0 s（04:37:48 gen5 跳到开头）、5.7 s（gen3）、4.5 s（gen7）、3.3 s（gen15）、2.1 s（第二次打开的 gen6），而「新 Range → 出画」只有 0.12–0.75 s。正常跳转「点下 → 新 Range」约 0.07 s。
> 2. **原因**：mpv 一直往前多读（`DEMUXER_READAHEAD` 20 s / `DEMUXER_FORWARD_CACHE` 32 MiB），撞上一个还没下载的片。这时响应头已经发出、body 写到一半，服务端只能停在那里等这一片。用户跳到 mpv 缓冲之外，mpv 要先等手上这次 read 返回，才能发新位置的请求，于是一直卡到那一片下完或 30 s 超时。跳在 mpv 缓冲之内的不需要新请求，不受影响（gen4、gen12）。
> 3. **V7-37 为什么没管到**：它只结束「还没发响应头」的等待；这次卡住的都是已发头、body 中途等片的连接，日志里一条 `Cancelled stale blocked response` 都没有。这是 V7-37 审查时有意留下的缺口（见 V7-37 审查 ②：中途断开后，ffmpeg 会按旧偏移自动重连，又卡回同一片）。
> 4. **排除**：容器索引、高亮估算、32 MiB 大分片都不是这次的原因（BBB 索引正常、分片小、落点全在已校验片上）。这几项降级为大文件专项，见 §6。
> 5. **未解释**：第二次打开的 gen5 请求立刻发出，但 3.5 s 后才出画，推测是读到后面的空洞，属于「卡一下」，暂不处理，等 V7-39 之后的新日志再看。

> [决定·用户 12-10] 用 V7-39（主修）和 V7-40（可选）解决「跳转卡很久」，先写入计划，不执行。

---

## 7. 批次 1、2（待真机验收）

实现细节和审查留言见 git（提交 `6da127e` 的 PROGRESS.md §4.2）。真机验收结论写在这里，通过的条目从 PHASE1_PLAN.md §6 删除。
