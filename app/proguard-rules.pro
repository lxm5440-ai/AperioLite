# AP2 正式包保留规则：只 keep 真正被反射/JNI/清单引用的入口，
# 其余放开混淆裁剪（以前全量 keep 应用包，混淆基本白开）。
# 注意：交付一直是 debug 包，release 混淆未真机验过；首次发 release
# 前须装机验唤醒/OCR/Shizuku/本地模型/小组件/无障碍。

# 本地模型 llama.cpp JNI（native 方法名不能改）
-keep class net.ladenthin.llama.** { *; }

# 离线唤醒 sherpa-onnx JNI（native 方法名/配置字段不能改）
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Shizuku：通道里反射调 rikka.shizuku.Shizuku，只 keep 这个入口类；
# provider 在库清单声明，AAPT2 生成规则会保留
-keep class rikka.shizuku.Shizuku { *; }

# LaMa 本地修复 LiteRT：反射按类名调 Interpreter，
# 混淆改名会让 Class.forName 找不到、降级误报没库
-keep class org.tensorflow.lite.** { *; }

# ML Kit / ZXing / Compose / WorkManager 自带 consumer rules，
# 不再手动整包 keep（以前双重全 keep 白增体积）

# 应用自身清单组件（Activity/Service/Receiver/小组件）
-keep class com.xlm.aperiolite.core.PermissionBootReceiver { *; }
-keep class com.xlm.aperiolite.tools.AlarmReceiver { *; }
-keep class com.xlm.aperiolite.tools.ApAccessibilityService { *; }
-keep class com.xlm.aperiolite.tools.ApNotificationListener { *; }
-keep class com.xlm.aperiolite.tools.NodeTaskReceiver { *; }
-keep class com.xlm.aperiolite.tools.WorkflowBootReceiver { *; }
-keep class com.xlm.aperiolite.tools.WorkflowReceiver { *; }
-keep class com.xlm.aperiolite.ui.CircleAssistantService { *; }
-keep class com.xlm.aperiolite.ui.CircleAssistantSessionService { *; }
-keep class com.xlm.aperiolite.ui.CircleRecognitionService { *; }
-keep class com.xlm.aperiolite.ui.CircleTranslateService { *; }
-keep class com.xlm.aperiolite.ui.DesktopWidget { *; }
-keep class com.xlm.aperiolite.ui.FloatingDotService { *; }
-keep class com.xlm.aperiolite.ui.GeneralBrowserActivity { *; }
-keep class com.xlm.aperiolite.ui.MainActivity { *; }
-keep class com.xlm.aperiolite.ui.MuseBrowserActivity { *; }
-keep class com.xlm.aperiolite.ui.PortraitCaptureActivity { *; }
-keep class com.xlm.aperiolite.ui.VirtualScreenService { *; }
-keep class com.xlm.aperiolite.ui.WidgetInputActivity { *; }
-keep class com.xlm.aperiolite.voice.CallKeepAliveService { *; }
-keep class com.xlm.aperiolite.voice.WakeService { *; }

# AutoBackupWorker 由 WorkManager 按类名实例化
-keep class com.xlm.aperiolite.backup.AutoBackupWorker { *; }

-keepattributes Signature, InnerClasses, EnclosingMethod

# OkHttp 可选平台类缺失警告：只豁免已知的可选依赖，
# 不再 -dontwarn okhttp3.** 整包吞掉真缺类
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn okhttp3.internal.platform.**
