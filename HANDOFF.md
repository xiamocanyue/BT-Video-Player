# BT Player — 当前活跃交接（HANDOFF）

> **维护规则（防膨胀）**
> - **强制 Git 同步（自动 Pull + 查开放 PR）**：每次开始开发、排查、改文档或提交前，**必须先检查 Git 远端状态（只要 `origin/main` 有更新就自动 `git pull`）并查看开放 PR 列表**，基于最新 `main` 工作，避免重复开发。
> - **PR 文档同步规范**：功能 PR 同步更新代码、单测与 `README.md`，**不修改本文件与 [PLAN.md](PLAN.md)**；每批 PR 合并到 `main` 后再由合并人/收尾提交统一更新。
> - 本文件只保留**当前未结项**的断点、已证实的根因铁证与待验收要点。
> - **同一任务覆盖更新，不追加流水账；验收通过立刻整段删除**（历史查 git commit / PR）。
> - 任务总表见 [PLAN.md](PLAN.md)；旧阶段交接全文见 [docs/archive/](docs/archive/)。

---

## 云端在途 PR（避免重复开发）

截至 2026-12-22 19:42，GitHub 上已有 8 个开放 PR（**#55–#62**）待合并：
- **PR #55–#58（覆盖 `P2-29`）**：保留多段番号空格尾号、避免 HDR10/分碟标签干扰番号与字幕、修复订阅字幕手动镜像失效回退、磁力名称乱码回退可读标题；
- **PR #59–#61（覆盖 `P2-33`）**：启动恢复补发 announce、从预览切同任务播放避免先暂停再恢复、续传快照保留近期活跃公开节点重载复用；
- **PR #62**：修复中日等双语同名字幕被 12 条候选上限漏掉。

---

## 2026-12-22 真机实测铁证与待修清单（`vivo PD2551 / Android 16`，`06fa238`）

### 1. P0：`R-PLAY-05` 阻塞播放分片饿死（核心铁证）
- **真机样本**：`SNOS-525-LTX`（`8.95 GB`，8 MiB 分片，`handle=471527260`）。
- **已验证通过部分**：`21.4 MB tail moov` 解析成功（`exact=true syncs=1626`），10 帧预览全部出图，拖动 `indexed=true`。
- **复现铁证**：
  - `19:00:28`–`19:01:26`：`piece=1`（`requested=1:p7@0ms`，拥有节点 **`a112–a128`**）等待 **58.6 秒**（触发 12s PROBE 超时 + 30s PLAYBACK 超时 503 重连），同一时段下载速度 **2.1–4.6 MB/s**，已校验分片从 `44/1068` 涨到 `58/1068`（下了 14 个其他片 = **112 MiB**）；
  - `19:01:26`–`19:04:25`：`piece=2` 卡 **65s+**（连续 2 次 30s 超时）、`piece=4` 卡 **30s+**、`piece=7` 卡 **30s+**；期间速率 **2.0–4.9 MB/s**，已校验分片从 `58` 暴涨到 `117/1068`（下了 **59 个其他非播放片 = 472 MiB**）。
- **修复方向**：PR #32 仅保留了 deadline，未解决永久下载（`PINNED`）任务非播放分片占满连接槽与 8 MiB 大分片尾块被慢 peer 卡死的问题。播放阻塞或缓冲余量低时，应临时将非播放窗口分片降为 `0`（不拉取）以把全部高速 peer 灌给当前阻塞片与紧邻顺序窗口，并评估慢 peer block 重试/防卡尾策略。

### 2. P0：`R-BT-01` 预览切播放触发 `FILE_ERROR / TORRENT_ERROR` 卡死
- **复现铁证**：`19:15:05.941`，第二个 `11.7 GB` 种子（`handle=471527088`, `pieces=3/5599`）在刚退出预览 1.7 秒后进入播放，引擎立即报：
  - `Engine signalled FILE_ERROR: 2: No such file or directory`
  - `Engine signalled TORRENT_ERROR: 2: No such file or directory`
  - 随后在 `19:15:07` / `19:15:12` / `19:15:20` / `19:15:48` 持续报 `FILE_ERROR: 11: Try again`，任务陷入 `peer=0 / downBps=0` 无法自愈（重建任务后恢复 5.4 MB/s）。
- **排查方向**：检查预览结束保存 resume / 关闭文件或切换优先级与 `PlayerActivity` 打开播放流之间的竞态，以及遇到 `FILE_ERROR` 后的自动恢复与明确错误提示。（注：合并 PR #60 后需一并核查是否仍可复现。）

### 3. P1：`R-SUB-05 / R-SUB-06 / R-SUB-07` 字幕位置、极简面板与日志刷屏
- **位置错位（`R-SUB-05`）**：竖屏字幕掉进视频下方黑框，旋转横屏后位置异常；排查 `libmpv` 的 `sub-use-margins=no`（禁用黑边区渲染，限制在视频画面内）及 `sub-pos` 横竖屏一致性。
- **面板极简化（`R-SUB-06`）**：横屏打开字幕控制看不完。调整为：
  - 播放器内字幕面板**只保留「字幕下载」与「字幕选择」**；
  - **字幕同步、字号缩放**移出主面板（放设置或二级入口）；**更改字幕编码**仅在乱码/加载异常时作为二级兜底，不常驻；
  - 去掉列表前面的「关闭字幕 / 重置字幕」，截断精简过长的已下载字幕名；
  - 在播放器**右下角控制栏中、字幕按钮左侧增加快捷「开/关字幕」开关按钮**。
- **日志刷屏（`R-SUB-07`）**：实测拖动字号时每秒狂刷上百条 `BtMpv: Playback options speed=1.0 actualSpeed=1.000000 aspect=FIT`（`19:03:44`–`19:03:46` 刷了 150+ 条），需去重并节流。

### 4. P1：`R-UI-04` 入口收敛 & `R-UI-05` 设置页尺寸优化
- **入口收敛（`R-UI-04`）**：全应用**只保留「从首页点进视频详情后」的唯一「预览」按钮**；搜索结果页、解析页等其他位置的「预览」和「边下边播/直接播放」全部移除并统一合并为**「下载」**。
- **设置页排版（`R-UI-05`）**：调大设置页顶部四个快捷方块与整体可读字号，同时优化间距让整个设置页仍在一个竖屏内完整展示。

---

## 重点设计方案 1：`R-SRC-07 / R-SRC-08 / R-BRW-05` · 重做可用源清单的具体步骤

### 1. 大清理（先把废源和不相关源删干净）
- **删除「动漫影视」分类**及 `Nyaa`、`动漫花园（dmhy）`、`蜜柑计划（mikan）` 全部内置规则与浏览器直达入口；
- **删除非番号或长期不可用源**：移除 `1337x`（非番号且常年 403 盾）、`XXXClub`（偏欧美且 TLS 失败）、`Knaben`（手机端适配错乱且看不出能搜什么）、`The Pirate Bay`、`SolidTorrents`、`Bitsearch` 等欧美综合站。

### 2. 拆清两条线，按真机实测为准
- **线一：番号磁力源（`R-SRC-07` + `R-BRW-05`）**
  - **内置聚合规则**：只保留对番号命中高且 OkHttp 实测能直接出结果的源（如 `U3C3`、`Sukebei`、`TorrentKitty` + 接入 `JavBus` 磁力接口 / `OneJAV` 等实测可用源）；
  - **浏览器直达 + 嗅探增强**：挂 Cloudflare 盾或靠详情页哈希的站（如 `BT4G`、`BTDig`、`JavDB`）**不硬塞 OkHttp 聚合**，放在内置浏览器直达，并给 `BrowserLinks.kt` 嗅探器补上 `/magnet/<40位十六进制哈希>` 与详情页裸哈希识别（解决 BT4G 搜出结果但嗅探 0 条的问题）。
- **线二：番号资料源 `media` 与作品详情增强（`R-SRC-08` + `R-SRC-09`，合并原 `P2-27`）**
  - **多源级联兜底（`R-SRC-08`）**：优先无强盾的 **`DMM / FANZA`、`Jav321`、`JavBus` 多镜像**，备选 **`JavDB` 镜像**，解决「搜出磁力但结果页顶部没有封面、标题、演员、发行日期」的问题。
  - **资料字段与交互扩充（`R-SRC-09`）**：
    - 在 `MediaDetail` 与 `MediaHeader` 中补齐：**片商 / 厂牌、系列、题材标签（Tags）、片长、官方剧照预览图（Sample Images）**；
    - **官方剧照预览图**：从 DMM / JavBus / JavDB / Jav321 等资料站提取官方宣传截帧（通常 6–20 张），列表以横向缩略图条展示（复用 Coil 带代理/DoH/动态 `Referer` 客户端），点击弹窗看高清大图，无剧照作品（部分老片/FC2）自动隐藏该区块；与首页唯一 BT 预览入口互补；
    - **字段可点击反查**：演员（带 `actorKey` 进演员作品页，纯文本 `actorNames` 点击直接触发搜索）、题材标签（默认折叠一行可展开）、片商、系列均支持点击反查同类作品；
    - **搜索展示分流**：搜演员/关键词先展示轻量封面墙（`DiscoverFeedItem`：封面/标题/番号/来源），点进封面后拉完整 `MediaDetail`；直接搜具体番号一步直达详情页。
- **开源实现参考**：
  - `ovnrain/javbus-api`：参考 JavBus 多镜像切换、`age=verified` Cookie 及 `ajax/uncledatoolsbyajax.php`（带 `gid`/`uc`/`img` 与 `Referer`）磁力请求构造；
  - `metatube-community/metatube-sdk-go`、`Yuukiy/JavSP`、`sqzw-x/mdcx`：参考 30+ 资料站选择器、番号规范化（普通番号/FC2/素人/无码）与防反爬 Header。

---

## 重点设计方案 2：`R-STREAM-01` · 方案 A（内置浏览器嗅探 `.m3u8` 喂 `libmpv` 在线播）

- **用户已拍板定位（2026-12-22）**：在保留 BT 原盘下载 + 本地播放的同时，新增轻量在线播放，实现「搜索番号后同时有 **封面资料 + 在线播放入口 + 磁力下载列表**」。
- **借鉴参考**：`twobirdsfly/Hentai-Park`（多源在线播放思路）与 `fekilooo/javbrowser`（Android WebView 自动拦截 `.m3u8` 交由原生播放器播放）。
- **核心约束（防维护灾难）**：
  - **不写死易失效的站外 JS 反混淆爬虫**；
  - 番号结果页提供「在线播放」入口（直达主流在线番号站如 Jable / MissAV / NJAV 等），进入内置浏览器后由 WebView 自动过盾并嗅探真实加载出的 `.m3u8` / `.mp4` 视频流，提取必要的 `Referer` / `User-Agent` / `Cookie`；
  - 用户确认后直接将流 URL + 受控请求头交由现有的 **`libmpv`** 全屏播放（天然复用迅雷/SubtitleCat 中文字幕、倍速、手势控制，无网页广告弹窗）；
  - 严格遵守 SSRF 防护与同源/HTTPS 安全校验，在线播放流量须提醒用户走代理时消耗代理流量。

---

## 常用构建与交付命令

```powershell
# 开发与打包前务必先同步远端最新 main，并检查开放 PR
git fetch origin
git pull --ff-only origin main
gh pr list --state open

$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'
.\gradlew.bat :app:assembleDebug :app:compileDebugUnitTestKotlin --no-daemon
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
Copy-Item $apk 'D:\Antifravity_download\BTPlayer-debug.apk' -Force
```
