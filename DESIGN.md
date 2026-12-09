# BT Player — 安卓端完整架构与实施文档

> 配套工程实施细则（状态机时序、Room 6 表 Schema、Windows Day 1–3 原生验收、全模块踩坑与强制规避清单）见：[PITFALLS_AND_FLOWS.md](PITFALLS_AND_FLOWS.md)。

## 1. 项目概览
* **应用名称**：BT Player
* **项目路径**：`D:\Antifravity_download\BTPlayer`
* **建议包名**：`com.btplayer.app`
* **目标平台**：Android 手机（`minSdk = 29` / Android 10+，当前研发与侧载基线 `targetSdk = 35`；若后续上架 Google Play，发布路线单列 `targetSdk >= 36` 验收），竖屏为主、播放页支持横竖屏切换；暂不适配电视，平板留待后续。
* **部署形态**：**零自建后端服务器、已下载内容完全离线可用**（BT 传输、规则订阅、搜源、在线播放与在线字幕仍需联网）。
* **核心定位**：“书架式本地下载库 + 规则化番号搜索/榜单 + 在线直播/BT 边下边播 + 磁力抽帧预览”一体化安卓端。
* **核心技术栈**：
  * UI：Kotlin + Jetpack Compose (Material 3) + Navigation Compose + Coil（封面/缩略图异步加载与磁盘缓存）
  * BT 核心：`org.libtorrent4j:libtorrent4j:2.1.0-39` + `arm64`/`x86_64` 原生包（单进程 `TorrentCoordinator` 统一所有权，运行于 `ForegroundService`）
  * 本地流桥接：**Ktor CIO**（`127.0.0.1` 随机端口 + 会话票据鉴权 + HTTP Range 206 流服务）
  * 播放器：内嵌 `libmpv`（优先验证 `io.github.midasvo:libmpv:1.2.0`，支持全格式软/硬解、BT 边下边播、HTTP/`.m3u8` 在线正片直播、内封/外挂字幕热加载）
  * 抽帧引擎：**当前 Phase 1 实际实现为 `PlatformPreviewBackend`（系统 `MediaMetadataRetriever` 经本地 Ktor HTTP Range 206 流抽帧）**；与 `libmpv` 共享 FFmpeg 动态库（`libavformat/libavcodec/libswscale/libavutil`）+ 薄 JNI 自定义 `AVIOContext` 留待后续 PoC/v8 评估（用于覆盖系统解码器不支持的 AVI/FLV/RMVB/部分 10-bit HEVC）
  * 搜源与抓取：OkHttp + Jsoup + 内置 WebView（浏览器会话过盾/DOM 提取）+ DoH / 自定义代理
  * 本地存储：Room（6 张核心表）+ DataStore（设置）+ App 专属真实文件系统目录（SAF 仅用于导入 `.torrent`/字幕与完成后导出）

---

## 2. 已敲定的完整功能清单

| 模块 | 核心功能与决策 |
| --- | --- |
| **书架式下载首页** | 应用默认首页；已下载及**下载一半**的任务以「书架/海报墙」（2–3 列封面 + 番号 + 进度条/状态角标）展示；顶部提供「+ 解析磁力/种子」入口；无封面磁力自动按文件名正则提番号补抓封面，兜底使用第 1 帧视频截图 |
| **种子 / 磁力解析** | 粘贴磁力、导入 `.torrent`、系统关联唤起；统一经 `TorrentCoordinator` 以 `default_dont_download` 拉取 metadata（禁用临时 `fetchMagnet()` 旁路），展示文件树、智能勾选主视频、过滤小广告文件；内置活跃 Tracker 补全、DHT 持久化预热、可选公共 Torrent 缓存兜底与实时诊断面板 |
| **直接播放（在线流 + 边下边播）** | 两条正片直播路径：① 规则源提供在线 `.m3u8`/HTTP 正片流时，`libmpv` 直接播放（复杂授权/代理源走本地受控 HLS 网关）；② BT 磁力任务经 `PieceReader`（首版以引擎 `read_piece` 验证数据为基准）+ Ktor CIO HTTP Range 206 流喂给 `libmpv`，按容器真实读需求 + 滑动窗口动态调度，支持「临时流播（`EPHEMERAL`）」无缝转「永久下载（`PINNED`）」且不搬文件、不停流 |
| **磁力中间抽 10 帧预览** | 当前经 `PlatformPreviewBackend`（`MediaMetadataRetriever`）+ 本地 HTTP Range 206 复用 `PieceReader`；临时未下载任务按**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途），已加入下载书架的任务或用户放宽预算时不卡死 32 MiB 上限；总安全时限 5 分钟（`PREVIEW_TIMEOUT_MS = 300_000`）+ **25 秒无进展停滞检测**；先出已就绪帧并渐进补齐（上限 10 帧，支持部分成功如 `2/10` + 直接引导「立即边下边播」并复用已取数据）；预览页带「分享 / 直接播放 / 下载」按钮，分享返回仍停留在当前页 |
| **搜索与榜单页** | 独立同级 Tab；顶部番号/关键词搜索栏，下方仅保留**「每日更新」**与**「热门榜单」**（不设推荐模块）；榜单和搜索结果均支持**直接播放、下载、分享** |
| **规则化多源与自动域名管理** | 零手动维护为主：① 内置默认规则包 + 支持订阅远程 JSON 规则仓库（版本化、来源/签名校验、失败可回滚、防 SSRF）；② 多候选镜像域名自动故障转移与内容签名测速（防把最快的盾页当成可用镜像）+ 可选发布页提取；③ 按源区分 HTML/封面/媒体允许的访问路径（OkHttp / WebView 浏览器会话 / 外部打开），保留手动覆盖域名、DoH 与代理 |
| **关注演员与观看历史** | **关注演员**（本地订阅列表，双发布 ID 区分「已读」与「最新发现」避免后台刷新误消 `NEW` 红点，低并发限流刷新，点击进入演员详情页；不设收藏夹）；**观看历史**（文件级 / 作品级断点续播，覆盖 BT、本地与在线源） |
| **字幕加载与在线搜索** | 内封字幕切换 + 本地 `.srt/.ass/.vtt` 外挂加载 + **在线字幕搜索**（自动带入番号/文件名，多源抓取一键下载、自动转 UTF-8、配置中文字体防 `.ass` 豆腐块，并由 `libmpv` 热加载） |
| **轻量分享与接收** | 纯单机零服务器：支持榜单条目与磁力预览页一键分享，二维码采用**短磁力（仅 `xt`）/ 版本化紧凑口令**防压缩失效且绝不泄露私有 Tracker passkey，保留静区与可复制文本；图片经 `FileProvider` 只读分享，接收端校验后再由用户确认联网，分享返回停留在原页 |
| **下载、缓存清理与隐私隔离** | 独立存储管理页：清晰区分**「清理视频数据」**（保留任务身份与观看历史，递增 `storageGeneration`）与**「忘记任务」**（物理删行并级联清历史）；按实际磁盘分配量统计临时数据并做 2 GB LRU 淘汰；使用 App 专属真实目录 + `.nomedia` 隔离系统相册；核对 Android Auto Backup 规则防止隐私泄露；Phase 3 可选 `FLAG_SECURE` 与生物识别/手势锁 |

---

## 3. 应用信息架构（底部 5 个同级 Tab，参考 `jm-tauri-darkmode` 风格）

1. **首页（下载书架）**：海报墙展示所有「下载中 / 已下载」视频（封面 + 番号 + 进度条 + 状态筛选 + 顶部“+ 解析磁力/种子”入口）。
2. **搜索（搜索 & 榜单）**：顶部番号/关键词搜索栏；未搜索时下方展示「每日更新」「热门榜单」（可切换日/周/月榜与卡片/列表视图），无推荐模块；条目均支持直接播放、下载、分享。
3. **关注**：关注的演员列表（展示最新作品动态与 `NEW` 提醒，点进演员详情页）。
4. **历史**：观看历史列表（文件级上次观看进度，点击断点续播）。
5. **设置**：顶部快捷入口（存储与缓存清理、接收分享）+ 源规则订阅与域名测速、字幕源管理、DoH 与代理设置、仅 Wi-Fi 下载/上传限速/下完停种与外观/隐私设置。

独立二级页面：**作品详情页**（直接播放 / 下载 / 分享 / 10 帧预览 / 演员跳转）、**预览 10 帧页**、**全屏播放器页**（`libmpv` + 手势控制 + 在线/本地字幕面板）、**演员详情页**、**卡片接收弹窗**。

---

## 4. 核心架构原则摘要（详细流程与避坑清单见 [PITFALLS_AND_FLOWS.md](PITFALLS_AND_FLOWS.md)）

1. **单一所有权与三维状态**：`TorrentCoordinator` 串行拥有每个种子的唯一原生 handle；路径永远固定为 `bt/<torrentId>/payload/`，临时流转永久下载只改 Room 的 `retention = PINNED` 并重算优先级，**绝不搬迁文件、绝不中断播放**；区分「记录生命周期」「持久化意图」「运行时引用计数」，清理与淘汰必须经协调器待删除状态走完引用归零与原生关闭。
2. **数据模型精确到文件级**：Room 拆分为 `torrents`、`torrent_hash_aliases`（v1/v2 二进制哈希归并）、`torrent_files`（`(torrentId, fileIndex)`）、`playback_history`（按 `BT/LOCAL/ONLINE` 命名空间隔离）、`followed_actors`、`source_rules` 6 张表；严禁把 Alert 或瞬时连接塞进数据库。
3. **可验证读流与有界内存池**：不以稀疏文件长度或 `piece_finished_alert` 盲读本地文件；首版由 `PieceReader` 经引擎 `read_piece` + `ReadPieceAlert`（回调内立即拷贝为自有缓冲，裸指针不出回调）供流，进程级读回槽限制为 **最多 2 槽 / 32 MiB 应用缓冲池**（播放优先，预览最多占 1 槽）。
4. **需求驱动调度与预算控制**：废除固定首尾 `2%+1%` 抢片（避免 20 GiB 视频直接拉 600+ MiB），改由容器真实读需求 + 小额探测预算驱动；本地 HTTP 流使用**会话级随机票据**（支持多次 Range 请求与 Seek，非一次性 Token），并由 `seekGeneration` 撤销过期需求。
5. **原生库统一拓扑与 16KB 实测门禁**：Windows 优先以 `libtorrent4j:2.1.0-39` + `libmpv:1.2.0` 验证，所有最终 `.so` 均需通过 `llvm-readelf -lW`、`zipalign -v -c -P 16 4` 与 Android 15 16KB 模拟器实测；只有当许可证、配套 libav 头文件或实测不满足时，才在 WSL2/Linux CI 按需自编译。
6. **网络边界诚实设计**：仅 Wi-Fi、上传限速与下完停种由 BT 引擎直接执行并前移至 Phase 1；Cloudflare 强盾场景不假设 `cf_clearance + UA` 必能喂给 OkHttp，按源声明可用访问模式并允许降级；WebView 代理严格保留 loopback 绕过，防止截断 `127.0.0.1` 本地流。

---

## 5. 分阶段实施路线（严格控节奏，避免范围失控）

* **Phase 1（核心垂直闭环与原生门禁 — 优先跑通最贵的状态、存储与原生边界）**
  * **Day 1–3 原生与环境门禁**：锁定 `libtorrent4j 2.1.0-39` + `libmpv 1.2.0` 制品 -> 验证 16KB ELF/APK 对齐与 Android 15 16KB AVD 运行 -> 验证 16 MiB Piece 跨文件读流与同套 libav 薄 JNI 自定义 AVIO 解码。
  * **核心 BT 与下载 MVP**：建工程 + 5 Tab 骨架 + Room 6 表 + `TorrentCoordinator` 前台服务（IPv6、Tracker 补全、DHT 持久化、周期 `.fastresume` 原子快照、Android 15 6h 超时停服、**仅 Wi-Fi / 上传限速 / 下完停种**）+ 磁力/种子解析与实时诊断。
  * **边下边播与 10 帧预览**：Ktor CIO HTTP Range 206 流（会话票据 + 需求驱动窗口 + `seekGeneration` + 32 MiB 2 槽读回池）+ `libmpv` 播放（硬软解降级、手机手势、音频焦点、内封/本地 UTF-8 字幕）+ `PlatformPreviewBackend` 渐进抽帧（临时试看默认 32 MiB 预算、已固定下载不限预算、5 分钟安全总时限 + 25 秒无进展停滞检测、部分成功与复用切播）。
  * **首页与清理闭环**：首页下载书架 + `.nomedia` 隔离 + 存储清理（区分「清理数据」与「忘记任务」）+ 端到端强杀恢复验收路径（导入跨 Piece 多文件种子 -> 预览 -> 播放 -> 播放中转永久下载 -> 快速拖动后暂停 -> 杀进程重启恢复 -> 删除确认无残留）。
* **Phase 2（规则化多源、搜索榜单与在线字幕）**
  * 规则化多源引擎（远程 JSON 规则订阅与回滚、多候选域名内容签名测速、SSRF 防护、DoH、代理、WebView 过盾与访问模式降级、Coil 共用网络栈与 Referer）
  * 搜索页（番号/关键词搜索 + 每日更新 + 热门榜单）+ 条目直接播放（在线 `.m3u8`/受控 HLS 网关 或 BT 边下边播）、下载、分享
  * 在线字幕搜索与一键热加载（编码自动转 UTF-8 + `libass` 中文字体）
* **Phase 3（关注追更、历史、分享生态与发布打磨）**
  * 观看历史（全源统一续播）、关注演员追更（双发布 ID、`NEW` 提醒、低并发限流刷新、演员详情页）
  * 紧凑短磁力/口令二维码海报分享与多入口接收（`FileProvider` 只读分享、聊天压缩复扫验证、分享返回停留在原页）
  * 细节打磨（通知栏控制、可选 `FLAG_SECURE` 防截屏与生物识别/手势锁、Auto Backup 隐私核查、如需上架 Google Play 则完成 `targetSdk = 36` 验收）
