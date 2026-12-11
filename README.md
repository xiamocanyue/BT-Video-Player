# BT Player (BT-Video-Player)

一款面向 Android 手机的**番号磁力搜索 + BT 下载 + 播放器（含 BT 边下边播）一体化应用**（无自建服务端依赖），基于 **Kotlin + Jetpack Compose (Material 3) + libtorrent4j + libmpv JNI** 构建。

> 当前进度：**Phase 1 (v7) 已完成真机验收**；**Phase 2 批次 1 已实现部分全部真机验收通过**（遗留 `P2-29` 搜索可能搜不到排查、`P2-13` WebView 过盾阻塞、`P2-27` 缺失资料站规则，以及 `PHASE2_DOWNLOAD_PREVIEW_FIX.md` 的下载慢/预览/播放无画面专项修复）；批次 2 在线字幕未开始。文档分工见下方「相关文档」。

---

## 核心特性

### 1. 磁力 / `.torrent` 解析与下载引擎
- **全屏独立解析页**：支持粘贴磁力链接与导入本地 `.torrent`，内置 28 个公共 Tracker、DHT 引导节点与可选公共 `.torrent` 缓存回退；实时展示 `DHT`、`Tracker`、`Peer (已连/已知)` 诊断信息与失败一键重试。
- **精细选文件与图+视频混存**：全屏文件树支持整行勾选及「全选 / 仅选视频 / 仅选图片 / 清空」快捷操作；同种子内视频、图片与字幕统一保存在 App 私有隔离目录（带 `.nomedia` 防系统相册扫描）。
- **单所有权协调器 (`TorrentCoordinator`)**：
  - 稀疏存储 + 定期/切后台/完成时原子保存 `fastresume`，防冷启动重下；
  - **块级实时进度**：UI 实时显示块级下载字节（解决 32 MiB 超大分片种子“速度动但进度假死”的问题），完成判定与直读校验严格基于哈希校验进度；
  - 常规下载采用稀有优先策略（去掉全局 `SEQUENTIAL_DOWNLOAD`），播放时动态启用播放头前向高优先窗口；
  - 瞬时原生错误记录详细错误码并在恢复下载后自动清除；
  - 一键通过 `MediaStore` 导出已完成文件至手机 `Download/BTPlayer/` 或保存图片至相册 `Pictures/BTPlayer/`。

### 2. `libmpv` 边下边播与播放器体验
- **本地回环 Range 206 流媒体 (`LocalRangeServer`)**：未下完视频走本机 Ktor HTTP Range 206 按需取片，已校验完成视频自动直读本地文件（零回环开销）；已根治 Android 16 严格 `fdsan` 下的 `libmpv` 闪退问题。
- **流播聚焦加速 (Streaming Focus Mode)**：起播与拖动进度条时立即抢先调度目标点前后分片 + 文件头尾索引分片，并在缓冲期临时将同任务非紧急背景分片降级让路，提升边下边播跳转响应速度。
- **播放器交互**：
  - 40dp 高触控区自定义进度条，支持点按、拖拽、居中时间/偏移气泡，以及**已下载分片高亮分段条**（暂停下载后一目了然哪些区间可本地秒拖）；
  - `-10s / +10s` 快捷跳转、自适应横滑快进、左右侧亮度/音量手势（带 24dp 边缘防误触区）；
  - 可展开 `0.75x / 1.0x / 1.25x / 1.5x / 2.0x` 倍速选择 + 长按屏幕 `2.0x` 倍速；
  - 三种真实画面比例切换（**适应 / 裁剪铺满 / 拉伸铺满**）；
  - 内封与外挂字幕（UTF-8 / ZIP 解压、延迟微调、字号缩放）；Phase 2 增加在线字幕搜索；
  - **默认保留系统导航键**，可在设置「外观与播放显示」中按需开启沉浸式播放。

### 3. 10 帧渐进抽帧预览 (`FramePreviewEngine`)
- 进入预览先并发预拉视频头尾索引分片，待索引到位再启动解码器；
- 已固定到下载书架的任务（或用户显式放宽预算时）不受 32 MiB 试看上限限制，所有已拉取分片 100% 复用于正式下载；
- 本地已有分片优先出图，剩余采样点并发预取并按分片就绪顺序更新，采用无进展停滞超时保护。

### 4. 界面与管理
- 底部 4 Tab 架构：**首页（下载书架） / 搜索（番号搜磁力 + 演员搜索） / 历史 / 设置**；
- **清理与历史解耦**：首页长按与「存储与缓存清理」统一仅清理本地下载文件（保留观看历史与「恢复下载」入口）；观看历史支持在「历史」栏**长按单条删除**与**一键清空**；
- 详情页默认仅主展示已勾选下载的文件，未选文件折叠在底部（支持一键补选），全局速度统一为等宽 `MB/s`；
- 内置亮/暗主题、多强调色、应用内诊断与崩溃日志导出。

---

## 技术栈与项目结构

- **语言与 UI**：Kotlin、Jetpack Compose、Material 3、Navigation Compose、Coil
- **数据与配置**：Room (KSP)、DataStore Preferences
- **BT 与流媒体**：`libtorrent4j`、`libtorrent4j-android-arm64`、Ktor Network/CIO、OkHttp、JNI (`btpiececopy`)
- **播放内核**：`libmpv` JNI 桥接 (`mpv_bridge.cpp`)、`ndk-build` (`Android.mk`)，仅构建真机 `arm64-v8a`（满足 Android 15/16 16KB 页对齐要求）

```text
app/src/main/
├── cpp/                     # libmpv JNI 桥接与 libtorrent Piece 零拷贝 JNI (Android.mk)
└── java/com/btplayer/app/
    ├── core/                # 诊断日志、模型、网络/Tracker/公共缓存、存储隔离与原子快照
    ├── data/                # Room 数据库、Repository、DataStore 设置
    ├── domain/              # 引擎与播放器契约接口
    ├── engine/
    │   ├── bt/              # TorrentCoordinator、PieceScheduler、PieceReader、NativeTorrentSession
    │   ├── stream/          # LocalRangeServer (HTTP 206 回环服务)
    │   ├── player/          # MpvPlayerController、PlaybackBackends
    │   └── preview/         # FramePreviewEngine (10 帧渐进预览)
    └── ui/                  # Compose 4 Tab 页面、任务详情、图片浏览器、预览页、播放器 HUD
```

相关文档：
- [DESIGN.md](DESIGN.md) — 总体设计与改进计划：产品与架构、工程流程与踩坑规避、用户约定与三方协作规则、跨阶段路线
- [PHASE1_PLAN.md](PHASE1_PLAN.md) — Phase 1（v7 收口）计划：当前断点、条目与状态、门禁与验收标准
- [PHASE1_WORK.md](PHASE1_WORK.md) — Phase 1 工作记录：实现留言、三方审查、测速记录与日志分析
- [PHASE2_PLAN.md](PHASE2_PLAN.md) — Phase 2 计划：规则引擎、番号搜磁力与资料头、演员搜索、在线字幕
- [PHASE2_WORK.md](PHASE2_WORK.md) — Phase 2 工作记录：未结项实现摘要与待验证要点
- [PHASE2_DOWNLOAD_PREVIEW_FIX.md](PHASE2_DOWNLOAD_PREVIEW_FIX.md) — 下载慢 / 预览出不来 / 播放无画面专项排查与修复计划

---

## 构建与校验

### 环境要求
- JDK 17（`JAVA_HOME`）
- Android SDK：`platforms/android-36`、`build-tools/35.0.0`、`ndk/29.0.13846066`（使用 `ndk-build`，无需 Android Studio 或 CMake）
- 最低支持系统：Android 10 (`minSdk = 29`)，目标架构：`arm64-v8a`

### 编译命令（Windows PowerShell）
```powershell
$env:JAVA_HOME = 'D:\JDK17'
$env:ANDROID_HOME = 'D:\AndroidSDK'

# 构建 arm64-v8a Debug APK
.\gradlew.bat :app:assembleDebug --no-daemon

# 校验 16KB 页对齐与 APK 签名
& "$env:ANDROID_HOME\build-tools\35.0.0\zipalign.exe" -c -P 16 4 app\build\outputs\apk\debug\app-debug.apk
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" verify app\build\outputs\apk\debug\app-debug.apk
```

---

## 开发路线图

- [x] **Phase 1 (v1–v6)**：独立 BT 引擎、磁力/种子解析、边下边播、10 帧预览、图文混存详情页、本地导出、存储清理与恢复、真机稳定性打磨
- [x] **Phase 1 (v7)**：批次 1–3 全部完成并通过真机验收；`V7-27` / `V7-22` / `V7-18` / `V7-40` 暂缓为可选优化项（见 PHASE1_PLAN.md）
- [ ] **Phase 2（批次 1 主体已验通过）**：方向清理、补丁 C/D、规则引擎、4 条内置磁力站、订阅验签回滚、镜像测速、番号搜磁力、资料头、演员搜索、批量混排磁力解析与单视频文件树打开已真机通过；待跟进 `P2-29` 搜索可能搜不到、`P2-13` WebView 过盾、`P2-27` 补齐资料站与 `PHASE2_DOWNLOAD_PREVIEW_FIX.md` 修复；批次 2 在线字幕与批次 3 收尾未开始（见 PHASE2_PLAN.md）
- [ ] **Phase 3**：观看历史（BT / 本地）续播打磨、短磁力/口令二维码海报分享与多入口接收、发布打磨
- [ ] **v8 远期评估**：MP4/MKV 关键帧索引精准定片、libmpv 预览解码 PoC、Android 14+ 用户发起的数据传输作业
