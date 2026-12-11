# BT Player — Phase 2 制作计划与执行计划

> **状态**：已同意（用户 12-10 答复 §0）。U1 已核对，12-10 用户追加 U6–U9（§0），批次 1 已开工。
> **当前断点（12-11）**：补丁 D 待 Claude 审查
> **步骤 1b 返工状态**：待审查
> **范围依据**：[DESIGN.md](DESIGN.md) 第一部分 §2、§5 的 Phase 2；避坑条款以 DESIGN.md 第二部分 §四 的「3. 在线 HLS、多源规则、WebView 过盾与代理」表，以及「2. 本地 HTTP Range 206 流与 `libmpv` 播放」表里的字幕一行为准。
> **文件关系**：本文件放条目、负责人、依赖、状态和执行计划；实现留言、三方审查、共享契约变更和断点写在 [PHASE2_WORK.md](PHASE2_WORK.md) 对应条目下（格式与状态流转见 DESIGN.md 第三部分 §3）。条目真机通过后从两份文件删除，历史查 git。
> **条目编号**：`P2-xx`（Phase 3 的用 `P3-xx`）。状态：`待评审` → `已同意` → `进行中` → `待审查` → `待真机` → `完成`；`待用户` / `搁置` 同 DESIGN.md 第三部分 §3。

---

## 0. 用户决定（12-10）
| 编号 | 问题 | 用户决定 | 落实 |
| --- | --- | --- | --- |
| U1 | 内置规则放哪些源 | **复用 GitHub 上现成的开源规则** | **12-10 已核对**（详见 PHASE2_WORK.md「U1」）：内置 KazumiRules（MIT，在线流，XPath）；番号 / 榜单源按 metatube-sdk-go（Apache-2.0）手工转写；Prowlarr（无许可证）/ Jackett（GPL-2.0）原判不内置，**用户 12-10 改为不卡许可证（U6）**，按 U8 选公开站转写内置。原核对要求：① 许可证（能否随 App 分发、要不要保留署名、是否 GPL 传染）；② 格式：如果是声明式 JSON（选择器、正则），写导入器转成本项目规则格式（P2-24）；如果是代码（Python 解析器、JS 脚本、jar 插件），**不能直接执行**（§3.3 红线 1），只能按它的选择器手工转写成声明式规则 |
| U2 | 关注演员放 Phase 2 还是 Phase 3 | **关注、追更放 Phase 3；演员搜索和演员作品列表提前到 Phase 2**（12-10 追加） | 原 P2-21/22 移到 §5.4，改编号 P3-01/02；演员页抽取拆出来做 P2-25（批次 1）。说明：它不只是前端，还要后端抽演员页和限流刷新，但都建在规则引擎上，Phase 3 再做不会返工 |
| U3 | 在线字幕要不要接 OpenSubtitles | **只调外部 API 就行，能用就用** | OpenSubtitles 不是 AI 字幕，是用户上传的人工字幕库，有官方 REST API，需要免费注册 API Key，免费账号每天下载次数有限。P2-18 只接官方 API，Key 在设置里填，填了才启用。番号类内容在它上面覆盖可能偏少【待验证】，所以规则型字幕源（如开源规则里自带）照样保留 |
| U4 | `.rar` 字幕包 | **先不做** | 只支持 `.zip` 和单文件字幕，`.rar` / `.7z` 提示「暂不支持，请换一个」 |
| U5 | 批次数 | **6 批改成 3 批** | 批次 1 规则引擎 + 搜索 / 榜单 / 详情；批次 2 在线播放 + 在线字幕；批次 3 收尾。批次内仍按步骤一次只发一小步给 Codex，省额度（§6） |
| U6 | 许可证 | **不卡许可证，开源就能用**（12-10） | Jackett、Prowlarr、JavSP、MDCx、metatube 都可以转写，只在「开源许可」页保留出处与署名。提醒：GPL 只在公开发布 APK 时才有开源义务，自用不受影响 |
| U7 | 搜索要做到什么 | **输入演员名或番号，同时找到能在线播的流和能找到的所有磁力**（12-10） | 磁力多源汇总、按 infohash 去重、每条标来源（P2-26）；搜索结果每条标出「磁力 N / 无磁力 / 未知」和「可在线播」（P2-11）；演员名给出演员候选和作品列表（P2-25） |
| U8 | 内置哪些站 | **越多越好**（12-10） | 第一批：JavBus（资料、演员、磁力）；sukebei.nyaa.si、OneJAV、TorrentKitty（磁力）；AIRAV（在线 m3u8）；NJAV（在线、磁力【待验证】）；JavDB（反爬，可能要浏览器会话【待验证】）；1337x、TPB、XXXClub、U3C3（通用磁力）；KazumiRules（在线）。要账号的私有站（ClearJAV、Empornium、PornoLab）不收 |
| U9 | 有在线流时的磁力 | **在线播放界面下方加「复制磁力链接」**（12-10） | 批次 1 放在详情页在线区的下方和每条磁力上（P2-12）；批次 2 播放器在线模式里也加（P2-17）。复制内容同分享规则：只留 `xt`（可带 `dn`），不带 Tracker 和 passkey |
| D1（待用户） | 多磁力作品的搜索和榜单卡片 | DESIGN 第一部分 §2「榜单和搜索结果均支持**直接播放、下载、分享**」，§3「条目均支持直接播放、下载、分享」。1b 目前将多磁力作品卡片导向详情页，唯一磁力项提供卡片直接操作。 | 待 Claude 与用户确认：① 卡片操作先打开「选磁力」弹层；② 作品卡片保持进入详情后选磁力。 |
| U16（补丁 C） | 规则源逐条隔离加载 | 一条坏规则不得影响其他源；失败必须可见；入口必须兜住 `Throwable` 并传播协程取消 | P2-00 补丁 C，见 §3.4 和 §6.5 |
| U17（补丁 D） | 下载慢与预览/播放失败必须能从日志区分 | 显示传输速度、节点、分片请求和等待结果，主动关闭按取消处理 | P2-00 补丁 D，见 §3.4 和 §6.6 |

### 0.3 参考项目

| 项目 | 许可证与技术栈 | 在 BT Player 中的借鉴 |
| --- | --- | --- |
| [Hentai-Park](https://github.com/twobirdsfly/Hentai-Park) | AGPL-3.0，Flutter + Rust | 仅借鉴「站点隔离」与「能力以实际显示为准」两项设计思路。其许可证与技术栈不适用于本项目的代码复用。 |

---

## 1. 目标与范围

**Phase 2 做什么**
1. 规则化多源引擎：声明式 JSON 规则、内置规则包（复用开源规则）+ 远程订阅、签名校验、版本化与回滚、多候选镜像测速与故障转移、SSRF 防护、代理与 DoH 真正生效、按源声明访问模式（OkHttp / WebView 浏览器会话 / 外部浏览器）并允许降级。
2. 搜索 Tab：番号 / 演员名 / 关键词搜索（演员名给出演员候选和作品列表），每日更新、日/周/月榜，多源聚合、分页、按源报错；每条结果标出有没有磁力、能不能在线播（U7）。
3. 作品详情页：封面、番号、演员（可点进演员作品列表，U2 追加）、磁力候选（本源 + 其他磁力源按番号精确搜到的，按 infohash 去重并标来源）、在线流候选；直接播放 / 下载 / 分享 / 10 帧预览 / 复制磁力（U9）。
4. 在线播放：规则源提供的 `.m3u8` / HTTP 正片由 `libmpv` 直连；需要代理、DoH 或特殊授权的走本地受控 HLS 网关；在线播放进历史并能续播。
5. 在线字幕：自动带入番号/文件名搜索，一键下载、解压（仅 zip）、转 UTF-8、`libmpv` 热加载；`.ass` 配中文字体不出方块。

**Phase 2 不做**
- 关注演员、追更刷新、`NEW` 红点（用户 12-10：放 Phase 3，见 §5.4）。演员搜索和作品列表在 Phase 2 做（P2-25）。
- 二维码海报分享与多入口接收（Phase 2 的分享仍是纯文本：番号 + 标题 + 短磁力或详情链接）。
- `.rar` / `.7z` 字幕包。
- `FLAG_SECURE`、生物识别锁、`targetSdk = 36` 上架验收。
- 规则里执行 JavaScript、任何「下发代码」类能力（永久不做，见 §3.3 红线 1）。

---

## 2. 开工门禁（Phase 1 收口）
| 编号 | 条件 | 现状（12-10） |
| --- | --- | --- |
| G1 | Windows 编译通过，EngineJvmChecks 全绿 | 批次 3 + V7-36/37/38 已上真机，视为通过；V7-39 合入后要重跑 |
| G2 | 批次 3 diff 经 Claude 审查通过 | 未审（PHASE1_PLAN.md §1.1） |
| G3 | V7-39 真机验收通过（远距离跳到已缓存位置约 1.5 s 内出画） | 12-10 已实现、Claude 已审，APK 已出，待用户跳 20 次 |
| G4 | Phase 1 端到端路径（PHASE1_PLAN.md §3）真机跑通一次 | 用户 12-10「基本完成」，待一次完整走查确认 |
| G5 | U1 的开源规则仓库地址、许可证与格式核对完 | 12-10 完成：Claude 已核对（PHASE2_WORK.md「U1」），用户定不卡许可证（U6） |

**门禁前可以并行做的**（不碰 Phase 1 正在改的文件）：
- Codex：§3.4 的共享契约文件，以及 `core/network/**` 新文件、`engine/source/**` 这类新包，**但额度优先给 V7-39**。
- Antigravity：P2-06、P2-11、P2-12 的界面骨架，先接假数据（假实现放 debug 源集或预览代码里，不进正式注入）。
- **批次 1 不依赖 G3**（不改播放器和本地流服务）；**批次 2 必须等 G3**（和 V7-39 同改 `MpvPlayerController.kt`、`LocalRangeServer.kt`）。

---

## 3. 总体设计

### 3.1 模块关系
```mermaid
flowchart TD
    UI["搜索 / 详情 / 源管理 / 字幕面板 (Compose)"] --> VM[BtPlayerViewModel]
    VM --> Catalog["SourceCatalog（规则仓库 + 订阅 + 测速）"]
    VM --> Discover["DiscoverService（搜索/榜单/详情聚合）"]
    VM --> Subs["SubtitleService"]
    Discover --> Engine["RuleEngine（声明式抽取，Jsoup）"]
    Subs --> Engine
    Subs --> OS["OpenSubtitles 官方 API（可选）"]
    Engine --> Net["NetworkStack（OkHttp 单例：代理 / DoH / SSRF / 重定向 / CookieJar / 脱敏）"]
    OS --> Net
    Catalog --> Net
    Catalog --> Repo["SourceRuleRepository（已有，source_rules 表）"]
    Importer["开源规则导入器（P2-24）"] --> Catalog
    Coil["Coil ImageLoader"] --> Net
    Browser["BrowserSession（WebView 过盾 / DOM 提取 / 资源嗅探）"] -.HTML.-> Engine
    Player["MpvPlayerController"] --> Resolver["OnlinePlaybackResolver（已有接口）"]
    Resolver --> Discover
    Player --> Gateway["HlsGateway（挂在现有 Ktor 本地服务上）"]
    Gateway --> Net
    BT["TorrentCoordinator（Phase 1，不改）"]
    VM --> BT
```
- 详情页「下载 / 边下边播 / 预览」都把磁力交给 Phase 1 现有的解析流程（`receiveTorrent(TorrentInput.Magnet)`），**Phase 2 不改 BT 引擎**。
- 已有可复用的：`SourceRuleRepository`（版本切换 + 回滚，带乐观并发）、`SourceRuleEntity`（Room schema 2 已有表）、`DiscoverFeedItem`、`SharePayload.SourceMedia`、`PlaybackTarget.Online` 与历史里的 `ONLINE` 命名空间、`OnlinePlaybackResolver` 与 `openOnlineResolved`、`SubtitleCharsetHelper`、设置里已有的代理 / DoH 选项、`SearchRankScreen` 界面骨架（现在接的是 Phase 1 提示语）。`FollowedActorEntity` / `FollowedActorItem` / `FollowingScreen` 留给 Phase 3。
- 依赖：OkHttp 4.12.0、Jsoup 1.19.1、androidx.webkit 1.13.0、Coil 2.7.0 已在 `libs.versions.toml`；**需新增** `com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0`（DoH）。

### 3.2 文件归属（防止并行改同一文件）
| 负责 | 文件 |
| --- | --- |
| Codex | `core/network/**`（新增 NetworkStack 等）、`engine/source/**`（规则引擎、导入器、订阅、测速、聚合、详情、字幕服务）、`engine/stream/HlsGateway.kt` 与 `LocalRangeServer.kt` 的路由挂载、`engine/player/**`（在线播放、字幕热加载）、`cpp/mpv_bridge.cpp`（字体）、`app/src/main/assets/rules/` 的加载器与 schema |
| Antigravity | `ui/**`（新增 `ui/source/**`、`ui/detail/MediaDetailScreen.kt`、`ui/browser/**`）、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt`、`PlayerActivity.kt`、`AppSettingsStore.kt`、gradle、Coil `ImageLoader` 的注册、规则包 JSON 文件本身（由 P2-24 导入器生成后入库） |
| 共享 | `domain/**`、`core/model/**`、`BTPlayerApp.kt`（注入）：谁改谁在 PHASE2_WORK.md 条目下写「共享契约 · …」 |

### 3.3 不变量（红线）
1. **规则只是声明式数据**：只允许 CSS 选择器、属性提取、受限正则、字符串模板；不执行规则或开源仓库里的 JavaScript、Python、jar 等代码；WebView 不注册 `addJavascriptInterface`。复用的开源规则如果是代码，只能把其中的选择器手工转写成声明式规则。
2. **所有出站 HTTP 都经 `NetworkStack`**（同一个 OkHttp 派生），包括 Coil、订阅、测速、字幕、OpenSubtitles、HLS 网关上游；本地 `127.0.0.1` 流永远直连，不走代理。
3. **SSRF 防护**：规则产生的 URL 只允许 `https`（`http` 需规则显式声明且只限公网）；DNS 解析后的地址不得是回环、私网、链路本地、组播、保留段（IPv4 与 IPv6 都查，含 IPv4 映射地址）；拒绝 `file://`、`content://`、`data:`；关闭自动重定向，手动跟随（最多 5 跳），每跳重新检查，跨域时去掉 Cookie 和 Authorization。
4. **敏感信息不落地**：Cookie、签名 URL、代理口令、OpenSubtitles API Key 不进日志、不进数据库（Key 只存设置）；在线播放历史只存 `sourceId + stableMediaId`，每次续播重新解析流地址。
5. **规则更新失败不破坏现有可用版本**：下载 → 签名 → schema → 语义校验全部通过，才调用 `activateValidated`；任何一步失败都保留当前版本，并在源管理页显示原因。
6. **Room 保持 schema 2**：镜像测速结果、订阅公钥指纹、字幕源配置放 DataStore 或私有 JSON 文件，不加新表；真要加表，单独立条目做迁移。
7. **限流**：每个源同时最多 2 个请求；收到 429 / `Retry-After` 按其退避。
8. **许可证**：随 App 分发的开源规则按其许可证保留署名和许可文本（放在「设置 → 关于 → 开源许可」），许可证不允许分发的，改为只提供订阅入口，不内置。

### 3.4 共享契约（批次 1 第一件事先落文件，Antigravity 据此先做 UI）
```kotlin
// domain/SourceApi.kt（草案，Codex 落地时可改名，改了在 PHASE2_WORK.md 条目下留言）
interface SourceCatalogApi {
    val builtinRuleLoadStatus: StateFlow<BuiltinRuleLoadStatus>
    suspend fun retryBuiltinRules(): SourceResult<Unit>
    val sources: StateFlow<List<SourceSummary>>            // 名称、启用、来源（内置/订阅）、版本、上一版本、当前镜像、健康状态、最近错误、许可证与出处
    suspend fun previewSubscription(url: String): SubscriptionPreview   // 发布者、公钥指纹、包含的源和版本
    suspend fun confirmSubscription(preview: SubscriptionPreview): Result<Unit>
    suspend fun checkUpdates(): List<UpdateResult>
    suspend fun rollback(sourceId: String): Boolean
    suspend fun setEnabled(sourceId: String, enabled: Boolean)
    suspend fun probeMirrors(sourceId: String): List<MirrorProbe> // 地址、状态(OK/CHALLENGE/SIGNATURE_MISMATCH/ERROR)、耗时
    suspend fun overrideOrigin(sourceId: String, origin: String?)
}
interface DiscoverApi {
    suspend fun feed(kind: FeedKind, page: Int): FeedPage         // FeedKind = DAILY / RANK_DAY / RANK_WEEK / RANK_MONTH
    suspend fun search(query: String, page: Int): FeedPage
    suspend fun detail(sourceId: String, stableMediaId: String): DetailResult
    suspend fun continueWithBrowserHtml(request: BrowserRequest, html: String): FeedPage  // 过盾后把页面交回抽取
}
data class FeedPage(val items: List<DiscoverFeedItem>, val errors: Map<String, SourceError>, val hasMore: Boolean)
sealed interface SourceError { Network; Challenge(request: BrowserRequest); RuleBroken(detail); RateLimited(retryAfterMs); Blocked(reason) }
data class MediaDetail(sourceId, stableMediaId, title, code?, coverRef?, releaseDate?, actorNames: List<String>,
                       magnets: List<MagnetCandidate /* uri, sizeBytes?, date?, tags */>, streams: List<StreamCandidate /* label, ref */>)
interface SubtitleSearchApi { suspend fun search(q: SubtitleQuery): List<SubtitleCandidate>; suspend fun fetch(c: SubtitleCandidate, mediaKey: String): File }
```

P2-00 补丁 C · `BuiltinRuleLoadStatus` 提供加载中状态、已同步的文件名、被拒文件名及原因和初始化错误。首次失败后，下一次目录或搜索请求可以重新初始化；`retryBuiltinRules()` 主动重新扫描并同步。部分文件被拒时，有效规则照常同步，已保存的内置规则仍可使用。

P2-00 补丁 D · `TorrentCoordinatorApi.engineDiagnostics` 的任务快照增加 `DownloadDiagnostics`，提供全种子的校验字节与分片计数、选择的分片优先级及 deadline、当前和最近一次等待。快照复用既有下载/上传 payload 速率、连接 peer/seed 数。复制内容只由这些计数、范围和固定状态组成。周期 `BtTorrent` 日志全局限频为每 5 秒最多一条，在活动任务间轮转。

预览与播放起播先登记头尾各至少一片且覆盖 4 MiB 的窗口。通过已验证字节解析 MP4 的 moov 或 Matroska 的 Cues，记录索引实际位置并把文件边界内的完整索引范围及头部窗口一起升级。探测额外请求的索引头位置有数量上限。无法确认时保留头尾回退。预览头尾和已发现索引仍单独计费，保留大分片串行、抽帧预算与总时限。播放的前向高优先级窗口继续按码率取 8–64 MiB，至少三片；窗口内最早三个缺口设 deadline，命中后顺延，避免同时设 deadline 的请求过多。会话关闭释放本次优先级和 deadline，已验证分片与既有下载意图继续保留。

---

## 4. 规则格式 v1（草案，看过 U1 的开源规则后再定稿）
- **定稿原则**：如果 U1 的开源规则本身就是声明式 JSON，而且字段够用（列表、详情、分页、磁力、流地址），优先**兼容它的格式**，导入器只做最小转换，以后它更新了我们能直接跟进；字段不够或是代码形式，就用下面这份 v1，导入器负责转写。
- **12-10 U1 核对后的调整**（P2-02 落实）：KazumiRules 只有搜索 + 选集、选择器是 XPath，字段不够用，所以采用本 v1，导入器转写；v1 增加 `xpath` 选择器（和 `sel` 二选一）、「线路 → 集」两级在线流、按端点声明能力（只有搜索的源不参与每日更新和榜单）。
- **12-10 用户追加后的调整**（U2、U6–U8；P2-02 / P2-24 落实）：① 选择器增加 `json`（JSON 路径，如 `$.data.list[*].url_hls`），与 `sel` / `xpath` 三选一，端点声明 `format = json`（AIRAV、TPB 返回 JSON）；② 详情可声明二次请求 `detail.requests`：先从详情页抽变量，再按模板发第二个请求，只能请求同一个源的域名，最多 2 次，照常过 SSRF 与限流（JavBus 的磁力表）；③ 新端点 `actorSearch`（`{query}`）和 `actorWorks`（`{actorKey}{page}`），演员字段 `actorKey`、`name`、`avatar`；④ `kinds` 增加 `magnet`：磁力站的 `search` 直接产出磁力行（`title`、`code`、`uri` 或 `infoHash`、`size`、`date`、`seeders`），不出作品卡，参与按番号的跨源磁力聚合（P2-26）；⑤ 列表项可选 `magnetHint` / `onlineHint`（列表页自带的「含磁力」「可播放」标记），没有就显示「未知」；⑥ Jackett / Prowlarr 的 Cardigann YAML 由 P2-24 在开发期转写，模板里的 `{{ if .Keywords }}…{{ else }}…{{ end }}` 拆成 `search` 和 `daily` 两个端点，App 运行时不执行任何模板。
```json
{
  "schema": 1,
  "sourceId": "pub.example/demo",
  "revision": "2026.12.10-1",
  "name": "示例源",
  "kinds": ["media"],
  "origin": { "repo": "https://github.com/<owner>/<repo>", "commit": "<sha>", "license": "MIT" },
  "domains": {
    "candidates": ["https://a.example.com", "https://b.example.com"],
    "publishPage": null,
    "signature": { "path": "/", "selector": "meta[name=site-id]", "attr": "content", "equals": "demo" }
  },
  "access": { "html": ["OKHTTP", "WEBVIEW_SESSION"], "cover": ["OKHTTP"], "media": ["DIRECT", "GATEWAY", "EXTERNAL"] },
  "headers": { "userAgent": "default", "referer": "{origin}/" },
  "endpoints": {
    "search":    { "path": "/search?q={query}&page={page}", "list": "grid" },
    "daily":     { "path": "/new?page={page}", "list": "grid" },
    "rankDay":   { "path": "/rank/day?page={page}", "list": "grid" },
    "detail":    { "path": "/v/{mediaId}" }
  },
  "lists": {
    "grid": {
      "item": "div.item",
      "fields": {
        "mediaId": { "sel": "a", "attr": "href", "regex": "/v/([^/?#]+)" },
        "title":   { "sel": ".title", "text": true },
        "code":    { "sel": ".code", "text": true },
        "cover":   { "sel": "img", "attr": "data-src" }
      },
      "hasMore": { "sel": "a.next" }
    }
  },
  "detail": {
    "title": { "sel": "h1", "text": true },
    "code":  { "sel": ".code", "text": true },
    "cover": { "sel": ".cover img", "attr": "src" },
    "actorNames": { "sel": "a.actor", "text": true, "all": true },
    "magnets": { "item": "tr.magnet", "fields": { "uri": { "sel": "a[href^=magnet:]", "attr": "href" }, "size": { "sel": ".size", "text": true }, "tags": { "sel": ".tag", "text": true, "all": true } } },
    "streams": { "regex": "(https://[^\"'\\s]+\\.m3u8[^\"'\\s]*)", "sniff": true }
  }
}
```
- `endpoints.actorSearch` / `actorWorks` 在 Phase 2 用于演员搜索和作品列表（P2-25）；Phase 3 的关注和追更复用这两个端点。
- 订阅仓库入口 `index.json`：`publisher`、`publicKey`（ECDSA P-256，`SHA256withECDSA`，minSdk 29 可用）、`rules: [{ sourceId, revision, url, sha256 }]`、`signature`。首次订阅展示公钥指纹让用户确认（TOFU），之后的更新必须同一把公钥签名；`sourceId` 必须带发布者命名空间，不同发布者不能覆盖同一个 `sourceId`。开源仓库本身没有签名的，内置版本由我们导入时固定 commit 并随 APK 发布；用户订阅它的原始地址时，显示「未签名来源」，只允许手动确认更新。
- 限制：单个规则 ≤ 256 KiB；正则 ≤ 512 字符，输入 HTML 截到 2 MiB，正则在可中断的 `CharSequence` 上跑，单次 ≤ 200 ms，超时视为规则损坏；模板变量只允许 `{query}{page}{mediaId}{origin}{code}{actorKey}` 和 `detail.requests` 声明的变量，值一律 URL 编码。
- 番号规范化（P2-09）：大写、去空白、补连字符（`ABC123` → `ABC-123`）、常见前缀变体归一；搜索时用规范化后的番号精确匹配排在前面。

---

## 5. 批次与条目（共 3 批）

### 5.1 批次 1：规则引擎 + 搜索 / 榜单 / 详情（不依赖 V7-39）
| ID | 内容 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- |
| P2-01 | **NetworkStack**：一个 OkHttp 根客户端，按设置派生（直连 / HTTP CONNECT / 无认证 SOCKS5 代理、DoH 开关与地址）；设置变化时重建；SSRF 检查放在自定义 `Dns` + 网络拦截器（连接前查解析结果）；手动重定向策略；按源 `CookieJar`；日志脱敏（Cookie、查询串签名参数、代理口令）；超时与每源并发 ≤ 2；429 退避。`TorrentCoordinator` 里的 `PublicMetadataCacheClient(OkHttpClient())` 是否顺手换掉，Codex 评估后留言（不换也行，那是 BT 侧） | Codex | — | 待审查 |
| P2-02 | **规则 schema v1 + 校验 + 声明式抽取引擎**：kotlinx.serialization 解析；schema 校验（必填项、长度、URL 形态、`sourceId` 命名空间）；语义校验（模板变量、`access` 组合合法）；`RuleEngine.extractList/extractDetail(html, rule)` 用 Jsoup；正则守卫；内置规则包从 `assets/rules/` 加载 | Codex | P2-01、§4 定稿 | 待审查 |
| P2-24 | **开源规则导入器**（U1、U6、U8）：KazumiRules JSON 和 Cardigann YAML（Jackett / Prowlarr，只选 U8 的公开站）各写一个转换器；metatube / JavSP / MDCx 里的番号站按其选择器手工转写。读取固定 commit 的规则，转换成本项目格式，写入 `origin`（仓库、commit、许可证）；转换不了的字段列成报告，人工补；生成的 JSON 放 `assets/rules/builtin/`，许可文本放「开源许可」页。导入器是开发期工具（JVM 单测或 Gradle 任务），**不打进 APK 运行时**；开源规则若是代码，这一条改为「按其选择器手工转写」 | Codex（转写部分可由 Sonnet 代） | P2-02、G5 | 待审查 |
| P2-03 | **订阅、签名与回滚**：`previewSubscription` / `confirmSubscription`；公钥指纹固定；`checkUpdates` 逐源下载 → sha256 → 签名 → schema → 语义 → `activateValidated`；失败保留旧版并记录原因；`rollback` 走已有仓库接口；内置版本与订阅版本并存（订阅优先，可在源管理页切换）；未签名来源只允许手动确认更新 | Codex | P2-02 | 已同意 |
| P2-04 | **镜像测速与故障转移**：对每个候选地址 GET 签名页，判定 OK / CHALLENGE（`cf-mitigated: challenge` 或规则声明的盾页特征）/ SIGNATURE_MISMATCH / ERROR，记录首字节耗时；选最快的 OK；结果缓存 6 h；请求失败时自动换下一个 OK 镜像并标记当前镜像降级；可选「发布页提取」新地址（也要过签名校验）；手动覆盖地址优先 | Codex | P2-01、P2-02 | 已同意 |
| P2-05 | **Coil 共用网络栈 + 按源 Referer**：Codex 提供 `NetworkStack.imageClient()` 和按 `sourceId` 注入 Referer/UA 的拦截器（封面数据带 `sourceId`，用自定义 Coil `Keyer`/`Fetcher`）；Antigravity 在 `BTPlayerApp` 注册全局 `ImageLoader`，磁盘缓存单独目录，并入「清理预览与封面缓存」 | Codex + Antigravity | P2-01 | 已同意 |
| P2-06 | **源规则管理页**（设置 → 源规则订阅与域名测速，替换现在的 Phase 2 提示）：源列表（启用开关、来源、版本、上一版本、当前镜像、健康状态、最近错误、出处与许可证）；添加订阅弹窗（输入地址 → 显示发布者与公钥指纹，或「未签名来源」警告 → 确认）；检查更新；回滚；测速结果；手动覆盖地址；「开源许可」页 | Codex（12-10 由 Antigravity 改派） | 契约 | 进行中 |
| P2-07 | **网络设置生效与诊断**：设置里已有的代理 / DoH 接到 NetworkStack；设置页保留「只作用于规则请求，不作用于 BT，本地流始终直连」的说明；诊断面板 / 导出日志增加「源请求」段（脱敏后的地址、状态码、耗时、所用镜像） | Antigravity + Codex | P2-01 | 已同意 |
| P2-08 | **DiscoverService 聚合**：并发查询所有已启用源（每源 ≤ 2 并发，单源超时 15 s），结果用 Flow 增量返回；去重（同源 `stableMediaId`，跨源按规范化番号合并并显示来源）；分页；每源错误单独返回，一个源失败不拖垮整页；短时缓存（榜单 10 min、搜索 2 min） | Codex | P2-02、P2-04 | 已同意 |
| P2-09 | **番号规范化与匹配**：纯函数 + 单测；搜索框输入番号时精确匹配置顶 | Codex（可由 Sonnet 代） | — | 已同意 |
| P2-10 | **详情解析**：`detail()` 产出 `MediaDetail`。磁力默认按做种数降序，再按规范化日期降序，未知做种数排在 0 后，同做种数下未知日期排末尾，键相同时保持输入顺序。保留大小、日期原文和标签供展示。无磁力也无在线流时返回明确原因 | Codex | P2-02 | 已同意 |
| P2-11 | **搜索页接真数据**：替换 `refreshDiscover` / `submitDiscoverSearch` / `onDownloadItem` 的 Phase 1 提示；每日更新、日榜、周榜、月榜和搜索结果；下拉刷新、滚动加载；按源错误显示为可点的小条（「某源需要浏览器验证」→ 打开 P2-13；「规则已失效」→ 跳源管理页）；没有任何源时引导去源管理页；卡片/列表视图沿用现有 `ListGridViewToggle`；每条结果标出「磁力 N / 无磁力 / 未知」和「可在线播」（U7）；搜演员名时顶部显示演员候选，点进作品列表（P2-25） | Codex（12-10 由 Antigravity 改派） | 契约、P2-08、P2-25、P2-26 | 进行中 |
| P2-12 | **作品详情页**（新二级路由）：封面、标题、番号、日期、演员名；在线流按钮（批次 1 先显示「在线播放将在下一批接入」，批次 2 接通）；磁力候选列表，每条可「下载」「边下边播」「预览 10 帧」，三者都进入 Phase 1 现有解析流程，不新造流程；分享（番号 + 标题 + 只保留 `xt` 的短磁力，或详情链接）；每条磁力加「复制磁力」，有在线流时在线区下方也放「复制磁力链接」（U9）；磁力列表显示来源，跨源结果陆续加入（P2-26）；演员名可点进作品列表（P2-25） | Codex（12-10 由 Antigravity 改派） | P2-10、P2-25、P2-26 | 进行中 |
| P2-13 | **WebView 浏览器会话**：前台可见的 WebView 页，使用规则声明的 UA；用户手动过盾后，用 `evaluateJavascript("document.documentElement.outerHTML")` 取 HTML 交给 `continueWithBrowserHtml`；`shouldInterceptRequest` 只观察 `.m3u8` 等媒体请求作为在线流候选（不改写、返回 null）；尝试把 Cookie 同步到该源的 OkHttp CookieJar，OkHttp 仍 403 就让该源的 HTML 继续走浏览器会话。安全：关闭文件与 content 访问、禁止混合内容、开启 Safe Browsing、不注册 JS bridge；代理用 `ProxyController`，显式绕过 `127.0.0.1` 和 `[::1]`，等回调后再加载；遇到认证 SOCKS5 时提示不支持。Codex 提供 `BrowserRequest` 契约并审 WebView 配置 | Antigravity（+Codex 契约与审查） | P2-08 | 已同意 |
| P2-25 | **演员搜索与作品列表**（U2 追加）：`DiscoverService` 先用 P2-09 判断输入：像番号就按番号精确搜；否则同时做关键词搜索和 `actorSearch`，演员候选跨源按名字合并并显示来源；`actorWorks` 分页、`Flow` 增量返回，作品卡复用 P2-11 的卡片和资源标记；限流同 §3.3 红线 7。关注、追更不在这里（P3-01） | Codex | P2-02、P2-08、P2-09 | 进行中 |
| P2-26 | **跨源磁力聚合 + 资源标记**（U7）：详情页磁力 = 本源磁力 + 所有 `magnet` 源按规范化番号精确搜到的；按 infohash 去重（btih 统一成 40 位大写十六进制，32 位 base32 先转换），每条保留全部来源；`Flow` 增量返回，单个磁力站慢或失败不拖住其他；番号精确命中的搜索结果卡片也跑一次聚合，填「磁力 N」；其他列表只用规则给的 `magnetHint`，没有就显示「未知」，不为每张卡片去查磁力站（限流）；按番号缓存 10 min | Codex | P2-02、P2-09 | 已同意 |

**批次 1 验收**：内置的开源规则能用 → 订阅一个规则地址（确认指纹或未签名警告）→ 测速选出可用镜像，断开当前镜像后自动切到下一个 → 推一个坏版本，显示失败原因且仍用旧版 → 手动回滚成功 → 规则里写私网地址（如 `https://192.168.1.1/`）被拒绝并提示 → 每日更新与三个榜单出结果，封面不裂图 → 番号搜索精确命中置顶 → 一个源挂掉时其他源照常出结果 → 遇盾页：浏览器会话过盾后列表正常 → 详情页选磁力下载、预览 10 帧、边下边播都走通 → 开代理后规则请求走代理，BT 播放不受影响 → 搜演员名出现演员候选，点进作品列表能翻页 → 番号搜索结果标出磁力数和在线标记 → 详情页跨源磁力按 infohash 去重并标出来源，一个磁力站失败不影响其他 → 分享和「复制磁力」的文本里没有 Tracker 和 passkey。

### 5.2 批次 2：在线播放 + 在线字幕（必须在 V7-39 真机通过之后）
| ID | 内容 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- |
| P2-15 | **OnlinePlaybackResolver 实现 + 直连模式**：由 `sourceId + stableMediaId` 重新解析详情拿到流地址（不持久化签名 URL）；按规则 `access.media` 选模式：DIRECT 时把 UA、Referer、该源 Cookie 通过 mpv 的 `user-agent` / `referrer` / `http-header-fields` 传入，只作用于本次播放；开了代理或 DoH 而源允许 GATEWAY 时自动改走网关；`SAMPLE-AES` / Widevine 等加密直接报「不支持的加密」；失败返回可读的错误码（需要浏览器验证 / 源失效 / 网络 / 不支持） | Codex | P2-10、G3 | 已同意 |
| P2-16 | **受控 HLS 网关**：挂在现有 Ktor 本地服务上，复用会话票据；只接受解析器登记过的播放会话，**不接受任意上游 URL**；用 NetworkStack 取 master / media playlist，把变体、分片、`EXT-X-KEY`、`EXT-X-MAP`、`EXT-X-MEDIA` 的地址逐个改写为不透明本地 ID，服务端保存 ID → 上游映射；透传 `EXT-X-BYTERANGE` 与 Range；每次上游请求和重定向都过 SSRF 与凭据域检查；播放会话结束即清空映射；直播 playlist 刷新时同样改写 | Codex | P2-01、P2-15 | 已同意 |
| P2-17 | **在线播放 UI 与历史**：详情页在线播放按钮接通；播放器在线模式（没有 BT 缓存条，显示缓冲百分比）；错误提示给下一步（「需要浏览器验证」→ 打开 P2-13 后重试；「源失效」→ 换候选流或换源）；多条流候选时可切换；历史 Tab 的「在线」条目续播（重新解析后从历史位置开始） | Antigravity | P2-15 | 已同意 |
| P2-18 | **SubtitleService**：`SubtitleProvider` 接口；① OpenSubtitles 官方 REST API（U3：Key 在设置里填，填了才启用，不进日志；按番号/文件名搜，显示语言与下载数；免费额度用完时提示）；② 规则型提供方（规则 `kinds` 含 `subtitle`，开源规则里有就一起导入）；下载后：`.zip` 解压限制总大小（≤ 20 MiB）、条目数（≤ 200），拒绝 `..` 与绝对路径（防 Zip Slip），只取 `.srt/.ass/.ssa/.vtt`；`.rar/.7z` 按 U4 提示不支持；编码用已有 `SubtitleCharsetHelper` 转 UTF-8；按 `mediaKey`（BT 为 `(torrentId, fileIndex)`）存到字幕目录，随「删除任务」删除，在线源的字幕并入存储清理 | Codex | P2-01、P2-02 | 已同意 |
| P2-19 | **`.ass` 中文字体**：`mpv_bridge.cpp` 配 `sub-fonts-dir` 与默认 `sub-font`；字体来源二选一【待验证】：优先读系统 CJK 字体（是否可读、文件名因机型而异），不行就内置一个子集化中文字体（控制在约 5 MB 以内）；真机用一个指定了不存在字体的 `.ass` 验证不出方块 | Codex | — | 已同意 |
| P2-20 | **字幕面板在线搜索 + 字幕源管理页**：播放器字幕面板加「在线搜索」页，自动带入番号（优先）或文件名，可改关键词；候选列表显示来源、语言、格式；点一下下载并用 `sub-add … select` 热加载；失败可「换下一个」；保留手动切编码、±0.5 s 延迟、字号（Phase 1 没有的一并补上）；设置 → 字幕源管理（启用、排序、OpenSubtitles API Key 与申请说明），替换现在的 Phase 2 提示 | Antigravity | P2-18 | 已同意 |

**批次 2 验收**：直连播放一个公开 `.m3u8`，拖动正常 → 开启代理后同一条流改走网关仍能播（日志确认上游走代理、本地流直连）→ 网关拒绝伪造 ID 和指向私网的重定向 → 退出后从历史续播，位置正确 → 加密流提示「不支持」而不是黑屏 → 在线播放时 BT 下载照常 → BT 播放和在线播放中各搜一次字幕并一键加载 → GBK 的 `.srt` 不乱码，`.ass` 不出方块 → 带 `../` 的测试 zip 和超大 zip 被拒绝 → 没填 OpenSubtitles Key 时该源不出现、不报错 → 删除任务后对应字幕文件被删。

### 5.3 批次 3：收尾
| ID | 内容 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- |
| P2-14 | （可选，额度紧就跳过）**书架无封面按番号补封面**：从文件名提番号（复用 P2-09）→ 在已启用源里精确搜索 → 取番号完全一致的第一个封面，优先级排在 V7-35 的包内图片与截帧之后；设置里可关闭 | Codex + Antigravity | 批次 1 | 已同意（可选） |
| P2-23 | Phase 2 端到端验收（§7）；Auto Backup 规则复查（WebView 数据、Cookie、字幕、订阅配置、API Key 不进备份）；DESIGN.md 同步（含「关注演员移到 Phase 3」）；最终 APK；推送 GitHub | Antigravity + 用户（Claude 审文档） | 批次 1、2 | 已同意 |

### 5.4 移到 Phase 3 的条目（用户 12-10）
| ID | 内容 | 负责 |
| --- | --- | --- |
| P3-01（原 P2-21） | **ActorService**：演员搜索和作品列表已提前到 P2-25；这里只做关注 / 取消（`followed_actors` 表已有）；刷新：同时最多 2 个演员，请求间隔随机 1.5–4 s，同一演员 6 h 内不重复刷新，遇 429 整体暂停并按 `Retry-After` 退避；双发布 ID：刷新只更新 `latestObservedReleaseId`，用户打开演员详情页才把 `lastSeenReleaseId` 更新为最新，避免后台刷新误消 `NEW` | Codex |
| P3-02（原 P2-22） | **演员页关注入口**：在 P2-25 的演员作品列表页加关注按钮；关注 Tab 接真数据（替换现在的提示），`NEW` 红点，「全部刷新」显示进度和被限流的提示 | Antigravity |

---

## 6. 执行计划

### 6.1 顺序与并行
| 阶段 | Codex | Antigravity | Claude | 用户 |
| --- | --- | --- | --- | --- |
| 准备 | V7-39 / V7-40（主力会话） | 编译、打 APK | 审 V7-39；审批次 3 diff（G2）；看 U1 仓库，定 §4 格式 | 给 U1 仓库地址；V7-39 跳 20 次实验 |
| 批次 1 · 步骤 1 | 1a 落 §3.4 契约（12-10 完成、已审）→ 1b 补契约 + 用假数据做 P2-06、P2-11、P2-12、P2-25 骨架（12-10 由 Antigravity 改派） | — | 审契约（12-10 完成）、审 1b | V7-39 跳 20 次（G3） |
| 批次 1 · 步骤 2 | P2-01 → P2-02 → P2-24 | P2-07（设置文案）、`okhttp-dnsoverhttps` 依赖 | **中途先审一次**：SSRF、重定向、正则守卫（安全相关，不等批次末） | — |
| 批次 1 · 步骤 3 | P2-03 → P2-04 → P2-05 引擎侧 | P2-05（ImageLoader）、P2-06 接真实现 | 审签名与 TOFU | — |
| 批次 1 · 步骤 4 | P2-08、P2-10、P2-25、P2-26（P2-09 可由 Sonnet 代） | P2-11、P2-12、P2-13 接真实现 | 批次 1 整体审 diff，重点 WebView 安全配置 | 批次 1 验收 |
| 批次 2 · 步骤 1（G3 后） | P2-15 → P2-16 | P2-17 | 审网关改写与凭据域 | — |
| 批次 2 · 步骤 2 | P2-18、P2-19 | P2-20 | 批次 2 整体审 diff，重点解压安全 | 批次 2 验收 |
| 批次 3 | P2-14（可选） | P2-14 UI、P2-23 | 审文档 | 端到端验收 |
- 每批按 DESIGN.md 第三部分 §3 的流程收尾（审查意见写在 PHASE2_WORK.md）：两边标「待审查」→ Claude 审 diff → 修完 Antigravity 编译、打 APK → 用户真机 → 「完成」。批次内各步骤只要能编译、JVM 单测全绿就可以接着做，不用每步都打 APK。

### 6.2 Codex 执行计划
- **会话**：V7-39/40 用主力会话 `01a254bc-…` `resume`。Phase 2 新开一个会话（上下文小、省额度），开出后把 id 记到 DESIGN.md 第三部分 §4。在项目根目录 `D:\Antifravity_download\BTPlayer` 下执行：
  - 新开：`$prompt | codex exec -m gpt-6.2-sol -c 'model_reasoning_effort="high"' --skip-git-repo-check -`
  - 续跑：`$prompt | codex exec resume <session_id> -m gpt-6.2-sol -c 'model_reasoning_effort="high"' --skip-git-repo-check -`
- **省额度的做法**：一次只下发 §6.1 的一个步骤；提示词只指向本文件的章节号，不贴大段代码；纯函数和单测类的小项（P2-09、规则抽取的夹具测试、P2-24 的手工转写、Zip Slip 守卫、m3u8 改写的单测）经用户同意可交给 Sonnet（代 Codex），沿用 Phase 1 的留言格式。
- **每次下发的提示词骨架**：
```
你是 BTPlayer 的引擎实现方。先读 PHASE2_PLAN.md 的 §3（设计与红线）、§4（规则格式）和 §5 里本次要做的条目：<条目 ID>。
只改 §3.2 列给 Codex 的文件；共享契约（domain/**、core/model/**、BTPlayerApp.kt）有变化时，在 PHASE2_WORK.md 条目下写「共享契约 · …」。
不改 UI，不碰 build/m2-isolated-gfffrx8y/，不改 Phase 1 的 BT 引擎行为。
做完后在 Windows 运行：.\gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon，并跑 EngineJvmChecks；新增单测登记到 EngineJvmChecks。
在 PHASE2_WORK.md 对应条目下留言：[实现·Codex 日期] 改了哪些文件 / 怎么验证 / 结果 / 风险或【待验证】，并把 PHASE2_PLAN.md 里该条目的状态改为「待审查」。
额度快用完时立即停手，在 PHASE2_WORK.md 正在做的条目下写断点（改到哪个文件、哪一步、能否编译），并更新 PHASE2_PLAN.md 顶部「当前断点」。
```
- **各步骤要点**（下发时附在骨架后）：
  - 批次 1 · 步骤 1：只落 §3.4 契约（接口 + 数据类 + 错误类型）和 NoOp 实现，能编译即可。
  - 批次 1 · 步骤 1b：先按 PHASE2_WORK.md「共享契约」下 [审查·Claude 12-10] 的 5 处补契约和 Fake，再做界面骨架；界面只接 Fake（Debug 包里用开关文件切换），正式注入仍是 NoOp。
  - 批次 1 · 步骤 2：先 P2-01 再 P2-02；SSRF 判定、重定向剥凭据、规则校验、正则守卫都要有单测；P2-24 先产出「转换报告」（哪些字段转成了、哪些要人工补），再生成规则文件。
  - 批次 1 · 步骤 3：P2-03 要覆盖「签名错 / sha256 错 / schema 错 / 语义错」四种失败都保留旧版。
  - 批次 1 · 步骤 4：DiscoverService 用 Flow 增量返回；一个源超时不影响其他源。
  - 批次 2 · 步骤 1：网关先写「playlist 改写」纯函数和单测（变体、分片、KEY、MAP、MEDIA、BYTERANGE、相对路径、直播刷新），再接 Ktor 路由；动 `MpvPlayerController.kt` / `LocalRangeServer.kt` 前先确认 V7-39 已合入。
  - 批次 2 · 步骤 2：解压守卫先写单测（`../`、绝对路径、超大、条目过多）；OpenSubtitles 的 Key 只从设置读。

### 6.3 Antigravity 执行计划
- **契约先行**：拿到 §3.4 的契约文件后，先用假实现把界面做完、能编译，再换成 Codex 的真实现；假实现不进正式注入。
- **批次 1**：P2-06 源管理页与「开源许可」页（替换 `BtPlayerRoot.kt` 里 `onOpenSourceRules` 的提示）、添加订阅弹窗、测速列表；`libs.versions.toml` 增加 `okhttp-dnsoverhttps`；在 `BTPlayerApp` 注册 Coil `ImageLoader`（P2-05），所有 `AsyncImage` 改用它；P2-07 设置文案与诊断面板新段；P2-11 搜索页（替换 `refreshDiscover` / `submitDiscoverSearch` / `onDownloadItem` 的提示）；P2-12 作品详情页新路由（下载 / 边下边播 / 预览都调用现有解析入口）；P2-13 浏览器会话页（按条目里的安全配置清单逐项实现，在留言里逐条写明已设置）。
- **批次 2**：P2-17 在线播放 UI、历史「在线」条目续播；P2-20 字幕面板在线搜索、字幕源管理页（替换 `onOpenSubtitleSources` 的提示）。
- **批次 3**：P2-14 的设置开关（如果做）；P2-23 文档同步、Auto Backup 复查、最终 APK、推送 GitHub。
- **关注 Tab 在 Phase 2 不动**：`onOpenActor`、`refreshFollowedActors` 的提示文案改成「将在 Phase 3 接入」。
- **每批结束**：`.\gradlew.bat :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon` 编译 + EngineJvmChecks 全绿 → 只打 `arm64-v8a` Debug APK 到 `D:\Antifravity_download\BTPlayer-debug.apk` → 在 PHASE2_WORK.md 条目下写 `[实现·Antigravity 日期]` 留言，并把本文件里的状态改为「待审查」。
- **UI 约定沿用 Phase 1**：速度单位 `MB/s`；设置页分组默认折叠；错误提示要给下一步操作（去验证、去源管理、换一个），不只显示错误码。

### 6.4 Claude 审查重点
- 批次 1：SSRF 判定是否覆盖 IPv6 / IPv4 映射 / DNS 重绑定（以连接时的实际地址为准）；重定向是否逐跳检查并剥凭据；签名校验与 TOFU 指纹；正则守卫；日志脱敏；开源规则的许可证与署名；WebView 安全配置逐项核对；ProxyController 的回环绕过；一个源失败不拖垮整页；分享内容无 Tracker / passkey。
- 批次 2：网关是否可能被当成开放代理；凭据只发给同一个可信域；签名 URL 和 API Key 不落地；和 V7-39 的改动不冲突；Zip Slip 与解压炸弹；字幕文件随任务删除。
- 批次 3：文档与代码一致；Auto Backup 排除项。

### 6.5 P2-00 补丁 C 验收清单

- [ ] 首次安装后，打开源管理能看到内置源。
- [ ] 人为损坏一条内置规则后，其余源仍可用，源管理顶部显示被拒文件与原因，可点「重试加载」。

---

### 6.6 P2-00 补丁 D 验收清单

- 用同一 1.68 GB 视频记录预览首帧耗时，确认预览在当前 swarm 能持续供给所需分片时能在合理时间内出画面。等待时预览与播放都显示速度与 peer 数，零节点或持续零速有说明。记录样本网络条件与实际耗时。
- 从 `BtIndex` 核对识别出的索引位置及所选分片范围，从 `BtTorrent` 核对连接数、速率、分片优先级和 deadline。确认退出预览、退出播放和拖动时应用日志将主动关闭归为 D，真实分片等待超时为 W 并带分片号与等待时长。种子详情复制的诊断可对照最新等待记录。
- 速度本身受 swarm 和网络限制。本补丁只保证可见、可诊断及正确设置优先级，下载吞吐量无提速承诺。

## 7. Phase 2 端到端验收路径
> 内置开源规则可用 → 订阅一个规则地址并确认 → 测速选出可用镜像 → 搜索番号，结果与封面正常（带 Referer）→ 打开作品详情 → 直连播放在线 `.m3u8`，拖动 → 开启代理后再播（走网关）→ 退出，从历史续播 → 回到详情页选一个磁力「预览 10 帧」→「边下边播」→ 播放中在线搜字幕（OpenSubtitles 与规则源），一键加载 `.ass` 不乱码不出方块 → 推一个坏版本规则，自动保留上一版；手动回滚 → 遇到盾页时，浏览器会话过盾后列表恢复 → 开着 WebView 代理时本地 `127.0.0.1` 流播仍正常 → 强杀进程冷启动，源配置、订阅、历史都在。

---

## 8. 风险与【待验证】
1. **开源规则的形式和许可证**（U1）：如果是代码而不是声明式 JSON，只能手工转写，工作量会明显变大；许可证不允许分发的只能做成订阅、不内置。
2. **mpv 直连时请求头是否作用到所有分片和密钥请求**【待验证】：ffmpeg 的 HLS 读取一般会沿用 `http-header-fields`，但 Cookie 由重定向设置、或密钥在另一个域时可能失效；不行就该源只走网关。
3. **Cloudflare 指纹绑定**：WebView 过盾后同步 Cookie 给 OkHttp 不保证可用（DESIGN.md 第二部分 §四.3 已写明），所以允许该源的 HTML 一直走浏览器会话；媒体也被盾时只能「外部浏览器打开」。
4. **ProxyController 是进程级全局设置**：改 WebView 代理会影响所有 WebView；必须保留回环绕过。
5. **站点改版导致规则失效**：靠签名校验和测速尽早发现，源管理页明确显示「规则已失效」，等上游规则更新后重新导入或订阅更新；客户端不做自动修复。
6. **系统 CJK 字体能否被 libass 读取**【待验证】，不行就内置子集字体，APK 变大。
7. **OpenSubtitles 对番号类内容覆盖可能偏少**【待验证】，免费额度有限；主要靠规则型字幕源补充。
8. **Codex 额度**：额度不够时 P2-14 先砍；批次 2 的字幕部分可以顺延到批次 3。
9. **法律与内容**：规则与订阅内容来自第三方开源仓库或用户，App 本身不托管内容。

---

## 9. 要新增的 JVM 单测（登记到 EngineJvmChecks）
- SSRF 地址分类（IPv4 私网、回环、链路本地、组播、IPv6 ULA / 链路本地 / IPv4 映射、非 https）。
- 重定向：跨域剥 Cookie / Authorization，超过 5 跳失败，跳到私网失败。
- 规则 schema 与语义校验：缺字段、超长正则、非法模板变量、`sourceId` 命名空间。
- 声明式抽取：本地夹具 HTML 的列表、详情、磁力、流地址抽取；正则超时视为规则损坏。
- 开源规则导入：用仓库里的几条样例规则做输入，转换结果与期望一致，转换报告列出未支持字段。
- 订阅：签名正确 / 错误、sha256 不符、公钥变化被拒绝、失败保留旧版、回滚、未签名来源不自动更新。
- 镜像判定：OK / CHALLENGE / SIGNATURE_MISMATCH。
- 番号规范化。
- HLS playlist 改写：master、media、KEY、MAP、MEDIA、BYTERANGE、相对路径、伪造 ID 被拒绝。
- 字幕解压守卫：Zip Slip、解压炸弹、条目数上限、非字幕文件被忽略。
