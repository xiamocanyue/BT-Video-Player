# BT Player (BT-Video-Player)

一款面向 Android 手机的**番号磁力搜索 + BT 下载 + 播放器（含 BT 边下边播）一体化应用**（无自建服务端依赖），基于 **Kotlin + Jetpack Compose (Material 3) + libtorrent4j + libmpv JNI** 构建。

> 支持 Android 10 及以上的 arm64-v8a 手机。P2-32 下载调度与智能预览已完成编码打包并覆盖安装，待真机对照验收，详见 [PHASE2_WORK.md](PHASE2_WORK.md#p2-32) 与 [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。

## 核心功能

- **磁力搜索与直达磁力站**　支持聚合搜索（内置 10 条规则，按哈希去重、分页、筛选与排序、按原文搜磁力）与**内置 17 个分类磁力网站直达搜索**（综合磁力 / 动漫影视 / 番号资料 / 通用网页），一键直开内置浏览器并自动嗅探磁力与 `.torrent` 链接，支持手动过盾、单条操作与多条并行批量解析。内置浏览器使用独立 WebView 会话，兼容常见 VPN Fake-IP（`198.18.0.0/15`）并严格拦截本地/内网 SSRF 地址。
- **并行批量解析与下载**　支持磁力、裸哈希、名称+磁力混排文本与本地 `.torrent` 导入，多条磁力 4 路并行解析，逐项展示详情诊断与可选文件树；已完成文件可导出至 `Download/BTPlayer/`，图片可存到 `Pictures/BTPlayer/`。
- **智能 10 帧预览（P2-32）**　基于容器真实关键帧索引（支持 MP4 双时间基与前置空编辑 `elst`、MKV/WebM 保守回退）规划下载分片，滚动维护少量缺图目标；采用每槽独立状态机按就绪顺序出图，缺片槽短时让行、到片后在固定十格原位自动补图，并实时持久化 `partial` 缓存清单。临时试看默认预算 32 MiB，已加入下载或主动放宽预算时不限。
- **双轨边下边播与带宽协调（P2-32）**　同时维护视频（含前置关键帧）与当前音轨的独立时间窗口预读，互不挤占且不提权双轨之间的空隙片；普通缺片保持 `BUFFERING` 与当前 `SurfaceView`，禁止缺片降级系统播放器，数据到达后自动续播。支持按「磁盘可连续播放时长」动态协调其他运行中后台任务的单任务下载限速（设置页提供独立开关，暂停/退出后自动还原原限速）。
- **播放体验与分片诊断**　支持 BT 边下边播与已完成文件本地直读、避开缺音频段的已缓存吸附进度条、手势快进、倍速、画面比例、内封与外挂字幕；缓冲时展示真实缺片轨道与等待秒数、磁盘可连续播放秒数以及统一 `MB/s` 两位小数速率，并提供分片级队列与节点可用性诊断报告。
- **管理**　首页、搜索、历史、设置四个入口。清理下载文件保留历史和恢复入口，历史可单独删除。支持深浅主题与强调色切换、隐私保护开关与脱敏诊断日志导出。

---

### 预览与播放的分片优先级

BT 流式播放开始时，应用会停止同一任务和其他任务的网络预览，撤销预览分片期限和关联读取。只要还有流式播放会话（包括临时暂停），新预览就不会申请下载分片。已有的预览缓存和已下载完整的视频仍可在本地使用。最后一个播放会话关闭后，可手动重试缺失的预览画面。

该规则独立于「播放时带宽协调」开关，不改变普通下载的选择、限速或暂停设置。已经发送给节点的请求可能仍有少量数据在途。

## 技术栈与项目结构

- **语言与 UI**：Kotlin、Jetpack Compose、Material 3、Navigation Compose、Coil
- **数据与配置**：Room (KSP，schema 4 / `btplayer-v4.db`)、DataStore Preferences
- **BT 与流媒体**：`libtorrent4j` (`2.1.0-39`)、`libtorrent4j-android-arm64`、Ktor Network/CIO、OkHttp、JNI (`btpiececopy`)
- **播放内核**：`libmpv` JNI 桥接 (`mpv_bridge.cpp`)、`ndk-build` (`Android.mk`)，仅构建真机 `arm64-v8a`（满足 Android 15/16 16KB 页对齐要求）

```text
app/src/main/
├── assets/rules/            # 10 条内置磁力规则、JSON Schema 与开源许可证
├── cpp/                     # libmpv JNI 桥接与 libtorrent Piece 零拷贝 JNI (Android.mk)
└── java/com/btplayer/app/
    ├── core/                # 诊断日志、模型、网络策略/Tracker/公共缓存、存储隔离与原子快照
    ├── data/                # Room 数据库、Repository、DataStore 设置
    ├── domain/              # 引擎、源与播放器契约接口
    ├── engine/
    │   ├── bt/              # TorrentCoordinator、PieceScheduler、BandwidthCoordinator、PieceReader、NativeTorrentSession
    │   ├── stream/          # LocalRangeServer (HTTP 206 回环服务)
    │   ├── player/          # ContainerSeekIndex、PlaybackByteTime、MpvPlayerController、PlaybackBackends
    │   ├── preview/         # FramePreviewEngine、PreviewSampling、PreviewFrameCache、PreviewBlockCache
    │   └── source/          # 声明式规则引擎、内置规则加载、多源聚合与镜像切换
    └── ui/                  # 4 Tab 页面、直达磁力站搜索、内置浏览器嗅探、批量解析、10 帧预览、播放器 HUD
```

## 项目文档

- [架构、工程约束与协作规则](DESIGN.md)
- Phase 1 已验收，保留[回归路径与暂缓项](PHASE1_PLAN.md)和[技术风险记录](PHASE1_WORK.md)。
- Phase 2 的[计划与状态](PHASE2_PLAN.md)、[未结项与交接](PHASE2_WORK.md)和[P2-32 实施与验收说明](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。

---

## 构建与校验

### 环境要求
- JDK 17（`JAVA_HOME`）
- Android SDK：`platforms/android-36`、`build-tools/35.0.0`、`ndk/29.0.13846066`（使用 `ndk-build`，无需 Android Studio 或 CMake）
- 最低支持系统：Android 10 (`minSdk = 29`)，目标架构：`arm64-v8a`

### 编译与测试命令（Windows PowerShell）
```powershell
$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$env:GRADLE_USER_HOME = 'D:\Gradle'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'

# 构建 arm64-v8a Debug APK 并编译单测类
.\gradlew.bat :app:assembleDebug :app:compileDebugUnitTestKotlin --no-daemon

# 校验 16KB 页对齐与 APK 签名
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
```

离线环境若存在 `build/p231-offline.gradle` 与 `D:\BtChecks1212`，可配合 `EngineJvmChecks` 执行全量 184 项 JVM 回归与 APK 规则资产一致性检查（详见 [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md#构建与交付)）。

## BT 同名字幕

播放种子中的 `电影.mkv` 时，播放器会识别同目录里的 `电影.srt`、`电影.zh-CN.ass`、`电影.cht.ssa`、`电影.en.vtt` 等文件。每份支持的字幕下载并校验完成后会出现在「字幕 → BT 同名字幕」，无需重新打开视频。已下载完成的 BT 视频也支持这项功能。

使用 Android 系统播放器播放已下载的视频时，只从同名 SRT 中选择字幕。ASS、SSA 和 VTT 不占用 12 个候选名额。

默认根据文件名优先选择简体中文，其次是繁体中文。先到的字幕可先用，优先级更高的字幕到达后会自动切换。手动切换、关闭或导入字幕后，本次播放不再自动切换。可在「设置 → 字幕管理 → BT 同名字幕优先语言」选择简体、繁体、英文或手动，下次播放生效。

播放器会在筛选前识别文件名后缀中的语言标记，例如 `电影.[简].srt`、`电影.【繁】.ass` 和 `电影.英.srt`。标为「简英双字」或「繁英雙字」的字幕也能匹配英文偏好。

只匹配视频同名或同名加英文句点后缀的 SRT、ASS、SSA、VTT 文本字幕，单个文件不超过 4 MiB。每个视频按优先级最多自动处理 12 份。不会向在线字幕源发送搜索请求。

## 按视频记忆字幕

播放器分别记住每个视频的字幕延迟、字号、手动选择的字幕轨和关闭状态。再次播放时，BT 同名字幕通过校验后会恢复上次选择和编码。未经手动选择的字幕仍跟随全局语言偏好。

同名字幕超过 12 份时，播放器会在 12 条候选中给上次手动选择的有效字幕留一个位置。更改全局语言偏好后仍可恢复这条字幕。

手动加载本地或在线字幕后，应用会在该视频的私有目录保留所选字幕的原始内容和编码。播放中若原文件已移除或读取权限失效，仍可用这份副本更改编码。ZIP 只保留选中的字幕文件，改选其他条目仍需要原压缩包。

播放结束时清理多余副本，原文件和已下载的字幕不受影响。清除缓存或移除 BT 任务可能同时清除该视频的字幕记忆。

点「字幕 → 重置本片字幕」可恢复自动选择、零延迟和默认字号，其他视频的设置保持不变。

## 外挂字幕编码

在播放器打开「字幕 → 本地外挂」，选择 SRT、ASS、SSA、VTT 文件或包含字幕的 ZIP。先看预览，再点「加载字幕」。默认自动识别，简体中文乱码时可试 GBK 或 GB18030，繁体中文可试 Big5，也可选择 UTF-8、UTF-16LE 或 UTF-16BE。西欧语言的重音字母或英文弯引号显示异常时，可手动选择 Windows-1252。

本地或在线下载的 ZIP 里有多份可用字幕时，先按文件名和目录选择要看的语言或集数。进入编码预览后，可以点「重新选择 ZIP 字幕」换一份。系统播放器回退模式下只列出 SRT。只有一份可用字幕时会跳过选择。

通过「本地外挂」或「已下载」再次打开同一 ZIP，可以把不同语言分别加载为独立轨道。同名轨道以编号区分。再次加载同一条目会沿用它的编码并更新该轨道。通过「更改外挂字幕编码」改选其他条目时，仍会替换正在编辑的轨道。

播放中选中已加载的外挂轨，点「更改外挂字幕编码」即可从原文件重新预览。点「应用编码」后生效，取消则保留原字幕。更改仅用于当前视频的这条外挂轨，不改写原文件。

## 字幕同步

播放器的「字幕控制」支持按 100 或 500 毫秒微调，点「精确设置」可输入 0 至 60000 毫秒的整数。字幕比声音慢时选「提前」，比声音快时选「延后」。点「重置」恢复零偏移。系统播放器回退模式下，只有选中由应用控制显示时间的外挂 SRT 轨道时才能调节。

## ASS 中文字幕

内封和外挂 ASS 字幕会自动使用可用的中文字体。字幕指定的字体缺失时，播放器优先使用系统 Noto Sans CJK SC，无法读取时使用内置的 [BT Subtitle Han 字体子集](app/src/main/assets/subtitle-fonts/NOTICE.txt)。无需联网或手动设置。部分生僻字和扩展区汉字仍依赖设备或视频自带的字体。

如果预览里已经是乱码，可先更改外挂字幕编码。预览正确、播放时却显示方块，通常是字体缺字。

## 字幕样式

打开「设置 → 字幕管理 → 字幕样式」，可预览白色、暖黄或浅蓝文字，选择默认、上移或较高位置，并按需开启半透明黑底。点「应用」后所有视频共用这套样式。点「取消」保留当前设置，点「恢复默认」后再应用即可还原。单片字号和同步偏移仍在播放器的「字幕控制」中调整。

显示播放控制栏时，靠近底部的普通文本字幕会临时上移。控制栏收起后，字幕自动回到选定的位置。播放器保留 [mpv 的 ASS 样式处理](https://mpv.io/manual/stable/#options-sub-color)，带有独立排版的字幕可能继续使用自带颜色和位置。

## 已下载字幕管理

在「设置 → 字幕管理 → 已下载字幕」可查看本地视频和 BT 视频的在线下载原件总数与文件大小，按视频整组删除或单独删除一份。ZIP 按一个原件统计。删除前会再次确认，整组内容发生变化时请核对刷新后的清单。视频、手动导入的外挂、本片设置以及播放器另存的字幕副本不在清理范围内。

本地视频已无播放记录时，用短标识区分视频。BT 存储不可用时，统计只包含可访问的字幕，重新挂载后可点「刷新」。

## 在线字幕

1. 在本地或 BT 播放器点「字幕 → 搜在线字幕」，应用会立即将识别出的片名或番号发送给所有已启用的字幕源，包括免 Key 源、已配置 Key 的 OpenSubtitles 和已启用的字幕订阅规则。没有可用关键词时，手动输入后点「搜索」。结果会标明来源，部分源失败时仍可使用其他结果。没有匹配时可修改关键词重搜，或点建议词直接重试。
2. 按语言筛选本次结果。「中文」包含简体、繁体和未注明简繁的中文字幕。混合返回时，可按字幕源标注的「简体中文」或「繁体中文」进一步筛选。点「下载并加载」，播放器保存原件并以 UTF-8 加载。需要修正乱码时，在「字幕控制」中选择该轨并更改编码。
3. 再次播放同一视频时，打开「字幕 → 已下载」即可离线加载，不触发在线搜索。原件保存在应用私有目录，BT 字幕按任务和文件索引分开存放，随任务移除。
4. 「已下载」显示当前视频的字幕总数、占用空间，以及每份文件的格式、大小和下载时间。点垃圾桶图标并确认，可单独删除一份下载文件。已加载的字幕仍能播放，之后调整编码或离线加载可能需要重新下载。

「设置 → 字幕管理 → 字幕源与 API Key」和播放器的「管理源」共用同一份配置。

- [Subtitles.website](https://www.subtitles.website/docs/) 无需密钥，使用访客额度，每天 10 次 API 请求，按 UTC 零点重置。搜索和下载都会发送请求。
- OpenSubtitles 需要 API Key。登录 [API Consumers](https://www.opensubtitles.com/en/consumers)，选择已注册的应用或注册应用，将 API Key 粘贴到应用内并保存。清除密钥即可停用。[官方说明](https://blog.opensubtitles.com/opensubtitles/how-to-build-a-movie-subtitle-finder-cli-with-python-and-the-opensubtitles-api)中免费接口的每个 IP 每秒 5 次请求和每日下载额度分别计算。本应用未登录字幕账号，使用匿名下载额度。
- 可在「源规则与域名」中启用 [字幕订阅规则](PHASE2_WORK.md#在线字幕搜索与下载)。

支持 SRT、VTT、ASS、SSA 和 ZIP，系统播放器回退模式仅支持 SRT。下载体小于 8 MiB，单文件最多 4 MiB，ZIP 最多 128 项、解压总量最多 16 MiB。不支持 RAR、7z。

---

## 双语字幕

在 libmpv 播放器里加载两条或更多字幕，先在字幕列表选择主字幕，再打开「双语字幕 → 选择副字幕」。普通文字字幕默认显示在画面上下两端。菜单会排除当前主字幕，编号用于区分同名轨道。

「字幕延迟」会同时调整两条字幕。先调整延迟再开启双语显示，副字幕也会沿用当前延迟。

「关闭副字幕」保留主字幕，「关闭字幕」同时关闭两条。把副字幕选为主字幕时会退出双语显示。副字幕仅在本次播放中生效，系统播放器回退模式仍使用单轨。

## 开发路线图

- [x] **Phase 1**　BT 下载、播放、预览与存储恢复已通过真机验收。
- [ ] **Phase 2**　P2-32 下载调度与智能预览（已编码打包，待真机对照验收）、P2-31 搜索与内置浏览器优化（含后端 Fake-IP 评估）、P2-33 下载重载续速优化、资料源、在线字幕及收尾。
- [ ] **Phase 3**　观看历史（BT / 本地）续播打磨、短磁力/口令二维码海报分享与多入口接收、发布打磨。
- [ ] **v8 远期评估**　libmpv 预览解码 PoC、Android 14+ 用户发起的数据传输作业。
