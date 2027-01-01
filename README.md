# OpenAndroidDeX Z50U fork — nubia Z50 Ultra 外接显示器桌面（TV 模式 + 手机镜像）

> 本仓库是 [OpenAndroidDeX](https://github.com/dotnetdreamer/open-android-dex)（上游基线 `90707bc`，v0.3.41）的 **Z50U fork**，针对 **nubia Z50 Ultra（NX712J）/ MyOS 13（Android 13）** 定制，提供独立于电脑的外接 HDMI/DP 显示器桌面，以及大量窗口管理、投屏、视频播放与手机端交互优化。
> 许可证：**GNU GPL-3.0-or-later**（上游 `LICENSE` / `COPYRIGHT` 原样保留；修改与版权声明见 `Z50U-FORK-NOTICE.md`）。
> 本 README 只描述本 fork 的当前特性、安装条件与使用方法；上游通用功能说明见上游仓库。

---

## 1. 这个 fork 能做什么（主要特性）

### 1.1 外接显示器桌面（TV 模式）
- 外接 HDMI/DP 显示器插入后，自动在 display id > 0 启动 OpenAndroidDeX 桌面（自由窗口桌面 + 任务栏 + 应用抽屉）。
- `wmd` 守护进程以 **uid 2000 (shell)** 运行（`127.0.0.1:7191` 控制端口）：管理窗口标题栏、拖拽/缩放/吸附、任务栏窗口、全屏、显示参数、输入等（WindowChrome）。
- 支持 TV 模式（外接屏桌面）与镜像模式（手机画面镜像到外接屏）切换；镜像模式下外接触摸反向注入手机、画面等比居中；**v20.25 镜像增强**：手机面板熄灭（`SCREEN 0` 仅熄内置屏）时外接镜像继续显示；**物理旋转** 0°/90°/180°/270° 同样作用于镜像画面（旋转时按新逻辑尺寸重建镜像层并整幅铺满，可按手机重力自动旋转 `ROTAUTO` / 旋转锁定 `ROTLOCK`，手动点角度会退出自动跟随）；**手机画面分辨率/DPI 自适应**（`PHONESIZE WxH` / `PHONEDPI N` / `PHONERESET`，临时设置 display 0 逻辑尺寸与密度，退出镜像/点亮手机面板/拔线/wmd 重启自动还原）；镜像模式的外接投屏条由 launcher 渲染成位图、wmd 用 SurfaceFlinger root layer 叠加在镜像层之上（`MIRRORBAR`，触摸由 MirrorInputActivity/无障碍浮层双向兜底命中）。
- 外接显示参数：逻辑分辨率/DPI 可调并持久化（`/data/local/tmp/oad_tvdpi`，跨热插拔/重启恢复）、整屏旋转 `TVROT 0|90|180|270|free`、视频去黑边（SurfaceFlinger projection crop，行/列统计检测真实视频区域，镜像模式也适用，非 16:9 不拉伸）。
- **v20.26 旋转后真实触屏修复**：Android 13 外接 HDMI 在 `wm user-rotation` 后 `DisplayViewport` 的 physicalFrame 仍是 orientation 0 居中的信箱矩形，InputReader 会丢弃框外触摸并按未旋转坐标投递（旋转后点击无反应/错位）；新增 root 辅助 `oad-touch`（旋转≠0 时抓取外部直连触摸屏，向 wmd 发多指槽位快照 `XTS`）与 `TouchRouter` 按当前角度把原生面板坐标映射成逻辑显示坐标后用 `INJECT_EVENTS` 注入外接屏（0° 自动退出并释放抓取，恢复 ROM 原生触摸输入），镜像/桌面窗口/标题栏/状态栏/任务栏触摸均适用；镜像模式关闭了会在旋转后吞事件的旧无障碍浮层，改由 `MirrorInputActivity` 统一路由，并在其缺失时由 wmd 自动重拉。
- 外接桌面任务栏：左右/顶部/底部停靠（可拖动/手势拖动，v20.25 修复竖排任务栏缺收起按钮、补顶部/底部抓手并支持无滚动内容时从任务栏主体拖到任意边）；开/关应用图标、托盘（电池、声音、布局、快捷设置、关机/退出、时钟日历、通知铃铛、性能监视条、**投屏中心入口**）；高 DPI（如 480dpi=720dp）自动切紧凑行布局避免图标重叠；**抽屉收起**：`‹`/`›` 按钮把任务栏滑出停靠边，对应边浮半透明 OAD 蓝胶囊（底/顶→左下/左上，左/右→对应边居中；窗口之上），点它恢复任务栏，收起时应用工作区=整屏并自动 reflow。

### 1.2 窗口与标题栏
- freeform 窗口：拖动/双向缩放、边缘/角吸附与对齐辅助线（10dp 阈值）、双击标题栏最大化、恢复、置顶（pin）、关闭其它应用、按应用记忆窗口位置、分辨率变化时按比例恢复窗口 bounds。
- 标题栏 5 按钮：最小化 / 最大化-还原 / 全屏（抖音「全屏观看」风格旋转屏图标）/ **竖屏全屏**（竖屏手机+播放图标，直接进入手机比例全屏布局）/ 关闭；支持顶部（键鼠，可调高度 28–64dp）与底部（触控，≥56dp）模式切换。
- 全屏退出：顶部居中半透明圆角胶囊（抖音「全屏观看」风格，按下高亮）点击退出；物理键盘 ESC 退出（root 辅助 `oad-kbd` 读 evdev，不抢键盘）；底部标题栏模式含顶部边缘缩放抓手。
- 任务栏 App 菜单（长按/右键）：最大化/还原、手机比例小窗、等比放大、横屏适配（最大化）、全屏、恢复默认窗口、关闭应用、应用信息、窗口置顶/取消、关闭其它应用、横屏小窗(19.5:9)、**竖屏全屏（全屏观看）**、外接屏旋转 0°/90°/180°/270°。

### 1.3 手机端与双端「投屏中心」
- **手机贴边投屏条（抽屉）**：贴边 7×52dp 半透明 OAD 蓝窄条，**3 秒无操作自动收拢**；点一下拉出 26×92dp 圆角蓝 tab，显示 `▶ 投 屏` / `◀ 投 屏`（箭头方向随停靠边，白字）；再点打开「投屏中心」面板；可沿左右边缘拖动/吸附/记忆位置；黑幕遮罩唤醒后不再出现放大蓝块。
- **投屏中心**（手机端点贴边条 tab 打开；外接桌面任务栏托盘「投屏」按钮打开同一套功能浮窗）：
  - 状态行（TV/镜像 · 分辨率 · DPI · 去黑边）
  - 模式：TV 模式（桌面）/ 镜像模式（手机画面）
  - 外接显示：分辨率预设（16:9/16:10/3:2/4:3 等）与 DPI（160/200/213/240/280/320/400/480）
  - 外接屏旋转：0°/90°/180°/270°（物理旋转，TV/镜像均生效），外加镜像模式「跟随手机重力：开/关」「旋转锁定：开/关」
  - 镜像画面（手机分辨率/DPI 自适应）：跟随手机（还原）、适配横屏（面板物理尺寸 + 旋转 0°）、适配竖屏（旋转后尺寸 + 物理旋转 90°）、分辨率预设（1920×1080/1080×1920/2560×1440/1440×2560/1280×720/720×1280 等）、自动 DPI 与 DPI 160/213/240/320/480
  - **声音输出**（v20.26）：自动（系统默认）/ 手机扬声器 / 外接屏·HDMI / 当前已连接的 USB、蓝牙、有线耳机/音频设备（蓝牙/耳机需先在系统蓝牙中连接；手机侧投屏中心、外接镜像「镜像投屏中心」面板、外接桌面任务栏「投屏」中心三处均有入口；wmd `AUDIOOUT` 强制路由 + `AUDIOROUTE` 媒体策略固定，本次选择持久化显示）
  - 视频去黑边开关（智能识别视频区域）
  - 手机屏幕防烧屏：黑幕（仅 TV 模式，轻触唤醒）、熄灭/点亮手机面板（仅内置屏，TV/镜像均可，镜像熄灭后外接继续显示）、闲置自动黑幕 关/1/3/5 分钟
  - 键鼠焦点：手机屏幕 / 外接显示器（物理鼠标与键盘跟随；手机屏模式由 `oad-mouse` 捕获并显示虚拟指针）
  - App 切换：读取手机前台 App → **投到外接屏**（窗口 / 最大化 / 全屏 / **竖屏全屏**）；把外接屏当前 App 切回手机屏
- 手机端手柄样式对齐系统「灵犀边栏」的贴边胶囊形态（按颜色 OAD 蓝区分，默认右缘 56% 高度避开系统把手）。
- **外接镜像投屏条**：镜像模式下外接屏另有可点击的 OAD 蓝「▶ 投 屏」贴边 tab 与「镜像投屏中心」面板（镜像层之上显示；点 tab 展开/收起，面板含手机面板开关、切回 TV 桌面、物理旋转、跟随重力/旋转锁定、手机画面分辨率/DPI 自适应）。

### 1.4 抖音「全屏观看」问题（两套解法并存）
- **OAD 原生方案 `WINDOWMODE 6` 竖屏全屏**：把当前任务通过 `WindowContainerTransaction.setWindowingMode(1)` 变成**真正的系统全屏根任务**（WMS 将竖屏锁定 App 信箱居中为手机比例窗口）；抖音在此状态 `isInMultiWindowMode=false`，显示「全屏观看」，点它进入 `LandscapeFeedActivity` 横屏全屏视频。入口：投屏中心 → 竖屏全屏、标题栏第 4 个按钮、任务栏窗口菜单；顶部胶囊/ESC 还原自由窗口；抖音内部切 Activity 掉回 freeform 时粘性重挂；后台自动还原。
- **guard 伴侣模块 v1.8（LSPosed/Vector）**：仅对抖音进程 hook `android.app.Activity#isInMultiWindowMode()` 返回 `false` → 在**普通自由窗口/最大化**下抖音也显示「全屏观看」并可点开全屏视频（代码层验证：该 API 是抖音隐藏该入口的判断点）。仅 aweme 进程生效，其他作用域包不装该 hook；回滚可重装 v1.7 APK。

### 1.5 伴侣模块 `oad-guard`（LSPosed / Vector，可选但推荐）
- `Dialog.show`：抖音等 App 创建的 `Presentation` 外屏悬浮层加 `FLAG_NOT_FOCUSABLE|FLAG_NOT_TOUCHABLE`，不抢输入（直播「大屏扩展」画面仍显示）。
- 隐藏 MyOS 原生 `DecorCaptionView` 标题栏（`android:id/caption`），避免与 OAD 标题栏重复的小图标、归还高度。
- v1.8：抖音进程 `isInMultiWindowMode()` 钩子（见 1.4）。
- 作用域 25 个第三方包（清单见 `z50u/oad-guard/scope.list`；至少需要抖音 `com.ss.android.ugc.aweme`）。

### 1.6 其它
- 任务栏时钟点击弹出**中文农历日历**：格内公历日 + 农历日（初一显示月名/闰月），标题干支年与生肖（基于系统 ICU `ChineseCalendar`，无三方库）。
- 通知点击在外接桌面弹出 App（含广播/服务 trampoline 通知的任务回收）；手机防烧屏黑幕/面板熄屏；oad-kbd 键盘 ESC；性能条一键加速；应用抽屉/开始菜单等保留上游功能。

---

## 2. 运行条件（重要）

### 2.1 完整功能（推荐/默认）
| 条件 | 必需性 | 说明 |
|---|---|---|
| **nubia Z50 Ultra NX712J，MyOS 13 / Android 13** | 完整功能必需 | 本 fork 的 WindowChrome/投屏条/桌面模式适配针对 MyOS 13；其它机型不保证，详见 §2.3 |
| **Bootloader 解锁 + Magisk（root）** | **必需** | wmd 以 uid 2000(shell) 运行、模块自启、设置 `force_desktop_mode_on_external_displays=1` / `hidden_api_policy=1`、授权 overlay/WRITE_SECURE_SETTINGS/无障碍/通知监听、root 辅助 `oad-mouse`/`oad-kbd`、`/data/adb` 模块等；**不 root 无法实现完整功能**（见 §6） |
| **Zygisk + LSPosed/Vector（安装 guard 模块）** | 推荐（Presentation 限权/隐藏重复标题/Douyin 深层修复必需） | 不装 guard 也能用 OAD 原生功能（含 WINDOWMODE 6 竖屏全屏）；装后体验更完整 |
| **外接 HDMI / DP / USB-C 显示器** | 外接桌面必需 | 手机屏单独也能运行 launcher/手机端投屏条，但外接桌面需要 display id>0 |
| 无线/有线 ADB（可选） | 可选 | 调试命令、恢复；模块自身可在手机上自启动 |
| root 辅助 `oad-touch`（v20.26，模块自动部署） | 外接屏旋转后触摸必需 | 仅在 `TVROT`/重力旋转非 0 时抓取外部直连触摸屏并重映射注入，0° 自动退出 |

**模块自动做的系统设置**（`z50u_openandroiddex/bin/oadctl.sh`）：
- `settings put global hidden_api_policy 1`（freeform 启动反射需要）
- `settings put global force_desktop_mode_on_external_displays 1`（MyOS 外接屏桌面模式；打开后外接屏任务为 freeform）
- 授予 `SYSTEM_ALERT_WINDOW` / `WRITE_SECURE_SETTINGS` / 通知监听 / Doze 白名单 / 无障碍 `CaptionService` 等。
- 卸载模块不会自动还原上述全局 settings；如需还原：
  `settings put global hidden_api_policy 0`（或删除）、`settings put global force_desktop_mode_on_external_displays 0`、移除无障碍服务、撤销 appops。

### 2.2 安装步骤（从 GitHub Releases）
1. 安装 fork launcher APK（正常安装，或 adb/silent install）：`OpenAndroidDeX-Z50U-debug-v20.26.apk`。
2. **Magisk 刷入模块**：下载 `z50u_openandroiddex_v3.11.zip` → Magisk → 模块 → 从本地安装 → 重启。
   - 模块内含：`openandroiddex-wmd.dex`（wmd v20.26）、`bin/oad-mouse`、`bin/oad-kbd`、`bin/oad-touch`、`bin/oadctl.sh`、`service.sh`/`action.sh`/`uninstall.sh`、`module.prop`。
   - 重启后 `service.sh` 等待开机完成 → 授权设置 → 以 uid 2000 启动 wmd → 每 2s 监听外部显示并拉起桌面。
3. **安装 guard（可选但推荐）**：安装 `Z50U-OAD-PresentationGuard-v1.8.apk`，在 LSPosed/Vector 中启用 `OAD Presentation Guard` 模块并勾选作用域（清单 `z50u/oad-guard/scope.list`，25 个包；至少勾选抖音）。
   - 命令行设置作用域：`su -c "/data/adb/lspd/cli scope set com.ccrstech.oad.guard <pkg>/0 ..."`；或 LSPosed 管理器勾选。
   - **升级/安装 guard 后需 force-stop 目标 App 再冷启动**，hook 才注入新进程。
4. 插 HDMI/DP → 外接屏应出现 OAD 任务栏/桌面；或在 Magisk 模块页点击 **Action** 按钮手动拉起。
5. 验证（ADB，可选）：
   ```sh
   echo CASTSTATE | toybox nc -w 3 127.0.0.1 7191      # 期望 OK mode=tv fit=1 ext=... dstate=ready
   sh /data/adb/modules/z50u_openandroiddex/bin/oadctl.sh status
   ```

**常用命令**（root）：
```sh
sh /data/adb/modules/z50u_openandroiddex/bin/oadctl.sh status|action|start-wmd|stop-wmd|setup
# wmd 控制端口（TCP 127.0.0.1:7191，换行分隔）
echo LIST 3 | toybox nc -w 3 127.0.0.1 7191        # 列出外接屏任务
echo WINDOWMODE <task> <0..6> | ...                 # 窗口模式（0重置 1手机比例 2等比放大 3最大化 4全屏 5横屏小窗 6竖屏全屏）
echo TVDPI 213 | ...   echo TVSIZE 2160 1440 | ...   echo TVFIT 1 | ...   echo TVROT 0|90|180|270|free | ...
echo CASTMODE tv|mirror | ...   echo PULLAPP | ...
```
日志：`/data/adb/z50u_openandroiddex/service.log`、`oad.log`；运行目录 `/data/local/tmp/z50u_openandroiddex/`（`wmd.log`、`oad-kbd.log`、`oad-mouse.log`）。

### 2.3 其它设备能否复用？
- **不建议直接刷到非 Z50U/MyOS13 手机**：`z50u_openandroiddex` 模块 `service.sh` 只对 `ro.build.display.id` 包含 `MyOS` 的设备启动（其它设备无害跳过）；本 fork 的 WindowChrome/投屏条/桌面模式针对 MyOS 13 的二级屏桌面行为适配（`Z50UCompat`、`force_desktop_mode_on_external_displays` 等）。非 MyOS 设备请使用上游 [dotnetdreamer/open-android-dex](https://github.com/dotnetdreamer/open-android-dex)。
- 同为 MyOS 的努比亚其它机型可尝试：需要 Magisk root、外接显示器、Android 13；效果需自行验证（本 fork 只在 NX712J 实测）。Guard 模块按包名/进程名门控，其它机型抖音包名同为 `com.ss.android.ugc.aweme` 时可用。
- 源码可复用：`openandroiddex-wmd`、`openandroiddex-launcher`、`z50u/magisk` 脚本均为 GPL-3.0-or-later；移植到别的设备/ROM 主要改 `Z50UCompat`、`oadctl.sh` 的适配部分。

---

## 3. 下载产物与校验（v20.26，2027-01-02）

GitHub **Releases → v20.26** 提供以下可安装产物（本仓库源码对应提交为 v20.26 提交；GitHub main 为导出提交）：

| 文件 | 大小 (bytes) | SHA-256 | 说明 |
|---|---:|---|---|
| `OpenAndroidDeX-Z50U-debug-v20.26.apk` | 72005845 | `1241b8a2d1b89b2654ee65a1c58116823ffea285b44afdd08e218a5ce76f9ae8` | launcher `0.3.41-z50u.46` / versionCode 382 |
| `z50u_openandroiddex_v3.11.zip` | 371094 | `14905cb27c9fd3646ad8551b0d6c7b253a5685d94e9a6099471d3146dd001c9b` | Magisk 模块 v3.11 / versionCode 32，含 wmd v20.26 dex 639016 B / `060b7dc7564dcfd9ab1ee91c9401472dbd248ee96a190829453f4d0dd79a826a` 与 `bin/oad-touch` 10232 B / `fb1338e1f2feb0fb9b232ee268214467fea5b06a31a5c904d1f52b33776da721` |
| `Z50U-OAD-PresentationGuard-v1.8.apk` | 12912 | `6912589E29FC98D31C76DF6E677DA2C1D8F70E2801C51010D5C2DE2559274126` | LSPosed/Vector 伴侣模块 v1.8 / versionCode 11（Presentation 限权 + caption 隐藏 + 抖音 isInMultiWindowMode 钩子）；本版未改；回滚用 v1.7 APK |
| `OpenAndroidDeX-Z50U-source-v20.26.zip` | 见 Release 资产 | 见 Release 说明 | GPL 对应完整源码归档（生成自最终 v20.26 提交） |

> 校验：`certutil -hashfile <file> SHA256` / `sha256sum <file>` 对比 Release v20.26 说明与上表。
> 本地/其它版本（v20.15–v20.26 历史 APK/模块/源码归档）在项目 release 目录保留回滚。

**仓库内目录**：
- `openandroiddex-launcher/`：手机端/桌面壳 launcher（Android 工程，Gradle）。
- `openandroiddex-wmd/`：wmd 守护进程源码（`DisplayMirror`/`WindowChrome`/`WmDaemon` 等）。
- `z50u/magisk/z50u_openandroiddex/`：Magisk 模块目录（含 `openandroiddex-wmd.dex`、`bin/oadctl.sh`、`oad-mouse`、`oad-kbd`、`oad-touch`）+ 打包好的 `z50u_openandroiddex_v3.*.zip`。
- `z50u/oad-guard/`：guard 模块源码、manifest、`scope.list`（25 包）、公开测试 keystore `oadguard.jks`（口令 `oadguard`）。
- `z50u/keyboard/`、`z50u/mouse/`、`z50u/touch/`：`oad-kbd`、`oad-mouse`、`oad-touch` 的 C 源码与二进制。
- 上游其它目录（linux/docker/tray/...）保留自上游。

---

## 4. 从源码构建（简要）

工具链（实测于 Windows）：JDK 17、Android SDK platform 36 + build-tools 36.0.0、Gradle 8.14.3；可选 Android NDK r26d（重编 native helper）。

- **wmd dex**：
  ```sh
  javac --release 17 -encoding UTF-8 -cp android.jar -d classes @sources.txt   # openandroiddex-wmd/src/**/*.java + launcher 的 LinuxStreamEncoder.java、DexLog.java
  jar cf wmd.jar -C classes . && d8 --min-api 26 --lib android.jar --output dex wmd.jar
  # dex/classes.dex -> openandroiddex-wmd.dex
  ```
- **launcher APK**：`cd openandroiddex-launcher && gradle :app:assembleDebug`（`app/build.gradle` 的 `versionCode/versionName`）。
- **guard APK**：`javac --release 11` 编译 `GuardModule.java`（需 libxposed API stub 与 android.jar）→ `d8` → `aapt2 link` 打包 `AndroidManifest.xml` → 加入 `META-INF/xposed/{java_init.list,module.prop,scope.list}` → `zipalign` + `apksigner sign --ks z50u/oad-guard/oadguard.jks`。详见 `z50u/oad-guard/README.md`。
- **native helper**：`z50u/keyboard/oad-kbd.c`、`z50u/mouse/oad-mouse.c`（NDK clang aarch64-linux-android26）；仓库内已带编译好的二进制。
- **模块 zip**：把 `z50u/magisk/z50u_openandroiddex/` 下 `COPYRIGHT LICENSE README.md action.sh module.prop openandroiddex-wmd.dex service.sh uninstall.sh bin/oad-kbd bin/oad-mouse bin/oadctl.sh` 以 zip 根目录打包。

部署调试：`adb push` 到 `/data/local/tmp`，用 `su -c cp` 写入 `/data/local/tmp/z50u_openandroiddex/` 与 `/data/adb/modules/z50u_openandroiddex/`，`oadctl.sh stop-wmd/start-wmd`。

---

## 5. 已知边界与回滚

- 本 fork 仅在 Z50U MyOS 13.0.17MR6（Android 13）+ Magisk 31.1 + 2160×1440@213/480dpi 外接屏实测。
- 竖屏全屏窗口尺寸由 WMS 信箱规则决定（约 213dpi 下 886×1025dp），非可拖动窗口；粘性重挂有 400 次上限。
- guard v1.8 的 `isInMultiWindowMode` 钩子仅抖音进程生效；若发现抖音异常可重装 `Z50U-OAD-PresentationGuard-v1.7.apk`（v1.5 行为/versionCode 10）回滚。
- 视频去黑边是画面统计启发式，极暗/带渐变的视频边界可能有十几像素偏移；非 16:9 不拉伸。
- 镜像模式的手机画面分辨率/DPI 自适应通过临时 `wm size/density -d 0` 修改 display 0 逻辑配置（不改物理面板参数），退出镜像、点亮手机面板、拔掉外接屏或 wmd 重启会自动还原；在横屏大尺寸 override 下 MyOS 自带手机桌面可能仍按近方形旧布局显示（第三方 App 正常满屏），属于 MiFavor 桌面自身适配行为。
- 跟随手机重力由 wmd 直接读取加速度计（与 AOSP OrientationEventListener 同一四分位算法）切换外接旋转；手机平放时 Z 轴主导会保持上一次角度。手机面板熄灭后的触摸由外接屏镜像触摸反向注入手机。
- 外接屏旋转 0° 时由系统原生触摸栈处理，旋转 90/180/270° 时由 `oad-touch` 接管外部直连触摸屏（0° 自动释放）；非直连触控/鼠标不受影响；蓝牙音频设备需系统已连接后才会出现在投屏中心的声音输出列表。
- 卸载：Magisk 中移除 `z50u_openandroiddex` 模块并重启（`uninstall.sh` 会清理 `/data/adb/z50u_openandroiddex` 与 `/data/local/tmp/z50u_openandroiddex` 并杀 wmd）→ 卸载 guard APK → 卸载 launcher APK → 按 §2.1 还原 settings。

---

## 6. 不 root 能实现这些优化吗？

**结论：不能全部实现。** 本 fork 相对上游的关键优化依赖 shell(uid 2000) 与 hook 能力：

| 能力 | 是否必须 root | 说明 |
|---|---|---|
| launcher 纯应用层 UI（农历日历、任务栏布局/抽屉、投屏中心界面、部分快捷开关） | 否 | 普通安装 APK 即可运行（上游 standalone 也如此） |
| wmd 守护进程（标题栏/拖拽缩放/窗口 bounds/全屏/竖屏全屏/投屏条/TV 与镜像/分辨率 DPI 旋转/去黑边投影/键鼠注入/防烧屏 SCREEN 0/外接桌面自动拉起） | **是（或每次手动 adb）** | wmd 必须以 uid 2000 运行并通过 binder 调 WindowManager/ActivityTaskManager/SurfaceFlinger；本仓库靠 Magisk 模块开机自启 + `su 2000` 执行。**不 root 时**可用电脑 `adb shell`（或无线调试 shell）手动 `CLASSPATH=... app_process ... WmDaemon` 并 `adb shell settings put ...`/`pm grant`/`appops` 手动授权——但每次重启要手动重来、无后台常驻/自动拉起，且模块里的 root 专属步骤（`su 2000`、写 `/data/adb`）不能直接跑 |
| guard 模块（Presentation 限权、隐藏原生重复标题、v1.8 抖音 isInMultiWindowMode 钩子） | **是** | LSPosed/Vector 需要 Zygisk+root；不 root 无法 hook 目标 App。因此抖音「自由窗口直接显示全屏观看」的深层修复、直播 Presentation 限权、标题栏去重做不到（可用 OAD 原生 `WINDOWMODE 6 竖屏全屏` 作为替代，但仍依赖 wmd） |
| 自动开机启动、隐藏 API/桌面模式系统设置自动授予 | **是** | Magisk `service.sh` 自动完成；不 root 需手动 adb 设置，重启可能重置 |

所以：
- **完整一键安装体验（推荐）**：Magisk root + 模块 zip（+ 可选 LSPosed guard）。
- **完全不 root**：只能用上游 OpenAndroidDeX 的通用 standalone/PC 模式 + 本 fork launcher 的部分 UI；本 fork 的 Z50U 专属桌面/投屏/防烧屏/竖屏全屏优化无法自动生效。若愿意用电脑 ADB 临时启动 wmd 并手动授权，可体验大部分 OAD 原生功能（不含 guard hooks、不能开机自启）。

---

## 7. 致谢与许可

- 上游：[dotnetdreamer/open-android-dex](https://github.com/dotnetdreamer/open-android-dex)（`90707bc` / v0.3.41）；`LICENSE`、`COPYRIGHT` 原样保留。
- 本 fork 修改清单：`Z50U-FORK-NOTICE.md`；guard 说明：`z50u/oad-guard/README.md`；模块细节：`z50u/magisk/z50u_openandroiddex/README.md`。
- 许可是 **GNU GPL-3.0-or-later**；分发二进制时请同时提供对应源码（见 Releases 源码归档）与 `LICENSE`/`COPYRIGHT`/`Z50U-FORK-NOTICE.md`。
