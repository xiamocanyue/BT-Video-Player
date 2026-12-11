# BT Player — Phase 2 工作记录（实现留言与三方审查）

> 条目内容、负责人、依赖和状态以 [PHASE2_PLAN.md](PHASE2_PLAN.md) §5 为准；本文件按条目记录实现留言、审查意见、回复、共享契约变更和断点。
> 留言格式与状态流转见 [DESIGN.md](DESIGN.md) 第三部分 §3：写在对应条目小节下，例如 `> [实现·Codex 12-11] 改了哪些文件 / 怎么验证 / 结果 / 风险或【待验证】`、`> [审查·Claude 12-11] …`、`> [回复·Antigravity 12-11] …`、`> 共享契约 · …`；不删别人的留言，结论变了就追加一条；状态变化同步改 PHASE2_PLAN.md。
> 条目真机通过后从两份文件删除，历史查 git。

---

## 准备阶段

### U1 开源规则仓库核对（许可证、格式；§4 规则格式定稿）
> [审查·Claude 12-10] 用户 12-10 给了四类参考项目，逐个在 GitHub 上查了 LICENSE 和文件格式：
>
> | 项目 | 许可证（GitHub 实查） | 格式 | 结论 |
> | --- | --- | --- | --- |
> | Predidit/KazumiRules | MIT | 根目录约 90 个 `.json`（含 `deprecated: true` 的旧规则）。字段：`baseURL`、`searchURL`（`@keyword` 占位）、`searchList` / `searchName` / `searchResult`、`chapterRoads` / `chapterResult`、`useWebview`、`userAgent` 等；选择器是 **XPath** | **内置**。只有「搜索 + 选集（线路 → 集）」，没有每日更新、榜单、磁力；播放靠 WebView 嗅探，对应 `access.media` 和 P2-13 的嗅探。导入时跳过 `deprecated`，固定 commit，保留 MIT 署名 |
> | Prowlarr/Indexers | **仓库没有 LICENSE 文件**（GitHub API `license: null`） | Cardigann YAML（v11）；README 写明定义每天从 Jackett 同步 | **不内置、不转写**。没有声明许可证，默认保留全部权利，不能随 APK 分发；转写成 JSON 也算衍生作品 |
> | Jackett Definitions | **GPL-2.0**（用户写的是 GPL-3.0，实查是 2.0） | 同上 | 不内置（GPL 有传染性，本项目不打算改用 GPL） |
> | metatube-sdk-go | Apache-2.0 | Go 代码 | 番号 / 榜单源手工转写的主要参考；内置时在「开源许可」页附 Apache-2.0 全文和署名 |
> | MDCx、JavSP | 用户给的是 GPL-3.0 + 非商用声明（未逐一实查） | Python 代码 | 只看站点结构，不照抄代码；手工转写以 metatube 为准 |
> | CloudStream、Legado | —（只作架构参考） | DEX 插件 / 规则可含 JS | 不用其规则（红线 1） |
>
> **对 §4 规则格式的影响**（P2-02 定稿时落实）：① 选择器字段增加 `xpath`，和 `sel` 二选一（Jsoup 1.19.1 有 `selectXpath`）；② 导入器把 `@keyword` 换成 `{query}`；③ 详情要能表达「线路 → 集」两级在线流；④ 规则声明自己支持哪些端点，只有搜索的源不参与每日更新和榜单。
> **Prowlarr / Jackett 的去向（待用户）**：建议 Phase 2 不做。以后要做的话，做成「用户自己填订阅地址，App 运行时把 Cardigann YAML 转成本项目格式」，App 本身不带任何规则文件。BT 磁力先由我们自己手写的番号站规则提供。
>
> [决定·用户 12-10] 不卡许可证，开源就能用（PHASE2_PLAN.md §0 U6）：上表「不内置」的结论作废，Jackett / Prowlarr 的公开站按 U8 由 P2-24 转写内置，只在「开源许可」页保留出处署名；GPL 只在公开发布 APK 时才有义务。

### G2 批次 3 diff 审查（Phase 1 收口门禁，审查意见写在 PHASE1_WORK.md §2）
（暂无）

---

## 批次 1：规则引擎 + 搜索 / 榜单 / 详情

### P2-00 方向清理（12-11）

> [实现·Codex 12-11] **P2-00 补丁 C：规则源加载容错与诊断。断点：补丁 C 待 Claude 审查。**
>
> - 加载与契约 · `BuiltinRulesLoader.kt` 对内置文件逐条读取、解码和校验。`SourceCatalog.kt` 及 `SourceRuleRepository.kt` 把有效规则同步入库。部分文件被拒时保留旧包已同步的内置规则，避免把无法读取的规则当成已移除。初始化失败后可自动重试，也可用 `SourceApi.kt` 的 `retryBuiltinRules()` 主动刷新。`builtinRuleLoadStatus` 提供文件级结果。Logcat 的 `BtSource` 记录文件名、被拒原因、成功条数及初始化异常的堆栈。
> - 界面与兜底 · `SourceManagementScreen.kt` 显示加载提示、重试和「复制诊断信息」。`BtPlayerRoot.kt`、`SearchRankScreen.kt` 在无可用源时引导打开源管理。`SourceCatalog.kt`、`DiscoverPager.kt`、`SourceManagementScreen.kt`、`SourceRouteState.kt` 兜底处理 `Throwable`，传播协程取消。
> - 崩溃记录 · `BTPlayerApp.kt`、`CrashLog.kt`、`DiagnosticLog.kt` 先写应用私有 `files/crash.log`，再转交系统原有 handler。文件最多 64 KiB，记录异常类型、堆栈帧和因果链，省略可能含凭据的原始异常消息。复制内容包含应用版本、规则结果和最近 200 行崩溃记录。
> - 测试 · `BuiltinRulesTest.kt`、`SourceReviewTest.kt`、`RuleSubscriptionTest.kt` 和 `EngineJvmChecks.kt`。验证坏规则隔离并实际同步有效规则、初始化失败后重试、加载与目录操作传播取消、`NoClassDefFoundError` 转为更新失败、搜索保留部分结果、崩溃文本脱敏与限长，以及 APK 规则资产的清单与字节对比。
>
> **逐文件 JVM 自检** · 与运行时共用 `BuiltinRulesLoader.load` 和 `RuleCodec.decode`。包内没有被拒的规则：
>
> | 文件 | 结果 |
> | --- | --- |
> | `jackett-sukebeinyaasi.json` | 通过 |
> | `jackett-thepiratebay.json` | 通过 |
> | `jackett-torrentkitty.json` | 通过 |
> | `jackett-u3c3.json` | 通过 |
>
> 混合包测试确实拒绝了 `bad.json`（规则 JSON 字段无效或缺失）及 `missing-runtime.json`（规则处理失败，`NoClassDefFoundError`）。TorrentKitty 随 P2-27 提交 `a64bce3` 加入，当时有两镜像的实页记录、保存的夹具和精确番号抽取测试。P2-00 原报告的三条早于该提交，P2-27 的真机验收仍待完成。
>
> **验证**
>
> - JDK 17、Android SDK Build Tools 35.0.0。设置 `GRADLE_OPTS=-Dorg.gradle.workers.max=1`，执行 `.\gradlew.bat :app:compileDebugKotlin :app:compileReleaseKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon`，通过。
> - `D:\JDK17\bin\java.exe -Dfile.encoding=UTF-8 -cp $classpath com.btplayer.app.engine.EngineJvmChecks` 实跑 **116 项全绿**。Classpath 使用 Debug / DebugUnitTest 编译产物、测试资源、Android stub 及现有缓存依赖（包括 DataStore 与 Bouncy Castle）。
> - `.\gradlew.bat :app:assembleDebug --no-daemon` 成功。以同一 classpath 运行 `EngineJvmChecks --apk app/build/outputs/apk/debug/app-debug.apk`，`assets/rules/` 的所有文件与源码清单及字节一致。`zipalign -c -P 16 4`、`apksigner verify --verbose` 通过，14 个共享库均为 `arm64-v8a`。APK SHA-256 为 `75EC966B16FAEA9452DB146AFECAAFD1E3221454B5B6ED852CAA65945E6140DC`。
>
> **【待验证】** · ADB 无设备。真机首次安装打开源管理，核对四条规则可见、点「检查更新」不退出、番号搜索和无源跳转。用故障构建验证被拒提示、其余源可用和重试恢复。核对 `BtSource` 日志、崩溃后系统原有处理与重启后的「复制诊断信息」。

> [实现·Codex 12-11] **P2-00 补丁 D：下载/预览/播放可诊断性与调度。断点：补丁 D 待 Claude 审查。**
>
> - 下载与等待 · `DownloadLogSampler.kt`、`TorrentCoordinator.kt`、`TorrentModels.kt`、`DiagnosticLog.kt`、`PieceReader.kt`、`LocalRangeServer.kt`。周期 `BtTorrent` 日志全局每 5 秒最多一条，记录 payload 速率、连接 peer/seed、校验进度、优先级和 deadline。等待记录统计分片和耗时。主动关闭和被替代的读取为 D，真实分片超时或不可用为 W。新增诊断只使用计数、分片范围、固定状态和本地句柄编号。
> - 索引与调度 · `ContainerSeekIndex.kt`、`PlaybackPieceWindow.kt`、`PieceScheduler.kt`。回退窗口覆盖头尾；从已校验的容器索引头确认 moov/Cues 后，把头部和完整索引范围一起升优先级。码率决定前向播放窗口，窗口内前三个缺口滚动设 deadline。关闭会话撤销会话请求并保留实际下载进度及已有下载意图。
> - 预览 · `FramePreviewEngine.kt`、`PreviewSampling.kt`、`PreviewModels.kt`。拆出准备、解码就绪、取帧、释放和结果收尾。关闭取消 HTTP 与索引探测，等待它们退出并保留已写入的帧。JVM 夹具对照拆分前的抽样流程，验证本地、无时长、渐进取帧及预算结束时的请求顺序、去重帧、排序和完成状态。
> - 界面与回归 · `WaitingForData.kt`、`PlayerActivity.kt`、`PlayerScreen.kt`、`BtPlayerRoot.kt`、`PreviewFramesScreen.kt`、`TorrentDetailScreen.kt`。等待时展示速度与 peer 数，增加无节点、持续零速说明及详情页「复制下载诊断」。`DownloadDiagnosticsTest.kt`、`PreviewSamplingTest.kt` 登记到 `EngineJvmChecks.kt`，覆盖实等超时、取消和缺片日志级别、诊断限频与脱敏、跨出旧尾窗的 MP4 moov 调度及抽样等价。
>
> **验证**
>
> - JDK 17、Gradle 8.14.3、Android SDK Build Tools 35.0.0。设置 `GRADLE_OPTS=-Dorg.gradle.workers.max=1`，执行 `.\gradlew.bat :app:compileDebugKotlin :app:compileReleaseKotlin :app:mergeDebugNativeLibs :app:compileDebugUnitTestKotlin --no-daemon`，通过。
> - `D:\JDK17\bin\java.exe -Dfile.encoding=UTF-8 -cp $classpath com.btplayer.app.engine.EngineJvmChecks`，**120 项全绿**，原 116 项断言保留。JVM 使用 Debug 和 DebugUnitTest 编译产物、测试资源、Android stub 及已有运行库。
> - `.\gradlew.bat :app:assembleDebug --no-daemon`、`EngineJvmChecks --apk app/build/outputs/apk/debug/app-debug.apk`、`zipalign -c -P 16 4` 和 `apksigner verify --verbose` 通过。四条内置规则及许可和 schema 资产与源码一致，14 个原生库均为 `arm64-v8a`，APK v2 签名有效。交付 `D:\Antifravity_download\BTPlayer-patch-D-debug.apk`，131940791 字节，SHA-256 `471E09D41A7059B6E78BC2986EC00DC72FCBDC2C7CAF89BB1CABF9B7260E137C`。APK 沿用工作区已有的两处规则正则转义修正，这两处仍在原未提交状态。
> - 比对新旧 APK 的 DEX `code_item.insns_size`，`FramePreviewEngine.run` 从 **28,986** 降至 **270** 个代码单元。准备、解码就绪、抽样、清理中最大的已拆分实现为清理协程体，共 1,456 个代码单元。JVM 验证了抽帧流程的等价输出，Android 解码与 ART 实际编译状态留待实测。
>
> **【待验证】** · 同一 1.68 GB 视频记录首帧耗时、moov 所在分片与实际请求范围，核对等待时的速率与节点显示、零速提示和复制诊断。测试正常退出、快速进出、拖动、持续下载、真实超时及 Android 原生解码器日志，复核 ART/JIT 日志。本次保留设备上的现有安装。速度由 swarm 与网络共同决定。

### 共享契约（PHASE2_PLAN.md §3.4）
> [分工调整·用户 12-10] Antigravity 额度不足，批次 1 的 P2-06 / P2-11 / P2-12 UI 骨架改由 Codex 做；1a 与 V7-39 同一次在主力会话里执行。
>
> [实现·Codex 12-10] `SourceApi.kt`、`ActorAndSourceModels.kt`、`PlaybackModels.kt`、`NoOpSourceServices.kt`、`FakeSourceServices.kt`、共享注入 `BTPlayerApp.kt` / Kotlin、arm64 原生合并及 JVM 测试编译通过，EngineJvmChecks **39 项全绿**；核对 Fake 仅在 debug 编译输出中，main 无引用；Room schema 2 / 正式容器注入 NoOp；Fake 放 debug 源集，供 UI 骨架和 Compose Preview 手动注入，并与正式注入隔离 / 【待验证】实际规则、网络、浏览器与 UI 接线在后续步骤。
>
> 共享契约 · 接口 `SourceCatalogApi`、`DiscoverApi`、`SubtitleSearchApi`；类型 `SourceResult`、`FeedKind`、`FeedPage`、`SourceAction`、`SourceError`、`BrowserRequest`、`SourceCapabilities`、`SourceHealth`、`SourceProvenance`、`SourceSummary`、`SubscriptionTrust`、`SubscriptionRule`、`SubscriptionPreview`、`UpdateResult`、`MirrorProbeStatus`、`MirrorProbe`、`DetailResult`、`MediaDetail`、`MagnetCandidate`、`StreamLine`、`StreamEpisode`、`StreamCandidate`、`StreamRef`、`CoverRef`、`SubtitleQuery`、`SubtitleCandidate`。
>
> - `feed/search` 是 `Flow<FeedPage>`，按页累积并以 `complete` 标记收尾；`DiscoverFeedItem` 加默认字段 `cover`、`exactCodeMatch`、`alternateSources`，兼容旧封面字符串调用，下一步改用带 `sourceId` 的 `CoverRef`。
> - `SourceResult` 统一承载目录操作、浏览器续接、字幕的业务错误；`SourceError.action` 给出浏览器、源管理或重试建议；`DetailResult` 区分失败与无资源。
> - `SourceSummary` 复用 `SourceRuleSummary` 的来源、启用和版本字段，补当前镜像、健康、错误、许可证和出处、订阅信任与 U1 能力声明。`SubscriptionPreview` 区分签名发布者/指纹与未签名；`UpdateResult` 四态，`MirrorProbe` 四态并记录首字节耗时。
> - 在线流按线路→集组织，候选支持浏览器嗅探且只带不透明 `StreamRef`。`PlaybackTarget.Online.streamRef` 默认空，只用于本次打开，历史和分享继续用已有的稳定标识。封面、浏览器请求、订阅、镜像与候选的 `toString` 隐藏敏感内容。
>
> [审查·Claude 12-10] **契约 1a 通过**：增量 `Flow`、带 `sourceId` 的 `CoverRef`、不透明 `StreamRef`、`SourceResult` 不抛异常、错误带下一步操作、脱敏 `toString`、Fake 只在 debug 源集、正式注入 NoOp、Room schema 2，都符合要求。用户 12-10 追加了 U2、U7–U9（PHASE2_PLAN.md §0），要补下面 5 处，并入 1b。只加带默认值的字段或新接口，已有调用点不改：
> 1. **结果的资源标记**（U7）：`DiscoverFeedItem` 加 `availability`，含 `magnetCount: Int?`（null 表示未知，0 表示没有）和 `online: Boolean?`。
> 2. **演员**（U2、P2-25）：新增 `ActorCandidate(sourceId, actorKey, name, avatar: CoverRef?, alternateSources)`；`FeedPage` 加 `actors` 和 `interpretedCode`（输入被识别成番号时为规范化后的番号）；`DiscoverApi` 加 `actorWorks(sourceId, actorKey, page): Flow<FeedPage>`；`MediaDetail` 加 `actors: List<ActorCandidate>`，保留 `actorNames`；`SourceCapabilities` 加 `actorSearch`、`actorWorks`、`magnetSearch`。
> 3. **跨源磁力**（P2-26）：`MagnetCandidate` 加 `infoHash`、`sourceIds`、`seeders`、`title`；`DiscoverApi` 加 `magnetsFor(detail): Flow<MagnetPage>`，第一次发出本源磁力，之后陆续并入其他磁力源的结果，带每源错误和 `complete`。不塞进 `detail()`，免得最慢的磁力站拖住详情页。
> 4. **浏览器续接不只用于列表**：`BrowserRequest` 加用途（列表 / 详情 / 演员 / 磁力），`continueWithBrowserHtml` 改为返回密封结果（列表页 / 详情 / 磁力页）。现在只有 NoOp 和 Fake 实现它，改签名没有成本。
> 5. **复制磁力**（U9）：加一个纯函数，把磁力缩成只留 `xt`（btih，可带 `dn`）的短链，分享和复制共用，配 JVM 单测。
> 小问题：`DiscoverFeedItem.coverRef: String?` 与 `cover: CoverRef?` 并存是过渡，1b 起 UI 只用 `cover`。

> [实现·Codex 12-10] 1b 补丁落在 `ActorAndSourceModels.kt`、`SourceApi.kt`、`ShortMagnet.kt`、`NoOpSourceServices.kt`、`SourceServices.kt`、`FakeSourceServices.kt`、Debug / Release 同名 `SourceServicesProvider.kt`、`BTPlayerApp.kt`、`ShortMagnetTest.kt` 和 `EngineJvmChecks.kt`。先通过 Debug Kotlin、arm64 原生合并和单测编译，再开始 UI。EngineJvmChecks 42 项全绿。另以 JVM 直接收集 Fake / NoOp 的 Flow，验证番号与演员搜索、每日更新与榜单分页、线路和分集、约 600 ms 两次增量、重复 hash 合并来源和限流错误，以及 NoOp 空完成结果。
>
> 共享契约 · `DiscoverFeedItem.availability` 新增默认构造的 `ResourceAvailability`，含可空 `magnetCount` 和 `online`。新增 `ActorCandidate` 与保存 `sourceId + actorKey` 的 `ActorRef`。在 `FeedPage` 增加 `actors` / `interpretedCode`，在 `MediaDetail` 增加 `actors` 并保留 `actorNames`，在 `SourceCapabilities` 增加 `actorSearch` / `actorWorks` / `magnetSearch`，在 `DiscoverApi` 增加 `actorWorks` / `magnetsFor`。 `MagnetCandidate` 增加 `infoHash` / `sourceIds` / `seeders` / `title`，`MagnetPage` 带磁力、按源错误和完成标记。 `BrowserRequest.purpose` 默认 `FEED`，续接返回 `SourceResult<BrowserContinuation>`，含 `Feed`、`Detail`、`Magnets`。新增纯函数 `normalizeInfoHash` 与 `shortMagnet`，将 v1 btih 统一成 40 位大写十六进制。
>
> 审查意见 1–5 均落实。为详情页显示进度，额外给 `MagnetPage` 加带默认值的 `completedSources` / `totalSources`，统计包含本源与已返回错误的源。短磁力选择只保留 `xt`，避免附带可选名称中的其他数据。旧构造调用原样保留，Room schema 2。
>
> Fake 开关在进程启动时读取。核对构建变体只有 Debug 与 Release。Debug 缺少开关文件时使用 NoOp，Release 固定使用 NoOp。
>
> ```powershell
> # 开启 Fake
> adb shell "run-as com.btplayer.app mkdir -p files"
> adb shell "run-as com.btplayer.app touch files/fake_sources"
> adb shell am force-stop com.btplayer.app
> adb shell am start -n com.btplayer.app/.MainActivity
>
> # 恢复 NoOp
> adb shell "run-as com.btplayer.app rm -f files/fake_sources"
> adb shell am force-stop com.btplayer.app
> adb shell am start -n com.btplayer.app/.MainActivity
> ```

> [实现·Codex 12-10] 1b 交付核验。最终 Debug 编译、原生库合并与单测编译通过，EngineJvmChecks 42 项全绿，Fake / NoOp 数据检查通过。Release Kotlin 编译通过，字节码确认 Release provider 固定返回 NoOp，main 无 Fake 引用。`:app:assembleDebug`、`zipalign -c -P 16 4` 与 `apksigner verify` 均通过，APK 内 14 个共享库均为 `arm64-v8a`。成品位于 `D:\Antifravity_download\BTPlayer-debug.apk`，复制后 SHA-256 与构建产物一致，为 `CA7E08AB3B0621581F87CE5E24BF6F14E4338828CDF56A5C2F2BEA11EA0720DC`。
>
> 【待验证】ADB 当前无连接设备，真机交互和 Fake 开关实机待验收。五个 Fake `@Preview` 入口均在 Debug 源集并已编译。项目当前缺少 Compose Preview 工具依赖，使用 Debug 源集内的注解声明保留入口，IDE 渲染待验证。接入官方 Preview 工具依赖时移除该注解声明。

> [修正·Codex 12-10] 1b 返工，状态待审查。Debug Kotlin、arm64 原生库合并、单测编译与 Release Kotlin 通过。EngineJvmChecks 实跑 55 项全绿。
>
> - M1：`ShortMagnet.kt` 委托 Phase 1 `HashNormalizer`，畸形显示名回退时只去掉 `dn` 再解析，其余畸形 hash 仍拒绝。短链期望由大写改为 Phase 1 的小写，`normalizeInfoHash` 的去重键继续大写。新增 `ignoresUnencodedOrIncompleteDisplayNames`、`preservesV2Only`、`preservesHybridSwarmAliases`。
> - S1：`MagnetDate.kt` 在构建候选时转换日期，`SourceRouteState.kt` 抽出稳定排序。未知做种数排在 0 后，未知日期排在相同做种数内最后。P2-10 同步。新增 `magnetDatesParseStrictly`、`magnetSortUsesSeedersThenEpochDayStably`。
> - S2/S3：`SourceServicesProvider.kt` 注入 files 目录，覆盖开关文件存在、缺失和同名目录。分页器由去重后新增作品数控制自动请求，空页保留手动按钮。新增 `debugProviderUsesOnlyExistingFlagFile`、`pagerMarksIncompleteFlowInterrupted`、`pagerMarksUpstreamAndFactoryExceptionsInterrupted`、`pagerStopsAutomaticPagingOnEmptyOrDuplicatePage`、`pagerRefreshCancelsOldRequest`。
> - S4：`BtPlayerRoot.kt`、`BtPlayerViewModel.kt`、`SourceRouteState.kt`、`SourceManagementScreen.kt`。详情和演员分页由各自导航条目的 ViewModel 保存，初次路由参数一次性移交，待移交缓存限 32 项。订阅确认在应用 ViewModel 作用域运行。新增 `routeHandoffsAreBoundedAndConsumedOnce`。【待验证】真机返回与滚动状态、旋转、确认过程中离开页面。
> - S5：`MediaDetailScreen.kt`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt`、`ParseTorrentScreen.kt` 在同一 `receiveTorrent` 入口携带原始磁力和意图。元数据就绪后下载保留现有文件选择，播放和预览沿用主视频选择及原动作回调。【待验证】真机交接与现有播放、预览限制。
> - S7：原入口分别直传在线引用、显示下载占位提示、分享含详情引用的文本，1b 改为统一进入详情。显式具备唯一有效磁力的卡片恢复播放、下载和短磁力分享，Fake 可搜索 `ABC-456`。【待用户】多磁力卡片是否加「选磁力」弹层见 PLAN 的 D1。【待验证】真机卡片三项操作。
> - S8：`SourceRouteState.kt` 以源 ID 和单调时钟保存 `Retry-After`，到期后可手动重试该源。Fake 限流源重试后提供一条新结果，其他来源和磁力保留。新增 `retryAfterExpiryIsSourceLocal`、`sourceRetryPreservesSuccessfulMagnets`。【待验证】真机按钮禁用、解锁、重试反馈。
>
> 共享契约 · 新增默认字段 `MagnetCandidate.epochDay`、`DiscoverFeedItem.uniqueMagnet`，新增可选实现的 `SourceMagnetRetryApi`。旧调用签名保留。

### P2-01 NetworkStack
> [实现·Codex 12-10] `SourceNetworkPolicy.kt`、`PinnedTunnelSocketFactory.kt`、`NetworkStack.kt`、`BTPlayerApp.kt` 和 JVM 测试。代做 Gradle 依赖，新增与根客户端同版的 OkHttp DoH 4.12.0。设置在下次出站前读取，配置变化重建客户端。代理隧道使用已经检查的目标 IP，TLS 继续验证原域名。直连 DNS 在连接前拒绝非公网结果，网络拦截器复核路由地址。重定向限 5 跳，跨源移除 Cookie、Authorization 等敏感头并禁用该链路的 CookieJar。每源并发 2，内存 CookieJar 独立，429 退避按秒数或 HTTP 日期。提供独立的直连回环客户端。DoH 引导 DNS 按 4.12.0 的 [systemDns 接口](https://raw.githubusercontent.com/square/okhttp/parent-4.12.0/okhttp-dnsoverhttps/src/main/kotlin/okhttp3/dnsoverhttps/DnsOverHttps.kt) 核对。
>
> JVM 新增 `sourceIpv4RejectsNonPublicRanges`、`sourceIpv6RejectsSpecialAndMappedPrivateAddresses`、`sourceDnsRejectsMixedOrReboundAnswers`、`sourceUrlRequiresHttpsUnlessExplicitlyAllowed`、`sourceRedirectScrubsCrossOriginHeaders`、`sourceRedirectCapsHopsAndRejectsPrivateDestinations`、`sourceDiagnosticsOmitSensitiveRequestData`、`sourceCookiesAndRetryIntervalsAreBounded`、`httpConnectUsesTheCheckedNumericAddress`，均通过。评估后保留 Phase 1 的 PublicMetadataCacheClient 独立路径，避免改变磁力解析的公共缓存请求行为。【待验证】Android 实机的 HTTP CONNECT、SOCKS5、DoH、限流与回环交互，代理仍须按指定 IP 诚实转发。
>
> 共享契约 · `AppContainer` 新增延迟初始化的内部 `sourceNetwork`。Release 的源服务仍固定 NoOp。

### P2-02 规则 schema v1 + 校验 + 声明式抽取引擎
> [实现·Codex 12-10] `RuleV1.kt`、`RuleValidation.kt`、`RuleExtraction.kt`、`RuleEngine.kt`、`BuiltinRulesLoader.kt` 和 `assets/rules/schema-v1.json`。使用已有 kotlinx.serialization 和 Jsoup 1.19.1。支持 CSS、XPath、JSON 路径，演员列表、磁力行、资源提示与线路分集。详情最多两个声明式附加请求，按源域名限制每次请求和重定向，URL 参数编码；Kazumi 的已有作品链接由详情端点在同源范围内解析。规则和文档分别限 256 KiB、2 MiB，正则限 512 字符和 200 ms；CSS 自带正则语法被拒绝，由受限 regex 字段执行。流 URL 存在抽取结果内部，`StreamRef` 只传不透明标识。
>
> JVM 新增 `rejectsMissingRuleFieldsAndOversizedInput`、`rejectsInvalidSourceNamespace`、`rejectsOversizedRegexAndCssRegexBypasses`、`rejectsIllegalTemplatesAndEncodesValues`、`extractsHtmlListUsingCssAndXpathAndKeepsUnknownHints`、`extractsDetailActorsMagnetsAndTwoLevelStreams`、`extractsJsonMagnetRowsAndActorsByEndpoint`、`additionalRequestsEncodeExtractedValuesAndRejectForeignHosts`、`regexDeadlineMapsToRuleBroken`，均通过。部分公开页面的抽取计数见转换报告。【待验证】Android 端 XPath、真实详情二次请求与在线播放。
>
> 共享契约 · `MagnetCandidate.code: String? = null` 承载磁力行抽取到的番号，沿用 1b 的 `epochDay` 与原日期字段。

### P2-24 开源规则导入器
> [实现·Codex 12-10] `app/src/test` 下新增 KazumiRules、Cardigann 与报表工具、固定版本夹具，代做 Gradle 测试依赖 SnakeYAML Engine。先生成 [转换报告](PHASE2_RULE_CONVERSION.md)，再输出 7 条已通过 schema 校验的 JSON 到 `assets/rules/builtin/`。开源许可数据保留 MIT 和 GPL-2.0 全文与固定出处。审阅了 KazumiRules、Jackett、Prowlarr、metatube-sdk-go 四个固定版本，跳过 77 条明确废弃的 Kazumi 规则与账号站点。
>
> JVM 新增 `kazumiConvertsPinnedXpathAndSkipsDeprecated`、`cardigannSplitsThePinnedKeywordConditional`、`cardigannUsesPinnedProwlarrDefaults`、`conversionReportListsUnsupportedTemplatesWithoutOutput`，均通过。DM84、7sefun、U3C3、sukebei.nyaa.si 和 TPB 有实页抽取记录。【待验证】AGE 和 xzh 搜索有效性、各源实页详情与播放。U8 中八个未转写的站点及缺失证据见报告。
>
> Windows 最终交付验证通过。运行 Debug Kotlin、arm64 原生库合并与单测编译、Release Kotlin 编译、EngineJvmChecks（实跑 **77 项全绿**），并运行 `:app:assembleDebug --no-daemon`。APK 通过 `zipalign -c -P 16 4` 和 `apksigner verify`，核对 14 个共享库均属 `arm64-v8a`，包含 7 条内置规则、schema 与许可数据。开发期导入器和测试 YAML 库未进入 APK。Release 字节码确认 provider 返回 NoOp，Fake 和预览位于 Debug。已复制到 `D:\Antifravity_download\BTPlayer-debug.apk`，大小 **122550947 字节**，SHA-256 为 `DE5296E37BB6009FD326BD2709ED724899B7113D9215265CFFF3823C4B1EC232`，与构建产物一致。当前 ADB 无设备，1b 真机交互、代理和规则实机待验收。

### P2-03 订阅、签名与回滚
（暂无）

### P2-04 镜像测速与故障转移
（暂无）

### P2-05 Coil 共用网络栈 + 按源 Referer
（暂无）

### P2-06 源规则管理页
> [实现·Codex 12-10] `SourceManagementScreen.kt`、`SourceComponents.kt`、`SettingsScreen.kt`、导航和 Debug 预览。源卡默认折叠，展开可看版本、当前镜像、最近错误、能力及出处。接入订阅预览与确认、更新、回滚、测速及地址覆盖。设置「关于」和源管理均可打开开源许可页，列许可证、仓库和 commit。Debug 编译通过，JVM 核对 NoOp 空目录与检查更新失败。开启 Fake 后可用 `https://signed.example.invalid/index.json` 与 `https://unsigned.example.invalid/index.json` 查看两种订阅预览。开关命令见「共享契约」。【待验证】真机弹窗、开关与操作反馈。真实规则管理和许可全文随后续条目接入。

### P2-07 网络设置生效与诊断
（暂无）

### P2-08 DiscoverService 聚合
（暂无）

### P2-09 番号规范化与匹配
（暂无）

### P2-10 详情解析
（暂无）

### P2-11 搜索页接真数据
> [实现·Codex 12-10] `SearchRankScreen.kt`、`DiscoverPager.kt`、`BtPlayerViewModel.kt`、导航和 Debug 预览。用累积快照接每日更新、日榜、周榜、月榜和搜索，支持 Material3 下拉刷新、触底分页、列表与网格切换、番号精确命中和资源标记。卡片打开详情，演员候选打开作品页。按源错误进入验证提示、源管理或重试。Debug 编译与 Fake Flow 检查通过，覆盖 `ABC-123`、`林晓`、榜单分页和部分源错误。开关命令见「共享契约」。【待验证】真机触底、下拉手势、封面与详情跳转，按源 Referer 随 P2-05 接入。

### P2-12 作品详情页
> [实现·Codex 12-10] `MediaDetailScreen.kt`、导航、ViewModel 和 Debug 预览。详情显示演员与线路分集，独立收集跨源磁力。磁力按做种数降序、日期降序排列，在线区复制首条有效短磁力，分享使用番号、标题和短磁力。三项磁力操作交给 Phase 1 的 `receiveTorrent(TorrentInput.Magnet)`，文件与动作继续在原解析页选择。Android 13 以下用应用提示，Android 13 及以上用系统剪贴板提示。Debug 编译、短磁力测试及 JVM 增量检查通过。开关命令见「共享契约」。【待验证】真机复制、分享、Phase 1 解析交接及增量错误操作，在线按钮保留下一批接入提示。

### P2-13 WebView 浏览器会话
（暂无）

### P2-25 演员搜索与作品列表
> [实现·Codex 12-10] `ActorWorksScreen.kt`、共享作品卡和分页器、ViewModel、导航和 Debug 预览。搜索 `林晓` 得到两源候选并保留关键词作品，从搜索和详情均可打开演员页。作品页显示演员名和来源并复用列表 / 网格与分页。路由只传临时 ID，含 `/` 的源标识和条目标识由 ViewModel 保管。进程重建后如果路由已失效，界面提示返回重进。关注 Tab 的两个入口更新为 Phase 3 提示。Debug 编译和两源演员各两页的 JVM 检查通过。开关命令见「共享契约」。【待验证】真机点击演员、返回和滚动。

### 批次 1 审查与验收（中途审 SSRF / 重定向 / 正则守卫；整体审 diff；用户验收）
（暂无）

---

## 批次 2：在线播放 + 在线字幕（V7-39 真机通过之后）

### P2-15 OnlinePlaybackResolver 实现 + 直连模式
（暂无）

### P2-16 受控 HLS 网关
（暂无）

### P2-17 在线播放 UI 与历史
（暂无）

### P2-18 SubtitleService
（暂无）

### P2-19 `.ass` 中文字体
（暂无）

### P2-20 字幕面板在线搜索 + 字幕源管理页
（暂无）

### 批次 2 审查与验收（网关改写与凭据域、解压安全；用户验收）
（暂无）

---

## 批次 3：收尾

### P2-14 书架无封面按番号补封面（可选）
（暂无）

### P2-23 Phase 2 端到端验收、Auto Backup 复查、文档同步、最终 APK
（暂无）
