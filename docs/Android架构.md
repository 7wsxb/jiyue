# 极阅 Android 架构

[文档首页](README.md) · [产品设计](第一版设计.md) · [书库与阅读接口](书库与阅读接口.md) · [书源接口](书源接口.md) · [离线听书实现方案](离线听书实现方案.md)

极阅 0.5.0（版本码 15）只有一个 Android 模块 `:app`，应用 ID 为 `com.jiyue.reader`。界面采用 Java 和 Android View，内置听书引擎使用 C11。最低支持 Android 8.0（API 26），编译和目标 SDK 均为 34。[模块配置](../app/build.gradle) · [Manifest](../app/src/main/AndroidManifest.xml)

## 入口与任务生命周期

[MainActivity](../app/src/main/java/com/jiyue/reader/MainActivity.java) 是唯一的 Activity，使用 `singleTop`。它切换书架、加载页与正文，管理菜单、目录、设置和听书面板。播放由独立的应用内前台服务 `ReadAloudService` 负责。应用关闭了系统自动备份。

| 场景 | 恢复行为 |
| --- | --- |
| 从桌面启动 | 按 `Library.active()` 打开上次仍在阅读的书，没有活动书籍则显示书架。主动返回书架会清空活动书籍标记，保留每本书的进度。 |
| 从听书通知打开 | 读取 `EXTRA_OPEN_LISTEN_BOOK` 指向的书并显示听书面板。若正在打开另一本书，先记录通知目标，待当前任务完成再处理。已在栈顶的 Activity 通过 `onNewIntent` 接收。 |
| 旋转屏幕等配置变化 | `Retained` 交接打开书籍的任务、搜索对象和书源导入任务，保存的界面状态用于恢复阅读浮层和设置页。 |
| 进程结束再启动 | 从本地索引和偏好恢复书籍与位置。未完成的搜索、导入及范围下载不会自行恢复，重新下载时可复用已持久保存的章节。 |

冷启动还会在工作线程运行 [LegacyStorageCleanup](../app/src/main/java/com/jiyue/reader/LegacyStorageCleanup.java)，释放旧版公共书库记录的文档授权，并清理对应的偏好记录。

### 组件分工与交接

| 组件 | 生命周期与职责 |
| --- | --- |
| [BookOpeningController](../app/src/main/java/com/jiyue/reader/BookOpeningController.java) | 随 Activity 创建。管理加载页、首段预览、失败重试和初次选源。销毁前关闭预览，保留最后一次可见偏移。 |
| [PendingBook](../app/src/main/java/com/jiyue/reader/PendingBook.java) | 每次开书创建一个任务。使用应用上下文读取文件或在线章节，向主线程提交预览和结果。旋转时解除旧监听，由新页面接手。主动返回时中断任务并丢弃迟到的回调。 |
| [SourceFileJob](../app/src/main/java/com/jiyue/reader/SourceFileJob.java) | 书源文件导入可跨配置变化继续。页面暂停时解除监听，恢复后交付结果一次。 |
| [SourceSwitchController](../app/src/main/java/com/jiyue/reader/SourceSwitchController.java) | 一次章节读取失败对应一个控制器。选择、重试和取消共用同一份失败位置。关闭阅读页时取消检查并关闭弹窗。 |
| [ReadAloudController](../app/src/main/java/com/jiyue/reader/ReadAloudController.java) | 在 Activity 的 `onStart` 绑定播放服务，在 `onStop` 解除绑定。把菜单、悬浮条和播放器操作发给服务，将状态交给页面渲染。 |
| [ReadAloudMedia](../app/src/main/java/com/jiyue/reader/ReadAloudMedia.java) | 由播放服务持有。活动会话按需创建系统媒体会话并发布通知。播放结束、出错或服务销毁时释放。 |

开书与换源都通过 [ReadingStart](../app/src/main/java/com/jiyue/reader/ReadingStart.java) 把书、章序、偏移和可选正文传给 `MainActivity.openReader`。已有完整正文时直接排版，并按实际正文长度估算章内进度。没有正文时由 `ReadingView` 根据本地读取限制加载章节。

## 书籍如何进入本地书库

| 操作 | 实现与落盘结果 |
| --- | --- |
| 导入 TXT 或 EPUB | `BookImporter` 计算原始文件字节的 SHA-256 作为书籍 ID，解析器通过 `ChapterWriter` 写入正文和 JY02 索引。 |
| 搜索后「直接阅读」或「继续阅读」 | `NovelDownloader.openOnline` 复用已有完整本，或建立、复用 JY03 在线目录，按需读取目标章。相同来源和目录路径对应同一书籍 ID。 |
| 阅读菜单顶部「下载」 | `BookRangeDownload` 对 JY03 执行全本或当前章至末章的持久下载。按书籍 ID 合并请求，保留原目录、相对链接和进度。 |
| 从书架打开 | `PendingBook.stored` 在工作线程加载私有索引。它与在线开书共用 `Library.resumeChapter`，优先按章节链接定位，找不到时将原章序限制在目录范围内。 |

在线书的 ID 由固定前缀、书源 ID 和目录在该源内的路径计算 SHA-256。搜索结果可以把同名同作者的不同版本展示在一行，入库时仍按所选版本分别保存。[标识与下载实现](../app/src/main/java/com/jiyue/reader/NovelDownloader.java) · [范围下载](../app/src/main/java/com/jiyue/reader/BookRangeDownload.java)

系统文件选择器使用 `ACTION_OPEN_DOCUMENT`。导入最多读取 128 MiB，在拷贝到缓存文件的同时计算摘要。同一 URI 再次打开时，若文档提供方报告的大小和修改时间均为正值且匹配缓存，导入器会检查私有索引与各节文件长度。若缓存记录带有封面标记，也会检查封面文件是否存在。通过这些检查可跳过读取原文件和计算摘要。缓存失配时重新读取原文件并计算 SHA-256。应用通过选择器取得所选文件的读取权限，导入时没有申请可持久化的 URI 授权。导入完成后，书架和阅读器均从应用自己的书库打开，手机上移动或删除原文件后仍可阅读。[文档缓存](../app/src/main/java/com/jiyue/reader/ImportDocument.java) · [导入实现](../app/src/main/java/com/jiyue/reader/BookImporter.java)

TXT 以流式方式解码，支持 UTF-8、GB18030 和带 BOM 的 UTF-16。EPUB 根据 `container.xml` 和 OPF spine 顺序提取 XHTML 或 HTML 正文，并可从 EPUB 2 或 EPUB 3 的封面声明生成最长边不超过 480 像素的缩略图。两种导入路径都先写暂存目录，正文与索引完整后才加入书库。新节最多包含 16,000 个 UTF-16 代码单元，长章节优先按换行或标点分节。[TXT 解析](../app/src/main/java/com/jiyue/reader/PlainText.java) · [EPUB 解析](../app/src/main/java/com/jiyue/reader/EpubText.java) · [分节与写入](../app/src/main/java/com/jiyue/reader/ChapterWriter.java)

## 书架与持久化

| 位置 | 保存内容 | 主要读写方 |
| --- | --- | --- |
| 私有目录 `files/books/<书籍 ID>/` | `index`、按节编号的 UTF-8 正文和可选的 `cover.webp` | `BookImporter`、`NovelDownloader`、`Book`、`ShelfCover` |
| 私有目录 `files/books/<书籍 ID>/online.json` 与 JY03 索引 | 选定来源快照、章节标题及稳定相对链接。可选的 `alternates.json` 保存换源候选，手动下载的章节使用编号正文文件 | `NovelDownloader`、`OnlineBookStore`、`Book` |
| 缓存目录 `cache/online-chapters/<书籍 ID>/` | 自动缓存的完整章节。手动下载时将其移入私有书籍目录 | `OnlineBookStore` |
| `SharedPreferences("library")` | 书架顺序、书名、格式、置顶、分组、视图模式、活动书籍、阅读位置与独立听书书签 | `Library` |
| `SharedPreferences("read-aloud")` | 全局音色、朗读语速和系统语音选择 | `ReadAloudPreferences` |
| `SharedPreferences("imported_documents")` | URI 对应的文件版本信息与书籍 ID | `ImportDocument` |
| `SharedPreferences("appearance")` | 字号、字形、行距、边距、纸色、翻页及系统栏偏好 | `ReadingSettings` |
| `SharedPreferences("novel-sources")` | 导入的规则、镜像地址、启停状态、内置源删除标记 | `SourceCatalog` |

`Library.opened` 记录当前阅读的书，并更新已在架书籍的最近阅读顺序。本地导入会自动入架。在线书的阅读菜单和全屏播放器共用 `MainActivity.addOrVisitShelf`。首次点「加书架」保留阅读和听书位置，随后「去书架」可返回包含该书的分组或「全部」。下载只改变本地文件和格式标记。[按钮状态与书架记录](书库与阅读接口.md#在线缓存与手动下载)

`ShelfView` 以列表或图墙展示书架，置顶书籍排在前面。书架右上角和单本书的「⋯」菜单接入 `ShelfManagement`，处理单本或批量移除、移动分组及分组管理。移除会清除书架记录、阅读进度和听书书签，保留原文件和私有正文。解散分组会把书籍移回未分组。选择「删除分组及组内书籍」则会把确认的组内书籍一并移出书架。[书架数据](../app/src/main/java/com/jiyue/reader/Library.java) · [书架操作](../app/src/main/java/com/jiyue/reader/ShelfManagement.java)

## 书源、搜索与在线阅读

[SourceCatalog](../app/src/main/java/com/jiyue/reader/SourceCatalog.java) 合并[随包规则](../app/src/main/assets/novel-sources.json)与用户导入、镜像、启停和删除记录。初始配置为 103 条，81 条启用、22 条停用。[SourceManager](../app/src/main/java/com/jiyue/reader/SourceManager.java) 支持试搜、编辑、启停、删除、从文件或 HTTPS 链接导入配置，以及按规则模板添加网站。来源与许可见[随包说明](../app/src/main/assets/licenses/NOTICE.txt)。

### 从查询到选定版本

1. [ShelfSearch](../app/src/main/java/com/jiyue/reader/ShelfSearch.java) 为查询分配序号，取消或替换查询后丢弃旧回调。工作线程调用 [NovelSearch.aggregate](../app/src/main/java/com/jiyue/reader/NovelSearch.java)，最多并行查询四个来源。每源从执行开始计时，预算 20 秒。
2. 每源排序后最多保留 30 条。增量 `Report` 保留各版本的 `Hit` 与各源的排队、查询、成功或失败状态。主线程展示当前查询，合法的零命中响应也计入成功数。
3. [OnlineResultsView](../app/src/main/java/com/jiyue/reader/OnlineResultsView.java) 按去掉首尾空白并转小写的书名和作者合并，缺少作者时用详情 URL 区分。[ResultIntroLoader](../app/src/main/java/com/jiyue/reader/ResultIntroLoader.java) 为合并后的前 100 本补取缺失简介，其余按可见性加载。用户在「选择书源」中选择版本后直接阅读或续读，下载从阅读菜单发起。

### 从拿到第一页到离线可用

`PendingBook` 实现 `NovelDownloader.Opening`。确认目录顺序和目标章后，`firstPage` 可先展示已取得的正文。整章就绪后进入正式阅读页，`Library.opened(book, false)` 记录当前书籍，保留原有的在架状态。若章节链接一致，继续使用先读期间的偏移。预览阶段不能听书，完整正文若写缓存失败仍可留在内存阅读。

分页和滚屏都可在阅读页可见时预取目标章之后的两章。自动缓存由系统管理。手动下载优先复用已有文件并将完整缓存转入持久目录，缺章才向来源请求。范围下载使用进程内两条工作线程，离开阅读页后可以继续。整本下载完成后菜单显示「已下载」，已在架书籍的格式显示「离线」，JY03 仍保存在线目录及来源信息。具体回调、进度和失败处理见[书源接口](书源接口.md)。

### 失败与换源

首次打开失败可重试，也可选择备选版本重新打开。阅读途中取章失败时，用户可以保留当前版本、重试或主动换源。[OnlineSourceSwitch](../app/src/main/java/com/jiyue/reader/OnlineSourceSwitch.java) 在新目录中匹配规范化章名，无法唯一匹配时让用户选章。工作线程验证正文非空并保存候选信息。主线程只接受当前请求的结果，再由 `Library.openAlternate` 一次写入活动书籍、书架属性与阅读位置。

新版本以自己的书籍 ID 保存。定位时优先使用请求中的章内比例，否则把原偏移限制在新正文长度内。原书的置顶和自建分组可沿用，原书条目、下载文件与听书书签仍留在原 ID 下。换源失败时保留原来的阅读位置。

## 阅读页和位置坐标

`Book` 的 JY02 索引记录每节标题和字符长度。JY03 索引记录在线目录标题及源内相对链接，进度按目录章序换算。读取 JY01 索引时仍会补算长度并尝试原子替换。`ReaderPages` 依照屏幕可用宽高，用 Android 的 `StaticLayout` 分行并按整行分页。`ScrollChapters` 在滚屏时维护相邻章节，短小的本地分节可连续补齐。两种方式共享章序号和 UTF-16 字符偏移，旋转屏幕、调整字号或切换翻页方式后能按原文定位。[索引与进度换算](../app/src/main/java/com/jiyue/reader/Book.java) · [在线缓存](../app/src/main/java/com/jiyue/reader/OnlineBookStore.java) · [分页](../app/src/main/java/com/jiyue/reader/ReaderPages.java) · [滚屏](../app/src/main/java/com/jiyue/reader/ScrollChapters.java)

`ReadingView` 处理阅读手势与逐节载入。`ReadingMenu.Callbacks` 将翻章、拖动进度、切换夜间模式和返回书架交给 Activity。`ChapterDirectory` 定位当前节，`SettingsPanel` 将字号、边距和纸色等变化应用到正文预览。正文与浮层分别处理系统栏和刘海安全边距。自动阅读定时器仅在应用处于前台且正文可见时推进，速度偏好跨会话保存。[阅读控件](../app/src/main/java/com/jiyue/reader/ReadingView.java) · [阅读菜单](../app/src/main/java/com/jiyue/reader/ReadingMenu.java) · [外观偏好](../app/src/main/java/com/jiyue/reader/ReadingSettings.java)

### 正文朗读高亮

`ReadAloudSession` 发布当前章原文、片段起点和朗读文本。`MainActivity` 收到状态后调用 `ReadingView.setReadAloudState`。播放和暂停时，阅读器先核对书籍 ID，再由 [ReaderHighlight](../app/src/main/java/com/jiyue/reader/ReaderHighlight.java) 按章序和原文位置校验片段，复用分页或滚屏已有的排版逐行绘制。准备、出错或结束时清除色块。调整字号、切换双栏或改变窗口大小后，按新布局重新计算坐标。

只有当 Activity 在前台显示正文、上一片段的起点仍可见且新旧片段相邻时，阅读器才会跟随播放位置移动。`ReadAloudState.continuesAfter` 同时处理章内相邻和跨章衔接。手动翻页、拖动滚屏、跳章或离开正文都会中断这次跟随。滚屏重新定位时，`ScrollChapters` 先处理旧的惯性滚动，避免首帧把目标行带回原处。[坐标约定](书库与阅读接口.md#听书位置与阅读位置)

## 离线听书

### 页面与会话

应用同一时间只维护一个朗读会话。`ReadAloudController` 通过本地 Binder 订阅 [ReadAloudState](../app/src/main/java/com/jiyue/reader/ReadAloudState.java)，按书籍 ID 区分正在看的书和正在听的书。`PREPARING`、`PLAYING`、`PAUSED` 都算活动状态。翻页、收起播放器或切回书架时，会话仍由服务持有。

| 界面 | 状态与职责 |
| --- | --- |
| [ReadingMenu](../app/src/main/java/com/jiyue/reader/ReadingMenu.java) | 本书没有活动会话时显示「听」。正在听本书时改为「去朗读页」「从本页读」。从菜单重新起听成功后回正文，失败时进入全屏页显示原因。 |
| [ReadAloudPanel](../app/src/main/java/com/jiyue/reader/ReadAloudPanel.java) | `Layer.LISTEN` 覆盖阅读页。从此处起听后留在全屏页。工具行与进度提示共用位置，拖动时暂存章序，松手前若已换章则取消定位。配置变化时保存当前浮层和跟读模式。 |
| [ReadAloudContent](../app/src/main/java/com/jiyue/reader/ReadAloudContent.java) | 封面与跟读共用可伸缩的内容区。跟读复用 `chapterText`，仅排版当前片段及前约 650、后约 900 个 UTF-16 单元，避免反复排版长章。播放且处于跟读模式时保持亮屏。 |
| [ReadAloudFloat](../app/src/main/java/com/jiyue/reader/ReadAloudFloat.java) | 挂在 Activity 内容容器，正文与书架共用。打开目录、设置、全屏播放器或拖动阅读进度时暂时隐藏，会话结束时移除。无需系统悬浮窗权限。 |

### 服务与播放

阅读菜单通过 `ReadAloudController` 启动 [ReadAloudService](../app/src/main/java/com/jiyue/reader/ReadAloudService.java)。[ReadAloudSession](../app/src/main/java/com/jiyue/reader/ReadAloudSession.java) 根据原文偏移分段，管理播放、暂停、续听和章节切换。服务处理音频焦点，向 `ReadAloudMedia` 提交播放状态。同章内只改变句子位置时，页面仍会收到回调，系统媒体信息和通知沿用上次内容。在线书只读取已经下载或完整缓存的章节，缺章时保留待听位置。正式应用保留 `INTERNET` 权限，用于书源配置、搜索、预览、在线阅读和下载。内置听书不会为缺章请求书源。

默认使用小燕。十个内置音色共用 [JiyueSpeech](../app/src/main/java/com/jiyue/reader/JiyueSpeech.java) 和 JNI 接口。`libjiyue_tts.so` 在设备上合成单声道 PCM16，由 AudioTrack 播放。讯飞、搜狗使用 16 kHz。师兄和师妹由 [TencentVoiceQuality](../app/src/main/java/com/jiyue/reader/TencentVoiceQuality.java) 根据设备性能选择 16 或 22.05 kHz，试听 WAV 与正文模型使用同一采样率。只有读者手动选择「系统语音」，服务才将正文片段交给设备上的 Android TTS 引擎，并筛选声明支持离线使用的中文音色。[听书流程及验收](离线听书实现方案.md) · [引擎构建说明](../native/jiyue-tts/README.md)

[SpeechSegmenter](../app/src/main/java/com/jiyue/reader/SpeechSegmenter.java) 为每句保留章内区间，并把连续短句组成一批。内置合成线程记录每个原生区间对应的首帧。[SpeechPcmPlayer](../app/src/main/java/com/jiyue/reader/SpeechPcmPlayer.java) 在播放头越过首帧后通知会话，再由会话定位原句、更新高亮和书签。下一批可以提前合成，预取只限同章。详见[分句和合批规则](离线听书实现方案.md#分句和合批规则)。

语速是跨书籍的全局偏好。`ReadAloudService.setSpeed` 保存档位并通知会话。服务重连时，`ReadAloudController` 会同步等待期间的语速与音色。内置音色通常按 1–2 倍合成，[SpeechTempo](../app/src/main/java/com/jiyue/reader/SpeechTempo.java) 使用 WSOLA 调整播放速度。播放中调速时，讯飞和搜狗实时调整当前批，腾讯根据已播放位置重新合成剩余文本。系统语音每次提交一个片段，调速时从最近一次有效的范围回调位置续读。详见[变速路径与回退条件](离线听书实现方案.md#播放中切换倍速)。

## 构建与回归入口

[Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties) 为 8.13，[Android Gradle Plugin](../build.gradle) 为 8.13.0。Java 源码与目标字节码兼容级别为 8。应用直接依赖 jsoup 1.21.2，主机测试使用 JUnit 4.13.2 和 Robolectric 4.14.1。

[模块构建脚本](../app/build.gradle) 在 `preBuild` 前通过 `unpackJiyueTtsTables` 展开运行表，再调用 `compileJiyueTts` 编译四种 Android ABI 和主机 JNI 库。Android 库从 `other/build/app/jiyue-tts/android/` 打包，单元测试通过 `java.library.path` 加载同级 `host/` 中的库。模型与 WAV 保持不压缩，供 `AssetManager.openFd` 使用。

| 需要回归的行为 | 代表性测试 |
| --- | --- |
| 开书任务交接、取消和延迟交付 | [RetainedJobsTest](../app/src/test/java/com/jiyue/reader/RetainedJobsTest.java) |
| 正文高亮范围、双栏跟页、跨章与滚屏首帧 | [ReaderHighlightTest](../app/src/test/java/com/jiyue/reader/ReaderHighlightTest.java) · [ReaderFlowTest](../app/src/test/java/com/jiyue/reader/ReaderFlowTest.java) · [ScrollPositionTest](../app/src/test/java/com/jiyue/reader/ScrollPositionTest.java) |
| 导入缓存、书架操作与续读 | [BookImportCacheTest](../app/src/test/java/com/jiyue/reader/BookImportCacheTest.java) · [LibraryShelfTest](../app/src/test/java/com/jiyue/reader/LibraryShelfTest.java) · [ReaderFlowTest](../app/src/test/java/com/jiyue/reader/ReaderFlowTest.java) |
| 搜索排序、逐源状态和版本选择 | [NovelSearchTest](../app/src/test/java/com/jiyue/reader/NovelSearchTest.java) · [ShelfOnlineTest](../app/src/test/java/com/jiyue/reader/ShelfOnlineTest.java) |
| 在线阅读、补章和换源 | [OnlineBookFlowTest](../app/src/test/java/com/jiyue/reader/OnlineBookFlowTest.java) · [NovelDownloaderTest](../app/src/test/java/com/jiyue/reader/NovelDownloaderTest.java) · [OnlineSourceSwitchTest](../app/src/test/java/com/jiyue/reader/OnlineSourceSwitchTest.java) |
| 正式资源、JNI 和播放服务 | [JiyueAssetsTest](../app/src/test/java/com/jiyue/reader/JiyueAssetsTest.java) · [JiyueSpeechTest](../app/src/test/java/com/jiyue/reader/JiyueSpeechTest.java) · [ReadAloudServiceTest](../app/src/test/java/com/jiyue/reader/ReadAloudServiceTest.java) |
| 全屏跟读、拖动定位、悬浮条与跨页控制 | [ReadAloudPanelTest](../app/src/test/java/com/jiyue/reader/ReadAloudPanelTest.java) · [ReadAloudFlowTest](../app/src/test/java/com/jiyue/reader/ReadAloudFlowTest.java) |
| 播放中调速、预合成替换、片段重试和播放头确认 | [ReadAloudSessionTest](../app/src/test/java/com/jiyue/reader/ReadAloudSessionTest.java) · [JiyueSpeechTest](../app/src/test/java/com/jiyue/reader/JiyueSpeechTest.java) · [SpeechPcmPlayerTest](../app/src/test/java/com/jiyue/reader/SpeechPcmPlayerTest.java) |

构建命令、APK 路径和最近一次本地报告见[文档首页](README.md)。
