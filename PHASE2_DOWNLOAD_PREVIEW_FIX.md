# P2-32 下载调度与智能预览

**交接给 Gemini · 待实施**　只读诊断已结束。以下六项共用一套索引和调度逻辑，一起开发、测试和打包。优先解决预览必须重进才出图、边下边播频繁等待两件事。阶段状态见 [PLAN](PHASE2_PLAN.md)，实施断点写入 [WORK](PHASE2_WORK.md#p2-32)。

从仓库根目录工作。下文源码路径相对于 [应用源码](app/src/main/java/com/btplayer/app/)。只修改正式源码和测试，沿用 Room schema 4。保留用户选择的文件、下载意图、网络限制、缓存、播放历史与已有本地播放回退。以下时间、窗口和并发参数为首轮建议值，做成可调整参数，按真机对照结果定值。

## 先复现两份不同的样本

2026-12-20，vivo V2551A，Android 16。分片编号从 0 开始。数字只用于复现与测试，禁止硬编码到业务逻辑。日志中的 handle 会变，用文件大小、分片大小和播放时间核对任务。

### A · 预览卡住，退出重进才补图

视频文件 1,945,890,842 B，2 MiB 分片，文件索引 0。MP4 尾部 `moov` 位于字节 1,941,021,552 至 1,945,890,841，含首尾。视频轨有两条 `elst` 记录，先空白 42 ms，再从媒体时间 0 播放。当前 `simpleEdit` 只接受单条记录，直接沿用会跳过此视频轨。

| 采样槽 | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 旧算法主片，另取下一片 | 0 | 92 | 185 | 278 | 371 | 463 | 556 | 649 | 742 | 835 |
| 索引算出的最近关键帧起始片 | 0 | 92 | 185 | 277 | 370 | 462 | 555 | 647 | 740 | 833 |

- 旧预取覆盖 3/10。后七项为索引推算，日志也实际观察到 277、370、462、555。槽 4 的目标为 2251.840 秒，最近同步帧约 2252.292 秒，大小 21,388 B，落在 370。BT 仍须下载校验完整分片。
- 18:37:11 和 18:37:36，370 连续两次各等约 25 秒，返回 `503 piece=DEADLINE busy=1`。18:37:45 离页取消，18:37:46 重进，下一秒槽 1、2 即可抽取。随后依次卡在 277、462、555。缓存清单最终为 partial，槽 0～5 已保存。
- 解码器已用最近同步帧。问题集中在按文件长度猜位置、预取队列过宽、单次读反复重试堵住串行解码。`Frame index` 在 finally 打印，不能当作出图成功。实际发布与 UI 加载另行计数。该任务为 PINNED，不能将停顿归因于 32 MiB 限额。

### B · 4966160 在 9 分钟附近反复缓冲

任务 3,165,503,031 B，视频文件 3,165,502,998 B，1 MiB 分片，时长 4876.701 秒，PINNED / RUN。文件平均消耗约 0.65 MB/s。18:40:38～18:41:09 的 4 次下载速率采样均值约 0.125 MB/s，15～21 个 peer、14～16 个 seed，只新增 2 个已校验分片。同期另一个任务采样约 0.68 MB/s。应用下载上限 0 表示不限速，上传设置 40000 kbps。后台竞争可能有影响，尚缺目标片可用性和同条件限速对照。

| 播放秒数 | 94 | 485 | 546.9 | 548 | 550 | 560 |
| --- | --- | --- | --- | --- | --- | --- |
| 视频分片 | 57 | 296 | 334 | 335 | 336 | 342 |
| 音频分片 | 76 | 420 | 474 | 475 | 477 | 486 |

- 索引核算区间 [546.9, 556.9) 秒，视频约 6.30 MB 位于 334～341，音频仅约 0.24 MB 却横跨 474～483。两组都缺时需覆盖 18 个不同的片。不要下载两组之间的整个空隙。分片 477 实测等待 7.8 秒，恢复约两秒又缓冲。仅看视频时间轴或任务总完成率会高估可播时长。
- `PieceScheduler.observePlaybackRead` 用最新读片覆盖单个 head。当前阻塞读可能只剩高优先级，没有独立期限。音频与画面交替读时需分别维持预读计划。最高优先级不能保证节点及时供片。

## 实施顺序

先把上面两组数字写成离线回归样例，补齐下文第 5 项的基础采样，再依次实现共享索引、预览、播放、跨任务策略和显示。以下接口名为建议，保持现有调用方兼容。

### 1 · P0 用真实关键帧规划下载

1. 扩展 [ContainerSeekIndex.kt](app/src/main/java/com/btplayer/app/engine/player/ContainerSeekIndex.kt)。保留 `locate` 和供现有播放使用的 `load`。新增轨道查询，返回轨道 ID、类型、时间范围、文件内字节起点与长度、同步帧标志。以紧凑表或按需窗口查询保存音频，避免为数十万个样本逐个建对象。保留读取上限、表大小校验、溢出和越界检查。
2. MP4 结合 `mvhd/mdhd` 两种时间基、`stts/ctts`、`stss`、`stsc`、`stco/co64`、`stsz` 计算位置。支持单条正常编辑及前置空编辑加正常编辑，区分 movie 和 media 时间单位。未知速率、复杂编辑或损坏表显式回退。预览选最近同步帧，播放 seek 选不晚于目标的可解码起点。MKV/WebM 的 Cues 仅作簇定位，缺少长度或音轨映射时采用保守估计。
3. 在 `engine/bt/TorrentCoordinator.kt` 的 `startIndexProbe / verifiedBytes` 附近为预览提供绑定当前 ref 的已校验读取，避免依赖仅为播放打开的引用。索引未齐先规划必要头尾，齐后在后台解析，不占协调器串行队列或主线程。按任务、文件、存储代次、长度与索引版本复用，清理或重新下载时失效。
4. 改 `engine/preview/PreviewSampling.kt` 与 `TorrentCoordinator.planPreview / previewBufferState`。保留原十个时间点。用文件在种子内的起点加样本起止偏移，映射到所有覆盖片，末字节为 `offset + length - 1`。同片去重，跨片全齐才标就绪。索引不可用时按比例估算，先查已缓存邻片，按实际读取纠偏，禁止整片区间盲目扩张。
5. 改 `engine/bt/PieceScheduler.kt` 的预算、计划和 `extendPreviewPlan`。先发可立即出图的槽与首图，再滚动维护 2～3 个缺图目标。真实缺片优先于推测邻片，避免一次把 18 个片都设为紧急。保留头尾独立计费、已校验数据免重复计费、大分片限制、PINNED 与临时预览的差异。

### 2 · P0 预览按就绪顺序出图

1. `takePreviewSamples` 当前在解码前移除 pending。改成每槽独立状态，从待片、就绪、解码中到成功、可重试或终止。仅成功或明确终止时移出队列。先发布缓存，已就绪的槽可跳过缺片槽。默认保留单解码器，禁止多个协程并发访问同一个 MediaExtractor、Retriever 或数据源。
2. 在 `FramePreviewEngine.decodeFrame` 调用 `PreviewDataSource.setReadDeadline`，每槽试用 3～5 秒读取预算，取任务剩余时间与单槽期限较小值。`RangePreviewDataSource.load/readRange` 收到 wait、短超时或未校验片时，记录真实缺片，结束本轮，释放本次 HTTP 等待，让下一槽运行。finally 恢复任务期限。同步平台解码不会因协程超时自动中断，须同时约束 OkHttp Call、取消在途读取并验证服务端等待按时释放。若解码器已失效，在原任务内有界重建。单槽失败不可关闭整张票据。
3. 等待实际缺片的槽在校验完成后重新入队，保留调度需求并设退避与重试上限，避免每 250 ms 重读同一片。区分主动取消、无进展、流量耗尽、解码失败。其他槽有进度不能续期当前槽。保留整任务约 25 秒无有效进展、5 分钟总上限。仍有可补槽时缓存状态为 partial。
4. `core/model/PreviewModels.kt` 给 `PreviewJobState` 添加带默认值的槽状态。`FramePreviewEngine` 写完 JPEG 后立即发出新状态，在同一串行写入路径调用 `PreviewFrameCache.write` 原子更新 partial 清单。防止旧任务晚到覆盖新状态，缓存写失败不丢已显示帧。保持时间戳和内容去重，兼容无 sampleIndex 的旧清单。
5. `ui/preview/PreviewFramesScreen.kt` 按 sampleIndex 固定十格，旧缓存顺序填空，不再用 `frames.getOrNull(slotIndex)` 压紧排序。显示各格等待、抽取、已出图或可重试，进度未知不编百分比。统计实际 UI 加载成功和失败。验收时保持页面不退出，刻意阻塞槽 4，其他就绪槽先出图，补齐 370 后原位补图。

### 3 · P0 音频和视频分别预读

1. `engine/player/MpvPlayerController.kt` 在索引可用、起播、恢复、切换音轨、seek 和重开时，以当前媒体时间或目标时间生成计划。关联播放会话、文件、seek generation、后端 epoch。用实际所选轨道匹配索引；不能确认音轨时保留真实读请求并标记估算。暂停时停止远端扩张，退出释放所有计划。
2. 通过 `TorrentCoordinator.postPlaybackSeek / advanceSeek / registerRead` 将两轨需求送到 `PieceScheduler.PlaybackWindow`。按时间分别维护视频和音频需求，合并后按片去重，取更早期限。实际 GET 可补充缺片，不得用单个 offset 清掉另一轨。旧代次的 hint、请求和回调不得回写新计划。无索引路径保留原单窗口。
3. `PieceScheduler.apply` 先处理当前阻塞和起播关键帧，再排未来 5～10 秒两轨缺片，接着预取至 10～30 秒，其他等待项排后。按片首次需要的时间计算相对期限。两个轨道有缺口时都保留紧急名额，限制总字节和同时设期限的片数。合并同片请求，调度只提交差量，避免每次轮询重置 deadline。过期需求及时撤销，保留其他会话仍在使用的片。
4. 保留 `engine/stream/LocalRangeServer.kt` 对请求代次、旧连接和 503 类型的处理。同片不同偏移的有效读取不可互相误杀。普通缺片维持 BUFFERING 和当前 Surface，数据到达且用户未暂停、焦点允许时续播。禁止缺片触发系统播放器降级。保留真实 EOF、同位置重试、已完成文件直读路径。

### 4 · P0 跨任务带宽协调

1. `TorrentCoordinator.applyTask / applyWindow / applyPolicy` 统一计算运行时播放需求。`PiecePriorityPlan` 的片优先级只影响所属种子。先核对项目锁定的 libtorrent4j 版本实际支持的单任务限速接口、0 与无限制语义，避免误用全局限速。
2. 优先用第 6 项的连续可播秒数判定紧急状态。可先试低于 5 秒或发生真实阻塞时收紧后台，超过 20 秒且持续稳定后逐步放开。加入滞回和最短调整间隔，未知缓存不能等同零。为后台保留最低服务量。上传仅在对照显示上行拥塞时适度调整，避免削弱互惠供速。
3. 临时策略按活动播放会话统计，只作用于其他运行任务。保存并恢复既有单任务限制，用户中途改设置时以新值为准。不改持久化偏好、RUN/PAUSE、勾选、仅 Wi-Fi 和全局上限。暂停、退出、播放失败、换源、网络切换、任务移除和重建后重新计算或撤销，避免异常退出遗留限速。
4. 带宽策略提供独立开关，先测仅双窗口，再在相同条件开启带宽协调。记录主任务和后台的有效速率、目标到片耗时和等待占比。无收益或影响后台时可独立回退，不调整全局连接数掩盖问题。

### 5 · P1 分片诊断

- 修改 `core/model/TorrentModels.kt` 中 `DownloadDiagnostics / downloadReport`，由 `TorrentCoordinator.downloadDiagnostics / publishDiagnostics` 发布。复用 `previewBufferState` 的下载队列快照，每秒最多一次，限定当前目标片。显示所属轨道、片号、优先级、期限、等待毫秒、已收块/总块、校验状态。可用节点数从绑定实际支持的 piece availability 获取，缺失显示未知，不能拿总 peer 或 seed 数替代。
- 区分任务 payload 速率、单位时间内新校验的目标字节、可播秒数增量。对本地等待、读失败、槽满、seek 取消分别计数。预览按槽记录请求时间、预计片、真实读取片、命中、让行次数、首次发布与真正显示时间。日志只写短期任务标识、代次、数值和原因，限频汇总，不写路径、磁力、票据或用户内容。

### 6 · P1 可连续播放时长

- 在 `engine/player/PlaybackByteTime.kt` 和 `domain/PlaybackAndPreview.kt` 增加可空的连续时长及估算标记。用校验位图和轨道样本表，从当前位置找每轨第一个必需缺口，取两轨连续终点的较小值，减当前位置并限制在剩余时长内。无音轨只算视频，seek 需覆盖前置关键帧。已有 mpv 缓冲与 BT 数据可能重叠，不得直接相加。区分磁盘连续可读与已经解码的缓冲。
- 保留总下载进度和分散缓存条，播放吸附区间避开缺音频的时间段。更新 `PlayerActivity.kt`、`ui/player/PlayerScreen.kt`，等待时显示“缺音频片 477 · 已等 8 秒”等实际原因，并显示可连续播放秒数、所需与当前速度。速度统一两位小数 MB/s。无可靠索引时显示估算或未知。切换文件、音轨、拖动时立即失效旧结果。

## 联合验收

在 `app/src/test/java/com/btplayer/app/engine/` 增补测试并注册进 `EngineJvmChecks.kt`。用小型合成表、假时钟和可控分片到达顺序复现，别把用户媒体或日志放入仓库。

| 测试入口 | 必须覆盖的行为 |
| --- | --- |
| ContainerSeekIndex、PreviewSamplingTest | 样本 A 十个起始片与表一致，42 ms 前置编辑正确处理。覆盖可变码率、跨片、非零文件起点、同片多帧、损坏索引及 MKV 回退 |
| PreviewFrameCacheTest、PreviewBlockCacheTest | 370 长缺时已就绪槽不被拖住。到片自动补齐，取消与重进不重复、不串图。核对有限预算、旧清单、丢失 JPEG、完整缓存零读片 |
| PlaybackPieceWindowTest、PiecePriorityPlanTest | 样本 B 在 550 秒同时保留 336 和 477。交替 GET 不挤掉另一轨，双窗口之间的片不被整段提权。覆盖快速 seek、切音轨、代次失效、多个会话和撤销期限 |
| PlaybackByteTimeTest、PlaybackRecoveryTest | 视频齐而音频缺时连续时长在音频缺口截断。缺片补齐后自动恢复，手动暂停时保持暂停。无音轨、真实播完、重试耗尽、后台恢复均有断言 |
| 新增带宽与诊断用例 | 阈值附近不频繁切换。任务结束、异常和设置变更后恢复正确。无可用性数据不伪造节点数。后台任务进度不能计入当前目标片进度 |

### 真机对照

1. 使用同一文件、相同起点和可比的初始已校验片集合，记下网络、时段、其他任务和限速。记录变更前、双窗口开启、再开启带宽协调三组。无法复原缓存时标注差异，用受控测试补证，禁止为造冷缓存清除用户数据。
2. A 分别试冷启动、已有部分图、完整缓存。保持页面打开，记录首图、前三图、全部可用图时间、槽位命中和流量。短时阻塞 370 后放行，验证其他槽先显示及 370 自动补图。另测长时间无节点、取消、退出再进。
3. B 从 546.9 秒附近起播，先单任务再加后台任务，分别测试缓存区、缺音频、缺视频和快速拖动。持续观察至少一次真实缺片到达后的续播及一次手动暂停后到片。记录两轨时间、最长等待、卡顿总时长、是否误降级、主线程响应及退出后限速。若目标片始终不到，仅标记“未验证续播”，不得用已缓存播放代替。
4. 真机建议用 `adb logcat -v threadtime -s BtPreview BtIndex BtRange BtTorrent BtSeek BtPlayer BtMpv AndroidRuntime`，配合 `adb shell dumpsys activity exit-info com.btplayer.app`。只汇总本轮时间段，注明主动退出。网络速度波动单独报告，不以固定提速倍数验收。

### 遗留复测

- P2-30 尚需验证混合种子冲突、仅 Wi-Fi 切换、全部恢复跳过仅解析或清理项、预览转下载保留原选择、清理后仅预览不会自动续下。回归大索引、小索引、前后台切换和本地历史。
- 退出预览后曾出现约 34 秒断流，复核是否与需求撤销有关。详情预取、退出宽限与不同 deadline 策略先对照流量再决定。若有声无画，记录首帧、Surface 和 wid 时序，勿因缺片直接降级。大对象 GC 改善仍需采样。

## 构建与交付

仓库根目录用 PowerShell 执行。下列命令依赖本机的 `build/p231-offline.gradle` 与 `D:\BtChecks1212`，先确认两者存在。若缺失则按 [README](README.md) 配置 SDK，去掉 `--offline -I build/p231-offline.gradle`，通过 Gradle 解析测试运行依赖并补入类路径。每一步检查退出码，编译测试类后还要运行独立检查入口。

```powershell
$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$env:GRADLE_USER_HOME = 'D:\Gradle'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'
$cp = 'app/build/tmp/kotlin-classes/debug;app/build/tmp/kotlin-classes/debugUnitTest;app/src/test/resources;app/src/main/assets;D:\BtChecks1212\*'
.\gradlew.bat --offline -I build/p231-offline.gradle :app:assembleDebug :app:compileDebugUnitTestKotlin
& "$env:JAVA_HOME\bin\java.exe" -cp $cp com.btplayer.app.engine.EngineJvmChecks
& "$env:JAVA_HOME\bin\java.exe" -cp $cp com.btplayer.app.engine.EngineJvmChecks --apk $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
Get-FileHash -Algorithm SHA256 $apk
```

交付 arm64-v8a Debug APK 到 `D:\Antifravity_download\BTPlayer-debug.apk`，保留 `BTPlayer-P230-playback-debug.apk` 作为基线。已授权的测试机用 `adb devices -l` 核对后以 `adb -s <设备序列号> install -r $apk` 覆盖安装，禁止卸载主应用或清数据。更新 PLAN 状态和 WORK 的改动、测试结果、实机对照、未通过项及精确断点。未覆盖的场景保持待验收。
