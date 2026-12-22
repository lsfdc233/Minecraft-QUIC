# 故障排查、诊断命令与日志隐私

> 适用基线：`main` `a03606b`（模组 `0.1.0-alpha.1`）。配置字段见 [configuration.md](configuration.md)；安装步骤见 [client-installation.md](client-installation.md) / [server-installation.md](server-installation.md)。
> 本文中的日志片段是匹配用的前缀/示例，实际日志包含时间戳、线程名、上下文与异常栈；以你的真实日志为准。

## 1. 60 秒分诊

按顺序检查，通常能在一分钟内定位到具体章节：

1. **两端是否都装了模组**：服务端日志应有 `LSF QUIC Transport loaded`。只装一侧不会走 QUIC（见 §4.1）。
2. **服务端是否成功监听**：找 `LSF QUIC listening on udp://...:<port> (alpn=lsf-quic/1, packet_aware=..., multi_stream=...)`。没有这行 → §4.3。
3. **客户端是否尝试 QUIC**：看 `LSF QUIC connected ...` / `via ALPN ...` / `falling back to TCP` / `no certificate pin configured` 等行（§2）。
4. **网络**：同一 `server-port` 的 **UDP** 与 TCP 是否都放行？客户端出站 UDP 是否被阻断？`bind_address` 是否可达？（[firewall.md](firewall.md)）
5. **Pin**：客户端 `trusted_server_pins` 是否用**你在 Minecraft 中输入的 host 与 port**绑定了服务端日志的指纹？错误 Pin / 证书过期是安全失败，**不会**回退 TCP（§4.2）。
6. **模式**：默认两端都是 `packet_aware=false`，走 `/1` raw。要 `/2` 或 `/3` 必须两端一起开启并重启（§4.1）。`/lsfquic status` 的 active 计数只统计被跟踪的 `/2` `/3` 上下文，不统计 `/1` raw 与 TCP。
7. **权限**：`/lsfquic` 子命令有不同权限阈值；被拒绝时统一返回 `You do not have permission to run this command.`（§4.7）。

| 症状 | 先看 | 章节 |
|---|---|---|
| 一直走 TCP / 有 `falling back to TCP` | Pin 是否缺失、UDP 是否可达、服务端是否监听 | §4.1、§4.3 |
| 连不上且日志有 `PIN_MISMATCH` / `CERTIFICATE_*` | 指纹、端点绑定、证书有效期、时钟 | §4.2 |
| 日志说 `has no usable current pin` / `invalid ... pin` | Pin 配置语法、previous-only、缺 current | §4.2 |
| 启动后没有 UDP 监听 | 证书文件、`server-port=0`、UDP 端口占用、`server.enabled` | §4.3 |
| 进服后超时 / 断线 / 重连 | `idle_timeout_ms`、会话中途不回退 TCP、服务端是否重启 | §4.4 |
| 真实 IP 不生效 | 地址投影默认 false、仅 `/2` `/3`、仅部分 API 被投影 | §4.5 |
| `/lsfquic players` 显示 0 mapped | 这是当前实现限制，不是在线人数 | §4.7 |
| 磁盘 / `lsf-quic-spool-*` | spill 默认关闭；检查配额、日志与残留清理 | §4.8、[backup-and-restore.md](backup-and-restore.md) §4 |

## 2. 日志关键字速查

### 2.1 服务端（`logs/latest.log` 等）

| 日志关键字（片段） | 含义 / 下一步 |
|---|---|
| `LSF QUIC Transport loaded` | 模组在服务端加载成功（仅此不能证明 QUIC 已监听） |
| `LSF QUIC server is disabled by config; vanilla TCP remains available` | `server.enabled=false`；改回 true 并重启 |
| `LSF QUIC: server.getPort() returned 0 (server-port=0 is not supported); QUIC disabled, TCP unaffected` | 设置非 0 的 `server-port` 后重启 |
| `LSF QUIC generated self-signed certificate at ...` | 首次生成新身份；**指纹改变了**，需要按带外流程更新客户端 Pin |
| `LSF QUIC server certificate SHA-256: <64 hex>` | 当前证书指纹；与客户端 current / previous Pin 核对 |
| `Add a client pin line: <server-host>:<port>=<hex> ...` | 日志给出的 Pin 行模板（`<server-host>` 要换成玩家输入的 host） |
| `LSF QUIC listening on udp://` | UDP listener 已启动；记录实际端口与 `packet_aware` / `multi_stream` 布尔值 |
| `LSF QUIC failed to start; the server keeps running with vanilla TCP only` | QUIC 启动异常（后跟异常栈）；TCP 仍可用。查证书、绑定端口、配置 |
| `LSF QUIC: only one of certificate/key exists` / `certificate files are missing and auto_generate_certificate=false` | 证书对不完整 / 自动生成关闭；按 [certificate-management.md](certificate-management.md) 修复 |
| `LSF QUIC Phase 2D: ... using effective ...` / `LSF QUIC Phase 2D multi-stream enabled: alpn=lsf-quic/3` | 多流已启用；effective 值被自动抬高 / 夹紧（不是配置损坏） |
| `LSF QUIC: connection limit reached; rejecting a stream`（含 packet-aware / multi-stream 变体） | 达到 `max_connections` 等配额；检查并发并参考 [configuration.md](configuration.md) |
| `LSF QUIC multi-stream group ... accepted ... streams=5` | `/3` 多流组已接受（已连接进 `/lsfquic` 统计） |
| `LSF QUIC multi-stream relay ... spill valve enabled: dir=...` / `spill summary: appendedFrames=...` | spill 已打开 / 结束汇总；核对配额与目录（[backup-and-restore.md](backup-and-restore.md) §4） |
| `LSF QUIC multi-stream relay ... could not open spill valve` | spill 目录无法创建 / 无权限 / 磁盘问题；该会话被关闭 |
| `LSF QUIC Phase 5D: projected server-observed initial UDP endpoint onto Connection.address (port=...)` | 地址投影实际触发（只记录端口）；需显式 `server.project_remote_address=true` |
| `LSF QUIC Phase 5D: cannot project ...` | 投影失败（反射 / 字段问题）只 warn 一次，连接继续走旧地址语义 |
| `LSF QUIC stopping endpoint (server stopping)` | 正常停止清理已开始 |

### 2.2 客户端

| 日志关键字（片段） | 含义 / 下一步 |
|---|---|
| `LSF QUIC: no certificate pin configured for <host>:<port>; using normal TCP` | 没有匹配该端点的 Pin：直接走 TCP（不是已尝试 QUIC 失败）。补 Pin；见 §4.1 |
| `LSF QUIC: unresolved endpoint ...; using normal TCP` | 域名未解析且 `fallback_tcp=true`，走 TCP |
| `LSF QUIC unavailable for <host>:<port> (...); falling back to TCP` | 普通 QUIC 不可用且允许回退；随后应有 `LSF TCP fallback connected ...`。先查 UDP / 服务端监听 |
| `LSF QUIC unavailable for ...; fallback_tcp=false, closing connection` | 同上但禁止回退，连接直接失败 |
| `packet-aware negotiation unavailable ...; continuing with the Phase 1/TCP selection path` | `/2` preflight 不可用，继续尝试 `/1`（仍可能成功走 QUIC）。不是最终结论 |
| `multi-stream negotiation unavailable ...; falling back to Phase 2C/TCP selection` | `/3` 不可用，继续 `/2` → `/1` →（允许时）TCP |
| `LSF TCP fallback connected to ...; transport for this session is TCP` | 本会话确认是普通 TCP |
| `LSF QUIC connected to ... via QUIC (...); stream 0` | `/1` raw 成功；`stream` 编号从 0 起 |
| `LSF QUIC packet-aware connected to ... via ALPN lsf-quic/2 ...` | `/2` 成功 |
| `LSF QUIC multi-stream connected to ... via ALPN lsf-quic/3 ...` | `/3` 五流成功 |
| `LSF QUIC certificate/security failure for ...; refusing TCP fallback: ...` | `/1` 安全失败（如 `PIN_MISMATCH`），**不会**回退 TCP |
| `LSF QUIC packet-aware security failure for ...; refusing any fallback: ...` | `/2` 安全失败；同上 |
| `LSF QUIC multi-stream security failure for ...; refusing any fallback: ...` | `/3` 安全失败；同上 |
| `LSF QUIC: certificate pin configuration for ... is invalid (...); refusing to connect and refusing plaintext TCP fallback` | 端点 Pin 配置有意图但没有可用 current（`MISCONFIGURED`）；拨号前拒绝 |
| `LSF QUIC: could not evaluate certificate pin configuration for ...; refusing to connect and refusing plaintext TCP fallback` | 读取 / 解析配置本身异常；fail-closed |
| `LSF QUIC: ignoring invalid client pin entry ...` / `previous pin configured for ... without a current pin` | Pin 条目告警；按 §4.2 修 |
| `LSF QUIC session <n> for ... ended (closed)` / `ended (relay error)` | 会话结束；`relay error` 可能是本地通道关闭的观测结果，不必然是登录失败 |
| `LSF QUIC ... session ... ended unexpectedly; no TCP fallback after session establishment` | 会话建立后的异常；不会切 TCP；重新连接并登录 |
| `LSF QUIC multi-stream ... did not connect to loopback ... within ... ms; closing negotiated session` | Minecraft 没在期限内连到本地 loopback 桥；关掉已协商会话，非静默 TCP 切换 |

> 更多诊断细节可用 `/lsfquic status`、`connections`、`diagnostics`（§4.7）。近期失败只保留 32 条标签在内存中，重启清零。

## 3. 失败类型、可回退性与重连

**两类 Category 是回退策略的唯一依据：**

- `UNAVAILABLE`：普通 QUIC 不可用（超时、无监听、ALPN / 协议 / 网络等），`fallbackAllowed()==true`；只有在**会话建立前**、`client.fallback_tcp=true` 时才允许回退 TCP。
- `SECURITY`：证书 / Pin 校验失败，`fallbackAllowed()==false`；**任何情况下都不会回退 TCP**，也不能被 `fallback_tcp=true` 或开启某个模式绕过。

`TransportFailureKind` 是对失败原因的细粒度分类（辅助诊断，不改变 Category 与 fallbackAllowed）：

| failureKind | Category | fallbackAllowed | 典型触发 |
|---|---|---|---|
| `NETWORK_UNAVAILABLE` | UNAVAILABLE | true | 一般 socket / DNS / 网络 IOException |
| `QUIC_TIMEOUT` | UNAVAILABLE | true | 握手超时（UDP 被丢、黑洞、对端无响应等） |
| `NO_QUIC_LISTENER` | UNAVAILABLE | true | connection refused / 无监听 / 对端关闭 ALPN 连接（TLS error 120 等） |
| `TLS_HANDSHAKE_FAILED` | UNAVAILABLE | true | 非证书告警的握手异常（分类器按异常文本判断） |
| `CERTIFICATE_INVALID` | SECURITY | **false** | 叶子过期 / 尚未生效 / 证书缺失或无效 / 证书告警等 |
| `PIN_MISMATCH` | SECURITY | **false** | 指纹不匹配、端点作用域不匹配、previous 过期（粗分类均为 PIN_MISMATCH） |
| `ALPN_MISMATCH` | UNAVAILABLE | true | 异常文本含 alpn / application protocol 时 |
| `PROTOCOL_INCOMPATIBLE` | UNAVAILABLE | true | `/3` StreamInit 失败且不是已知传输异常（归类为可回退） |
| `REMOTE_CLOSED` | UNAVAILABLE | true | 异常文本表示对端关闭连接 |
| `UNKNOWN` | — | — | 默认 / 未知；不用于决策 |

**不要过度相信细分类**：`QUIC_TIMEOUT` / `NO_QUIC_LISTENER` / `ALPN_MISMATCH` 是基于异常文本的 best-effort 分类。Windows/agent15 上“服务端不提供该 ALPN”实测可能表现为 `QUIC_TIMEOUT` 或 `NO_QUIC_LISTENER`（TLS error 120），未必得到 `ALPN_MISMATCH`；关闭的 UDP 端口也只得到宽泛的不可用分类。请结合日志与网络事实判断，别只凭一个 kind 名断定「防火墙」或「版本不兼容」。

`/lsfquic diagnostics` 的最近失败是**标签**而不是消息：传输安全失败加 `SECURITY_` 前缀（如 `SECURITY_PIN_MISMATCH`、`SECURITY_CERTIFICATE_INVALID`），其它 `TransportFailureKind` 直接显示 kind 名，其它异常用 simple class name，relay 失败为 `RELAY_ERROR`。标签不含异常 message / 地址 / 玩家名。

其他回退规则：

- **前一次尝试失败才进入下一层**：客户端 `packet_aware=true` / `multi_stream=true` 时依次探测 `/3` → `/2` → `/1` →（允许时）TCP；每层普通不可用都可能带来一次 `connect_timeout_ms`（默认 1500 ms）等待，所以日志里看到多次超时后回退并不异常。安全失败立刻停止，不进入下一层。
- **会话建立后不回退**：QUIC 会话已建立后出现 relay / 网络错误只会关闭该会话；不会把已开始的 Minecraft 登录迁移到 TCP。客户端需重新连接并重新登录。没有应用层自动重连协议。
- `fallback_tcp=false`：普通不可用不回退 TCP；完全未配置 Pin 的端点会直接拒绝（`no certificate pin ... and client.fallback_tcp=false`）；安全失败永远拒绝。`/lsfquic status` 的 `fallback count` 只统计实际回退到普通 TCP 的**决定**，原因是 `NO_PIN` / `UNRESOLVED_ENDPOINT` / `BRIDGE_SETUP_FAILED` / `PREFLIGHT_UNAVAILABLE` / `UNEXPECTED_PRE_SESSION_FAILURE`；安全失败、`fallback_tcp=false` 不计入。该计数在发起 TCP 连接前增加。
- 客户端 `reconnect count` 是**进程内**同一逻辑 `host:port` 再次建立 QUIC 会话的累计（仅客户端、仅内存），不是协议层自动重连；服务端行没有该含义。

## 4. 分场景排查

### 4.1 客户端只走 TCP / 回退 TCP

按此顺序核对：

1. 客户端与服务端都装了模组；客户端 `enabled=true` 且 `prefer_quic=true`；连接入口是普通多人游戏 / QuickPlay / 服务器 transfer（Realms、服务器列表 ping、单人 / 局域网内存连接不会走 QUIC）。
2. 客户端是否有该 **输入 host:port** 的 Pin？`no certificate pin configured ... using normal TCP` 表示没有匹配条目 → 按 [client-installation.md](client-installation.md) §4 添加。用域名还是 IP 连接要跟 Pin 的 host 一致。
3. 服务端是否有 `LSF QUIC listening`？没有 → §4.3。
4. UDP 是否可达：服务端防火墙 / 云安全组 / NAT 同时放行 **UDP** 与 TCP 的 `server-port`；`bind_address` 不是仅本机地址；客户端出站 UDP 没被网络阻断。见 [firewall.md](firewall.md)。
5. 是否只是配置模式不匹配：默认两端都 `packet_aware=false` → `/1` raw，正常。若只开一端，可能先尝试 `/3` `/2`（超时）再落到 `/1` 或 TCP；日志会出现 `multi-stream negotiation unavailable`、`packet-aware negotiation unavailable`。要 `/2` / `/3` 必须两端都开对应开关并重启。
6. 若 `fallback_tcp=false`，日志会是 `fallback_tcp=false, closing connection` 或 Pin 未配置导致的拒绝；这是配置选择，不是回退 bug。
7. 只用了 `/lsfquic status` 且 `active quic connections: 0`：默认 `/1` raw 与本就走 TCP 的连接都不在该统计里，不能据此说没走 QUIC；以客户端日志 `via QUIC` / `via ALPN` 为准。

### 4.2 Pin、证书与轮换失败

- **`PIN_MISMATCH`**（安全失败，无 TCP 回退）：核对客户端 current Pin 是否等于服务端日志的 `server certificate SHA-256`（注意不是 PEM 文本哈希、不是旧证书）；核对 Pin 的 host / port 是否与输入一致；确认没有连到另一台服务器。修复只能带外更新客户端 Pin。[certificate-management.md](certificate-management.md)
- **`PREVIOUS_PIN_EXPIRED`**（粗 kind `PIN_MISMATCH`，无回退）：当前时间已达到或超过 `previous_until`（判断为严格 `now < previous_until`），客户端仍只匹配旧证书。按带外流程把新证书指纹设为 current；不要将系统时钟回拨来“续期”。服务端/客户端都要做时间同步（NTP）。
- **`CERTIFICATE_EXPIRED` / `CERTIFICATE_NOT_YET_VALID`**（`CERTIFICATE_INVALID`，无回退）：系统时钟错误，或证书真的过期 / 尚未生效。检查两端时间与证书 `notBefore` / `notAfter`；过期则按 [certificate-management.md](certificate-management.md) §5 轮换。
- **配置错误 `MISCONFIGURED`**：客户端日志有 `certificate pin configuration for ... is invalid (...)` 且通常伴随 `ignoring invalid client pin entry ...` 或 `previous pin configured for ... without a current pin` WARN。常见原因：只有 previous、指纹不是 64 hex、缺 `=`、未知属性（如 `expires=`）、时间戳没有时区 / 只有日期、端点写错。修复配置后重连；fail-closed 时不会发起 QUIC 也不会走 TCP。
- **`NO_PIN` / 未配置**：不是安全失败；`fallback_tcp=true` 时日志 `no certificate pin configured ... using normal TCP`，直接走原版 TCP。要 QUIC 就补 Pin。
- **服务端证书文件问题**：日志有 `only one of certificate/key exists`、`certificate files are missing and auto_generate_certificate=false` 或 `LSF QUIC failed to start` → QUIC 被禁用但 TCP 可用。恢复备份的成对证书；无备份时按新身份 + 带外更新 Pin 处理（[backup-and-restore.md](backup-and-restore.md)）。
- **轮换 / 回滚窗口**：T 之前可在客户端用 `;previous_until=T` 接受旧证书；T 起拒绝。回滚见 [rollback.md](rollback.md)。**不要**通过删除 Pin、设 `fallback_tcp`、改 TLS 忽略校验或换到明文来绕过失败。

### 4.3 服务端没有监听 / 启动失败

按日志定位：

- 没看到 `LSF QUIC Transport loaded`：确认 JAR 在 `mods/`、版本为 MC 1.21.1 / NeoForge ≥ 21.1.264 / Java 21；查模组加载错误与 NeoForge 版本。
- `LSF QUIC server is disabled by config`：`server.enabled=false`。改为 true 并重启。
- 整合服 / 局域网默认不启动（`integrated_enabled=false`，仅 dedicated server 支持）；这不是故障。
- `server.getPort() returned 0`：`server-port=0` 不支持；设成固定非 0 端口并重启。
- 证书问题：见 §4.2 与 [certificate-management.md](certificate-management.md) §2。
- UDP 端口无法绑定 / 被占用：查 `LSF QUIC failed to start` 的异常栈（`BindException` 等），并用操作系统命令确认没有其他进程占 UDP `<port>`（`Get-NetUDPEndpoint -LocalPort <port>` / `ss -lunp`）；注意 UDP 与 TCP 是独立端点，同号并不冲突。`bind_address` 必须是本机存在的地址（默认 `0.0.0.0`）。
- 配置范围非法：NeoForge 可能打印 `Configuration file ... is not correct. Correcting`；先对照 [configuration.md](configuration.md) 查看字段范围，再重启。被自动抬高的 multi-stream effective 值会有 `LSF QUIC Phase 2D ...` WARN，是正常行为。
- TCP 能连但 QUIC 不监听：错在 QUIC 启动阶段；TCP 仍服务，查上面几项后重启即可。`/lsfquic status` 会显示 `server: STOPPED`。
- 端口 / 防火墙：确认放行的是**同号 UDP**（[firewall.md](firewall.md)）。

### 4.4 已建立 QUIC 后掉线、卡顿与重连

- 默认 `idle_timeout_ms=30000`（客户端与服务端各自）；`handshake_timeout_ms=3000`（服务端）；`connect_timeout_ms=1500`（客户端握手）。短暂 UDP 中断（小于 idle，在 loopback 代理测试中约 0.5 秒级）可由 QUIC 重传恢复同一条连接；持续阻断超过 idle 后会话关闭，恢复网络后旧会话不会复活，必须新建连接并重新登录（没有应用层自动重连）。
- 服务端 `stop` / 重启会关闭旧会话；重连使用全新会话与状态，不复用旧 Login / 序列 / Spill。
- 客户端日志 `ended (relay error)` 可能只是关闭时观察到的 relay 状态，不等于登录失败；以 Minecraft 界面提示、`ended unexpectedly; no TCP fallback after session establishment` 与服务端日志一起判断。QUIC 会话中途失败不会出现 `LSF TCP fallback connected ...`。
- 大量 `ended ...` / `multi-stream relay ... failed / timed out`：查看 `/lsfquic diagnostics` 的队列、dependency pending、spill、最近失败；`congestion state: n/a` 是 Kwik 0.12.5 不暴露该数据，不是未采集的 bug。
- 卡顿 / 性能：不要把 QUIC 当作必然更快；`/1` 与 `/2` 都是单流，可能仍有流内队头阻塞；`/3` 多流为实验能力。先用同一网络对比普通 TCP（隔离环境）并保留诊断快照；仓库尚无 1.0 性能承诺（见 [../testing-phase4-final.md](../testing-phase4-final.md) 等证据与已知限制）。
- 强制终止服务端 / 断电：不保证 spill 目录清理（见 §4.8 与 [backup-and-restore.md](backup-and-restore.md) §4）。

### 4.5 地址投影：默认 false 与支持边界

`server.project_remote_address` 默认 **false（opt-in）**。它只解决「服务端 packet-aware 连接的逻辑语义地址」的一小部分，不是通用真实 IP 修复：

**启用后会发生什么（仅限生效条件）**

- 只对服务端 `packet_aware=true` 且实际使用 `/2` 或 `/3`、处于 ACTIVE 的 `LsfConnectionContext`（serverbound）生效；默认 `/1` raw、普通 TCP、无 context 的连接、clientbound 方向**完全不投影**。
- 把 Kwik 的 **server-observed initial UDP endpoint**（初始 datagram 的源端点，来自 `ServerConnection.getInitialRemoteAddress()`）写入 Minecraft/Youer `Connection.address`；在 context ACTIVE 期间 `getRemoteAddress()` 返回同一个 peer。反射写失败只 warn 一次并保留旧行为，不阻断连接。
- 日志有 `LSF QUIC Phase 5D: projected server-observed initial UDP endpoint onto Connection.address (port=...)`（只记端口，不记 IP）。

**不改变 / 不支持的部分（必须按限制部署）**

- `channel.remoteAddress()` 仍是 `127.0.0.1:<backend 临时端口>`；依赖它的 raw API（如 Spigot `Player#spigot().getRawAddress()`、`AsyncPlayerPreLoginEvent#getRawAddress()`、`PlayerLoginEvent#getRealAddress()` 等）**仍返回 loopback**。`haProxyAddress` 不写。
- `getLoggableAddress`、`PlayerConnectionCloseEvent` 等直接读 `Connection.address` 的路径没有额外保护：若 BungeeCord / Velocity / PROXY protocol / `PlayerHandshakeEvent` 随后覆盖 `address`，字段直读可能看到被改写的值（`getRemoteAddress()` 在 ACTIVE 期间仍返回 peer）。因此不要在启用投影的生产环境叠加这些代理 / 转发约定；本实现不检测它们。
- 不修复 Youer 的 IPv6 IP Ban 解析缺陷（已知会把 IPv6 解析错）；IPv6 封禁不可宣称可用。
- Kwik 连接迁移必须保持关闭：若 JVM 设置 `-Dtech.kwik.server.connection-migration.enabled=true`，peer 捕获会 fail-closed，不产生可投影 context；LSF 只支持迁移关闭的路径，不要启用。
- observed peer 是**初始网络端点**，不是经过认证的账号身份，也不是不可伪造的身份证明；NAT / CGNAT / VPN / 代理后看到的是出口或代理地址。不要信任客户端自报 IP / hostname / CustomPayload / `X-Forwarded-For`；不要把 UDP 源端口当玩家身份或封禁键。Kwik 默认接受 0-RTT（`acceptEarlyData=true`）的时序边界仍适用。

**启用后的已知风险**

- 地址语义改变会影响依赖 `Connection.address` / `getRemoteAddress()` 的服务端逻辑：`connection-throttle`（仅豁免 127.0.0.1，真实 IP / 共享 NAT 的快速重连可能开始被限流）、IP Ban / 白名单、`online-mode` 的 `hasJoinedServer` / `prevent-proxy-connections`、以及第三方 IP 检查 / 审计 / 封禁插件。
- `prevent-proxy-connections` 必须保持 **false**（即使开启了投影，也未经实机验收，且与代理设置冲突）。
- 当前证据只有代码实现、单测 / 真实 `Connection` 契约测试与 dedicated server 启动 smoke（默认 false 时只证明 Mixin 类能加载）；**没有**用真实客户端 / Youer 验证 /2 /3 的 IP Ban、throttle、online-mode、插件与代理覆盖。故默认值保持 false。

**如何启用（仅在隔离环境验证后）**

1. 两端设 `packet_aware=true`（要 `/3` 还要两端 `multi_stream=true`）并重启；先在隔离 Youer 测试实例验证 `/2` `/3`、地址 API、封禁 / 节流 / 在线模式 / 目标插件、TCP 普通连接不受影响。不要把正式 25565 当试验场。
2. 服务端设 `server.project_remote_address=true` 并重启，核对日志 `LSF QUIC Phase 5D: projected ...`；若启用迁移属性则不要开启。
3. 仍保持 `prevent-proxy-connections=false`、不使用改写地址的代理；明确告知依赖 raw IP 的插件 / 事件它仍会看到 loopback。
4. 出问题设回 false 并重启即可回到旧 loopback 语义（无需关闭 packet-aware transport）。

更多证据 / 研究：[../testing-phase5d-projection.md](../testing-phase5d-projection.md)、[../research/phase5d-youer-remote-ip.md](../research/phase5d-youer-remote-ip.md)。

### 4.6 在线模式与代理

- `online-mode=true` 时正版认证仍由 Minecraft 端到端完成；QUIC TLS 只是传输加密。Packet-aware `/2` `/3` 连接会跳过 Minecraft stream cipher / 压缩（契约要求两端一致；日志有 `skipped Minecraft stream cipher setup ...` / `skipped vanilla compression setup ...`）。已有隔离 Youer b85b26e0 的 offline 与 online-mode（PCL 正版账号）实机证据；这**不是**对所有插件 / Modpack 的保证。
- `prevent-proxy-connections` 必须保持 **false**（与默认 loopback 地址语义及 `hasJoinedServer` 的地址比较有关；开启可能导致正版验证失败）。
- **代理不支持 / 未验收**：只转发 TCP 的代理无法转发 QUIC UDP；Velocity / BungeeCord / PROXY protocol / `PlayerHandshakeEvent` 可能改写 `Connection.address`，与地址投影的组合未经实机验收。初次部署请直连服务端端口，不使用这些代理；需要代理时先在隔离环境针对所用代理组合完整验证。参见 [firewall.md](firewall.md) §7。
- offline-mode 只验证过隔离开发 / 测试场景；它不认证玩家账号，Pin 只证明服务端身份，不证明玩家身份。公网生产请按需启用 online-mode。

### 4.7 `/lsfquic` 命令、权限与数据边界

聊天栏 / 玩家执行用 `/lsfquic <subcommand>`；服务端控制台或 RCON 直接执行 `lsfquic <subcommand>`（RCON 实测为 console permission=4）。裸 `/lsfquic` 返回 `Usage: /lsfquic status|players|connections|diagnostics`；未知子命令由 Brigadier 报语法错误。四个子命令均为无参数 literal。

| 子命令 | 最低权限级别 | 输出 / 数据边界 |
|---|---|---|
| `status` | 2（gamemaster） | 服务 `RUNNING` / `STOPPED`、监听地址与端口、active 连接数、created / closed、fallback 总数与按原因计数、reconnect 总数；**不含逐连接 target** |
| `players` | 2 | 当前固定输出空映射 + 说明（见下）；**不是在线人数**；不读取 snapshot |
| `connections` | 3（admin） | 活动、被跟踪的 packet-aware 连接的 id / role / mode / state / age / target 或 backend / reconnect / RTT/loss / tx-rx / queue / mailbox / dependency / spill / 每流状态 |
| `diagnostics` | 3 | 上述 + aggregate、每流明细、最近失败标签（最多 32 条、仅内存、重启清零）；`congestion state: n/a` |

**权限规则（vanilla permission level：0 everyone、1 moderator、2 gamemaster、3 admin、4 owner / console）**

- `status` `players` 需 ≥2；`connections` `diagnostics` 需 ≥3。级别不足统一返回 `You do not have permission to run this command.`（不会调用 snapshot、不泄露 id / 地址 / 玩家 / 故障详情）。
- 成功输出用 `sendSuccess(..., false)` 只回给执行者，不广播；不要因此把权限给到不该看连接地址的人。`/lsfquic connections` `diagnostics` 输出包含 `target=host:port`（客户端）与连接 id / 本地 backend（服务端）；按敏感运维信息处理。控制台 / RCON 权限为 4。
- 0–3 级权限由真实 Brigadier 的 source-only 测试覆盖；真实 dedicated server 用 RCON console=4 验证了四个子命令；**没有**实机验证低权限玩家聊天栏显示、权限插件（LuckPerms 等）或其它权限提供者的行为。`ops.json` / `op-permission-level` 按原版规则决定玩家等级。
- 未验证聊天栏多行排版（格式器输出多行纯文本，控制台 / RCON 显示正常）。

**`players` 的真实输出（权限 2–4）**：

```text
LSF QUIC players (0 mapped)
note: per-player transport mapping is not implemented; no player rows are fabricated and this is not an online-player count
```

仓库中不存在可信的「玩家 UUID / 名称 → 服务端 QUIC 连接」映射，所以它固定为 0 行并说明；不要用它判断人数或用它排查「某玩家是否走 QUIC」。请用原版 `/list` 查在线人数。

**已知边界**

- `active quic connections`、`connections`、`diagnostics` 只覆盖注册到 `LsfDiagnosticsManager` 的 packet-aware `/2`、`/3` 客户端 / 服务端上下文。**`/1` raw 与普通 TCP 没有 context，不在统计里**；2C 单流只有连接级元数据与 Kwik 统计，没有帧级 relay 明细；5 流才有完整 relay 指标。
- SERVER 行的 `target` 是本地 Minecraft backend 地址（输出为 `backend=`），**不是远端客户端地址**；`reconnect=n/a` 对非 CLIENT 行；`congestion` 固定 `n/a`。
- 快照是弱一致点值；命令在服务端命令线程上同步执行，`snapshot()` 可能等 relay lock，而 relay 持锁时可能做同步 spill 文件 IO，慢盘下可能间接阻塞服务端 tick。**不要高频轮询**；它没有异步调度 / 超时保护。重启清零，不持久化。
- 没有 HUD / 游戏内诊断界面（未实现）；不能把命令输出当作严格审计 / 计费账本。

真实 RCON 输出样例（隔离 25570、无玩家、来自证据文件）：

```text
LSF QUIC status
server: RUNNING
listen: udp://0.0.0.0:25570 (packet_aware=true, multi_stream=true)
active quic connections: 0
connections created: 0, closed: 0
fallback count: 0
reconnect count: 0
```

另见证据 [../evidence/phase5c-real-command-rcon.log](../evidence/phase5c-real-command-rcon.log) 与 [../testing-phase5c-command.md](../testing-phase5c-command.md)。

### 4.8 Spill / 磁盘

- `multi_stream_spill.enabled` 默认 **false**，只对 `/3` 五流 relay 生效；未启用时没有 `lsf-quic-spool-*` 目录。启用后默认目录 `<config>/lsf_quic/spool`，每流 8 MiB / 每会话合计 16 MiB（含 12 字节头；只按会话计，不是整服总配额）。
- 日志 `spill valve enabled: dir=...` / `could not open spill valve` / `spill summary: ...`；`/lsfquic connections` / `diagnostics` 有 spill pending / file / appended / delivered / compactions / truncations。
- 磁盘满、目录权限不足、文件被占用：会导致该 relay 会话失败关闭，但不会让服务端崩溃；先查日志与空间 / 权限，再让玩家重连。配额满则退回暂停上传行为（不是丢数据）；没有无限增长设计。
- 强制退出后可能残留 `lsf-quic-spool-*` 临时目录；确认服务端停止后才可在配置的 spill 目录内清理。**不要删运行中的会话目录**。spill 文件是明文 Minecraft 帧，不要备份 / 分享。完整步骤见 [backup-and-restore.md](backup-and-restore.md) §4。

### 4.9 其它常见问题

- **Windows 上偶发文件删除失败**：既有测试记录过 Windows 句柄导致临时目录删除失败（`另一个程序正在使用此文件`）。spill 的 close 是 best effort；确认进程退出后按 [backup-and-restore.md](backup-and-restore.md) §4.5 清理残留即可。如全量测试偶发此类失败，先单独重跑确认，再报告。
- **混合版本**：当前只有传输层 ALPN（`/1` `/2` `/3`）的自动兼容证据；没有完整真实游戏混合版本矩阵。两端尽量同版本；不要依赖未验证组合。
- **区块 / Mod / 插件行为**：QUIC 承载的是原有 Minecraft 字节与包语义；出现游戏层异常时，先在隔离环境用普通 TCP 对同一服务端 / 世界复现对比，再判断是否传输层问题。当前没有完整真实 Modpack / 插件验收。
- **公网 UDP / NAT / MTU / 网络切换**：没有实机验收结论；loopback 故障注入不是公网保证。见 [../testing-phase4f-compat.md](../testing-phase4f-compat.md)。
- **`/1` raw 与多流的性能**：不宣称 QUIC 比 TCP 更快；没有 1.0 性能承诺；诊断指标也不足以做严格性能结论（如 congestion 为 `n/a`）。

## 5. 日志与隐私（共享日志前必读）

**LSF 自身可能写入日志的内容**

- 端点信息：客户端目标 `host:port`（玩家输入的 host / 解析后的 IP 与端口）；服务端监听 / backend 地址；loopback 桥端口；服务器连接来源的 UDP 源端口（`accepted ... source port ...` 只记端口，不记 IP）；连接 / context id；线程名。
- 身份信息：证书 SHA-256 指纹（公开身份）；Pin 校验失败时的 expected（含 previous 指纹与截止时刻）/ actual 指纹；Pin 配置告警里可能带被拒绝的条目文本（含端点与指纹，不含私钥）。
- 异常文本：`e.toString()` / 异常栈可能含远程地址、系统路径、TLS alert（如 `CertificateUnknownAlert`）、文件路径（证书 / spill 会话目录）。
- 帧元数据：多流调试 / 信息日志可含 custom payload 的**类名**（不打印 payload 内容）、coalescing 槽位标识（可能与实体 / 包元数据有关）、pipeline handler 名；帧计数、队列 / RTT / 丢包数量。
- **不会**把服务端私钥写进日志；正常日志不打印原始游戏包 payload 或聊天内容。但第三方库（Kwik / agent15 等）可能打印额外网络 / TLS 警告（例如 pin 模式下 hostname verification disabled 的告警），请一并审查。

**其它来源（LSF 之外，但运维必须知道）**

- 原版 / NeoForge / Youer 日志与崩溃报告可能包含玩家名、UUID、IP 地址、聊天内容、命令输出、连接地址；开启 `online-mode` 时还会有认证服务日志。
- `server.project_remote_address=true` 后，依赖 `Connection.address` / `getRemoteAddress()` 的原版逻辑与插件会看到真实（观察到的）UDP 对端 IP；vanilla 日志、封禁 / 审计插件、`getLoggableAddress` 等可能记录它（**即使默认关闭，LSF 自己也可能在连接日志里出现 loopback 与目标 host:port**）。
- `config/lsf_quic-common.toml` 含服务端 host / 端口与 Pin 列表（不是私钥，但仍建议限制访问）；`server-key.pem` 是真正的密钥——禁止分享。`server.properties` 中的 `rcon.password` 是凭据。
- spill 目录（启用时）含**明文 Minecraft 帧**（可能含聊天、命令、物品 / 容器数据）；不是日志但同样敏感。
- `/lsfquic connections` / `diagnostics` 输出含逐连接 target / backend、连接 id、队列与最近失败标签；`status` 不含逐连接 target；`players` 目前无玩家行。不要把这些输出公开广播或贴到公共 issue 而不脱敏。

**建议**

1. 收集日志时只取时间窗口内的相关行；外发前脱敏：公网 / 内网 IP、域名（如敏感）、玩家名、UUID、邮箱、会话 / RCON 密码、token；保留时间线、错误标签、版本、配置片段（Pin 可保留最后若干位或全删）与复现步骤。
2. 限制访问：`ops.json` 只给需要的管理员；`/lsfquic status` `players` 权限 2，`connections` `diagnostics` 权限 3——不要把高权限随意给普通玩家；命令输出不广播。
3. 把私钥、配置、备份、spill 目录与完整日志都放在受控位置；不要把原始日志 / 私钥 / 备份提交到 Git、网盘或公开工单。仓库 `.gitignore` 已排除常见密钥后缀与 `run/` / `logs/`，但这不能替代权限控制。
4. 定期清理旧日志与残留 spill；不要长期保留不必要的玩家地址 / 聊天数据。

## 6. 提交问题时请提供

- 模组版本（如 `0.1.0-alpha.1`）与 JAR SHA-256；Minecraft / NeoForge / Youer / Java / 操作系统版本；客户端启动器（如 PCL）与是否 online-mode。
- 拓扑与路径：客户端 → 服务端 `host:port`、是否经 NAT / 代理 / FRP、相关配置开关（`packet_aware`、`multi_stream`、`project_remote_address`、`fallback_tcp`、spill）——**不要贴私钥或未脱敏的配置**。
- 复现步骤、发生时间（含时区）、频率、是否稳定复现；期望 vs 实际。
- 相关时间窗口的客户端 / 服务端日志片段（脱敏；保留完整异常信息行，必要时附 stack 头部），以及 `/lsfquic status` / `diagnostics` 输出（脱敏；权限 3）。
- 是否已按 [upgrade.md](upgrade.md) 记录旧版本并备份；是否在隔离环境（25570）复现。不要用正式 25565 做试验或提交测试操作。

## 7. 当前已知边界速查（避免误判为故障）

- 默认 `packet_aware=false`、`multi_stream=false`、`project_remote_address=false`、`multi_stream_spill.enabled=false`、`integrated_enabled=false`；这是基线默认，不是安装失败。
- `/1` raw、TCP 不在 `/lsfquic` 逐连接统计中；`/lsfquic players` 无真实映射；没有 HUD。
- 地址投影仅覆盖 `/2` `/3` 的 `Connection.address` / ACTIVE 时 `getRemoteAddress()`；raw API、`channel.remoteAddress()`、`/1` raw、TCP 仍 loopback；IPv6 IP Ban 缺陷未修；代理改写未验收；`prevent-proxy-connections` 必须 false。
- 没有自动证书续期 / 热切换；轮换必须按 [certificate-management.md](certificate-management.md) 的 current / previous 流程；没有崩溃后的 spill 恢复 / 自动清理。
- 真实公网、NAT、MTU、IPv6、长稳、性能、真实 Modpack / 插件组合均无 1.0 实机验收；不要把 loopback / 单测结论外推。
- 失败分类可能不够精细（见 §3）；诊断计数只在内存、重启清零，不应作为审计数据。

## 8. 相关文档

- [client-installation.md](client-installation.md) · [server-installation.md](server-installation.md) · [firewall.md](firewall.md)
- [certificate-management.md](certificate-management.md) · [backup-and-restore.md](backup-and-restore.md) · [upgrade.md](upgrade.md) · [rollback.md](rollback.md)
- [configuration.md](configuration.md) · [../testing-phase5c-command.md](../testing-phase5c-command.md) · [../testing-phase5d-projection.md](../testing-phase5d-projection.md) · [../testing-phase4e-pin.md](../testing-phase4e-pin.md) · [../testing-phase4f-compat.md](../testing-phase4f-compat.md) · [../testing-phase4-spill.md](../testing-phase4-spill.md)
