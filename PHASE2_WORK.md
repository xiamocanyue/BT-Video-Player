# BT Player — Phase 2 工作记录（未结项与阻塞项）

> 批次 1 已实现条目（`P2-00` 含补丁 C/D、`P2-01`–`P2-12`、`P2-24`–`P2-26`、`P2-28`）已通过真机验收并清理，历史实现与审查记录查 git（截至 `26b410d`，`EngineJvmChecks` **120 项全绿**）。本文件仅保留尚未结项的待跟进问题与阻塞项。

---

## 1. 批次 1 遗留项

### P2-29 搜索可能搜不到（12-11 用户反馈 · 待排查）
> [反馈·用户 12-11] 批次 1 其余功能已测过，但「搜索可能搜不到」，记录下来后续更改。
> - **后续排查方向**：① 当前内置仅 4 条磁力站（sukebei、TPB、U3C3、TorrentKitty），**无内置资料站**，输入非番号关键词或演员名时没有 `media` 源可返回作品/演员；② 磁力站域名墙/反爬/需过盾（`P2-13` 尚未实现）；③ 规则选择器或标题番号精确匹配过滤过严导致漏结果。

### P2-13 WebView 浏览器会话（阻塞 / 待用户裁决）
> [阻塞·Codex 12-11] 直接 WebView 导航走 Chromium 网络栈，无法继承 `NetworkStack` 的连接层 SSRF 检查与逐跳重定向校验（`shouldInterceptRequest` 对重定向只回调初始 URL，`shouldOverrideUrlLoading` 不覆盖 POST，`ProxyController` 仅改代理）。未接入 WebView 请求、Cookie 同步与挑战自动重试，待确认安全边界后再实现。

### P2-27 缺失内置规则（待补齐 / 待裁决）
> [实现·Codex 12-11] 已落地 4 条内置磁力站：`jackett-sukebeinyaasi.json`、`jackett-thepiratebay.json`、`jackett-torrentkitty.json`（`.cam`/`.ink`）、`jackett-u3c3.json`。
> - JavBus、JavDB、OneJAV、1337x、XXXClub、NJAV 因公开响应或二级详情结构暂跳过，当前包缺内置资料源，`fromMediaLink` 保留。
> - **【待裁决】**：对 1337x / XXXClub，可考虑为返回磁力的列表增加可选的同源结果详情链接字段，复用 NetworkStack 守卫与每源并发上限并限制单次查询详情请求数；待有可用实页并经审查后再改格式。

---

## 2. 专项排查（下载 / 预览 / 播放无画面）
- 12-11 补丁 D 真机日志排查结论与批次 B / C 修复方案见 [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md)。

---

## 3. 批次 2（在线字幕）与批次 3（收尾）
- `P2-18`、`P2-19`、`P2-20`、`P2-14`、`P2-23` 均未开始。
