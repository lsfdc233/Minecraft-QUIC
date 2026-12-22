# 防火墙、端口与网络

> 适用基线：`main` `a03606b`。本文的端口规则来自 `QuicConfig` 与 `QuicServerService` 的实际行为；配置字段见 [configuration.md](configuration.md)。

## 1. 端口与方向总览

| 端口 | 协议 | 用途 | 放行要求 |
|---|---|---|---|
| `<server-port>`（例如 25565 或测试 25570） | **UDP** | LSF QUIC 监听；`/1`、`/2`、`/3` 共用一个 UDP 端口 | 服务端入站放行；每个 QUIC 客户端出站到服务端；客户端不需要入站端口 |
| `<server-port>`（与上同号） | TCP | 原版 Minecraft TCP listener；无模组客户端、TCP 回退、原版流量都用它 | 保持入站放行；客户端出站 |
| RCON 端口（仅当启用 RCON；常见默认 25575） | TCP | 远程控制台，可执行 `/lsfquic ...` | 只允许本机 / 受控管理网，不要对公网开放 |
| `backend_address:server-port`（默认 `127.0.0.1:<server-port>`） | TCP loopback | 服务端把已接受的 QUIC 流桥接回自己的原版 listener | 仅服务器本机回环，**不要**添加到公网防火墙 |

- QUIC 没有单独的 UDP 端口配置：它始终绑定 `server.getPort()`（来自 `server.properties` 的 `server-port`），并与 TCP 用同一个号。`server-port=0` 不支持（QUIC 会被禁用，TCP 仍工作）。
- `server.bind_address` 默认 `0.0.0.0`，只绑定 IPv4 所有接口。若需要 IPv6 客户端直连，需要显式改为 IPv6 地址 / `::`，并同时配置 IPv6 防火墙；IPv6 路径没有本轮实机验收结论。
- `server.backend_address` 默认 `127.0.0.1`，是内部桥接目标，不要改成公网地址，也不要为之开放入站规则。
- 服务端和客户端必须都能传 UDP。只放行 TCP 时，客户端会先等待握手超时（默认 `connect_timeout_ms=1500`，开启 packet-aware 时可能尝试多轮），然后记录回退日志并走 TCP。

## 2. 先隔离：25565 与 25570

本仓库的实机与自动验收都没有向 **25565** 发流量，也没有重启 / 修改正式服监听；测试实例统一用 **25570**。给正式服改防火墙之前请遵守：

- 先在独立目录 / 独立主机上用 `server-port=25570` 验证 UDP 放行、证书与 Pin、客户端日志；不要在正式 25565 上试配置。
- 测试环境要有自己的防火墙规则名 / 备注、证书、Pin、RCON 端口与客户端配置；不要临时打开正式服端口做测试。
- 如果必须临时修改共用防火墙，先记录原规则，命名中带测试标识，测试后立即恢复；生产规则变更应在维护窗口内按变更流程操作。
- 测试结束用 `stop` 停服，确认 TCP 与 UDP 的测试端口都已释放，再清理测试规则与数据。

## 3. 需要检查的网络层（缺一不可）

1. **服务端操作系统防火墙**：Windows Defender Firewall、`ufw`、`firewalld`、nftables / iptables 等，放行入站 UDP 与 TCP 的 `<server-port>`。
2. **云厂商安全组 / 网络 ACL**：入站 UDP 与 TCP 的同号端口；IPv4 与 IPv6 规则是分开的，需要各自确认。
3. **路由器 / NAT / 面板端口转发**：必须同时映射 UDP 与 TCP；不少面板只给 TCP 填端口，UDP 需要单独新增。
4. **客户端出口**：公司 / 校园 / 运营商 / VPN 可能阻断出站 UDP；需要放行客户端到服务端的 UDP（以及 TCP）。客户端不用开放入站端口，NAT 回程由状态防火墙处理。
5. **服务端绑定地址**：默认 `0.0.0.0`；如果改成 `127.0.0.1` 或某个内网地址，外部客户端无法到达，即使防火墙放行也没用。
6. **CGNAT / 双层 NAT**：没有可入站公网地址时 UDP 无法从公网到达；需要公网 IPv4/IPv6，或同时支持 UDP 的转发 / 隧道。

## 4. Windows 防火墙（管理员 PowerShell）

以下示例以 25565 为例；做隔离测试时请把 `$Port` 改成测试端口（例如 25570）并只对测试主机执行。

```powershell
$Port = 25565

New-NetFirewallRule -DisplayName "LSF QUIC UDP $Port" -Direction Inbound -Protocol UDP -LocalPort $Port -Action Allow
New-NetFirewallRule -DisplayName "LSF QUIC TCP $Port" -Direction Inbound -Protocol TCP -LocalPort $Port -Action Allow

Get-NetFirewallRule -DisplayName "LSF QUIC *" | Select-Object DisplayName, Enabled, Direction, Action
Get-NetUDPEndpoint -LocalPort $Port
Get-NetTCPConnection -LocalPort $Port -State Listen
```

- 规则默认应用到适用的配置档案；如果机器当前网络是 Public，而规则限定为 Private / Domain，仍会被挡。请用 `Get-NetConnectionProfile` 检查并显式设置 `-Profile`。
- 清理自己创建的规则：`Remove-NetFirewallRule -DisplayName "LSF QUIC UDP $Port","LSF QUIC TCP $Port"`。
- 如果用了第三方安全软件或 Windows 的入站默认阻止策略，还要按该产品的方式放行。

## 5. Linux（示例）

`ufw`：

```bash
sudo ufw allow 25565/udp
sudo ufw allow 25565/tcp
sudo ufw status verbose
ss -lunp | grep :25565
ss -ltnp | grep :25565
```

`firewalld`：

```bash
sudo firewall-cmd --permanent --add-port=25565/udp
sudo firewall-cmd --permanent --add-port=25565/tcp
sudo firewall-cmd --reload
sudo firewall-cmd --list-ports
```

- 使用 nftables / iptables 时，需要在自己的表中允许 UDP 端口（例如 `nft`：`udp dport 25565 accept`）以及 TCP 端口；命令取决于你现有的表 / 链结构，不要直接覆盖现有规则。
- `ss` 看不到进程名时用 `sudo`。若看不到 UDP 监听，先看服务端日志与 [troubleshooting.md](troubleshooting.md)。
- 以上是通用示例，本仓库的基线与实机验证都在 Windows 11 上完成；Linux 生产部署仍需按你的发行版自行验证。

## 6. 云安全组、NAT 与 IPv6

- 云主机安全组 / 防火墙策略中添加入站规则：UDP `<port>` 与 TCP `<port>`。若只用 IPv4 客户端，只需 IPv4 规则；有 IPv6 客户端时分别添加 IPv6 规则，并确认服务端 `bind_address` 与网络确实支持 IPv6。
- 家庭 / 机房路由器做端口转发时，UDP 与 TCP 都要转发到运行服务端的内网地址，并固定该地址（DHCP 保留）。
- 一些游戏面板 / 内网穿透只映射 TCP。它们无法承载 QUIC UDP；需要明确支持 UDP 的转发方式或让玩家直连 UDP 入口。
- 不要在公网暴露 RCON；如必须远程管理，用防火墙白名单 / VPN / SSH 隧道，并设置强随机密码。

## 7. 代理与特殊网络路径

- **只转发 TCP 的代理**（Velocity / BungeeCord / PROXY protocol / 普通 TCP FRP 等）无法转发 QUIC：UDP 到不了 LSF 的 listener，客户端只会回退 TCP 或连接失败。
- 即使代理支持 UDP，Velocity / BungeeCord / PROXY protocol / `PlayerHandshakeEvent` 等改写地址的路径与 `server.project_remote_address=true` 组合**没有实机验收**。Youer 中这些转发可能覆盖 `Connection.address`；LSF 只保证 ACTIVE context 期间的 `getRemoteAddress()` / 覆盖后的 `Connection.address` 语义，字段直读事件与 raw API 未必一致。
- 因此：`prevent-proxy-connections` 必须保持 `false`；初次部署建议直连服务端端口、不要叠加代理；在线模式正版登录已有 Youer b85b26e0 隔离实机证据，但代理转发后的完整行为不在其中。
- IPv6 IP Ban 在 Youer 存在已知解析缺陷，地址投影不修复它；不支持据本文宣称 IPv6 封禁可用。
- 真实公网 NAT、CGNAT、MTU / 分片边界、网络切换没有本轮验收结论；loopback 测试不能当作公网保证。

## 8. 如何确认 UDP 真的通了

1. 服务端日志出现 `LSF QUIC listening on udp://...:<port> (alpn=lsf-quic/1, packet_aware=..., multi_stream=...)` 与原版 `Starting Minecraft server on *:<port>`。
2. 服务端操作系统能看到 UDP 监听端口（`Get-NetUDPEndpoint -LocalPort <port>` / `ss -lunp`）；注意没权限时 `ss` 可能看不到进程名。
3. 从**真正的外部网络**用隔离测试客户端连接，客户端日志出现 `via QUIC` 或 `via ALPN lsf-quic/2` / `lsf-quic/3`；若出现 `LSF QUIC unavailable ... falling back to TCP` 后接 `LSF TCP fallback connected`，通常说明 QUIC 的 UDP 没通或服务端未监听。
4. `/lsfquic status`：`server: RUNNING` 与 `listen:` 能证明服务端状态；但 `active quic connections` 只统计被注册的 packet-aware `/2`、`/3` 上下文。**默认 `/1` raw 不计数**，所以 active=0 不能单独证明没有 QUIC 玩家。
5. Windows 的 `Test-NetConnection` 只测 TCP，不能用来证明 UDP 可用；不要用普通 ping 或 TCP 端口探测替代实际客户端连接。
6. 服务端原版登录日志里的 `/127.0.0.1:...` 是桥接后的 loopback 地址（默认 `project_remote_address=false`）；它不是客户端真实地址，也不代表没有走 QUIC。

## 9. 常见放行错误速查

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 客户端总是回退 TCP，日志有 `falling back to TCP` | 入站 UDP 未放行、云安全组只有 TCP、NAT 未映射 UDP、`bind_address` 不是可达接口、端口写错 | 对照 §3 逐层检查 UDP；用外部客户端看日志 |
| 客户端没有模组也能连，但装模组后仍 TCP | 客户端没有该 `host:port` 的 Pin（日志 `no certificate pin configured ... using normal TCP`）；或 UDP 不通 | 先看 Pin；再看防火墙 |
| 装模组后原版 TCP 也连不上 | 只放行 UDP，TCP 被误删；或服务端未启动 | 同时保留 TCP `<server-port>`；检查原版 listener |
| 本机 `127.0.0.1` 可走 QUIC，外部不行 | `bind_address=127.0.0.1`、NAT / 安全组未放行、IPv4 / IPv6 不匹配 | 改为可达的 `bind_address` 并放行对应协议与地址族 |
| 改了 `server-port` 后所有人都 Pin 失败或连不上 | 客户端 Pin / 端口 / 防火墙仍用旧端口；新端口没有放行 | 使用新端口重建 Pin 绑定并更新防火墙与客户端配置 |
| 临时测试后正式服出现异常规则 | 为测试改动了生产 25565 的规则或端口 | 只在隔离端口 / 主机测试；记录并恢复规则（见 §2） |

## 10. 相关文档

- [server-installation.md](server-installation.md) · [client-installation.md](client-installation.md)
- [certificate-management.md](certificate-management.md) · [troubleshooting.md](troubleshooting.md)
- [../research/phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md) — 地址语义与代理边界研究
- [../testing-phase4f-compat.md](../testing-phase4f-compat.md) — UDP 故障注入与兼容矩阵（loopback）
