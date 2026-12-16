# AP2 正式包保留规则：反射/JNI 入口不能被 R8 混淆或删除
# 本地模型 llama.cpp JNI
-keep class net.ladenthin.llama.** { *; }
# ML Kit OCR（模型与识别器靠类名注册）
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text.** { *; }
# Shizuku：provider 在清单声明，通道里反射调 rikka.shizuku.Shizuku
-keep class rikka.shizuku.** { *; }
# ZXing 扫码
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
# 应用自身被清单/反射引用的服务与接收器
-keep class com.xlm.aperiolite.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
