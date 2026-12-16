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
    --from-version-name 0.53.42 --from-version-code 117 \
    --version-name 0.53.43 --version-code 118 \
    --apk-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/AP2-v0.53.43-signed.apk \
    --patch-url https://github.com/lxm5440-ai/AperioLite/releases/download/v0.53.43/ap2-117-to-118.patch \
    --out-dir /tmp/ap2-update
```

脚本会自检合成结果与新包逐字节一致，不一致直接报错不产出。
然后把三个文件一起传到 GitHub Release 并设为 latest：
新版整包、`.patch` 差分包、`update.json`。

注意：
- 第一版带增量更新功能的包是 v0.53.42（117），这一版仍整包交付；
  从下一版（118）起、且 Release 按上面发（整包+.patch+update.json
  三件套设为 latest，缺一不可），检查更新才走增量。漏传清单时
  手机会明说「更新清单还没发布」，不会假装能增量。
- 差分大小看改动：平时改界面/逻辑几百 KB；换本地模型引擎、OCR
  这类大件那次差分会变大，清单里有大小，下载前界面会显示。
- 不要改已发布整包/差分包的文件名和内容，清单里的校验码对不上
  就会自动退回整包（整包也对不上则报错不装）。
