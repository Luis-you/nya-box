# 第三方组件与许可

项目原创源码使用 GPL-3.0-or-later（见 `LICENSE`）。第三方源码保留各文件中的原始版权声明；以下许可文本和构建所需源码随仓库保留。

| 组件 | 许可与来源 | 仓库位置或依赖坐标 |
| --- | --- | --- |
| LSPlant | LGPL-3.0，固定提交见版本锁文件 | `third_party/lsplant/` |
| DexBuilder / Slicer | LGPL-3.0；Slicer 文件另保留 AOSP 原始声明 | LSPlant 的 `lsplant/src/main/jni/external/dex_builder/` |
| parallel-hashmap | Apache-2.0，文件内第三方声明保留 | DexBuilder 的 `external/parallel_hashmap/` |
| Dobby | Apache-2.0 | `third_party/dobby/` |
| libxposed API100 | Apache-2.0，提交 `a42f85d06eac3373d266a534ab3b31a584b30774` | `third_party/libxposed-100/` |
| libxposed API102 | Apache-2.0，官方接口包未经修改 | `third_party/libxposed-102/classes.jar` |
| Xposed API82 回调和接口 | Apache-2.0，Copyright 2013 rovo89, Tungstwenty | 已复用的源码位于 `app/src/main/java/de/robv/android/xposed/`；原许可与 NOTICE 在 `third_party/xposed-82/` |
| LSPosed 的 XposedHelpers | GPL-3.0-or-later，EdXposed/LSPosed 贡献者原声明保留 | `app/src/main/java/de/robv/android/xposed/XposedHelpers.java` |
| LSPosed 的 MemberUtilsX | Apache-2.0，文件原声明保留 | `app/src/main/java/org/apache/commons/lang3/reflect/MemberUtilsX.java` |
| Apache Commons Lang | Apache-2.0，原许可和 NOTICE 保留 | `org.apache.commons:commons-lang3:3.12.0` |
| Kotlin 运行时 | Apache-2.0 | `org.jetbrains.kotlin:kotlin-stdlib:2.0.21` |
| Material Components / AndroidX | Apache-2.0 | 具体版本固定在 `app/build.gradle`，许可见 `LICENSES/UI-Apache-2.0.txt` |

固定源码版本记录于 `third_party/dependencies.lock.json`。本仓库按宿主构建需求裁剪上游测试、示例、网页和开发工具；构建使用的源码及原许可保持。Dobby 保留原项目的 NDK29 兼容修正：将 `<android/log.h>` 从函数体移到文件作用域。LSPlant 通过宿主目标的编译定义收集日志。

API102 的 `classes.jar` 来自官方 `io.github.libxposed:api:102.0.0` AAR；该 AAR 的元数据要求 compileSdk37，此项目仅使用其中的纯接口类，维持 compileSdk36。官方二进制和源代码地址见其 `ORIGIN.md`。

API100 保留独立源码并编译为宿主内部 APK 资源。XSharedPreferences、资源与 Hook 桥接使用项目自身实现，未引入第二套 Hook 引擎。

仓库不包含用户游戏或用户模块。分发构建结果时，应同时提供本项目对应源码、构建脚本和以上许可说明。

## 管理界面动态配色（0.2.56）

Material Color Utilities固定提交`158b9c185a25c53fddd051cba811d542e6b94d68`，Apache-2.0，28份必需Java源码保存在`third_party/material-color-utilities`；原版权保留，仅重定位包名并移除无运行时语义的Error Prone注解。支持2021/2025规范及Tonal Spot/Vibrant/Expressive/Neutral。Android颜色资源加载沿Material Components 1.12.0的两份Apache-2.0源码，位于`third_party/material-color-loader`；使用管理Activity独立ResourcesLoader，不修改guest资源。具体出处见各目录ORIGIN.md。

## ART 压缩符号表

XZ Embedded 固定提交 `52f2742ffcc8e19ad8fed94c03b8b16337b28bd0`，采用 0BSD 许可。构建所需的 LZMA2 解码器、完整性校验和头文件保存在 `third_party/xz-embedded/`，原始 COPYING 和 AUTHORS 保留。用于读取 ART 自带的 `.gnu_debugdata` 符号表。

## LSPlant 兼容修正

基础版本保持固定，回移上游已合入的初始化发布、GC 时序、访问标记、备份命名与卸载顺序修正，并修正备份全局引用分配顺序。完整提交号和差异说明见 third_party/lsplant/ORIGIN.md，原始版权及 LGPL-3.0 许可保留。

Dobby 另回移 x86_64 条件跳转修正，并调整固定地址内存分配，防止覆盖已存在映射；出处和合入状态见 third_party/dobby/ORIGIN.md，原 Apache-2.0 许可保持。
