# 极阅十音色离线听书引擎

正式项目 `com.jiyue.reader` 从 0.5.0（15）开始使用极阅自研 C11 引擎。内置 10 个音色，输出单声道 PCM16。讯飞和搜狗为 16 kHz。腾讯师兄、师妹按[设备评分](../../app/src/main/java/com/jiyue/reader/TencentVoiceQuality.java)选择采样率，低于 45 用 16 kHz，45 及以上用 22.05 kHz。试听与朗读使用同一档。升级后旧内置音色重置为小燕，原来手动选择的系统语音、语速和书签保留。内置引擎出错时提示重试，不自动切换到系统语音。在线书源仍使用正式版的联网权限，内置听书只读本地章节，不发送正文。

## 正式项目构建

常规构建使用项目内的 C 源码、`runtime-tables.zip` 中的词典及参数布局、`app/src/main/assets/jiyue-tts/` 中的 12 个模型和 `voice-previews/` 中的 12 份 WAV。Gradle 执行 `compile.sh` 编译四种 Android 架构和主机 JNI 库。模型和 WAV 保持不压缩，供 `AssetManager.openFd` 映射和试听。Java 绑定、合成线程与播放器只有一份源码，位于 [app](../../app/src/main/java/com/jiyue/reader/)。

在仓库根目录使用 JDK 17 或 21、Android SDK 34、Bash 和 C11 编译器构建。脚本支持 macOS 和 Linux，优先使用 Android NDK。本机无 NDK，使用 Clang、SDK Build Tools 36.0.0 的 lld 和 Android 链接桩。以下离线命令适用于已缓存 Gradle 和测试依赖的环境，无需原始厂商文件、Python 转换环境或已有的 `other/build/`。

```sh
./gradlew --offline :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
python3 -B native/jiyue-tts/app_assets.py --apk other/build/app/outputs/apk/debug/app-debug.apk
python3 -B native/jiyue-tts/app_assets.py --apk other/build/app/outputs/apk/release/app-release-unsigned.apk
```

正式版调试包位于 `other/build/app/outputs/apk/debug/app-debug.apk`。Release 构建没有配置发布签名。正式版与独立试听版使用不同的应用 ID，书库和偏好各自独立。

正式项目的[主机测试](../../docs/README.md#核对打包与测试结果)覆盖从应用资源经 JNI 实际合成十个音色、切换、失败后保留书签、预取取消、偏好迁移和悬浮播放器。2026-12-16 更新了讯飞三声的周期激励并重新生成 `0.wav`、`1.wav`、`2.wav`。旧试用包保留优化前的引擎。两版对照见[音质诊断报告](../../docs/离线听书音质诊断报告.md)。实际听感、后台和锁屏控制、耗电及长时间连续播放仍需真机验收。详见[听书流程和验收用例](../../docs/离线听书实现方案.md)。

### 正式版分段与真机验证

[原生合成入口](jiyue_tts.c) 一次最多处理 102 个 UTF-16 单元，容量允许时可合并相邻短句，保留各句的回调位置。读法展开后，讯飞和搜狗每次最多处理 192 个音素标签，腾讯最多处理 512 个 token，另受分句数和文本长度限制。超限时引擎缩短区间、重新选择边界并继续合成。[应用层合批规则与实测结果](../../docs/离线听书实现方案.md#分句和合批规则)

2026-12-16 的 `native/jiyue-tts/check.sh` 通过 74 项引擎与资源测试。`native/jiyue-tts/smoke.sh --device` 在 ARM64 手机上验证了十个音色的合成和取消。小燕、云龙和师兄另用同一批三句对话验证了回调起点。测试以独立程序运行，未安装 APK 或通过扬声器播放。

## 独立试听和本地验证文件

早期独立试听版使用 `com.jiyue.reader.offlinepreview`，显示为“极阅·离线试听”。原 APK 和样音保留不变。以下路径均相对于 Git 忽略的 `other/`。原始资源和腾讯导出文件只在重新转换模型或运行原始图对照测试时需要。

| 文件，均相对于 `other/` | 用途 |
|---|---|
| `极阅-十音色离线试用.apk` | 独立调试包，约 80 MiB，未安装到手机 |
| `极阅听书-十音色.zip` | 主机 Java/JNI 输出的十份 WAV，未经剪辑或归一化 |
| `极阅-八音色离线试用.apk` | 保留的旧试用包，约 59 MiB，与十音色包共用试用应用 ID |
| `极阅听书-八音色.zip` | ARM64 手机 JNI 实测的 8 份原始 PCM 封装为 WAV |
| `起点听书资源-7.9.486/` | 原始音色和转换输入 |
| `build/jiyue-tts/android/<ABI>/libjiyue_tts.so` | armeabi-v7a、arm64-v8a、x86、x86_64 库 |
| `build/jiyue-tts/models/*.jyx` 和 `build/jiyue-tts/models/*.jys` | 3 个讯飞和 5 个搜狗模型，合计 53,652,912 字节 |
| `模型导出/voiceai-3.0/{shixiong,shimei}/` | 已授权的本地转换输入，两种采样率的计算图和原始权重，逐文件核对 SHA-256 |
| `build/jiyue-tts/models/*.jyt` | 师兄和师妹各有 16 kHz（10,866,556 字节）和 22.05 kHz（`_22k.jyt`，31,376,188 字节）两份模型。三类引擎共 12 个模型，合计 138,138,400 字节 |
| `build/jiyue-tts/preview-ten-project/` | 旧试用包的独立构建目录，已保留 |

试用 APK 已通过 v2 签名验证。清单仅含前台服务、媒体播放前台服务和通知权限，没有 INTERNET。试用版用于导入本地书籍，在线书源功能不可用，音色面板只列出十个内置音色，男女各五个。模型不压缩，载入时按音色 ID、长度、CRC32、内部说话人 ID 等检查。APK 未打入厂商库、Kokoro、ONNX Runtime 或 sherpa-onnx。四种架构的动态依赖实测均为系统 libc.so 和 libm.so，未发现联网或动态加载库的导入。测试没有向第三方发送正文。

## 十音色主机验证

2026-12-15 构建通过 70 项引擎与资源回归、独立数字规范化测试以及 36 项试用版 Java 测试。两份 JYT1 模型另经 AddressSanitizer 和 UndefinedBehaviorSanitizer 测试，覆盖短句、长段落、金额、取消、损坏输入和非对齐地址。试用 APK 的 SHA-256 为 `88ca824a28823043045f0758d4eef5c532f2ef7489188ea31c1b538a2b1bff17`。

从本地资源目录校验腾讯两个 3.0 压缩包、解包文件、配置和导出张量，检查编码器 407 层及解码器 260 层的输入输出、张量长度和数值。两声的图结构一致，声学权重不同。构建时用 `tx_exports.json` 标识音色和采样率，运行时同时校验 JYT1 头、音色 ID、长度和该音色的 CRC32。改写另一声的文件名或 ID 无法通过加载检查。

十个音色在主机上通过相同的 JNI 程序朗读下文中的两句话。离线识别的十份完整录音均与原文一致，忽略标点。师兄输出 6.208 秒，师妹输出 6.528 秒，两声都收到 26 次回调。这轮主机测试中，打开模型后从调用 speak 到首块回调分别为 87 毫秒、86 毫秒。另一次测试从试用版资源经 `AssetManager` 映射十个模型，用本机 JNI 逐个合成“风吹过山谷，溪水静静流淌。”，检查十份输出各不相同，并测试取消和重新发声。这轮 12 月 15 日的测试只在主机上进行。后续真机结果见[正式版分段与真机验证](#正式版分段与真机验证)。

对两声另测“重庆银行的行长说，今天是2026年12月15日。”，自动识别结果与展开后的中文一致。四组不同语境的“12.50元”与“十二元五角”逐样本一致，但识别器偶尔把师兄的“元”听写成“人”或“院”，也有短句的“角”未被识别。混读已与独立参考波形比对。识别器只用于本地评估，不能据此判定英文、金额发音和原厂音色相似度。

## 早期八音色 ARM64 结果

手机用 `app_process` 在临时目录中执行独立 Java 程序，目录内只有测试 dex、自研库和八份权重。结束后取回 PCM 并清理，未安装应用，也没有更改网络开关。下表记录同一轮 ARM64 实验，首块和总耗时从已经打开模型后调用 speak 起算，包含 Java 回调，不包括加载模型及扬声器播放。

| 音色 | 外部 ID | 模型 | 首块 ms | 合成 ms | 音频 ms | 回调块 | PCM CRC32 十进制 |
|---|---:|---|---:|---:|---:|---:|---:|
| 小燕 | 50001 | xiaoyan.jyx | 22 | 86 | 7990 | 28 | 1559434489 |
| 小张 | 50002 | xiaozhang.jyx | 21 | 92 | 7945 | 27 | 375313695 |
| 一菲 | 50003 | yifei.jyx | 21 | 89 | 7185 | 24 | 3049948237 |
| 云龙 | 10001 | yunlong.jys | 151 | 432 | 6300 | 9 | 2599011116 |
| 诡叔 | 10002 | guishu.jys | 144 | 418 | 6020 | 9 | 3524883005 |
| 嘉林 | 10003 | jialin.jys | 146 | 426 | 6180 | 9 | 1991368649 |
| 铃兰 | 20001 | linglan.jys | 154 | 449 | 6780 | 9 | 3985553460 |
| 雅欣 | 20002 | yaxin.jys | 139 | 418 | 6080 | 9 | 3886461431 |

测试输入为“今天天气很好，我们一起去公园散步。”和“他想了想说，我在这里等你回来。”，中间有换行。八份完整录音经外部离线中文识别回听，忽略标点均与文字一致。讯飞三声手机和电脑输出逐字节一致，搜狗五声最大相差 1 个 PCM16 单位。手机测试在增加讯飞英文重读映射前进行。更新后的主机八声中文 PCM 与之前主机结果逐字节一致。识别工具只用于外部回听。

单独识别第二句时，小张曾被听写为“他想在想说”。其他测试中“小燕”的“石阶”曾识别为“时阶”，“一菲”的“行长”曾识别为“夯长”。三声均将“12.50元”识别为“十二元五角”。自动识别无法区分同音字、声学偏差与识别器错误，也不能证明原音色相似度。中英文混排能合成有声 PCM，英文断音节和重读仍采用近似规则，中文识别器无法可靠判断英文发音。

## 独立推理与播放

- 讯飞 X40 的 IRF 与 DAT 内部说话人依次为 xiaoyan 60020、gangge 65570、yifei 62320。小张使用配置中与其对应的 gangge 权重。两段 DAT 中的 26 个块可无损拆分。转换为 JYX1 时只去除经验证全零的填充，每声 6,118,864 字节。运行时直接访问整数矩阵，三声共用定点激活表。
- 讯飞前端生成 1009 维二值特征，时长网络由两层 256 单元的循环层预测每个音素的五个状态。声学网络读取前 898 项和 11 个状态及时长特征，三层 128 单元的循环层按四帧一组计算 50 维输出。最后不足四帧补零。独立声码器按每帧 5 毫秒、512 点 FFT、清浊音及五段非周期分量生成波形。按清浊音变化分段，每段最多 300 帧，浊音段内平滑基频。早期主机测试中，三声的定点中间输出与独立 NumPy 路径逐项比对，中文和混读试句的最终 PCM 最大相差 1 个单位。
- 搜狗 JYS1 保留原始 int8 和 float32 参数，每声 7,059,264 字节。只在打开时将该音色权重展开至 14,510,032 字节。编码器、时长、潜变量、解码器和声码器都使用本地权重。三种格式均有 16 字节头，含类型、音色编号、长度和载荷 CRC32。检验用于防止损坏和错配。
- 腾讯 JYT1 保留源模型的 FP16 和 FP32 精度，只重排卷积权重。每声的 16 kHz 和 22.05 kHz 模型分别有 5,397,371 和 15,632,987 个参数，按需展开到约 20.6 和 59.6 MiB。C11 路径实现六层自注意力编码器、时长流、潜变量采样、逆向流和三段上采样，独立 NumPy 路径执行原图进行比对。流式解码工作区上限约 8.13 MiB。[声母基频修正](tx_f0.py) 仅在 Python 参考路径中可选，需另行提供声学分析与重合成函数，未接入 C 引擎。
- 前端展开常见日期、数字、百分比和金额，处理常见装饰符、表情和全角英文。讯飞接收词与短语边界提示，腾讯接收词边界提示，搜狗从未标记文本中自行分词，并使用普通话词典和英文发音规则。部分特殊符号、生僻字和超长英文单词仍可能拒读或分段。
- [C 接口](jiyue_tts.h) 通过 `jy_sample_rate` 返回当前模型采样率，接受 0.5 至 2 倍语速和 0 至 4 的增益。PCM 回调可在句界拆分并支持取消，文本范围为相对于提交文本的 UTF-16 左闭右开区间，应用负责映射回[章内原文位置](../../docs/书库与阅读接口.md#听书位置与阅读位置)。讯飞首块 24 帧，后续最多 64 帧。搜狗先计算 10 帧，后续每次最多计算 50 帧，每 10 帧打包为 3200 个样本，首包前置 800 个零，尾包不足时补零。腾讯首块 16 帧，后续每次计算最多 64 帧，每次回调不超过 4096 个样本。
- 正式应用的 `JiyueSpeech` 按需打开音色，切换前释放旧模型。当前批和同章预取批各有一个容量为 12 块的队列，文本、音色、合成倍速均匹配时复用预取结果。通常按 1 至 2 倍合成，播放线程用 WSOLA 补足目标语速与合成速度的差异。支持时按音色设置会话响度增益。[调速与回退规则](../../docs/离线听书实现方案.md#播放中切换倍速)
- 试用版测试覆盖预取、队列满时切换、停止、错误恢复和音色偏好迁移。早期手机测试以独立程序验证了八个音色的合成与首块取消，未安装试用 APK。真实播放、长时间连续性、锁屏、功耗、后台恢复和同说话人盲听仍待验收。

## 重新转换和校验

更新原始模型时，在仓库根目录运行以下命令。额外需要 Python 3.9 至 3.12 和 objdump。已安装构建依赖时可跳过第一条。最后一条对照转换结果检查正式项目的模型、试听、词典表和许可文件，默认只读。

```sh
python3 -m pip install --no-deps --target other/build/jiyue-tts/p1-deps -r native/jiyue-tts/requirements.txt
native/jiyue-tts/build.sh
native/jiyue-tts/check.sh
python3 -B native/jiyue-tts/samples.py
python3 -B native/jiyue-tts/app_assets.py
```

确认需要更新正式构建输入时，运行 `python3 -B native/jiyue-tts/app_assets.py --write`，再重新运行正式项目的测试与构建。独立试听版通过 `native/jiyue-tts/preview.sh` 从正式源码生成，移除联网权限和系统语音入口，输出到 `other/build/app/jiyue-tts/preview/app/build/outputs/apk/debug/app-debug.apk`。

腾讯转换脚本读取 `other/模型导出/voiceai-3.0/`，不加载原厂动态库。授权资源的一次性导出工具保留于此 Mac 的 `other/.local-tools/voiceai/prepare_local.py`，和导出权重一样不纳入 Git 或 APK。如果需要从此版本的原始资源重新生成上述输入，在仓库根目录运行 `PYTHONPATH=native/jiyue-tts:other/build/jiyue-tts/p1-deps python3 -B other/.local-tools/voiceai/prepare_local.py`，然后运行构建脚本。

以下可单独验证讯飞原始 DAT 或输出新 WAV。现有同名 WAV 不会被覆盖。

```sh
python3 -B native/jiyue-tts/catalog.py --check-active
python3 -B native/jiyue-tts/ifly_x40.py
PYTHONPATH=other/build/jiyue-tts/p1-deps python3 -B native/jiyue-tts/x40_reference.py xiaoyan '窗外的雨停了。' other/build/jiyue-tts/小燕测试.wav
```

如需复现实机独立程序的合成测试，以下命令会向已连接的测试手机临时写入测试文件并清理，不安装 APK。

```sh
native/jiyue-tts/smoke.sh --device
python3 -B native/jiyue-tts/samples.py other/build/jiyue-tts/device
```

目录校验与推理验证无法证明模型的转换、使用或分发许可。试用产物仅保存在本机，未对外发布。随包保留 pypinyin、CMUdict 等许可文本。
