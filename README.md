# BT Player (BT-Video-Player)

一款面向 Android 手机的**零服务端、纯本地 BT 视频播放器与番号搜索工具**，基于 **Kotlin + Jetpack Compose (Material 3) + libtorrent4j + libmpv JNI** 构建。

它把**番号资料与磁力搜索、内置浏览器嗅探、BT 书架下载、10 帧抽帧预览、边下边播与多源字幕管理**整合在一个应用中，不依赖任何自建后端服务器，已下载内容完全离线可用。

> **系统要求**：Android 10 及以上（`minSdk 29`），仅支持 **`arm64-v8a`** 手机（满足 Android 15/16 16KB 页对齐）。

---

## 核心功能

| 模块 | 主要能力 |
| --- | --- |
| **书架下载与后台解析** | 粘贴磁力链接、裸哈希、混排文本或导入 `.torrent` 种子；支持 4 路并行批量解析与后台持续解析，按文件勾选下载、断点续传、按番号自动补封面，完成后可导出到系统 `Download/BTPlayer/` |
| **番号搜索与资料浏览** | 内置多源聚合搜索（资料源 `JavBus` / `Jav321` + 番号磁力聚合）及 9 个直达站点；展示作品封面、演员、片商、系列、标签与官方剧照，支持按演员/标签/片商/系列反查作品合集，支持订阅自定义 JSON 规则 |
| **内置浏览器与资源嗅探** | 单窗口浏览（拦截广告弹窗与自动跨站跳转），自动嗅探网页中的磁力、`.torrent` 与 40 位哈希链接，支持手机排版/全貌免刷新切换 |
| **BT 边下边播与 10 帧预览** | 内嵌 `libmpv` 播放内核支持全格式软/硬解、BT 边下边播、本地直读、双轨（视频+音频）预读与带宽协调；支持按容器关键帧索引边下边抽 10 帧预览，预览页可直接续播 |
| **一站式字幕管理** | 支持内封字幕、BT 同名字幕自动匹配与语言偏好、本地外挂（SRT/ASS/SSA/VTT/ZIP）、在线搜字幕（迅雷 / SubtitleCat / 订阅源）、双语字幕、编码识别（含 GBK/Big5/UTF-16/Win-1252）、快捷开关与字号/样式调节 |
| **历史、分享与隐私隔离** | 文件级断点续播历史；支持短磁力分享（不含私有 Tracker 参数）；关闭 Android 系统自动备份、`.nomedia` 隔离相册，兼容 Android 默认 VPN 与代理/DoH |

> 各功能模块的详尽使用说明、边缘规则与故障排查已整理归档至 **[docs/USER_GUIDE.md](docs/USER_GUIDE.md)**。

---

## 下载与安装

前往项目的 [GitHub Releases](https://github.com/xiamocanyue/BT-Video-Player/releases) 页面下载最新 `BTPlayer-debug.apk`（`arm64-v8a`），直接在 Android 10+ 手机上安装即可。

---

## 技术栈与目录结构

- **语言与界面**：Kotlin、Jetpack Compose、Material 3、Navigation Compose、Coil
- **数据与配置**：Room (KSP，schema 4)、DataStore Preferences
- **BT 与流媒体**：`libtorrent4j` (`2.1.0-39`)、Ktor CIO（本地 HTTP 206 Range 流服务）、OkHttp
- **播放内核**：`libmpv` JNI 桥接（`mpv_bridge.cpp`）、`ndk-build`

```text
app/src/main/
├── assets/rules/            # 内置磁力/资料规则、JSON Schema 与开源许可证
├── cpp/                     # libmpv JNI 桥接与 Piece 零拷贝 JNI
└── java/com/btplayer/app/
    ├── core/                # 诊断日志、模型、网络策略/Tracker/公共缓存、存储隔离
    ├── data/                # Room 数据库、Repository、DataStore 设置
    ├── domain/              # 引擎、源与播放器契约接口
    ├── engine/              # bt / stream / player / preview / source 五大核心引擎
    └── ui/                  # 首页书架、搜索、内置浏览器、解析、10 帧预览、播放器与设置页
```

---

## 本地构建与校验

- **环境要求**：JDK 17（`JAVA_HOME`）、Android SDK（`platforms/android-36`、`build-tools/35.0.0`、`ndk/29.0.13846066`）

```powershell
$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'
$apk = 'app\build\outputs\apk\debug\app-debug.apk'

# 构建 arm64-v8a Debug APK 并编译单测
.\gradlew.bat :app:assembleDebug :app:compileDebugUnitTestKotlin --no-daemon

# 校验 16KB 页对齐与 APK v2 签名
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 $apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify --verbose $apk
```

---

## 项目文档

> **协作同步要求**：每次开始开发、排查问题、修改文档或提交前，**必须先检查并 `git pull` 远端最新 `main`、查看开放 PR 列表**，且修复 Bug 须遵循**根因修复准则**。功能 PR 同步更新代码、单测与详细说明（首页摘要写 `README.md`，细节行为写 `docs/USER_GUIDE.md`），不改 `PLAN.md` / `HANDOFF.md`。

- [详细功能说明与使用手册（USER_GUIDE）](docs/USER_GUIDE.md)
- [架构设计、工程约束与协作规则（DESIGN）](DESIGN.md)
- [全局待办看板（PLAN）](PLAN.md)
- [当前活跃交接与测试断点（HANDOFF）](HANDOFF.md)
- [历史归档文档](docs/archive/)
