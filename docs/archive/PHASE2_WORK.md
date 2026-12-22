# BT Player — Phase 2 未结项与交接

## P2-32

**已由 Gemini 单批完成六项编码、回归单测与 APK 打包，待真机覆盖安装与对照验收。** 详见[下载调度与智能预览](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。Room 保持 schema 4（`btplayer-v4.db`），未改动持久化数据库结构与用户数据。

### 共享契约 · P2-32
- `core/model/PreviewModels.kt`：新增 `PreviewSlotStatus`、`PreviewSlotState`、`PreviewSlotTelemetry`；`PreviewJobState` 新增带默认值的 `slotStates`、`slotTelemetry`。
- `core/model/TorrentModels.kt`：新增 `PieceTrackRole`、`TargetPieceDiagnostics`、`DownloadCounters`；`PieceWaitReport` 新增默认值 `role`；`DownloadDiagnostics` 新增默认值 `targetPieces`、`newlyVerifiedTargetBytesPerSec`、`playableDeltaMsPerSec`、`counters`、`backgroundThrottleActive`、`backgroundThrottleLimitBps`；`downloadReport()` 保持原有字段并补充目标分片队列（含可用节点数或「未知」、绝不伪造）与计数。
- `domain/PlaybackAndPreview.kt`：新增 `PlaybackWaitingReason`；`PlaybackState` 新增默认值 `continuousPlayableMs`、`continuousPlayableEstimated`、`decodedBufferMs`、`requiredBytesPerSecond`、`waitingReason`（磁盘连续可读与 mpv 已解码缓冲严格分列，不相加）。
- `data/settings/AppSettingsStore.kt`：新增独立开关 `enablePlaybackBandwidthCoordination: Boolean = true`（设置页「BT 下载与流量保护 → 播放时自动协调后台任务带宽」可一键切换，用于真机仅双窗口 vs 双窗口+带宽协调 A/B 对照）。

### 已完成改动清单（六项全量）
1. **P0 · 用真实关键帧规划下载**
   - `engine/player/ContainerSeekIndex.kt`：保留 `load` 与 `locate`，新增 `loadMedia` / `ContainerMediaIndex` / `ContainerTrackIndex`（紧凑原始数组存储视频同步帧与音视频 chunk 分段，无逐样本对象）；MP4 支持 `mvhd/mdhd` 双时间基、`stts/ctts/stss/stsc/stco/co64/stsz`，支持 0 条、单条正常 `elst` 及「前置空编辑 + 正常编辑」两条 `elst`（覆盖样本 A 的 42 ms 空编辑）；复杂编辑/未知速率/损坏表显式回退 `null`；MKV/WebM Cues 簇定位标 `exact=false / isClusterOnly=true` 保守估算。
   - `engine/bt/TorrentCoordinator.kt`：新增 `verifiedBytesForRef`、`loadOrCachedMediaIndex`（后台 IO 解析、按 `(torrentId, fileIndex, storageGeneration, fileSize, indexVersion)` 复用并在清理/重下/校片失败时失效）、`planPreviewSlots` 与扩展 `previewBufferState`；`PieceScheduler.planPreviewSlots` 滚动维护最多 3 个缺图目标并让真实缺片优先于推测邻片。
2. **P0 · 预览按就绪顺序出图**
   - `engine/preview/PreviewSampling.kt`：保留旧 `takePreviewSamples` 兼容，新增 `planPreviewSlots` 与 `runPreviewSlotScheduler` 独立槽状态机（`PENDING_PIECES -> READY -> DECODING -> SUCCEEDED / RETRYABLE / TERMINAL`），已就绪槽跳过阻塞槽先出图，缺片让行后合并真实缺片并设独立退避与重试上限（其他槽有进度不续期卡死槽）。
   - `engine/preview/FramePreviewEngine.kt`：单解码器串行抽帧，每槽 4 秒短读预算（透传 `X-Bt-Preview-Wait-Ms` 让 `LocalRangeServer` 与 `PieceReader` 同步按时释放等待），`RangePreviewDataSource` 遇到 503 wait/短超时立即取消在途 OkHttp Call 并让行下一就绪槽、`finally` 恢复任务期限；有界重建失效解码器（≤ 2 次）；单槽失败不关票据；每写完一张 JPEG 立即更新状态（带旧任务防覆盖校验）并串行原子写 `partial` 清单。
   - `ui/preview/PreviewFramesScreen.kt`：新增 `mapPreviewFramesToSlots` 按 `sampleIndex` 固定十格（旧无索引清单顺序填空），逐格展示等待分片/抽取中/待抽取/重试/未出图状态，并通过 `AsyncImage` 回调统计真实 UI 显示成功/失败数。
3. **P0 · 音频和视频分别预读**
   - `engine/bt/PlaybackPieceWindow.kt` & `engine/bt/PieceScheduler.kt`：新增 `DualTrackPlan` / `buildDualTrackPlan` 与 `updatePlaybackPlan`，按时间分别维护视频（含前置关键帧）和当前音轨的紧急窗口（0~10 s）与预读窗口（10~30 s，暂停时停止远端扩张），同片去重取更早期限，双轨均缺时保障双轨紧急名额，绝不提权双轨之间的空隙片；交替 GET 仅补充读取片不抹除另一轨；拒绝旧 `(generation, epoch)` 回写；差量提交期限（500 ms 阈值防轮询重置）。
   - `engine/player/PlaybackBackends.kt` / `PlaybackRecovery.kt` / `MpvPlayerController.kt`：补齐 mpv 当前音轨 ID/序号与 `demuxer-cache-duration` 轮询；在索引就绪、起播、暂停/恢复、切音轨、拖动、重开时更新双轨计划并在退出清理；普通缺片保持 `BUFFERING` 和当前 `SurfaceView`，禁止缺片降级系统播放器，数据到达且未手动暂停/焦点允许时自动续播。
4. **P0 · 跨任务带宽协调**
   - `engine/bt/BandwidthCoordinator.kt` & `TorrentCoordinator.applyBandwidthCoordination`：核实并采用 `libtorrent4j:2.1.0-39` 单任务限速 API `TorrentHandle.getDownloadLimit()` / `setDownloadLimit(int)`（0 表示不限速，不碰全局限速和持久化配置，默认不压上传）。基于第 6 项连续可播秒数与真实阻塞判定（未知缓存不等同 0，`< 5s` 或真实阻塞收紧后台至 64 KiB/s 保底，`>= 12s` 滞回至 256 KiB/s，`>= 20s` 持续恢复原值），保存并还原既有单任务限速且尊重用户中途手动改限速；暂停、退出、报错、关闭开关、网络切换及任务移除时立即撤销还原。
5. **P1 · 分片诊断**
   - `TorrentCoordinator.sampleTargetDiagnostics`：每秒最多一次采样当前目标片的 `get_download_queue` 与 `pieceAvailability()`（缺失报告 `null` 显示「未知」，不拿 peer/seed 替代），区分任务 payload 速率、当前目标片新校验字节/秒与可播秒数增量；经 `LocalRangeServer.recordRangeEvent` 分别计数本地等待、读失败、槽满、拖动取消；预览按槽记录请求/计划/实读/命中/让行/首次发布。
6. **P1 · 可连续播放时长**
   - `engine/player/PlaybackByteTime.kt`：新增 `computeContinuousPlayable`（视频与所选音轨取连续终点较小值减当前位置、无音轨只算视频、拖动要求覆盖前置关键帧）与 `filterSnapSegmentsByAudio`（快速跳转与拖动吸附避开缺音频区间）。
   - `ui/WaitingForData.kt` & `ui/player/PlayerScreen.kt`：速度统一两位小数 `MB/s`（`formatMegabytesPerSecond`），缓冲等待时展示实际原因（如「缺音频片 477 · 已等 8 秒」）、可连续播放秒数（无可靠索引标估算/未知）与当前/所需速率；切换音轨或拖动时立即失效旧结果。

| 交接项 | 当前记录（2026-12-20） |
| --- | --- |
| 实施断点 | 六项源码与单测全部完成并编译打包通过；修改文件：`ContainerSeekIndex.kt`、`PreviewModels.kt`、`PreviewSampling.kt`、`FramePreviewEngine.kt`、`PreviewFramesScreen.kt`、`TorrentModels.kt`、`BandwidthCoordinator.kt`（新）、`PlaybackPieceWindow.kt`、`PieceScheduler.kt`、`PieceReader.kt`、`LocalRangeServer.kt`、`TorrentCoordinator.kt`、`PlaybackAndPreview.kt`、`PlaybackByteTime.kt`、`PlaybackRecovery.kt`、`PlaybackBackends.kt`、`MpvPlayerController.kt`、`AppSettingsStore.kt`、`SettingsScreen.kt`、`WaitingForData.kt`、`PlayerScreen.kt` 及 5 个测试文件 + `EngineJvmChecks.kt`。下一步：在真机解锁并允许 USB 安装后覆盖安装 `BTPlayer-debug.apk`，按对照表执行样本 A/B 与 P2-30 遗留项实测。 |
| 预览 | 离线回归已覆盖样本 A 两条 `elst`（42 ms 空编辑）与十槽起始片 `[0,92,185,277,370,462,555,647,740,833]`、跨片关键帧、非零文件起点、阻塞 370 让行先出其余 9 槽后自动原位补齐、独立重试上限与固定十格映射。**真机冷缓存/部分缓存/完整缓存对照：待验收。** |
| 播放 | 离线回归已覆盖样本 B 550 秒同时保留视频片 336 与音频片 477、交替 GET 不挤掉另一轨、342~473 空隙不提权、切音轨/旧代次失效/多会话撤销、音频缺口截断连续可播时长、吸附避开缺音频段、缺片不降级与到片自动续播、带宽协调滞回与还原。**真机单任务/后台竞争、仅双窗口 vs 开启带宽协调三组对照：待验收。** |
| 交付 | 离线构建 `:app:assembleDebug :app:compileDebugUnitTestKotlin` PASS；`EngineJvmChecks` **155/155 PASS**；`EngineJvmChecks --apk` **14/14 PASS**；`zipalign -c -P 16 4` PASS；`apksigner verify` PASS；APK 已交付至 `D:\Antifravity_download\BTPlayer-debug.apk`（SHA-256 `3E571F54A2059930D0D17980F0D758B04E10C3343921D00CFB55617BE5D22360`），基线 `BTPlayer-P230-playback-debug.apk` 完整保留。已通过 `adb -s 10CGAB01MX003CZ install -r` 覆盖安装到测试机（vivo V2551A，保留原数据）。 |

## P2-31 复审与真机待办

校园 Wi-Fi 直连 10 个源曾出现 2 个 403、1 个 200 和 7 个连接超时。分别核对网络、镜像与规则匹配。未验证的来源不标为可用。

| 来源 | 真机待测 |
| --- | --- |
| Knaben v2、动漫花园、Nyaa | 应用网络栈下翻页、合并同源结果、检验排序 |
| 蜜柑计划 | 正常结果、超时及单源重试 |
| 1337x、XXXClub | 1337x 曾返回 403，XXXClub 未测实站。检查列表不预取详情、点击后解析、失败时手动打开网页 |

规则依据为 [Knaben v2](https://knaben.org/api/v2/) 和 [Jackett 固定版本](https://github.com/Jackett/Jackett/tree/e4d2bd7f416f183f2aa690bc297735f9b3d6e5d5/src/Jackett.Common/Definitions)。以上均为磁力站，演员和作品资料仍需资料源。

### 真机验收

| 操作 | 预期 |
| --- | --- |
| 关闭资料源，搜索中文、英文和带年份的关键词 | 能直接搜磁力；含数字的普通词可以按原文搜索 |
| 输入同一番号的横杠、空格、连写形式和带不同尾号的样例 | 正常命中后停止变体请求，不能混入相邻番号或多段尾号 |
| 多源翻页、在慢源返回前换词、重试部分失败源 | 旧响应不覆盖新搜索，成功来源不丢失。限流倒计时不随其他来源返回而延长 |
| 选择排序、有种筛选和单个来源，点击需二跳的结果 | 未知做种数单列。仅用户操作时请求详情，失败可重试或转网页 |
| 测试含中文和特殊字符的模板，编辑、重启再删除 | 查询词正确编码，主机不变。系统浏览器可回退，手动验证不会把 Cookie 交给搜索引擎 |
| 进入含动态链接的页面，前进、后退，切换不记录历史，再从外部分享 | 当前页链接去重，不显示上一页结果。确认后才能交给解析，检查历史与书签是否按预期保留 |
| 勾选多条磁力并返回应用，单独打开种子链接 | 批量选择、复制、解析、预览、播放和下载正常，取消后不自动续办。继续执行[遗留复测](PHASE2_DOWNLOAD_PREVIEW_FIX.md#遗留复测) |

## P2-29 番号搜索

真机对比直接输入、方括号和文件名粘贴，检查空结果重搜、切镜像重搜、点击结果进入解析。两个不同番号不应自动选中一个，1PONDO 不同尾号应分开。若仍漏结果，分别记录站点响应、规则匹配和镜像情况。

## 在线字幕搜索与下载

`feature/online-subtitles` 在字幕编码分支基础上接入 P2-18 和 P2-20。默认使用 [Subtitles.website 检索及下载接口](https://www.subtitles.website/docs/)，也可配置 [OpenSubtitles REST API](https://blog.opensubtitles.com/opensubtitles/how-to-build-a-movie-subtitle-finder-cli-with-python-and-the-opensubtitles-api)。只在用户提交时查询当前选中的源，按返回结果筛选语言，不上传视频、媒体标识或本地路径。OpenSubtitles 密钥仅用于其 API 同源请求，下载临时链接使用独立会话。

### 字幕规则

沿用 RuleV1 的来源、镜像和订阅校验。使用独立的 `"kinds":["subtitle"]`、HTTPS 镜像、`"access":{"html":["OKHTTP"]}` 和 `search` 列表端点。每行必填 `title` 和 `downloadUrl`，可选 `language`、`format`、`downloads`。下载地址可用相对路径，必须与列表同源，重定向也受此限制。完整测试规则见 `SubtitleServiceTest.kt`。

### 存储与验证

- 本地视频按媒体标识、BT 按任务和文件索引保存字幕原件。重新选择同一结果可复用已下载文件。写入前检查时间轴、文件类型和 ZIP 条目，临时文件写完后原子移动。仅对 SRT 播放副本处理开头的空时间轴和缺失的毫秒。
- Android 11 模拟器用本地测试视频实测默认源搜索、按语言筛选、SRT 和 VTT 下载与热加载、已下载列表和密钥添加与清除。测试环境解析到 Fake-IP，使用应用现有的 DoH 配置完成联网。
- 新增 8 项 JVM 检查，覆盖下载接口、密钥隔离、限流、文件验证、规则、缓存、片名提取和 SRT 修复。OpenSubtitles 使用模拟响应，仍需配实际密钥联测。真机 BT 边下边播和忘记任务后的目录清理待验证。

## BT 同名字幕

- `feature/auto-load-subtitles` 复用下载器的 `sameStemCompanions` 和已缓存分片通知。每份字幕独立等待全部分片到齐，读取前再通过 `acquireCompletedPayload` 核对完整性并持有读取引用。已完成视频直读时禁用 mpv 自行扫描同目录，避免读入未完成文件或重复挂轨。
- 通过字幕会话管理 UTF-8 播放副本，切换编码时重读已校验的原件，正常退出时清理同名字幕的播放副本。后台监听随当前视频结束而取消。手动操作优先于自动选择，晚到的字幕仍可从面板切换。
- 回归时可将同目录的 `Demo.01.mp4`、`Demo.01.en.srt`、`Demo.01.zh-TW.srt`、`Demo.01.zh-CN.ass`、`Demo.02.srt` 制成测试种子。分别验证边下边播、字幕分批到达、手动关闭和切换、下载完成后重播。当前视频应只有前三条同名字幕，另一集不应出现。
- Android 11 模拟器用私有测试种子向 libtorrent 分批提供本地分片。确认英文、繁体、简体依次到达时按偏好切换，手动关闭或指定英文后不会被覆盖。跳转至 90 秒保留手选轨道，已完成视频重播默认选中简体，另一集和伪装成 SRT 的网页均未加入列表。重新应用 Big5 后无重复轨道。新增 6 项 JVM 检查，仍需真机和实际网络下载验证。

## ASS 中文字体（P2-19）

- `feature/ass-chinese-fonts` 在 mpv 初始化前设置 `sub-fonts-dir` 和 `sub-font`。优先链接系统 Noto Sans CJK 字体到独立目录，避免扫描整个系统字体目录。链接不可用时，在应用私有目录原子写入 4,822,872 字节的 BT Subtitle Han。准备失败时保留原有的系统字体发现机制。
- [字体来源和许可](app/src/main/assets/subtitle-fonts/NOTICE.txt)及[裁剪脚本](tools/subset_ass_font.py)随仓库保存。更新内置字体时同步更新 `AssSubtitleFonts` 的字节数和缓存目录版本。Android 构建无需运行 Python。
- [手测样例](app/src/test/resources/subtitles/ass-chinese-fonts.ass)可在本地视频播放时作为外挂加载。检查简体、繁体、缺失字体、行内换字体和中英文混排，确认四行的位置、颜色和粗体保留。
- Android 11 模拟器在关闭 mpv 自动字体发现后，旧版能读出台词但画面缺字，新版内封及外挂 ASS 均能显示。模拟系统字体链接失败时，内置字体也能独立显示两种 ASS 和外挂 SRT。新增 3 项 JVM 检查。仍需在出现方块的真机和原片上复核。

## 本地外挂字幕编码（P2-18 / P2-20 前置）

> [实现·Codex 12-20] `feature/subtitle-encoding` 已完成本地外挂字幕预览、编码选择和播放中重新加载，待真机验证。

- `SubtitleCharsetHelper` 优先识别 BOM，保留正常 UTF-8，改进简繁中文短句识别。两种编码可能对应同一组字节，预览时可手动指定编码。ZIP 沿用现有大小、条目数和路径校验。
- `SubtitleSession` 在当前视频内关联外挂轨与原文件。重选编码会读取原始数据，确认后才更新轨道。原文件不可访问时需重新选择。系统播放器仅支持 SRT。
- 已通过 Debug 构建、161 项 JVM 测试（含 6 项字幕专项）、14 个 APK 规则文件比对、16 KB 对齐检查和签名验证。
- Android 11 模拟器用本地测试视频和系统文件选择器验证了 UTF-8、UTF-16LE、GBK、Big5 的 SRT 以及 ZIP 内的 Big5 字幕。相同字节按 Big5 显示“等等”，改成 GBK 预览为“单单”。取消保留原文，应用后播放画面随之变更，切回 Big5 仍只有一条轨道。
- 设备测试发现并修复了 Android 正则解析字幕标签时的闪退。三键导航下复测竖屏字幕和横屏旋转按钮，二者均避开系统导航栏。
- 真机复测时，在本地视频和 BT 播放中分别导入 UTF-8、GBK、Big5 字幕与 ZIP。检查预览、取消、换编码后继续播放、关闭字幕再选回、拖动和横竖屏切换。核对字幕延迟、字号、轨道数量和播放位置。

## 其他待办

- **P2-33（用户新需求 · 2026-12-20 登记）下载重载续速**：每次重新加载（如重启应用、切换网络、退出重进或任务恢复）时，BT 下载速度都会从很慢重新爬坡，调研并落地延续之前下载速度的方案：
  1. **保留热 Peer 与禁止无谓重建**：任务切换页面（预览/详情/播放/返回）时绝不销毁或暂停已有 `TorrentHandle` 及活跃 TCP/uTP Peer 连接；仅在网络真正变更时才 `reopen_network_sockets()`。
  2. **fastresume 持久化已验证高速 Peer**：保存 resume data 时启用 libtorrent `SAVE_PEERS`（或按质量保留 Top-N 活跃高速 Peer 并在重载时通过 `connect_peer` 优先直连，同时注意不暴露私种/敏感信息且仅保留近期有效节点）。
  3. **首秒加速预热与渐进限速恢复**：重载恢复时对原活跃任务优先触发一次 Tracker + DHT 快速 announce，缩短 TCP/uTP 慢启动与 unchoke 爬坡窗口；结合真机日志区分「新建连接慢启动」与「Peer 丢失重寻」。
- **前端搜索与内置浏览器美化修复（2026-12-20 已完成）**：
  - `BrowserSession.kt` 修复 `shouldInterceptRequest` 将 VPN/Clash TUN Fake-IP（`198.18.0.0/15`）及代理远端 DNS 误判为 `403 Blocked` 导致所有网页打不开的问题（仍严格拦截 `127/10/172.16/192.168/169.254/::1/fc00/fe80` 等真实本地/内网 SSRF 地址），并开启 `domStorageEnabled`、默认缓存、缩放适配及可读错误提示（重试/换站/系统浏览器）。
  - `SearchRankScreen.kt` & `MagnetResults.kt` 完成深色胶囊搜索框、双模式切换（「聚合磁力」/「直达网站搜索」）、内置 17 个分类磁力站卡片入口、精美磁力结果卡片与失败兜底直达站入口；`BtPlayerRoot.kt` 对 `https://` 网址开启 `autoOpen=true` 一键直开。
  - **后端遗留交接（Codex）**：`SourceNetworkPolicy.kt` 的 `isPublicIpv4` 对 `198.18.0.0/15` 返回 `false`，导致手机开启 TUN Fake-IP 梯子时 `NetworkStack` 聚合搜索源全部因 `UnknownHostException("Non-public source address")` 失败；建议后端在受控/用户代理场景下评估兼容策略或引导走显式代理。
- P2-31 批量解析需验证多任务并发、单项重试、离页取消、文件勾选和提前加入下载。
- P2-27 资料站待补齐。演员与作品资料依赖资料源。
- P2-30 余项见[遗留复测](PHASE2_DOWNLOAD_PREVIEW_FIX.md#遗留复测)。在线字幕和收尾见[阶段计划](PHASE2_PLAN.md)。
