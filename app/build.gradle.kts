plugins{id("com.android.application");id("org.jetbrains.kotlin.android");id("org.jetbrains.kotlin.plugin.compose")}
android{namespace="com.xlm.aperiolite";compileSdk=35
 defaultConfig{applicationId="com.xlm.aperiolite";minSdk=28;targetSdk=34;versionCode=105;versionName="0.53.30"
  ndk{abiFilters+="arm64-v8a"}
  // 只留中文+英文资源，砍掉各依赖库自带的其他语言包，减小包体积
  resConfigs("zh","en")}
 buildTypes{release{
   // 正式包开代码混淆压缩+无用资源删除；保留规则见 proguard-rules.pro
   // （本地模型 JNI/OCR/Shizuku 反射不能被混淆掉）。调试包不变。
   isMinifyEnabled=true;isShrinkResources=true
   proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),
     "proguard-rules.pro")}}
 compileOptions{sourceCompatibility=JavaVersion.VERSION_17;targetCompatibility=JavaVersion.VERSION_17}
 buildFeatures{compose=true}
 packaging{jniLibs{useLegacyPackaging=true}
  resources{excludes+=setOf("META-INF/*.version","META-INF/LICENSE*",
   "META-INF/NOTICE*","META-INF/DEPENDENCIES")}}}
kotlin{compilerOptions{jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)}}
dependencies{
 implementation(platform("androidx.compose:compose-bom:2025.02.00"))
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation("androidx.core:core-ktx:1.15.0")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.ui:ui")
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 implementation("net.ladenthin:llama-android:6.0.0")
 implementation("androidx.browser:browser:1.8.0")
 implementation("com.google.zxing:core:3.5.3")
 implementation("com.journeyapps:zxing-android-embedded:4.3.0")
 implementation("dev.rikka.shizuku:api:13.1.5")
 implementation("dev.rikka.shizuku:provider:13.1.5")
 // 圈选翻译本机 OCR（模型打包进应用，离线识别，图片不上传）
 // 只用中文识别器（自带英文识别），不再打包拉丁模型，省一份 OCR 模型体积；
 // 中文包已传递依赖识别公共库，TextRecognition 类照常可用
 implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
