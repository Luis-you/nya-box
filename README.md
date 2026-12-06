# 喵盒（nya-box）

免 Root Android 应用容器框架。当前版本：**0.2.63-quick-dark-toggle / 版本号 65**，宿主包名 `io.box.nya`。

本仓库只保留框架 APK 的构建内容：宿主源码、API100 隔离运行时、固定第三方依赖、构建脚本和许可证。当前版本恢复首页、应用、模块三个页面顶部月亮的深浅色快捷切换：按当前实际显示的明暗模式切到另一种，并保存到原主题设置。完整主题设置仍从设置页进入。保留点按劫持缓解开关动画、设置原地更新、系统原生预测返回接入、应用内横移、1%缩放及导入修复。新版手机交互仍需自行验证。

新包名 `io.box.nya` 会作为独立应用安装，旧 `dev.kuangjia.container` 的数据不会自动迁移。Java/Kotlin 内部命名空间与安装包名分别维护。

## 构建环境

- Windows / PowerShell，JDK 17。
- Android SDK：平台 36、构建工具 34.0.0、NDK `29.0.14206865`。
- Gradle `8.9`、Android Gradle 插件 `8.7.2`、Kotlin `2.0.21`。
- CMake `3.31.6` 和 Ninja `1.12.1` 由初始化脚本下载并校验。

`compileSdk` 为 36，`targetSdk` 为 34，`minSdk` 为 28；构建 ARM64 与 x86_64。

## 构建命令

在仓库根目录运行：

```powershell
./tools/bootstrap.ps1
./gradlew.bat :app:assembleDebug --console=plain
```

SDK 不在默认目录时，先指定实际位置：

```powershell
./tools/bootstrap.ps1 -AndroidSdk 'D:/Android/Sdk'
```

初始化脚本会生成本机 `local.properties`。第三方原生源码已包含，无需初始化子模块。

构建结果：`app/build/outputs/apk/debug/app-debug.apk`。`api100-runtime` 会自动构建并作为内部资源放入宿主 APK，无需另行安装。

可另行运行静态检查：

```powershell
./gradlew.bat :app:lintDebug --console=plain
```

调试包由构建机器的 Android 调试证书签名。仓库不包含签名私钥；跨机器构建不能保证与已有安装包同签名。

## 主题设置

- 首页、应用、模块页顶部的月亮用于一键切换深浅色，设置页“主题设置”提供跟随系统、配色等完整选项。当前跟随系统时，点击月亮按实际显示的明暗切换并保存为显式浅色或深色。
- 自定义配色使用固定版本Material Color Utilities，Android 11及以上通过管理Activity独立ResourcesLoader生效；Android 9—10保留浅深色和默认配色，并明确禁用不支持的颜色选项。
- 默认采用内置淡紫蓝预设（空强调色、Tonal Spot、2025），深浅色均有配套资源。Android 12及以上可另选“系统配色”；明确选择种子色、其他调色板或规范时仍使用Tonal Spot、Vibrant、Expressive、Neutral及2021／2025算法，既有自定义配置保持。
- 预测返回预览需要Android 14及以上的系统手势导航；Android 14还受系统开发者选项中的预测返回动画开关控制。开启应用预测选项后，主题／关于页让系统默认返回回调处理真实 Activity 任务栈，系统决定跟手动画。关闭后保留普通返回。系统最外侧与应用内侧横移识别区分开；应用横移仍使用原整页位移、圆角与遮罩，取消回弹后恢复窗口不透明。没有新增设备特判、诊断或第二套平台回调。主页面继续原四页分页，滑块／输入框保留原交互。缩放范围80%—120%、步长1%，只作用管理界面并保留系统字体设置。
- 设置总页提供Material／紧凑间距、管理界面遮挡触摸过滤，运行管理、诊断与关于入口沿用原功能。
- 行为开关在当前页面立即生效；“点按劫持缓解”使用单一240毫秒动画驱动圆点和颜色，其余开关继续MaterialSwitch。点击开关或整行共用同一次状态更新，系统关闭动画时显示最终状态。列表忙碌状态与普通刷新保留已有控件，不延迟保存。

## 目录

| 目录 | 用途 |
| --- | --- |
| `app/` | 宿主界面、Java/Kotlin 运行时、JNI 桥接和资源 |
| `api100-runtime/` | API100 隔离运行时构建模块 |
| `third_party/` | 构建依赖源码、API102 接口包、固定版本信息和原始许可证 |
| `gradle/` | Gradle Wrapper |
| `tools/` | 工具链初始化脚本 |
| `LICENSES/` | 随源码保留的第三方许可文本 |

## 许可证

项目按 GPL-3.0-or-later 分发；第三方组件保留原始许可证和版权说明，详见 `THIRD_PARTY_NOTICES.md`。Android/OEM 及应用兼容性以实际验证为准。
