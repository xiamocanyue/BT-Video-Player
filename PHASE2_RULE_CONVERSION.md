# P2-24 开源规则转换报告

规则以 Git 快照作为输入。转换器只读取 ZIP 内的 JSON、YAML、许可证或待核对的源码文本。

## KazumiRules

固定版本 [27e058d243d7f14ecf3ec14407724b3c314d1416](https://github.com/Predidit/KazumiRules/tree/27e058d243d7f14ecf3ec14407724b3c314d1416)，许可证 MIT。
跳过标为废弃的 77 条规则。

| 规则或站点 | 结果 | 转换的字段 | 需要人工处理的字段或能力 |
| --- | --- | --- | --- |
| 7sefun.json | 已生成，选择器【待验证】 | 搜索路径与 XPath、同源作品链接、线路 → 集，标记浏览器嗅探 | useNativePlayer、详情标题取 HTML title，分组未提供名称时按顺序编号 |
| AGE.json | 已生成，选择器【待验证】 | 搜索路径与 XPath、同源作品链接、线路 → 集，标记浏览器嗅探 | adBlocker、useNativePlayer、详情标题取 HTML title，分组未提供名称时按顺序编号 |
| DM84.json | 已生成，选择器【待验证】 | 搜索路径与 XPath、同源作品链接、线路 → 集，标记浏览器嗅探 | adBlocker、useNativePlayer、详情标题取 HTML title，分组未提供名称时按顺序编号 |
| LMM.json | 需要单独评审反爬配置 | — | adBlocker、antiCrawlerConfig、useLegacyParser、useNativePlayer、usePost |
| bnl.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、antiCrawlerConfig、chapterApiConfig、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| dalvdm.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| giriGiriLove.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、chapterApiConfig、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| huazidm.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、antiCrawlerConfig、chapterApiConfig、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| mgnacg.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| moonci.json | 需要 API、POST、旧解析器或非嗅探播放器适配 | — | adBlocker、antiCrawlerConfig、searchApiConfig、useLegacyParser、useNativePlayer、usePost、searchMode/chapterMode/usePost/useWebview |
| mutefun.json | 需要单独评审反爬配置 | — | adBlocker、antiCrawlerConfig、useLegacyParser、useNativePlayer、usePost |
| xzh.json | 已生成，选择器【待验证】 | 搜索路径与 XPath、同源作品链接、线路 → 集，标记浏览器嗅探 | adBlocker、antiCrawlerConfig、useLegacyParser、useNativePlayer、usePost、详情标题取 HTML title，分组未提供名称时按顺序编号 |

## Jackett

固定版本 [e4d2bd7f416f183f2aa690bc297735f9b3d6e5d5](https://github.com/Jackett/Jackett/tree/e4d2bd7f416f183f2aa690bc297735f9b3d6e5d5)，许可证 GPL-2.0。

| 规则或站点 | 结果 | 转换的字段 | 需要人工处理的字段或能力 |
| --- | --- | --- | --- |
| sukebeinyaasi.yml | 已生成，选择器【待验证】 | search、title、code、uri、size、date、seeders | fields.category、fields.details、fields.leechers、fields.grabs、fields.downloadvolumefactor、fields.uploadvolumefactor、番号由标题提取，等待实页验证 |
| onejav.yml | 多搜索路径需要人工合并 | — | fields.category、fields.details、fields.poster、fields._actress、fields._tags、fields.description_text、fields.description、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、search.paths |
| torrentkitty.yml | 需要人工转写查询分支 | — | fields.category、fields.details、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、search.paths/inputs 模板表达式 |
| 1337x.yml | 多搜索路径需要人工合并 | — | fields.title_default、fields.title_optional、fields.category_optional、fields.category、fields.details、fields.date_year、fields.date_years、fields.date_today、fields.leechers、fields._username、fields.description、fields.downloadvolumefactor、fields.uploadvolumefactor、search.keywordsfilters、search.paths |
| thepiratebay.yml | 已生成，选择器【待验证】 | 人工转写 GET JSON 查询和 recent 分支、标题、番号、infohash、大小和做种数 | fields._id、fields.category、fields.details、fields.imdbid、fields.files、fields.leechers、fields._username、fields.description、fields.downloadvolumefactor、fields.uploadvolumefactor、search.keywordsfilters、search.paths/inputs 模板表达式、分类和上传者可选过滤、原标题改写与 Unix 日期 |
| xxxclub.yml | 列表未提供可直接读取的磁力或 infohash | — | fields.category、fields.details、fields.poster、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、fields.magnet/download |
| u3c3.yml | 已生成，选择器【待验证】 | search、daily、title、code、uri、size、date | fields.category、fields.details、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、rows.filters、番号由标题提取，等待实页验证 |

## Indexers

固定版本 [99add58c7e039705b5955f54f3960390155e235c](https://github.com/Prowlarr/Indexers/tree/99add58c7e039705b5955f54f3960390155e235c)，许可证 未声明。

| 规则或站点 | 结果 | 转换的字段 | 需要人工处理的字段或能力 |
| --- | --- | --- | --- |
| sukebeinyaasi.yml | 有 Jackett 对应规则，本次只保留一个来源 | search、title、code、uri、size、date、seeders | fields.category、fields.details、fields.leechers、fields.grabs、fields.downloadvolumefactor、fields.uploadvolumefactor、番号由标题提取，等待实页验证 |
| onejav.yml | 多搜索路径需要人工合并 | — | fields.category、fields.details、fields.poster、fields._actress、fields._tags、fields.description_text、fields.description、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、search.paths |
| torrentkitty.yml | 需要人工转写查询分支 | — | fields.category、fields.details、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、search.paths/inputs 模板表达式 |
| 1337x.yml | 多搜索路径需要人工合并 | — | fields.title_default、fields.title_optional、fields.category_optional、fields.category、fields.details、fields.date_year、fields.date_years、fields.date_today、fields.leechers、fields._username、fields.description、fields.downloadvolumefactor、fields.uploadvolumefactor、search.keywordsfilters、search.paths |
| thepiratebay.yml | 需要人工转写查询分支 | — | fields._id、fields.category、fields.details、fields.imdbid、fields.files、fields.leechers、fields._username、fields.description、fields.downloadvolumefactor、fields.uploadvolumefactor、search.keywordsfilters、search.paths/inputs 模板表达式 |
| xxxclub.yml | 列表未提供可直接读取的磁力或 infohash | — | fields.category、fields.details、fields.poster、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、fields.magnet/download |
| u3c3.yml | 有 Jackett 对应规则，本次只保留一个来源 | search、daily、title、code、uri、size、date | fields.category、fields.details、fields.leechers、fields.downloadvolumefactor、fields.uploadvolumefactor、rows.filters、番号由标题提取，等待实页验证 |

## metatube-sdk-go

固定版本 [7c837fb35b9db85a8d614e1c9aacda3271570f63](https://github.com/metatube-community/metatube-sdk-go/tree/7c837fb35b9db85a8d614e1c9aacda3271570f63)，许可证 Apache-2.0。

| 规则或站点 | 结果 | 转换的字段 | 需要人工处理的字段或能力 |
| --- | --- | --- | --- |
| JavBus | 固定快照只提供作品元数据解析，缺少完整的磁力与演员端点 | 已核对普通和无码搜索入口、已核对列表的 movie-box 与详情的 bigImage、品番、发售日期、star-name | 磁力表 AJAX 的变量、端点和选择器、演员搜索与作品列表端点 |
| AIRAV | 固定快照中没有对应提供方 | — | 补充可核验的公开规则与实页夹具 |
| NJAV | 固定快照中没有对应提供方 | — | 补充可核验的公开规则与实页夹具 |
| JavDB | 固定快照中没有对应提供方 | — | 补充可核验的公开规则与实页夹具 |

排除需要账号的 ClearJAV、Empornium 和 PornoLab。生成规则已通过本地 schema 检查，实页搜索、磁力命中和播放仍需验收。

## 实页抽取抽查

- 用保存的 HTTPS 响应喂给同一个 JVM 规则引擎。7sefun 搜索读出 7 条作品，DM84 读出 3 条作品，U3C3 搜索读出 37 条候选磁力，sukebei.nyaa.si 的样例搜索读出 2 条候选磁力，TPB 的 recent 接口读出 50 条候选磁力。这些计数验证了对应页面能产生结构化记录，精确番号匹配留到 P2-09 / P2-26。
- AGE 的搜索请求返回 HTTP 403，xzh 返回 HTTP 200 但没有抽出作品，JavBus 返回 HTTP 302。AGE 与 xzh 的可用性、已生成规则的详情分集和实际播放均【待验证】。
- U8 未生成条目为 JavBus、OneJAV、TorrentKitty、AIRAV、NJAV、JavDB、1337x、XXXClub。OneJAV 的公开规则只给种子下载地址，1337x 和 XXXClub 的磁力在第二层详情页，TorrentKitty 的每日分支引用运行日期。其余站点的缺口见上表。
