# BT Player — 当前活跃交接（HANDOFF）

> **维护规则（防膨胀）**
> - **强制 Git 同步（自动 Pull + 查开放 PR）**：每次开始开发、排查、改文档或提交前，**必须先检查 Git 远端状态（只要 `origin/main` 有更新就自动 `git pull`）并查看开放 PR 列表**，基于最新 `main` 工作，避免重复开发。
> - **PR 文档同步规范**：功能 PR 同步更新代码、单测与 `README.md`，**不修改本文件与 [PLAN.md](PLAN.md)**；每批 PR 合并到 `main` 后再由合并人/收尾提交统一更新。
> - 本文件只保留**当前未结项**的断点、已证实的根因铁证与待验收要点。
> - **同一任务覆盖更新，不追加流水账；验收通过立刻整段删除**（历史查 git commit / PR）。
> - 任务总表见 [PLAN.md](PLAN.md)；旧阶段交接全文见 [docs/archive/](docs/archive/)。

---

## 本轮已合入 `main`（截至 `06fa238` · PR #25–#54），待打包真机验收

2026-12-22 记录的全部 24 项 `R-*` 需求已全部实现并合入 `origin/main`，可统一编译新 Debug APK 后在真机一并验收：

- **日志与测试（`R-LOG-01` · `e3adfa8` + PR #30）**：`DiagnosticLog.kt` 扩容至 `512 KiB / 2000 条`、分模块导出至 `Download/BTPlayer/`、修复 `path` 正则误伤 `pieces=201/1064`，并修复桌面 JVM 缺少原生 Logcat 时引擎测试中断。
- **播放与大 `moov`（`R-PLAY-01/02/03/04` · PR #31/#32/#35/#36）**：
  - `ContainerSeekIndex.kt` 支持大体积 MP4 尾部 `moov`（解决 `SNOS-525-LTX` 21.4 MB `tail moov` 退化为 `indexed=false`）并预留启动分片；
  - 阻塞播放分片在预读窗口切换后保留立即下载期限；
  - 快进缓冲期间保持播放意图与统一暂停/播放按钮动作；
  - 删除右上角画面比例切换按钮（固定 FIT），字幕入口移至右下角倍速旁。
- **预览稳定性与隔离（`R-PREV-01/02` · PR #40/#41）**：
  - `FramePreviewEngine.kt` 隔离单帧解码失败，保留其余已出画面并仅重试失败槽位；
  - BT 流式播放激活时撤销网络预览分片期限与读取（已缓存与已下载完成视频仍本地可用）。
- **在线字幕与字幕管理（`R-SUB-01/02/03/04` + PR #25–#29/#37/#38/#39/#45/#46/#47）**：
  - 设置页升级为「字幕管理」，收口字幕样式（从播放器移入）、BT 同名字幕优先语言、字幕源说明与按视频查看/清理已下载字幕；
  - 播放页点「搜在线字幕」自动并发搜索全部可用源、标明来源，空结果展示搜索词与建议词重搜，独立「已下载」离线入口；
  - **PR #45–#47（`R-SUB-04`）**：彻底移除 `Subtitles.website` 与 `OpenSubtitles`（含旧凭据迁移清理）；接入免 Key **迅雷字幕**（标准+无横杠番号双查去重、简繁识别、本地视频时长对齐排序、限流熔断）、**SubtitleCat 并发补充搜索**（前 2 个详情页、仅现成 SRT、遇 403/验证页/超时静默降级）与**内置浏览器手动导入 SubtitleCat 字幕兜底**，保留 `RuleKind.SUBTITLE` 规则扩展。*(注：本地已完成文件可选 `cid` 查询未含在 PR #45 中，后续如命中率不足可再评估补充。)*
- **搜索、源排序与标注（`R-SRC-01/02/03/04/05/06` · PR #33/#34/#42/#43/#48/#53）**：
  - Android 默认 VPN 激活时受限放行聚合源 Fake-IP，严格拦截真实内网/本地 SSRF；
  - 切出搜索 Tab 重置搜索页并加过期点击保护（真机复核「最近搜索」误跳播放）；
  - 分离浏览器目标 URL 与原始关键词，支持输入域名/网址直开；精简磁力排序并去重无结果入口；
  - **PR #48（`R-SRC-03`）**：10 条内置规则 + 17 个直达站连通性抽查，综合磁力与番号源前置（前六：Knaben/BTDig/TorrentKitty/TPB/U3C3/Sukebei），动画站归入动漫分类并统一搜索队列顺序；
  - **PR #53（`R-SRC-04`）**：源管理标注 10 条内置规则类型（综合磁力/番号/动漫），BT4G/BTDig 标「公开 DHT」，新增「类型说明」弹窗。
- **内置浏览器体验（`R-BRW-01/02/03/04` · PR #49/#50/#51/#52）**：
  - 取消底部常驻悬浮嗅探条，改为底栏「嗅探」按钮角标（0 条时隐藏）；
  - 嗅探列表与确认框提取同行/列表项可见标题，并展示「网页标注」大小提示；
  - 拒绝新窗口、自动跨站跳转与自动跨站 POST（基于 OkHttp 公共后缀数据），保留主动点击；
  - 默认手机宽度排版并保留双指缩放，「网页选项」支持免刷新切换宽页全貌，扩大地址栏与清除按钮触控区。
- **全局与设置 UI 精简（`R-UI-01/02/03` · PR #44/#54）**：
  - 设置页紧凑排版，诊断与崩溃日志统一移入「关于」，移除视频详情页「复制下载诊断」按钮；
  - 精简首页/历史/解析/搜索/浏览器/设置/详情/存储页常驻说明文字，空列表隐藏无效提示。

---

## 剩余未开发项（任何开发人员均可认领）

- **P2（Phase 2 既有项）**：
  - `P2-27`：资料站规则补齐（JavBus、JavDB、OneJAV、NJAV 等核实与编写）
  - `P2-29`：番号提取、多段编号、镜像切换与异常磁力名称审查与真机对比
  - `P2-33`：下载重载/重进续速优化（保留热 Peer、`fastresume` 持久化高速 Peer、恢复快速 announce）
- **P3 / 收尾**：`P2-14`（可选：书架无封面按番号补封面）、`P2-23`（端到端验收、Auto Backup 隐私复查、文档同步、最终 APK）。
- **真机验收清单**：`P2-32` 样本 A/B 对照、`P2-31` 实站边界、`P2-30` 遗留项，以及本轮 PR #25–#54 合集验证。

---

## 常用构建与交付命令

```powershell
# 开发与打包前务必先同步远端最新 main
git fetch origin
git pull --ff-only origin main

$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'
.\gradlew.bat :app:assembleDebug :app:compileDebugUnitTestKotlin --no-daemon
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
Copy-Item $apk 'D:\Antifravity_download\BTPlayer-debug.apk' -Force
```
> 若本机存在 `build/p231-offline.gradle` 与 `D:\BtChecks1212`，可再运行 `EngineJvmChecks` 独立回归与 `--apk` 规则资产比对。
