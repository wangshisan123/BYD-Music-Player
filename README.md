<p align="center"><img src="app/src/main/res/mipmap-nodpi/ic_launcher.png" width="88" alt="随行音乐"></p>
<h1 align="center">BYD-Music-Player · 随行音乐</h1>
<p align="center">面向比亚迪 DiLink 和安卓车机的免登录音乐播放器 · Android 7.0+ · Kotlin · 零第三方依赖</p>
<p align="center">
  <a href="https://github.com/wangshisan123/BYD-Music-Player/releases/download/v3.6.5/BYD-Music-Player-v3.6.5.apk"><b>下载 v3.6.5 APK</b></a>　·　
  <a href="https://github.com/wangshisan123/BYD-Music-Player/releases">版本与校验文件</a>　·　
  <a href="https://github.com/wangshisan123/BYD-Music-Player/issues">反馈车型兼容性</a>
</p>
<p align="center">
  <a href="https://github.com/wangshisan123/BYD-Music-Player/actions/workflows/android.yml"><img src="https://github.com/wangshisan123/BYD-Music-Player/actions/workflows/android.yml/badge.svg" alt="Android CI"></a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/Version-3.6.5%20(vc24)-blue" alt="Version 3.6.5">
  <img src="https://img.shields.io/badge/Dependencies-Zero-success" alt="Zero Dependencies">
</p>

随行音乐是一款专为车机设计的轻量化、免登录音乐播放器（安装包约 600 KB，零第三方依赖）。搜一首歌或一个歌单，加入自己的通勤歌单，下次上车点「继续播放」即可从上次进度接着听；所有歌单、收藏和缓存均保存在本机。

![随行音乐发现页，含继续播放、我喜欢、最近播放和精选歌单](screenshots/v36/home.png)

| 日间模式 | 我的音乐 |
| --- | --- |
| ![日间模式](screenshots/v36/day.png) | ![本地歌单和收藏](screenshots/v36/mine.png) |

## 核心功能

- **多平台找歌与五源歌单**　支持歌曲、歌单、歌手、专辑四类搜索，聚合多音源（网易云、QQ 音乐、酷狗、酷我、咪咕、B 站纯音频流、5sing 等）；发现页精选歌单支持切换 **QQ / 网易 / 汽水（官方榜单，播放时跨源解析完整版）/ 酷狗 / 酷我** 五个来源；搜索结果和歌单列表临近底部自动分页去重，在线歌单最高支持载入 2000 首。
- **边播边存与离线播放**　播放过的歌曲自动通过本地代理边播边存（默认上限 `512 MB`，LRU 淘汰，支持设置内调整或清理），同时提供歌词磁盘缓存（`20 MB` LRU）与封面磁盘缓存（`32 MB` LRU），断网也能秒开已缓存曲目。
- **本地歌单与备份**　支持创建、置顶、排序、重命名、批量加歌与移除；支持通过系统文件选择器导出/导入 JSON 歌单备份（按歌单名合并、按来源和 ID 去重）。
- **车机交互与驾驶模式**　自适应宽屏/近方形分屏布局，支持夜间/日间/跟随系统与三档字号；底部播放条实时显示 `当前进度 / 总时长`；播放器提供大按钮「驾驶模式」、同步歌词（单行/三行/全屏/关闭）与播放队列拖动重排。
- **稳定与低占用**　零第三方库，`MediaPlayer.prepareAsync()` 内置 12 秒超时看门狗，自动跳过失败曲目（可关闭，连续最多尝试 3 首），离线快速失败不阻塞车机界面。

## 比亚迪 DiLink / 小迪语音适配

- **语音控制**　支持 `com.byd.action.AUTOVOICE_*` 广播与 NLU 槽位解析（点播、随机、我喜欢、最近播放、已缓存、推荐），本地优先、未命中自动回退在线聚合搜索；启动时自动向 `com.byd.autovoice` 注册并去重上报播放状态。出于行车安全考虑，语音提示弹窗默认关闭，且不记录语音指令明细到日志。
- **仪表与分屏**　内置 `InstrumentReporter`（A/B 双链路全反射独立降级）及 DiLink 分屏元数据适配，非比亚迪设备静默停用，不影响通用安卓车机。
- **自定义包名构建（仅限本地自用）**　公开发布版统一使用包名 `com.cheji.music`。如需在本地自行构建不同包名以适配特定车机环境，可通过 `-PbydAppId=<你的包名>` 指定；请勿公开发布或分发使用第三方应用包名的安装包。
- **安全说明**　`VoiceReceiver` 因需接收系统语音广播而设置了 `exported="true"`；在普通安卓设备上建议了解该广播入口可被本地其他应用触发。

## 安装与升级

1. 停车后，从上方下载通用版 APK（最低要求 Android 7.0，且车机允许安装第三方应用）。
2. 通过车机支持的方式打开 APK。已安装同包名、同签名版本的用户请先在设置中导出歌单备份，再覆盖安装；卸载会清除本机数据。
3. 首次使用无需注册。普通播放无需无障碍服务；如果方向盘按键无法控制播放，可在系统无障碍设置里按需开启「方向盘按键控制」。

这是独立第三方项目，与比亚迪官方无关联。反馈兼容性问题时请注明车型、DiLink 版本、屏幕方向和复现步骤，并隐去车架号、账号等个人信息。

## 数据与在线服务

- 搜索与播放会向第三方音乐服务发送搜索词或曲目信息，在线内容的可用性取决于网络、所在地区和服务授权。
- **公开版说明**：为保护个人配置与合规性，公开仓库不包含千千音乐和 CYAPI 通道，部分搜索结果、播放来源及歌词可能与个人本地构建存在差异。请遵守各服务条款，仅使用有权访问的内容。
- JSON 歌单备份仅包含歌单、收藏和排序，不包含音频文件、临时播放地址、播放队列或历史记录。

## 从源码构建

需要 **JDK 21** 与 **Android SDK 34**（`compileSdk 34` / `minSdk 24` / `targetSdk 34`）。

1. 若未设置 `ANDROID_HOME`，可参考 [local.properties.example](local.properties.example) 创建 `local.properties` 并配置 `sdk.dir`。
2. 构建调试包（包名 `com.cheji.music.dev`，可与正式包共存）：

   ```sh
   ./gradlew :app:assembleDebug
   ```

3. 执行 Release Lint 检查：

   ```sh
   ./gradlew :app:lintRelease
   ```

4. 自行签名并导出 Release APK（参考 [keystore.properties.example](keystore.properties.example) 创建 `keystore.properties`，或配置环境变量 `CHEJI_STORE_PASSWORD`、`CHEJI_KEY_ALIAS`、`CHEJI_KEY_PASSWORD`）：

   ```sh
   ./gradlew :app:exportApk
   ```

   导出产物位于 `dist/车机音乐.apk`（传 `-PbydAppId=...` 时输出 `dist/车机音乐-BYD小迪版-v<versionName>.apk`）。

## 自动化测试

真机/模拟器仪表测试源码位于 [CabinChecks.kt](app/src/androidTest/java/com/cheji/music/CabinChecks.kt)，覆盖本地歌单管理、分页去重、音频/歌词缓存与离线回放、`prepareAsync()` 超时看门狗、后台切歌与完播、试听过滤、比亚迪语音及仪表上报等路径。

## 版本说明

### v3.6.5（versionCode 24）
- **歌源对比面板**：播放详情页右侧新增「歌源对比」卡片，显示当前实际播放音源与所有候选歌源，支持一键切换音源及「搜索更多音源 / 重新搜索音源」。
- **匹配与试听三道拦截**：收紧时长容差（80%~120%）、清洗合唱歌手名、移除异名歌手回退、`audioLooksFull()` 动态字节阈值 + `Range` 回退、`bili` 时长校验、`onPrepared()` 远端试听片段自动跳过。
- **歌词准确性与覆盖率**：接入酷狗免费同步词库，所有词库强制 `artistMatches()` 防止同名异曲误配歌词。
- **缓冲焦点与断电记忆**：点歌立即抢占音频焦点（暂停左侧 QQ 音乐等其他音源）；播放队列/歌单/设置改为同步 `.commit()` 落盘防车机重启丢失。

### v3.6.4（versionCode 23）
- **小迪语音搜索增强**：对齐 `EXTRA_SERVICE_NAME` 跨进程可见性（`PlayerService` 设为 `exported="true"` + `stopWithTask="false"`）。
- **标准语音搜索兜底**：新增 `MEDIA_PLAY_FROM_SEARCH` Intent 入口与 `MediaSession.Callback.onPlayFromSearch()`。

### v3.6.3（versionCode 22）
- **宽屏车机双栏布局（不影响分屏/竖屏）**：`ratio >= 1.50` 时启用「左控右览」双栏，左侧常驻播放坞（自适应封面、歌名/来源、5 个高频操作、双端时长进度条与大号播放键），去掉底部通栏释放列表空间；分屏/窄屏/竖屏自动回退原有单栏。
- **「我的音乐」重排**：宽屏下「最近播放」改为 2 列×3 行卡片网格，「已缓存」与「+ 新建歌单」紧凑归位。

### v3.6.2（versionCode 21）
- **车机顶部遮挡修复**：移除 `FLAG_FULLSCREEN` 与沉浸式隐藏状态栏标志，接入 `WindowInsets` 安全区避开 DiLink 顶部日期/导航悬浮栏。
- **分屏/卡片封面修复**：`PlayerService` 同步写入 `METADATA_KEY_ALBUM_ART`、`ART`、`DISPLAY_ICON`、`ALBUM_ART_URI` 与通知栏 `setLargeIcon`（严格按 `song.key()` 防串图，缩放 ≤ 320px）；`ImageLoader` 改为按音源域动态匹配 `Referer`。

### v3.6.1（versionCode 20）
- **行车安全与隐私**：小迪语音广播默认关闭行车 Toast 提示，移除语音 `extras` 全量日志输出。
- **兼容性**：Release 签名启用 **v1 + v2 双签名**，兼容更多老版本 DiLink / 定制车机安装器。
- **工程与合规**：移除公开仓库中的第三方包名附件与 `MIT LICENSE`（待协议梳理）；CI 增加 `:app:assembleRelease`；`clean` 同步清理自定义包名输出 APK；消除 `InstrumentReporter` 反射 Lint 警告。

### v3.6.0（versionCode 19）
- 新增发现页五源歌单切换（QQ / 网易 / 汽水官方榜单 / 酷狗 / 酷我），全部免登录直连。
- 优化底部迷你播放条，在副标题右侧实时显示 `当前进度 / 总时长`。
- 新增扩展免登录音源（咪咕、B 站纯音频 DASH 流、5sing）与试听片段过滤。
- 新增边播边存音频缓存（512 MB LRU）、歌词磁盘缓存（20 MB LRU）与离线秒开。
- 移植比亚迪 DiLink / 小迪语音控制、仪表上报与分屏适配，支持 `-PbydAppId` 白名单构建。
- 新增 `MediaPlayer.prepareAsync()` 12 秒超时看门狗与后台自主切歌/完播。
- 本地歌单置顶/排序/批量管理与 JSON 导入导出备份；在线歌单加载上限提升至 2000 首。
- Release Lint 保持 **0 错误、0 Kotlin 编译警告**。

## 项目参考与说明

- DiLink 语音广播、仪表反射接口协议思路参考公开资料及 [ddmusic](https://github.com/XuMaoyin/ddmusic)（本项目以 Kotlin 独立实现）。
- 部分在线服务接口协议思路参考公开资料及 [music-lib](https://github.com/guohuiyuan/music-lib)（本项目以 Kotlin 独立实现）。
- 相关参考项目拥有各自版权与许可条款（如 AGPL-3.0 或未声明许可）。为避免许可冲突，本仓库暂不附带 MIT License，仅供个人学习交流与非商业研究使用。

---

**BYD Music Player** is an independent, zero-dependency Android car music player for BYD DiLink and Android head units. It supports multi-source search, offline audio caching, local playlists, synced lyrics, driving mode, and optional BYD XiaoDi voice integration without requiring an account.
