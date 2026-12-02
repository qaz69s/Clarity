# Clarity（Concord 透明代理模块）

开机自动以**你自己的** `config.yaml` 运行 [Concord](https://github.com/concord-net/concord) 内核（Rust 实现、兼容 Clash / mihomo 配置），由模块负责透明代理的接管。

> 模块负责：内核的启停与保活、所选代理模式下的流量接管（iptables 规则与策略路由，TUN 模式也由模块设置路由），以及按模式生成运行副本 `run/config.runtime.yaml`（仅调整 tun、入站端口、dns.listen、DNS 模式等必需字段）。你的 `config.yaml` 始终不被改写；可在设置中关闭「按模式调整配置」。

## 代理模式（v2.0.0）

| 模式 | 接管方式 | config.yaml 需要 |
|---|---|---|
| TUN | iptables 标记 TCP + UDP → 策略路由 → Concord 的 TUN 网卡 | `tun.enable: true`、`tun.device`、`auto-route: false` |
| TPROXY | iptables TPROXY，TCP + UDP | `tproxy-port` |
| REDIRECT | iptables REDIRECT，仅 TCP，UDP 直连 | `redir-port` |
| 混合 | TCP 走 REDIRECT，UDP 标记后路由进 TUN | `redir-port` + `tun.enable: true` |

- Concord 的 TUN 不支持 auto-route：模块用 `fwmark`（默认 0x20）+ 路由表（默认 2024）把流量送进网卡（默认 `clarity0`，设置项 `TUN_DEVICE`）。开启「按模式调整配置」时以上 tun 字段自动设置。
- 所有模式都支持 DNS 劫持、局域网直连、分应用（黑/白名单）、热点共享、阻止 IPv6 绕过。
- DNS 劫持需要 `dns.listen`（如 `0.0.0.0:1053`）。
- 防回环：内核以 GID 3005 运行（需要 busybox）；`routing-mark` 一般留空。
- 分应用名单：`/data/adb/mihomo-tun/config/apps.list`，每行一个包名。Concord 会忽略配置里的 `tun.include-package / exclude-package`，请用模块的分应用。
- 命令：`scripts/proxy.sh up|down|reload|status|check|apps list|apps save <pkg>...`

## 安装

1. 在 Magisk / KernelSU / APatch 管理器中刷入本模块（模块 id 仍为 `mihomo-tun`，可直接覆盖升级）。
2. 首次安装会在 `/data/adb/mihomo-tun/` 放一个**示例** `config.yaml`，**请替换为你自己的配置**。
3. 内核：Concord 官方暂未发布 Android 可执行文件。请把 arm64 的 `concord` 可执行文件放到 `bin/concord`，或在 `settings.ini` 设置 `CORE_URL`（直链，支持 .tar.gz / .gz / 裸文件）或 `CORE_REPO`（自己 fork 的仓库 Release），然后 `sh /data/adb/modules/mihomo-tun/scripts/update.sh core`。`extras/` 里有一份未经验证的 GitHub Actions 构建示例。
4. 重启，或用管理器的动作按钮/首页电源键启动。

## 目录

- 配置与数据：`/data/adb/mihomo-tun/`（`config.yaml`、`settings.ini`、`logs/`、`backup/`、`run/`、`config/ssid.list`）
- Concord 工作目录：`/data/adb/mihomo-tun/core/`（geodata、订阅缓存、它自己的配置副本），以 `concord run -d <core> -c run/config.runtime.yaml` 启动。
- 面板：Concord 无内置面板，「打开面板」会打开在线 metacubexd 并自动填入控制器地址与密钥。

## 用户配置注意事项（模块不介入，仅提示）

这些属于**你的配置的行为**，模块不处理，但 `diag.sh` 会读出来帮你排错：

- **防回环**：`auto-detect-interface` / `routing-mark` / `interface-name` 等。
- **TUN 路由**：由模块设置（策略路由表 `ROUTE_TABLE`），`auto-route` 必须为 false。
- **DNS 行为**：`fake-ip` / `redir-host`、是否 `dns-hijack`。模块的「DNS 劫持」开关把 53 端口重定向到 `dns.listen`。
- **Android 特有**：私人 DNS(DoT)、热点转发、IPv6、连通性检测域名等。

## 控制器与面板（9.1）

- 面板的来源/目录/地址全部取自你的配置（`external-controller` / `external-ui` / `external-ui-url`）。
- 建议 `external-controller` 监听 `127.0.0.1` 并设置 `secret`（模块不替你改）。
- 首页「打开面板」跳转 `http://<controller>/ui`；「更新面板」触发 mihomo 自身 `POST /upgrade/ui`（需配置 `external-ui-url`）。

## 配置编辑（9.2）

- 仅在 WebUI（KernelSU/APatch）里**主动点保存**才会写入 `config.yaml`。
- 保存流程：写临时文件 → `mihomo -t` 校验 → 失败拒绝保存并显示错误行 → 成功先备份（保留最近 10 份）→ 原子替换 → 可选「保存并重启」（失败自动回滚）。
- 冲突检测：打开时记录 md5，保存时若磁盘文件已被改则提示冲突、不覆盖。
- 订阅仍是配置里的 `proxy-providers`，更新由 mihomo 自身完成；编辑页的「添加订阅」只**插入片段**供你确认。

## 智能启停（5.6）

按 Wi‑Fi SSID 自动启停。默认 `stop_on_match`：连上名单内 Wi‑Fi（如在家）时**停止**，其余网络启动；移动数据下默认启动。`disable` 文件 > 手动启停 > 智能决策。SSID 可被伪造，仅作便利。

- 总开关即时生效：打开立刻拉起守护进程（单实例，`run/smart.pid`），关闭立刻停止守护，并解除「智能暂停」恢复运行，无需重启。
- 只在**网络或判定结果变化**时动作；手动启停会一直保持到下一次网络变化。
- 名单支持手动输入 SSID 和 `前缀*` / `*后缀` 通配；读不到 SSID 时（未连接、无权限）保持现状，不会误切。
- 重启后不会残留「智能暂停」状态。

## 权限 / SELinux（8）

优先在 enforcing 下运行。如遇具体 AVC 拒绝，仅在 `sepolicy.rule` 放行必要项（已留模板），**不要** `setenforce 0`。

## 命令行

```
scripts/core.sh   start [--force|--manual]|stop|restart|status [--json]
scripts/smart.sh  daemon|ensure|kill|status [--live]|set K=V|ssid list|add|remove
scripts/config.sh read|save --stdin|backups|restore <id>|md5
scripts/log.sh    tail [--since N] [--level all|module|core|warn] [--json]|clear
scripts/update.sh core|geodata [--json]
scripts/panel.sh  open|update [--json]
scripts/diag.sh   [--export]
```

## 防变砖

`post-fs-data.sh` 不启动进程、不碰网络；启动逻辑全在 `service.sh` 且带超时；连续 2 次开机检测到上次启动未完成 → 自动写 `disable` 停用并保留日志。看门狗连续失败超上限同样自停用。

## WebUI

KernelSU / APatch 支持 WebUI（6 个界面）；Magisk 仅动作按钮文本输出。界面纯静态、完全离线、无 CDN。
