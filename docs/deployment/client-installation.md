# 客户端安装与首次连接

> 适用基线：`main` `a03606b`；Minecraft 1.21.1 · NeoForge 21.1.264 · Java 21 · 模组 `0.1.0-alpha.1`。
> 本文只覆盖部署/操作；所有配置字段、合法范围与迁移规则以 [configuration.md](configuration.md)（Phase 6A 维护）为准。两者不一致时以该配置参考与 `src/main/java/top/lsfstudio/quic/QuicConfig.java` 为准。

## 1. 支持范围（先读）

| 项目 | 要求 / 当前证据 |
|---|---|
| Minecraft | 1.21.1；`neoforge.mods.toml` 声明 `[1.21.1,1.21.2)` |
| NeoForge | 21.1.264 及以上（`[21.1.264,)`，required，两侧都必需） |
| Java | 21 |
| 模组版本 | 当前源码版本 `0.1.0-alpha.1`（`gradle.properties`），JAR 名 `lsf_quic-0.1.0-alpha.1.jar` |
| 客户端环境 | 已记录的实机客户端：Windows 11 上由 PCL 启动的正版账号（普通 NeoForge 21.1.264 客户端，连接隔离 Youer 测试服）以及 Gradle dev 客户端；其它启动器 / Linux 客户端没有验证记录 |
| 服务端 | 隔离 Youer 1.21.1-b85b26e0 + NeoForge 21.1.264 已验证过 `/1`、`/2`、`/3`、online-mode 正版登录（25570 测试实例）；普通 NeoForge dev 服也有测试；带完整插件 / Modpack 的生产部署未验收 |
| 当前状态 | Alpha / 实验阶段。默认走 `/1` raw tunnel，`packet_aware`、`multi_stream` 默认 false；不能宣称所有 Modpack / 所有网络均兼容，也不宣称比 TCP 快 |

本项目是可选双端模组：**只有一端安装时不会获得 QUIC**——只装客户端会因服务端没有 QUIC listener 而超时后回退 TCP；只装服务端时客户端直接使用原版 TCP。使用 QUIC 时客户端和服务端都需要安装这个 JAR，并由客户端显式配置该服务端的证书指纹（Pin）。

## 2. 安装前准备

- 取得 JAR（当前基线构建产物路径为 `build/libs/lsf_quic-0.1.0-alpha.1.jar`，正式发布后以发布页的版本化文件与 SHA-256 为准）。记录其 SHA-256，并在下载后核对。
- 准备**独立测试客户端配置**：使用独立的游戏版本目录 / 游戏目录与独立账号，不要与正式游玩实例共用。仓库的验证只用隔离测试服（25570），没有对 25565 做测试；不要把试验性 Pin、测试配置或未验证版本套到连接生产 25565 的客户端上。
- 向服务端管理员**带外**取得 `lsf_quic` 服务端证书的 SHA-256 指纹（64 位十六进制），以及你将在多人游戏界面输入的确切 `host:port`。不要从一条尚未认证的连接、聊天内容或网页下载中自动信任指纹。

## 3. 安装步骤

1. 完全关闭 Minecraft 客户端。
2. 把 `lsf_quic-<版本>.jar` 放进客户端游戏目录的 `mods/`。JAR 已内嵌 Kwik、agent15、HKDF、SipHash、BouncyCastle 等 7 个库（`META-INF/jarjar/`），不需要额外安装它们，也不要解压 JAR。
3. 启动一次客户端（可以在主菜单停留）生成 `config/lsf_quic-common.toml`；关闭客户端后再编辑。默认文件同时含 `[client]` 与 `[server]` 两节；纯客户端只使用 `[client]`，保留其它节即可。
4. 在 `[client] trusted_server_pins` 中写入服务端指纹（见 §4）。
5. 保存配置并**完全重启客户端**（客户端配置在每个新连接时读取，已有连接不会应用新值；重启最稳妥）。
6. 通过 Minecraft「多人游戏」输入与 Pin 完全一致的 `host:port` 连接；或使用 QuickPlay / 服务器 transfer（受支持入口内）连接。进入服务器后按 §6 检查日志。
7. 若尚未放行网络，请同时按 [firewall.md](firewall.md) 放行**出站 UDP 和 TCP** 到服务端端口；只开 TCP 会一直回退 TCP。

### 3.1 当前默认配置（客户端相关，摘自 a03606b 的 `QuicConfig`）

```toml
[client]
enabled = true
prefer_quic = true
packet_aware = false   # 实验；/2
multi_stream = false   # 实验；/3，需 packet_aware=true
fallback_tcp = true
connect_timeout_ms = 1500
idle_timeout_ms = 30000
trusted_server_pins = []
```

- `enabled=false` 或 `prefer_quic=false`：不尝试 QUIC，直接普通 TCP。
- 没有对应 `host:port` 的 Pin 时不会发起 QUIC；`fallback_tcp=true` 时直接走普通 TCP，并在日志记录 `no certificate pin configured ... using normal TCP`。
- `fallback_tcp=false` 时，普通不可用不会回退 TCP；安全失败无论该值如何都**绝不**回退。
- 字段范围、服务端字段与完整说明见 [configuration.md](configuration.md)。
- 读取时机：客户端配置在每个新连接建立时读取，已有连接不变；服务端监听 / 限制 / 证书 / 协议开关等只在服务端启动时读取，需重启服务端才生效；spill 配置在每个多流 session 建立时读取。

## 4. Pin 条目怎么写

`trusted_server_pins` 是字符串列表。每个逻辑端点 `host:port` 恰好一个 current，另可至多一个 previous：

```toml
[client]
trusted_server_pins = [
  # current：当前服务端证书 DER 的 SHA-256（64 hex）
  "play.example.com:25565=<64位十六进制>",
  # previous：仅在 previous_until 之前接受的旧证书指纹（ISO-8601，必须带 Z 或 offset）
  "play.example.com:25565=<旧指纹64位>;previous_until=2027-01-15T00:00:00Z",
]
```

- `host` 必须与你在 Minecraft 多人游戏里输入的主机名一致（大小写不敏感）；`port` 必须精确一致。用 `play.example.com` 连接就写 `play.example.com:25565`，不要写成解析后的 IP。
- IPv6 端点的 host 要加方括号，例如 `[::1]:25570=<64位>`。
- 指纹是**证书 DER 的 SHA-256**，不是 PEM 文本或私钥的哈希；推荐直接复制服务端启动日志里的 64 位小写 hex。也接受冒号、空格或短横线分隔的 hex。
- 旧语法 `host:port=HEX` 就是 current。只有带 `;previous_until=<带时区的时间>` 的条目才是 previous；日期、无时区时间、未知属性（如 `expires=`）、重复属性、空属性都会使该条目无效。
- 同一端点只取配置顺序里的第一个 current 和第一个 previous，后续条目会有 WARN 并被忽略。只有 previous 没有 current、或端点的可归属 Pin 条目全部畸形时，会 fail-closed（记录 ERROR，拒绝连接，**不走 QUIC 也不走 TCP**）。完全没有任何条目指向该端点时才是「未配置」，此时才按 `fallback_tcp` 决定走 TCP / 拒绝。
- 不要把同一个指纹同时写成 current 和 previous（previous 会被警告并忽略）。

失败语义速查（全部为 `Category.SECURITY`，`fallbackAllowed=false`，不会 TCP 回退）：

| 情况 | 日志 / 异常中的原因 | failureKind 粗分类 |
|---|---|---|
| 服务端证书指纹不匹配 | `PIN_MISMATCH` | `PIN_MISMATCH` |
| 只匹配 previous 但 `now >= previous_until` | `PREVIOUS_PIN_EXPIRED` | `PIN_MISMATCH` |
| Pin 绑定到了别的端点 | `PIN_SCOPE_MISMATCH` | `PIN_MISMATCH` |
| 指纹匹配但叶子证书已过期 / 尚未生效 / 无效 | `CERTIFICATE_EXPIRED` / `CERTIFICATE_NOT_YET_VALID` / `CERTIFICATE_INVALID` | `CERTIFICATE_INVALID` |
| 端点 Pin 配置有意图但没有可用 current | `MISCONFIGURED`（拨号前拒绝，记 ERROR） | 不是 TLS 异常 |

Pin 的取得、备份、轮换与失窃处理见 [certificate-management.md](certificate-management.md)。

## 5. 传输模式：`/1`、`/2`、`/3` 与回退

两端配置共同决定协商到的 ALPN；默认值是保守的旧模式：

| 模式 | ALPN | 启用条件（客户端 / 服务端） | 说明 |
|---|---|---|---|
| raw tunnel `/1` | `lsf-quic/1` | 客户端 `packet_aware=false`（默认），或更高模式不可用时的后续尝试 | 单条 QUIC 双向流承载原版 TCP 字节流；默认模式；不创建 `LsfConnectionContext`，所以不进入 `/lsfquic` 的逐连接统计，也不做地址投影 |
| Packet-aware `/2` | `lsf-quic/2` | `client.packet_aware=true` 且 `server.packet_aware=true` | Frame v2 单流；服务端需要重启以注册该 ALPN |
| Multi-stream `/3` | `lsf-quic/3` | 两端都 `packet_aware=true` 且都 `multi_stream=true` | 五条逻辑流 S0–S4；实验功能 |

- 客户端若同时开启 `packet_aware` 与 `multi_stream`，尝试顺序是 `/3` → `/2` → `/1` →（允许时）TCP。仅开启其中一个或服务端未开启对应能力时，可能自动落到 `/1`（如果服务端注册了 `/1`）而不是 TCP；这属于兼容路径。
- **默认配置两端都走 `/1`**。要让两端实际使用 `/2` 或 `/3`，需要**两端都**设置对应开关并重启，再按 §6 的服务端日志 `packet_aware=... multi_stream=...` 和客户端日志确认。
- 只有传输层不可用类失败（如超时、无监听）且 `fallback_tcp=true` 才会在**会话建立前**回退 TCP；Pin 错误、证书无效等安全失败绝不回退。QUIC 会话建立之后即使中途断开也不切换到 TCP，客户端需重新连接并重新登录。
- 地址投影只在 `/2`、`/3` 生效；默认 `server.project_remote_address=false`。风险与边界见 [troubleshooting.md](troubleshooting.md) 的地址投影一节，不要仅为了拿到真实 IP 就打开它。

## 6. 怎么确认已走 QUIC

客户端日志（`logs/latest.log` 或启动器日志）按模式应出现：

```text
# /1 raw
LSF QUIC connected to <host>:<port> via QUIC (...); stream 0
# /2
LSF QUIC packet-aware connected to <host>:<port> via ALPN lsf-quic/2 (stream 0); transport is now immutable for this session
# /3
LSF QUIC multi-stream connected to <host>:<port> via ALPN lsf-quic/3 (streams=5); transport is now immutable for this session
```

回退或拒绝时会看到（示例片段）：

```text
LSF QUIC: no certificate pin configured for <host>:<port>; using normal TCP
LSF QUIC unavailable for <host>:<port> (...); falling back to TCP
LSF TCP fallback connected to <host>:<port> (...); transport for this session is TCP
LSF QUIC certificate/security failure for <host>:<port>; refusing TCP fallback: ...
LSF QUIC packet-aware security failure for <host>:<port>; refusing any fallback: ...
```

服务端日志应有 `LSF QUIC listening on udp://...:<port> (alpn=lsf-quic/1, packet_aware=..., multi_stream=...)`。更完整的日志关键字、权限与排查步骤见 [troubleshooting.md](troubleshooting.md)。

注意：`/lsfquic status` 的 `active quic connections` 只统计已注册的 packet-aware `/2`、`/3` 上下文，**不统计 `/1` raw 或普通 TCP**；默认 `/1` 模式下显示 0 不代表没有玩家通过 QUIC 连接。详见 [troubleshooting.md](troubleshooting.md) 的 `/lsfquic` 参考。

## 7. 验证与常见状况

- 进入世界后可移动、执行普通游戏操作，说明 Minecraft 的登录、Configuration、Play 经由所选传输路径工作（当前已验证范围见 §1、[../testing.md](../testing.md) 与 [../testing-phase2d.md](../testing-phase2d.md)）。
- 连不上 / 卡在连接中：先对照 [troubleshooting.md](troubleshooting.md) 的「只走 TCP」「Pin 错误」「服务端没有监听」三节。安全失败不会自动回退，请修复 Pin 或证书，不要试图绕过校验。
- 修改了客户端配置或安装 / 更换 JAR 后：新连接读取新客户端配置，已有连接不变；建议完全重启客户端。服务端配置、证书、监听与限制类开关只在启动时读取，需重启服务端。

## 8. 卸载与恢复普通 TCP

1. 关闭客户端；把 `lsf_quic-*.jar` 从 `mods/` 删除（或设置 `client.enabled=false`）。
2. 重启客户端；所有连接按原版 TCP 工作。`config/lsf_quic-common.toml` 可以保留（其中包含 Pin 列表，按运维需要决定是否清理）。
3. 仅移除客户端不会影响服务端其它玩家或原版 TCP；没有注册系统服务、计划任务或后台进程。

## 9. 已知边界

- 只接管普通多人游戏、QuickPlay 与服务器 transfer 的 `ConnectScreen` 路径；Realms、服务器列表延迟 ping、单人 / 局域网内存连接不走 QUIC（保持原版行为）。服务端只支持 dedicated server（`integrated_enabled` 默认 false，属于实验项）。
- 只转发 TCP 的代理（Velocity / BungeeCord / FRP 等）无法承载 QUIC UDP；即使转发 UDP，代理改写地址的路径也未验收，`prevent-proxy-connections` 必须保持 false。详见 [firewall.md](firewall.md) 与 [troubleshooting.md](troubleshooting.md)。
- 目前没有 HUD / 游戏内诊断界面；诊断通过服务端命令与日志完成。`/lsfquic players` 暂无玩家↔连接映射，不能当在线人数用。
- QUIC 并不保证在所有网络下比 TCP 更快；自动化只覆盖了 loopback / 进程内与有限实机范围，当前没有公开的 1.0 性能承诺。

## 10. 相关文档

- [configuration.md](configuration.md) — 全部配置字段与默认值（Phase 6A 维护）
- [server-installation.md](server-installation.md) — 服务端安装与监听日志
- [firewall.md](firewall.md) — UDP / TCP 放行、25565 与 25570 隔离、代理限制
- [certificate-management.md](certificate-management.md) — 指纹、current / previous Pin 轮换、丢失恢复
- [troubleshooting.md](troubleshooting.md) — 故障排查、`/lsfquic`、日志隐私、地址投影边界
- [../testing-phase4e-pin.md](../testing-phase4e-pin.md) — Pin 轮换实现与测试证据
