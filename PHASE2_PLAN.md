# BT Player — Phase 2 制作计划与执行计划

> **状态**：
> - **批次 1 已实现部分全部真机验收通过**（`P2-00` 含补丁 C/D、`P2-01`–`P2-12`、`P2-24`–`P2-26`、`P2-28` 已从本文与 [PHASE2_WORK.md](PHASE2_WORK.md) 清理，历史查 git）。
> - **批次 1 遗留 / 待跟进**：① **搜索可能搜不到**（12-11 用户反馈，列入后续改进）；② `P2-13` WebView 浏览器会话（阻塞待裁决）；③ `P2-27` 补齐缺失的内置资料站与磁力站规则。
> - **专项排查**：下载慢 / 预览出不来 / 播放无画面问题见 [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。
> - **批次 2（在线字幕）与批次 3（收尾）**：尚未开始。
> **范围依据**：[DESIGN.md](DESIGN.md) 第一部分 §2、§5 的 Phase 2；避坑条款见 DESIGN.md 第二部分 §四。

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

> 参考项目：[Hentai-Park](https://github.com/twobirdsfly/Hentai-Park)（AGPL-3.0，仅借鉴「站点隔离」与「能力以实际显示为准」思路，不复用代码）。

---

## 1. 总体设计与红线

### 1.1 文件归属
| 负责 | 文件 |
| --- | --- |
| Codex | `core/network/**`、`engine/source/**`、`engine/player/**` 字幕热加载、`cpp/mpv_bridge.cpp`、`app/src/main/assets/rules/**`、`app/src/test/**` |
| Antigravity | `ui/**`、`BtPlayerViewModel.kt`、`BtPlayerRoot.kt`、`PlayerActivity.kt`、`AppSettingsStore.kt`、gradle、文档与打包交付 |
| 共享 | `domain/**`、`core/model/**`、`BTPlayerApp.kt`、`data/db/**`（变动须在 WORK 写「共享契约 · …」） |

### 1.2 架构红线
1. **规则纯声明式**：仅允许 CSS / XPath / JSON 路径、属性提取、受限正则（≤ 512 字符、单次 ≤ 200 ms、单次抽取总预算 1500 ms）、模板变量（白名单并 URL 编码）；不执行 JS，WebView 不注册 `addJavascriptInterface`。
2. **统一网络栈与本地隔离**：出站 HTTP 统一经 `NetworkStack`；本地 `127.0.0.1` 回环流永远直连不走代理；`PublicMetadataCacheClient` 保持独立路径。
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

### 2.1 批次 1 遗留项（阻塞 / 缺失 / 待改进）
| ID | 内容 | 负责 | 状态 |
| --- | --- | --- | --- |
| P2-29 | **搜索可能搜不到问题排查与改进**（12-11 用户真机反馈）：排查搜不到结果的具体原因（网络/镜像可用性、站点反爬/需过盾、规则选择器失效、缺内置资料站导致关键词/演员无结果、番号或标题匹配过严等），并补齐针对性修复与明确提示 | Codex + Antigravity | **待排查** |
| P2-13 | **WebView 浏览器会话**（过盾取 HTML）：阻塞于 Chromium 出站无法继承 NetworkStack 的连接层 SSRF 与逐跳重定向校验，待裁决可接受的安全边界后再实现 | Antigravity + Codex | **阻塞 / 待用户** |
| P2-27（余项） | **补齐缺失的内置资料站与磁力站规则**：当前仅内置 4 条磁力站（sukebei、TPB、U3C3、TorrentKitty），缺内置资料站；JavBus、JavDB、OneJAV、1337x、XXXClub、NJAV 因公开响应或二级详情结构暂跳过（1337x/XXXClub 二级详情页取磁力待审格式扩展） | Codex（可由 Sonnet 代） | **待补齐 / 待裁决** |

### 2.2 批次 2：在线字幕（未开始）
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
1. **P2-13 WebView 过盾**：Chromium 出站无法走 `NetworkStack` 的连接层 SSRF/逐跳重定向检查，需确定安全边界。
2. **P2-27 资料站与二级详情磁力站**：当前无内置资料站，1337x/XXXClub 若支持二级详情页取磁力需先审格式扩展。
3. **批次 2 待验证**：系统 CJK 字体能否被 `libass` 直接读取；OpenSubtitles 对番号覆盖率。
4. **临时残留**：`%TEMP%\BTPlayer-P2-00` 此前被策略拦截未删，可按需手动清理。
