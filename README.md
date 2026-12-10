# 多视频播放器

一个 Android 本地视频播放器，可以在同一屏幕上播放最多四个视频。

- 一次选择多个本地视频，每路可单独播放、暂停和拖动进度，也可一起播放或暂停。
- 每路都能同时出声，音量和静音独立调节。取消静音时恢复之前的音量。
- 顶部「显示」菜单可分别隐藏播放控件和视频名称。轻点视频可临时叫出该格的控件。

## 构建

使用 JDK 17、Android SDK 36 和 Android Build Tools 36.0.0。可以用 Android Studio 打开项目，也可以在已配置 Android SDK 的终端运行 Gradle Wrapper。

Windows

```powershell
.\gradlew.bat :app:assembleDebug
```

macOS 或 Linux

```sh
./gradlew :app:assembleDebug
```

调试 APK 生成在 `app/build/outputs/apk/debug/app-debug.apk`，可安装在 Android 16 及以上设备。
