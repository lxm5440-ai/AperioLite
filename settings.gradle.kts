pluginManagement{repositories{google();mavenCentral();gradlePluginPortal()}}
// sherpa-onnx 官方 Android 依赖只走 JitPack（Maven Central
// 只有第三方封装，未核实不换）。JitPack 挂了的备选：官方
// GitHub Release 的 AAR 本地 vendoring，版本与校验值见
// docs/wake-word-research.md，不临时改仓库赌未知源。
dependencyResolutionManagement{repositories{google();mavenCentral();maven{url=uri("https://jitpack.io")}}}
rootProject.name="AP2"
include(":app")
