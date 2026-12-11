# 多鸟

![多鸟应用图标](app/src/main/res/mipmap-xhdpi/ic_launcher.png)

多鸟是一个 Android 多视频播放器，可在同一画布上同时播放最多四路本地或网络视频。底部可切换「浏览」「播放」和「设置」。

## 添加视频

1. **本地文件** · 在「播放」页点「添加」→「本地视频」，可一次选择多个文件。
2. **网页视频** · 在「浏览」页打开网页，点右侧悬浮气泡识别视频，选中后点「保留」或「保留并播放」。暂时没有识别到视频时，可先在网页里开始播放，再点「重新识别」。
3. **链接与分享** · 在「播放」页选择「粘贴视频链接」，可逐行粘贴 MP4、HLS（`.m3u8`）、DASH（`.mpd`）或网页链接。也可以从系统分享菜单选择「加入多鸟」。

画布满四路后，新视频会进入播放列表。在列表中可以排序、移除视频，也可以选一条替换画布上的窗格。

## 播放与显示

- **自由画布** · 拖动窗格调整位置，拖右下角按视频比例缩放。可开启边缘吸附，或用「重新排列」整理画布。
- **独立控制** · 每路可单独播放、暂停、拖动进度和调节音量。多路可以同时出声，取消静音会恢复该路先前的音量。也可以一键播放、暂停或静音全部视频。
- **界面设置** · 可隐藏播放控件、视频名称和底部导航栏。隐藏播放控件后，轻点画面可临时叫出当前窗格的控件。
- **浏览器设置** · 支持多标签页、快捷书签和可搜索的浏览记录，可切换默认搜索引擎。

## 更新记录

- **2026-12-11** · 新增网页视频识别、系统分享入队和内置浏览器。独立设置页集中管理浏览记录、书签与播放显示选项，并更新了「多鸟」图标。[查看这批更新](https://github.com/my-sum/android-multi-video-player/compare/678e0e7...26676e9)
- **2026-12-10** · 加入可拖动和等比例缩放的自由画布，补充边缘吸附、重新排列和全部静音等快捷操作。[查看这批更新](https://github.com/my-sum/android-multi-video-player/compare/9764313...678e0e7)
- **2026-12-10** · 发布首版，支持四路本地视频同屏播放、独立音量及播放控件隐藏。[查看首版](https://github.com/my-sum/android-multi-video-player/commit/9764313)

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
