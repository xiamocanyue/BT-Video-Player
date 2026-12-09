# BT Player — 工程设计流程与踩坑规避手册

本文档基于与 Codex（`gpt-6.2-sol` / `high`）的两轮联合架构评审及 Maven 原生制品 ELF 静态核查沉淀而成，作为 [DESIGN.md](DESIGN.md) 的强制实施细则。**后续编码必须严格遵守本文档中的不变量、状态流转与避坑条款，避免重复踩已知的坑。**

---

## 一、核心设计流程与状态机

### 1. 统一所有权架构（Single-Owner Coordinator）

```mermaid
flowchart TD
    UI["Compose UI (5 Tab / 预览 / 播放 / 详情)"] -->|"命令 & 订阅 StateFlow"| Coord["TorrentCoordinator (单进程串行调度器)"]
    Service["TorrentForegroundService (Android 生命周期 / 6h 超时 / 通知)"] <--> Coord
    Coord <--> DB["Room (6 张持久化表)"]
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

### 2. 三维状态模型（禁止用单一 status 枚举混在一起）

| 维度 | 取值 / 组成 | 所有者与持久化 |
| --- | --- | --- |
| **记录生命周期 (`lifecycle`)** | `ADDING → METADATA_PENDING → READY → DELETING → DELETED`（各阶段错误附 `errorCode` 与重试条件） | 持久化于 Room `torrents`，仅由 `TorrentCoordinator` 接收原生结果后推进 |
| **持久化意图 (`retention` + `userRunIntent`)** | `retention`: `EPHEMERAL`（临时） / `PINNED`（永久下载）<br>`userRunIntent`: `RUN` / `PAUSE`<br>另有每文件 `selectedForDownload` 与运行阻塞原因（缺盘 / 仅 Wi-Fi / 6h FGS 额度耗尽） | 持久化于 Room `torrents` & `torrent_files`；已选文件完成度由引擎校验状态计算 |
| **运行时引用 (`RuntimeRef`)** | 元数据等待者、预览作业、播放会话、HTTP 活跃响应（独立读引用直到 socket 与文件读取退出）、导出任务 | **仅存内存运行时**，均为可关闭句柄，进程冷启动时重建归零 |

---

### 3. 六条核心端到端流程（关键不变量）

#### 流程 A：磁力 / `.torrent` 首次解析与解析提速
1. **哈希规范化与去重**：规范化输入哈希（v1 `btih` 统一转 20 字节二进制，v2 `btmh` 保留 32 字节完整二进制），在 `torrent_hash_aliases` 查重。若已存在同一别名且处于 `ADDING / METADATA_PENDING`，新入口直接复用同一个等待结果，**绝不重复 addTorrent**。
2. **统一所有权添加**：**禁用 `SessionManager.fetchMagnet()` 旁路**（上游实现会在内部临时添加并移除 torrent，破坏单一所有权）。统一经 `TorrentCoordinator` 以 `default_dont_download`（或锁定版本等效标记）添加磁力，保证 metadata 到达后 payload 保持关闭，直到用户确认选文件、开始预览或播放。
3. **四项解析提速与诊断机制（仅对非私有公开种子启用）**：
   * **自动补全活跃公共 Tracker（HTTP/HTTPS + UDP + IP 直连）**：内置并支持定期更新公共 Tracker 列表；为公开磁力自动注入 HTTP/HTTPS 与 UDP 双协议 Tracker，避免裸磁力无 Tracker 或运营商封锁 UDP 导致找不到 Peer。（私有种子严格遵守 BEP 27，**禁止**注入公共 Tracker。）
   * **后台常驻预热 + 持久化 DHT 路由表**：`TorrentForegroundService` 启动即从受管目录恢复 `dht_state` 并预热 DHT 节点，定时及正常退出时落盘保存，避免每次冷启动解析都从零爬 DHT；同时开启 IPv6、PEX、uTP/TCP 双栈、协议加密（PE/MSE）与 UPnP/NAT-PMP（按实测收益启用）。
   * **可选公共 Torrent 缓存兜底（显式开关 + 强哈希校验）**：当公开磁力走 P2P 超过设定阈值（如 6–8 秒）仍未拉到 metadata 时，若用户开启了该兜底选项，尝试按 `infoHash` 通过公共缓存接口直接 HTTP 拉取 `.torrent` 元数据以快速展示文件树；**必须校验返回 `.torrent` 的实际计算哈希与目标 `infoHash` 一致**后才可入库，并明确告知用户“拿到文件列表不代表有在线做种”。（私有种子严禁使用。）
   * **实时解析诊断面板**：解析弹窗实时展示「已连 DHT 节点数 / Tracker 状态（成功与失败数）/ 已发现 Peer 数」；超过设定超时（如 30–60 秒）时，**仅根据实际观测结果给出诊断提示**（例如“DHT=0 且 UDP Tracker 全超时：当前网络可能限制 UDP/P2P”或“DHT/Tracker 正常但暂未发现可用 Peer，建议切换网络或重试”），避免无限转圈，也不把网络超时武断断言为“死种”。
4. **Hybrid 元数据归并**：收到经验证的 hybrid（v1+v2）metadata 后，在同一个 Room 事务内完成别名归并，再开放文件树与后续调度。

#### 流程 B：10 帧抽帧预览（预算受控 + 部分成功）
1. 预览作业向 `TorrentCoordinator` 申请 `PreviewRef`（单作业执行，当前通过 `PlatformPreviewBackend` / `MediaMetadataRetriever` 经本地 HTTP Range 206 流抽帧；薄 JNI FFmpeg AVIO 方案留待后续 v8 PoC）。
2. 全作业预算与时限：总安全时限 **5 分钟（`PREVIEW_TIMEOUT_MS = 300_000`）+ 25 秒无新数据/无新帧停滞检测**；未加入下载的临时试看按本作业新增的**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途）；**已固定下载任务（`PINNED`）或用户显式放宽预算时**解除 32 MiB 与单块在途限制（所拉分片直接复用于正式下载）；已验证存在的 Piece 免费复用。
3. 预缓冲头尾索引到位后打开解码器，先解码本地已校验分片覆盖的采样点，再并发拉取剩余采样点按就绪顺序出图（上限 10 帧），使用去重防止长 GOP 重复帧。
4. 结束态明确区分「`N/10 · 已达试看流量上限`」与「`N/10 · 节点长时间无新分片/超时`」，主按钮引导「立即边下边播」并直接复用已拉取的 Piece；退出预览页仅释放 `PreviewRef`，**绝不直接删目录**。

#### 流程 C：直接播放（BT 边下边播 & 临时转永久下载）
1. 播放页向协调器申请 `PlaybackSession`，生成随机**会话票据**绑定 `(playbackSessionId, torrentId, fileIndex)`，允许同会话多次 HTTP Range 请求与重连（绝不使用一次性 Token）。
2. 调度策略：**取消固定 `2%+1%` 首尾抢片**；由容器实际读需求触发头/尾探测（独立小额探测预算），主播放采用「当前阻塞 Piece + 后续 1–3 个紧急 Piece + 按码率估算约 5–15 秒前向窗口（受字节和在途 Piece 上限约束）」。
3. 拖动进度条时，UI 合并预览（约 150–250 ms），松手提交新位置并递增 `seekGeneration`；仅撤销确定过期的旧需求，保留必要的头尾探测。
4. **播放中点「下载（转永久）」**：在 Room 事务内提交 `retention = PINNED` 与选中文件 -> 协调器重算现有 handle 的文件/Piece 优先级；由于 **`prioritize_files()` 会重置自定义 Piece 优先级**，切换后必须立即重放仍有效的流播滑动窗口与 deadline。整个过程**路径不变、URL 不变、播放不断流**。

#### 流程 D：暂停下载 vs 停止联网
* **暂停下载**：仅撤销永久下载的后台需求；若此时用户仍在播放，允许播放器继续拉取缺块，UI 明确提示「下载已暂停，播放仍在取片」。
* **停止联网 / 触发硬限制（仅 Wi-Fi 掉线、FGS 6h 到限等）**：撤销全部远端需求，只允许从已验证本地 Piece 读取；硬限制优先级高于播放和预览。

#### 流程 E：清理数据 vs 忘记任务 vs 临时自动淘汰
* **清理视频数据**：持久化 `lifecycle = DELETING` -> 封住新引用并撤销流票据 -> 取消预览/断开播放响应并等待全部读引用（含 HTTP socket 读引用）归零 -> 从引擎移除 torrent 并确认原生文件句柄已关闭 -> 删除 `payload/` 目录 -> 置为 `DELETED`（**保留 `torrents`、别名、文件行与观看历史**；日后重下复用原 `torrentId` 并递增 `storageGeneration`）。
* **忘记任务**：在清理数据完成后，显式物理删除 `torrents` 行并级联清除对应 BT 观看历史。
* **临时自动淘汰（LRU）**：仅选择 `retention = EPHEMERAL`、零运行时引用、无进行中晋升操作的记录，按**实际磁盘分配量**统计（非逻辑大小），通过与显式删除相同的串行待删除通道执行。

#### 流程 F：强杀后冷启动恢复对账
1. 冷启动优先扫描 Room 与受管目录标记（带 `torrentId` + `storageGeneration`）。
2. 对处于 `DELETING` 的任务继续完成清理；对未识别残留目录按标记与宽限期隔离处理，避免误删。
3. 对 `PINNED` 任务校验受管元数据与最后一份有效 `.fastresume`（丢弃 `storageGeneration` 不匹配的快照），以 Room 的 `userRunIntent` 覆盖原生临时暂停状态；快照损坏或卷缺失时安全降级为重检或标“存储卷不可用”。
4. 仅在重建完成且满足网络/前台条件后恢复下载；用户显式停止过的任务不自动偷偷重启。

---

## 二、Room 6 张核心表最小闭环 Schema

| 表名 | 主键 / 唯一约束 / 外键 | 关键字段与实现约束 |
| --- | --- | --- |
| `torrents` | `torrentId TEXT PK` | `lifecycle`、`retention` (`EPHEMERAL`/`PINNED`)、`userRunIntent` (`RUN`/`PAUSE`)、`storageVolumeId`、`storageGeneration` (INT)、`metadataRef`、`title`、`code`、`coverPath`、`createdAt`、`updatedAt`、`lastAccessAt`。实际保存路径由 `(storageVolumeId, torrentId)` 推导，`metadataRef` 指向受管目录内已验证元数据 |
| `torrent_hash_aliases` | `PK(hashKind, hashBytes)`<br>`UNIQUE(torrentId, hashKind)`<br>`FK(torrentId) → torrents` | `hashKind` (`V1`/`V2`)、`hashBytes BLOB`（v1 固定 20 字节、v2 固定 32 字节）。仅经验证的 hybrid metadata 允许将 v1 与 v2 绑定到同一 `torrentId` |
| `torrent_files` | `PK(torrentId, fileIndex)`<br>`FK(torrentId) → torrents` | `relativePath`、`sizeBytes`、`isPadding`、`selectedForDownload`。Piece 映射永远以引擎文件布局为准，已验证进度由引擎恢复 |
| `playback_history` | `mediaKey TEXT PK`<br>BT 项附加 `(torrentId, fileIndex)` 组合外键并建索引 | `mediaKey` 按 `BT:` / `LOCAL:` / `ONLINE:` 加命名空间；本地记录稳定导入 ID 与持久化授权 URI；在线记录 `(sourceId, stableMediaId)`（含分集标识）；公共字段 `positionMs`、`durationMs?`、`title`、`coverPath?`、`updatedAt`。在线续播必须重新解析签名 URL |
| `followed_actors` | `PK(sourceId, actorKey)` | `actorKey` 优先取站点稳定 ID（无 ID 时用规范化作者页标识）、`displayName`、`profileRef`、`avatarRef?`、`lastSeenReleaseId?`（用户已读）、`latestObservedReleaseId?`（最近刷到）、`lastCheckedAt?`。**双发布 ID 分离**，避免后台刷新自动清掉 `NEW` |
| `source_rules` | `sourceId TEXT PK`（含发布方命名空间） | `enabled`、`originKind`、`subscriptionRef?`、`activeRevision`、`activeRuleJson`、`previousRevision?`、`previousRuleJson?`、`updatedAt`。校验通过后同事务切换版本并保留上一可用版本回滚；镜像域名变更沿用原 `sourceId` |

**DAO 事务铁律**：
* **Hybrid 归并必须走事务**：暂定身份确认为同一 hybrid 种子时，保留一个 `torrentId`，校验文件布局后再迁移别名与文件级记录（同文件历史按 `updatedAt` 保留较新者）；若发现布局冲突，保留现场待核对，禁止仅凭 `fileIndex` 强合。
* **清理 vs 忘记分离**：见流程 E，确保删除视频释放空间不会误抹用户的历史播放进度。
* **Auto Backup 审查**：在 `AndroidManifest.xml` 中配置 `dataExtractionRules` / `fullBackupContent`，禁止将隐私 Room 库、WebView Cookie、封面缓存与代理凭据静默备份到云端。

---

## 三、Windows 11 Phase 1 Day 1–3 原生制品与验证门禁

已实测验证 Maven Central 制品（通过 Windows NDK `llvm-readelf` 检查 ARM64 与 x86_64 全部 ELF `LOAD` 段均为 `0x4000` 16KB 对齐）：
* `org.libtorrent4j:libtorrent4j:2.1.0-39` + `libtorrent4j-android-arm64:2.1.0-39` + `libtorrent4j-android-x86_64:2.1.0-39`
* 播放候选：`io.github.midasvo:libmpv:1.2.0`（其 `libmpv.so` 动态依赖同包内的 `libavcodec.so` / `libavformat.so` / `libavutil.so` / `libswscale.so` / `libc++_shared.so`；**注意**：该 AAR 未附头文件/Prefab，且发布方声明其原生制品为 **GPL-3.0-or-later**，分发前必须核对许可证兼容性）。

| 阶段 | 执行动作与硬性验收门禁 |
| --- | --- |
| **Day 1：锁定制品** | 在 Gradle 中锁定上述版本；核查所有传递依赖的 `.so` 列表，**禁止使用 `pickFirst` 随机丢弃同名 `libc++_shared.so`**；同步冻结 AGP（`>= 8.5.1`）、NDK（`>= r28`）与目标 ABI（`arm64-v8a` + 开发期 `x86_64`）。 |
| **Day 2：验最终 APK 与 16KB 运行** | 构建最小 release APK，逐个检查 `lib/<abi>/*.so` 的 ELF `LOAD` 对齐，并执行 `zipalign -v -c -P 16 4` 验收通过。在 Windows x64 上启动 Android 15 **16 KB x86_64 AVD**（`adb shell getconf PAGE_SIZE` 确认为 `16384`），跑通 libtorrent 会话启停、mpv 本地播放、loopback Range seek 与销毁；另在 ARM64 真机验硬解、API 29 4KB 环境验加载与播放。 |
| **Day 3：验大 Piece 读流与薄 JNI 链接** | 用可控的 **16 MiB Piece 跨文件种子**验证 `ReadPieceAlert` 读回、切片、取消与内存峰值；并行用对应版本的匹配 FFmpeg 头文件链接同一套 libav，跑通一次薄 JNI 自定义 `AVIOContext` 解码。**仅当许可证与分发目标冲突、拿不到匹配头文件、所需 ABI/解码器缺失或实测失败时，才在 WSL2 / Linux CI 切对应组件自编译。** |

**16 MiB Piece 读回缓冲池硬约束**：
* 进程级 **最多 2 个不同 Piece 的读回槽，总应用自有缓冲池上限 32 MiB**（播放优先，预览最多占 1 槽）。
* 同一 Piece 的多个并发 Range 请求共用一次 `read_piece` 读回。
* 槽位从预约起一直占用到最后一个消费者释放；即便请求被取消，也必须等迟到的 `ReadPieceAlert` 被接收或确认作废后再归还槽位；回调内复制所需数据后立即丢弃原生裸指针。

---

## 四、分模块踩坑与强制规避清单

### 1. libtorrent4j、磁盘与 Android 后台生命周期

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **高频 Alert 或退出时偶发 SIGSEGV / NPE 崩溃** | `pop_alerts()` 返回的 Alert 及其内部成员在下一次调用后即失效；`ReadPieceAlert.bufferPtr()` 是原生裸指针，异步传进协程再读直接悬空 | 回调线程内只提取标量、受控拷贝所需切片到自有字节数组，绝不把借用对象或裸指针传出回调；高频进度 Alert 做节流合并，关键事件（删除/resume/读完成）保证可靠交付；核对 R8 keep 规则与停服顺序 |
| **磁盘显示 20 GB，播放器读到全零或跨文件串数据** | `storage_mode_sparse` 下文件逻辑长度远大于实际分配空间；v1 Piece 可跨文件，未选邻文件的边界字节可能落在 `.parts` part file 中 | 严格区分逻辑长度、已验证进度、实际磁盘分配量；读资格只认引擎取证，不认文件长度；禁止按文件名手删 `.parts`；预检外仍须捕获 `ENOSPC`/卷拔出 |
| **重启后进度回退、全盘重校验几分钟，或全部变暂停** | `save_resume_data()` 是异步请求；保存瞬间的临时暂停态会写进 resume；强杀时等所有 Alert 必超时 | 每个 handle 同时最多 1 个在途保存请求，合并后续 dirty；运行中定时快照 + 晋升/暂停时触发；收到成功 Alert 后在回调内序列化为自有字节，由 I/O 线程写同目录临时文件 + `fsync` + 原子重命名（保留上一份有效快照）；恢复时以 Room `userRunIntent` 覆盖原生临时暂停 |
| **特定 Android 15 设备安装成功，点播放直接闪退** | 16 KB 页大小涉及三层：所有传递 `.so` 的 ELF `LOAD` 对齐、APK 内未压缩 `.so` 的 16 KB ZIP 对齐、运行时 `mmap` 页大小假设 | AGP `>= 8.5.1` + NDK `>= r28`，检查包含 libmpv、libav、libtorrent4j、字幕/TLS/C++ 在内的全部 `.so`；必须同时通过 `llvm-readelf -lW`、`zipalign -v -c -P 16 4` 与真实 16 KB 环境运行测试 |
| **后台下载数小时后被系统强制杀服务** | Android 15 (`targetSdk >= 35`) 下 `dataSync` FGS 24 小时内累计上限 6 小时，`onTimeout()` 仅剩几秒停服窗口 | 依赖运行期定期快照而非停服瞬间补救；`onTimeout()` 内立即拒收新后台需求、记录系统暂停原因并及时 `stopSelf()`，允许恢复最多落后一份快照；仅在有实测收益的工作区间持有 `WifiLock`/`PartialWakeLock` 并确保异常路径释放 |
| **私有种子哈希外泄，或“仅 Wi-Fi”开启后仍走流量** | 公共 Tracker 补全、DHT/PEX/LSD、公共缓存查元数据都会对外广播哈希；OkHttp 的网络配置不管 libtorrent | 私有种子严格遵守 BEP 27，禁用公共 Tracker 补全/DHT/PEX/LSD 与公共缓存；仅 Wi-Fi 策略必须直接在 BT 引擎层拦截，并实测 Wi-Fi 断线、切蜂窝、VPN 场景；解析诊断只据实展示 DHT/Tracker/Peer 观察值，不武断把超时说成“死种” |

### 2. 本地 HTTP Range 206 流与 `libmpv` 播放

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **播放偶发读到零字节、花屏或短读** | `piece_finished_alert` 发出瞬间 `have_piece()` 仍可能返回 `false`，直接读本地文件会读到未刷盘空洞 | 首版统一经引擎 `read_piece` + `ReadPieceAlert` 成功结果供流，按 `(torrentId, engineGeneration, pieceIndex)` 合并等待者；限制 2 槽 / 32 MiB 读回池防 OOM |
| **多文件种子开头/结尾或 >4 GiB 视频多吐/错位字节** | HTTP Range 是单文件局部偏移，v1 Piece 跨文件且末尾 Piece 可能不满；32 位整型会溢出 4 GiB；`map_file()` 面向 BT block | 全程 64 位计算，v1 用 `globalOffset = fileOffset + localOffset` 求 Piece 与片内偏移，单次读长严格钳制为 `min(请求剩余, 文件剩余, 引擎返回实际 Piece 剩余)`；v2/hybrid 尊重对齐与 padding 文件 |
| **能开播，一拖进度条就 401/403 断流** | 把鉴权 Token 做成一次性消费，或把暂缺 Piece 误当 EOF 返回 | 监听 `127.0.0.1` 随机端口，采用**会话级随机票据**（绑定会话与 `fileIndex`，允许同会话多次 Range 请求，不记入日志）；严格实现 RFC 9110（`GET`/`HEAD`、`200`/`206`/`416`、`bytes=N-M`/`N-`/`-S`）；缺片未发响应头前可回可重试错误，正文写出后仅中止流由播放器重连 |
| **连续拖动几下线程耗尽，或退出页面后台还在疯狂下** | 阻塞式服务器为每个连接开线程，协程取消未关底层 socket | 首选 **Ktor CIO** 挂起输出通道，叠加应用层连接数/活动响应/等待者/缓冲上限；等待 Piece 时释放调度锁与工作线程；响应取消或写超时立即注销等待者并关闭 socket |
| **尾部探测压死首帧，或连续拖动把旧 Piece 全下完** | 固定 `2%+1%` 抢片过大；任意偏移跳跃都被当成 seek；已发出的 peer 请求撤不回 | 拖动 UI 防抖 150–250 ms，松手推进 `seekGeneration`；只撤销过期需求，头尾探测单独小额度；联调 mpv `demuxer-max-bytes` 与 readahead 避免两层叠加缓存 |
| **有声无画、横竖屏切换黑屏，或 4K 软解卡死手机** | Surface 重建时机与播放器脱节；横竖屏重建 Activity 导致 `SurfaceView`/播放器断流；硬解在首帧前后失败；高码率 10-bit/4K 盲目软解撑爆 CPU/内存 | 播放页 Activity 配置 `android:configChanges="orientation\|screenSize\|screenLayout\|smallestScreenSize"` 避免旋屏重建销毁播放器；按 Surface 代次 attach/detach；已知位置至多做一次有界软解降级重开并保留音轨/字幕选择；4K/10-bit/HDR 建立能力边界，撑不住直接报错；Android 15 遵守前台/FGS 音频焦点规则，预览绝不抢音频焦点；左亮度/右音量/横滑快进手势须在屏幕左右边缘留出安全边距（如 `>= 24dp`），防止与全面屏侧滑返回冲突 |
| **外挂/在线字幕乱码、`.ass` 变方块，或解压字幕包引发安全隐患** | 社区中文字幕多为 GBK/GB18030/Big5/UTF-16；`libass` 缺中文字体；字幕站常返回 `.zip`/`.rar` 压缩包 | 抽象 `SubtitleProvider`（番号优先 SubtitleCat，常规影视 OpenSubtitles/字幕库）；下载压缩包时校验解压大小与规范化路径（严格防 Zip Slip 路径穿越）；自动探测编码统一转 UTF-8 并提供手动切编码兜底；为 `libass` 配置中文字体防豆腐块；字幕文件按 `(torrentId, fileIndex)` 或 `mediaKey` 绑定存储，随「忘记任务」一并清理，支持 ±0.5s 延迟与字号微调 |

### 3. 在线 HLS、多源规则、WebView 过盾与代理

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **主 `.m3u8` 200 OK，真正播放时分片或密钥 403** | 变体、分片、音轨、`EXT-X-KEY`、`EXT-X-MAP` 常跨域或需特殊代理/Header，且 `libmpv` 网络栈不走 OkHttp | 简单授权源按播放会话配置 UA/Referer/域限定 Cookie，保持 TLS 校验证书开启；需严格复用 OkHttp 代理/DoH/授权时，为受支持 HLS 源建立受控本地网关（逐层改写为不透明本地 ID、校验重定向目标与凭据域，拒收任意上游 URL）；不支持的 DRM/挑战直接降级浏览器打开或报不支持 |
| **WebView 过完 Cloudflare 盾，OkHttp 拿 Cookie+UA 仍 403** | Cloudflare 绑定访客/设备与 JA3/JA4 TLS 指纹，`CookieManager` 也非完整可移植 CookieJar | 用 `cf-mitigated: challenge` 区分盾与普通 403；在源规则中分别声明 HTML / 封面 / 媒体允许的访问模式（OkHttp / WebView 浏览器会话 / 外部浏览器），允许各环节独立降级，不假定同步 `cf_clearance` 必通 |
| **切换一个源的代理，导致本地 `127.0.0.1` 流播也断掉** | `androidx.webkit.ProxyController` 进程全局生效且异步应用；Chromium SOCKS5 不支持用户名密码认证 | 检查 `PROXY_OVERRIDE` 并等待回调后加载；显式保留 loopback 绕过（实测 `127.0.0.1` 与 `::1`）；首版支持直连 / HTTP CONNECT / 无认证 SOCKS5，遇认证 SOCKS5+WebView 时提示或走受控本地 CONNECT 转接；本地播放流强制直连，远端强代理不静默回退直连 |
| **自动测速选出“最快的镜像”，点进去全是盾页或劫持页** | 只测 TCP/HTTP 响应耗时未校验页面内容；恶意规则可诱导 SSRF 或把凭据带到跳转域 | 测速必须同时校验页面内容签名/选择器；规则订阅校验来源并版本化保留上一份回滚；拒绝规则生成的 `file://`、loopback、链路本地与私网目标（SSRF 防护）；跨域重定向重建凭据；WebView 禁用多余文件访问与 JS bridge；日志脱敏 Cookie/签名 URL/代理口令 |
| **榜单/书架封面大面积裂图，或刷新关注演员瞬间被封 IP / 429** | 封面图校验 `Referer`/Cookie 或走代理但 Coil 用了默认客户端；关注几十个演员并发全发触发站点频率限制 | Coil 必须共用带代理/DoH/Cookie 的自定义 `OkHttpClient` 并按源站规则自动注入动态 `Referer`；关注演员批量刷新严格限低并发（`<= 2`）+ 随机短间隔退避 + 冷却周期（如 6 小时内不重复打同一页） |

### 4. 10 帧预览

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **抽帧只读几十 KiB，实际流量烧掉上百 MiB** | 每次 seek 落在新 Piece 都会触发下载整块（16 MiB × 12 块 = 192 MiB） | 未加入下载的临时试看按本作业新增的**唯一缺失整 Piece** 预扣预算（默认 32 MiB，大 Piece `>= 8 MiB` 最多 1 块在途）；已固定下载任务或用户显式放宽时可不限预算；配合 5 分钟总安全时限与 25 秒无进展停滞检测 |
| **十个时间点抽出同一张图，或大容器半天不出首图** | 尾置 `moov`、缺失 MKV Cues / AVI 索引、系统 `MediaMetadataRetriever` 不支持 AVI/FLV/RMVB/部分 10-bit HEVC、长 GOP 关键帧稀疏 | 先预缓冲头尾索引片到位再打开解码器；先出本地已有分片画面再渐进补齐并去重；系统解码器不支持的容器明确提示原因并引导「直接播放」（`libmpv` 可正常播放） |
| **用户点返回取消预览，后台读流卡死不退出** | 取消 Kotlin 协程无法立即中断阻塞在 `MediaDataSource` / HTTP 中的同步读 | 统一单调时钟 deadline、25 秒停滞看门狗与取消信号；取消时主动关闭 `RangePreviewDataSource`、取消在途 OkHttp 请求并撤销本地票据；**缺片绝不返回 EOF**（仅逻辑文件尾返回 EOF）；确认解码器关闭后再释放引用 |

### 5. 存储、权限、恢复与分享

| 踩坑现象 | 根因 | 强制规避方案 |
| --- | --- | --- |
| **用 SAF 选了下载目录，libtorrent 直接写不进去** | `content://` 文档树不是 POSIX 文件路径，可能不可 seek、可被撤销授权 | 下载与流播一律落在 App 专属真实文件系统目录（外部专属卷记录 `storageVolumeId`）；SAF 仅用于导入 `.torrent`/外挂字幕与完成后导出（处理空间双份占用、中途失败与权限撤销） |
| **用户拒绝通知权限后无法暂停/停止下载** | Android 13+ 拒绝 `POST_NOTIFICATIONS` 只隐藏通知栏，FGS 仍可运行 | 通知权限与任务启动解耦，App 内始终提供完整的暂停/恢复/停止控制入口 |
| **海报二维码经微信/QQ 压缩后完全扫不出来，或泄露私密种子凭据** | 完整磁力带几十个 Tracker 会把二维码撑到极密，且私有 Tracker 含 passkey | 二维码仅放**短磁力（保留 v1/v2 必要 `xt`，省略长 `dn` 与 Tracker 列表）**或版本化紧凑口令，留足静区并附可复制文本；私有种子默认禁止分享带凭据地址；海报经 `FileProvider` 只读分享，接收端校验后再由用户确认联网；API 29+ 剪贴板受限，始终保留显式粘贴按钮 |

---

## 五、Phase 1 首个端到端验收闭环（必须先于 UI 堆砌跑通）

在投入精力做完整 5 Tab 样式、规则订阅与分享海报前，Phase 1 必须先在 **Android 15 16 KB 环境 + 至少一台 ARM64 真机** 上跑通以下单一完整路径：

> **导入跨 Piece 多文件种子 → 拉取 metadata（验证无 payload 抢跑）→ 打开 10 帧预览（验证 32 MiB 预算与取消释放）→ 直接开始边下边播 → 播放过程中点击转永久下载（验证不断流、路径不变）→ 连续快速拖动进度条后点暂停下载 → 强杀进程并冷启动重启（验证状态与进度正确恢复）→ 执行删除（验证读引用归零、无残留目录与孤儿文件）。**
