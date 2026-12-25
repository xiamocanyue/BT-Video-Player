# BT Player — 当前活跃交接（HANDOFF）

> **维护规则（防膨胀）**
> - **强制 Git 同步（自动 Pull + 查开放 PR）**：每次开始开发、排查、改文档或提交前，**必须先检查 Git 远端状态（只要 `origin/main` 有更新就自动 `git pull`）并查看开放 PR 列表**，基于最新 `main` 工作，避免重复开发。
> - **根因修复准则（必守）**：排查和修复任何 Bug 时，**必须结合日志、源码与完整数据流查明真正根因并从根源解决**，严禁只修表面症状、打临时兜底补丁或“头疼医头”。
> - **PR 文档同步规范**：功能 PR 同步更新代码、单测与 `README.md`，**不修改本文件与 [PLAN.md](PLAN.md)**；每批 PR 合并到 `main` 后再由合并人/收尾提交统一更新。
> - 本文件只保留**当前未结项**的断点、已证实的根因铁证与待验收要点。
> - **同一任务覆盖更新，不追加流水账；验收通过立刻整段删除**（历史查 git commit / PR）。
> - 任务总表见 [PLAN.md](PLAN.md)；旧阶段交接全文见 [docs/archive/](docs/archive/)。

---

## 2026-12-25 合包状态（PR #111–#141 全部已合入本地 `main`，待推送远端与真机验收）

- **合并范围**：已基于最新 `origin/main`（`af4ae64`）无冲突合并全部 31 个远端分支（**PR #111 ~ PR #141**），包含 4 项 P0 根因修复（`#116–#119`）、方案 A 一键在线播放全链路（`#112–#115`）、全部 P1/P2/P3 功能与修复（`#120–#129`、`#132–#134`）以及字幕/预览/BT 专项修复与测试（`#111, #125, #130, #131, #135–#141`）。
- **编译与自动校验**：
  - `:app:assembleDebug :app:compileDebugUnitTestKotlin`：**BUILD SUCCESSFUL**
  - `EngineJvmChecks`：**590/590 PASS**
  - `EngineJvmChecks --apk`：**9/9 PASS**
  - `zipalign -c -P 16 4`：**PASS**
  - `apksigner verify --verbose`：**PASS**（v2，1 signer）
- **APK 交付**：`D:\Antifravity_download\BTPlayer-debug.apk`（`135,795,038 B`，SHA-256：`688C34CEB0743CC823BA2FC9EAC63D19A0225B17B1DF99DE957C763E0C6961C9`），基线 `BTPlayer-P230-playback-debug.apk` 完整保留。
- **下一步**：① 确认后将本地 `main` 推送至 `origin/main`；② 连接手机通过 `adb install -r D:\Antifravity_download\BTPlayer-debug.apk` 覆盖安装，逐项复测下方 P0 / P1 / P2 场景。

---

## 2026-12-23 真机测试根因铁证与修复断点（基于 `main` `611e040`）

> 测试设备：`vivo PD2551`（Android 16），安装包 `D:\Antifravity_download\BTPlayer-debug.apk`。
> 本轮已验收通过并清出看板：`R-PREV-02`、`R-SUB-05`、`R-SUB-07`、`R-UI-04`、`R-UI-05`、`R-BRW-05`、`P2-29`；`R-SUB-03` 本轮未测暂留。

### 1. P0 级问题（已由 ADB 实时日志锁定根因）

1. **`R-PLAY-03` · 快进 +10s 落到未缓存阻塞分片 → 黑屏停在 `ENDED`/暂停**
   - **日志铁证**（`10:53:26` `Seek generation=5` on `piece=3`、`10:54:01` `Seek generation=10` on `piece=7`、`11:25:55` `Seek generation=9`）：
     - 快进 +10s 后的字节偏移仍落在当前 `mpv` 正阻塞等待的未校验分片内 → `mpv` 不会发新的 Range 请求；
     - 1s 后触发 `BtSeek: No new request after 1s` 主动取消正在等待的响应流；
     - `mpv` 随后以相同偏移重连，被 `LocalRangeServer` 当成过期连接返回 **`HTTP 410`（`Rejected stale reconnect`）**；
     - `mpv` 将 `410` 视为 EOF 直接进入 `Phase BUFFERING -> ENDED` 黑屏，只能手工再点播放重建 epoch。
   - **根因方向**：不能简单把 410 改成 206 敷衍，必须厘清 `seekGeneration` / `No new request after 1s` 取消机制与 `mpv` 同片内 Seek 行为的协议一致性（例如同片内 Seek 无需粗暴 kill 仍在有效下载的当前流，或对有效 generation 重连做状态延续而非返回致命 410）。

2. **`R-PLAY-05` · 8 MiB 大分片尾块干等 7–13s，双到期分片并发卡顿 19–30s**
   - **日志铁证**（`piece=2, 6, 10, 11, 12, 344, 348, 349, 882, 883, 886, 887, 888, 895, 899, 900, 902, 903, 904, 905`）：
     - 几乎每个 8 MiB 分片在前 ~1.5s 就收到 `500–511/512` 块，随后剩下 1–16 块停滞 **7.5–13.2s**，直到触发 `Prioritized playback tail` 的瞬间 **0.10–0.45s 内立刻完成**；
     - 当 Seek 产生 2 个同时到期的分片（如 `344+345`、`882+883`）时，`PlaybackBlockRetry` 只打印 `Requeued playback` 而拒绝独占尾块隔离，导致在 5.3 MB/s 速度下 `piece=344`（`511/512`）直接等满 30s 超时、`piece=882`（`511/512`）等 19.3s 后紧接着 `piece=883`（`511/512`）再等 8.0s（总卡顿 28.8s）。
   - **根因方向**：排查为何最后少量块在 8s 阈值前一直被慢 peer 锁死（`PlaybackBlockRetry` 触发窗口、libtorrent 端游戏/块重请求策略、双到期分片无法享受尾块抢占的互斥条件），从调度根因消除 7–13s 固定死等与双片饿死。

3. **`R-BT-01` · 多文件种子含未勾选前置小文件时，重启恢复后预览/读 `piece=0` 必爆 `FILE_ERROR: 2 (ENOENT)` 并打停任务**
   - **日志与磁盘铁证**（`SNOS-525`，`piece length = 2 MiB`）：
     - 种子含 2 个文件：**File 0** 为未勾选（`Priority.IGNORE`）的 1.91 MB 广告视频（`2,001,226` 字节，磁盘无此文件，边界数据在 `payload/.480eb66344338676cb414aab9e18cb1b9f708cd1.parts`）；**File 1** 为已勾选正片（`4k688.com@SNOS-525.mp4`，起始偏移 `2,001,226`，落在 `piece=0` 内）。
     - 重启前（`11:08:36`、`11:09:20`）预览读 `piece=0` 正常解析出 `moov`；重启从 `session.fastresume` 恢复后（`11:10:15`），中间分片下载正常（`128 -> 188/5069`），但每次点预览（`11:14:57`、`11:15:01`、`11:15:18`、`11:16:44`）调用 `task.handle.readPiece(0)` 后 4–14ms 内即对 File 0 的每个 16 KiB 块（`ceil(2,001,226 / 16,384) = 123` 块）各报一次 `FILE_ERROR: 2` + `TORRENT_ERROR: 2`，单次预览 3 次读 `piece=0` 精确爆出 **`123 × 3 = 369` 条 `FILE_ERROR: 2`**；
     - 后果：预览因 `Verified Piece read failed` → `HTTP 503` 失败，同时 libtorrent 自动暂停整个种子（`68 peers / 1.5 MB/s` 瞬间跌成 `peer=0 seed=0`），首页卡片报「异常 · 读写文件失败」。PR #65 的 `PlaybackFileRecovery` 仅针对播放态且无法修复缺失的 File 0。
   - **根因方向**：① 查清 `session.fastresume` 恢复（`file_priority` / `part_file_dir` / `prioritizeFiles`）后 libtorrent 为何没将 `read_piece(0)` 中未勾选 File 0 路由到 `.parts`；② 评估对已校验分片（`havePiece == true`）是否应直接按目标已勾选文件的实际磁盘路径读所需字节范围，彻底避免为了读正片而触碰未勾选广告文件；③ `NativeTorrentSession` 的 `FILE_ERROR` 日志补充 `alert.filename()` 与 `alert.operation()`，并对同类刷屏告警去重节流。

4. **`R-NET-01` · VPN Fake-IP（`198.18.x.x`）拦截导致封面/剧照全挂 + 磁力公共缓存回退失效**
   - **日志铁证**：
     - 搜索页与作品详情页刷出上百条 `W BtSource: DNS blocked reason=fake-ip-198.18 count=1`（`11:03:53`、`11:04:48–57`、`11:06:23`、`11:08:52`、`11:09:29–33`），导致封面、演员头像、官方剧照全部加载失败；
     - 磁力解析阶段（`11:07:40`、`11:07:45`）Public Torrent Cache HTTP 回退同样被 `DNS blocked reason=fake-ip-198.18` 拦截，109 做种热门种子被迫走纯 P2P `ut_metadata` 耗时 ~25s。
   - **根因方向**：梳理全工程所有使用 SSRF/DNS 守卫的出站客户端（搜索 HTML、Coil 图片加载器、Public Torrent Cache、在线播放流、字幕下载等），统一 VPN Fake-IP 场景下的安全判断，避免出现“只放行了一处、其余全被拦”的割裂问题。

---

### 2. P1 / P2 级待修复与开发要点

- **`R-SRC-10`（纯番号磁力源扩充 · 硬性红线）**：
  - 当前内置磁力规则仅剩 `Sukebei` 与 `TorrentKitty` 2 条（`U3C3` 在 PR #72 被移入 `legacy-rules/`，`JavBus`/`Jav321` 仅抓资料未接磁力），导致常出现「搜出番号资料但磁力为空」或只搜出极低做种版本。
  - 需补齐实测可用的**纯番号磁力源**（如接通 `JavBus` 磁力接口、评估恢复 `U3C3` 等）。**严禁引入动漫、欧美影视综合等任何与番号无关的源**。
- **`R-SRC-09`（标签/片商/发行商/系列反查作品合集）**：
  - 实测点击标签/片商/系列均走 `JavBus /search/{query}` 返回 `status=404`（`11:08:57–11:09:36`），结果页只剩磁力、没有作品集合。须像 `actors` 提取 `actorKey`（`/star/{id}`）一样，提取真实 `/genre/{id}`、`/studio/{id}`、`/label/{id}`、`/series/{id}` 路径并拉取作品列表。
- **`R-BT-02`（磁力解析支持后台继续）**：
  - 当前退出解析页（`SecondaryRoutes.PARSE`）会调用 `leaveParse()` 取消解析；需改为允许解析在 `TorrentCoordinator` / `ForegroundService` 后台继续，并在首页展示「解析中…」卡片，就绪后自动更新。
- **`R-SUB-08`（横屏控制栏显隐时字幕不跳动）**：横屏呼出进度条/底部栏时固定字幕位置，取消上移偏移。
- **`R-PREV-03`（预览页按钮改「播放」）**：预览入口已限定在已下载/下载中任务详情里，预览页操作按钮应直接进播放器而非重复下载。
- **`R-SUB-06`（快捷字幕开关防卡顿 + 字号实时预览）**：排查快捷开关字幕按钮卡顿根因（改为轻量异步 `sub-visibility` 切换）；调节字号缩放时提供直观的实时文字大小预览。
- **`P2-33`（重启续速深挖）**：`11:01:36` 实测 `Restored public download requested tracker and DHT announce` 已生效，但仍从 `0.03 MB/s`（10s）→ `0.49 MB/s`（20s）→ `2.32 MB/s`（56s）爬坡。需排查保存节点上限（当前最多 8 个）与实际复用命中率，从根因加速冷启动恢复。
- **`R-UI-06`（设置页视觉美化）**：保留顶部 4 个常用功能框与单竖屏方向，全面升级现代移动端视觉样式与层次（摆脱“老年机”质感）。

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
