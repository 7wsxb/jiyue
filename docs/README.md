# 极阅 Android 项目文档

当前正式项目为 **极阅 0.5.0（版本码 15）**，应用 ID 为 `com.jiyue.reader`，支持 Android 8.0 及以上版本。用户可以导入 TXT、EPUB，在线搜书、按章阅读或下载全本。十个内置音色随应用打包，听书只读取本机已有的完整章节。

## 按任务查阅

| 想了解的内容 | 从这里开始 |
| --- | --- |
| 导入、分组、换源、断网阅读、听书和默认设置 | [产品设计与使用流程](第一版设计.md) |
| 启动与恢复、页面和服务分工、线程与数据流 | [Android 架构](Android架构.md) |
| 如何识别同一本书、查找私有文件、恢复阅读和听书位置 | [书库与阅读接口](书库与阅读接口.md) |
| 如何添加书源、排查搜索失败、解析目录和下载章节 | [书源接口](书源接口.md) |
| 阅读菜单的「听」按钮、播放悬浮条和续听操作 | [听书入口与悬浮播放器](起点读书阅读页分析.md#听书入口与悬浮播放器) |
| 边听边看时如何跟页、返回朗读处或从当前页起听 | [在正文中跟读](第一版设计.md#在正文中跟读) · [日夜效果预览](极阅正文朗读高亮.png) |
| 起点和极阅如何找到正文中的当前句、设置高亮颜色与跟页 | [正文朗读高亮与位置同步](起点读书阅读页分析.md#正文朗读高亮与位置同步) |
| 音色清单、JNI 合成、播放控制、旧版迁移和验收 | [离线听书实现方案](离线听书实现方案.md) |
| 十个音色的电音与清晰度问题、不同语速的实测数据及复现方法 | [离线听书音质诊断报告](离线听书音质诊断报告.md) |
| 原生库编译、模型更新和独立试听工程 | [引擎构建说明](../native/jiyue-tts/README.md) |

起点读书 7.9.486 的静态分析保留在[书架管理](起点读书书架管理分析.md)、[搜索结果](起点读书搜索结果分析.md)和[阅读页](起点读书阅读页分析.md)三份对照资料中。[书架图墙预览](书架图墙预览.png)使用示例书目，由 Layoutlib 渲染。

## 构建正式项目

在仓库根目录运行。准备 JDK 17 或 21、Android SDK Platform 34、Bash 和 C11 编译器。原生脚本支持 macOS 和 Linux，优先使用 Android NDK，备选工具链见[编译脚本](../native/jiyue-tts/compile.sh)。使用 `local.properties` 的 `sdk.dir` 或环境变量 `ANDROID_HOME` 配置 SDK 路径。

```sh
./gradlew :app:assembleDebug :app:assembleRelease
./gradlew :app:testDebugUnitTest :app:lintDebug
```

首次构建和测试需要准备 Gradle、Android 插件、Maven 及 Robolectric 依赖。已缓存依赖的环境可在 `./gradlew` 后加 `--offline`。构建会使用仓库中的模型、试听 WAV 和运行表，无需准备厂商原始资源或运行模型转换工具。

| 产物 | 相对仓库根目录的路径 |
| --- | --- |
| 调试签名 APK | `other/build/app/outputs/apk/debug/app-debug.apk` |
| 未签名 Release APK，发布前需签名 | `other/build/app/outputs/apk/release/app-release-unsigned.apk` |
| 单元测试报告 | `other/build/app/reports/tests/testDebugUnitTest/index.html` |
| Android lint 报告 | `other/build/app/reports/lint-results-debug.html` |

APK 同目录的 `output-metadata.json` 记录包名、版本和文件名。请从表中路径获取本次构建产物。[Git 忽略规则](../.gitignore)覆盖整个 `other/`，包括 APK、原始资源、模型转换输入和分析中间文件。正式构建所需的转换后模型、试听 WAV 和运行表随源码提交。独立试听版使用 `com.jiyue.reader.offlinepreview`，与正式项目的书库和偏好相互独立。

## 核对打包与测试结果

构建后可用 Python 3 调用[资源校验脚本](../native/jiyue-tts/app_assets.py)，核对两个 APK 中的模型、样音、原生库、书源配置和联网权限。

```sh
python3 -B native/jiyue-tts/app_assets.py --apk other/build/app/outputs/apk/debug/app-debug.apk
python3 -B native/jiyue-tts/app_assets.py --apk other/build/app/outputs/apk/release/app-release-unsigned.apk
```

### 0.5.0 本地验证记录（2026-12-16）

| 检查 | 结果 |
| --- | --- |
| Debug 与未签名 Release APK | 两个包均通过校验。各有 10 组未压缩模型与试听文件，四种 ABI 各含一份 `libjiyue_tts.so`。 |
| 应用主机测试 | 27 个测试套件，177 项全部通过，无跳过。正文高亮绘制与滚屏跳转首帧在 Android 8.0、14 两个模拟环境验证。 |
| 听书界面 | 主机测试覆盖正文高亮、双栏跟页、滚屏定位、连续跨章、起听后收起面板、切换书籍、从书架返回、拖动贴边、快捷操作和 320 dp 窄屏布局。真机操作待验收。 |
| Android lint | 0 个错误、28 个警告，包含自定义 View 构造函数、触摸无障碍和左右方向提示。 |

[主机测试](../app/src/test/java/com/jiyue/reader/)覆盖导入与恢复、书源解析、在线阅读、换源、下载、十音色 JNI 合成和播放状态。书源测试使用受控响应，外站实际可用性取决于网络和站点结构。正式版十音色的听感、断网连续播放、后台与锁屏操作、耗电仍待[真机验收](离线听书实现方案.md#正式包真机验收清单)。
