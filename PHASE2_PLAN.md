# BT Player — Phase 2 制作计划与执行计划

> **当前断点 · P2-32 代码、单测与 APK 已交付，待真机对照验收；2026-12-22 新增真机反馈与需求**　Gemini 已一次完成 P2-32 全部六项改动、154 项 JVM 回归测试与 Debug APK 打包交付，详情与断点见[工作记录](PHASE2_WORK.md#p2-32)。用户 2026-12-22 实测日志分析与新增需求（日志留痕、大 `moov` 索引、播放优先、快进不暂停、预览隔离、字幕重设计、浏览器与搜索源）见 [REQUIREMENTS_20261222.md](REQUIREMENTS_20261222.md)。
>
> 产品范围和工程约束见 [DESIGN.md](DESIGN.md) 第一部分 §2、§5 和第二部分 §四。

---

## 0. 用户决定（现行有效）

| 编号 | 主题 | 用户决定 |
| --- | --- | --- |
| U1 / U6 | 内置规则与许可证 | 复用 GitHub 开源规则（Jackett / Prowlarr Cardigann YAML 转写磁力站、metatube-sdk-go 参考资料站）；不卡许可证，在「开源许可」页保留出处署名 |
| U2 / U14 | 演员 | 只做演员搜索与作品列表；关注演员整体取消，底部固定 4 Tab（首页 / 搜索 / 历史 / 设置） |
| U3 / U4 / U13 | 在线字幕 | 保留，给本地与 BT 播放用（批次 2）：OpenSubtitles 官方 API（设置填 Key 启用）+ 规则型字幕源；只支持 `.zip` 与单文件，不做 `.rar` / `.7z`；`.ass` 配中文字体 |
| U7 / U8 / U9 | 搜磁力与复制 | 番号多源汇总、按 infohash 去重、标来源；每条磁力支持「复制磁力」（仅留 `xt`，去 Tracker 与 passkey）；内置站越多越好 |
| U10 / U11 / U12 / U15 | 产品定位 | **番号磁力搜索 + BT 下载 + 播放器（含 BT 边下边播）**；不做网站在线播放、每日更新 / 榜单；番号搜索直接进番号结果页（顶部作品资料头 + 下方多站磁力） |
| U16 / U17 | 磁力输入与单视频打开 | 无前缀裸哈希自动补全、名称+磁力混排提取（无 `dn` 用前文作临时标题）、多条磁力批量解析供勾选；单视频任务统一打开文件树/详情页 |

> 参考项目：[Hentai-Park](https://github.com/twobirdsfly/Hentai-Park)（AGPL-3.0，仅借鉴「站点隔离」与「能力以实际显示为准」思路）。

---

## 1. 总体设计与红线

### 1.1 文件归属
P2-32 由 Gemini 统一修改引擎、界面、测试与交付文件，跨模块修改无需等待原分工接手。其他任务沿用下表。

| 负责 | 文件 |
| --- | --- |
| Codex | `core/network/**`、`engine/source/**`、`engine/player/**` 字幕热加载、`cpp/mpv_bridge.cpp`、`app/src/main/assets/rules/**`、`app/src/test/**` |
| Antigravity | `ui/**`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt`、`PlayerActivity.kt`、`AppSettingsStore.kt`、gradle、文档与打包交付 |
| 共享 | `domain/**`、`core/model/**`、`BTPlayerApp.kt`、`data/db/**`（变动须在 WORK 写「共享契约 · …」） |

### 1.2 架构红线
1. **规则纯声明式**：仅允许 CSS / XPath / JSON 路径、属性提取、受限正则（≤ 512 字符、单次 ≤ 200 ms、单次抽取总预算 1500 ms）、模板变量（白名单并 URL 编码）；不执行 JS，WebView 不注册 `addJavascriptInterface`。
2. **网络与本地隔离**　规则、API 和详情提取统一经 `NetworkStack`，本地回环流保持直连，`PublicMetadataCacheClient` 保持独立路径。P2-31 中用户主动打开的网页另用浏览器会话，不继承规则代理，不交换 Cookie，不能作为规则后台请求通道。
3. **SSRF 防护**：默认仅 `https`（`http` 须显式声明且限公网）；DNS 解析后拦截回环/私网/链路本地/组播/保留段（IPv4 & IPv6）；手动跟随重定向（≤ 5 跳），每跳复检，跨域剥 Cookie/Authorization。
4. **敏感信息不落地**：Cookie、代理口令、OpenSubtitles API Key 不进日志、不进 Room。
5. **原子更新与回滚**：下载 → sha256 → 签名 → schema → 语义全过才切换，任何失败保留现版。
6. **Room**：当前使用 schema 4 与 `btplayer-v4.db`（内置、订阅当前、订阅回滚三槽位）；后续正式版本严禁 `fallbackToDestructiveMigration`。
7. **限流**：每源并发 ≤ 2；尊重 429 / `Retry-After`（封顶 15 min）；列表卡仅用规则 `magnetHint`，不为每卡查磁力站。
8. **许可证**：随 APK 分发的开源规则在「设置 → 关于 → 开源许可」保留署名与许可全文。

### 1.3 规则格式 v1 约束
- `kinds` 分 `media`（资料站：`search` / `detail` / `actorSearch` / `actorWorks`）、`magnet`（磁力站：`search`）、`subtitle`（字幕源，批次 2）。
- 支持 `sel` / `xpath` / `json`、`format = json`、`detail.requests`（同源最多 2 次）、`magnetHint`。
- 订阅 `index.json`：`publisher`、`publicKey`（Ed25519 32B Base64）、`rules`、`signature`（64B Base64）；首次订阅 TOFU 确认指纹，未签名来源仅允许手动确认更新。
- 限制：单规则 ≤ 256 KiB，输入 HTML 截断 2 MiB，`RuleCodec` 严格拒绝未知键。

---

## 2. 未完成与待跟进条目

### P2-32 下载调度与智能预览

| 负责人 | 状态 | 同一批次内的实施范围 |
| --- | --- | --- |
| Gemini | **已编码打包 · 待真机验收** | P0 精确定位关键帧、预览按就绪顺序出图、音视频双窗口、跨任务带宽调度。P1 分片诊断、可连续播放时长。六项已同批实现并通过 154 项 JVM 校验，待真机安装与同条件对照验收 |

[实施顺序、源码入口、实测数据与验收条件](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。两份 MP4 分别复测。预览在当前页补图，播放遇到缺片能在数据到达后自动续播，退出后还原其他任务的策略。索引不可用时保留回退路径。记录同条件前后对照及未覆盖场景。

### P2-31 搜索与浏览器待验收

按[真机验收表](PHASE2_WORK.md#真机验收)复测和复审。同源详情只按需读取，XML 禁止外部实体。P2-13 只保留手动浏览与验证，不同步 Cookie，不自动重试挑战，不允许网页直接调用应用接口或发起下载。

### 2.1 批次 1 遗留项（阻塞 / 缺失 / 待改进）
| ID | 内容 | 负责 | 状态 |
| --- | --- | --- | --- |
| P2-29 | 番号提取、多段编号、无资料源提示、镜像切换与异常磁力名称。见[搜索用例](PHASE2_WORK.md#p2-29-番号搜索) | Codex | **待审查** |
| P2-30 余项 | [下载与播放未验收场景](PHASE2_DOWNLOAD_PREVIEW_FIX.md#遗留复测)随 P2-32 回归 | Gemini | 待真机 |
| P2-27（余项） | 磁力站与二跳规则并入 P2-31。资料站 JavBus、JavDB、OneJAV、NJAV 等另行核实 | 规则及网络 agent | 资料站待补齐 |
| P2-33（新需求） | **下载重载/重进续速优化**：用户反馈每次重新加载时 BT 下载速度会从很慢重新爬坡，调研并实现延续已有连接/peer/热态速度方案（详见 [WORK](PHASE2_WORK.md#其他待办)） | 引擎（待排期） | 已登记 |
| P2-31 后端项 | **聚合搜索 Fake-IP 兼容**：`NetworkStack` 的 `PublicSourceDns` 当前拒绝 `198.18.0.0/15`（Clash/V2Ray TUN 模式 Fake-IP），导致手机开梯子后聚合源仍被拦截失败（内置浏览器前端已先行放行 `198.18.0.0/15`） | Codex | 待评估 |

### 2.2 批次 2：在线字幕（搜索与下载已实现，待真机验收）

搜索、下载、离线复用和字幕源管理的实现及验证范围见[在线字幕搜索与下载](PHASE2_WORK.md#在线字幕搜索与下载)。
| ID | 内容 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- |
| P2-18 | `SubtitleService`：OpenSubtitles 官方 REST API（设置填 Key 启用）+ 规则型字幕源；`.zip` 解压安全守卫（≤ 20 MiB、≤ 200 条、防 Zip Slip）；`.rar/.7z` 提示不支持；转 UTF-8 并按 `mediaKey` 存储（随任务删除） | Codex | — | 已同意 |
| P2-19 | `.ass` 中文字体：`mpv_bridge.cpp` 配 `sub-fonts-dir` 与 `sub-font`（优先系统 CJK 字体，不行则内置子集字体 ≤ 5 MB） | Codex | — | 已同意 |
| P2-20 | 播放器字幕面板「在线搜索」+ 设置「字幕源管理页」（自动带入番号/文件名、热加载、延迟/字号/编码保留） | Antigravity | P2-18 | 已同意 |

**批次 2 验收**：BT 与本地播放中各搜一次字幕并热加载；GBK `.srt` 不乱码，`.ass` 不出方块；恶意 `../` zip 与超大 zip 被拒；未填 OpenSubtitles Key 时不报错；删除任务同步清字幕；不影响 BT 下载与拖动。

### 2.3 批次 3：收尾（未开始）
| ID | 内容 | 负责 | 依赖 | 状态 |
| --- | --- | --- | --- | --- |
| P2-14 | （可选）书架无封面按番号补封面（排在 V7-35 包内图与截帧之后，可关闭） | Codex + Antigravity | 资料站可用 | 已同意（可选） |
| P2-23 | Phase 2 端到端验收、Auto Backup 隐私复查、文档同步、最终 APK、推送 GitHub | Antigravity + 用户 | 批次 1、2 | 已同意 |

---

## 3. 待裁决风险
1. **浏览器**　Chromium 无法复用 NetworkStack 的逐跳检查，单独审查会话边界，真机验证外部浏览器回退。
2. **来源覆盖**　资料站空缺、二跳网站实际可达性与规则失效分别记录。
3. **批次 2 待验证**：系统 CJK 字体能否被 `libass` 直接读取；OpenSubtitles 对番号覆盖率。
4. **临时残留**：`%TEMP%\BTPlayer-P2-00` 此前被策略拦截未删，可按需手动清理。
