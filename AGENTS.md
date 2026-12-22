# 协作约定（AutoClicker）

Android 自动点击/录制工具，Kotlin + ViewBinding，无障碍服务 `dispatchGesture` 执行点击，不需要 Root。
本文件用于让新会话快速进入状态，避免重复背景说明。改代码前先读这一份即可。

## 目录与关键文件

- `app/src/main/java/com/example/autoclicker/MainActivity.kt`：连点器主界面、更新弹窗与权限门控
- `.../OverlayController.kt`：连点器悬浮工具条（单实例、播放/停止按钮、步骤标记）
- `.../RecorderActivity.kt`：录制器列表页（脚本行入口、定时设置）
- `.../ScriptOverlayController.kt`：录制器脚本浮窗组（单个 Window 承载全部脚本行）
- `.../AutoClickAccessibilityService.kt`：后台任务、脚本执行、`activeScriptId`
- `.../RecorderController.kt`：录制窗与回放
- `.../AlarmReceiver.kt` / `AlarmScheduler.kt`：定时触发
- `.../AppUpdater.kt`：更新检查、下载、缓存安装
- `app/src/main/res/layout/`：界面；`res/drawable/`：图标与背景
- `app/build.gradle.kts`：版本号（`versionCode` / `versionName`）唯一来源

## 交互基线（不要退回旧行为）

- **权限门控**：缺少无障碍或悬浮窗权限时显示无权限欢迎页，不显示主操作按钮；主界面与录制器一致。
- **连点器浮窗**：全局只允许一个工具条；主界面启动按钮在打开浮窗后变为「关闭」；× 直接停止任务并移除浮窗；播放/停止图标随状态切换。
- **录制器浮窗**（1.9.8+）：列表每行播放按钮**只显示该脚本的浮窗行**，不启动任务，图标不随运行变化；所有脚本行在**同一个系统窗口**里，整组可拖动；× 只关闭当前行（运行中则同时停止），刷新不得把已关闭的行加回来；播放/停止只在浮窗行内操作；同一时间仅一个脚本运行。
- **单一入口**：定时触发、录制窗播放、列表入口都必须先经过 `ScriptOverlayController` 显示浮窗行，再由浮窗控制启停；不允许直接 `service.startScript()` 绕过浮窗。
- **更新**：只对比仓库最新 Release，直接跳过中间版本；发现新版先弹确认框（版本 + 说明），用户点「确认更新」才下载；同版本缓存包直接安装不重复下载。
- **失败处理**：没有浮窗权限或浮窗显示失败时，通知提示且不执行任务，禁止创建无停止入口的任务。

## 编码约定

- 浮窗按钮用标准 `ImageButton` / `Button`，**不要自绘 View 做点击判定**（曾导致真机无响应）。
- 浮窗是否创建成功，以 `WindowManager.addView` 是否抛异常为准，不要依赖 `isAttachedToWindow` 等延迟状态。
- 浮窗相关异常不得静默吞掉，至少写一条日志并给出可读提示。
- 单例控制器持有窗口引用时，移除/重建要走同一方法，避免残留引用（如 `removeRow` / `hideAll`）。
- 已确认无调用方的兼容别名、资源和回调及时删除，不留死代码。
- 源码、界面文案、Release notes 禁止出现第三方竞品名称或品牌素材。

## 发布规则

1. 修改 `app/build.gradle.kts`：`versionCode + 1`，`versionName` 顺延（如 1.9.9 → 1.10.0 或 1.9.10）。
2. 同步 `README.md` 顶部「功能（x.y.z 版）」段落。
3. 本地编译通过后提交并推送 `main`（推 `main` 自动触发 Actions 固定签名构建）。
4. 等 Actions 成功后下载产物，用 `apksigner verify --print-certs` 核对签名，
   SHA-256 应为 `92:07:CD:2A:E8:E9:AA:8E:A0:EA:BD:2D:87:CA:B4:8F:01:9F:C7:F5:0A:2E:C0:B7:CC:B3:59:EE:31:00:81:84`。
5. 创建 latest 正式 Release（tag `vX.Y.Z`），上传 APK 与 ZIP 到 `/workspace`。
6. 本地凭据位于 `secrets/github-pat` 与 `secrets/askpass.sh`，只使用不打印；不要提交进仓库。

## 常用命令（临时环境）

```bash
# 本地编译（只看结果与错误）
ANDROID_HOME=<sdk> GRADLE_USER_HOME=<gradle-home> bash gradlew -p <repo> assembleDebug

# 签名与版本核验
<sdk>/build-tools/34.0.0/apksigner verify --print-certs app-debug.apk
<sdk>/build-tools/34.0.0/aapt dump badging app-debug.apk | head -2
```

## 省 Token 工作流

- 读文件先 `grep` 定位，再只读相关片段；不整文件复述。
- 对比用 `git diff --stat` 或 `git diff -- <单个文件>`，不打印全部改动。
- 编译只输出错误行与最终成败；`gh` 输出用 `--jq` 裁剪。
- 回复只给三点：改了什么、怎么验证的、产物与 Release 链接；不贴长代码和长日志。
- 改完一个小点先本地编译，确认无误再推送，避免 Actions 重复失败重跑。
- `AGENTS.md` 本身不随版本号变化，只在约定变化时更新。

## 验收清单模板（需求方填写）

```text
改动：
1. 页面/入口：
2. 点击后应出现：
3. 状态变化：
4. 不能出现：
验收：
- [ ] ...
- [ ] ...
```
