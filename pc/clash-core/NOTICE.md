# 内置 Clash 核心说明

- 核心：mihomo（Clash.Meta 后继）v1.19.35，Windows amd64 compatible
  （兼容版，老 CPU 也能跑），官方发布原样打包，未改动。
- 来源：https://github.com/MetaCubeX/mihomo/releases/tag/v1.19.35
  资产 `mihomo-windows-amd64-compatible-v1.19.35.zip`，
  改名为 `mihomo-windows-amd64.zip` 随电脑端包内置，离线解包即用。
  原因：没代理时从 GitHub 下载核心可能下不动（鸡生蛋），
  在线下载只作更新/兜底。
- 体积：压缩包 22,436,776 字节（约 21.4 MiB），解压后 exe
  61,241,856 字节（约 58.4 MiB）。电脑端包因此变大约 22MB。
- SHA256：`ef7dd4dfd66a3c0f89325b6a69a946ca0962f5419c2e35df70d64647cde5dc6a`
  （与官方发布资产摘要一致，2026-12-22 核对）。
- 许可证：GPL-3.0，全文见同目录 `LICENSE-mihomo-GPL-3.0.txt`，
  源码在上面官方仓库。下游项目名不含 mihomo（上游要求）。
- 杀毒误报风险：代理核心是未签名的 Go 程序、会开本地端口，
  Windows Defender/国产杀毒可能误报或拦截首次运行。
  处置：只从官方发布取、校验 SHA256；被拦时在杀毒里放行
  本目录解包出的 `clash/mihomo.exe`，不要关杀毒、不要下不明来源核心。
- geo 数据：不内置。生成配置不用 GEOIP/GEOSITE 规则，
  首次启动不联网下数据，离线能起。
