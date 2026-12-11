# Android 架构

工程采用单模块原生 Android 应用，包名为 `com.jiyue.reader`。阅读界面使用 Java 和 Android View。最低 Android 版本为 8.0（API 26），编译和目标 SDK 均为 34。本地文件通过系统文件选择器读取。在线搜索和下载使用 Android 的 `INTERNET` 权限。

## 第一版文档入口

| 我要了解什么 | 对应文档 |
| --- | --- |
| 从哪儿选书、怎样翻页、下载失败怎么返回，以及 Reno14 如何验收 | [第一版设计](第一版设计.md) |
| 书架如何发起查询、选源和下载，结果在哪个线程交回 | 本文「书架与在线任务的 Java 接口」 |
| 如何改镜像、写内置书源、从网页提取目录和正文 | [书源接口](书源接口.md) |
| 如何导入 TXT/EPUB、读取 JY02 书库、保存或恢复某一段 | [书库与阅读接口](书库与阅读接口.md) |

## 从文件到阅读页

```text
系统文件选择器
  └─ 所选文档的 URI
      └─ BookImporter：复制到缓存，同时计算 SHA-256
          ├─ PlainText：检测编码、识别章节
          └─ EpubText：读取 container.xml、OPF 和 spine 中的正文
              ↓
          ChapterWriter：分节写入暂存目录，生成索引
              ↓
          Book：书籍元数据和可按需读取的章节
              ↓
          ReadingView：后台读一节，在主线程绘制和恢复位置
```

### 导入和持久化

`BookImporter` 从本地文档提供方读取文件。内容摘要作为书籍 ID，重复选中相同内容会复用已有书籍。导入先写临时目录，完整索引和正文都写好后再发布到书库，失败的导入不会出现在书架。

TXT 分块解码。EPUB 按 spine 顺序解析 XHTML 或 HTML，并从 EPUB 2 的封面元数据或 EPUB 3 的 `cover-image` 声明定位可选封面。`CoverThumbnail` 对位图采样，将最长边不超过 480 像素的缩略图写入书籍目录。两条正文路径都经 `ChapterWriter` 写成 UTF-8 文本，每节最多 16,000 个 UTF-16 代码单元。长章节优先在换行或标点处分节。

JY02 索引给每节记录字符长度。`Book` 计算各节起点，按字符数换算全书比例，并通过二分查找把进度条的位置还原成章序号和章内位置。第一次打开 JY01 索引时，在后台读取各节长度，再通过临时文件原子替换索引。书籍 ID、正文文件和已保存的阅读位置沿用原有格式。

| 数据 | 存储位置 | 用途 |
| --- | --- | --- |
| 章节索引、书名、正文及可选的 `cover.webp` | 应用私有目录 `files/books/<SHA-256>/` | 离线打开、显示书封和按节读取 |
| 最近阅读顺序、置顶状态、书架视图及各书阅读位置 | `SharedPreferences` 的 `library` | 展示书架、章名与阅读进度，冷启动续读 |
| 纸色、字形、字号、边距、行距、翻页与显示偏好 | `SharedPreferences` 的 `appearance` | 跨书复用设置，分别记忆上次的日间和夜间纸色 |
| 书源的 HTTPS 地址和启停状态 | `SharedPreferences` 的 `novel-sources` | 按规则 ID 覆盖安装包中的默认配置 |

### 聚合搜索和下载

书架提交查询后，`ShelfSearch` 在后台调用 `NovelSearch`。后者加载内置规则和本机覆盖值，向已启用的站点并行发送 GET 或 POST 请求，使用 jsoup 从结果页提取书名、作者和详情链接。每源最多返回 30 条，按书名或作者的匹配程度排序。书架将同名同作者的多个来源合并展示。作者为空时，以详情 URL 区分版本。读者选择的版本决定后续目录和正文的来源。中途改词或离开搜索会撤销旧查询。

默认配置取自本地 so-novel 1.11.0 的 `rules/main.json`。每条规则含搜索、目录、正文的选择器及 URL 模板。替换站点地址时，同源请求按新地址解析，可包含镜像的目录前缀。扩展新的站点结构时，在规则文件中增加独立 ID 和相应选择器。规则出处与许可证随包保存。[上游规则](https://github.com/freeok/so-novel/blob/v1.11.0/bundle/rules/main.json)

`NovelDownloader` 按来源读取目录及分页，再按目录顺序收集正文，区分同一章的下一页和下一章。章节通过 `ChapterWriter` 写入暂存目录；全本索引完成后，目录整体改名发布到 `files/books/`。同一来源和书籍路径对应稳定 ID，重复下载会复用本机副本。搜索结果、下载进度和错误状态可跨 Activity 配置变化保留。进程结束后重新发起未完成的下载，已入库的书仍可从本地继续阅读。

### 书架与在线任务的 Java 接口

这些调用均发生在应用进程内。手机直接向各书源发起 HTTPS 请求。本表中的 `Source`、`Hit`、`Report` 是 `NovelSearch` 的嵌套类型。

| 调用 | 参数、返回与调用方约定 |
| --- | --- |
| `ShelfView.OnlineActions.search(String query)`、`cancelSearch()` | 书架在主线程提交去除首尾空白的搜索词。改词、清空或切换范围会取消已提交的查询。每次提交产生新的请求序号，晚到的旧结果会被忽略。 |
| `NovelSearch.loadSources(Context)`、`saveSource(Context, Source, String url, boolean enabled)` | 前者返回含停用项的配置列表，后者校验并保存单个书源的基址与开关。无效地址抛出 `IllegalArgumentException`。管理页可先用临时地址试搜，保存后再影响聚合搜索。 |
| `NovelSearch.aggregate(List<Source>, String, Consumer<Report>)` → `Report` | 阻塞调用，放在工作线程。还有其他书源待返回时，回调在调用线程交付独立快照。方法返回最终快照；两参数重载只取最终值。单源错误保存在报告中，取消可抛出 `InterruptedIOException`。 |
| `ShelfView.showOnlineResults(String term, List<Hit> hits, String status)` | `ShelfSearch` 将结果切回主线程。书架仅在当前在线页显示对应查询的结果；离开书架下载时保留查询，取消下载可返回该结果页。 |
| `ShelfView.OnlineActions.download(Hit hit)` | 点击「下载全本」时传入选定版本的完整 `Hit`，保留书源和详情 URL。调用方应沿用这条记录，同名书可能有不同目录。 |
| `NovelDownloader.download(Context, Hit, NovelDownloader.Progress)` → `Book` | 在工作线程执行。目录收集前回调 `onProgress(0, 0)`，随后回报已完成章数和总章数。UI 将进度切至主线程。只有成功返回 `Book` 才打开阅读页；复用已下载副本时可直接返回。失败抛出 `IOException`，中断线程可取消任务。 |

`Hit` 包含 `source`、`title`、`author`、`url`、`latest`。作者和最新章可为空字符串。`Report.hits` 保留各来源的独立版本；`failures` 按来源名称记录原因；`attempted` 和 `completed` 分别是参与和已结束的源数。空命中且有失败时，界面仍显示失败原因，便于区分查无此书和访问异常。[搜索实现](../app/src/main/java/com/jiyue/reader/NovelSearch.java) · [界面与工作线程交接](../app/src/main/java/com/jiyue/reader/ShelfSearch.java) · [下载实现](../app/src/main/java/com/jiyue/reader/NovelDownloader.java)

### 界面和阅读进度

`MainActivity` 协调选书、后台导入、书架和阅读页面。配置变化时，正在执行的导入任务会交给重建后的 Activity。`ShelfView` 用列表或图墙展示并搜索本机书架。`ShelfCover` 异步加载缩略图，缺少图片时绘制排印书封。`Library` 按置顶标记对最近阅读顺序分组，维护每本书的进度。书架直接读取已存的章名及进度，旧记录回退到节序号，列表绑定无需打开章节文件。

阅读页由正文、菜单、设置和目录四种界面状态组成。`ReadingMenu` 覆盖在全屏正文上，主设置替换章节进度行，二级设置占用底部面板。`ChapterDirectory` 负责当前章定位和长列表快速滚动。读者可在面板中预览正文的排版变化。正文和浮层分别处理系统栏及刘海的安全边距。

`ReadingView` 处理翻页分区、章间跳转和页眉页脚。分页时，`ReaderPages` 用 Android 的 `StaticLayout` 根据实际可用宽高分行，再按整行划分页和栏。滚屏时，`ScrollChapters` 用原生 `ScrollView` 和 `TextView`，按需加载相邻章节。所有模式共用章序号和 UTF-16 字符偏移这组阅读坐标，改字号、切换翻页方式或重新打开时，通过新布局定位原字符。

`ReadingSettings` 保存设置并应用到正文、菜单和阅读窗口，`SettingsPanel` 显示各级控件。自动阅读由 Activity 在正文可见且处于前台时定时推进，离开应用或读到书末时停止。

| 阅读操作接口 | 宿主的处理 |
| --- | --- |
| `ReadingMenu.Callbacks.onShelf()`、`onDismiss()` | 分别关闭阅读器回到书架、收起浮层继续阅读。后者保留当前正文 View 和字符位置。 |
| `onContents()`、`onSettings()`、`onNight()` | 打开当前节所在的目录、切换设置面板、切换记忆的日夜纸色。设置子页的返回键先回到首层设置，再回到菜单。 |
| `onStep(int direction)`、`onSeek(float bookFraction)` | 上下章按钮传入 −1 或 +1。进度条传入 0 至 1 的全书比例，宿主通过 `Book` 换算为目标节和节内比例后交给阅读器。 |
| `ReadingSettings.apply(ReadingView)`、`applyPaper(View)`、`shelfBackground()` | 分别更新正文排版、应用纸色与纹理、取得书架纯色。书架底色只由亮暗模式和护眼开关决定。 |

外观偏好写入 `SharedPreferences("appearance")`。`paperName`、`dayPaper` 和 `nightPaper` 分别记录当前纸色与最近的日间、夜间选择。字号 `size` 以 sp 保存，边距 `margin` 以 dp 保存，`font`、`lineStep` 按选项索引保存。自动阅读速度会保存，自动翻页开关只在当前阅读会话内有效。[菜单回调](../app/src/main/java/com/jiyue/reader/ReadingMenu.java) · [外观设置](../app/src/main/java/com/jiyue/reader/ReadingSettings.java)

## 本地构建

使用 JDK 17 或本次验证使用的 JDK 21，安装 Android SDK Platform 34 和 Android SDK Build Tools 35.0.0。在项目根目录运行仓库的 Gradle Wrapper，可一并执行测试、静态检查和打包。

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

调试安装包生成在 `app/build/outputs/apk/debug/app-debug.apk`。应用名称为「极阅」，版本号见 `app/build.gradle`。
