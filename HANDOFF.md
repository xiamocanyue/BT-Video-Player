# BT Player — 当前活跃交接（HANDOFF）

> **维护规则（防膨胀）**
> - **强制 Git 同步（自动 Pull）**：每次开始开发、排查、改文档或提交前，**必须先检查 Git 远端状态；只要 `origin/main` 有更新，必须自动 `git pull` 拉取最新代码**，基于最新 `main` 工作。
> - 本文件只保留**当前未结项**的断点、已证实的根因铁证与待验收要点。
> - **同一任务覆盖更新，不追加流水账；验收通过立刻整段删除**（历史查 git commit / PR）。
> - 任务总表见 [PLAN.md](PLAN.md)；旧阶段交接全文见 [docs/archive/](docs/archive/)。

---

## 本轮已合入 `main`（截至 `e74f19d` · PR #25–#42），待打包真机验收

以下改进均已合入 `origin/main`，可统一编译新 APK 后在真机一并验收：

- **日志与测试（`R-LOG-01` · `e3adfa8` + PR #30）**：`DiagnosticLog.kt` 扩容至 `512 KiB / 2000 条`、分模块导出至 `Download/BTPlayer/`、修复 `path` 正则误伤 `pieces=201/1064`，并修复桌面 JVM 缺少原生 Logcat 时引擎测试中断。
- **播放与大 `moov`（`R-PLAY-01/02/03/04` · PR #31/#32/#35/#36）**：
  - `ContainerSeekIndex.kt` 支持大体积 MP4 尾部 `moov`（解决 `SNOS-525-LTX` 21.4 MB `tail moov` 退化为 `indexed=false`）并预留启动分片；
  - 阻塞播放分片在预读窗口切换后保留立即下载期限（缓解高总速下 `piece` 30 s 超时）；
  - 快进缓冲期间保持播放意图与统一暂停/播放按钮动作；
  - 删除右上角画面比例切换按钮（固定 FIT），字幕入口移至右下角倍速旁。
- **预览稳定性与隔离（`R-PREV-01/02` · PR #40/#41）**：
  - `FramePreviewEngine.kt` 隔离单帧解码失败，保留其余已出画面并仅重试失败槽位；
  - BT 流式播放激活时撤销网络预览分片期限与读取（已缓存与已下载完成视频仍本地可用）。
- **搜索、VPN 与浏览器（`R-SRC-01/02/06` · PR #33/#34/#42）**：
  - `SourceNetworkPolicy.kt` / `NetworkStack.kt` 在 Android 默认 VPN 激活时受限放行聚合源 Fake-IP，仍严格拦截真实内网/本地 SSRF；
  - 切出搜索 Tab 时重置搜索页并保留最近搜索与详情返回，增加过期点击保护（真机需复核「最近搜索」误跳播放是否彻底消除）；
  - `BrowserActivity.kt` / `BrowserScreen.kt` / `BrowserLinks.kt` 分离目标 URL 与原始关键词，并支持直接输入域名/网址打开。
- **在线字幕与字幕管理（`R-SUB-01/02/03` + PR #25–#29/#37/#38/#39）**：
  - 设置页升级为「字幕管理」，收口字幕样式（从播放器移入）、BT 同名字幕优先语言、字幕源与 API Key，并支持按视频查看占用和清理已下载字幕；
  - 播放页点「搜在线字幕」自动并发搜索所有已启用源并标明来源，无结果时展示实际关键词与清洗后建议词重搜，独立「已下载」离线入口；
  - 补齐 BT 纯集号合集补剧名、截断 ZIP 防护、连续微调延迟队列、清理空/超限下载与独立重置本片字号。

---

## 待开发重点：`R-SUB-04` · 面向中文/番号的免 Key 字幕源

- **迅雷接口实测（2026-12-22）**：
  - 请求 `https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=dass797` → `HTTP 200`（`code: 0, result: ok`），命中 `DASS-797-zh.srt`（时长 `8334000 ms`）；
  - CDN 直链 `https://subtitle.v.geilijiasu.com/B5/0E/B50ED7CB39D8795ADD2F36740DCE07551972B542.srt` → `HEAD HTTP 200 OK`。
- **接入方案与注意**：
  - 主力内置**迅雷公开接口**（支持标准/无横杠番号回退、本地已完成文件可选 `cid` 查询、按 `duration` 时长对齐排序；注意跨域 CDN 白名单放行与 `languages` 为空时按文件名识别简繁）；
  - 补充 **SubtitleCat**（OkHttp 尝试且遇 CF 盾静默降级不阻断 + 复用内置浏览器兜底搜索下载）；
  - 保留 `RuleKind.SUBTITLE` 规则扩展；待确认后一并清理与定位不符的 `Subtitles.website` 与 `OpenSubtitles` 配置。

---

## 下一批未开发项（均未动工）

- **P1**：`R-SUB-04`（免 Key 番号字幕源）、`R-SRC-03`（10 条规则与直达站实测重排，动画站后置）、`R-SRC-05`（磁力结果页精简排序与入口去重）、`R-UI-02`（日志移入关于 + 设置页一屏化）、`R-UI-03`（删详情页「复制下载诊断」）。
- **P2**：`R-BRW-01~04`（浏览器角标/嗅探标题/广告外跳拦截/手机端适配）、`R-SRC-04`（源类型标注）、`R-UI-01`（全局删冗余小字）、`P2-27` / `P2-29` / `P2-33`。
- **真机基线验收**：`P2-32` 样本 A/B 对照、`P2-31` 实站边界、`P2-30` 遗留项、PR #25–#42 合集验证。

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
