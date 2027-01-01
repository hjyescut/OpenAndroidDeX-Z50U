# Z50U OAD Presentation Guard（LSPosed / Vector 伴侣模块）

包名：`com.ccrstech.oad.guard`　版本：v1.2（versionCode 3）

## 作用

nubia Z50 Ultra（MyOS 13 / Android 13）外接 HDMI 时，抖音（`com.ss.android.ugc.aweme`）会通过
`MediaRouter` 选到外接屏并创建一个全屏的 `android.app.Presentation`
（`TYPE_PRESENTATION`，全屏触摸热区 + 获取输入焦点）作为大屏弹幕/视频层。
这个窗口在所有普通应用窗口之上，导致：

- 抖音窗口内部触摸/鼠标全部无效（滑动、点赞、评论被 Presentation 吃掉）；
- 抖音窗口以外的桌面、任务栏、其他 App 点击也全部无效；
- 只有 OAD 的 trusted overlay（标题栏/缩放边条/任务栏）还能收到输入。

本模块在 Vector/LSPosed 框架内以 `com.ss.android.ugc.aweme` 为作用域，hook
`android.app.Dialog#show`：当 `this instanceof android.app.Presentation` 时，在 `show()` 前后给它的
Window 加 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`。Presentation 仍会绘制（透明弹幕层），
但不再抢焦点或触摸，输入回到抖音正常 Activity 和 OAD 桌面。

> 不是替代 OAD，而是 OAD Z50U 外接屏体验的必需伴侣模块；OAD 本身（WindowsManager/WindowChrome）
> 无法在不 hook 目标 App 的前提下阻止它创建自己的 Presentation。

## 已安装状态（本机）

- APK：`Z50U-OAD-PresentationGuard-v1.2.apk`（release `APK\` 与 `恢复资料\05_工具与模块备份\`）
- Vector 版本：Framework 2.2 / API 102
- 模块已启用，scope：`com.ss.android.ugc.aweme`（user 0）

检查：

```sh
su -c "/data/adb/lspd/cli modules ls | grep oad.guard"
su -c "/data/adb/lspd/cli scope ls com.ccrstech.oad.guard"
```

修复前现场（dumpsys window 片段）：

```
Window{... u0 com.ss.android.ugc.aweme}: ty=PRESENTATION, frame=[0,0][2560,1440], FocusedWindow
Window{... SplashActivity}: mObscured=true
```

修复后同一场景：

```
Window{... u0 com.ss.android.ugc.aweme}: ty=PRESENTATION
  fl=NOT_FOCUSABLE NOT_TOUCHABLE ...
FocusedWindows: displayId=5, name='... SplashActivity'
```

## 安装 / 启用

1. 静默安装 APK（设备有 root + SilentInstaller）：
   ```sh
   su -c "CLASSPATH=/data/data/com.jianye.silentinstaller/files/SilentInstallRoot.jar app_process /system/bin SilentInstall /data/local/tmp/guard.apk"
   ```
   或在 Vector/LSPosed 管理器中导入安装。
2. 启用并设置 scope：
   ```sh
   su -c "/data/adb/lspd/cli modules enable com.ccrstech.oad.guard"
   su -c "/data/adb/lspd/cli scope set com.ccrstech.oad.guard com.ss.android.ugc.aweme/0"
   ```
3. 重启抖音（`am force-stop com.ss.android.ugc.aweme` 后重新从 OAD 抽屉打开）。
4. 验证：`dumpsys window windows | grep -A4 "ty=PRESENTATION"` 应看到 `fl=NOT_FOCUSABLE NOT_TOUCHABLE`；
   `dumpsys input` 的 `FocusedWindows` 应指向抖音 Activity 而不是无类名的 `com.ss.android.ugc.aweme` 窗口。
   logcat 中应有 `OADGuard: hook installed via module:com.ss.android.ugc.aweme`。

## 卸载 / 回滚

```sh
su -c "/data/adb/lspd/cli modules disable com.ccrstech.oad.guard"
# 或卸载包：
su -c "pm uninstall com.ccrstech.oad.guard"
```

## 构建（可复现）

源码：`src/`、`stub/`（libxposed API 102 的编译桩，不打包进 APK）、`AndroidManifest.xml`、
签名 keystore：`oadguard.jks`（alias/pass/keypass 均为 `oadguard`）。

```powershell
# JDK17 + Android SDK platform 36 / build-tools 36.0.0
javac --release 11 -d stub_classes stub\io\github\libxposed\api\*.java
javac --release 11 -cp "stub_classes;android.jar" -d mod_classes src\com\ccrstech\oad\guard\GuardModule.java
jar cf mod.jar -C mod_classes .
d8.bat --min-api 26 --lib android.jar --output dex mod.jar
aapt2.exe link -o base.apk -I android.jar --manifest AndroidManifest.xml
# 将 classes.dex 与 META-INF/xposed/{java_init.list,module.prop,scope.list} 打入 APK
# resources.arsc（若有）必须 ZIP_STORED 并 zipalign 4，再 apksigner 签名
```

`META-INF/xposed/java_init.list`：`com.ccrstech.oad.guard.GuardModule`
`META-INF/xposed/module.prop`：`minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`
`META-INF/xposed/scope.list`：`com.ss.android.ugc.aweme`

## 已验证（2026-12-31，Z50U / MyOS 13 / HDMI 2560×1440）

- 抖音冷启动后 Presentation 出现，但 `fl=NOT_FOCUSABLE NOT_TOUCHABLE`，焦点落在抖音 SplashActivity/Activity；
- 抖音窗口内：上滑切换视频、点赞（红心亮起且计数变化）、点开评论面板均成功；
- 抖音窗口外：桌面点击红果图标成功启动红果、任务栏切换抖音/红果成功；
- 红果无 Presentation，窗口移动/缩放/最小化/任务栏恢复回归通过；
- 仅对 `com.ss.android.ugc.aweme` 生效；其他 App 无影响。

---

## v1.8（versionCode 11，2027-01-01）——抖音自由窗口下恢复「全屏观看」

**背景**：v20.19 已定位：外接屏桌面模式把每个任务放进 freeform 根任务，抖音在
`Activity.isInMultiWindowMode()==true` 时把「全屏观看」容器（`app:id/r-g` / `o4c`）设为 INVISIBLE。
**v1.8 做法**：只对抖音进程（`processName.contains("aweme")`）hook
`android.app.Activity#isInMultiWindowMode()`，日志打印前 10 次调用（原值/Activity 类名）后返回
`false`。实测：
- 抖音在普通自由窗口（“最大化”/OAD 全屏）里「全屏观看」出现，点它进入 LandscapeFeedActivity；
- 手机屏 display 0 全屏时原值本来就是 false，行为不变；
- 其它 24 个 scope 包不装该 hook（按进程名门控），Presentation 限权与 caption 隐藏 hook 不变。

回滚：重装 `Z50U-OAD-PresentationGuard-v1.7.apk`（v1.5 行为，versionCode 10）即可。
