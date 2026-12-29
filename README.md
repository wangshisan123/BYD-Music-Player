<p align="center"><img src="app/src/main/res/mipmap-nodpi/ic_launcher.png" width="88" alt="随行音乐"></p>
<h1 align="center">BYD-Music-Player · 随行音乐</h1>
<p align="center">面向比亚迪 DiLink 和安卓车机的音乐播放器 · Android 7.0+ · Kotlin</p>
<p align="center">
  <a href="https://github.com/wangshisan123/BYD-Music-Player/releases/download/v3.6.0/BYD-Music-Player-v3.6.0.apk"><b>下载 v3.6.0 APK</b></a>　·　
  <a href="https://github.com/wangshisan123/BYD-Music-Player/releases">版本和校验文件</a>　·　
  <a href="https://github.com/wangshisan123/BYD-Music-Player/issues">反馈车型兼容性</a>
</p>

随行音乐是一款免登录的车机音乐播放器。搜一首歌或一个歌单，加入自己的通勤歌单，下次上车点「继续播放」即可从上次的进度接着听。歌单和收藏保存在本机。

![随行音乐发现页，含继续播放、我喜欢、最近播放和精选歌单](screenshots/v36/home.png)

| 日间模式 | 我的音乐 |
| --- | --- |
| ![日间模式](screenshots/v36/day.png) | ![本地歌单和收藏](screenshots/v36/mine.png) |

截图来自 v3.6 设计迭代，左上角标识以发布版为准。

## 在车上听歌

- **找歌**　搜索歌曲、歌单、歌手或专辑。搜索结果和歌单列表接近底部时自动加载下一页。
- **整理歌单**　创建、置顶和排序本地歌单，批量添加曲目，导入或导出 JSON 备份。
- **播放**　查看同步歌词，调整播放队列，切换驾驶模式。可在设置中调整字号、主题和缓存容量。
- **车机控制**　支持标准媒体键，提供比亚迪小迪语音、仪表信息和分屏适配。具体表现取决于车型、系统版本和车机授予的权限。

## 安装与升级

1. 停车后，从上方下载通用版 APK。需要 Android 7.0 或更高版本，且车机允许安装第三方应用。
2. 通过车机支持的方式打开 APK。已安装同包名、同签名版本的用户请先在设置中导出歌单，再尝试覆盖安装。卸载可能丢失本机数据。
3. 首次使用无需注册。普通播放无需开启无障碍服务。如果方向盘按键无法控制播放，可在系统无障碍设置里选择是否开启「方向盘按键控制」。该服务用来处理播放、暂停和切歌按键。

这是独立第三方项目，与比亚迪官方无关联。尚未在比亚迪实车上完整验证本次公开构建。反馈时请注明车型、DiLink 版本、屏幕方向和复现步骤，请隐去车架号、账号等个人信息。

## 数据和在线服务

搜索与播放会向第三方服务发送搜索词或曲目信息。在线内容的可用性取决于网络、所在地区和服务授权。公开版不含千千音乐和 CYAPI 通道，部分搜索结果、播放来源及歌词可能与本地开发版不同。请遵守各服务的使用条款，仅使用有权访问的内容。

歌单备份包含歌单、收藏和排序，不含音频、播放地址、队列或历史记录。清除应用数据前请保存好备份。

## 从源码构建

安装 JDK 21 和 Android SDK 34，设置 ANDROID_HOME 或在本机 local.properties 中配置 sdk.dir。在仓库根目录运行以下命令。

```sh
./gradlew :app:assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`，包名为 `com.cheji.music.dev`。正式包使用 `com.cheji.music`。自行发布需要配置自己的签名，仓库不包含签名文件和本机配置。

## 项目参考

DiLink 语音及仪表适配参考并移植自 [ddmusic](https://github.com/XuMaoyin/ddmusic)，部分在线服务的协议参考 [music-lib](https://github.com/guohuiyuan/music-lib)。第三方项目的授权以各自仓库为准。

**BYD Music Player** is an independent Android car music player for BYD DiLink and Android head units. It supports local playlists, search, synced lyrics and driving mode without an account.
