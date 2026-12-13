# 极阅 Android 架构

极阅 0.4.9（versionCode 14）是单模块原生 Android 应用。包名为 `com.jiyue.reader`，以 Java 和 Android View 实现，最低支持 Android 8.0（API 26），编译和目标 SDK 均为 34。`MainActivity` 是唯一的 Activity，负责在书架、下载进度和阅读器之间切换。书籍和偏好保存在设备本地。Manifest 声明 `INTERNET` 权限，联网搜书时从设备直接访问启用的 HTTPS 站点。[应用配置](../app/build.gradle) · [Manifest](../app/src/main/AndroidManifest.xml)

## 文档导航

| 要查的问题 | 文档 |
| --- | --- |
| 用户从哪里导入、搜索、管理书籍和阅读 | [产品设计](第一版设计.md) |
| 书籍如何识别、保存、分组及恢复阅读位置 | [书库与阅读接口](书库与阅读接口.md) |
| 书源如何导入、去重，搜索、目录和正文规则怎么写 | [书源接口](书源接口.md) |
| 起点读书中对应操作的交互与证据 | [书架管理分析](起点读书书架管理分析.md) · [阅读页分析](起点读书阅读页分析.md) |

## 书籍如何进入本地书库

| 入口 | 数据流 | 书籍 ID |
| --- | --- | --- |
| 打开本地 TXT 或 EPUB | 系统文件选择器返回 URI，`BookImporter` 读取文档，交给文本解析器和 `ChapterWriter` 建立索引 | 原始文件字节的 SHA-256，相同内容可复用同一本书 |
| 在线搜索后选择「下载全本」 | `NovelDownloader` 按选定来源读取目录、目录分页及章节正文，区分章内分页与下一章，交给同一个 `ChapterWriter` | 由书源 ID 和目录在该源内的路径计算 SHA-256，同源重试可复用已完成的副本 |
| 从书架打开 | `MainActivity.openStored` 按书籍 ID 在工作线程加载 `Book`，阅读器按需读取当前节 | 沿用书架记录中的 ID |

系统文件选择器使用 `ACTION_OPEN_DOCUMENT`。导入最多读取 128 MiB，在拷贝到缓存文件的同时计算摘要。同一 URI 再次打开时，若文档提供方报告的大小和修改时间均为正值且匹配缓存，导入器会检查私有索引与各节文件长度。若缓存记录带有封面标记，也会检查封面文件是否存在。通过这些检查可跳过读取原文件和计算摘要。缓存失配时重新读取原文件并计算 SHA-256。应用通过选择器取得所选文件的读取权限，导入时没有申请可持久化的 URI 授权。导入完成后，书架和阅读器均从应用自己的书库打开，手机上移动或删除原文件后仍可阅读。[文档缓存](../app/src/main/java/com/jiyue/reader/ImportDocument.java) · [导入实现](../app/src/main/java/com/jiyue/reader/BookImporter.java)

TXT 以流式方式解码，支持 UTF-8、GB18030 和带 BOM 的 UTF-16。EPUB 根据 `container.xml` 和 OPF spine 顺序提取 XHTML 或 HTML 正文，并可从 EPUB 2 或 EPUB 3 的封面声明生成最长边不超过 480 像素的缩略图。两种导入路径都先写暂存目录，正文与索引完整后才加入书库。新节最多包含 16,000 个 UTF-16 代码单元，长章节优先按换行或标点分节。[TXT 解析](../app/src/main/java/com/jiyue/reader/PlainText.java) · [EPUB 解析](../app/src/main/java/com/jiyue/reader/EpubText.java) · [分节与写入](../app/src/main/java/com/jiyue/reader/ChapterWriter.java)

## 书架与持久化

| 位置 | 保存内容 | 主要读写方 |
| --- | --- | --- |
| 私有目录 `files/books/<书籍 ID>/` | `index`、按节编号的 UTF-8 正文和可选的 `cover.webp` | `BookImporter`、`NovelDownloader`、`Book`、`ShelfCover` |
| `SharedPreferences("library")` | 书架顺序、书名、格式、置顶、分组、视图模式、活动书籍、章序和字符偏移 | `Library` |
| `SharedPreferences("imported_documents")` | URI 对应的文件版本信息与书籍 ID | `ImportDocument` |
| `SharedPreferences("appearance")` | 字号、字形、行距、边距、纸色、翻页及系统栏偏好 | `ReadingSettings` |
| `SharedPreferences("novel-sources")` | 导入的规则、镜像地址、启停状态、内置源删除标记 | `SourceCatalog` |

打开一本书时，`Library.opened` 将其加入书架并更新最近阅读顺序。`ShelfView` 以列表或图墙展示书架，置顶书籍排在前面。书架右上角和单本书的「⋯」菜单接入 `ShelfManagement`，处理单本或批量移除、移动分组及分组管理。移除会清除该书的书架记录和阅读进度，私有正文可供再次导入时复用。解散分组会把书籍移回未分组。选择「删除分组及组内书籍」则会把确认的组内书籍一并移出书架。[书架数据](../app/src/main/java/com/jiyue/reader/Library.java) · [书架操作](../app/src/main/java/com/jiyue/reader/ShelfManagement.java)

## 书源、搜索与下载

`SourceCatalog` 合并安装包中的三条内置规则与本机配置。`SourceManager` 提供启停、编辑、试搜、列表快捷删除和详情删除。导入可以选择本地 JSON 文件，也可以粘贴 HTTPS 配置链接或选择规则模板添加网站。导入时统一检查当前镜像地址、默认地址及同批导入的重复项，并返回新增数、重复数与首个重复源的名称。内置规则改编自 so-novel 1.11.0，来源与许可证随包保存。[内置规则](../app/src/main/assets/novel-sources.json) · [书源目录](../app/src/main/java/com/jiyue/reader/SourceCatalog.java) · [许可证说明](../app/src/main/assets/licenses/NOTICE.txt)

| Java 入口 | 调用约定 |
| --- | --- |
| `ShelfView.OnlineActions.search(query)`、`cancelSearch()` | 主线程提交或取消。每次提交使用新的请求序号，旧查询的回调不能覆盖新结果。 |
| `NovelSearch.aggregate(sources, query, onPartial)` | 在工作线程聚合启用的来源。初始快照含排队状态，后续快照反映各源的启动与完成，返回最终 `Report`。最多并行查询 4 个书源，每源从开始执行起有 20 秒预算。 |
| `ShelfView.showOnlineResults(term, report, status)` | `ShelfSearch` 将快照送至主线程。界面仅接收当前查询，将来源状态放在全部书籍下方，点击可展开。 |
| `ShelfView.OnlineActions.download(hit)`、`NovelDownloader.download(context, hit, progress)` | 将选定版本的 `Hit` 传给下载工作线程。首次下载在读取目录前回报 `(0, 0)`，目录就绪后回报已完成章数和总章数。已有同 ID 的书籍目录时直接加载私有索引，跳过下载进度回调。 |

**排序与展示。** 搜索使用 jsoup 从同源结果链接中提取书名、作者、详情地址和可选的最新章节。先查书名，书名未命中时再查作者。比较时做 Unicode NFKC 归一化，忽略大小写及分隔字符，并优先使用去掉常见前置分类标签的书名。包含查询词的书名中，额外字符越少越靠前，等长时命中位置靠前者优先。同分保留书源配置顺序及站内顺序。每个书源先排序再取最多 30 条，每批新结果返回后重新聚合排序。结果页按去除首尾空白并转为小写的书名和作者合并不同来源，作者缺失时用详情 URL 区分。读者可在同一本书的多个来源中选择下载版本。[排序与聚合](../app/src/main/java/com/jiyue/reader/NovelSearch.java) · [结果列表与来源选择](../app/src/main/java/com/jiyue/reader/OnlineResultsView.java)

**逐源状态。** `Report.hits` 包含各来源的独立版本，`sourceStates` 按书源配置顺序保存等待、查询中、成功或失败状态。`attempted` 是参与源数，`completed` 是已经结束的源数。能解析页面并确认零命中也计为成功。每个失败项单独保留请求、HTTP 或页面解析原因。底部的「成功数 / 参与源数」可展开查看各源的命中条数或错误。没有参与书源时，页面会提示书源为空或需要启用书源。[搜索与主线程交接](../app/src/main/java/com/jiyue/reader/ShelfSearch.java)

**任务生命周期。** Activity 配置变化时，`MainActivity` 接回当前搜索、导入或下载任务。查询、下载进度保存在进程内，进程结束会中止在途任务。应用重启后可读取已入库的正文和已保存的阅读位置。读者取消下载时可回到发起下载的搜索结果。[页面与任务协调](../app/src/main/java/com/jiyue/reader/MainActivity.java) · [下载实现](../app/src/main/java/com/jiyue/reader/NovelDownloader.java)

## 阅读页和位置坐标

`Book` 的 JY02 索引记录每节标题和字符长度，通过各节起点把全书进度换算为章序与节内位置。读取 JY01 索引时会补算长度，并尝试原子替换索引。`ReaderPages` 依照屏幕可用宽高，用 Android 的 `StaticLayout` 分行并按整行分页。`ScrollChapters` 使用原生 `ScrollView`、`TextView` 按需加载相邻章节。两种方式共享章序号和 UTF-16 字符偏移，旋转屏幕、调整字号或切换翻页方式后能按原文定位。[索引与进度换算](../app/src/main/java/com/jiyue/reader/Book.java) · [分页](../app/src/main/java/com/jiyue/reader/ReaderPages.java) · [滚屏](../app/src/main/java/com/jiyue/reader/ScrollChapters.java)

`ReadingView` 处理阅读手势与逐节载入。`ReadingMenu.Callbacks` 将翻章、拖动进度、切换夜间模式和返回书架交给 Activity。`ChapterDirectory` 定位当前节，`SettingsPanel` 将字号、边距和纸色等变化应用到正文预览。正文与浮层分别处理系统栏和刘海安全边距。自动阅读定时器仅在应用处于前台且正文可见时推进，速度偏好跨会话保存。[阅读控件](../app/src/main/java/com/jiyue/reader/ReadingView.java) · [阅读菜单](../app/src/main/java/com/jiyue/reader/ReadingMenu.java) · [外观偏好](../app/src/main/java/com/jiyue/reader/ReadingSettings.java)

## 构建与测试

项目使用 Gradle Wrapper 8.13、Android Gradle Plugin 8.13.0 和 jsoup 1.21.2。Java 源代码与目标字节码兼容级别均为 8。项目配置了 Android SDK Platform 34。调试打包、单元测试及 lint 的 Gradle 任务如下。[Gradle 配置](../build.gradle) · [Wrapper 配置](../gradle/wrapper/gradle-wrapper.properties) · [模块配置](../app/build.gradle)

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:lintDebug
```

模块的 `layout.buildDirectory` 指向 `/Users/kai/Desktop/jiyue/JiyueBuild`。调试包完整路径为 `/Users/kai/Desktop/jiyue/JiyueBuild/outputs/apk/debug/app-debug.apk`，同目录的 `output-metadata.json` 记录应用 ID、版本、变体和文件名。

| 回归范围 | 覆盖内容 |
| --- | --- |
| 阅读与书架 | 本地导入缓存、重复内容、EPUB 封面、分组和移除语义、冷启动续读、滚动位置和阅读界面。[测试目录](../app/src/test/java/com/jiyue/reader) |
| 搜索与导入模型 | 地址去重、文件编码与限制、单源超时和排队、取消、局部结果、书名相似度及每源 30 条边界。[搜索测试](../app/src/test/java/com/jiyue/reader/NovelSearchTest.java) · [导入测试](../app/src/test/java/com/jiyue/reader/SourceImportTextTest.java) |
| 书架界面用例 | 以三个受控书源状态展示排队、查询、命中、零结果和失败。用例还检查来源版本选择、状态列表在结果下方的位置，以及更新时是否保留展开状态。[书架界面测试](../app/src/test/java/com/jiyue/reader/ShelfOnlineTest.java) |

书籍进度与配置链接解析有 JVM 单元测试，涉及 Activity 和 View 的工程用例使用 Robolectric。逐源状态与排序用例采用预设响应。外站的实时可用性取决于用户设备的网络、站点响应和页面结构。
