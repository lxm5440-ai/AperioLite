// 注意：构建脚本里不能写 java.util.* 全限定名——Kotlin DSL 的
// java 是 Gradle 扩展访问器，会遮蔽 java 包，报 Unresolved
// reference: util（v0.53.125 CI 踩过）。JDK 类一律顶部 import 后用短名。
import java.util.Base64
import java.util.zip.GZIPInputStream
plugins{id("com.android.application");id("org.jetbrains.kotlin.android");id("org.jetbrains.kotlin.plugin.compose");id("io.github.takahirom.roborazzi")}
android{namespace="com.xlm.aperiolite";compileSdk=35
 defaultConfig{applicationId="com.xlm.aperiolite";minSdk=28;targetSdk=34
  // 侧载无影响；上架前升 35 须真机过一遍 edge-to-edge 与前台服务类型，不盲升
  // 注意：versionCode/versionName 绝不能跟在 // 注释后面，会被整行吞掉（v0.53.113 踩过）
  versionCode = 383
  versionName = "0.57.116"
  // 只留中文+英文资源，砍掉各依赖库自带的其他语言包，减小包体积。
  // 注意：localeFilters 是 AGP 8.8 才有的 DSL，本仓 AGP 8.7.2+Gradle 8.9 用了 CI 直接失败
  //（v0.53.114 踩过）；升级 AGP 须连 Gradle 一起升（8.8 要 Gradle 8.10.2+），到时再换 localeFilters。
  resConfigs("zh","en")
  // 取舍：本地模型 .so 只有 arm64，真机够用；x86_64 模拟器装不上，调试用真机
  ndk{abiFilters+="arm64-v8a"}
  // 一键连接器公开 OAuth Client ID（从 GitHub Actions Secrets 注入，不含任何 client_secret）
  fun escapeBuildConfig(raw: String) = raw.trim().replace("\\", "\\\\").replace("\"", "\\\"")
  buildConfigField("String", "GITHUB_OAUTH_CLIENT_ID", "\"${escapeBuildConfig(System.getenv("GITHUB_OAUTH_CLIENT_ID").orEmpty())}\"")
  buildConfigField("String", "GMAIL_OAUTH_CLIENT_ID", "\"${escapeBuildConfig(System.getenv("GMAIL_OAUTH_CLIENT_ID").orEmpty())}\"")
  buildConfigField("String", "OUTLOOK_OAUTH_CLIENT_ID", "\"${escapeBuildConfig(System.getenv("OUTLOOK_OAUTH_CLIENT_ID").orEmpty())}\"")
 }
 signingConfigs{create("release"){
  val ks=System.getenv("SIGNING_KEYSTORE_PATH")
  if(!ks.isNullOrBlank()){
   storeFile=file(ks)
   storePassword=System.getenv("SIGNING_STORE_PASSWORD")
   keyAlias=System.getenv("SIGNING_KEY_ALIAS")
   keyPassword=System.getenv("SIGNING_KEY_PASSWORD")
  }
 }}
 buildTypes{debug{
   // 交付包一直是 assembleDebug+固定重签：debuggable=true 会让
   // ART 走解释/JIT 慢路、Compose 界面明显发涩且吃不到高刷。
   // 自用包关调试标志（崩溃靠应用内 CrashLog，不靠调试器）；
   // 单测/Robolectric 不受影响。真要连调试器临时改回 true。
   isDebuggable=false}
  release{
   if(!System.getenv("SIGNING_KEYSTORE_PATH").isNullOrBlank()) signingConfig=signingConfigs.getByName("release")
   // 正式包开代码混淆压缩+无用资源删除；保留规则见 proguard-rules.pro
   // （本地模型 JNI/OCR/Shizuku 反射不能被混淆掉）。调试包不变。
   isMinifyEnabled=true;isShrinkResources=true
   proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),
     "proguard-rules.pro")}}
 compileOptions{sourceCompatibility=JavaVersion.VERSION_17;targetCompatibility=JavaVersion.VERSION_17}
 buildFeatures{compose=true;buildConfig=true}
 // lint 基线锁增量（2026-12-22 评审）：19 处旧错进基线后
 // 新错才拦 CI。基线文件不存在时不启用（本机无 Gradle，
 // 首次由 CI 跑 updateLintBaseline 生成并提交 app/lint-baseline.xml，
 // 生成前先看 19 错，权限/API 类直接修不进基线）
 lint{
  if(file("lint-baseline.xml").exists()){
   baseline=file("lint-baseline.xml");abortOnError=true
  } else {
   abortOnError=false
  }
 }
 // Roborazzi/Robolectric 截图测试跑在 JVM 单测里：要真资源与
 // 硬件 PixelCopy 渲染才像真机；test 依赖不进 APK、不增包体积。
 testOptions{unitTests{isIncludeAndroidResources=true
  all{it.systemProperty("robolectric.pixelCopyRenderMode","hardware")}}}
 packaging{jniLibs{useLegacyPackaging=true} // 取舍：llama JNI 靠解压 .so 加载，关掉可能本地模型起不来；代价是占空间/启动稍慢
  resources{excludes+=setOf("META-INF/*.version","META-INF/LICENSE*",
   "META-INF/NOTICE*","META-INF/DEPENDENCIES")}}}
kotlin{compilerOptions{jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)}}
// 离线唤醒模型三件套在仓里存 gzip+base64 文本
//（app/wake-kws-model/*.gz.b64），构建时解码进生成 assets 的
// wake-kws/，与 tokens/keywords 同目录打包。
// 原因：本仓推送通道只收 UTF-8 文本且请求体有大小上限，二进制
// .onnx 直接进仓会被整包拒绝、纯 base64 整包推又超限（413）；
// gzip+base64 解码后与官方模型逐字节一致（SHA-256 见
// docs/wake-word-research.md），不依赖 CI 联网下载模型。
val wakeKwsModelDir=layout.projectDirectory.dir("wake-kws-model")
val wakeKwsGenDir=layout.buildDirectory.dir("generated/wakeKwsAssets")
val decodeWakeKwsModel by tasks.registering{
 inputs.dir(wakeKwsModelDir);outputs.dir(wakeKwsGenDir)
 doLast{
  val out=wakeKwsGenDir.get().dir("wake-kws").asFile;out.mkdirs()
  for(name in listOf("encoder.int8.onnx","decoder.onnx","joiner.int8.onnx")){
   val b64=wakeKwsModelDir.file("$name.gz.b64").asFile.readText()
    .replace("\\s".toRegex(),"")
   val gz=Base64.getDecoder().decode(b64)
   GZIPInputStream(gz.inputStream()).use{input->
    out.resolve(name).outputStream().use{input.copyTo(it)}
   }
  }
 }
}
android{sourceSets{getByName("main"){assets.srcDir(wakeKwsGenDir)}}}
tasks.named("preBuild"){dependsOn(decodeWakeKwsModel)}
dependencies{
 implementation(platform("androidx.compose:compose-bom:2025.02.00"))
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation("androidx.core:core-ktx:1.15.0")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.ui:ui")
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 implementation("org.apache.commons:commons-compress:1.27.1") // bsdiff4/BZip2 delta patch decoder
 // 协程/StateFlow（技术点 4）：以前只靠 Compose/Work
 // 传递依赖带进来，版本随上游漂移且没声明就用
 // （delay 已在用）。显式声明固定 1.7.3，与现有
 // 传递版本一致不升大版；Stop/ToolProgress 状态流、
 // TaskFlow 取消级联都走它。
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
 implementation("net.ladenthin:llama-android:6.0.0")
 implementation("androidx.browser:browser:1.8.0")
 // Gmail 原生授权（AuthorizationClient）：按包名+签名指纹识别 Android 客户端，
 // 不走浏览器自定义 scheme 重定向，避开 Google 400 invalid_request（custom URI scheme 未启用）。
 implementation("com.google.android.gms:play-services-auth:21.4.0")
 implementation("com.google.zxing:core:3.5.3")
 implementation("com.journeyapps:zxing-android-embedded:4.3.0")
 implementation("dev.rikka.shizuku:api:13.1.5")
 implementation("dev.rikka.shizuku:provider:13.1.5")
 // 圈选翻译本机 OCR（模型打包进应用，离线识别，图片不上传）
 // 只用中文识别器（自带英文识别），不再打包拉丁模型，省一份 OCR 模型体积；
 // 中文包已传递依赖识别公共库，TextRecognition 类照常可用
 implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
 // 单张人物照片前景分割：提取透明轮廓供悬浮光点使用（模型随 APK 捆绑）。
 implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
 // LaMa 本地修复推理库：只用 Interpreter API（CPU），
 // 不加 litert-gpu（GPU 库再多约几 MB，512 裁剪区 CPU
 // 够用、真机待验）；本包只打 arm64-v8a 不带其它 ABI。
 // 版本别升回 2.4.1：它带 Kotlin 2.4 元数据，本仓
 // Kotlin 2.1.21 编译器读不了，v178 CI 已因此失败。
 // 1.4.0 是 Interpreter 专用线，minSdk 26，本包 28 够。
 // 代码只反射调 org.tensorflow.lite.Interpreter，
 // 不直接 import，所以用 runtimeOnly 隔离编译类路径：
 // 编译器不读推理库元数据，运行时类和原生库仍进 APK。
 // 旧 org.tensorflow:tensorflow-lite 不用，两者绝不能同包
 // （同名 org.tensorflow.lite 类重复）；现有依赖里没有
 // tensorflow-lite 声明，ML Kit 走自带识别库不声明它，
 // 若 CI 报 duplicate class，先查传递依赖再 exclude，
 // 不要把两个推理库一起留。模型不进包，按需下载/导入。
 runtimeOnly("com.google.ai.edge.litert:litert:1.4.0")
 // 自动备份后台周期任务：长期不开应用也到期备份，打开应用检查只作兜底
 implementation("androidx.work:work-runtime-ktx:2.10.0")
 // 离线唤醒 sherpa-onnx（官方 JitPack AAR，含 arm64 原生库；
 // 模型 base64 存仓、构建解码进 assets 打包。用户 2026-12-17 改定装入，
 // 包大小先不管、先稳再优化）
 // 固定版本不跟 latest：升级须单独一版真机验唤醒，
 // AAR 校验值记 docs/wake-word-research.md
 implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.4")
 // 内置 Tailscale tsnet Funnel AAR（由 tools/build_tsnet_aar.sh / CI 自动产出至 app/libs/ap_tsnet.aar）
 implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
 testImplementation("junit:junit:4.13.2")
 // 本地单测（testDebugUnitTest）在普通 JVM 上跑，android.jar 里的
 // org.json 只是桩、调用即报 not mocked；真机/APK 里 org.json 是
 // 系统自带，所以只加 testImplementation 补单测运行时，绝不加
 // implementation（会与系统类重复打包）。test 依赖不进 APK。
 testImplementation("org.json:json:20240303")
 // Roborazzi 1.59.0（1.82 metadata2.3 与 Kotlin2.1 不兼容，降版）：Compose 界面在电脑 JVM 里截图，
 // record/compare/verify 三任务由插件生成；参考图只落 build
 // 目录由 CI artifact 带回，本仓推送通道只收文本不存 PNG 金图，
 // 有金图前不把 verify 设成硬门（见 docs/roborazzi.md）。
 testImplementation("org.robolectric:robolectric:4.14.1")
 testImplementation("io.github.takahirom.roborazzi:roborazzi:1.59.0")
 testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.59.0")
 testImplementation("androidx.compose.ui:ui-test-junit4")
}

// Robolectric 的 android-all 包默认在测试运行时自己联网下载，
// 不走 Gradle 缓存/代理：CI 代理 403 时 93 个 Robolectric
// 单测全挂（2026-12-23 v180 Build #216）。改成普通 Gradle
// 依赖下载（进 setup-gradle 缓存、带重试），Sync 到本地目录，
// 测试 JVM 离线读它，运行时零联网。版本与 Robolectric 4.14.1
// 对 sdk35 的要求一致（15-robolectric-12650502-i7），升
// Robolectric 或改 @Config sdk 时必须同步改这里。
val robolectricRuntime by configurations.creating{
 isTransitive=false;isCanBeConsumed=false}
dependencies{
 add("robolectricRuntime",
  "org.robolectric:android-all-instrumented:15-robolectric-12650502-i7")}
val robolectricJarDir=layout.buildDirectory.dir("robolectric-deps")
val stageRobolectricRuntime by tasks.registering(Sync::class){
 from(robolectricRuntime);into(robolectricJarDir)}

// CI 失败定位：单测失败时把失败类/方法发成 GitHub 注解，
// 公开 API 可读，不必登录看日志（v169 两单测失败定位用）
tasks.withType<Test>().configureEach {
    dependsOn(stageRobolectricRuntime)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir",
        robolectricJarDir.get().asFile.absolutePath)
    ignoreFailures = true
    doLast {
        var failed = 0
        val dir = layout.buildDirectory
            .dir("test-results/$name").get().asFile
        dir.listFiles { f -> f.extension == "xml" }?.forEach { f ->
            val text = f.readText()
            Regex("""<testcase name="([^"]+)" classname="([^"]+)"[^>]*>(.*?)</testcase>""",
                RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { m ->
                val body = m.groupValues[3]
                if ("<failure" in body || "<error" in body) {
                    val msg = body.replace(Regex("<[^>]+>"), " ")
                        .replace(Regex("\\s+"), " ").trim()
                        .take(500).replace("%", "%25")
                        .replace("\n", "%0A")
                    failed++
                    println("::error title=" + m.groupValues[2] +
                        "." + m.groupValues[1] + "::" + msg)
                }
            }
        }
        if (failed > 0) throw GradleException(
            "unit tests failed: " + failed)
    }
}
