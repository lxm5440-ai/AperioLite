# AP2 增量更新

## 手机上怎么走
设置→关于→「检查更新」：
1. 读 GitHub Release 的 `update.json` 清单
   （`https://github.com/lxm5440-ai/AperioLite/releases/latest/download/update.json`）。
2. 清单版本不比当前新 → 提示已是最新版。
3. 手机正好是清单里差分包的上一版、且正在用的旧包 SHA-256 对得上
   → 只下载差分包（通常几百 KB），拿旧包在本地合成新包，
   合成结果 SHA-256 与清单一致才弹系统覆盖安装。
4. 任何一步对不上（跳了版本、旧包不是那个包、下载损坏、合成校验失败）
   → 自动改下整包，整包同样校验 SHA-256 + 包名 + 版本号后才装。
5. 清单还没发布/读不到时退回旧检查方式（读仓库版本号），有新版
   打开构建页，失败原因明说，不假装能直接装。
6. 没开「安装未知应用」会先跳系统设置让用户开，再点检查更新即可。

合成结果与发布的新包逐字节一致，固定签名不变，覆盖安装不动数据和配置。
差分格式 `AP2PATCH1`：`tools/make_update.py` 生成、
`core/Updater.kt` 合成，改格式两边一起改。

## 每次发版怎么做（构建签名之后）
保留上一版签名包，跑：

```bash
python3 tools/make_update.py 上一版签名.apk 新版签名.apk \
    --from-version-name 0.53.43 --from-version-code 118 \
    --version-name 0.53.43 --version-code 118 \
    --apk-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/AP2-v0.53.43-signed.apk \
    --patch-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/ap2-117-to-118.patch \
    --out-dir /tmp/ap2-update
```

脚本会自检合成结果与新包逐字节一致，不一致直接报错不产出。
然后把三个文件一起传到 GitHub Release 并设为 latest：
新版整包、`.patch` 差分包、`update.json`。

注意：
- 第一版带增量更新功能的包是 v0.53.43（118），这一版仍整包交付；
  从下一版（118）起、且 Release 按上面发（整包+.patch+update.json
  三件套设为 latest，缺一不可），检查更新才走增量。漏传清单时
  手机会明说「更新清单还没发布」，不会假装能增量。
- 差分大小看改动：平时改界面/逻辑几百 KB；换本地模型引擎、OCR
  这类大件那次差分会变大，清单里有大小，下载前界面会显示。
- 不要改已发布整包/差分包的文件名和内容，清单里的校验码对不上
  就会自动退回整包（整包也对不上则报错不装）。


## 自动升版发差分（CI，2026-12-26 起）

`.github/workflows/build.yml` 已改成每次 `main` 构建成功自动升版发增量，不再靠手动改版本号触发发版：

- 触发：`main` 的 push（命中工作流 paths）或手动 `workflow_dispatch`，且正式签名 secrets 已配置。PR、未配置签名只构建不升版不发 Release。
- 算版本：构建前下载最新 Release 的签名 APK，以其 `versionCode` 为准 `+1`，`versionName` 末段同步 `+1` 生成新标签（如 `0.57.14 / 281` → `v0.57.15 / 282`）；标签已存在则继续 `+1`。仓库 `app/build.gradle.kts` 已手动升到更高 `versionCode` 时沿用手动版本，不再叠加。
- 打包：新版本号只写进 CI 工作区副本打进 APK；构建、包名/版本校验、签名证书一致性校验全部通过后，生成 `ap2-<旧code>-to-<新code>.patch` 差分与 `update.json`，连同整包一起创建 Release 并设为 latest。
- 回写：发版成功后把新版本号写回 `main` 的 `app/build.gradle.kts`、把 `update.json` 同步回 `main` 根目录（均带 `[skip ci]`、只升不降，防倒退与循环触发）。
- 失败与重跑：构建/发版失败不消耗版本号，下次仍是同一个 `+1`；同一提交已发布过时重跑直接跳过，不重复升版；回写失败也不影响下一次（下次以最新 Release 的 APK 版本为准再 `+1`，自愈）。并发构建排队串行（`cancel-in-progress: false`），保证 `versionCode` 严格逐次 `+1`。
- 注意：差分只对紧邻上一版生成；手机跳过多个版本时按上文自动回退整包。手动发版流程（上文）仅作 CI 不可用时的兜底。
