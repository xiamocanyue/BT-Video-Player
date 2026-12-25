# BT Player — 当前活跃交接（HANDOFF）

> **维护规则（防膨胀）**
> - **强制 Git 同步（自动 Pull + 查开放 PR）**：每次开始开发、排查、改文档或提交前，**必须先检查 Git 远端状态（只要 `origin/main` 有更新就自动 `git pull`）并查看开放 PR 列表**，基于最新 `main` 工作，避免重复开发。
> - **根因修复准则（必守）**：排查和修复任何 Bug 时，**必须结合日志、源码与完整数据流查明真正根因并从根源解决**，严禁只修表面症状、打临时兜底补丁或“头疼医头”。
> - **PR 文档同步规范**：功能 PR 同步更新代码、单测与 `README.md`，**不修改本文件与 [PLAN.md](PLAN.md)**；每批 PR 合并到 `main` 后再由合并人/收尾提交统一更新。
> - 本文件只保留**当前未结项**的断点、已证实的根因铁证与待验收要点。
> - **同一任务覆盖更新，不追加流水账；验收通过立刻整段删除**（历史查 git commit / PR）。
> - 任务总表见 [PLAN.md](PLAN.md)；旧阶段交接全文见 [docs/archive/](docs/archive/)。

---

## 2026-12-25 合包与真机验收状态（PR #111–#141 已合入 `main`）

- **合并范围**：已基于 `origin/main`（`af4ae64`）无冲突合并 **PR #111 ~ PR #141**（31 个分支），包含 4 项 P0 根因修复（`#116–#119`）、方案 A 一键在线播放全链路（`#112–#115`）、全部 P1/P2/P3 功能与修复（`#120–#129`、`#132–#134`）以及字幕/预览/BT 专项修复与测试（`#111, #125, #130, #131, #135–#141`）。
- **编译与自动校验**：
  - `:app:assembleDebug :app:compileDebugUnitTestKotlin`：**BUILD SUCCESSFUL**
  - `EngineJvmChecks`：**590/590 PASS**
  - `EngineJvmChecks --apk`：**9/9 PASS**
  - `zipalign -c -P 16 4`：**PASS**
  - `apksigner verify --verbose`：**PASS**（v2，1 signer）
- **APK 交付**：`D:\Antifravity_download\BTPlayer-debug.apk`（`135,795,038 B`，SHA-256：`688C34CEB0743CC823BA2FC9EAC63D19A0225B17B1DF99DE957C763E0C6961C9`），基线 `BTPlayer-P230-playback-debug.apk` 完整保留。
- **下一步（交由同伴 / 下一位开发者按根因逐项修复）**：优先根因修复下方 2026-12-25 真机日志实锤的 4 项 P0（`R-PLAY-03`、`R-PLAY-06`、`R-PLAY-05`、`R-NET-01`）与 4 项 P1（`P2-33`、`R-PREV-04`、`R-PLAY-07`、`R-STREAM-01`）。

---

## 2026-12-25 真机实测根因铁证与修复断点（基于 `main` `97c1e22`，含 PR #111–#141）

> 测试设备：`vivo V2551A / PD2551`（Android 16，序列号 `10CGAB01MX003CZ`），安装包 `D:\Antifravity_download\BTPlayer-debug.apk`（SHA-256 `688C34CEB0743CC823BA2FC9EAC63D19A0225B17B1DF99DE957C763E0C6961C9`）。
> 本轮已真机验收通过并清出看板：`R-BT-02`（后台解析）、`R-PREV-03`（预览直播与续播）、`R-UI-06`（设置页美化与前端设计）、`R-SUB-06`、`R-SUB-08`；在线字幕搜索下载与自动挂载验证通过。

### 1. P0 级问题（全部有 2026-12-25 ADB 实时日志 + 源码精准定位）

1. **`R-PLAY-03` · 右侧快进 +10s 仍触发黑屏停在 `ENDED`（`PR #116` 漏网分支）**
   - **日志铁证（`15:49:15–15:49:21`）**：
     - `15:49:15.372`：mpv 前瞻连接正在阻塞等待未缓存 `piece=2`（`offset=8388608`，`gen=0`，未提交 HTTP 206 头）。
     - `15:49:19.316`：右侧 +10s 快进 `Seek generation=1 targetMs=25600`（`offset=6841087`，落在已缓存 `piece=1`），`15:49:19.685`（369ms）即 `Playback ready` 恢复播放；因命中 mpv 缓存无需发新 GET，mpv 继续复用 `gen=0` 连接拉 `piece=2`。
     - `15:49:20.327`（快进后整 1 秒）：`LocalRangeServer.watchStaleBlockedReads` 触发 **`Cancelled stale blocked response generation=0 → 1`**，直接给唯一活跃流返回 **`HTTP 503 piece=CANCELLED`** → `curl` 重试耗尽 → ffmpeg 报 `stream 1, offset 0x8b6ca1: partial file`（永久假 EOF）。
     - `15:49:20.715`：再点一次 +10s（`gen=2`，`36.5s`）→ `15:49:21.065` 直接跳 **`Phase BUFFERING -> ENDED positionMs=36500`** 黑屏停止。
   - **代码根因**：① `LocalRangeServer.kt:339` 仅检查 `session.seekPiece != blocked.piece`（`1 != 2`），既未在 seek 已 `Playback ready` 后停止 stale watch，也未豁免紧邻已缓存 seek 目标的正常前瞻分片；② 强杀未提交响应直接回 `503` 耗尽 `curl` 重试额度打死解复用器；③ `MpvPlayerController` 对远未到片尾且仍缺片的假 `ENDED` 未做自动重开恢复。

2. **`R-PLAY-06` · 首次打开播放无声、退出重进才有声音**
   - **日志铁证（`15:16:52–15:20:11`，8.95 GB MP4，8 MiB 分片，21.4 MB 尾部 `moov` 位于 `pieces=[1061..1063]`）**：
     - 首次打开：`use=PROBE` 读 `piece=1063`（45–50 节点有片），因 `PROBE` 未接入 `PlaybackBlockRetry` 尾块抢救，连吃两次 12s 超时（`waitedMs=12003 / 12001`）→ `HTTP 503` → `ffmpeg` 报 `STSZ atom truncated` 与 `stream 1, missing mandatory atoms, broken header`；首帧耗时 **29.6s**，且全程持续报 `[lavf] Too many packets in the demuxer packet queues: video/0: ~2000 packets, audio/1: 0 packets`（无声）。
     - 退出重进（`15:20:10`）：此时 `piece=1063` 已落盘完整，**380ms** 出首帧且声音恢复正常。
   - **代码根因**：① `PlaybackBlockRetry` / `PieceScheduler.canRetryPlayback` 仅放行 `PLAYBACK`，导致 `PROBE` 读大 `moov` 与首片时反复 12s 超时；② 起播探测阶段因 503 截断 `moov` 音轨头后，播放器未识别损坏并重开，而是带着无声残缺头继续播放。

3. **`R-PLAY-05` · 播放期「缺音频片/视频片」反复干等 10–30s、卡顿欠载与 30s 超时（8 MiB 与 1 MiB 均中招）**
   - **日志铁证**：
     - **8 MiB 单片饥饿 + 抢救过晚（`15:19:10–15:38:52`、`15:57:31–16:00:58`）**：70–114 个 peer / 25–48 个 seed 下，几乎每片 8 MiB（`piece=380..415, 602..734`）都在 `ranges=1` 单片请求下干等 **9–23s**（频报 `Audio device underrun detected` / 音画不同步），触发 `Prioritized playback tail` 后仅需 **0.25–1.0s** 即完成；`piece=734` 在 **54–56 个可用节点**下甚至直接等满 **`waitedMs=30001` 超时**且 0 次触发抢救。
     - **1 MiB 分片 60s 死等（`15:54:44–15:55:47`）**：`handle=525715130` 拖动前速度 **4.07 MB/s**（3 seed），拖动到 `piece=1685` 后速度跌至 `3 KB/s`，连续 **两次等满 30s 超时**（`30004ms / 30002ms`）反复 `Retry stream`，0 次触发抢救。
   - **代码根因**：
     1. `DUAL_PREFETCH_HORIZON_MS = 30s` 过窄：mpv 已预读 ~20s，单个 8 MiB 分片即占 ~10s，导致 `dualPlan` 退化成 `ranges=1` 单片 + `restrictToPlayback=true` 将其余 1067 片全部 `IGNORE`，80+ 节点空闲、速度压死到 `0.3–1.0 MB/s`；
     2. `PlaybackBlockRetry.kt:38-71`：`MIN_BLOCKS = 512` 彻底排除了 1–4 MiB 分片；`requested != remaining` 与 `received == 0` 门槛过死不断清零计时；`age !in 0..23s` 在 23s 后直接放弃抢救；
     3. `PieceScheduler.kt:27` 与 `PlaybackByteTime.kt:88` 对音视频交织分片优先判为 `PieceTrackRole.AUDIO`，导致界面误将普通缺片标成「缺音频片」。

4. **`R-NET-01` · 开梯子（VPN Fake-IP `198.18.x.x`）资料页剧照全挂 + 过盾页未放行**
   - **日志铁证（`15:39:32–15:39:52`、`15:45:09–15:45:37`）**：主站请求均 `status=200`，但资料页剧照外链连续报 **19+ 次** `W BtSource: DNS blocked reason=fake-ip-198.18 count=1`。
   - **代码根因**：① `RuleV1.kt:31` 的 `imagePolicy()` 只把主站自身域名放入 `vpnImageHosts`，`NetworkStack.kt:42` 拒绝对第三方图床 CDN（如 DMM/jdbstatic）启用 VPN 绑定；② `OnlineVerificationDialog.kt:76` 硬编码 `PublicSourceDns(Dns.SYSTEM)`（`boundToVpn=false`），在梯子 Fake-IP 下必拦。

---

### 2. P1 / P2 级实测问题与需求断点

- **`P2-33`（重启 0.01 MB/s 慢爬 50+ 秒 · 复测失败）**：
  - **日志铁证（`15:27:59 → 15:28:01`）**：退出前 `peer=96, seed=39, downBps=2.64 MB/s`，仅隔 **2.04s** 重启却只保存投喂了 **`offered=1`**（4 个检查点全程 `connected=0 received=0`），导致后续 **52 秒**下载趴在 `0–0.24 MB/s`；另实测 `upBps` 打满 `1.8–2.04 MB/s` 默认上限时下行长期被压在 `0.1–0.9 MB/s`，一旦 `upBps` 降到 `0.18–0.56 MB/s`，`downBps` 立刻飙到 `1.93–2.85 MB/s`；此外手机开启梯子 TUN 模式会把 BT 卷入隧道导致 `seed` 从 40 跌到 0–6、`downBps=0.01–0.02 MB/s`（`15:39:28–15:41:41`）。
  - **代码根因**：`ResumePeers.kt:25-70` 的 `hasUsefulPayload` 硬性要求采样瞬间 `payload_down_speed >= 64 KB/s` 且必须 `outgoing_connection`，直接刷掉 95/96 个可用节点，且 `nextPeerSample` 在瞬时掉速时会清空已存优质节点池。需改为按累计贡献/近期活跃保留稳定节点池（合并留存、不因瞬间降速清空）、评估默认上传限速/播放期自动控上传、并在 VPN 拖慢 BT 时提供友好提示与代理分流引导。
- **`R-PREV-04`（首次预览失败 & 预览卡 63s 不出图 & 无源片死等 25s）**：
  - **日志铁证**：`15:28:06–15:29:09` 同时拉 `P:637, P:733, P:947`（3 × 8 MiB = 24 MiB）卡 **63 秒**才吐出下一张图；`15:42:32–15:42:58` 仅 1 个非完整 peer 时，目标 `P:30:a0, P:90:a0, P:122:a0` 无人有片仍死等 **25.2s** 超时弹「需要重试缺失画面」。
  - **根因方向**：`PREVIEW` 接入尾块抢救、8 MiB 弱网下优先集中冲完首片快速出图、对 `available=0` 槽位优先让位给 `available>0` 槽位并给出无源提示。
- **`R-PLAY-07`（长按屏幕 2.0x 倍速切换明显卡一下）**：
  - **代码根因**：`mpv_bridge.cpp:188` 启用 `audio-pitch-correction=yes` 但未预挂载平滑变速滤镜，1.0↔2.0 切换时动态插拔 `scaletempo2` 并重配 AudioTrack + A/V 重同步；`MpvPlayerController.setSpeed()` 走同步互斥锁排队；`PlayerScreen.kt:334-361` 长按与拖动拆在两个独立 `pointerInput` 中存在微动打断风险。
- **`R-STREAM-01`（在线播放升级为 HentaiPark 式「点进去直接播放」体验）**：
  - 当前 `OnlinePlayButton.kt` 默认无源，需用户手动填写 `{code}` 模板与额外分片 CDN 域名，实测无法直接播放；且 `OnlineVerificationDialog.kt:76` 未放行 VPN Fake-IP。
  - 需重构为：① 自动放行播放页实际解析出的流媒体 CDN 域名（免手填 CDN）；② 修复过盾页 VPN Fake-IP；③ 打通内置浏览器 `.m3u8`/视频流嗅探一键转 `libmpv` 全屏播（复用字幕/倍速/手势/续播）；④ 支持通过规则订阅配置在线播放源，实现详情页一键直达播放。
- **待真机补验的已合入项**：`R-BT-01`（PR #118 多文件未勾选 File 0 预览）、`R-SRC-10`（PR #128 JavBus 磁力）、`R-SRC-09`（PR #123 标签/片商/系列合集）、`P2-30`（PR #132–#134）、`P2-14`（PR #129）。

---

## `R-STREAM-01` · 方案 A（按番号一键在线播放）产品红线

- **核心效果（不写死内部实现）**：
  1. 番号结果页点一次「在线播放」后，**不需要手动验证时不再需要二次点击即可直接进入 `libmpv` 全屏播放**；
  2. 仅在遇 Cloudflare 人机验证、必须人工确认或选片时才展示验证/选片界面，并在完成后自动起播；
  3. 完整复用 `libmpv`（字幕、倍速、手势）并记录在线播放历史与断点续播（续播时重新取最新有效流后跳至上次进度）；
  4. 保持零自建后端、低维护成本与 HTTPS/SSRF 安全边界。

---

## 常用构建与交付命令

```powershell
# 开发与打包前务必先同步远端最新 main，并检查开放 PR
git -c http.version=HTTP/1.1 pull --rebase origin main
gh pr list --state open

$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'
.\gradlew.bat :app:assembleDebug :app:compileDebugUnitTestKotlin --no-daemon
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
Copy-Item $apk 'D:\Antifravity_download\BTPlayer-debug.apk' -Force
```
