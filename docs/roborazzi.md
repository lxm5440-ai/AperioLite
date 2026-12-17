# Roborazzi 截图测试（AP2）

改界面先在电脑 JVM 里截图看，再装手机。Roborazzi 1.82.0 +
Robolectric 4.18.1，只进 `testImplementation`，不进 APK、不增包体积。

## 跑法

```bash
gradle :app:testDebugUnitTest          # 普通单测：capture 默认跳过不落图
gradle :app:recordRoborazziDebug       # 记录截图 PNG + UI 树文本
gradle :app:compareRoborazziDebug      # 生成对比图与 JSON
gradle :app:verifyRoborazziDebug       # 与金图比对，差异即失败
gradle :app:clearRoborazziDebug        # 清截图输出
```

- 截图对象：`app/src/test/java/com/xlm/aperiolite/ScreenshotTest.kt`
  （步骤进度、Markdown、设备图标、导航徽标、上下文环、开关、
  状态行、能力胶囊）。固定数据/尺寸/时间，不带随机、时钟、网络。
- 输出：`app/build/outputs/roborazzi/`，旁带 UI 树文本
  （`gradle.properties` 里 `roborazzi.dumpUiTree=true`），
  人和 AI 都能核对截到的是什么控件。
- CI：`.github/workflows/build.yml` 在单测后跑
  `recordRoborazziDebug` 并上传 `aperio-lite-screenshots` artifact。

## 为什么 verify 还不是硬门

本仓推送通道只收 UTF-8 文本，PNG 金图进不了仓；没有金图时
`verifyRoborazziDebug` 必失败，不能设成 CI 硬门假装把关。
当前把关是：CI record 时截图测试真渲染出图，
随 artifact 带回人工/AI 看；普通单测 capture 跳过不拖慢。等有二进制进仓路线、把一版金图
提交后，再把 CI 的 record 换成 verify。

## 注意

- 截图需 `@GraphicsMode(GraphicsMode.Mode.NATIVE)` +
  `robolectric.pixelCopyRenderMode=hardware`（已在
  `app/build.gradle.kts` 的 testOptions 里设）。
- 不同操作系统渲染可能不一致：记录和校验应在同一 CI 环境。
- 新界面组件加截图时选稳定固定数据组件，不要截带实时时钟、
  动画、网络图片的整页。
