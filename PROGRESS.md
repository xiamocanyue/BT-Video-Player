# BT Player — 开发进度与压缩上下文恢复锚点

> **当前状态**：✅ **Phase 1 v6（瞬时错误日志与自动清除 + 跳转/起播流播聚焦加速与顺序优先 + 块级实时进度解决 32 MiB 大分片进度假死 + 播放进度条已下载分段高亮 + 大视频预览思路 2/3/4 落地 + 速度全局统一 `MB/s` + 详情页与首页防乱行排版 + 已选/未选文件折叠分离）已完成并输出新版 APK 至 `D:\Antifravity_download\BTPlayer-debug.apk`（115.93 MiB，2026/12/8 20:24）**（`zipalign -c -P 16 4` 与 `apksigner verify` 均通过，等待用户真机验收）。
> **压缩上下文（`/compact`）或新开会话后，只需先读 [DESIGN.md](file:///d:/Antifravity_download/BTPlayer/DESIGN.md)、[PITFALLS_AND_FLOWS.md](file:///d:/Antifravity_download/BTPlayer/PITFALLS_AND_FLOWS.md) 和本文件即可 100% 无损续接。**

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
1. **瞬时 `FILE_ERROR / TORRENT_ERROR` 记录详情 + 恢复自动清除**（[NativeTorrentSession.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/NativeTorrentSession.kt)、[TorrentCoordinator.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)）：
   - 提取并记录原生错误码和详情到诊断日志；任务恢复出片（`PIECE_FINISHED` / `TORRENT_FINISHED` / 正常下行）或用户恢复下载后自动清除瞬时 `NATIVE_TORRENT` 错误标志。
2. **跳转与起播「流播聚焦加速」+ 顺序友好下载**（[PieceScheduler.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/PieceScheduler.kt)、[TorrentCoordinator.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)、[MpvPlayerController.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/player/MpvPlayerController.kt)、[LocalRangeServer.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/stream/LocalRangeServer.kt)）：
   - `openInternal` 与 `seekTo(positionMs)` 立刻触发 `hintPlaybackSeek()`，按目标字节估算立即抢先调度「跳转点前后分片 + 头 2 片 + 尾 2 片」紧急截止时间；
   - 聚焦模式（Focus Mode）：有未就绪紧急播放/预览分片时暂时将同任务非紧急后台分片降为 `IGNORE`，让 100% Peer 带宽集中服务目标位置，就绪后自动恢复基础优先级；
   - 常规已固定下载开启 `SEQUENTIAL_DOWNLOAD`（顺序优先），暂停后已下内容更连贯；`writeSlice` 超时放宽至 12s，客户端正常 seek 断开降级为 `Info` 日志。
3. **块级实时进度 + 已下载分片区间映射**（[TorrentCoordinator.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/TorrentCoordinator.kt)）：
   - 新增 `downloadedSelectedBytes`（块级实时进度，彻底解决 32 MiB 超大分片种子「速度在动但进度卡住几十秒」的问题）；完成判定、`isComplete` 与 `fastresume` 仍严格使用哈希校验进度 `PIECE_GRANULARITY`；
   - 新增 `fileCachedRanges(file)`，扫描 `havePiece()` 合并连续已校验分片为 `[0f..1f]` 区间列表供播放器进度条渲染。
4. **大视频预览改进（思路 2 + 3 + 4，暂未写手写 MP4/MKV 索引解析器）**（[FramePreviewEngine.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/preview/FramePreviewEngine.kt)、[PieceScheduler.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/PieceScheduler.kt)、[PieceReader.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/engine/bt/PieceReader.kt)）：
   - 进入预览先并发预拉视频头 2 片 + 尾 2 片并在头尾到位后再打开解码器（消除 12s 冷启动 `0x80000000` 失败）；
   - 已固定下载任务或用户显式点击放宽预算时解除 32 MiB 与 8 MiB 单片并发上限；未下载临时试看保留预算且猜测型预取不预扣预算；
   - 先解本地已校验分片覆盖的帧，剩余目标片并发预取 + 按就绪顺序出图；取消 50s 固定强杀，改用 25 秒无进展停滞检测；`PREVIEW` 单读超时提高至 25s。

#### 前端 UI、合同与打包交付（Antigravity 完成）
- 共享契约：[PreviewModels.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/core/model/PreviewModels.kt)、[PlaybackAndPreview.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/domain/PlaybackAndPreview.kt)、[TorrentCoordinatorApi.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/domain/TorrentCoordinatorApi.kt)。
- 速度统一 `MB/s`：[Formatters.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/components/Formatters.kt)。
- 播放进度条已下载分段高亮：[PlayerActivity.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/PlayerActivity.kt) + [PlayerScreen.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/player/PlayerScreen.kt)（`PlayerSeekBar` 在底轨与播放轨间绘制亮白色已校验分段条）。
- 防乱行排版 + 实时块级进度 + 已选/未选文件分离：[TorrentDetailScreen.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/detail/TorrentDetailScreen.kt)、[HomeDownloadsScreen.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/home/HomeDownloadsScreen.kt)、[StorageCleanupScreen.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/settings/StorageCleanupScreen.kt)、[BtPlayerViewModel.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/BtPlayerViewModel.kt)、[BtPlayerRoot.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/navigation/BtPlayerRoot.kt)。
- 预览页增强：[PreviewFramesScreen.kt](file:///d:/Antifravity_download/BTPlayer/app/src/main/java/com/btplayer/app/ui/preview/PreviewFramesScreen.kt)（实时阶段/速度/大 piece 提示、预算上限后一键「放宽预算加载全部 10 帧」与「重试预览」）。

---

## 4. 下一步待办清单（恢复额度或 `/compact` 后直接从这里接着走）
1. **等待用户真机验收** `D:\Antifravity_download\BTPlayer-debug.apk`（v6，115.93 MiB）：
   - 32 MiB 大分片种子下载时进度条与已下字节是否每秒平滑上涨（不再假死）；
   - 速度是否全部统一为 `MB/s`，详情页与首页总进度是否无错位/无折行；
   - 勾选部分文件下载后，详情页是否只主展示已选文件、未选文件折叠在底部、导出不含未选文件；
   - 播放页进度条是否清晰显示亮白色已下载分段，暂停下载后拖动至高亮段是否流畅，跳转未下载段缓冲速度是否明显提升；
   - 下载中与新链接的大视频预览是否能拉出更多/全部 10 帧，不再 12 秒直接失败或只出 2 张就停；
   - 任务恢复正常下载后是否不再长期挂「种子任务发生错误」。
2. **可选增强（视 v6 真机预览实测表现 & Codex 额度恢复后决定）**：
   - 如大视频 VBR 场景仍存在猜偏多拉分片，可补齐**思路 1（MP4 `moov/stss` + MKV `Cues` 精确关键帧字节偏移映射）**。
3. **Phase 1 验收通过后进入 Phase 2**：
   - 规则化多源引擎（远程 JSON 规则订阅与回滚、内容签名镜像测速、WebView 过盾与资源嗅探、Coil 共用代理/DoH/动态 Referer）；
   - 搜索页接入「每日更新」「热门榜单」「番号/关键词搜索」与条目在线 `.m3u8` / BT 播放、下载、分享；
   - 在线字幕多源搜索与一键热加载；
   - 关注演员低并发刷新与演员详情页。
