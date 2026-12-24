# Baseline Profile（启动预编译清单）评估 — 2026-12-24

只评估，不建模块、不加依赖。结论先行：**值得做，但排在正确性
攒批之后；做法是真机一次性录制、生成文件进仓，CI 不跑设备。**
预期收益中等（冷启动与首滑），不是质变；最大约束是本仓只打
arm64，CI 的 x86 模拟器录不了，必须用 S20 Ultra 真机录。

## 一、现状核查（2026-12-24 实读）

| 项 | 现状 |
|---|---|
| 模块结构 | `settings.gradle.kts` 只 `include(":app")`，单模块；无 `androidTest` 源码集（只有 `main`/`test`） |
| 构建版本 | AGP 8.7.2、Kotlin 2.1.21、Gradle 8.9（CI 指定）、JDK 17 |
| 交付形态 | CI 跑 `:app:assembleDebug`，`debug{ isDebuggable=false }`，固定签名本地重签后侧载 |
| release | `isMinifyEnabled=true` + `isShrinkResources=true`（混淆压缩+删无用资源），但当前不交付 release 包 |
| ABI | `ndk{ abiFilters += "arm64-v8a" }`，只打 arm64 一个 |
| SDK | minSdk 28、targetSdk 34、compileSdk 35 |
| profileinstaller | `app/build.gradle.kts` **未显式声明** `androidx.profileinstaller`；仓内无 `baseline-prof.txt`、无 `src/main/baselineProfiles/`、无 benchmark（性能测试）相关代码 |
| CI | `.github/workflows/build.yml`：ubuntu 上跑单测、lint（不挡构建）、Roborazzi 截图、assembleDebug；**无模拟器/真机步骤** |
| 界面栈 | Compose（BOM 2025.02.00）+ Material3，`ui/MainActivity.kt` 为入口 |

注：profileinstaller 是否被现有依赖传递带入，未跑 Gradle 无法
确认（本次不跑构建）；即便传递带入，没有应用自己的 profile
文件时，它也只能装各依赖库自带的那份（见下）。

## 二、它是什么、收益在哪

Baseline Profile 是一份「这些类/方法启动时就会用到」的清单，
打包进 APK（`assets/dexopt/baseline.prof`）。安装后 ART
（安卓运行时）按清单提前 AOT 编译（装时编译成机器码），
不用等运行时 JIT（边跑边编译）慢慢热身。

- **冷启动**：进程被杀后点开到首帧、输入框可用的时间缩短。
  谷歌官方口径是采用后冷启动常见改善约三成量级；AP 的
  实际数字没测过，只能当上限参考，**不承诺**。AP 有唤醒
  待命、进程常驻，冷启动不是每天高频路径，这块收益打折。
- **首滑/首开**：聊天列表第一次滑动、侧栏/设置第一次打开
  的掉帧减少。Compose 运行时代码量大，这块对 AP 更实在。
- **已经吃到的一部分**：Compose、activity、core 等 AndroidX
  库的 AAR 自带各自的 baseline profile，AGP 打包时自动
  合并进 APK。所以现在不是「完全没有」，缺的是 **AP 自己
  186 个 Kotlin 文件**里启动路径那部分（MainActivity、
  聊天界面组装、路由初始化等）。

## 三、与当前 debug 交付形态的兼容（关键）

- **isDebuggable=false 是前提，现状正好满足。** debuggable
  （可调试）包 ART 走解释/JIT 慢路，profileinstaller 会
  直接跳过不装；AP 交付包已关调试标志，所以 profile 在
  当前交付包上**能生效**，不用改交付形态。
- 生效时机：侧载安装后首次启动，profileinstaller 在后台
  把清单交给系统编译，之后启动才吃到收益；每次覆盖装
  新版后同样要等它编完（几秒到几十秒量级，后台进行）。
- **录制变体要对准交付变体。** 清单里写的是类名/方法名：
  当前交付是未混淆的 debug 包，就按这个形态录；哪天改
  交付 minify 的 release 包，名字被混淆改掉，旧清单大半
  失效，必须按 release 重新录（baselineprofile 插件能
  借 R8 映射表改写清单，但前提是生成时就绑 release 变体）。
- 清单过期不致命：引用了已删的类会被系统忽略，只是收益
  慢慢变小，不会崩。攒批大改界面后重录一次即可。

## 四、代价

| 项 | 代价 |
|---|---|
| 新模块 | 新增 `:baselineprofile` 测试模块（`com.android.test` 插件）+ 根 `build.gradle.kts` 加 `androidx.baselineprofile` 插件声明 + `settings.gradle.kts` include |
| 新依赖 | app 加 `androidx.profileinstaller:profileinstaller`（运行时，小）；测试模块加 `androidx.benchmark:benchmark-macro-junit4` + UiAutomator（只进测试模块，不进 APK）。版本须与 AGP 8.7.2 对齐选 1.3.x 线，动手前再核 |
| 录制设备 | **只能真机**：AP 只打 arm64，CI ubuntu 是 x86_64，模拟器装不上这个包；Gradle 托管模拟器（Managed Devices）这条官方推荐路在本仓走不通。录制在 S20 Ultra（Android 13）上用 adb 跑，一次约十几分钟，含装包、授权、跑三条路径多轮 |
| CI 时长 | 生成文件进仓后，CI 只多一步打包合并清单，增量可忽略（分钟内）；**不在 CI 里录制**，CI 流程基本不变 |
| 包体积 | profile 文件通常几十到几百 KB（APK 内压缩后更小）+ profileinstaller 本体几十 KB 量级；相对现有包（含 sherpa-onnx、llama 等原生库）可忽略 |
| 维护 | 界面/启动路径大改后重录；清单是纯文本，能走现有文本推送通道进仓 |

## 五、建议路径（用户点头后才动手）

1. **先测基线**：真机上用 Macrobenchmark（宏基准测试）
   量当前冷启动（`StartupMode.COLD`）与首滑帧耗时，留数；
   没基线就不做，做完没法证明有用。
2. 建 `:baselineprofile` 模块 + app 加 profileinstaller，
   录三条关键路径（每条多轮取稳）：
   - 冷启动点开 AP → 聊天首帧出现、输入框可用；
   - 界面外唤醒底部窗弹出 → 能输入文字（AP 高频入口）；
   - 聊天列表首滑 + 侧栏/设置首开（首滑掉帧路径）。
3. 生成的 `baseline-prof.txt` 进仓（`app/src/main/
   baselineProfiles/`），CI 照常 assembleDebug 打包；
   真机覆盖装后等后台编译完，复测第 1 步数字对比。
4. 验收口径：冷启动/首帧有可测改善且无回归才保留；
   改善测不出来就撤掉模块与依赖，不留半吊子。

## 六、前置条件

- 用户批准新增模块与两个依赖（profileinstaller 进 APK，
  benchmark 只进测试模块）。
- 一次真机录制窗口：S20 Ultra 连电脑 adb、AP 已装且
  权限齐、录制时数据状态固定（聊天记录别在录制中途变）。
- 确认交付形态短期不变（仍 debug 非 debuggable 侧载）；
  若计划近期切 release 交付，等切完再录，免得录两遍。
- 当前攒批（v0.53.184+259）先构建验收，启动路径稳定
  后再录，避免对着马上要改的界面录清单。
