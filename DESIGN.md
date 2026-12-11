# BT Player — 总体设计与改进计划

> **文档地图**（12-10 整理）
>
> | 文件 | 放什么 |
> | --- | --- |
> | 本文件 `DESIGN.md` | 长期有效的内容：产品与架构设计（第一部分）、工程流程与踩坑规避（第二部分）、改进计划、用户约定与三方协作规则（第三部分） |
> | [PHASE1_PLAN.md](PHASE1_PLAN.md) | Phase 1（v7 收口）：当前断点、条目与状态、门禁与验收标准 |
> | [PHASE1_WORK.md](PHASE1_WORK.md) | Phase 1 的实现留言、三方审查、测速记录与日志分析 |
> | [PHASE2_PLAN.md](PHASE2_PLAN.md) | Phase 2：用户决定、范围、总体设计、规则格式、批次条目与验收清单 |
> | [PHASE2_WORK.md](PHASE2_WORK.md) | Phase 2 未结项实现摘要、待验证要点与阻塞项 |
> | [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md) | 下载慢 / 预览出不来 / 播放无画面的专项排查结论与修复计划 |
>
> **压缩上下文（`/compact`）或新开会话后**：先读本文件，再读当前阶段的 PLAN / WORK 及 `PHASE2_DOWNLOAD_PREVIEW_FIX.md`。
>
> **整理说明**：原 `PITFALLS_AND_FLOWS.md` 并入本文件第二部分（Day 1–3 门禁与端到端验收闭环移到 PHASE1_PLAN.md §2、§3）；原 `PROGRESS.md` 拆到本文件第三部分与 PHASE1_PLAN.md；原 `REVIEW_PLAN.md` 拆到 PHASE1_PLAN.md 与 PHASE1_WORK.md，互审规则移到本文件第三部分 §3。整理前的版本见 git。

---

## 第一部分 产品与架构设计

### 1. 项目概览
* **应用名称**：BT Player
* **项目路径**：`D:\Antifravity_download\BTPlayer`
* **建议包名**：`com.btplayer.app`
* **目标平台**：Android 手机（`minSdk = 29` / Android 10+，当前研发与侧载基线 `targetSdk = 35`；若后续上架 Google Play，发布路线单列 `targetSdk >= 36` 验收），竖屏为主、播放页支持横竖屏切换；暂不适配电视，平板留待后续。
* **部署形态**：**零自建后端服务器、已下载内容完全离线可用**（BT 传输、规则订阅、番号 / 演员搜索、作品资料与在线字幕仍需联网）。
* **核心定位**：“番号磁力搜索 + 书架式 BT 下载库 + 播放器（含 BT 边下边播）+ 磁力抽帧预览”一体化安卓端（用户 12-11 定位；不做网站在线播放、每日更新 / 榜单与关注演员，见 PHASE2_PLAN.md §0.1）。
* **核心技术栈**：
  * UI：Kotlin + Jetpack Compose (Material 3) + Navigation Compose + Coil（封面/缩略图异步加载与磁盘缓存）
  * BT 核心：`org.libtorrent4j:libtorrent4j:2.1.0-39` + `arm64`/`x86_64` 原生包（单进程 `TorrentCoordinator` 统一所有权，运行于 `ForegroundService`）
  * 本地流桥接：**Ktor CIO**（`127.0.0.1` 随机端口 + 会话票据鉴权 + HTTP Range 206 流服务）
  * 播放器：内嵌 `libmpv`（优先验证 `io.github.midasvo:libmpv:1.2.0`，支持全格式软/硬解、BT 边下边播、本地文件播放、内封/外挂/在线字幕热加载；不播网站在线流）
  * 抽帧引擎：**当前 Phase 1 实际实现为 `PlatformPreviewBackend`（系统 `MediaMetadataRetriever` 经本地 Ktor HTTP Range 206 流抽帧）**；与 `libmpv` 共享 FFmpeg 动态库（`libavformat/libavcodec/libswscale/libavutil`）+ 薄 JNI 自定义 `AVIOContext` 留待后续 PoC/v8 评估（用于覆盖系统解码器不支持的 AVI/FLV/RMVB/部分 10-bit HEVC）
  * 搜源与抓取（磁力站 / 资料站 / 字幕源）：OkHttp + Jsoup + 内置 WebView（浏览器会话过盾/DOM 提取）+ DoH / 自定义代理
  * 本地存储：Room（5 张核心表，当前 schema 4 / `btplayer-v4.db`）+ DataStore（设置）+ App 专属真实文件系统目录（SAF 仅用于导入 `.torrent`/字幕与完成后导出）

---

### 2. 已敲定的完整功能清单

| 模块 | 核心功能与决策 |
| --- | --- |
| **书架式下载首页** | 应用默认首页；已下载及**下载一半**的任务以「书架/海报墙」（2–3 列封面 + 番号 + 进度条/状态角标）展示；顶部提供「+ 解析磁力/种子」入口；无封面磁力自动按文件名正则提番号补抓封面，兜底使用第 1 帧视频截图 |
| **种子 / 磁力解析** | 粘贴磁力（支持无前缀裸哈希自动补全、名称+磁力混排文本提取、多条磁力批量解析，见 PHASE2_PLAN.md U16）、导入 `.torrent`、系统关联唤起；统一经 `TorrentCoordinator` 以 `default_dont_download` 拉取 metadata（禁用临时 `fetchMagnet()` 旁路），无论单视频还是多文件均展示文件树（U17）、智能勾选主视频、过滤小广告文件；内置活跃 Tracker 补全、DHT 持久化预热、可选公共 Torrent 缓存兜底与实时诊断面板 |
| **直接播放（BT 边下边播 + 本地播放）** | 不做网站 `.m3u8`/HTTP 在线流与受控 HLS 网关（用户 12-11）；BT 磁力任务经 `PieceReader`（首版以引擎 `read_piece` 验证数据为基准）+ Ktor CIO HTTP Range 206 流喂给 `libmpv`，按容器真实读需求 + 滑动窗口动态调度，支持「临时流播（`EPHEMERAL`）」无缝转「永久下载（`PINNED`）」且不搬文件、不停流；已校验完成的文件直读本地文件 |
| **磁力中间抽 10 帧预览** | 当前经 `PlatformPreviewBackend`（`MediaMetadataRetriever`）+ 本地 HTTP Range 206 复用 `PieceReader`；临时未下载任务按**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途），已加入下载书架的任务或用户放宽预算时不卡死 32 MiB 上限；总安全时限 5 分钟（`PREVIEW_TIMEOUT_MS = 300_000`）+ **25 秒无进展停滞检测**；先出已就绪帧并渐进补齐（上限 10 帧，支持部分成功如 `2/10` + 直接引导「立即边下边播」并复用已取数据）；预览页带「分享 / 直接播放 / 下载」按钮，分享返回仍停留在当前页 |
| **番号搜磁力与演员搜索** | 独立同级 Tab；顶部搜索栏。输入番号直接进**番号结果页**：顶部作品资料头（按番号从 JavBus 等资料站取封面、标题、演员、日期），下方多站磁力汇总（按 infohash 去重、标来源），每条支持 **10 帧预览、直接播放（BT 边下边播）、下载、分享、复制磁力**；输入演员名 → 演员候选 → 作品列表 → 点作品按番号搜磁力。**不设每日更新、日/周/月榜单与推荐模块**（用户 12-11） |
| **规则化多源与自动域名管理** | 零手动维护为主：① 内置默认规则包 + 支持订阅远程 JSON 规则仓库（版本化、来源/签名校验、失败可回滚、防 SSRF）；② 多候选镜像域名自动故障转移与内容签名测速（防把最快的盾页当成可用镜像）+ 可选发布页提取；③ 按源区分 HTML/封面允许的访问路径（OkHttp / WebView 浏览器会话 / 外部打开），保留手动覆盖域名、DoH 与代理；源按「资料站 / 磁力站 / 字幕源」分类 |
| **观看历史** | 文件级 / 作品级断点续播，覆盖 BT 与本地文件（`BT:` / `LOCAL:`）；不设收藏夹；关注演员按用户 12-11 决定整体取消 |
| **字幕加载与在线搜索** | 内封字幕切换 + 本地 `.srt/.ass/.vtt` 外挂加载 + **在线字幕搜索**（给本地与 BT 播放用；OpenSubtitles 官方 API + 规则型字幕源，只支持 `.zip`、不做 `.rar`；自动带入番号/文件名，一键下载、自动转 UTF-8、配置中文字体防 `.ass` 豆腐块，并由 `libmpv` 热加载） |
| **轻量分享与接收** | 纯单机零服务器：支持番号结果页的磁力条目与磁力预览页一键分享，二维码采用**短磁力（仅 `xt`）/ 版本化紧凑口令**防压缩失效且绝不泄露私有 Tracker passkey，保留静区与可复制文本；图片经 `FileProvider` 只读分享，接收端校验后再由用户确认联网，分享返回停留在原页 |
| **下载、缓存清理与隐私隔离** | 独立存储管理页：清晰区分**「清理视频数据」**（保留任务身份与观看历史，递增 `storageGeneration`）与**「忘记任务」**（物理删行并级联清历史）；按实际磁盘分配量统计临时数据并做 2 GB LRU 淘汰；使用 App 专属真实目录 + `.nomedia` 隔离系统相册；核对 Android Auto Backup 规则防止隐私泄露；Phase 3 可选 `FLAG_SECURE` 与生物识别/手势锁 |

---

### 3. 应用信息架构（底部 4 个同级 Tab，参考 `jm-tauri-darkmode` 风格；用户 12-11 由 5 Tab 改为 4 Tab）

1. **首页（下载书架）**：海报墙展示所有「下载中 / 已下载」视频（封面 + 番号 + 进度条 + 状态筛选 + 顶部“+ 解析磁力/种子”入口）。
2. **搜索（番号搜磁力 + 演员搜索）**：顶部搜索栏；输入番号直接进番号结果页，输入演员名进演员候选与作品列表；不设每日更新、日/周/月榜单与推荐模块。
3. **历史**：观看历史列表（文件级上次观看进度，点击断点续播）。
4. **设置**：顶部快捷入口（存储与缓存清理、接收分享）+ 源规则订阅与域名测速（按资料站 / 磁力站 / 字幕源分类）、字幕源管理、DoH 与代理设置、仅 Wi-Fi 下载/上传限速/下完停种与外观/隐私设置。

独立二级页面：**番号结果页**（顶部作品资料头 + 多站磁力列表；每条磁力可 10 帧预览 / 直接播放（BT 边下边播）/ 下载 / 分享 / 复制磁力；演员可跳转）、**演员作品页**（点作品进番号结果页）、**预览 10 帧页**、**全屏播放器页**（`libmpv` + 手势控制 + 本地/在线字幕面板）、**卡片接收弹窗**。

---

### 4. 核心架构原则摘要（详细流程与避坑清单见第二部分）

1. **单一所有权与三维状态**：`TorrentCoordinator` 串行拥有每个种子的唯一原生 handle；路径永远固定为 `bt/<torrentId>/payload/`，临时流转永久下载只改 Room 的 `retention = PINNED` 并重算优先级，**绝不搬迁文件、绝不中断播放**；区分「记录生命周期」「持久化意图」「运行时引用计数」，清理与淘汰必须经协调器待删除状态走完引用归零与原生关闭。
2. **数据模型精确到文件级**：Room 拆分为 `torrents`、`torrent_hash_aliases`（v1/v2 二进制哈希归并）、`torrent_files`（`(torrentId, fileIndex)`）、`playback_history`（按 `BT/LOCAL` 命名空间隔离）、`source_rules` 5 张表（当前 schema 4 / `btplayer-v4.db`）；严禁把 Alert 或瞬时连接塞进数据库。
3. **可验证读流与有界内存池**：不以稀疏文件长度或 `piece_finished_alert` 盲读本地文件；首版由 `PieceReader` 经引擎 `read_piece` + `ReadPieceAlert`（回调内立即拷贝为自有缓冲，裸指针不出回调）供流，进程级读回槽限制为 **最多 2 槽 / 32 MiB 应用缓冲池**（播放优先，预览最多占 1 槽）。
4. **需求驱动调度与预算控制**：废除固定首尾 `2%+1%` 抢片（避免 20 GiB 视频直接拉 600+ MiB），改由容器真实读需求 + 小额探测预算驱动；本地 HTTP 流使用**会话级随机票据**（支持多次 Range 请求与 Seek，非一次性 Token），并由 `seekGeneration` 撤销过期需求。
5. **原生库统一拓扑与 16KB 实测门禁**：Windows 优先以 `libtorrent4j:2.1.0-39` + `libmpv:1.2.0` 验证，所有最终 `.so` 均需通过 `llvm-readelf -lW`、`zipalign -v -c -P 16 4` 与 Android 15 16KB 模拟器实测；只有当许可证、配套 libav 头文件或实测不满足时，才在 WSL2/Linux CI 按需自编译。
6. **网络边界诚实设计**：仅 Wi-Fi、上传限速与下完停种由 BT 引擎直接执行并前移至 Phase 1；Cloudflare 强盾场景不假设 `cf_clearance + UA` 必能喂给 OkHttp，按源声明可用访问模式并允许降级；WebView 代理严格保留 loopback 绕过，防止截断 `127.0.0.1` 本地流。

---

### 5. 分阶段实施路线（严格控节奏，避免范围失控）

> 各阶段的条目、状态与执行计划见 [PHASE1_PLAN.md](PHASE1_PLAN.md)、[PHASE2_PLAN.md](PHASE2_PLAN.md)；用户 12-11 调整方向：不做网站在线播放、每日更新 / 榜单与关注演员（PHASE2_PLAN.md §0.1 U10–U15）。

* **Phase 1（核心垂直闭环与原生门禁 — 优先跑通最贵的状态、存储与原生边界）**
  * **Day 1–3 原生与环境门禁**：锁定 `libtorrent4j 2.1.0-39` + `libmpv 1.2.0` 制品 -> 验证 16KB ELF/APK 对齐与 Android 15 16KB AVD 运行 -> 验证 16 MiB Piece 跨文件读流与同套 libav 薄 JNI 自定义 AVIO 解码。
  * **核心 BT 与下载 MVP**：建工程 + 底部 Tab 骨架 + Room 核心表 + `TorrentCoordinator` 前台服务（IPv6、Tracker 补全、DHT 持久化、周期 `.fastresume` 原子快照、Android 15 6h 超时停服、**仅 Wi-Fi / 上传限速 / 下完停种**）+ 磁力/种子解析与实时诊断。
  * **边下边播与 10 帧预览**：Ktor CIO HTTP Range 206 流（会话票据 + 需求驱动窗口 + `seekGeneration` + 32 MiB 2 槽读回池）+ `libmpv` 播放（硬软解降级、手机手势、音频焦点、内封/本地 UTF-8 字幕）+ `PlatformPreviewBackend` 渐进抽帧（临时试看默认 32 MiB 预算、已固定下载不限预算、5 分钟安全总时限 + 25 秒无进展停滞检测、部分成功与复用切播）。
  * **首页与清理闭环**：首页下载书架 + `.nomedia` 隔离 + 存储清理（区分「清理数据」与「忘记任务」）+ 端到端强杀恢复验收路径（导入跨 Piece 多文件种子 -> 预览 -> 播放 -> 播放中转永久下载 -> 快速拖动后暂停 -> 杀进程重启恢复 -> 删除确认无残留）。
* **Phase 2（规则引擎、番号搜磁力、演员搜索与在线字幕）**
  * P2-00 方向清理：删除已有的网站在线播放、每日更新 / 榜单与关注演员代码，底部改 4 Tab，Room 升 version 3
  * 规则化多源引擎（远程 JSON 规则订阅与回滚、多候选域名内容签名测速、SSRF 防护、DoH、代理、WebView 过盾与访问模式降级、Coil 共用网络栈与 Referer）
  * 番号搜磁力：番号结果页（资料头 + 多站磁力汇总、按 infohash 去重、标来源），条目可预览、BT 边下边播、下载、分享；演员搜索 → 作品列表 → 按番号搜磁力
  * 在线字幕搜索与一键热加载（给本地与 BT 播放用；编码自动转 UTF-8 + `libass` 中文字体）
* **Phase 3（历史、分享生态与发布打磨）**
  * 观看历史（BT / 本地）续播打磨
  * 紧凑短磁力/口令二维码海报分享与多入口接收（`FileProvider` 只读分享、聊天压缩复扫验证、分享返回停留在原页）
  * 细节打磨（通知栏控制、可选 `FLAG_SECURE` 防截屏与生物识别/手势锁、Auto Backup 隐私核查、如需上架 Google Play 则完成 `targetSdk = 36` 验收）

---

## 第二部分 工程设计流程与踩坑规避

本部分基于与 Codex（`gpt-6.2-sol` / `high`）的两轮联合架构评审及 Maven 原生制品 ELF 静态核查沉淀而成，作为第一部分的强制实施细则。**后续编码必须严格遵守本部分中的不变量、状态流转与避坑条款，避免重复踩已知的坑。**

### 一、核心设计流程与状态机

#### 1. 统一所有权架构（Single-Owner Coordinator）

```mermaid
flowchart TD
    UI["Compose UI (4 Tab / 预览 / 播放 / 番号结果页)"] -->|"命令 & 订阅 StateFlow"| Coord["TorrentCoordinator (单进程串行调度器)"]
    Service["TorrentForegroundService (Android 生命周期 / 6h 超时 / 通知)"] <--> Coord
    Coord <--> DB["Room (5 张持久化表)"]
    Coord <--> LT["libtorrent4j SessionManager (唯一原生 handle 所有者)"]
    LT -->|"Alert 线程仅提取标量/立即拷贝缓冲"| Coord
    HTTP["Ktor CIO HTTP Range 206 流服务"] -->|"按需读取 (PieceReader)"| Coord
    Preview["预览引擎 (FramePreviewEngine / PlatformPreviewBackend)"] -->|"会话票据 + Range 206"| HTTP
    MPV["libmpv 播放器"] -->|"会话票据 + Range 206"| HTTP
```

**三条不可违背的架构红线**：
1. **一个种子在进程内永远最多只有一个原生 `TorrentHandle`**，所有添加、选文件、预览、流播、晋升、暂停、删除必须串行经过 `TorrentCoordinator`。
2. **原生 Alert 回调线程禁止做重操作**：回调内只提取标量、在借用内存有效期内拷贝所需字节到自有缓冲并投递事件；禁止在 Alert 线程里等待 Piece、读写 Room、关闭播放器或停引擎。
3. **文件落盘路径自始至终保持不变**：统一落在 App 专属真实目录 `<volume>/bt/<torrentId>/payload/`，同任务受管元数据（`.fastresume`、目录标记、已验证 `.torrent`）落在 `<volume>/bt/<torrentId>/meta/`。

---

#### 2. 三维状态模型（禁止用单一 status 枚举混在一起）

| 维度 | 取值 / 组成 | 所有者与持久化 |
| --- | --- | --- |
| **记录生命周期 (`lifecycle`)** | `ADDING → METADATA_PENDING → READY → DELETING → DELETED`（各阶段错误附 `errorCode` 与重试条件） | 持久化于 Room `torrents`，仅由 `TorrentCoordinator` 接收原生结果后推进 |
| **持久化意图 (`retention` + `userRunIntent`)** | `retention`: `EPHEMERAL`（临时） / `PINNED`（永久下载）<br>`userRunIntent`: `RUN` / `PAUSE`<br>另有每文件 `selectedForDownload` 与运行阻塞原因（缺盘 / 仅 Wi-Fi / 6h FGS 额度耗尽） | 持久化于 Room `torrents` & `torrent_files`；已选文件完成度由引擎校验状态计算 |
| **运行时引用 (`RuntimeRef`)** | 元数据等待者、预览作业、播放会话、HTTP 活跃响应（独立读引用直到 socket 与文件读取退出）、导出任务 | **仅存内存运行时**，均为可关闭句柄，进程冷启动时重建归零 |

---

#### 3. 六条核心端到端流程（关键不变量）

##### 流程 A：磁力 / `.torrent` 首次解析与解析提速
1. **哈希规范化与去重**：规范化输入哈希（v1 `btih` 统一转 20 字节二进制，v2 `btmh` 保留 32 字节完整二进制），在 `torrent_hash_aliases` 查重。若已存在同一别名且处于 `ADDING / METADATA_PENDING`，新入口直接复用同一个等待结果，**绝不重复 addTorrent**。
2. **统一所有权添加**：**禁用 `SessionManager.fetchMagnet()` 旁路**（上游实现会在内部临时添加并移除 torrent，破坏单一所有权）。统一经 `TorrentCoordinator` 以 `default_dont_download`（或锁定版本等效标记）添加磁力，保证 metadata 到达后 payload 保持关闭，直到用户确认选文件、开始预览或播放。
3. **四项解析提速与诊断机制（仅对非私有公开种子启用）**：
   * **自动补全活跃公共 Tracker（HTTP/HTTPS + UDP + IP 直连）**：内置并支持定期更新公共 Tracker 列表；为公开磁力自动注入 HTTP/HTTPS 与 UDP 双协议 Tracker，避免裸磁力无 Tracker 或运营商封锁 UDP 导致找不到 Peer。（私有种子严格遵守 BEP 27，**禁止**注入公共 Tracker。）
   * **后台常驻预热 + 持久化 DHT 路由表**：`TorrentForegroundService` 启动即从受管目录恢复 `dht_state` 并预热 DHT 节点，定时及正常退出时落盘保存，避免每次冷启动解析都从零爬 DHT；同时开启 IPv6、PEX、uTP/TCP 双栈、协议加密（PE/MSE）与 UPnP/NAT-PMP（按实测收益启用）。
   * **可选公共 Torrent 缓存兜底（显式开关 + 强哈希校验）**：当公开磁力走 P2P 超过设定阈值（如 6–8 秒）仍未拉到 metadata 时，若用户开启了该兜底选项，尝试按 `infoHash` 通过公共缓存接口直接 HTTP 拉取 `.torrent` 元数据以快速展示文件树；**必须校验返回 `.torrent` 的实际计算哈希与目标 `infoHash` 一致**后才可入库，并明确告知用户“拿到文件列表不代表有在线做种”。（私有种子严禁使用。）
   * **实时解析诊断面板**：解析弹窗实时展示「已连 DHT 节点数 / Tracker 状态（成功与失败数）/ 已发现 Peer 数」；超过设定超时（如 30–60 秒）时，**仅根据实际观测结果给出诊断提示**（例如“DHT=0 且 UDP Tracker 全超时：当前网络可能限制 UDP/P2P”或“DHT/Tracker 正常但暂未发现可用 Peer，建议切换网络或重试”），避免无限转圈，也不把网络超时武断断言为“死种”。
4. **Hybrid 元数据归并**：收到经验证的 hybrid（v1+v2）metadata 后，在同一个 Room 事务内完成别名归并，再开放文件树与后续调度。

##### 流程 B：10 帧抽帧预览（预算受控 + 部分成功）
1. 预览作业向 `TorrentCoordinator` 申请 `PreviewRef`（单作业执行，当前通过 `PlatformPreviewBackend` / `MediaMetadataRetriever` 经本地 HTTP Range 206 流抽帧；薄 JNI FFmpeg AVIO 方案留待后续 v8 PoC）。
2. 全作业预算与时限：总安全时限 **5 分钟（`PREVIEW_TIMEOUT_MS = 300_000`）+ 25 秒无新数据/无新帧停滞检测**；未加入下载的临时试看按本作业新增的**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途）；**已固定下载任务（`PINNED`）或用户显式放宽预算时**解除 32 MiB 与单块在途限制（所拉分片直接复用于正式下载）；已验证存在的 Piece 免费复用。
3. 预缓冲头尾索引到位后打开解码器，先解码本地已校验分片覆盖的采样点，再并发拉取剩余采样点按就绪顺序出图（上限 10 帧），使用去重防止长 GOP 重复帧。
4. 结束态明确区分「`N/10 · 已达试看流量上限`」与「`N/10 · 节点长时间无新分片/超时`」，主按钮引导「立即边下边播」并直接复用已拉取的 Piece；退出预览页仅释放 `PreviewRef`，**绝不直接删目录**。

##### 流程 C：直接播放（BT 边下边播 & 临时转永久下载）
1. 播放页向协调器申请 `PlaybackSession`，生成随机**会话票据**绑定 `(playbackSessionId, torrentId, fileIndex)`，允许同会话多次 HTTP Range 请求与重连（绝不使用一次性 Token）。
2. 调度策略：**取消固定 `2%+1%` 首尾抢片**；由容器实际读需求触发头/尾探测（独立小额探测预算），主播放采用「当前阻塞 Piece + 后续 1–3 个紧急 Piece + 按码率估算约 5–15 秒前向窗口（受字节和在途 Piece 上限约束）」。
3. 拖动进度条时，UI 合并预览（约 150–250 ms），松手提交新位置并递增 `seekGeneration`；仅撤销确定过期的旧需求，保留必要的头尾探测。
4. **播放中点「下载（转永久）」**：在 Room 事务内提交 `retention = PINNED` 与选中文件 -> 协调器重算现有 handle 的文件/Piece 优先级；由于 **`prioritize_files()` 会重置自定义 Piece 优先级**，切换后必须立即重放仍有效的流播滑动窗口与 deadline。整个过程**路径不变、URL 不变、播放不断流**。

##### 流程 D：暂停下载 vs 停止联网
* **暂停下载**：仅撤销永久下载的后台需求；若此时用户仍在播放，允许播放器继续拉取缺块，UI 明确提示「下载已暂停，播放仍在取片」。
* **停止联网 / 触发硬限制（仅 Wi-Fi 掉线、FGS 6h 到限等）**：撤销全部远端需求，只允许从已验证本地 Piece 读取；硬限制优先级高于播放和预览。

##### 流程 E：清理数据 vs 忘记任务 vs 临时自动淘汰
* **清理视频数据**：持久化 `lifecycle = DELETING` -> 封住新引用并撤销流票据 -> 取消预览/断开播放响应并等待全部读引用（含 HTTP socket 读引用）归零 -> 从引擎移除 torrent 并确认原生文件句柄已关闭 -> 删除 `payload/` 目录 -> 置为 `DELETED`（**保留 `torrents`、别名、文件行与观看历史**；日后重下复用原 `torrentId` 并递增 `storageGeneration`）。
* **忘记任务**：在清理数据完成后，显式物理删除 `torrents` 行并级联清除对应 BT 观看历史。
* **临时自动淘汰（LRU）**：仅选择 `retention = EPHEMERAL`、零运行时引用、无进行中晋升操作的记录，按**实际磁盘分配量**统计（非逻辑大小），通过与显式删除相同的串行待删除通道执行。

##### 流程 F：强杀后冷启动恢复对账
1. 冷启动优先扫描 Room 与受管目录标记（带 `torrentId` + `storageGeneration`）。
2. 对处于 `DELETING` 的任务继续完成清理；对未识别残留目录按标记与宽限期隔离处理，避免误删。
3. 对 `PINNED` 任务校验受管元数据与最后一份有效 `.fastresume`（丢弃 `storageGeneration` 不匹配的快照），以 Room 的 `userRunIntent` 覆盖原生临时暂停状态；快照损坏或卷缺失时安全降级为重检或标“存储卷不可用”。
4. 仅在重建完成且满足网络/前台条件后恢复下载；用户显式停止过的任务不自动偷偷重启。

---

### 二、Room 5 张核心表最小闭环 Schema

> 当前使用 schema 4（`btplayer-v4.db`），`followed_actors` 表与 `ONLINE` 命名空间已移除；`source_rules` 保留内置、订阅当前、订阅回滚三个槽位。

| 表名 | 主键 / 唯一约束 / 外键 | 关键字段与实现约束 |
| --- | --- | --- |
| `torrents` | `torrentId TEXT PK` | `lifecycle`、`retention` (`EPHEMERAL`/`PINNED`)、`userRunIntent` (`RUN`/`PAUSE`)、`storageVolumeId`、`storageGeneration` (INT)、`metadataRef`、`title`、`code`、`coverPath`、`createdAt`、`updatedAt`、`lastAccessAt`。实际保存路径由 `(storageVolumeId, torrentId)` 推导，`metadataRef` 指向受管目录内已验证元数据 |
| `torrent_hash_aliases` | `PK(hashKind, hashBytes)`<br>`UNIQUE(torrentId, hashKind)`<br>`FK(torrentId) → torrents` | `hashKind` (`V1`/`V2`)、`hashBytes BLOB`（v1 固定 20 字节、v2 固定 32 字节）。仅经验证的 hybrid metadata 允许将 v1 与 v2 绑定到同一 `torrentId` |
| `torrent_files` | `PK(torrentId, fileIndex)`<br>`FK(torrentId) → torrents` | `relativePath`、`sizeBytes`、`isPadding`、`selectedForDownload`。Piece 映射永远以引擎文件布局为准，已验证进度由引擎恢复 |
| `playback_history` | `mediaKey TEXT PK`<br>BT 项附加 `(torrentId, fileIndex)` 组合外键并建索引 | `mediaKey` 按 `BT:` / `LOCAL:` 加命名空间；本地记录稳定导入 ID 与持久化授权 URI；公共字段 `positionMs`、`durationMs?`、`title`、`coverPath?`、`updatedAt` |
| `source_rules` | `sourceId TEXT PK`（含发布方命名空间） | `enabled`、`originKind`、`subscriptionRef?`、`activeRevision`、`activeRuleJson`、`previousRevision?`、`previousRuleJson?`、`updatedAt`。校验通过后同事务切换版本并保留上一可用版本回滚；镜像域名变更沿用原 `sourceId` |

**DAO 事务铁律**：
* **Hybrid 归并必须走事务**：暂定身份确认为同一 hybrid 种子时，保留一个 `torrentId`，校验文件布局后再迁移别名与文件级记录（同文件历史按 `updatedAt` 保留较新者）；若发现布局冲突，保留现场待核对，禁止仅凭 `fileIndex` 强合。
* **清理 vs 忘记分离**：见流程 E，确保删除视频释放空间不会误抹用户的历史播放进度。
* **Auto Backup 审查**：在 `AndroidManifest.xml` 中配置 `dataExtractionRules` / `fullBackupContent`，禁止将隐私 Room 库、WebView Cookie、封面缓存与代理凭据静默备份到云端。

---

### 三、原生制品选型与读回缓冲池约束

已实测验证 Maven Central 制品（通过 Windows NDK `llvm-readelf` 检查 ARM64 与 x86_64 全部 ELF `LOAD` 段均为 `0x4000` 16KB 对齐）：
* `org.libtorrent4j:libtorrent4j:2.1.0-39` + `libtorrent4j-android-arm64:2.1.0-39` + `libtorrent4j-android-x86_64:2.1.0-39`
* 播放候选：`io.github.midasvo:libmpv:1.2.0`（其 `libmpv.so` 动态依赖同包内的 `libavcodec.so` / `libavformat.so` / `libavutil.so` / `libswscale.so` / `libc++_shared.so`；**注意**：该 AAR 未附头文件/Prefab，且发布方声明其原生制品为 **GPL-3.0-or-later**，分发前必须核对许可证兼容性）。

> Day 1–3 的执行动作与硬性验收门禁见 [PHASE1_PLAN.md](PHASE1_PLAN.md) §2。

**16 MiB Piece 读回缓冲池硬约束**：
* 进程级 **最多 2 个不同 Piece 的读回槽，总应用自有缓冲池上限 32 MiB**（播放优先，预览最多占 1 槽）。
* 同一 Piece 的多个并发 Range 请求共用一次 `read_piece` 读回。
* 槽位从预约起一直占用到最后一个消费者释放；即便请求被取消，也必须等迟到的 `ReadPieceAlert` 被接收或确认作废后再归还槽位；回调内复制所需数据后立即丢弃原生裸指针。

---

### 四、分模块踩坑与强制规避清单

#### 1. libtorrent4j、磁盘与 Android 后台生命周期

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **高频 Alert 或退出时偶发 SIGSEGV / NPE 崩溃** | `pop_alerts()` 返回的 Alert 及其内部成员在下一次调用后即失效；`ReadPieceAlert.bufferPtr()` 是原生裸指针，异步传进协程再读直接悬空 | 回调线程内只提取标量、受控拷贝所需切片到自有字节数组，绝不把借用对象或裸指针传出回调；高频进度 Alert 做节流合并，关键事件（删除/resume/读完成）保证可靠交付；核对 R8 keep 规则与停服顺序 |
| **磁盘显示 20 GB，播放器读到全零或跨文件串数据** | `storage_mode_sparse` 下文件逻辑长度远大于实际分配空间；v1 Piece 可跨文件，未选邻文件的边界字节可能落在 `.parts` part file 中 | 严格区分逻辑长度、已验证进度、实际磁盘分配量；读资格只认引擎取证，不认文件长度；禁止按文件名手删 `.parts`；预检外仍须捕获 `ENOSPC`/卷拔出 |
| **重启后进度回退、全盘重校验几分钟，或全部变暂停** | `save_resume_data()` 是异步请求；保存瞬间的临时暂停态会写进 resume；强杀时等所有 Alert 必超时 | 每个 handle 同时最多 1 个在途保存请求，合并后续 dirty；运行中定时快照 + 晋升/暂停时触发；收到成功 Alert 后在回调内序列化为自有字节，由 I/O 线程写同目录临时文件 + `fsync` + 原子重命名（保留上一份有效快照）；恢复时以 Room `userRunIntent` 覆盖原生临时暂停 |
| **特定 Android 15 设备安装成功，点播放直接闪退** | 16 KB 页大小涉及三层：所有传递 `.so` 的 ELF `LOAD` 对齐、APK 内未压缩 `.so` 的 16 KB ZIP 对齐、运行时 `mmap` 页大小假设 | AGP `>= 8.5.1` + NDK `>= r28`，检查包含 libmpv、libav、libtorrent4j、字幕/TLS/C++ 在内的全部 `.so`；必须同时通过 `llvm-readelf -lW`、`zipalign -v -c -P 16 4` 与真实 16 KB 环境运行测试 |
| **后台下载数小时后被系统强制杀服务** | Android 15 (`targetSdk >= 35`) 下 `dataSync` FGS 24 小时内累计上限 6 小时，`onTimeout()` 仅剩几秒停服窗口 | 依赖运行期定期快照而非停服瞬间补救；`onTimeout()` 内立即拒收新后台需求、记录系统暂停原因并及时 `stopSelf()`，允许恢复最多落后一份快照；仅在有实测收益的工作区间持有 `WifiLock`/`PartialWakeLock` 并确保异常路径释放 |
| **私有种子哈希外泄，或“仅 Wi-Fi”开启后仍走流量** | 公共 Tracker 补全、DHT/PEX/LSD、公共缓存查元数据都会对外广播哈希；OkHttp 的网络配置不管 libtorrent | 私有种子严格遵守 BEP 27，禁用公共 Tracker 补全/DHT/PEX/LSD 与公共缓存；仅 Wi-Fi 策略必须直接在 BT 引擎层拦截，并实测 Wi-Fi 断线、切蜂窝、VPN 场景；解析诊断只据实展示 DHT/Tracker/Peer 观察值，不武断把超时说成“死种” |

#### 2. 本地 HTTP Range 206 流与 `libmpv` 播放

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **播放偶发读到零字节、花屏或短读** | `piece_finished_alert` 发出瞬间 `have_piece()` 仍可能返回 `false`，直接读本地文件会读到未刷盘空洞 | 首版统一经引擎 `read_piece` + `ReadPieceAlert` 成功结果供流，按 `(torrentId, engineGeneration, pieceIndex)` 合并等待者；限制 2 槽 / 32 MiB 读回池防 OOM |
| **多文件种子开头/结尾或 >4 GiB 视频多吐/错位字节** | HTTP Range 是单文件局部偏移，v1 Piece 跨文件且末尾 Piece 可能不满；32 位整型会溢出 4 GiB；`map_file()` 面向 BT block | 全程 64 位计算，v1 用 `globalOffset = fileOffset + localOffset` 求 Piece 与片内偏移，单次读长严格钳制为 `min(请求剩余, 文件剩余, 引擎返回实际 Piece 剩余)`；v2/hybrid 尊重对齐与 padding 文件 |
| **能开播，一拖进度条就 401/403 断流** | 把鉴权 Token 做成一次性消费，或把暂缺 Piece 误当 EOF 返回 | 监听 `127.0.0.1` 随机端口，采用**会话级随机票据**（绑定会话与 `fileIndex`，允许同会话多次 Range 请求，不记入日志）；严格实现 RFC 9110（`GET`/`HEAD`、`200`/`206`/`416`、`bytes=N-M`/`N-`/`-S`）；缺片未发响应头前可回可重试错误，正文写出后仅中止流由播放器重连 |
| **连续拖动几下线程耗尽，或退出页面后台还在疯狂下** | 阻塞式服务器为每个连接开线程，协程取消未关底层 socket | 首选 **Ktor CIO** 挂起输出通道，叠加应用层连接数/活动响应/等待者/缓冲上限；等待 Piece 时释放调度锁与工作线程；响应取消或写超时立即注销等待者并关闭 socket |
| **尾部探测压死首帧，或连续拖动把旧 Piece 全下完** | 固定 `2%+1%` 抢片过大；任意偏移跳跃都被当成 seek；已发出的 peer 请求撤不回 | 拖动 UI 防抖 150–250 ms，松手推进 `seekGeneration`；只撤销过期需求，头尾探测单独小额度；联调 mpv `demuxer-max-bytes` 与 readahead 避免两层叠加缓存 |
| **有声无画、横竖屏切换黑屏，或 4K 软解卡死手机** | Surface 重建时机与播放器脱节；横竖屏重建 Activity 导致 `SurfaceView`/播放器断流；硬解在首帧前后失败；高码率 10-bit/4K 盲目软解撑爆 CPU/内存 | 播放页 Activity 配置 `android:configChanges="orientation\|screenSize\|screenLayout\|smallestScreenSize"` 避免旋屏重建销毁播放器；按 Surface 代次 attach/detach；已知位置至多做一次有界软解降级重开并保留音轨/字幕选择；4K/10-bit/HDR 建立能力边界，撑不住直接报错；Android 15 遵守前台/FGS 音频焦点规则，预览绝不抢音频焦点；左亮度/右音量/横滑快进手势须在屏幕左右边缘留出安全边距（如 `>= 24dp`），防止与全面屏侧滑返回冲突 |
| **外挂/在线字幕乱码、`.ass` 变方块，或解压字幕包引发安全隐患** | 社区中文字幕多为 GBK/GB18030/Big5/UTF-16；`libass` 缺中文字体；字幕站常返回 `.zip`/`.rar` 压缩包 | 抽象 `SubtitleProvider`（OpenSubtitles 官方 API + 规则型字幕源）；只支持 `.zip`（不做 `.rar`），下载压缩包时校验解压大小与规范化路径（严格防 Zip Slip 路径穿越）；自动探测编码统一转 UTF-8 并提供手动切编码兜底；为 `libass` 配置中文字体防豆腐块；字幕文件按 `(torrentId, fileIndex)` 或 `mediaKey` 绑定存储，随「忘记任务」一并清理，支持 ±0.5s 延迟与字号微调 |

#### 3. 多源规则、WebView 过盾与代理（磁力站 / 资料站 / 字幕源）

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **WebView 过完 Cloudflare 盾，OkHttp 拿 Cookie+UA 仍 403** | Cloudflare 绑定访客/设备与 JA3/JA4 TLS 指纹，`CookieManager` 也非完整可移植 CookieJar | 用 `cf-mitigated: challenge` 区分盾与普通 403；在源规则中分别声明 HTML / 封面允许的访问模式（OkHttp / WebView 浏览器会话 / 外部浏览器），允许各环节独立降级，不假定同步 `cf_clearance` 必通 |
| **切换一个源的代理，导致本地 `127.0.0.1` 流播也断掉** | `androidx.webkit.ProxyController` 进程全局生效且异步应用；Chromium SOCKS5 不支持用户名密码认证 | 检查 `PROXY_OVERRIDE` 并等待回调后加载；显式保留 loopback 绕过（实测 `127.0.0.1` 与 `::1`）；首版支持直连 / HTTP CONNECT / 无认证 SOCKS5，遇认证 SOCKS5+WebView 时提示或走受控本地 CONNECT 转接；本地播放流强制直连，远端强代理不静默回退直连 |
| **自动测速选出“最快的镜像”，点进去全是盾页或劫持页** | 只测 TCP/HTTP 响应耗时未校验页面内容；恶意规则可诱导 SSRF 或把凭据带到跳转域 | 测速必须同时校验页面内容签名/选择器；规则订阅校验来源并版本化保留上一份回滚；拒绝规则生成的 `file://`、loopback、链路本地与私网目标（SSRF 防护）；跨域重定向重建凭据；WebView 禁用多余文件访问与 JS bridge；日志脱敏 Cookie/签名 URL/代理口令 |
| **资料头 / 书架封面大面积裂图，或一次番号搜索被站点封 IP / 429** | 封面图校验 `Referer`/Cookie 或走代理但 Coil 用了默认客户端；一次番号搜索同时打多个磁力站与资料站，反复搜同一番号触发频率限制 | Coil 必须共用带代理/DoH/Cookie 的自定义 `OkHttpClient` 并按源站规则自动注入动态 `Referer`；多站并发设上限，单站失败或 429 只影响该站（按站退避），其余站结果照常显示；按番号缓存磁力与资料结果，短时间内不重复打同一页 |

#### 4. 10 帧预览

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **抽帧只读几十 KiB，实际流量烧掉上百 MiB** | 每次 seek 落在新 Piece 都会触发下载整块（16 MiB × 12 块 = 192 MiB） | 未加入下载的临时试看按本作业新增的**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途）；已固定下载任务或用户显式放宽时可不限预算；配合 5 分钟总安全时限与 25 秒无进展停滞检测 |
| **十个时间点抽出同一张图，或大容器半天不出首图** | 尾置 `moov`、缺失 MKV Cues / AVI 索引、系统 `MediaMetadataRetriever` 不支持 AVI/FLV/RMVB/部分 10-bit HEVC、长 GOP 关键帧稀疏 | 先预缓冲头尾索引片到位再打开解码器；先出本地已有分片画面再渐进补齐并去重；系统解码器不支持的容器明确提示原因并引导「直接播放」（`libmpv` 可正常播放） |
| **用户点返回取消预览，后台读流卡死不退出** | 取消 Kotlin 协程无法立即中断阻塞在 `MediaDataSource` / HTTP 中的同步读 | 统一单调时钟 deadline、25 秒停滞看门狗与取消信号；取消时主动关闭 `RangePreviewDataSource`、取消在途 OkHttp 请求并撤销本地票据；**缺片绝不返回 EOF**（仅逻辑文件尾返回 EOF）；确认解码器关闭后再释放引用 |

#### 5. 存储、权限、恢复与分享

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **用 SAF 选了下载目录，libtorrent 直接写不进去** | `content://` 文档树不是 POSIX 文件路径，可能不可 seek、可被撤销授权 | 下载与流播一律落在 App 专属真实文件系统目录（外部专属卷记录 `storageVolumeId`）；SAF 仅用于导入 `.torrent`/外挂字幕与完成后导出（处理空间双份占用、中途失败与权限撤销） |
| **用户拒绝通知权限后无法暂停/停止下载** | Android 13+ 拒绝 `POST_NOTIFICATIONS` 只隐藏通知栏，FGS 仍可运行 | 通知权限与任务启动解耦，App 内始终提供完整的暂停/恢复/停止控制入口 |
| **海报二维码经微信/QQ 压缩后完全扫不出来，或泄露私密种子凭据** | 完整磁力带几十个 Tracker 会把二维码撑到极密，且私有 Tracker 含 passkey | 二维码仅放**短磁力（保留 v1/v2 必要 `xt`，省略长 `dn` 与 Tracker 列表）**或版本化紧凑口令，留足静区并附可复制文本；私有种子默认禁止分享带凭据地址；海报经 `FileProvider` 只读分享，接收端校验后再由用户确认联网；API 29+ 剪贴板受限，始终保留显式粘贴按钮 |

---

## 第三部分 改进计划、长期约定与三方协作

### 1. 当前进度（12-11）
- **Phase 1（v1–v7）**：**已完成真机验收**（批次 1–3 均已结项并清理）；仅保留 `V7-27` / `V7-22` / `V7-18` / `V7-40` 等低优先/可选暂缓项，见 [PHASE1_PLAN.md](PHASE1_PLAN.md)。
- **Phase 2**：**批次 1 已实现部分全部真机验收通过**（`EngineJvmChecks` 120 项全绿）；遗留 `P2-29`（搜索可能搜不到，待排查改进）、`P2-13`（WebView 过盾阻塞待裁决）、`P2-27` 缺失资料站与部分磁力站规则，以及 [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md)（下载慢/预览/播放无画面专项修复）。批次 2（在线字幕）与批次 3（收尾）未开始，见 [PHASE2_PLAN.md](PHASE2_PLAN.md)。
- **Phase 3**：历史、分享生态与发布打磨（第一部分 §5）；关注演员已取消。

### 2. 必须长期记住的用户偏好与硬性约定
1. **分工方式**：**Codex (`gpt-6.2-sol`, `reasoningEffort=high`)** 负责后端引擎、原生 C/C++ 与底层存储/网络逻辑；**Antigravity** 负责前端 UI/ViewModel/Activity、进度调控、文档同步、资源处理与 APK 构建交付校验。**注意：当前用户 Codex 额度偏紧，每次下发 Codex 任务需精炼集中；若任一方额度耗尽，立刻暂停，把精确断点写在当前阶段 WORK 文件对应条目下，并更新当前阶段 PLAN 的「当前断点」（见本部分 §3 第 8 条）。**
2. **APK 交付路径与瘦身规则**：
   - 每次构建的测试 APK 直接输出到 **`D:\Antifravity_download\BTPlayer-debug.apk`**；
   - 仅打包真机 **`arm64-v8a`** 架构（不含 `x86_64`）。
3. **本机环境与测试设备**：
   - 本机无 Android Studio / 无 CMake / 无模拟器，使用 `ndk-build` (`Android.mk`)，用户直接拿 Debug APK 装真机测试。
   - `JAVA_HOME=D:\JDK17`，`ANDROID_HOME=D:\AndroidSDK`（`platforms/android-36`、`build-tools/35.0.0`、`ndk/29.0.13846066`、`platform-tools/adb.exe`），Gradle `8.14.3`。
   - 真机环境：vivo `PD2551`，Android 16 (API 36)，MediaTek MT6899 / Mali GPU，严格 Bionic `fdsan`。
   - Windows PowerShell 调用 Codex CLI 续跑多行 prompt 时，务必用管道 stdin：`\$prompt | codex exec resume <session_id> -m gpt-6.2-sol -c 'model_reasoning_effort="high"' --skip-git-repo-check -`。
4. **已定版产品决策（不再反复确认）**：
   - 底部 4 Tab（参考 `jm-tauri-darkmode` 风格，无收藏、无推荐、无榜单、无关注；用户 12-11 由 5 Tab 改为 4 Tab）：**首页（下载书架） / 搜索（番号搜磁力 + 演员搜索） / 历史 / 设置**；
   - **不做网站在线播放（用户 12-11）**：只做 BT 边下边播与本地播放；番号搜索直接进番号结果页（顶部资料头 + 多站磁力，按 infohash 去重并标来源）；在线字幕保留，给本地与 BT 播放用；关注演员整体取消；
   - **首页采用方案 A**：留「全部 / 下载中 / 已完成」3 栏；已清理本地文件的下载任务在「全部」下保留卡片并标 `已清理`，提供一键「恢复 / 恢复重新下载」；
   - **清理与历史解耦**：首页长按与「存储与缓存清理」只做单一动作「清理下载文件（释放磁盘，保留观看历史与恢复下载入口）」；观看历史在「历史」Tab 中支持**长按单条删除**与右上角**清空**；
   - **详情页文件展示**：默认只展示用户勾选的 `selectedForDownload` 文件，未勾选文件折叠在底部「未选择下载的文件 (N)」中（支持一键补选），且「导出到手机」严格只导出已选已完成文件；
   - **全局速度单位**：统一使用 **`MB/s`**（等宽两位小数，如 `1.45 MB/s`），避免宽度跳动与折行错位；
   - **解析页**：全屏独立页，开始解析后自动收起输入框，失败卡片带「继续重试」、`已连/已知 Peer` 计数及 DHT=0/VPN 提示；
   - **设置页**：「外观与播放显示」（合并外观模式、强调色与**沉浸式播放开关，默认关闭以保持系统导航键可见**）、「BT 下载与流量保护」、「网络、代理与 DoH」、「隐私与安全」全部默认折叠展示摘要；
   - **桌面图标**：已使用用户上传的动漫图生成 5 套 `mipmap-*` + Adaptive Icon 并写入 `AndroidManifest.xml`。
   - **卡顿标准（用户 12-10）**：跳转「卡一下」可以接受，不追求一点不卡；重点是不能「卡半天」。
   - **磁力输入容错与单视频打开方式（用户 12-11，U16 / U17）**：磁力输入框支持无前缀裸哈希自动补全、名称+磁力混排提取、多条磁力批量解析；单视频任务同样统一以文件树/详情页打开，不再跳过文件树直接进播放器。

### 3. 三方协作与审查规则（各阶段通用）
1. **文件分工**：每个阶段两份文件。`PHASEn_PLAN.md` 是条目的唯一事实来源（内容、负责人、依赖、状态、当前断点、验收标准）；`PHASEn_WORK.md` 放该阶段的全部三方往来（实现留言、审查意见、回复、断点、测速记录与日志分析），按条目分节，**三方审查只在各阶段的 WORK 文件里进行**。本文件只放跨阶段长期有效的设计、约定与路线。
2. **角色**：Codex = 引擎/原生/存储/网络实现；Antigravity = UI/ViewModel/设置/文档/打包交付；Claude = 计划与代码审查（每批合入前审 diff），经用户同意后可分担小的引擎改动以节省 Codex 额度。
3. **状态流转**：`待评审` → `已同意` → `进行中` → `待审查` → `待真机` → `完成`；决定不做的标 `搁置` 并写原因；需要用户决定的标 `待用户`。条目到「完成」后，从该阶段的 PLAN 和 WORK 里都删除（历史查 git）。
4. **留言格式**：写在该阶段 WORK 文件对应条目的小节下，例如 `> [审查·Claude 12-09] …`、`> [回复·Antigravity 12-09] …`、`> [实现·Codex 12-09] 改了哪些文件 / 怎么验证 / 结果`。不删别人的留言；结论变了就追加一条；状态变化同步改 PLAN 里的状态列。
5. **硬规则**：只改 `app/` 正式源码，不碰 `build/m2-isolated-gfffrx8y/` 副本；每批结束必须编译通过并写明验证方式；标【待验证】的改动必须带开关或回退路径。
6. **文件归属**（防止并行改同一文件）：Phase 1 如下；Phase 2 见 [PHASE2_PLAN.md](PHASE2_PLAN.md) §3.2。
   - Codex：`engine/**`、`app/src/main/cpp/**`、`Android.mk`。
   - Antigravity：`ui/**`、`PlayerActivity`、设置仓库（AppSettingsStore）、文档、gradle、打包。
   - 共享契约（`domain/**`、`core/model/**`）：谁改谁在条目下留言写明新增了什么字段，另一方再接。
7. **每批流程**：两边都标「待审查」后，用户叫 Claude 审 diff，意见写在 WORK 对应条目下；修完后 Antigravity 编译、打 APK 到 `D:\Antifravity_download\BTPlayer-debug.apk`；用户真机验收 → 「完成」。
8. **额度规则**：任一方额度耗尽，立刻停手，在 WORK 里正在做的条目下写明断点（改到哪个文件、哪一步、是否能编译），并更新该阶段 PLAN 的「当前断点」。

### 4. Codex 会话记录
- 架构与避坑两轮评审：`01a253d3-fdd5-7ae1-852f-b0fbf8ce9cc7`（已完成）
- Batch 1 工程与数据层：`01a25400-992f-72a1-8e3e-b8110f10a5eb`（已完成）
- **主力修复会话（v3 / v4 / v5 / v6 底层与原生）**：`01a254bc-f0a3-7ae2-b6e8-dc11cf886278`（空闲、干净，已完成 v6 全部 4 项底层引擎修改并通过编译与调度/Range/预算 JVM 验证；下次恢复额度后可直接 `resume`。V7-39/40 用这个会话做）
- Phase 2 批次 1 契约 / 1b / 步骤 2 会话：`01a25f82-707a-7281-92ff-0a4d1a363a3f`（已完成 1b 骨架、8 项返工及 P2-01/02/24）
- **Phase 2 方向清理与引擎会话（12-11 新开）**：`01a26331-17f2-7b03-802c-410839b2735f`（已完成 P2-00 方向清理、补丁 C/D 及批次 1 其余引擎与 UI 条目，除 P2-13 外）。

### 5. 跨阶段路线（v7 之后）与 v8 搁置
1. v7 全部真机通过后：打最终 APK 到 `D:\Antifravity_download\BTPlayer-debug.apk` 并推送 GitHub。
2. 可选远期增强：如果大视频 VBR 本地抽帧仍然猜偏、多拉分片，补 **MP4 `moov/stss` + MKV `Cues` 精确关键帧字节偏移映射**（已列入 v8 搁置项）。
3. **Phase 2**：制作计划、分工与验收清单见 [PHASE2_PLAN.md](PHASE2_PLAN.md)。共 3 批：批次 1 已实现部分均已真机验收通过（遗留 P2-29 搜索可能搜不到排查、P2-13 WebView 过盾阻塞、P2-27 缺失资料站）；批次 2 = 在线字幕（OpenSubtitles 官方 API + 规则型字幕源，只支持 zip，给本地与 BT 播放用）；批次 3 = 收尾（书架补封面可选等）。
4. **搁置到 v8**（收益低或需单独评估）：B7 本地服务端口恢复、B11 mpv closed 标志、B13 R8 keep 规则、M6 Tracker 列表更新器、M8 备用 DHT 引导节点、MP4/MKV 关键帧索引、libmpv 预览解码 PoC、Android 14+ 用户发起的数据传输作业。
