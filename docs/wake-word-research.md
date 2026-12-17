# 语音唤醒路线与免费公开方案学习清单（2026-12-17）

## 决定（2026-12-17 下午改定：装离线）
上午用户曾定「离线不用了」，v0.53.123 先把各方案的判定/门控
方法落到在线路线。但现装版一开唤醒就没完没了启动系统识别
又失败，用户改定「可以装进去」「不用在乎包大小，先稳再
优化」：**v0.53.124 起待命层换 sherpa-onnx 离线 KWS**，
只替换待命检测，唤醒后听指令/通话/语音输入仍在线。
- 引擎：官方 JitPack AAR `com.github.k2-fsa.sherpa-onnx:
  sherpa-onnx:v2.0.4`（Kotlin API，arm64 原生库约 37MB，
  abiFilters 只留 arm64；AAR SHA-256
  1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc）。
- 模型打包进 APK（不按需下载，装上就能用）：
  官方 sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20 的
  chunk-16 int8 encoder/joiner + fp32 decoder + tokens，
  约 5.3MB；模型包 SHA-256
  68447f4fbc67e70eee3a93961f36e81e98f47aef73ce7e7ca00885c6cd3616a6。
  仓内形态：三件套 .onnx 存 base64 文本
  `app/wake-kws-model/*.gz.b64`，Gradle 任务 decodeWakeKwsModel
  构建时解码进生成 assets 的 wake-kws/（tokens/keywords 在
  src assets）。原因：推送通道只收 UTF-8 文本，二进制直接
  进仓整包被拒；解码后 SHA-256：encoder.int8
  408bbd74…ae48、decoder 63a22dd6…2c21、joiner.int8
  190d4067…dc1（全值在 OfflineWakeTest 里锁死）。
- 关键词 ppinyin「小欧小欧/小欧同学/小欧」，boosting score
  在 keywords.txt，trigger threshold 由灵敏度三档映射
  （低 0.40/中 0.30/高 0.20），num_trailing_blanks=2，
  命中 reset stream，1 线程 CPU。
- 待命每帧喂模型边听边判，命中直接弹底部窗听指令：
  待命阶段不联网、不启动系统识别器、没有提示音，根治
  在线确认连环启动失败。引擎建不起来（原生库/模型故障）
  才退回旧 VAD+在线确认待命并明说，通知栏重置可重试离线。
- 代价明说：APK 增约 42MB（原生库+模型）；待命常跑小模型
  比纯 VAD 耗电（1 线程，未真机测）；麦克风指示点仍常亮；
  连着喊的指令可能在底部窗起来前说完没听全，喊完词稍停
  再说指令最稳。

## 学了哪些（免费公开方案对照）

| 方案 | 是什么 | 强在哪 | 对 AP2 的结论 |
|---|---|---|---|
| sherpa-onnx KWS（k2-fsa，Apache-2.0） | 流式 Zipformer 小 ASR + beam search 只触发关键词；中文模型 zipformer-zh-en-3M / wenetspeech-3.3M int8；关键词文件 ppinyin 写「小欧」，每词 boosting score + trigger threshold，num_trailing_blanks 词后空白确认，命中 reset stream，tail padding 冲尾 | 中文自定义唤醒词免费里最完整，边听边判不吃首字 | 方法学了（分级阈值/弱命中复核/热词偏置/换流清零）；模型不集成（用户取消离线+AAR/模型哈希未核实不拿 CI 赌） |
| openWakeWord（Apache-2.0） | melspec+embedding+分类器 ONNX，合成语音训自定义词；threshold+trigger_level 连续帧，Silero VAD 并行门控，命中 reset，verifier 说话人复核 | 误触发治理成熟（阈值/连续帧/VAD 门/复核四层） | 学阈值+连续帧复核；英文生态、中文词要自训，不集成 |
| microWakeWord（ESPHome/Home Assistant） | TFLite Micro 流式，probability_cutoff+sliding_window 平滑，manifest 自带验证阈值 | 极低功耗、窗口平滑 | 滑动窗口早已借（WakeVad.Window）；模型英文预置，不集成 |
| Silero VAD / TEN VAD / FunASR FSMN-VAD / WebRTC VAD | 神经/经典 VAD；后处理共识：起始门限高、结束门限低（hysteresis）、hangover 尾巴不切字 | 比纯能量/DSP 特征准 | 学 hangover（v0.53.123 已落）；神经 VAD 要 ONNX 运行时+模型，TEN 还有附加许可条件，暂不集成——现有 DSP 多特征+底噪自适应先用 |
| Android AlwaysOnHotwordDetector / SoundTrigger | DSP 硬件热词，近零功耗 | 功耗最低 | **用不了**：Android 12 起系统 API，只给系统级助手+CAPTURE_AUDIO_HOTWORD 特权权限，第三方应用拿不到（官方文档确认） |
| Android SpeechRecognizer 新 API | EXTRA_BIASING_STRINGS 热词偏置（API 33+）、createOnDeviceSpeechRecognizer 系统离线识别（API 31+）、checkRecognitionSupport 能力探测（API 33+） | 免费、系统自带、不用下模型 | 热词偏置已落（v0.53.123）；系统离线识别未接——中文包在不在没真机验过，且用户已定在线，要接先真机探测再说 |
| Vosk / FunASR Paraformer·SenseVoice / whisper.cpp | 离线 ASR（Vosk 中文小模型约 42MB 可限词表；FunASR 中文强但量化 ONNX 约 230MB；Whisper 非流式） | 离线转写 | 是 ASR 不是唤醒器，体积/延迟都不适合待命层，不集成 |
| Porcupine（Picovoice） | 商业唤醒 SDK | 支持与效果好 | 付费+要 key，用户免费优先无卡，排除 |
| LiveKit/Pipecat 轮次做法 | 全双工打断、轮次检测 | 通话体验 | 早已借（CallBargeIn 全双工打断） |

## AP2 不足（对照后确认的真差距）
1. **判定不分级**：旧版临时文字只要命中（含单个尾音「欧」）
   立刻唤醒，电视/旁人说话闪出的「欧」就是误触发来源；
   成熟方案全是分数+阈值+连续帧/尾空白复核。
2. **没用热词偏置**：确认识别没给「小欧」加分，首字被识别
   启动延迟吃掉时更难补全；sherpa 的 boosting 是标配。
3. **多候选挑得粗**：旧版只在命中候选里取最长，没按可信度
   分级挑（beam 多假设按分取胜才是成熟做法）。
4. **VAD 字间散分**：「小欧」两字间停顿/擦音帧一来攒的分
   立刻衰减，没有 Silero/TEN 的 hangover 尾巴。
5. **结构性差距（在线路线改不掉）**：sherpa/openWakeWord 是
   流式边听边判，音频从第一个字就在模型里；AP2 是 VAD 触发
   后才启动系统识别，启动延迟吃首字只能靠尾音形态兜底。
   系统识别也不给注入预触发音频（无 pre-roll 接口）。
   这条只有集成离线 KWS 才能根治，用户已取消，不假装解决。
6. **没真机数据闭环**：阈值全是经验值，没有误触发/漏触发
   计数统计来调参（成熟方案靠 FAR/FRR 数据调 threshold）。

## 怎么改（v0.53.123 本地已落，未构建未装机验收）
1. `WakeWordMatcher.score()` 分级：原字 1.00 / 连说两遍 0.95 /
   尾音带指令 0.80（强命中，临时文字即唤醒）/ 只剩尾音 0.55
   （弱命中）/ 同音单次·句中 0。
2. `WakeHitGate` 弱命中复核：连续两次临时文字弱命中、或最终
   结果弱命中才唤醒，中间断掉重数；每轮确认/重试换流 reset。
   强命中速度不变，真喊尾音最终结果照常唤醒不挡人。
3. 确认识别加 `EXTRA_BIASING_STRINGS`（API 33+，不支持的引擎
   自动忽略）：只在唤醒确认轮偏置「小欧/小欧小欧/小欧同学」，
   指令识别不加免带偏。
4. `bestCandidate()` 多候选先比命中分、分同取更长。
5. `WakeVad.Window` 加 hangover：像人声帧补满 6 帧（120ms），
   静默帧先消耗 hangover 再衰减，字间停顿不散分；敲击单帧
   分小，hangover 过后照样散光，稳态环境声仍不触发（单测覆盖）。
6. 新增单测：分级/复核门/多候选（WakeReviewFixTest）、
   hangover（WakeVadTest）。

## 离线落地后待真机调
boosting/threshold 先按官方默认附近（中档 0.30），真机看
漏唤醒/误唤醒再调 OfflineWake.thresholdFor 一处；耗电看
一晚待命掉电；连喊指令听不全就考虑命中后预录/指令预听。

## 现行路线（v0.53.124）
1. 待命主路离线 KWS（`voice/OfflineWake.kt`）：20ms 帧直喂
   流式模型，命中弹底部窗；屏蔽期不喂帧并清流。
2. 离线引擎故障才退回旧待命：本机 VAD 门控（`voice/WakeVad.kt`）
   +系统在线确认识别（按网络选引擎、失败冷却换家、语言
   12/13 放宽、热词偏置、分级判定/弱命中复核）。
3. 唤醒后听指令走底部窗在线识别；断网时唤醒本身可用，
   指令识别明说没网。
4. 通话全双工打断（`voice/CallBargeIn.kt`）不变。

## 验收（真机，构建后）
- 开唤醒后不再没完没了启动识别/响提示音，通知显示离线待命；
- 正常喊「小欧小欧/小欧同学」底部胶囊弹出接着听指令；
  连着喊指令听不全的程度要反馈；
- 电视/旁人/放歌环境误唤醒次数；小声/远处漏唤醒次数
  （据此调 threshold 三档）；
- 断网喊能唤醒（指令识别明说没网）；通话中待命让开、
  挂断恢复；答完马上再喊能唤醒；
- 一晚待命耗电；灵敏度低/中/高切换约 2 秒生效。

## v0.53.125 继续改进（本地，未构建未装机）
对照三份外部建议逐条吸收/说明：
- **已有的不重复做**：依赖固定版本 v2.0.4（不跟 latest，
  升级单独一版真机验）；abiFilters 只留 arm64-v8a；
  JitPack 是官方 Android 路线，Maven Central 只有第三方
  封装（未核实不换），JitPack 挂了的备选是官方 GitHub
  Release AAR 本地 vendoring（哈希见上），不临时改未知源。
- **每词分级阈值**：单个「小欧」短词+重叠前缀，阈值恒比
  长形高 0.15；三档灵敏度各一份关键词文件
  （keywords-low/mid/high.txt，每行 #每词阈值），单测锁
  文件与代码映射一致。num_trailing_blanks 保持 2：
  官方提示重叠词可加大到 8，但会拖慢连喊指令触发，
  先靠单字高阈值收紧，等真机误/漏数据再定。
- **引擎先建后换**：改灵敏度旧引擎继续听、新引擎后台建
  好原子换上，建失败旧引擎照常；不再先释放旧的留聋窗。
  ensure 快路径不抢锁；喂帧样本缓冲复用不每帧分配。
- **VAD 把关+前置缓冲**：WakeVad.Gate 静默/稳态噪声不喂
  模型（省电少误触发），有人声开门先补喂环形缓冲
  （PreRollRing 固定 30 帧约 600ms，满覆盖最旧）不吃
  首字，人声停后 900ms 尾巴继续喂真帧给词后空白确认，
  关门清流防远隔声音拼词。门槛故意宽（概率 0.35），
  真假仍由模型判。
- **新旧切换开关**：设置→权限唤醒区「离线唤醒（新）」
  开关，关了约 2 秒切回旧在线待命，离线异常一键对比。
- **触发数据三计数落盘**：离线已唤醒/防重复压掉/退回
  在线次数+上次命中时间与词，设置页显示，调阈值看真数。
- **退回防死循环**：离线连续失败重试指数退避
  10→20→40→60 分钟封顶，建成/命中/重置清零；
  命中防重复窗 1.2 秒（refractory）。
- **唤醒提示音**：默认关（用户被提示音连环响折腾过），
  设置可开，离线命中短响一声知道听见了。
- **明确不做（等真机数据）**：chunk-8 模型（延迟 160ms
  但精度通常更低，无数据不换）、说话人 verifier（要
  录音训练）、神经 VAD 替换 DSP 门（多一个模型收益未证）、
  语音增强前置（有报告称伤 KWS 召回）。
本地验证：WakeVad+OfflineWake 纯逻辑实编实跑断言全过
（防重复窗/把关门/环形缓冲/退避/三档阈值文件与词表）；
WakeService/Data/MainActivity 编译检查报错全是本地缺
依赖级联，新符号零报错；整仓等 CI，不能冒充通过。
装机验：静默久待不误唤醒、正常喊不吃首字、改灵敏度
不断听、关离线开关切在线、提示音开关、计数增长、
一晚耗电对比。

## 2026-12-17 照官方最佳方案再收紧（本地，未构建未装机）
用户要求语音唤醒照最好方案搞定，复查 sherpa-onnx 官方
KWS 文档与当前实现，改 3 处（上节「保持 2」作废）：
- **num_trailing_blanks 2→8**：官方文档明确说关键词有
  重叠 token 时应加大（如 8）。「小欧」是两个长形的前缀，
  2 时喊长形可能在第一个「小欧」处抢先触发，把后半截
  留给指令识别听成指令；8 等词后空白够多再定，触发
  稍晚换判定稳。单测锁死 8 防改回。
- **把关门跟灵敏度走 + fail-open**：原门固定概率 0.35/
  rms 90，高灵敏度档小声喊仍可能被门挡在模型外。
  现低/中/高门槛 0.45/0.35/0.25、rms 110/90/60；
  另持续约 100ms 够响且特征不完全不像人声时就算概率
  没过线也开门补喂模型判（单帧敲击撑不满不开）。
  手写 DSP 特征在某些麦/ROM 上系统性偏科，不能一票
  否决模型；电视/音乐会多喂，误唤醒仍由 KWS 阈值把关，
  代价只是多耗电。单测覆盖高档小声开门/中档不开/
  fail-open 第 5 帧开/敲击不开。
- **录音缓冲约 200ms→400ms、模型线程 1→2**（官方
  Python API 默认 2 线程）：模型按 chunk 解码、线程被
  调度卡一下时小缓冲溢出丢帧，唤醒词缺一块就判不出；
  门开着才真跑模型，静默不喂，耗电影响有限。
明确不做及理由：连续喂帧不设门（官方演示做法，但待命
常驻耗电与误触发面更大，fail-open 已堵住装聋主因）；
待命加 AEC/NS/AGC 音效（通话打断在用，但待命源已按
ROM 实测选 MIC，NS/AGC 有伤 KWS 召回的报告，无真机
数据不叠）；chunk-8 换模型、说话人 verifier、神经 VAD
同上节。连喊指令首字仍可能被底部窗启动吃掉一截：
系统 SpeechRecognizer 不接受注入预录音频，环形缓冲
救不了这一段，只能靠命中后立刻起窗，真机反馈再定。
本地验证：WakeVad+OfflineWake+OfflineWakeTest 实编
实跑 8 项全过；整仓编译等 CI，真机验收同上节清单，
另加：喊长形不抢先触发、单个小欧仍能唤醒、高灵敏度
小声喊、电视持续声误唤醒次数。
