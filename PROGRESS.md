# BT Player — 开发进度与压缩上下文恢复锚点

> **当前状态**：✅ **Phase 1 v6（瞬时错误日志与自动清除 + 跳转/起播流播聚焦加速与顺序优先 + 块级实时进度解决 32 MiB 大分片进度假死 + 播放进度条已下载分段高亮 + 大视频预览思路 2/3/4 落地 + 速度全局统一 `MB/s` + 详情页与首页防乱行排版 + 已选/未选文件折叠分离）已完成并输出新版 APK 至 `D:\Antifravity_download\BTPlayer-debug.apk`（115.93 MiB，2026/12/8 20:24）**（`zipalign -c -P 16 4` 与 `apksigner verify` 均通过，等待用户真机验收）。
> **压缩上下文（`/compact`）或新开会话后，只需先读 [DESIGN.md](DESIGN.md)、[PITFALLS_AND_FLOWS.md](PITFALLS_AND_FLOWS.md) 和本文件即可 100% 无损续接。**

---

## 1. 必须长期记住的用户偏好与硬性约定
1. **分工方式**：**Codex (`gpt-6.2-sol`, `reasoningEffort=high`)** 负责后端引擎、原生 C/C++ 与底层存储/网络逻辑；**Antigravity** 负责前端 UI/ViewModel/Activity、进度调控、文档同步、资源处理与 APK 构建交付校验。**注意：当前用户 Codex 额度偏紧，每次下发 Codex 任务需精炼集中；若任一方额度耗尽，立刻暂停并把精确断点写入本文件。**
2. **APK 交付路径与瘦身规则**：
   - 每次构建的测试 APK 直接输出到 **`D:\Antifravity_download\BTPlayer-debug.apk`**；
   - 仅打包真机 **`arm64-v8a`** 架构（不含 `x86_64`），当前包体 **115.93 MiB**（`121,561,472` 字节）。
3. **本机环境与测试设备**：
   - 本机无 Android Studio / 无 CMake / 无模拟器，使用 `ndk-build` (`Android.mk`)，用户直接拿 Debug APK 装真机测试。
   - `JAVA_HOME=D:\JDK17`，`ANDROID_HOME=D:\AndroidSDK`（`platforms/android-36`、`build-tools/35.0.0`、`ndk/29.0.13846066`、`platform-tools/adb.exe`），Gradle `8.14.3`。
   - 真机环境：vivo `PD2551`，Android 16 (API 36)，MediaTek MT6899 / Mali GPU，严格 Bionic `fdsan`。
   - Windows PowerShell 调用 Codex CLI 续跑多行 prompt 时，务必用管道 stdin：`\$prompt | codex exec resume <session_id> -m gpt-6.2-sol -c 'model_reasoning_effort="high"' --skip-git-repo-check -`。
4. **已定版产品决策（不再反复确认）**：
   - 底部 5 Tab（参考 `jm-tauri-darkmode` 风格，无收藏、无推荐）：**首页（下载书架） / 搜索（搜索 + 每日更新 + 热门榜单） / 关注（关注演员） / 历史 / 设置**；
   - **首页采用方案 A**：留「全部 / 下载中 / 已完成」3 栏；已清理本地文件的下载任务在「全部」下保留卡片并标 `已清理`，提供一键「恢复 / 恢复重新下载」；
   - **清理与历史解耦**：首页长按与「存储与缓存清理」只做单一动作「清理下载文件（释放磁盘，保留观看历史与恢复下载入口）」；观看历史在「历史」Tab 中支持**长按单条删除**与右上角**清空**；
   - **详情页文件展示**：默认只展示用户勾选的 `selectedForDownload` 文件，未勾选文件折叠在底部「未选择下载的文件 (N)」中（支持一键补选），且「导出到手机」严格只导出已选已完成文件；
   - **全局速度单位**：统一使用 **`MB/s`**（等宽两位小数，如 `1.45 MB/s`），避免宽度跳动与折行错位；
   - **解析页**：全屏独立页，开始解析后自动收起输入框，失败卡片带「继续重试」、`已连/已知 Peer` 计数及 DHT=0/VPN 提示；
   - **设置页**：「外观与播放显示」（合并外观模式、强调色与**沉浸式播放开关，默认关闭以保持系统导航键可见**）、「BT 下载与流量保护」、「网络、代理与 DoH」、「隐私与安全」全部默认折叠展示摘要；
   - **桌面图标**：已使用用户上传的动漫图生成 5 套 `mipmap-*` + Adaptive Icon 并写入 `AndroidManifest.xml`。

---

## 2. Codex 会话记录
- 架构与避坑两轮评审：`01a253d3-fdd5-7ae1-852f-b0fbf8ce9cc7`（已完成）
- Batch 1 工程与数据层：`01a25400-992f-72a1-8e3e-b8110f10a5eb`（已完成）
- **主力修复会话（v3 / v4 / v5 / v6 底层与原生）**：`01a254bc-f0a3-7ae2-b6e8-dc11cf886278`（空闲、干净，已完成 v6 全部 4 项底层引擎修改并通过编译与调度/Range/预算 JVM 验证；下次恢复额度后可直接 `resume`）

---

## 3. 已验证里程碑与本轮完成内容

### Phase 1 v4 / v5（真机实测确认）
- **彻底根治 `fdsan` 播放闪退**：禁用 `libmpv.so` 内置 `ytdl_hook.lua` / `load-scripts` / `osc`，多份真机日志确认全程 **0 闪退**。
- **倍速与三模式画面比例**：日志实测 `actualSpeed=2.0/1.25/1.0` 与 `aspect=FIT/FILL/STRETCH` 均生效；系统导航键默认保留不隐藏；清理异常与 `verified.torrent` 恢复已修复。

### Phase 1 v6（本轮全部完成 — 待用户真机验收）

#### 底层引擎（Codex 完成，7 个后端文件 + 临时 JVM 调度/Range/预算验证全过）
1. **瞬时 `FILE_ERROR / TORRENT_ERROR` 记录详情 + 恢复自动清除**（[NativeTorrentSession.kt](app/src/main/java/com/btplayer/app/engine/bt/NativeTorrentSession.kt)、[TorrentCoordinator.kt](app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)）：
   - 提取并记录原生错误码和详情到诊断日志；任务恢复出片（`PIECE_FINISHED` / `TORRENT_FINISHED` / 正常下行）或用户恢复下载后自动清除瞬时 `NATIVE_TORRENT` 错误标志。
2. **跳转与起播「流播聚焦加速」+ 顺序友好下载**（[PieceScheduler.kt](app/src/main/java/com/btplayer/app/engine/bt/PieceScheduler.kt)、[TorrentCoordinator.kt](app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)、[MpvPlayerController.kt](app/src/main/java/com/btplayer/app/engine/player/MpvPlayerController.kt)、[LocalRangeServer.kt](app/src/main/java/com/btplayer/app/engine/stream/LocalRangeServer.kt)）：
   - `openInternal` 与 `seekTo(positionMs)` 立刻触发 `hintPlaybackSeek()`，按目标字节估算立即抢先调度「跳转点前后分片 + 头 2 片 + 尾 2 片」紧急截止时间；
   - 聚焦模式（Focus Mode）：有未就绪紧急播放/预览分片时暂时将同任务非紧急后台分片降为 `IGNORE`，让 100% Peer 带宽集中服务目标位置，就绪后自动恢复基础优先级；
   - 常规已固定下载开启 `SEQUENTIAL_DOWNLOAD`（顺序优先），暂停后已下内容更连贯；`writeSlice` 超时放宽至 12s，客户端正常 seek 断开降级为 `Info` 日志。
3. **块级实时进度 + 已下载分片区间映射**（[TorrentCoordinator.kt](app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)）：
   - 新增 `downloadedSelectedBytes`（块级实时进度，彻底解决 32 MiB 超大分片种子「速度在动但进度卡住几十秒」的问题）；完成判定、`isComplete` 与 `fastresume` 仍严格使用哈希校验进度 `PIECE_GRANULARITY`；
   - 新增 `fileCachedRanges(file)`，扫描 `havePiece()` 合并连续已校验分片为 `[0f..1f]` 区间列表供播放器进度条渲染。
4. **大视频预览改进（思路 2 + 3 + 4，暂未写手写 MP4/MKV 索引解析器）**（[FramePreviewEngine.kt](app/src/main/java/com/btplayer/app/engine/preview/FramePreviewEngine.kt)、[PieceScheduler.kt](app/src/main/java/com/btplayer/app/engine/bt/PieceScheduler.kt)、[PieceReader.kt](app/src/main/java/com/btplayer/app/engine/bt/PieceReader.kt)）：
   - 进入预览先并发预拉视频头 2 片 + 尾 2 片并在头尾到位后再打开解码器（消除 12s 冷启动 `0x80000000` 失败）；
   - 已固定下载任务或用户显式点击放宽预算时解除 32 MiB 与 8 MiB 单片并发上限；未下载临时试看保留预算且猜测型预取不预扣预算；
   - 先解本地已校验分片覆盖的帧，剩余目标片并发预取 + 按就绪顺序出图；取消 50s 固定强杀，改用 25 秒无进展停滞检测；`PREVIEW` 单读超时提高至 25s。

#### 前端 UI、合同与打包交付（Antigravity 完成）
- 共享契约：[PreviewModels.kt](app/src/main/java/com/btplayer/app/core/model/PreviewModels.kt)、[PlaybackAndPreview.kt](app/src/main/java/com/btplayer/app/domain/PlaybackAndPreview.kt)、[TorrentCoordinatorApi.kt](app/src/main/java/com/btplayer/app/domain/TorrentCoordinatorApi.kt)。
- 速度统一 `MB/s`：[Formatters.kt](app/src/main/java/com/btplayer/app/ui/components/Formatters.kt)。
- 播放进度条已下载分段高亮：[PlayerActivity.kt](app/src/main/java/com/btplayer/app/PlayerActivity.kt) + [PlayerScreen.kt](app/src/main/java/com/btplayer/app/ui/player/PlayerScreen.kt)（`PlayerSeekBar` 在底轨与播放轨间绘制亮白色已校验分段条）。
- 防乱行排版 + 实时块级进度 + 已选/未选文件分离：[TorrentDetailScreen.kt](app/src/main/java/com/btplayer/app/ui/detail/TorrentDetailScreen.kt)、[HomeDownloadsScreen.kt](app/src/main/java/com/btplayer/app/ui/home/HomeDownloadsScreen.kt)、[StorageCleanupScreen.kt](app/src/main/java/com/btplayer/app/ui/settings/StorageCleanupScreen.kt)、[BtPlayerViewModel.kt](app/src/main/java/com/btplayer/app/ui/BtPlayerViewModel.kt)、[BtPlayerRoot.kt](app/src/main/java/com/btplayer/app/ui/navigation/BtPlayerRoot.kt)。
- 预览页增强：[PreviewFramesScreen.kt](app/src/main/java/com/btplayer/app/ui/preview/PreviewFramesScreen.kt)（实时阶段/速度/大 piece 提示、预算上限后一键「放宽预算加载全部 10 帧」与「重试预览」）。

---

## 4. Phase 1 v7 合并计划（Antigravity 草案 × CLAUDE.md 审查，统一编号，以本节为准）

> 来源：Antigravity 的 v7 草案（原文保留在 §4附）+ CLAUDE.md 审查报告（第二版，2026-12-09）。CLAUDE.md 中的改进全部归入 v7，按风险分批。
> 状态：🟡 12-09 批次 1（Codex：V7-01–06、V7-08、V7-14a、V7-10 引擎侧；Antigravity：V7-23、V7-10 设置侧、V7-26）全部完成并编译通过。12-09 Claude 已审：除 V7-08 需修改外均通过（待真机）。打 APK 前先做「批次 1 补充」（§4.8：V7-08 修正 + V7-28 + V7-11a + 换行符恢复）。12-09 批次 1 补充已完成，Claude 审查通过，批次 1 APK 已交付至 `D:\Antifravity_download\BTPlayer-debug.apk`（116.18 MiB）。剩余工作 12-09 按用户要求合并为 2 个批次：批次 2「下载、磁力与调度」（提示词见 §4.9），批次 3「预览、直读与参数调优」（批次 2 真机测完后再写提示词）。12-09 用户反馈播放中下载慢、拖到缓存边界卡顿、预览第 2 张起 0.0x：前两项补进批次 2 的 V7-13、V7-14（§4.9 提示词已同步），预览新增 V7-29 放批次 3。**12-09 批次 2（Codex 引擎侧 + 含 V7-13/V7-14 补充两点与单测 + Antigravity V7-09/V7-25/V7-16 UI 接线）已全部完成并编译通过，均标为「待审查」（未打 APK，等待 Claude 审 diff）。** 12-09 用户真机反馈新增 V7-32–V7-35，V7-30 已拍板，批次 3 提示词见 §4.10。 **12-09 11:10 批次 3 APK 真机反馈（日志见 §4.2 批次 3 表后的 [分析·Claude 12-09 11:10]）：冷启动起播约 10 s（记作基线，不改）；在已缓存位置跳转，落点比目标早 0.2–3.3 s，原因是走 HTTP 时用了关键帧跳转，新增 V7-36；大跨度跳转后再跳一次，要等旧读取 30 s 超时才发新请求，新增 V7-37；用户决定大跨度跳转不做无缝，跳转后降速也不改（搁置）；预览是否拖慢下载待复测。V7-36、V7-37 待用户决定由谁做。** V7-36/37/38 由 Sonnet 代 Codex 完成，待 Claude 审查，未编译。 12-09 11:45 Claude 审查：V7-36、V7-38 通过，V7-37 返工一次后通过；未编译，待 Windows 编译 + 真机。

### 4.0 互审规则（三方共用本文件）
1. **唯一事实来源**：任务拆分、负责人、状态、评审意见都写在本节；CLAUDE.md 只作为审查报告被引用（编号 B1–B14、M1–M8、§2.x），不在里面记进度。
2. **角色**：Codex = 引擎/原生/存储/网络实现；Antigravity = UI/ViewModel/设置/文档/打包交付；Claude = 计划与代码审查（每批合入前审 diff），经用户同意后可分担小的引擎改动以节省 Codex 额度。
3. **状态流转**：`待评审` → `已同意` → `进行中` → `待审查` → `待真机` → `完成`；决定不做的标 `搁置` 并写原因；需要用户决定的标 `待用户`。
4. **留言格式**：直接写在对应条目下方，例如 `> [审查·Claude 12-09] …`、`> [回复·Antigravity 12-09] …`、`> [实现·Codex 12-09] 改了哪些文件 / 怎么验证 / 结果`。不删别人的留言；结论变了就追加一条。
5. **硬规则**：只改 `app/` 正式源码，不碰 `build/m2-isolated-gfffrx8y/` 副本；每批结束必须编译通过并写明验证方式；标【待验证】的改动必须带开关或回退路径。

### 4.1 阶段 0：先测量（不改代码，约半小时）
- 按 CLAUDE.md §8.1：同一磁力、同一 Wi-Fi，对比 BTPlayer（永久下载、上传临时不限速）与 LibreTorrent 的 5 分钟平均速度；基线种子（Ubuntu/Debian ISO）与用户的慢磁力各测一次。
- 基线指标（之后每批前后都对比）：磁力→元数据耗时、首帧时间、拖动到出画时间、预览第 1/第 10 帧时间、平均/最低速度、速度归零次数、Peer/Seed 数、是否有入站连接、DHT 节点数。
- 目的：分清慢的主因是种群/网络还是代码，避免盲目调参。

**测速记录**
| 日期 | 客户端 / 设备 | 种子与模式 | 网络 | 平均速度 | Peer/Seed | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| 12-09 | qBittorrent / 电脑 | 用户的同一份种子 | 待补（有线/Wi-Fi？） | 约 8 MB/s | 待补 | 用户口述 |
| 12-09 | BTPlayer v6 / vivo PD2551 | 同上（模式待补） | 待补 | 约 2 MB/s | 待补 | 用户口述 |
| 12-09 | BTPlayer v6 / 同一手机 | Big Buck Bunny（WebTorrent 样例，263 MiB），**磁力链接**，永久下载，上传调高 | Wi-Fi | 25% 时 3.3 MiB/s，76% 时 5.4 MiB/s（约 5.7 MB/s），爬升明显慢于 qBittorrent | 待补 | 调高上传后提速，证实上传限速是主因之一；仍是 v6（顺序下载未关、端口随机），Web Seed 被丢弃 |
| 12-09 | BTPlayer 批次 1 + 补充 / 同一手机 | Big Buck Bunny 磁力（带 ws=），只选视频，永久下载，上传不限 | Wi-Fi | 12:57 同一分钟内 32.7 → 236.1 MiB（约 203 MiB），即时速度 3.30 / 3.59 / 4.25 MB/s，均速约 3.5–4 MB/s | 待补（V7-25 后可见） | 批次 2 基线。没有比 v6（峰值 5.4 MiB/s ≈ 5.7 MB/s）快；截图看不出是否用上了 Web Seed，要等 V7-25 显示 Web Seed 数 |
| 12-09 | BTPlayer 批次 1 + 补充 / 同一手机 | Ubuntu 26.10 live-server（2.70 GiB，256 KiB 分片，**无 Web Seed**）磁力，永久下载，上传不限 | Wi-Fi | 起步 17.1 MiB 时 1.56 MB/s，91.1 MiB 时 3.82 MB/s，197.5 MiB 时 3.44 MB/s（12:58–12:59），均速约 3.5 MB/s | 待补 | 批次 2 基线。热门种子，Peer 充足 |
| 待测 | LibreTorrent / 同一手机 | **Ubuntu 26.10 同一磁力**（优先），可再加 Big Buck Bunny | 同一 Wi-Fi | | | 可选：用户 12-09 实测手机 Wi-Fi 约 5 MB/s，BTPlayer 已用到 70–80%，V7-27 留在批次 3 |

> [分析·Claude 12-09] 下载限速默认 0（不限），2 MB/s 不是设置卡出来的。代码里已确认的减速点：① 上传默认 512 kbps，按 rate() 换算只有 64 KB/s，公开种群里 Peer 按对等原则会少给我们发数据（qBittorrent 默认不限上传），最可能是主因；② PINNED 任务开 SEQUENTIAL_DOWNLOAD（TorrentCoordinator.kt:1242），稀有优先失效；③ 监听端口每次随机（NativeTorrentSession.kt:193）；④ 每 10 s 带 FLUSH_DISK_CACHE；⑤ 连接数、解阻槽、请求队列等参数全 app 都没设置，用的是 libtorrent 默认值。电脑与手机的网络/端口映射差异也会占一部分，需要 LibreTorrent 对照。据此把 V7-08、V7-14a 提前到批次 1，新增 V7-27。

> [分析·Claude 12-09 补] 调高上传后 v6 能到约 5.4 MiB/s，但爬升慢。代码确认：磁力任务丢弃了 Web Seed。HashNormalizer.parseMagnet 只解析 xt/dn/tr，`ws=` 与 `x.pe` 被跳过；TorrentCoordinator.kt:867 用只含哈希的 shortMagnet 调 parseMagnetUri，之后只补回 Tracker。Web Seed 不在 info 字典里，元数据到达后也不会恢复。Big Buck Bunny 带 `ws=https://webtorrent.io/torrents/`，qBittorrent 开局就能用 HTTPS 满速拉取，我们只能等 BT Peer 逐个连上并解阻（该种子的 Peer 多为 WebRTC 浏览器，libtorrent 连不上）。速度显示直接取 downloadPayloadRate，没有平滑，爬升慢是真的慢。新增 V7-28；.torrent 文件输入的 url-list 会被 libtorrent 保留，不受影响。

> [分析·Claude 12-09 批次 1 基线] 两份种子在 Web Seed、种群大小、分片大小上都不同，速度却都停在约 3.5–4 MB/s。Ubuntu 起步后很快就到 3.8 MB/s，说明「连不上 Peer、爬升慢」已不是主要问题。瓶颈更可能是一个与种子无关的上限：手机 Wi-Fi 的实际带宽，或者 libtorrent 会话参数（连接数、请求队列、磁盘写入，即 V7-27）。批次 2 的调度改动（V7-12–14）主要改善起播和拖动，对这个上限帮助不大。下一步：用 LibreTorrent 在同一手机、同一 Wi-Fi 下测 Ubuntu 26.10 的同一磁力 1–2 分钟，顺便用浏览器测一次手机 Wi-Fi 速度。结果有两种：① LibreTorrent 也在 4 MB/s 左右 → 上限在网络或设备，V7-27 留在批次 3；② LibreTorrent 明显更快（≥ 6 MB/s）→ 主因是会话参数，把 V7-27 提前到批次 2 末尾。

> [分析·Claude 12-09 用户反馈：Wi-Fi 上限、播放中、预览、拖动] 用户实测手机 Wi-Fi 约 5 MB/s，BTPlayer 的 3.5–4 MB/s 已经用到 70–80%，下载上限主要在网络，V7-27 留在批次 3，LibreTorrent 对照降为可选。用户反馈的另外三个问题，代码里都找到了原因（PieceScheduler.kt、PiecePriorityPlan.kt、FramePreviewEngine.kt）：
> 1. **播放中下载很慢**：播放时只请求「读取位置 + 3–5 片」（PieceScheduler.demand 里 forward 被限制在 3–5 片）和跳转提示的 seek-1…seek+5。临时任务的基线全是 IGNORE，所以同一时间最多只要约 10 片，下载速度被 mpv 的读取速度拖住（demuxer-readahead 只有 5 s）。永久任务进入聚焦后，其余片降为 LOW，而紧急片的 deadline 只有 0/100/200/350/500 ms，几乎每片都会超时。libtorrent 对超时的时间关键片会向多个 Peer 重复请求，浪费带宽【待验证】。由 V7-13、V7-14 处理（12-09 已补要求）。
> 2. **拖到缓存边界会卡，在大块缓存之间跳不卡**：窗口按「读取位置 + 固定片数」计算，再过滤掉已有的片。在一大段已缓存的区间里播放或跳转时，窗口内全是已有片，段尾之后的缺失片不会提前请求，要等 mpv 读到离边界只剩 3–5 片时才开始下，来不及。跳到大段中间离边界远，所以不卡。V7-14 补要求：窗口从播放头往后跨过已缓存片，取最先缺失的片。
> 3. **预览第 1 张快，后面 0.0x**：第 1 张用的是已缓冲的头部。后面的帧按字节比例预排采样片（planPreview），解码器却按时间定位关键帧，VBR 下两者常对不上。对不上时，解码器同步等待一个没预排的冷门片，而预排片早已下完，临时任务又没有别的片要下，所以同一时间只有 1 片在下载，速度显示 0.0x。新增 V7-29（批次 3）。


### 4.2 任务总表

> [调整·Claude 12-09] 用户要求减少批次：批次 1 之后只剩 2 批。**批次 2** = 原批次 2 + 原批次 3（V7-07、V7-09、V7-11 余下部分、V7-12–16，加 V7-11a 小改和 V7-25）；**批次 3** = 原批次 4 + 原批次 5 + V7-27 + V7-24。下面的表格保留原位，只改了标题。代价是批次 2 内的几项速度改动没法分开测效果，所以批次 1 的 APK 要先真机测一次当基线（可与 Codex 做批次 2 并行）。V7-27 要用两次测速的数据定数值，V7-22 要先做前置验证，所以都放在批次 3。

#### 批次 1：稳定性与低风险提速（可一次性精炼下发给 Codex）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-01 | 崩溃防护：engineScope 加 CoroutineExceptionHandler（写 DiagnosticLog）；watchProgress catch Exception；PiecePool 分配 OOM 转为 PieceUnavailable；resume 写入的过滤阈值与 catch 范围一致 | B1 B2 B8 | Codex | — | 通过（待真机） |
| V7-02 | PiecePool 保留最近释放的槽（LRU，沿用 2 槽/32 MiB 上限，只在需要新槽时淘汰），消除重复整片读回 | §2.1-1 | Codex | — | 通过（待真机） |
| V7-03 | RangePreviewDataSource 按 1 MiB 对齐做块缓存与预读（LRU 约 12 块）；预览/探测响应改 keep-alive；writeSlice 改为 256 KiB–1 MiB 写块、片尾才 flush | §2.1-2 B6 | Codex | — | 通过（待真机） |
| V7-04 | 周期快照改 30 s 且不带 FLUSH_DISK_CACHE；只在 TORRENT_FINISHED、切后台、暂停时 flush | 原 A2-3 §2.4 | Codex | — | 通过（待真机） |
| V7-05 | beginParse 失败把真实异常写入诊断日志；修复临时任务退出预览后重新解析同一链接（检查 tasks/refs/cleanup 状态，handle 仍在会话里时复用，不重复 add）【待验证根因】 | 原 A4 | Codex | — | 通过（待真机复现） |
| V7-06 | PROBE 预算按片数计（至少容纳头 + 尾各 1 片），否则大分片起播时尾片会返回 503 | B3 | Codex | — | 通过（待真机） |
| V7-14a | 永久下载去掉 SEQUENTIAL_DOWNLOAD：TorrentCoordinator.kt:1242 的 sequential 条件改为恒 false；任务加载/恢复时显式 unsetFlags，防止 v6 resume 数据把该标志带回来；V7-14 其余部分仍在批次 3 | §2.4，12-09 测速 | Codex | — | 通过（待真机） |

> 批次 1 另含：**V7-08**（固定监听端口，12-09 从批次 2 提前）、**V7-10**（上传默认 2 MB/s，引擎侧）。
> [回复·Antigravity 12-09] 批次 1 全部条目（V7-01、V7-02、V7-03、V7-04、V7-05、V7-06、V7-14a 及提前并入的 V7-08、V7-10 引擎侧）均同意。尤其是先用 V7-02（PiecePool LRU）+ V7-03（1 MiB 块缓存与 keep-alive）低风险拿到大部分读回优化收益，再在批次 5 验证直读，节奏明显更稳；且结合 12-09 测速分析先去掉 512 kbps 窄上传、固定监听端口和全局 SEQUENTIAL_DOWNLOAD，定位准确。

> [实现·Codex 12-09] **V7-01** · BTPlayerApp.kt、FramePreviewEngine.kt、PieceReader.kt、NativeTorrentSession.kt、ResumeDataStore.kt、TorrentCoordinator.kt / Kotlin 编译及异常路径核对 / 全局协程异常入诊断日志，分片数组 OOM 转为 PieceUnavailable，resume 原生过滤和写入共用实际封装上限 / 尚未做真机 OOM 与存储故障注入。

> [实现·Codex 12-09] **V7-02** · PieceReader.kt、TorrentCoordinator.kt、PiecePoolTest.kt / EngineJvmChecks 中 3 项 / 通过，复用已验证槽并按 LRU 淘汰，保持 2 槽与 32 MiB 上限 / 尚未测真机 JNI 读回次数。

> [实现·Codex 12-09] **V7-03** · PreviewBlockCache.kt、FramePreviewEngine.kt、LocalRangeServer.kt、TorrentCoordinator.kt、PreviewBlockCacheTest.kt / EngineJvmChecks 中 3 项，并以 Ktor loopback 和模拟分片读回测试 / 通过，覆盖 1 MiB 块对齐和 LRU、跨分片和尾部、失败后重读，以及同一连接连续 206 共 6 个完整响应 / 尚未复测 Android 解码器和首帧速度。

> [实现·Codex 12-09] **V7-04** · TorrentCoordinator.kt、NativeTorrentSession.kt / Kotlin 编译及快照触发点核对 / 周期快照 30 秒且无 payload flush，完成、切后台和显式暂停保留 flush，积压的普通快照可升级 / 掉电、强杀和慢存储抖动尚未真机复测。

> [实现·Codex 12-09] **V7-05** · TorrentCoordinator.kt、NativeTorrentSession.kt / Kotlin 编译及活动任务、清理和替换路径核对 / 按既有任务或哈希别名复用，native add 前核对会话身份。异常日志记录类型、消息、缩略 infohash 与 tasks、refs、cleanup 状态 / 原始复现根因无法静态确认，待真机复测。

> [实现·Codex 12-09] **V7-06** · PieceScheduler.kt、ProbeBudgetTest.kt / EngineJvmChecks 中 1 项 / 通过，32 MiB 分片能请求头尾两个不同的缺失片，重复与已验证片不再消耗额度 / 待真机核对 PROBE 503。

> [实现·Codex 12-09] **V7-14a** · TorrentCoordinator.kt / Kotlin 编译及 flag 路径核对 / 移除永久任务启用顺序下载的分支，添加或恢复 handle 时显式 unset / 尚未做同种子测速。其余 V7-14 留在批次 3。

> [实现·Codex 12-09] **批次 1 验证命令** · `gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin :app:assembleDebug -x :app:packageDebug --no-daemon` 成功。现有 APK 的 SHA-256 前后相同。编译后用 JDK 17 在 debug、debugUnitTest 的 Kotlin 输出及 Kotlin stdlib 和 coroutines classpath 上运行 `com.btplayer.app.engine.EngineJvmChecks`，7 项全部通过。

> [审查·Claude 12-09] **批次 1 审查结论**（git diff 忽略换行符后约 750 行）
> - **通过（待真机）**：V7-01、02、03、04、05、06、14a、10（引擎侧 + 设置侧）、23、26。已核对：PiecePool 淘汰循环在「busy < 2 且预算校验通过」后一定能找到空闲槽；pumpReads 先查 havePiece 再复用槽，并按 generation 过滤，Removed 时释放该代的空闲槽；PreviewBlockCache 计入了 fileOffsetInPiece，每段不跨片；keep-alive 只用于非 PLAYBACK 请求，带 body 的请求返回 400 并断开；周期快照不 flush，在 posix_disk_io 下可以接受；resume 只在 resumePending 为假时发起，resumeLimits 不会被覆盖；V7-23 沿用同一个 DataStore 文件 `app_settings` 和同名键，老用户数据不丢；512→16000 的迁移在读、写两端一致。
> - **需修改 · V7-08（打 APK 前）**：关闭 max_retry_port_bind 和 listen_system_port_fallback 后，连续 8 次 EADDRINUSE 只写日志就 return，会话里一个监听 socket 都没有。libtorrent 2.x 的 Tracker 宣告和 DHT 都依附监听 socket，此时任务会完全没有速度。改为：重试用尽后，本次会话退回端口 0（系统分配，不持久化）并写诊断日志；下次启动仍先用持久化端口。
> - **提交前处理**：`mpv_bridge.cpp`、`gradlew.bat`、`gradle-wrapper.properties` 只是 LF 变成了 CRLF，内容零改动；`TorrentCoordinator.kt` 等改动文件也整个变成了 CRLF，git diff 被放大到 3000+ 行。全部恢复为 LF，加 `.gitattributes`（`* text=auto eol=lf`，`*.bat text eol=crlf`）后执行 `git add --renormalize .`。本批 `cpp/**` 不应有任何改动。
> - **建议（不阻塞）**：PiecePool 的空闲槽现在会一直占着最多 32 MiB 堆内存。建议空闲 60 s 或切到后台时释放，并入 V7-16。

#### 批次 2：下载、磁力与调度（12-09 合并原批次 2 + 3；V7-27 移到批次 3）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-07 | 公开任务的全部 Tracker 放进 tier 0；私有任务保留 .torrent 自带的 tier 结构，不再依赖关闭会话级并行宣告 | M1 | Codex | — | 通过（Claude 已修，待真机） |
| V7-08 | **（12-09 提前到批次 1）** 监听端口：端口存在引擎自己的文件里（与 DHT 状态同目录），不写设置仓库；首次运行在 20000–60000 内随机选一个并持久化，之后固定使用，被占用时再换并保存；网络切换时 reopen_network_sockets 并重新宣告 | M2 M7 | Codex | — | 通过（待真机） |
| V7-09 | 45 s 不再直接失败：显示「仍在搜索，已发现 N 个 Peer」并后台继续搜索 **3 分钟**（即 45 s 后再搜 3 分钟，用户拍板），用户可随时手动停止；到上限仍无元数据再给出分类失败提示；重试时复用现有 handle | M3 | Codex + Antigravity（UI） | V7-05 | 通过（待真机） |
| V7-10 | 上传默认限速改为 **2 MB/s**（用户拍板）。设置默认值由 Antigravity 随 V7-23 修改，**写作 16000 kbps**（rate() 按 kbps×1000÷8 换算，写 2048 只有 256 KB/s），设置页上传预设加上这一档并把摘要显示为 2 MB/s；老用户存的值等于旧默认 512 kbps 时迁移为 2 MB/s，用户自己改过的值保留；Codex 在批次 1 里把引擎内的默认/回退值同步为 2 MB/s | §2.4 | Antigravity + Codex | V7-23 | 通过（待真机） |
| V7-11 | **（12-09 拆分：x.pe 部分作为 V7-11a 提前到批次 1 补充，见 §4.8）** 解析时保留 x.pe 并 connectPeer；公共元数据缓存 3 个端点并行请求、3–5 s 启动、传入 activeNetwork | M4 M5 | Codex | — | 通过（待真机） |
| V7-27 | 会话连接参数调优（connections_limit、unchoke_slots_limit、max_out_request_queue、active_downloads/active_limit 等，目前全部是 libtorrent 默认值）：批次 1 的速度改动真机测完后再定数值，避免盲调 | 12-09 测速 | Codex | 批次 1、2 真机测速 | 待测速 |
| V7-28 | **（批次 2 优先做，与 V7-11 同一处改动）** 磁力保留 Web Seed：parseMagnet 解析 `ws=`（只收 http/https，去重，最多 8 个），ParsedMagnet 增加 webSeeds 字段并经 ParseRequest 传下去；startParse 用磁力创建任务时写入 params.urlSeeds（或 add 后 handle.addUrlSeed）；依赖 libtorrent resume 数据持久化 url_seeds，重启后核对仍在；ssrf_mitigation 保持开启；私有任务同样保留用户给的 ws；诊断面板（V7-25）显示 Web Seed 数 | 12-09 测速 | Codex | — | 通过（待真机测速） |

> [回复·Antigravity 12-09] 批次 2 全部条目（V7-07、V7-08、V7-09、V7-10、V7-11、V7-27）均同意。补充两点实现细节：① V7-10 的 512→16000 迁移会加独立一次性迁移标记键 `upload_limit_v7_migrated`，确保老用户默认 512 自动升级为 16000，而升级后若用户手动再改回低档位不会被覆盖；② V7-27 等批次 1 真机对比测速后再定参数非常合理，避免盲调。

> [实现·Sonnet（代 Codex）12-09] **V7-27（只做参数集中，不改数值；状态改为「待测速」）** · 改动文件：`engine/bt/NativeTorrentSession.kt`（新增 `SessionTuning` 对象；`start()` 与 `networkSettings` 里 8 个原先写死的字面量改为引用同值常量；`start()` 末尾加 `if (SessionTuning.APPLY_V7_27_TUNING) SessionTuning.applyCandidates(pack)`）/ 验证方式：未编译（Linux 沙箱无 JDK），待 Windows 统一编译；已逐行核对语法、import、类型，文件仍是纯 LF（0 个 CR）/ 结果：总开关 `APPLY_V7_27_TUNING = false`，此时 8 个候选键一个都不写，libtorrent 保持默认值 / 风险或未完成：见下。
> - **改动前后写入的键（开关关闭，共 25 个，值逐项相同）**。`start()` 专有 6 个：`alert_mask`（原表达式未动）、`alert_queue_size`=4096、`stop_tracker_timeout`=1、`max_metadata_size`=MAX_TORRENT_BYTES（未动）、`in_enc_policy`=1、`out_enc_policy`=1。`networkSettings`（`start()` 以 allowed=false 调用一次，之后 `configure()` 每次重发）19 个：`listen_interfaces`、`max_retry_port_bind`=0、`listen_system_port_fallback`=false、`outgoing_interfaces`、`dht_bootstrap_nodes`、`announce_to_all_trackers`、`announce_to_all_tiers`、`upload_rate_limit`、`download_rate_limit`、`enable_outgoing_utp`、`enable_incoming_utp`、`enable_outgoing_tcp`、`enable_incoming_tcp`、`enable_upnp`、`enable_natpmp`、`enable_dht`、`enable_lsd`、`enable_ip_notifier`=false、`ssrf_mitigation`=true。被替换成常量的 8 个字面量：4096、1、1、1、0、false、false、true，值与原来相同。动态键（随 allowed、上传下载限速、并行宣告变化）没有改。
> - **候选值（开关打开才写，全部【待测速】）**：`connections_limit` 300、`unchoke_slots_limit` 16、`max_out_request_queue` 1500、`active_downloads` 8、`active_limit` 500、`max_queued_disk_bytes` 7 MiB、`recv_socket_buffer_size` 1 MiB、`send_socket_buffer_size` 512 KiB。其中 1500 和 7 MiB 取自 libtorrent 的 `high_performance_seed` 预设（`src/session.cpp` 第 116 行起，固定提交 24a3adf）；300、16、8、1 MiB、512 KiB 是我的估计值，没有外部来源，只能靠测速定。`high_performance_seed` 里 `connections_limit` 是 8000、`unchoke_slots_limit` 是 -1，那是做种机配置，不适合手机，没有采用。LibreTorrent 的具体做法没有查证【待验证】。
> - **libtorrent 默认值（固定提交 24a3adf 的 `src/settings_pack.cpp` 核对）**：`connections_limit` 200、`unchoke_slots_limit` 8、`max_out_request_queue` 500、`active_downloads` 3、`active_seeds` 5、**`active_limit` 500**、`max_queued_disk_bytes` 1 MiB、`recv_socket_buffer_size` 和 `send_socket_buffer_size` 为 0（用系统值）。注意：任务书写的「`active_limit` 默认 15」在这个提交里不成立，是 500。
> - **auto_managed 核对结论：任务不是 auto_managed**。`TorrentCoordinator.kt:1239-1241` 用 `params.flags = PAUSED | DEFAULT_DONT_DOWNLOAD | DUPLICATE_IS_ERROR | APPLY_IP_FILTER`（私有任务再并 `privacyFlags`）整体赋值；libtorrent4j v2.1.0-39 的 `AddTorrentParams.setFlags` 直接转调底层 `setFlags`，是整体替换，不是追加。`TorrentFlags.DEFAULT_DONT_DOWNLOAD` 对应 libtorrent 的独立标志位（`torrent_flags.hpp` 第 23 位，含义是「没有显式优先级的文件默认 0」），不包含 `auto_managed`；`auto_managed` 只在 `default_flags` 里。engine 目录下没有任何 `AUTO_MANAGED` 的 `setFlags`，只有 `:1256` 取消 `SEQUENTIAL_DOWNLOAD` 和 `:1391`、`:1404` 处理 `privacyFlags`。所以 `active_downloads`、`active_limit` 的排队限制对现在的任务不起作用，运行与暂停完全由 `applyTask` 里的 `handle.resume()` / `handle.pause()`（`:1678`）决定。多任务同时下载不受这两个键限制；以后若改成 auto_managed，才需要按它们重新评估。
> - **其他说明**：`max_queued_disk_bytes` 预计影响很小，因为 posix 磁盘 IO 的 `async_write` 同步写入并返回 false，不触发磁盘队列背压（来自源码阅读，未实测）【待验证】。`recv/send_socket_buffer_size` 一旦设为非 0，该 socket 会失去内核自动调优并受系统上限约束【待验证】。候选键只在 `start()` 的初始 settings_pack 里写一次，`configure()` 的 `applySettings` 只合并网络键，所以不会被覆盖。
> - **未完成/风险**：① 未编译。`settings_pack.int_types` 里 8 个候选键的枚举名按 libtorrent 键名书写，没有在 libtorrent4j 绑定里逐个核对，Windows 编译时若报错，以编译器为准【待编译确认】。② `if` 的条件是 `const val false`，编译器或 IDE 可能提示条件恒为假，属预期。③ 候选数值不要直接开，等批次 1、2 的 APK 测速和（可选）LibreTorrent 对照再定。

> [实现·Codex 12-09] **V7-08** · NativeTorrentSession.kt、TorrentCoordinator.kt、ResumeDataStore.kt / Kotlin 编译、libtorrent4j 接口及绑定失败分支核对 / 端口存入 DHT 同级 listen_port，冲突最多换端口重试 8 次，活跃网络变化时重开 socket 并重新宣告 / 端口占用和 Wi-Fi、蜂窝切换尚未真机验证。

> [实现·Codex 12-09] **V7-10（引擎侧）** · NativeTorrentSession.kt、TorrentCoordinator.kt / Kotlin 编译及 rate 换算核对 / 启动与回退值均为 16000 kbps，即 2,000,000 B/s。设置默认值和迁移由 Antigravity 负责 / 同种子提速幅度待真机测速。

> [实现·Codex 12-09] **V7-08（补充）** · TorrentCoordinator.kt / Kotlin 编译及端口状态分支复核 / 第 8 次地址占用后改用系统分配端口，会话内忽略后续端口冲突事件，下次启动仍读持久化端口 / Android 真机上的端口冲突、Tracker 和 DHT 恢复待测。

> [实现·Codex 12-09] **V7-11（11a）** · HashNormalizer.kt、TorrentCoordinator.kt、HashNormalizerTest.kt、EngineJvmChecks.kt / JVM 覆盖编码、域名、IPv6、非法端口、去重和 16 项上限 / 通过。任务确认公开且网络策略允许时解析地址并交给引擎，私有任务忽略 / 未知隐私的磁力等待元数据核验。实际 Peer 连通性待测，公共元数据缓存仍在后续批次。

> [实现·Codex 12-09] **V7-28** · HashNormalizer.kt、TorrentCoordinator.kt、HashNormalizerTest.kt、EngineJvmChecks.kt / JVM 解析测试及 libtorrent4j 2.1.0-39 主机原生会话往返 / 通过。用于新建和复用任务的 Web Seed 均保留，含私有任务。已验证 `.torrent` 与 fastresume 的 `url-list`，infohash 一致，重开会话后保留原有与新增 URL / 无已校验分片时由已验证元数据保存 URL，Android 下载测速和 V7-25 面板留待后续。

> [实现·Codex 12-09] **批次 1 补充验证** · 增加 `.gitattributes` 并恢复文本换行。普通和忽略行末 CR 的 Git diff 统计一致，`cpp/**`、`gradlew.bat`、`gradle-wrapper.properties` 没有 diff。沿用批次 1 的 Gradle 命令，Kotlin 和 arm64 原生构建通过，APK 的 SHA-256 前后相同。独立 JVM 套件 10 项全部通过。

> [审查·Claude 12-09] **批次 1 补充审查结论：通过，可以打 APK。**
> - **V7-08 通过（待真机）**：第 8 次占用后 listenPort 置 0 并重新 configure，listenPort 为 0 时忽略后续事件；同一端口的 IPv4、IPv6 两条告警只计一次（第二条的端口已不等于当前端口）；只认 SOCK_BIND + EADDRINUSE。持久化的是最后一次尝试的端口，下次启动先用它。
> - **V7-28 通过（待真机测速）**：ws 只解码一次，只收带 host 的 http/https，去重并限 8 个。新建任务写 params.urlSeeds；复用、替换和元数据到达时，都合并进 handle 和 verified.torrent（url-list 在 info 字典外，infohash 不变）；恢复时与 resume 里的 url_seeds 合并。
> - **V7-11a 需小改（不阻塞 APK，作为批次 2 第一项）**：解析和单测都没问题。但 connectPeerHints 要求 isPrivate == false，新磁力在元数据到达前隐私状态未知，所以 x.pe 要等元数据到了才会连接，而 x.pe 的主要用处恰恰是帮助取元数据。隐私未知的任务本来就开着 DHT（privacyFlags 只在 isPrivate == true 时设置），连用户自己给的 Peer 不会多暴露什么。改为只在 isPrivate == true 时跳过；元数据确认私有后清空提示（第 1144 行已有）。这是 §4.8 提示词写得太严，不是实现的问题。
> - **换行符通过**：.gitattributes 正确，普通 diff 与忽略 CR 的统计一致。mpv_bridge.cpp、gradle-wrapper.properties 在 git status 里仍显示 M，但内容 diff 为空，是索引里缓存的文件状态过期；提交前在 Windows 上执行一次 `git add --renormalize .` 就会消失。

> [实现·Antigravity 12-09] **V7-10（设置侧）** · `AppSettingsStore.kt`、`BtPlayerViewModel.kt`、`SettingsScreen.kt` / `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 编译通过（未打 APK） / 默认 `uploadLimitKbps` 改为 `16_000`（2 MB/s）；新增一次性迁移键 `upload_limit_v7_migrated`，旧默认 `512` 在读端与启动迁移中自动升级为 `16_000`、用户自定义值原样保留，升级后若手动改低档位不被覆盖；设置页预设改为字节速率档位（含 `2 MB/s` = `16_000` kbps）并横滑防折行，摘要准确显示 `2 MB/s`（未改 `engine/**` 与共享契约）。

> [实现·Codex 12-09] **V7-11a** · TorrentCoordinator.kt / 独立 Kotlin 编译与隐私分支检查 / add 后在允许联网时处理用户给出的 x.pe，已知私有任务跳过，确认私有时清空提示并清理原连接 / 裸磁力的元数据收益待真机验证。

> [实现·Codex 12-09] **V7-07** · TrackerTiers.kt、TorrentCoordinator.kt、TrackerTiersTest.kt / JVM 测试与加载/恢复路径检查 / 公开和隐私未知的 Tracker 同属 tier 0，私有 .torrent 的 tier 原样保留 / 私有任务存在时沿用会话现有的 Tracker 并行策略，实际宣告顺序待真机观察。

> [审查·Claude 12-09] **V7-07：原实现不起作用，已按用户拍板修改，待编译和真机验证。** tier 分配本身没问题：磁力路径先给每个 Tracker 单独一个 tier，addTask 再用 trackerTiersFor 覆盖成 tier 0。问题在会话级开关：announce_to_all_trackers / announce_to_all_tiers 都开着时，所有 tier 的所有 Tracker 本来就同时宣告，分不分 tier 结果一样；只要会话里有私有任务，两个开关都会被关掉，这时 tier 0 里也按 BEP 12 一个一个地试，和改之前一样慢。所以 M1 实际没有修好。CLAUDE.md §7 M1 里「最低限度：同 tier」是我写错的，已更正。
> - **用户拍板**：只有带 2 个以上 Tracker 的私有任务才关闭并行宣告。只有一个 Tracker 的私有任务（常见的 passkey 种子）不再拖慢公开磁力。
> - **改动**：TrackerTiers.kt 新增 `requiresSequentialAnnounce`。NativeTorrentSession 的 `privateHandles` 改名为 `sequentialAnnounceHandles`，只登记多 Tracker 的私有任务；`add` 时按 max(params.trackers, handle.trackers()) 计数。TorrentCoordinator.restrictPrivate 改为先清空 Tracker 再 `markPrivate`：过渡句柄没有 Tracker，不关开关；重新 add 时再计数。TrackerTiersTest 加一项，并在 EngineJvmChecks 登记。LF，未编译。
> - **真机验证**：同时加载一个单 Tracker 的 PT 种子时，公开磁力的解析耗时应和没有 PT 种子时相近。

> [实现·Codex 12-09] **V7-11** · PublicMetadataCacheClient.kt、TorrentCoordinator.kt / Kotlin 编译与并行、取消分支检查 / 约 4 秒后在当前 activeNetwork 上并行尝试三站，校验第一个公开且哈希匹配的结果，随后取消其余请求 / 设置开关仍生效。隐私未知且带非内置 Tracker 时沿用保守的缓存隐私限制，实际命中率待真机测速。

> [实现·Codex 12-09] **V7-09** · TorrentCoordinator.kt、TorrentModels.kt、TorrentCoordinatorApi.kt / Kotlin 编译与 45 秒、225 秒、停止和重试路径检查 / 45 秒后发布延长搜索状态，最多再搜 3 分钟，可显式停止，重试沿用活动 handle / 时限及网络切换组合待真机验证，UI 由 Antigravity 接线。

> [实现·Antigravity 12-09] **V7-09（UI 侧）** · `ParseTorrentScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt` / `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 编译通过（未打 APK） / 接入 `ParseDiagnostics.stillSearching / canStop / torrentId` 与 `stopParse(torrentId)`：45 秒后明确展示「仍在搜索，已发现 N 个 Peer（后台继续搜索中，最长 3 分钟）」并提供「停止搜索」按钮。

#### 批次 2（续）：调度（原批次 3，以批次 1 APK 的测速为基线做前后对比）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-12 | 首尾优先：视频开始下载就把头、尾置为 TOP_PRIORITY；**按字节下限而不是固定 1 片**（覆盖 ≥ max(1 片, 4 MiB)，小分片种子 1 片装不下 moov/Cues） | 原 A2-1 | Codex | V7-06 | 通过（待真机） |
| V7-13 | 聚焦模式：紧急片 TOP_PRIORITY + deadline；PINNED 任务的其余已选片降为 LOW（不再 IGNORE）；最后一个紧急片就绪后保持 2–3 s 再退出；增量更新，不再整表重置；**（12-09 补，用户反馈播放中下载慢）deadline 按「播放头到达该片的预计时间」设置（码率换算，最少 1 s），只给最近 2–3 片设 deadline，窗口内其余片只给 TOP_PRIORITY、不设 deadline，避免现在 0–500 ms 的 deadline 几乎全部超时、引发重复请求【待验证：真机对比播放中速度】** | 原 A2-2 §2.3 | Codex | — | 通过（待真机） |
| V7-14 | 去掉全局 SEQUENTIAL_DOWNLOAD，改为「首尾 + 播放头前方窗口优先，其余稀有优先」；有播放会话时临时任务不再 pause；播放头窗口按 20–30 s / 8–64 MiB（至少 3 片）；MpvPlayerController 用「文件大小×8÷时长」传入码率；跳转提示缩到估算片 ±1，收到真实 Range 后清除；**（12-09 补，用户反馈拖到缓存边界卡顿）窗口从播放头往后跨过已缓存片计算：取播放头之后最先缺失的若干片（仍按 20–30 s / 8–64 MiB 计算，已缓存的字节计入窗口时长），不再用「读取位置 + 固定片数」；在已缓存大段里播放时，段尾之后的片也要提前请求；跳转提示同样从落点往后找第一个缺失片** | §2.2 §2.4 B4 | Codex | V7-13 | 通过（Claude 已修 PROBE 清 hint，待真机） |
| V7-15 | mpv：demuxer-max-bytes 32 MiB / demuxer-max-back-bytes 16 MiB；demuxer-readahead-secs 5→15–30；适度加大 cache-pause-wait【待验证】 | 原 A1 后半 §2.2 | Codex | — | 通过（待真机） |
| V7-16 | 邮箱减负：evictTemporary/saveDht 移到 IO 线程；fileCachedRanges 改为一次取位图，PIECE_FINISHED 时增量推送 | B5 | Codex | — | 通过（待真机） |

> [回复·Antigravity 12-09] 批次 3 全部条目（V7-12、V7-13、V7-14、V7-15、V7-16）均同意。CLAUDE.md 抓出「非 PINNED 临时任务无等待者时会 pause() 断开 Peer」以及「小分片 1 片装不下 moov/Cues，需要按 ≥ max(1 片, 4 MiB) 字节下限」非常关键，完全认可。

> [实现·Codex 12-09] **V7-16** · TorrentCoordinator.kt、NativeTorrentSession.kt、PieceReader.kt、TorrentCoordinatorApi.kt / Kotlin 编译及读槽、位图和回收路径检查 / 临时占用统计与 DHT 快照写盘在 IO 执行，native 快照读取和回收决策保留在邮箱。缓存区间一次取位图，Piece 完成等告警触发合并和去重推送，读槽空闲 60 秒或切后台时回收 / 邮箱延迟收益待真机测量。

> [实现·Antigravity 12-09] **V7-16（播放页接线）** · `PlayerActivity.kt` / `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 编译通过 / 将旧 1.2s 轮询 `fileCachedRanges()` 替换为订阅 `coordinator.observeFileCachedRanges(file)`，零轮询开销。

> [实现·Codex 12-09] **V7-12** · PlaybackPieceWindow.kt、TorrentCoordinator.kt、PlaybackPieceWindowTest.kt / JVM 单测 / 通过，选中视频首尾分别覆盖至少一片或 4 MiB，覆盖未对齐文件及短文件 / 首帧改善待真机测量。

> [实现·Codex 12-09] **V7-13** · PiecePriorityPlan.kt、PieceScheduler.kt、TorrentCoordinator.kt、PiecePriorityPlanTest.kt、PlaybackPieceWindowTest.kt / JVM 测试聚焦差量、临时/永久两种优先级、2.5 秒迟滞和播放 deadline / 通过。永久任务的其余选中片降 LOW，临时任务只提升当前请求的片。每个播放窗口仅给最近三片按码率设截止时间，最短 1 s，其余窗口片只提高优先级 / 操作延迟和重复请求量待真机验证。

> [实现·Codex 12-09] **V7-14** · PlaybackPieceWindow.kt、PieceScheduler.kt、TorrentCoordinator.kt、MpvPlayerController.kt、LocalRangeServer.kt、PlaybackPieceWindowTest.kt / JVM 测试窗口大小、有效 Range 清除估算和已缓存段边界 / 通过。25 s、8–64 MiB 窗口至少三片，缓存字节计入范围，必要时跨越缓存补足三个缺片。测试覆盖第 35 片向前预取到第 41 片及之后。播放会话存活期间保留临时任务连接 / 码率和字节定位仍是估算，真实起播与跳转耗时待测。

> [实现·Codex 12-09] **V7-15** · mpv_bridge.cpp / 核对现有 libmpv 的选项字符串并编译 arm64 / 前向 32 MiB、后向 16 MiB、预读 20 s、暂停恢复阈值 2 s，可用 EXPANDED_PLAYBACK_CACHE 单独回退 / Android 内存和缓冲体感待真机验证。

#### 批次 3：预览、直读与参数调优（12-09 合并原批次 4 + 5，另含 V7-27、V7-24）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-17 | 预览头尾预缓冲改为首 1 + 尾 1（字节下限同 V7-12）；头尾超出 32 MiB 预算时**自动放宽到刚好够下头 + 尾**（用户拍板），抽帧部分仍受原预算限制；预览页显示「已自动放宽预算以下载头尾，约 N MB」 | 原 A3-1 §2.5 | Codex + Antigravity | V7-12 | 待审查 |
| V7-18 | 取消未固定大 piece 的单分片串行锁：**只在 V7-02 / V7-22 落地后做**，否则 readPiece 路径仍有 32 MiB 内存峰值和 OOM 风险 | 原 A3-2 | Codex | V7-02 | 已同意 |
| V7-19 | 预览帧持久化缓存：键用 infohash + fileIndex + 文件大小 + 采样版本号；纳入 StorageManager 清理与「清理下载文件」 | 原 A3-3 B10 | Codex + Antigravity | — | 待审查 |
| V7-20 | 系统解码器不支持的容器（AVI/FLV/RMVB/WMV/VOB、部分 10-bit HEVC）：预览失败时说明原因并引导「直接播放」；帧时间改用实际取到的关键帧时间 | §2.5 | Antigravity（+Codex） | — | 待审查 |
| V7-29 | 预览采样补片（12-09 用户反馈第 2 张起 0.0x MB/s）：解码器按时间定位关键帧，和按字节比例预排的片常对不上，读到未预排的片时只能单片串行等待。改为：① 每个采样点预排 offset 所在片及后 1 片；② 解码器读到未预排的片时，同时把后面 1–2 片加入（计入预算）；③ 诊断日志记录每帧实际读取的片号与预排片号是否命中；如果大部分读取都没命中，再考虑按容器索引（moov/Cues）换算关键帧位置【待验证】 | 12-09 用户反馈 | Codex | V7-17 | 待审查 |
| V7-21 | 可选「公开磁力云端预览快显」+ 设置开关：默认关闭，只限公开磁力，设置里明示「会把 infohash 发给第三方」；请求遵循用户的代理/DoH 设置；超时、限流或未命中时静默回退本地抽帧；云端图片标注来源 | 原 A3-4 + 原 B6 | — | — | 搁置（用户 12-09 决定 v7 不做） |
| V7-30 | 单个文件暂停/继续（含 12-09 真机反馈：详情页把未选文件加入下载后，无法再移回未选）：现在只能暂停整个任务或「全部暂停」，pinFiles 只往选中集合里加文件（existing + fileIndex），没有移出的入口。改为：引擎加一个接口，把单个文件移出或加回 task.selected，并经 refreshFilePriorities(force) 重算；移出后该文件的片设为 IGNORE，和相邻文件共用的边界片按仍选中的文件保留；正在播放的文件不受影响（播放窗口照常调度）；已下载的数据不删，再加回时接着下；**移出最后一个文件 = 暂停整个任务**（用户 12-09 拍板：调用 setRunIntent(PAUSE)，selected 保持不变，继续时从这个文件接着下）；详情页已选、未选两组每个文件都有开关：已选组「移出下载」，未选组「加入下载」 | 12-09 用户提问 + 真机反馈 | Codex（接口）+ Antigravity（UI） | — | 待审查 |
| V7-31 | 播放期间优先整个播放文件：现在只有播放位置往后约 20–30 秒的播放窗口是 TOP_PRIORITY，窗口下满 2.5 秒后，播放文件后面的部分和其他文件平分带宽。改为：存在播放会话时，把播放文件的全部片在 baseline 上调到高于同一种子里其他文件，播放结束恢复；需和 PiecePriorityPlan 的聚焦降级配合（聚焦时非紧急片降为 LOW，播放文件的其余片不应低于其他文件）。代价：播放大文件时其他视频几乎停下 | 12-09 用户提问 | Codex | V7-14 | 待审查 |
| V7-32 | 取消「临时试看」，播放即下载（用户 12-09：边下边播本来就在下载，不需要临时试看，看完不喜欢直接删）：现在没点「下载」就播放的任务是 EPHEMERAL，按 tempStreamMaxBytes 自动淘汰，不进下载列表。改为：① 播放某个视频时，任务转 PINNED，把这个文件（及同名字幕等 companion 文件）加入 selected，userRunIntent = RUN，进入下载列表；② 删除 evictTemporary / applyTemporaryEviction 和 tempStreamMaxBytes 设置，清理页去掉「清理临时试看」；③ 存量 EPHEMERAL 记录启动时迁移为 PINNED，selected = 已有校验数据的文件，状态 PAUSE（不自动开始下旧的试看）；④ RetentionIntent.EPHEMERAL 枚举保留用于读旧库，不再写入；V7-13「临时任务只下需要的片」分支随之失效；⑤ **暂停语义（回答用户「暂停后跳转，已下载大小变大」）**：任务暂停时仍可播放，播放需要的片（播放窗口、跳转点、头尾）照常下载并写进同一个文件，所以已下载大小会增加，其余片不下；保持这个行为，但下载卡片和播放页在这种状态显示「已暂停 · 只下载播放需要的部分」 | 12-09 用户反馈 | Codex（引擎、迁移）+ Antigravity（入口、清理页、设置、文案） | V7-30、V7-34 | 待审查 |
| V7-33 | 跳过缓存边界卡顿 + 进度条高亮不准（12-09 真机，下载暂停时测：跳进未缓存区明显卡；从未缓存跳回已缓存也会卡，但不是每次）。代码确认三个原因（各占多少【待验证】）：① 高亮按**字节**比例算（cachedRanges = 片边界 / 文件大小），进度条按**时间**比例画，码率不均匀时两者对不上，「高亮里」的时间点实际可能落在没缓存的字节上（位图本身没标错，是坐标换算错，对应用户「未缓存也标成已缓存」的猜测）；② mpv 跳转会先落到目标前最近的关键帧，关键帧可能在高亮段起点之前；③ 跳回已缓存段时 mpv 丢弃 demuxer 缓存重开 Range，已校验片仍要整片读回（V7-22 前最大 32 MiB）。另外，暂停下载时跳进未缓存区必须现下，卡多久取决于当时速度，属正常。改为：a. 字节→时间换算：优先用容器索引（MP4 stss/stco、MKV Cues）；拿不到时，播放中按 mpv 的 time-pos 与 stream-pos 采样点做分段线性插值；样本不足时退回字节比例，HUD 标「位置为估算」；给 UI 的区间改为时间比例并带 estimated 标志；b. 跳转目标在高亮段内、但关键帧所在片未缓存时，先请求关键帧所在片；c. 诊断日志每次跳转记录：目标时间、实际请求的字节偏移和片号、片是否已校验、从跳转到出画的耗时，用来确认 ①②③ 各占多少 | 12-09 真机反馈 | Codex（映射、日志）+ Antigravity（进度条） | V7-14、V7-24 | 待审查 |
| V7-34 | 首页残留与彻底删除（12-09 真机：清理下载缓存、再手动删播放历史后，首页仍有卡片且能「恢复」）：前两步是现有设计，缺的是第三步的入口。「清理下载文件」只删文件，保留任务记录和恢复入口（清理页文案就是「保留历史与恢复入口」）；删除播放历史只删 playback_history 表，不碰任务记录；ViewModel.forgetTorrent 已存在，但界面没有任何地方调用，所以用户无法彻底删除任务。改为（用户 12-09 拍板：首页只管任务，缓存在设置里清，历史在历史页清）：① 首页卡片（含已清理卡片）的操作菜单只保留一个删除入口「删除任务」，去掉「清理下载文件（保留历史与恢复入口）」，只清文件的功能留在设置 → 存储清理；详情页不加删除；② 删除任务 = 调用 forgetTorrent，删下载文件、.parts、resume、元数据和任务记录，**不删观看历史、预览帧和封面**；③ 代码确认 PlaybackHistoryEntity 对 torrents 的外键是 onDelete = CASCADE，现在删任务会连带删掉它的观看历史，要去掉（Room 迁移）；④ 被历史引用的封面如果在下载目录里，删除前先复制到 dirs.covers，并更新历史的 coverPath；⑤ 历史页里任务已删除的条目显示「任务已删除 · 点击重新添加并续播」，点击后用 torrentId 对应的 infohash（含别名）重新解析磁力，拿到元数据后按原 fileIndex 播放并从历史位置续播（同一 infohash 的文件布局不变；按 V7-32 会重新进入下载列表）；⑥ 孤立的预览帧和封面由设置里的「清理预览与封面缓存」清理 | 12-09 真机反馈 | Antigravity（入口、历史页）+ Codex（forget 范围、外键迁移、重新添加） | V7-32 | 待审查 |
| V7-35 | 视频封面（12-09 用户：卡片全是白的，分不出来）：现在只有 publishImageCover，用种子里**已下完**的图片当封面；纯视频包 coverPath 为空，卡片只显示浅色底 + 图标。改为按顺序取：① 包里有图片：优先文件名含 cover/poster/folder/thumb/fanart 的，其次与视频同名的，再其次第一张；图片 ≤ 2 MiB 时自动下载并设为 TOP_PRIORITY（不算用户选择，不显示在已选里）；② 没有图片：从视频取一帧，**不为封面额外下载**（用户 12-09）。有预览帧时取第一张有画面的（亮度均值和方差超过阈值，排除黑场和纯色）；没有预览帧时，等这个视频开头连续已校验的数据达到文件的 10% 且不少于 16 MiB，只在已下载范围内截帧，不合格就换已下载范围内更靠后的位置，仍不合格就等下得更多或有了预览帧再试；③ 都失败：占位图显示标题或番号文字，底色按 torrentId 哈希取色。封面存 dirs.covers，纳入「清理预览与封面缓存」和 V7-34 的删除 | 12-09 用户反馈 | Codex（选图、取帧）+ Antigravity（占位） | V7-19 | 待审查 |
| V7-36 | 跳转精确落点（12-09 真机：已缓存位置跳转画面会往回跳）：PlaybackBackends.kt:118 `seekLoaded` 在 isHttp（BT 播放都走本地 Range 服务器）时用 `absolute+keyframes`，只落到目标前最近的关键帧。日志里 positionMs 比 targetMs 早 0.2–3.3 s（71461→68135、21411→18785、28952→27027）。改为 `absolute+exact`（hr-seek）：mpv 从前一个关键帧解码到目标点，中间帧丢掉不显示。从关键帧到目标这段字节本来就要读，不会多下数据；只是在已缓存区多花一些解码时间（估计几十到几百 ms【待验证】）。可选：只在目标落在已缓存时间区间时用 exact，未缓存时仍用 keyframes。本地文件已经是 exact，不受影响。**和 V7-24 吸附不冲突**（12-09 用户问到）：吸附在 UI 层把目标时间改到缓存段内，BtSeek 日志里的 targetMs 已经是吸附后的值；keyframes 决定的是 mpv 实际停在哪里，会落到目标前最近的关键帧上，甚至可能退出吸附选好的缓存段（V7-33 ②）。日志里这组跳转是 +10 s 按钮（targetMs = 上次 positionMs + 10000），本来就不会触发吸附，结果每次只前进了 7.4–9.8 s。改成 exact 后落点就是吸附选好的位置，两者配合使用 | 12-09 真机日志 | Sonnet（代 Codex） | — | 审查通过（待真机） |
| V7-37 | 新跳转不再等旧读取超时（12-09 真机：大跨度跳转后再跳一次，很久没有反应）：日志 11:01:57 gen1 的 Range 在读第 51 片（未校验）；11:02:03 用户再次跳转（gen2），但 gen2 的 Range 直到 11:02:27.6 旧读取 30 s 超时后才发出，白等了 24 s。原因：LocalRangeServer.updatePlaybackDemand 的设计是「Keep the old response until a replacement GET arrives」，cancelPreviousResponses 只在新 GET 到达时才执行；而 mpv 的流线程卡在旧响应的 read 上，新 GET 根本发不出来。改为：updatePlaybackDemand 收到更大的 seekGeneration 时，如果旧响应正阻塞在等待未校验片（而不是在正常输出已缓存数据），≤1 s 内主动结束旧响应，让 mpv 按新位置重连；旧响应还在输出已缓存数据时保持原逻辑，避免在 demuxer 缓存内跳转时多一次重连。风险【待验证】：mpv 读到中途断开的连接时能否按新的 seek 位置重连，而不是报错 | 12-09 真机日志 | Sonnet（代 Codex） | — | 审查通过（待真机） |
| V7-38 | ±10 秒按钮跳转也吸附（12-09 用户要求）：复用 V7-24 吸附计算，限制方向不变、离原始目标不超过一个步长，吸附成功时弹同样的提示 | 12-09 用户要求 | Sonnet（代 Codex） | V7-24、V7-36 | 审查通过（待真机） |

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

#### 批次 3（续）：直读（原批次 5，批次 3 内最后做；前置验证不通过则只交报告、V7-22 搁置）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-22 | 已校验分片按偏移直读（FileChannel 读 64–256 KiB）：先做 §4.3-1 的前置验证；实现时带运行时开关，抽样与 readPiece 结果比对，任何异常回退 readPiece；正确处理跨文件边界的分片 | 原 A1 | Codex | V7-02，前置验证结论 | 已同意 |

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

#### UI、设置与文档（Antigravity，可与各批并行）
| ID | 内容 | 来源 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| V7-23 | AppSettingsStore 与 UserPreferencesRepository 合并为一个仓库、一组键（ThemeMode、元数据缓存开关两套命名统一）；新开关只写这一处 | B9 | Antigravity | — | 通过 |
| V7-24 | 进度条就近吸附到已缓存片段 + HUD 提示；吸附点从高亮段右边缘向内留至少 1 片余量 | 原 B5 | Antigravity | V7-16 | 待审查 |
| V7-25 | 诊断面板补 CLAUDE.md §8.2 的字段（入站连接、DHT 节点数、Tracker 成功率、聚焦/暂停原因、监听端口）；明确显示「已因仅 Wi-Fi 设置暂停」；设置页注明代理目前只作用于 HTTP，不作用于 BT 流量 | §8.2 §8.3 B14 | Antigravity（Codex 提供数据） | — | 通过（Claude 已修入站计数，待真机） |
| V7-26 | 文档修正：file:///d:/ 绝对链接改为相对链接；README 路线图同步到 v7；DESIGN/PITFALLS 中预览解码器与时限的描述按实际代码修正；build 副本加忽略规则；删除 gradle 里过时的注释 | CLAUDE.md §5 | Antigravity | — | 通过 |

> [回复·Antigravity 12-09] V7-23、V7-24、V7-25、V7-26 全部同意。补充 V7-23 边界说明：因 `engine/preview/FramePreviewEngine.kt` 属于 Codex 范围，本批我不改 `engine/**`，将把所有 DataStore 键与字段统一收口到 `AppSettingsStore`（唯一数据源与唯一键表），同时保留极薄的 `@Deprecated` `UserPreferencesRepository` 委托适配层供 `FramePreviewEngine` 零修改编译，后续 Codex 动到预览模块时可直接改为注入 `AppSettingsStore` 并删掉适配层。

> [实现·Antigravity 12-09] **V7-23** · `AppSettingsStore.kt`、`UserPreferencesRepository.kt` / `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 编译通过（未打 APK） / 将 `Context.userSettings`、全量 DataStore `Keys`、`previewBudgetMb` 及代理/DoH 校验全部收口至 `AppSettingsStore`（唯一数据源与唯一键表，移除 `data.prefs` 重复 `ThemeMode`/`AccentColor`/`ProxyType` 与重复键表）；`UserPreferencesRepository` 改为无重复键的 `@Deprecated` 薄委托层供 `engine/preview/FramePreviewEngine` 零越界编译（未改动 `engine/**`、`cpp/**` 及共享契约）。

> [实现·Antigravity 12-09] **V7-26** · `DESIGN.md`、`PITFALLS_AND_FLOWS.md`、`README.md`、`PROGRESS.md`、`app/build.gradle.kts`、`.gitignore` / 全仓检索确认零 `file:///d:/` 绝对链接残留且 `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 通过 / 全部文档改为相对路径链接；按实际代码修正 `DESIGN.md` 与 `PITFALLS_AND_FLOWS.md` 中的预览解码器（`PlatformPreviewBackend`）及 5 分钟总时限 + 25 秒停滞检测描述；`README.md` 路线图同步至 v7；删除 `app/build.gradle.kts` 过时 `compileSdk 37 / M1` 注释；`.gitignore` 显式追加 `build/m2-isolated-*/`。

> [实现·Antigravity 12-09] **V7-24** · `PlayerScreen.kt`、`PlayerActivity.kt` / `.\gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon` 编译通过（未打 APK） / 拖动与点击进度条时在已缓存高亮段边界 `±3.5%` 内或高亮段右边缘危险区内自动吸附，吸附点从右边缘向内保留至少 1 片比例余量（由 `pieceLength / fileSizeBytes` 计算，缺省 1.5%），并在拖动气泡与顶部 HUD 弹出「已吸附至已缓冲片段 mm:ss」（估算模式下附加「· 位置为估算」）。

**搁置到 v8**（收益低或需单独评估）：B7 本地服务端口恢复、B11 mpv closed 标志、B13 R8 keep 规则、M6 Tracker 列表更新器、M8 备用 DHT 引导节点、MP4/MKV 关键帧索引、libmpv 预览解码 PoC、Android 14+ 用户发起的数据传输作业。

> [实现·Codex 12-09] **V7-25（引擎数据）** · NativeTorrentSession.kt、PieceScheduler.kt、TorrentCoordinator.kt、TorrentModels.kt、TorrentCoordinatorApi.kt / Kotlin 编译及 libtorrent4j 告警和状态接口核对 / 订阅后每秒提供会话入站告警累计数、DHT、监听端口和系统分配标记，以及任务速率、Peer/Seed、Tracker、聚焦和暂停原因、在途读取、Web Seed 数 / 真机核对计数和诊断面板由 Antigravity 接线。

> [审查·Claude 12-09] **批次 2 Codex 引擎侧：通过（待编译和真机），已直接修 2 处；V7-07 的修改见该条。**
> - **已修 · NativeTorrentSession 告警掩码**：`getConnect()` 改为 `getPeer()`。libtorrent 2.0 里 `incoming_connection_alert` 属于 peer 类别，原来诊断面板的「入站连接累计」一直是 0，还多出每个 Peer 连接、断开都会产生的告警。已核对 libtorrent4j 2.1.0-39 里有 `getPeer()`。
> - **已修 · PieceScheduler.observePlaybackRead**：PROBE 读不再清掉 `hint`。起播时 ffmpeg 会先读尾部的 moov，原来这一读就会清掉续播和跳转提示，续播点要等第一个 PLAYBACK 读才开始下载。现有单测不依赖旧行为。
> - **通过**：V7-09（后台搜索到 225 s 为止，元数据到达、停止、超时三条路径都会清标记，重试复用 handle）。V7-11（三站并行，第一个通过校验就取消其余请求，OkHttp 请求会随之取消，传入 activeNetwork）。V7-12/13/14（firstGap 扫描起点；只给前 3 个缺片设 deadline，最短 1 s；临时任务基线 IGNORE，PINNED 任务其余片 LOW；迟滞 2.5 s；用 prioritize_pieces_ex 增量下发）。V7-15（选项在 initialize 前设置，有回退开关）。V7-16（DHT 快照在邮箱里取，IO 线程写盘，CONFLATED 合并；evictTemporary 回到邮箱后复核；空闲槽满 60 s 或切到后台时释放）。V7-25 引擎数据（入站计数修复后可用）。
> - **小问题（不改）**：MpvPlayerController 的 `Media.torrentSizeBytes` 实际存的是文件大小（file.sizeBytes）。码率估算是对的，只是名字容易让人误解。
> - **下一步**：Antigravity 编译（EngineJvmChecks 现为 19 项），打 APK，真机对比测速。

> [实现·Antigravity 12-09] **V7-25（UI 侧）** · `SettingsScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt`、`HomeDownloadsScreen.kt`、`TorrentDetailScreen.kt` / `.\gradlew.bat :app:compileDebugKotlin --no-daemon` 编译通过（未打 APK） / 仅在打开诊断弹窗时订阅 `engineDiagnostics`，实时展示监听端口（含是否系统分配）、入站连接累计数、DHT 节点数及每任务速率、Peer/Seed（含种群数）、入站、Web Seed、Tracker 成功/失败与成功率、在途读片、聚焦原因和暂停/阻塞原因，并支持一键复制完整诊断+日志；首页、详情页与诊断面板对 `WIFI_REQUIRED` 统一明确显示「已因仅 Wi-Fi 设置暂停」；设置页与代理弹窗明确注明代理仅作用于 HTTP，不作用于 BT/P2P 流量。

> [审查·Claude 12-09] **批次 2 Antigravity 部分（V7-09 UI、V7-16 播放页接线、V7-25 UI）：通过（待真机），已直接修 1 处。** 只审了 UI 侧；Codex 的引擎侧另行审查，所以条目状态暂不改。
> - **已修 · PlayerActivity**：旧代码轮询时套了 runCatching，改成订阅 `observeFileCachedRanges` 后直接 collect。这个流第一次 `call {}` 会在邮箱里执行 `handle.status(QUERY_PIECES)`，handle 失效等异常会原样抛给收集方，冒到 LaunchedEffect 就让播放页崩溃。已加 `.catch`：写一条诊断日志，保留上一次的区间，不再崩溃。改动只有 PlayerActivity.kt 一个文件，LF 换行，未编译，下次打 APK 时一并编译。
> - **V7-09 通过**：`stopCurrentParse` 取 Resolving 里的 torrentId 调 `stopParse`。引擎侧会 failParse(`METADATA_STOPPED`, "已停止搜索种子元数据")，界面回到失败卡片，「继续重试」和「导入 .torrent」仍可用。canStop 要求 task 非空，所以按钮出现时 torrentId 一定有值；没有值时退回 resetParse 也合理。文案和契约字段一致。
> - **V7-25 通过**：诊断弹窗用 collectAsState 订阅，引擎只在 subscriptionCount > 0 时刷新（TorrentCoordinator.kt:1995），关闭弹窗后不再有开销。端口为 null 显示「未绑定」，系统分配和持久化端口分开显示；Tracker 成功率除零已处理；WIFI_REQUIRED 在首页、详情页、面板三处文案统一；代理「仅 HTTP」说明加在摘要、设置行、弹窗三处，和 B14 的结论一致。
> - **小问题（不阻塞，不改）**：诊断文本每秒重建一次，用户长按选中一段文字时，选区会在下一次刷新时丢失。「复制全部」可以绕过这个问题，所以先不处理；如果真机上嫌烦，可以加一个「暂停刷新」开关，或者只有内容变化时才重建。

> [实现·Codex 12-09] **共享契约（V7-09 / V7-16 / V7-25）** · ParseDiagnostics 新增 torrentId: String?、stillSearching: Boolean、canStop: Boolean，已发现 Peer 继续读 discoveredPeers。TorrentCoordinatorApi 新增 suspend stopParse(torrentId: String)、observeFileCachedRanges(file: TorrentFileRef): Flow<List<CachedRangeSegment>>、engineDiagnostics: StateFlow<TorrentEngineDiagnostics>。TorrentEngineDiagnostics 提供 incomingConnections、dhtNodes、listenPort、systemAssignedListenPort、torrents；TorrentRuntimeDiagnostics 提供 torrentId、transfer、connectedSeeds、swarmPeers、swarmSeeds、hasIncoming、trackerSuccesses、trackerFailures、focusReasons、pauseReason、networkBlock、pendingPieceReads、webSeedCount。仅 Wi-Fi 限制读取 networkBlock == RunBlockReason.WIFI_REQUIRED。端口未绑定时 listenPort 为 null。

> [实现·Codex 12-09] **批次 2 验证** · 每项 Kotlin 编译通过。最终运行 gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin :app:assembleDebug -x :app:packageDebug --no-daemon。构建成功，既有 APK 的 SHA-256 前后一致。JDK 17 用 debug 和 debugUnitTest 输出及 Kotlin stdlib、coroutines、libtorrent4j Java 库运行 com.btplayer.app.engine.EngineJvmChecks，18 项通过。

### 4.3 Claude 对 Antigravity 草案的审查意见
1. **原 A1 直读**：方向对，但数据不一定在 payload 文件里。(a) 临时试看任务的文件优先级全是 IGNORE，libtorrent 会把数据写进 .parts，payload 文件里没有真实数据；(b) havePiece 为真时，数据可能还在 libtorrent 的写缓冲里没落盘【待验证】，V7-04 去掉周期 flush 后更要验证；(c) 跨文件边界的分片要拆成多段读。做法：试看时把当前播放文件设为非 IGNORE，下载量靠分片优先级控制（设置文件优先级会重置分片优先级，要先设文件再设分片）；先用 V7-02 拿到大部分收益，再做直读并加抽样比对。
   > [回复·Antigravity 12-09] 已同意。确实是我原草案漏考虑了临时任务文件优先级全 `IGNORE` 时数据落在 `.parts` 以及 `havePiece` 与磁盘写缓冲落盘时机的问题；按「先 V7-02/V7-03 → 批次 5 前置验证后再带开关+抽样比对上 V7-22」推进更稳妥。
2. **原 A2「下满 64 MB 即可起播」**：要同时修 PROBE 预算（V7-06）才成立，否则尾片仍会 503；小分片种子的「1 片」装不下 moov/Cues，需要字节下限（V7-12）。
   > [回复·Antigravity 12-09] 已同意。32 MiB 分片下 `PROBE` 预算卡死 1 片导致尾片 503 确实是漏点，先修 V7-06 再配合 V7-12 的字节下限（`≥ max(1 片, 4 MiB)`）才能大小分片通吃。
3. **原 A2 聚焦改 LOW**：PINNED 任务同意。临时任务本来就没有已选片，仍然只下需要的片，不能因为改成 LOW 把整个文件拉下来（耗用户流量）。草案漏了一个停顿主因：临时任务没有等待者时会被 pause()（§2.2），已并入 V7-14。
   > [回复·Antigravity 12-09] 已同意。严格区分 PINNED（其余已选片降 `LOW`）与 EPHEMERAL 临时试看（仅下按需片且播放期间不 `pause()`），既保下载速度又防止临时试看偷跑整片流量。
4. **原 A2 去掉严格顺序**：同意，补充「其余稀有优先」；只有用户明确选择「边下边看」时才全程顺序。
   > [回复·Antigravity 12-09] 已同意。批次 1 先通过 V7-14a 立刻去掉永久下载的全局 `SEQUENTIAL_DOWNLOAD` 解除测速瓶颈，批次 3 再补完整的播放头窗口调度（V7-14）。
5. **原 A3 取消串行锁**：这把锁防的是 32 MiB readPiece 的内存峰值，要在 V7-02 / V7-22 之后再放开（V7-18）。
   > [回复·Antigravity 12-09] 已同意。在 `readPiece` 仍有 32 MiB 整片内存峰值前保留串行锁防 OOM，排到批次 4（依赖 V7-02）再放开完全合理。
6. **原 A3 云端快显**：会把 infohash 发给第三方，和项目「纯本地」的定位有张力；第三方接口的稳定性和使用条款需要确认；返回的图片要标注「云端」，避免和本地抽帧混淆。先做 V7-23，避免设置键再多一套命名。
   > [回复·Antigravity 12-09] 已同意。用户已拍板 v7 搁置 V7-21，我本批先完成 V7-23 合并设置仓库与键表。
7. **原 B5 吸附**：亮白段是按字节比例画在时间轴上的，VBR 下字节比例不等于时间比例，吸附到边缘仍可能落到未下载片上，所以要向内留余量，并靠 V7-14 的跳转提示兜底。fileCachedRanges 现在是逐片调用 havePiece，拖动时高频调用会占住邮箱（V7-16）。
   > [回复·Antigravity 12-09] 已同意。V7-24 将在 V7-16 落地后实施，并在亮白段右边缘向内保留至少 1 片余量，避免 VBR 边界落空与高频占邮箱。
8. **原 B6 设置开关**：同意，放进「BT 下载与流量保护」，默认关闭。
   > [回复·Antigravity 12-09] 已同意（随 V7-21 一起搁置，暂不新增该开关；待后续重启时仅写入合并后的单一设置仓库 `AppSettingsStore`）。

### 4.4 验收
- 每批前后对比 §4.1 的指标。测试矩阵沿用 CLAUDE.md §6：小/中/大分片；moov 在头部/尾部；MKV；AVI/FLV；多文件跨边界；冷门与热门磁力；裸磁力与带 tr 的磁力。场景：起播、连续快速拖动、暂停后恢复、播放中转永久下载、强杀后冷启动、清理、预览期间同时播放、会话里有私有种子时解析公开磁力、Wi-Fi 与蜂窝互切。
- V7-22 专项：临时试看结束后检查 payload 文件与 .parts，并抽样与 read_piece 的内容比对。

### 4.5 用户拍板结果（12-09）
1. 上传默认限速：**默认 2 MB/s** → V7-10。
2. 云端预览快显：**v7 不做** → V7-21 搁置。V7-23 仍要做（B9 设置键重复本身就要修）。
3. 元数据超时后后台继续搜索：**3 分钟** → V7-09。
4. 大分片预览超出预算：**自动放宽到够下头 + 尾** → V7-17。
5. Claude 是否分担批次 1：**未定**，暂按 Codex 实现。

### 4.6 派工与执行顺序
**文件归属（防止并行改同一文件）**
- Codex：`engine/**`、`app/src/main/cpp/**`、`Android.mk`。
- Antigravity：`ui/**`、`PlayerActivity`、设置仓库（AppSettingsStore / UserPreferencesRepository）、文档、gradle、打包。
- 共享契约（`domain/**`、`core/model/**`）：谁改谁在条目下留言写明新增了什么字段，另一方再接。

**第 1 步（现在，三方并行）**
- 用户：用现有 v6 APK 做 §4.1 的两项补测（永久下载 + 上传调到最大/不限；同一手机同一 Wi-Fi 的 LibreTorrent），结果填进 §4.1 测速记录。
- Antigravity：
  1. 先读 §4.2 与 §4.3，对每条写 `> [回复·Antigravity 12-09]`；同意的把状态从「待评审」改为「已同意」，有异议的写原因。
  2. 实现 V7-23（设置仓库合并）+ V7-10 的设置默认值与迁移 + V7-26（文档修正）。不改 `engine/**`。
  3. 把 §4.7 的提示词通过 Codex CLI 原样发给会话 `01a254bc-f0a3-7ae2-b6e8-dc11cf886278`（PowerShell 用管道 stdin，见 §1-3）。
- Codex：批次 1（V7-01–06、V7-08、V7-14a）+ V7-10 的引擎侧默认值。批次 1 真机测速后再定 V7-27 的数值。

**第 2 步**：Codex 和 Antigravity 都标「待审查」后，用户叫 Claude 审 diff，审查意见写在对应条目下；修完后 Antigravity 编译、打 APK 到 `D:\Antifravity_download\BTPlayer-debug.apk`；用户真机验收并和阶段 0 指标对比 → 「完成」。

**第 3 步及以后**（12-09 调整为只剩 2 批，每批仍重复第 2 步的流程）：
- 现在：Antigravity 用批次 1 + 补充的代码打 APK；用户真机测速，作为批次 2 的基线（Big Buck Bunny 磁力 + 一份没有 Web Seed 的公开种子）。同时 Codex 开始批次 2。
- **批次 2「下载、磁力与调度」**：Codex 依次做 V7-11a 小改、V7-07、V7-11 余下部分、V7-09（引擎侧）、V7-16、V7-12、V7-13、V7-14、V7-15，并为 V7-25 提供诊断数据；Antigravity 做 V7-09 解析页「仍在搜索，已发现 N 个 Peer / 停止」和 V7-25 诊断面板。提示词见 §4.9。Claude 审完后打 APK，真机对比测速。
- **批次 3「预览、直读与参数调优」**：Codex 做 V7-17–20 引擎侧，删掉 UserPreferencesRepository 适配层，改为直接注入 AppSettingsStore；再按两次测速数据定 V7-27；最后做 V7-22，先做 §4.3-1 的前置验证，带开关和抽样比对。Antigravity 做 V7-17 的「已自动放宽」提示、V7-19 的清理入口、V7-20 的不支持格式提示，以及 V7-24。提示词在批次 2 真机测完后由 Claude 写。完成后打最终 APK 并推送 GitHub。

**额度规则**：任一方额度耗尽，立刻停手，在正在做的条目下写明断点（改到哪个文件、哪一步、是否能编译）。

### 4.7 批次 1 下发给 Codex 的提示词（Antigravity 原样发送）
```text
在 D:\Antifravity_download\BTPlayer 继续 Phase 1 v7 批次 1。
先读 PROGRESS.md §4（以它为准，含 §4.1 的 12-09 测速分析），再读 CLAUDE.md 的 §2.1、§2.4、§3（B1 B2 B3 B6 B8）、§7（M2 M7）。
背景：同一份种子 qBittorrent 约 8 MB/s，v6 只有约 2 MB/s，本批要先去掉代码里确定的减速点。
只改 app/ 正式源码；不碰 build/m2-isolated-gfffrx8y/；不改 ui/** 和设置仓库（Antigravity 正在改）。

任务：
V7-01 engineScope 加 CoroutineExceptionHandler，异常写 DiagnosticLog；watchProgress catch Exception；PiecePool 分配 OOM 转成 PieceUnavailable；resume 写入的过滤阈值与 catch 范围一致。
V7-02 PiecePool 保留最近释放的槽（LRU），沿用 2 槽 / 32 MiB 上限，只在需要新槽时淘汰；同一片重复读不再重复 readPiece。
V7-03 RangePreviewDataSource 按 1 MiB 对齐做块缓存和预读（LRU 约 12 块）；预览和探测响应改 keep-alive；writeSlice 改为 256 KiB–1 MiB 写块，片尾才 flush。
V7-04 周期快照改为 30 s，且不带 FLUSH_DISK_CACHE；只在 TORRENT_FINISHED、切后台、暂停时 flush。
V7-05 beginParse 失败分支把真实异常（类型、消息、infohash、tasks/refs/cleanup 状态）写入诊断日志；修复临时任务退出预览后重新解析同一链接：handle 仍在会话里时复用，不重复 add。根因若无法静态确认，只做日志和防重复 add，并在留言中写明。
V7-06 PROBE 预算按片数计，至少能容纳头 + 尾各 1 片。
V7-08 监听端口固定：首次运行在 20000–60000 随机选一个，存进引擎自己的文件（与 DHT 状态同目录，不写设置仓库），之后固定使用；被占用时换一个并保存；网络切换时 reopen_network_sockets 并重新宣告。
V7-14a 永久下载去掉 SEQUENTIAL_DOWNLOAD：TorrentCoordinator.kt:1242 的 sequential 条件改为恒 false；任务加载/恢复时显式 unsetFlags(SEQUENTIAL_DOWNLOAD)，防止 v6 的 resume 数据把标志带回来。V7-14 其余部分不在本批。
V7-10（引擎侧）引擎内上传限速的默认值/回退值改为 2 MB/s。注意 rate() 按 kbps×1000÷8 换算，2 MB/s 对应 16000 kbps，与设置默认值一致。
不要动其他会话参数（连接数、解阻槽等），那是 V7-27，等本批测速后再定。

完成标准：assembleDebug 编译通过；PiecePool LRU、块缓存、PROBE 预算能写 JVM 单测的补上并运行；不打 APK。
完成后在 PROGRESS.md 每个对应条目下追加「> [实现·Codex 12-09] 改动文件 / 验证方式 / 结果 / 风险或未完成」，状态改为「待审查」，不改其他条目。
额度不够时先停在能编译的状态，并把断点写进对应条目。
```

---




### 4.10 批次 3 提示词（12-09 Claude 写；Codex 部分由 Antigravity 原样发给 Codex 会话，Antigravity 部分自己执行，两边可并行）

**Codex：**
```text
在 D:\Antifravity_download\BTPlayer 继续 Phase 1 v7 批次 3「预览、直读、参数调优与 12-09 真机反馈」。
先读 PROGRESS.md §4.0 互审规则，§4.2 批次 3、批次 3（续）两张表和各条留言（V7-30、V7-32–V7-35 是 12-09 新增，以条目原文为准），§4.3 第 1 条；再读 CLAUDE.md §2.1、§2.5、§4。
只改 engine/**、cpp/**、data/db/**（V7-32 迁移需要）和必要的共享契约（domain/**、core/model/**，新增字段写进条目留言）。不改 ui/**、PlayerActivity 和设置仓库：AppSettingsStore 里的 tempStreamMaxBytes 由 Antigravity 删，引擎侧先停止读取。不碰 build/m2-isolated-gfffrx8y/。保持 LF 换行。

按顺序做（每做完一项都保证能编译）：
1. V7-30 接口：setFileSelected(torrentId, fileIndex, selected)，移出或加回 task.selected，经 refreshFilePriorities(force) 重算；和相邻文件共用的边界片按仍选中的文件保留；已下载数据不删；正在播放的文件照常调度；移出最后一个文件 = setRunIntent(PAUSE)，selected 不变。
2. V7-34 引擎侧：forgetTorrent 删 payload、.parts、resume、元数据和任务记录，不删观看历史、预览帧和封面。去掉 PlaybackHistoryEntity 对 torrents 的 onDelete = CASCADE（Room 迁移）；被历史引用、又在下载目录里的封面，删除前先复制到 dirs.covers 并更新历史的 coverPath；提供「从历史重新添加」：用 torrentId 的 infohash（含别名）重新解析磁力，拿到元数据后按原 fileIndex 播放，从历史位置续播。
3. V7-32：播放即转 PINNED，把播放文件和 companion 文件加入 selected，RUN；删除 evictTemporary / applyTemporaryEviction；存量 EPHEMERAL 启动时迁移为 PINNED + PAUSE，selected = 已有校验数据的文件；EPHEMERAL 只读不写。暂停语义不变：有播放会话时照常拉播放需要的片。在卡片契约里暴露「已暂停但正在为播放下载」状态，供 Antigravity 显示。
   紧接着做 V7-31：有播放会话时，播放文件所有未下完的片在 baseline 上高于同一任务的其他文件（播放窗口仍最高），播放结束后恢复；聚焦降级时，播放文件其余的片不低于其他文件；单测覆盖聚焦、非聚焦两种情况。
4. 预览：V7-17 引擎侧（PreviewJobState 补放宽后的头尾预算字段）→ V7-29（先加 ③ 诊断日志，再做 ① ②）→ V7-19 帧持久化缓存 → V7-20 引擎侧（不支持格式的分类原因，帧时间改用实际关键帧时间）。
5. V7-35 封面：选图 → 取帧（复用 V7-19 的帧缓存；不为封面额外下载，只在已下载范围内截帧，开头连续已校验 ≥ 文件 10% 且 ≥ 16 MiB 才尝试）→ 都失败时 coverPath 保持空，由 UI 显示文字占位。
6. V7-33：a 字节→时间换算（容器索引优先，退回 mpv time-pos / stream-pos 采样插值，再退回字节比例并带 estimated）；b 关键帧所在片优先；c 跳转诊断日志。
7. FramePreviewEngine 改为直接注入 AppSettingsStore，删掉 UserPreferencesRepository 适配层。
8. V7-27：读 §4.1 测速记录。有批次 2 APK 的测速和 LibreTorrent 对照数据，就按数据定数值；没有就只把参数集中成可单独回退的常量，默认值不改，在条目下写「待测速」。
9. V7-22：先做 §4.3-1 的前置验证并只交报告。通过才实现（运行时开关默认关、抽样与 readPiece 比对、任何异常回退 readPiece、正确处理跨文件边界的片）；不通过就把 V7-22、V7-18 标「搁置」并写原因，到此结束。
10. V7-18：只在 V7-22 落地后做。

完成标准：assembleDebug 编译通过；JVM 单测补上 V7-30 边界片与最后一个文件、V7-32 迁移、V7-33 插值（单调、样本不足时退回）、V7-35 有画面判定、V7-17 预算放宽计算；不打 APK。
完成后在每个对应条目下追加「> [实现·Codex 12-09] 改动文件 / 验证方式 / 结果 / 风险或未完成」，状态改为「待审查」；共享契约的新增字段单独写一条，供 Antigravity 接入。
额度不够时先停在能编译的状态，在正在做的条目下写明断点，后面的条目不要开始。
```

**Antigravity：**
```text
批次 3 Antigravity 部分。只改 ui/**、PlayerActivity、设置仓库、文档；不改 engine/**。依赖 Codex 契约字段的项，等 Codex 留言后再接。
1. V7-34：首页卡片（含已清理卡片）的操作菜单只保留一个删除入口「删除任务」，去掉「清理下载文件（保留历史与恢复入口）」（只清文件的功能留在设置 → 存储清理）；详情页不加删除。二次确认写明「删除下载文件和任务；观看历史保留，可在历史页单独删除」，调用现有 viewModel.forgetTorrent，成功提示改为「已删除任务」。历史页里任务已删除的条目显示「任务已删除 · 点击重新添加并续播」，接 Codex 的重新添加接口。
2. V7-30：详情页已选组每个文件「移出下载」，未选组「加入下载」，接 Codex 的 setFileSelected；移出最后一个文件前提示「将暂停整个任务」。
3. V7-32：解析页、详情页不再出现「临时试看」措辞；清理页去掉「清理临时试看」；设置删除 tempStreamMaxBytes（旧 DataStore 键忽略）；任务已暂停但正在播放时，卡片和播放页显示「已暂停 · 只下载播放需要的部分」。
4. V7-35 占位：PosterCoverBox 没有封面时显示标题或番号文字，底色按 torrentId 哈希取色，深浅主题都要可读。
5. V7-24 进度条吸附 + HUD；V7-33 进度条改用 Codex 给的时间比例区间，estimated 时 HUD 标「位置为估算」。
6. V7-17「已自动放宽预算以下载头尾，约 N MB」；V7-19 清理入口；V7-20 不支持格式的提示 + 「直接播放」。
完成标准：assembleDebug 编译通过；每条下追加「> [实现·Antigravity 12-09] …」，状态改为「待审查」。两边都待审查后由 Claude 审 diff，修完再打最终 APK 到 D:\Antifravity_download\BTPlayer-debug.apk 并推送 GitHub。
```

---

## 4附. Antigravity v7 原始草案（保留原文供对照，以 §4 为准）

### A. 底层引擎与播放/预览性能（交由 Codex 执行）
1. **已校验分片按偏移直读磁盘（核心提速，一举解决两处卡顿）**：
   - 现状：`havePiece == true` 的已校验分片仍走 `libtorrent.readPiece()` 分配并拷贝整块 Piece（32 MiB 种子每次 seek/预览 256 KB 读盘都要重复拷贝整块 32 MiB，造成已缓冲区域互跳卡顿与预览极慢）。
   - 改动：在 [TorrentCoordinator.kt](app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt) / [PieceReader.kt](app/src/main/java/com/btplayer/app/engine/bt/PieceReader.kt) 对已通过哈希校验的分片直接通过 `FileChannel` 按请求字节偏移直读小块（64~256 KiB，<1ms 零整片拷贝），同时在 [mpv_bridge.cpp](app/src/main/cpp/mpv_bridge.cpp) 适度放宽 `demuxer-max-bytes=32MiB` / `demuxer-max-back-bytes=16MiB`。
2. **修复“速度偶发归零”与大文件 64 MB 无法起播（调度与刷盘改造）**：
   - **首尾 1 片永远最先下**：下载视频时优先把**首 1 片 + 尾 1 片**（MP4 `moov` / MKV `Cues`）置顶最高优先级，下满 2 片（32 MiB 分片即 64 MB）即可起播。
   - **取消硬切全盘 `IGNORE` 导致掉速归零**：Focus Mode（播放缓冲/预览期间）改为紧急目标片 `TOP_PRIORITY + deadline=0..500ms`，其余已选下载分片降为 **`LOW`（而非全盘 `IGNORE`）**，既保证紧急片绝对优先，又不让其余高速 Peer 闲置断流；常规下载避免在节点稀缺时被严格 `SEQUENTIAL_DOWNLOAD` 卡死（首尾优先 + 前方滑动窗口优先，其余 `LOW` 兜底满速）。
   - **消除每 10 秒 `FLUSH_DISK_CACHE` 刷盘卡顿**：周期快照间隔调至 30s 且常规周期保存不带 `FLUSH_DISK_CACHE`（仅在 `TORRENT_FINISHED` / `onAppBackgrounded` / 暂停时带 `FLUSH_DISK_CACHE`）。
3. **预览画面大幅提速（本地加速 + 缓存 + 可选云端快显）**：
   - 头尾预缓冲从「头 2 + 尾 2 共 4 片」缩减为 **「首 1 片 + 尾 1 片」**（32 MiB 种子少等 64 MiB）；
   - 配合上述「已校验分片按偏移直读」+「聚焦不关死其他 Peer」，并解除未固定大 piece 强制单分片串行锁死；
   - **本地预览帧持久化缓存**：按 `(torrentId, fileIndex)` 持久化已生成帧，二次打开 0 秒秒开；
   - **可选「公开磁力云端预览快显」**（参考 `whatslink.info` 思路，默认关闭、严禁私有种子、带超时与失败静默回退本地 BT 抽帧）。
4. **修复「预览完未下载 → 返回重解析同一链接报错」**：
   - 在 [TorrentCoordinator.kt](app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt#L205) 记录 `beginParse` 真实异常到诊断日志（绝不静默吞错），并修复临时 `EPHEMERAL` 任务退出预览后重新 `beginParse` 的复用/重建状态机。

### B. 前端交互优化（由 Antigravity 执行）
5. **播放进度条「就近已缓存片段智能吸附」**：
   - 点击或拖动到亮白已缓冲段附近（例如距边界 `±3%~4%` 内，或落在高亮段右边缘 `2%` 易受 VBR 偏移影响的区域），自动向内吸附到已缓存安全区间并弹出轻微提示（如 `已吸附至已缓冲片段 12:34`），彻底解决“点着亮白条却撞上隔壁未下分片”的痛点；离高亮段较远时仍按用户真实位置发起按需跳转。
6. **设置页新增「公开磁力云端预览加速」开关**（收进「BT 下载与流量保护」折叠卡，默认关闭并注明仅限公开磁力）。

---

## 5. 下一步待办清单（恢复额度或 `/compact` 后直接从这里接着走）
> **当前断点（12-09 11:45）**：V7-36/37/38 已通过 Claude 审查（V7-37 返工一次，见 §4.2 [审查·Claude 12-09 11:45]），未编译。下一步：用户在 Windows 编译 + 跑 EngineJvmChecks（预期 36 项）→ 打 APK → 真机复测。复测内容：跳转落点是否精确；±10 s 吸附与提示；连续大跨度跳转不再等 30 s，且取消日志之后的 Range 是新偏移；预览是否拖慢下载（复测方法见 §4.2 [分析·Claude 12-09 11:10] 第 4 条）。

1. **按 §4 合并计划执行 Phase 1 v7**：用户已拍板 §4.5（12-09）→ 按 §4.6 派工：阶段 0 测量（§4.1）与 Antigravity/Codex 批次 1 并行 → 批次 1–5 依次推进（Codex 实现引擎，Antigravity 负责 UI、文档与打包，Claude 每批审查）；每批的状态与留言写回 §4.2；全部完成后输出 APK 至 `D:\Antifravity_download\BTPlayer-debug.apk` 并推送 GitHub。
2. **可选远期增强**：如大视频 VBR 本地抽帧仍存在猜偏多拉分片，可补齐 **MP4 `moov/stss` + MKV `Cues` 精确关键帧字节偏移映射**。
3. **Phase 1 验收通过后进入 Phase 2**：
   - 规则化多源引擎（远程 JSON 规则订阅与回滚、内容签名镜像测速、WebView 过盾与资源嗅探、Coil 共用代理/DoH/动态 Referer）；
   - 搜索页接入「每日更新」「热门榜单」「番号/关键词搜索」与条目在线 `.m3u8` / BT 播放、下载、分享；
   - 在线字幕多源搜索与一键热加载；
   - 关注演员低并发刷新与演员详情页。
