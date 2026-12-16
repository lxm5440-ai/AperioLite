# 语音唤醒前沿技术调研与 AP2 路线（2026-12-16）

## 现状问题
AP2 待命是「音量门限 → 系统联网识别确认唤醒词」。缺点：每句人声
（电视、旁人聊天）都把音频送去系统识别，隐私/流量/延迟都吃亏，
网络差就「喊了没反应」，识别提示音还会连环响。

## 前沿方案对比（查证于 2026-12-16）
| 方案 | 原理 | 中文 | 体积/许可 | 结论 |
|---|---|---|---|---|
| sherpa-onnx KWS | 开放词表关键词识别：3M 参数 Zipformer 小 ASR + 束搜索，只解码给定关键词；每词可调 boosting score（易触发度）与 trigger threshold（声学概率门限） | 有中文/中英模型：`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`、`...-wenetspeech-3.3M-2024-01-01`（fp32/int8） | Apache-2.0，Android 有 Kotlin API 与预构建 APK | **首选**：不用训练、改关键词文件就能换唤醒词，中文现成 |
| openWakeWord | 三段式：mel 谱 → 语音嵌入 → 关键词分类器，共享前两段 | 官方只支持英文唤醒词，中文要自训分类器 | 代码 Apache-2.0，预训练模型 CC BY-NC-SA（非商用）；三模型约 2.5MB | 不适合中文「小欧小欧」 |
| microWakeWord | int8 TFLite 小模型（约 61KB）+ TFLite Micro 前端（mel/噪声抑制/PCAN），滑动窗口概率+cutoff | 每词一个自训模型，要录样本+训练管线 | 模型多为 CC BY-NC；Android 移植要 vendoring C 前端（Home Assistant Companion 已有先例） | 极省电但训练/移植成本高 |
| Silero VAD | 神经 VAD，32ms 帧输出人声概率，约 0.3M 参数/1.2~2.2MB | 语言无关 | MIT，要 ONNX/LiteRT 运行时 | 只分人声/非人声，不能认唤醒词；可作第一级门控 |
| Picovoice Porcupine 等商用 SDK | 闭源引擎+每词模型 | 支持中文 | 收费/授权 | 用户无卡、免费优先，不用 |

来源：sherpa-onnx KWS 文档 https://k2-fsa.github.io/sherpa/onnx/kws/index.html ；
Home Assistant 唤醒说明 https://www.home-assistant.io/voice_control/about_wake_word ；
Android 前台服务后台启动限制
https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start

## 本版已借鉴落地的（v0.53.77 本地，未构建）
级联结构先行，零新依赖、零新权限：
1. **第一级本机 VAD 门控**（`voice/WakeVad.kt`）：借 Silero/microWakeWord
   的「概率+滑动窗口」思路，用便宜 DSP 特征近似——人声频带能量占比
   （Goertzel 250~3000Hz vs 100/6000Hz）、过零率、峰值因数软评分出
   0..1 人声概率，滑动窗口持续像人声才进第二级确认识别。敲击、电流
   声、低频轰鸣够响也不再启动联网识别。合成信号验证：人声谐波
   p=1.0，60Hz 轰鸣 p≤0.45（封顶），7kHz 纯音 p≤0.35（封顶），
   单脉冲敲击 p≤0.35（封顶）。
2. **音频源改 VOICE_RECOGNITION 优先、MIC 兜底**：系统为识别调校的
   通路，前沿 Android 移植都走识别通路而非裸 MIC。
3. 既有：唤醒词收紧判定（WakeWordMatcher）、提示音屏蔽/静音、误触发
   指数退避、Android 14 前台服务失败恢复通知、全屏通知检测、暂停按钮。

## 下一步：sherpa-onnx 离线 KWS（需用户点头再做，要加原生库+模型）
- 集成：sherpa-onnx Android AAR（arm64）+ 中英 3M int8 模型按需下载
  （同本地模型套路，不进 APK 或只进 int8 小模型），下载校验哈希。
- 关键词文件（ppinyin 令牌，`sherpa-onnx-cli text2token` 生成）：
  `x iǎo ōu x iǎo ōu :2.0 #0.35 @小欧小欧`
  boosting/threshold 按真机误触发/漏检调：误触发多就升 threshold，
  喊了没反应就升 boosting 或降 threshold。
- 架构：待命 AudioRecord 帧直接喂 KeywordSpotter（本机、离线、不送
  音频出去）；命中后才起系统识别听指令（或后续接 sherpa 流式 ASR）。
  模型没下/加载失败自动退回现 VAD+系统识别确认，不装聋。
- 验收指标（真机）：安静/放歌/电视各 1 小时误触发次数（目标 ≤1 次/小时）、
  正常音量 1 米/3 米各喊 20 次命中率、喊完到胶囊弹出延迟、
  待命 1 小时耗电。达标再把离线 KWS 设为默认。
- 注意：Android 14+ 麦克风前台服务不能从后台/开机广播新建
  （while-in-use 权限），必须用户在前台开启后常驻；现实现已按此处理
  （失败发恢复通知，不崩）。
