# Phase 4E — 安全双 Pin 轮换：实现、操作流程与自动测试记录

- 日期：2026-12-21（初版实现/测试）；2026-12-22 复审跟进 task-28（Medium-1 fail-closed、Medium-2 bridge 可测 seam、Low 措辞/注释）及 task-31 rebase 到 main `ef85b3b`。本地时间 UTC+08:00。
- 集成状态：工作分支 `feature/p4e-pin-rotation-team`（独立 worktree `.worktrees/p4e-pin`）。初版 `e7a3a72` 已在 `main`（merge `be72934`）；复审跟进提交已 **rebase 到 main `ef85b3b`**（含 Phase4F `be72934`、Phase4D、Phase5 diagnostics `1e3d429`）之上，分支 HEAD 即本提交，尚未 push。冲突仅在 `QuicClientBridge.redirectResolvedAddress` 的 pin 决策 hunk：保留 fail-closed `selectPin` 语义，同时保留 Phase5 的 `recordFailure`/`recordFallback` 接线（`NO_PIN` 只在真正未配置的 `USE_PLAIN_TCP_UNCONFIGURED` 路径记录；`MISCONFIGURED` 记 `recordFailure(CLIENT,"pin-config","MISCONFIGURED")` 而**不**记任何 fallback）；`QuicConnectionNegotiator` 的 Phase5 diagnostics 注册自动保留。
- 范围：仅自动测试（纯单元测试 + 真实 Kwik loopback UDP 握手测试）。**没有启动游戏/服务端，没有触碰 25565，没有真实 Youer/Minecraft 验收，没有真实外网/弱网验收**。
- 结论（task-31 rebase 后）：**相关测试 33 个全部通过（6 类，BUILD SUCCESSFUL in 1m 6s）；全量 `gradlew.bat cleanTest test --no-build-cache`：50 个测试类 / 276 个测试 / 0 failures / 0 errors / 0 skipped，BUILD SUCCESSFUL（2m 5s）**。rebase 前（基于 e7a3a72、不含 Phase4D/4F/5 测试）为 40 类 / 222 测试；rebase 后包含 main 的 Phase4D/4F/5 测试共 276。
- 未修改 `README.md` 与 `docs/testing-phase4.md`；这两份文档目前没有 Phase4E 说明（按 task-28 要求本轮仍不改，主集成方如需可在后续文档任务补充）。

## 1. 设计摘要

### 1.1 安全不变量

1. 服务端身份仍然只是**显式本地配置的叶子证书 DER 的 SHA-256**（不是 CA/PKIX、不是 hostname；hostname 校验仍按既有设计禁用）。
2. 每个逻辑端点 `host:port` **恰好一个 current Pin + 至多一个 previous Pin**。current Pin 不设轮换期限（但叶子证书自身的 X.509 有效期仍然校验）；previous Pin **必须**带绝对到期时刻 `previous_until`，只在 `now < previous_until`（严格早于）时被接受；`now >= previous_until` 时即使证书本身尚未过期也拒绝。
3. 先匹配 current，再匹配 previous：current 命中永远优先；把同一指纹同时写成 current 与 previous 会在 policy 工厂直接拒绝（resolver 则警告并丢弃重复的 previous），因此重复指纹不能伪装出"会过期"的 previous。
4. 只有当前/未过期的 previous 指纹通过后，才继续做 `X509Certificate.checkValidity()`；已过期/尚未生效的叶子即使 Pin 匹配也以 `CERTIFICATE_EXPIRED` / `CERTIFICATE_NOT_YET_VALID` 拒绝。
5. 未知指纹 → `PIN_MISMATCH`；只命中已到期的 previous → `PREVIOUS_PIN_EXPIRED`；策略中任一 Pin 与逻辑端点不匹配 → `PIN_SCOPE_MISMATCH`。三者都是 `QuicSecurityException`（`Category.SECURITY`、`fallbackAllowed() == false`），**绝不触发 TCP fallback**。`PREVIOUS_PIN_EXPIRED` 的粗粒度 `failureKind()` 映射为 `PIN_MISMATCH`，保持 Phase 4B 的既有分类口径。
6. **不从无认证连接学习 Pin**：`PinRotationPolicy` 不可变，没有 `add/renew/learn` API；`PinnedTrustManager` 只做判定，不写任何配置/注册表；`ServerPinResolver` 的唯一输入是本地 `client.trusted_server_pins` 列表。握手失败不会改变 policy 或配置解析结果。Pin 更新只能通过带外可信渠道人工写入本地配置；错误消息会明确提示这一点。
7. 逻辑地址 → 解析后的物理拨号地址（bridge/negotiator 既有模式）在去除端点绑定时，**previous Pin 与其到期时刻原样保留**（`withoutEndpointBinding()`），不会因 IP 直连丢失期限。
8. **配置错误 fail-closed（复审 Medium-1）**：端点若出现 Pin 配置意图（合法 previous-only、或能归属到该 host:port 的畸形条目）却没有任何可用 current Pin，`ServerPinResolver` 返回 `Status.MISCONFIGURED` / `problem` 而不是“无 Pin”；bridge 的纯决策 `selectPin` 返回 `REFUSE_MISCONFIGURED`，记录 ERROR 并在拨号前抛 `IllegalStateException`，不建立 QUIC 或明文 TCP 连接（即使 `client.fallback_tcp=true`）。只有完全没有可归属 Pin 配置的端点（`Status.UNCONFIGURED`）才沿用既有“无 Pin → TCP（fallback_tcp=true 时）”行为。

### 1.2 组件与改动

| 文件（`src/main/java/top/lsfstudio/quic/...`） | 变更 |
|---|---|
| `transport/TrustedPinEntry.java`（新） | 解析一条配置项：旧语法 `host:port=HEX` → `CURRENT`；`host:port=HEX;previous_until=<ISO-8601>` → `PREVIOUS`。未知/重复/空属性、无时区的时间戳都会抛 `IllegalArgumentException`，不会被静默降级为永久 current。 |
| `transport/PinRotationPolicy.java`（新） | 不可变 `current + optional previous + previousValidUntil`；`match(sha256, now)` 返回 `CURRENT / PREVIOUS / PREVIOUS_EXPIRED / NONE`；`appliesTo`、`withoutEndpointBinding`、`previousPin()`、`previousValidUntil()`、`isPreviousActiveAt`。`of(current, previous, until)` 拒绝相同指纹。 |
| `transport/ServerPinResolver.java`（新） | 纯函数按逻辑端点解析配置列表，返回 `Resolution(policy, warnings, status, problem)`；`Status` = `CONFIGURED / UNCONFIGURED / MISCONFIGURED`。其他端点静默忽略；每个角色 first-wins；重复指纹 previous 警告并忽略；previous-only 或可归属的畸形条目且无可用 current → `MISCONFIGURED` + `problem`（fail-closed）；只有完全无可归属 Pin 意图才 `UNCONFIGURED`；null 条目也恢复告警（Low-4）。 |
| `transport/CertificatePin.java` | 仅新增包内归因辅助 `endpointScopeMatches(spec, host, port)`（只读取端点前缀、绝不用于信任判定），让畸形条目可归属到端点触发 fail-closed；Javadoc 注明 `CertificatePin.parse` 不解析 `;previous_until`（Low-3）。 |
| `transport/PinnedTrustManager.java` | 接受 `PinRotationPolicy`（新构造器），旧 `PinnedTrustManager(CertificatePin)` 保留为 current-only + 系统 UTC 时钟；新增包内可测的 `PinnedTrustManager(policy, Clock)`。拒绝原因扩展为 `PREVIOUS_PIN_EXPIRED`；错误消息告知通过带外渠道更新本地配置。`pin()` 仍返回 current Pin。 |
| `transport/QuicClientTransport.java` | 新增 `connect(..., PinRotationPolicy, ...)` 与 `connectMultiStream(..., PinRotationPolicy, ...)` 重载；旧 `CertificatePin` 重载委托为 `PinRotationPolicy.currentOnly(pin)`。策略中任一 Pin 不适用于目标 → `PIN_SCOPE_MISMATCH`。旧字符串便捷重载 `connect(..., String pinSpec, ...)` 只调用 `CertificatePin.parse`，**不支持** `;previous_until`（Javadoc 已注明，Low-3）；轮换请用 policy 重载或配置路径。 |
| `connection/QuicConnectionNegotiator.java` | `negotiatePacketV2` / `negotiateMultiStreamV2` 新增 `PinRotationPolicy` 重载，旧 `CertificatePin` 重载委托为 current-only；对逻辑端点做 scope 校验，再 `withoutEndpointBinding()` 后拨号，previous + 截止时刻原样下传。 |
| `client/QuicClientBridge.java` | 新增纯决策 `selectPin(entries, host, port, fallbackTcp)` + `PinAction`（包内可见、NeoForge 无关）：`REFUSE_MISCONFIGURED` 记录 ERROR 并在拨号前抛 `IllegalStateException`（不 QUIC、不 TCP）；`USE_PLAIN_TCP_UNCONFIGURED` 仅在完全未配置且 `fallback_tcp=true` 时保留旧路径；`REFUSE_UNCONFIGURED_NO_FALLBACK` 保留旧拒绝。`findPinPolicy` 读取配置后委托 `selectPin` 并逐条 `LOGGER.warn`。三条路径改为调用包内可测 seam `connectQuicTunnel` / `negotiatePacketAware` / `negotiateMultiStream`，全部传完整 policy（previous + expiry 保留）。解析本身抛 RuntimeException 也会 fail-closed，不落入通用 TCP fallback。`QuicSecurityException` / `!fallbackAllowed()` 的既有拒绝逻辑不变。Phase5 diagnostics 接线全部保留：`recordFallback(NO_PIN/UNRESOLVED_ENDPOINT/BRIDGE_SETUP_FAILED/PREFLIGHT_UNAVAILABLE/UNEXPECTED_PRE_SESSION_FAILURE)`、各 `recordFailure(...)` 与 `metricsFor(context.id())` 不变；仅 `REFUSE_MISCONFIGURED` 新增 `recordFailure(CLIENT,"pin-config","MISCONFIGURED")` 且不记任何 fallback。 |
| `QuicConfig.java` | 仅更新 `client.trusted_server_pins` 的配置注释：说明新语法、fail-closed 配置错误，并澄清“已过期的 previous 仍在 policy 中，只在旧证书握手时以 `PREVIOUS_PIN_EXPIRED` 拒绝（不是解析期拒绝）”（Low-2）；**没有新增配置键**，旧配置文件语义不变。 |
| `transport/SecurityFailureReason.java`、`transport/QuicSecurityException.java` | 新增 `PREVIOUS_PIN_EXPIRED`；`kindFor` 将其映射到 `TransportFailureKind.PIN_MISMATCH`。 |

### 1.3 配置语法（向后兼容）

仍使用唯一配置键 `client.trusted_server_pins`（`config/lsf_quic-common.toml`）：

```toml
[client]
trusted_server_pins = [
  # 旧语法 / 现状：current pin，行为与之前完全一致
  "play.example.com:25565=<NEW_CERT_DER_SHA256_64_HEX>",
  # Phase 4E 新语法：previous pin，仅在 previous_until 之前被接受
  "play.example.com:25565=<OLD_CERT_DER_SHA256_64_HEX>;previous_until=2027-01-15T00:00:00Z"
]
```

- `host:port=HEX`：与既有 `CertificatePin.parse` 相同的格式（64 hex，可带冒号/空格/短横线；IPv6 用 `[::1]:25565=HEX`）。host 大小写不敏感、port 必须精确匹配；host 必须与 Minecraft 里输入的地址一致。
- 新增可选后缀 `;previous_until=<instant>`：时间戳必须是带显式 offset 或 `Z` 的 ISO-8601 date-time（例如 `2027-01-15T00:00:00Z`、`2027-01-15T08:00:00+08:00`）；纯日期、无时区时间一律报错。`previous_until` 是**唯一**支持的属性名。
- 语义：`now < previous_until` 接受；`now == previous_until` 及之后拒绝（`PREVIOUS_PIN_EXPIRED`）。`now` 取自 `PinnedTrustManager` 的 UTC `Clock`（生产为 `Clock.systemUTC()`；测试用固定 `Clock` 验证边界）。
- 未知属性（例如误写 `expires=...`）、空属性、重复 `previous_until`、非法指纹/时间戳的条目都会被 `TrustedPinEntry.parse` 拒绝；resolver 对该条目 `WARN`，**不会把它当成 current Pin**；对同一端点的这类条目还会使该端点归入 `MISCONFIGURED`（见下）。
- 同端点解析规则（按配置顺序）：
  - 第一个 current 生效，后续 current 警告并忽略（保留旧版 first-one-wins 行为）。
  - 第一个 previous 生效，后续 previous 警告并忽略。
  - 只有 previous 没有 current → previous 被忽略并警告，且 `status=MISCONFIGURED`（fail-closed）。
  - previous 指纹与 current 相同 → 警告并忽略 previous（直接用 current-only）。
  - 端点无关的裸 HEX、无法归属到端点的非法条目 → 仅警告并忽略（与既有行为一致），不污染其它端点。
  - 有效 current + 同一端点的畸形附加条目 → 仍为 `CONFIGURED` 并告警；认证仍由 current Pin 完成（畸形 previous 不会被用于信任）。
- **`UNCONFIGURED` vs `MISCONFIGURED`（Medium-1 修复）**：
  - 完全没有条目指向该端点（含只有其它端点条目、裸 HEX、无法解析出 host:port 的垃圾、null/blank）→ `UNCONFIGURED`：沿用既有"未配置 Pin → 正常 TCP（`client.fallback_tcp=true` 时）"路径并输出 WARN；`fallback_tcp=false` 时沿用旧拒绝。合法完全未配置的端点不受影响。
  - 端点有可归属的 Pin 配置意图但无可用 current（仅 previous；`host:port=BADHEX` 等畸形 current；未知属性 `expires=...`；缺 `=` 的 `host:port`；或 policy 构建失败）→ `MISCONFIGURED`：bridge 的 `selectPin` 返回 `REFUSE_MISCONFIGURED`，记录 ERROR 并在任何 QUIC/TCP 拨号前抛 `IllegalStateException`；**即使 `fallback_tcp=true` 也绝不静默走明文 TCP**。
  - 归因用 `CertificatePin.endpointScopeMatches` 只解析端点前缀（host 大小写不敏感 + 精确 port；IPv6 支持 `[::1]:port`）；它仅用于识别"配置错误属于哪个端点"，不参与任何信任决定。
- 注意（Low-2）：`previous_until` 已过期的 previous 条目**仍会被解析并保留在 policy 中**（resolver 返回 `CONFIGURED`）；只有握手时服务端出示旧证书才以 `PREVIOUS_PIN_EXPIRED` 拒绝，而新证书仍通过 current 正常工作。它不是解析期拒绝。
- 注意（Low-3）：`QuicClientTransport.connect(host, port, String pinSpec, ...)` 便捷重载只调用 `CertificatePin.parse`，只支持单个 current Pin 文本，**不解析** `;previous_until`；轮换应使用 `PinRotationPolicy` 重载或 bridge 的 `client.trusted_server_pins` 配置路径（Javadoc 已注明）。

### 1.4 失败语义（全部不 fallback）

| 场景 | `SecurityFailureReason` | `category` | `failureKind` | `fallbackAllowed()` |
|---|---|---|---|---|
| 未知证书/错误 Pin | `PIN_MISMATCH` | `SECURITY` | `PIN_MISMATCH` | `false` |
| 证书只匹配 previous，但 `now >= previous_until` | `PREVIOUS_PIN_EXPIRED` | `SECURITY` | `PIN_MISMATCH` | `false` |
| Pin 绑定到其他 host:port | `PIN_SCOPE_MISMATCH` | `SECURITY` | `PIN_MISMATCH` | `false` |
| 指纹匹配但叶子证书过期 | `CERTIFICATE_EXPIRED` | `SECURITY` | `CERTIFICATE_INVALID` | `false` |
| 指纹匹配但叶子证书尚未生效 | `CERTIFICATE_NOT_YET_VALID` | `SECURITY` | `CERTIFICATE_INVALID` | `false` |
| 普通 QUIC 超时 / ALPN 不匹配 / 无监听等 | —（`QuicUnavailableException`） | `UNAVAILABLE` | 既有分类 | `true`（既有行为不变） |

错误消息包含 expected current（如有 previous 还包含 previous 指纹与截止时刻）、actual SHA-256，以及"通过可信带外渠道更新 `client.trusted_server_pins`，绝不从本连接学习 Pin"的指引；不包含私钥等敏感信息。

- 配置错误（有 Pin 意图但无可用 current）不是 TLS 握手失败：它在 bridge 拨号前由 `selectPin` → `REFUSE_MISCONFIGURED` 拒绝并记录 ERROR（`IllegalStateException`），不发送 QUIC 握手包也不发起 TCP 连接；检查客户端日志中的 `certificate pin configuration ... has no usable current pin` 与 WARN。

## 2. 证书轮换操作流程（运维）

默认证书位置：`<config>/lsf_quic/server-cert.pem`、`<config>/lsf_quic/server-key.pem`（配置键 `server.certificate_path` / `server.private_key_path`）。服务端一次只持有一套证书/私钥，**没有双证书热切换**；轮换靠"先让已更新客户端同时信任新旧两个 Pin，再重启切换服务端证书"完成。

### 2.1 计划内轮换（推荐，零静默失效）

1. **选窗口 T**：T 是旧 Pin 的绝对截止时刻，必须早于旧证书 `notAfter`（留安全余量），建议切换完成后 7–30 天；不要把 T 设为很远的年份。确保服务端与客户端系统时钟正确（建议 NTP）。
2. **准备新身份并做安全备份**：
   - 把旧 `server-cert.pem` / `server-key.pem` 备份到受控离线位置（旧私钥泄露 = 旧 Pin 不应再被信任）。
   - 新身份必须是 RSA-2048 自签叶子 + 匹配的未加密 PEM 私钥（PKCS#8 `PRIVATE KEY` 或 PKCS#1 `RSA PRIVATE KEY`），由 `QuicTls.loadPem` 可加载。可用既有 `QuicTls.generateSelfSigned("LSF QUIC Server", Duration.ofDays(3650), List.of("localhost", "127.0.0.1"))` 生成，或环境里有 OpenSSL 时生成同规格自签证书（客户端不做 hostname 校验，但建议仍带 localhost SAN）。
   - 新指纹是**证书 DER 的 SHA-256**（不是 PEM 文件文本的 hash）。最可靠来源：服务端启动日志 `LSF QUIC server certificate SHA-256: <64hex>`；或 `openssl x509 -in server-cert.pem -outform DER | openssl dgst -sha256`（去掉前缀/冒号，转小写 64 hex）。
3. **先更新客户端本地配置（带外可信渠道发布新指纹）**：
   - 把新指纹作为 plain 行（current）加入每个客户端的 `client.trusted_server_pins`；把旧行改为旧指纹加 `;previous_until=T`。
   - 此时服务端仍持旧证书：已更新客户端通过 previous 正常连接（`now < T`）；未更新的旧客户端继续用旧 Pin 作为 current 连接。即**更新客户端配置不会中断服务**。
   - 可信渠道指：管理员亲自编辑/SSH/受控文件分发/服务端控制台等；**绝不能**从一条尚未认证的 QUIC/TCP 连接下载指纹并信任，本实现没有任何 in-band Pin 更新协议。
   - 改完配置后（必要时重启客户端）检查日志无 `ignoring invalid client pin entry` / `previous pin ... without a current pin` 等 WARN。
4. **在 T 之前切换服务端证书**：停止服务端 → 用新 `server-cert.pem` / `server-key.pem` 原子替换（或让两份文件一起缺失后由 `auto_generate_certificate=true` 在首次启动生成新身份）→ 启动。核对启动日志里的指纹 == 已发布的 current PIN。
   - 已更新客户端此时通过 current 连接；旧客户端仍只信旧 Pin → 收到明确 `PIN_MISMATCH` 安全失败日志，**不会回退 TCP、不会静默接受新证书**；需要按第 3 步给他们带外补发新 Pin。
   - 旧客户端不会"无提示失联"：错误日志明确写 fingerprint mismatch、expected/actual 与带外更新指引（测试用真实握手验证了旧 current 对新证书的失败路径）。
5. **T 之后**：previous 过期，旧证书对已更新客户端不再可用（`PREVIOUS_PIN_EXPIRED`，安全失败，不回退 TCP）；确认所有客户端都已迁移后，可从客户端配置删除带 `previous_until` 的旧行（过期条目留着也只会继续被拒绝）。
6. **窗口内回滚**：T 之前若需回滚服务端，可恢复旧证书/私钥并重启；已更新客户端用 previous 继续信任旧证书直到 T。T 之后回滚旧证书需要重新走带外 Pin 更新（给旧证书新设 current/previous 窗口）。

### 2.2 证书丢失 / 损坏 / 私钥泄露 / 证书过期

- **有备份**：按 §2.1 第 4 步恢复旧证书/私钥（同一身份 = 同一 Pin）即可，客户端无需改动。这是首选恢复路径，因此要定期验证备份可读且与私钥匹配。
- **无备份 / 文件损坏 / 只剩 cert 或 key 之一**：`QuicServerService.loadOrCreateIdentity` 在只有一份文件、加载失败或 `auto_generate_certificate=false` 且缺失时，会记录错误并**只禁用 QUIC，TCP 不受影响**；两份都缺失且 `auto_generate_certificate=true` 时启动会生成全新自签身份（新指纹）。
  - 恢复步骤：先修好/清掉两份文件让服务端启动新身份 → 从服务端日志（或受控本地文件）取得新指纹 → 通过带外可信渠道发给所有客户端 → 把客户端 `trusted_server_pins` 的 current 行改成新指纹。旧身份已不存在，**不需要也不建议把旧 Pin 加成 previous**（没有可匹配的旧证书，延长旧信任只会扩大风险）。
  - 在客户端配置更新前，连接会以 `PIN_MISMATCH` 失败关闭（不回退 TCP、不自动信任新身份）。恢复必须依赖独立可信渠道做信任引导（trust bootstrap），这是不可避免的。
- **私钥泄露（不是单纯丢失）**：视为紧急事件：生成全新密钥对/证书（不要复用泄露密钥），立即切换；不要给旧 Pin 任何 previous 宽限期；从所有客户端删除旧 Pin。
- **证书过期**：即使 Pin 仍匹配且是 current，客户端 `checkValidity()` 仍会以 `CERTIFICATE_EXPIRED` 拒绝。请按 §2.1 提前做计划轮换；自定义证书需留意 `notAfter`，默认自动生成证书有效期 3650 天。
- **Pin 更新失败/写错配置**：若写错的条目是该端点唯一的 current 来源（仅 previous、坏指纹/未知属性等畸形 current），resolver 返回 `MISCONFIGURED`，bridge 记录 ERROR 并在拨号前拒绝（不 QUIC、不回退 TCP）；若已有有效 current 而只是多了一条畸形附加条目，则告警忽略后仍用 current 认证。若把指纹抄错（格式合法）或把错误证书发布成新 Pin，握手只会得到 `PIN_MISMATCH`（安全失败，无 TCP 回退）。检查服务端启动日志的指纹与客户端条目是否一致、以及是否有 `ignoring invalid client pin entry` / `no usable current pin` 日志；必要时按 §2.1 第 6 步在窗口内回滚。**不要**通过关闭 Pin 校验或允许 TCP 回退来"修复"。

## 3. 测试与实测结果

环境：Windows 11、JDK 21.0.11（`D:\lsfdc\IDE\jdk-21`）、Gradle wrapper 9.8.1、JUnit 5.10.2、Kwik 0.12.5。工作目录为 worktree `.worktrees/p4e-pin`；因该 worktree 初始没有主工作区的 gitignored `.research/local-maven`，离线构建前把主工作区的只读本地 Maven 镜像复制到了本 worktree 的 `.research/local-maven`（gitignored，不进入提交、未改主工作区）。

### 3.1 命令

```powershell
cd D:\lsfdc\Projects\Minecraft-QUIC\.worktrees\p4e-pin
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
# 相关测试（轮换新测试 + 既有 Pin/TLS/Negotiator/failure-kind 回归）
.\gradlew.bat test --tests 'top.lsfstudio.quic.transport.PinRotationPolicyTest' `
  --tests 'top.lsfstudio.quic.client.QuicClientBridgePinRoutingTest' `
  --tests 'top.lsfstudio.quic.transport.PinRotationIntegrationTest' `
  --tests 'top.lsfstudio.quic.transport.CertificatePinAndTlsTest' `
  --tests 'top.lsfstudio.quic.transport.TransportFailureKindTest' `
  --tests 'top.lsfstudio.quic.connection.QuicConnectionNegotiatorTest'
# 全量
.\gradlew.bat test
```

### 3.2 实测结果

- task-31 rebase 后相关测试（最终代码，2026-12-22）：`BUILD SUCCESSFUL in 1m 6s`；6 个测试类共 **33 tests / 0 failures / 0 errors / 0 skipped**：
  - `PinRotationPolicyTest` 10/10（1.448 s）
  - `QuicClientBridgePinRoutingTest` 4/4（7.273 s）
  - `PinRotationIntegrationTest` 5/5（5.793 s）
  - `CertificatePinAndTlsTest` 6/6（1.719 s）
  - `QuicConnectionNegotiatorTest` 6/6（2.721 s；Phase5 新增第 6 个诊断测试）
  - `TransportFailureKindTest` 2/2（0.004 s）
- 最终全量（rebase 到 `ef85b3b` 后 `gradlew.bat cleanTest test --no-build-cache` 强制实际执行，2026-12-22）：`BUILD SUCCESSFUL in 2m 5s`；**50 suites / 276 tests / 0 failures / 0 errors / 0 skipped**（汇总 `build/test-results/test/TEST-*.xml` 的 suite time 合计 91.974 s；Gradle 总耗时约 126 s）。
  - 其中与 Pin 轮换相关类（rebase 后全量实际执行）：`QuicClientBridgePinRoutingTest` 4（8.077 s）、`PinRotationPolicyTest` 10（0.730 s）、`PinRotationIntegrationTest` 5（3.117 s）、`TransportFailureKindTest` 2（0.004 s）、`CertificatePinAndTlsTest` 6（1.259 s）、`QuicConnectionNegotiatorTest` 6（1.904 s）、`QuicTransportIntegrationTest` 11（7.431 s）、`QuicMultiStreamIntegrationTest` 1（0.579 s）。
  - 包含 main 的 Phase4D/4F/Phase5 测试（如 `CompatibilityMatrixTest` 6、`LsfDiagnosticsCoreTest` 15、`LsfRelayDiagnosticsTest` 3、`LsfDiagnosticsConnectionLifecycleTest` 2、`LsfSchedulerDeficitDiagnosticsTest` 1 等）全部通过；rebase 前（基于 e7a3a72、不含这些测试）为 40 类 / 222 测试（其中相关 32 tests）。

### 3.3 新增测试覆盖

`src/test/java/top/lsfstudio/quic/transport/PinRotationPolicyTest.java`（10 个，无网络）：

1. `entryParserKeepsLegacyPlainSyntaxAndParsesPreviousWithExpiry` — 旧语法仍是 current；`previous_until=...Z` / `+08:00` 解析与严格早于边界。
2. `entryParserRejectsMissingUnknownOrMalformedRotationAttributes` — 缺 expiration、拼错属性名（`expires`）、重复属性、无 offset/仅日期、非法 hex 全部拒绝。
3. `policyAcceptsPreviousStrictlyBeforeExpiryAndCurrentRegardlessOfWindow` — `now=t-1ns` 为 `PREVIOUS`；`now=t` 起为 `PREVIOUS_EXPIRED`；current 在 previous 过期很久后仍接受；未知为 `NONE`；相同指纹构造被拒。
4. `policyScopeRequiresAllPinsAndUnbindingPreservesPreviousAndExpiry` — 任一 Pin 绑定不符则整个 policy 不适用；解绑后 previous 与到期时刻保留。
5. `resolverKeepsLegacyCurrentOnlyAndCombinesCurrentWithBoundedPreviousInAnyOrder` — 旧单 Pin 配置 => current-only；current/previous 任意顺序组合；host 大小写不敏感。
6. `resolverWarnsAndNeverTrustsInvalidUnboundOrPreviousOnlyEntries` — 非法属性不会退化成 current；端点无关/非法/他端点条目不影响正确 current；previous-only → `MISCONFIGURED` + WARN；null 条目也告警并计入 WARN。
7. `resolverUsesFirstCurrentAndFirstPreviousAndDropsRedundantPrevious` — 重复 current/previous first-wins + WARN；previous 与 current 同指纹被丢弃 + WARN。
8. `trustManagerAcceptsActivePreviousRejectsExpiredPreviousAndNeverLearnsUnknownFingerprint` — 固定 `Clock`：active previous 与 current 过；未知 → `PIN_MISMATCH`；`now=until` 边界 → `PREVIOUS_PIN_EXPIRED`（且 current 仍过）；旧单参构造器仅 current；拒绝后可恢复。
9. `trustManagerStillRejectsExpiredOrNotYetValidLeafEvenWhenTheFingerprintMatches` — 真实构造过期证书与未生效证书；无论 current 还是 previous 命中，均 `CERTIFICATE_EXPIRED` / `CERTIFICATE_NOT_YET_VALID`。
10. `resolverFailsClosedOnlyWhenPinIntentTargetsTheEndpoint`（复审 Medium-1）— 其它端点/其它端口畸形条目不污染本端点；不可归属垃圾/裸 HEX 仍 `UNCONFIGURED`；`host:port=zz..`、缺 `=` 的 `host:port`、坏 `previous_until`、IPv6 畸形条目的可归属条目 → `MISCONFIGURED` + `problem` 指明 `malformed pin entry`；有效 current + 同端点畸形附加条目仍 `CONFIGURED` 并告警。

`src/test/java/top/lsfstudio/quic/transport/PinRotationIntegrationTest.java`（5 个，真实 Kwik loopback UDP）：

1. `rotationPolicyAcceptsActivePreviousRejectsUnknownAndExpiredAndStaysUsable` — 真实握手：previous 未过期接受并可 echo；legacy current 接受；未知证书 → `PIN_MISMATCH`、`SECURITY`、`fallbackAllowed=false`；previous 已过期 → `PREVIOUS_PIN_EXPIRED`、`SECURITY`、`fallbackAllowed=false`；策略绑定错端点/仅 previous 绑定错 → `PIN_SCOPE_MISMATCH`、`fallbackAllowed=false`；多次拒绝后同一服务端 + 同一 live policy 仍成功。
2. `plannedRotationMovesServerFromPreviousCertToCurrentCertWithOneClientConfig` — 完整计划轮换：服务端旧证书 + 客户端 `(current=新, previous=旧 until 未来)` 成功；切到新证书后同一配置通过 current 成功；旧 current-only 客户端 → 显式 `PIN_MISMATCH`（无回退、消息含 out-of-band 指引）；previous 过期后对**新**证书仍通过 current 成功。
3. `certificateFromAnUnauthenticatedConnectionCannotTeachOrReplacePins` — 未知证书连续握手失败后，policy 与本地配置的 resolver 结果完全不变（新指纹既未成为 current 也未成为 previous，第二次仍被拒）；旧服务端仍可用；只有显式本地写入新 Pin 后才接受新证书。
4. `packetAwareNegotiatorCarriesBoundRotationPolicyAndKeepsExpiryFailuresNonFallback` — 真实 packet-aware ALPN lsf-quic/2：resolver 生成的绑定策略经 `negotiatePacketV2` 走 previous 成功返回 ACTIVE context；previous 到期 → `PREVIOUS_PIN_EXPIRED` 且 `fallbackAllowed=false`；错误 scope → `PIN_SCOPE_MISMATCH` 且 `fallbackAllowed=false`。
5. `multiStreamConnectUsesRotationPolicyForActivePreviousAndRejectsExpiredPrevious` — 真实 5 流 ALPN lsf-quic/3：`connectMultiStream(..., policy, ...)` previous 未过期完成 5 个 StreamInit；previous 过期 → `PREVIOUS_PIN_EXPIRED`、`SECURITY`、`fallbackAllowed=false`。

`src/test/java/top/lsfstudio/quic/client/QuicClientBridgePinRoutingTest.java`（4 个，NeoForge 无关；复审 Medium-2）：

1. `selectPinFailsClosedForOnlyPreviousOrMalformedCurrentButPreservesUnconfiguredPlainTcp` — bridge 纯决策 `selectPin`：only-previous / 坏指纹 current / 未知属性 current → `REFUSE_MISCONFIGURED`（即使 `fallback_tcp=true`）；完全未配置 / 他端点畸形 / 不可归属垃圾 → `USE_PLAIN_TCP_UNCONFIGURED`；`fallback_tcp=false` → `REFUSE_UNCONFIGURED_NO_FALLBACK`；合法 current(±previous) → `DIAL_PINNED_QUIC`；有效 current + 同端点畸形附加条目 → `DIAL_PINNED_QUIC` + warning。
2. `bridgeTunnelSeamCarriesRotationPolicyOnRealHandshake` — `QuicClientBridge.connectQuicTunnel`（raw tunnel 实际调用 seam）真实 loopback：active previous 握手成功；过期 previous → `PREVIOUS_PIN_EXPIRED` 且 `fallbackAllowed=false`；错误证书 → `PIN_MISMATCH` 且 `fallbackAllowed=false`。
3. `bridgePacketAwareSeamCarriesBoundRotationPolicy` — `QuicClientBridge.negotiatePacketAware` 搭配 resolver 绑定策略（lsf-quic/2）真实握手：active previous → ACTIVE context；过期 previous → `PREVIOUS_PIN_EXPIRED` 且 `fallbackAllowed=false`。
4. `bridgeMultiStreamSeamCarriesRotationPolicy` — `QuicClientBridge.negotiateMultiStream`（lsf-quic/3）真实握手：active previous → 5 流 READY；过期 previous → `PREVIOUS_PIN_EXPIRED` 且 `fallbackAllowed=false`。

`TransportFailureKindTest` 扩展：`PREVIOUS_PIN_EXPIRED` → `failureKind == PIN_MISMATCH`、`category == SECURITY`、`isSecurityFailure() == true`、`fallbackAllowed() == false`。

### 3.4 验收项 → 证据映射

| 最终路线 4E.4 验收 | 自动证据 |
|---|---|
| 新证书正常连接 | 集成测试 #2 切到新证书后 current 成功；#1 current；#4/#5 各 ALPN 路径 |
| 错误证书拒绝连接 | 集成 #1 未知证书 `PIN_MISMATCH`；#3 重复拒绝；scope mismatch；单测 #8 未知指纹 |
| Pin 错误不触发 TCP fallback | 以上所有安全异常断言 `fallbackAllowed()==false` 且 `Category.SECURITY`；`TransportFailureKindTest` 断言 previous 过期同样 false；`QuicClientBridge` 既有 `QuicSecurityException` / `!e.fallbackAllowed()` 分支保持不调用 `tcpFallback`；`QuicClientBridgePinRoutingTest` 覆盖 bridge 三条路径 seam 真实握手的安全异常；未启动游戏做端到端 TCP 抓包 |
| 仅 previous / 畸形 current 配置 fail-closed（复审 Medium-1） | `PinRotationPolicyTest.resolverFailsClosedOnlyWhenPinIntentTargetsTheEndpoint`（归因 + `MISCONFIGURED`）；`QuicClientBridgePinRoutingTest.selectPinFailsClosedForOnlyPreviousOrMalformedCurrentButPreservesUnconfiguredPlainTcp`（`REFUSE_MISCONFIGURED` 不受 `fallback_tcp=true` 影响；合法完全未配置仍 `USE_PLAIN_TCP_UNCONFIGURED`） |
| Pin 轮换流程通过 | 集成 #2（旧证书 previous → 切服务端 → 新证书 current）与 #1/#4/#5 |
| 旧 Pin 过期后拒绝 | 单测 #3 固定 Clock 边界 `t-1ns` 接受 / `t` 拒绝；#8 `PREVIOUS_PIN_EXPIRED`；集成 #1（旧证书 + 已过期 previous 策略）、#4（packet-aware）、#5（multi-stream）真实握手均 `PREVIOUS_PIN_EXPIRED` 且 `fallbackAllowed=false`；集成 #2 验证 previous 过期后新证书仍可经 current 连接 |
| 证书丢失时有明确恢复流程 | 本文 §2.2（备份恢复优先；无备份走带外新指纹；私钥泄露不给宽限）；未做自动恢复演练 |
| 不会因证书更新导致旧客户端全部无提示失联 | 集成 #2：已更新客户端无缝通过 previous→current；未更新旧客户端得到显式 `PIN_MISMATCH` 错误与带外指引（不静默、不回退 TCP） |
| 上一 Pin 有效期受限，不能永久接受历史证书 | 新语法强制 `previous_until`（缺失/非法即条目无效）；`now >= until` 拒绝；单测 #2/#3/#8 + 集成 #1/#4/#5 |
| 不从无认证连接盲信新 Pin | 策略/解析纯本地、不可变（无学习 API）；集成 #3 验证握手失败不改变信任 |
| 向后兼容 | legacy `CertificatePin` 重载与 `PinnedTrustManager(CertificatePin)` 委托 current-only；旧配置单 Pin 测试 `CertificatePinAndTlsTest`、`QuicTransportIntegrationTest`（11 个）、`QuicConnectionNegotiatorTest`（5 个）全部通过；resolver 单测 #5/#6/#7 |

## 4. 文件清单

新增（初版 e7a3a72）：
- `src/main/java/top/lsfstudio/quic/transport/TrustedPinEntry.java`
- `src/main/java/top/lsfstudio/quic/transport/PinRotationPolicy.java`
- `src/main/java/top/lsfstudio/quic/transport/ServerPinResolver.java`
- `src/test/java/top/lsfstudio/quic/transport/PinRotationPolicyTest.java`
- `src/test/java/top/lsfstudio/quic/transport/PinRotationIntegrationTest.java`
- `docs/testing-phase4e-pin.md`（本文件）

新增（复审跟进）：
- `src/test/java/top/lsfstudio/quic/client/QuicClientBridgePinRoutingTest.java`

修改（初版 e7a3a72）：
- `src/main/java/top/lsfstudio/quic/transport/PinnedTrustManager.java`
- `src/main/java/top/lsfstudio/quic/transport/QuicClientTransport.java`
- `src/main/java/top/lsfstudio/quic/transport/QuicSecurityException.java`
- `src/main/java/top/lsfstudio/quic/transport/SecurityFailureReason.java`
- `src/main/java/top/lsfstudio/quic/connection/QuicConnectionNegotiator.java`
- `src/main/java/top/lsfstudio/quic/client/QuicClientBridge.java`
- `src/main/java/top/lsfstudio/quic/QuicConfig.java`（仅注释）
- `src/test/java/top/lsfstudio/quic/transport/TransportFailureKindTest.java`（追加 previous-expired 断言）

修改（复审跟进，task-28）：
- `src/main/java/top/lsfstudio/quic/transport/ServerPinResolver.java`（Status/MISCONFIGURED、归因、null 告警、problem）
- `src/main/java/top/lsfstudio/quic/transport/CertificatePin.java`（包内归因 helper + Javadoc 注明不解析 rotation 后缀）
- `src/main/java/top/lsfstudio/quic/client/QuicClientBridge.java`（selectPin / PinAction、fail-closed 分支、三个可测 seam、解析异常兜底）
- `src/main/java/top/lsfstudio/quic/transport/PinRotationPolicy.java`（`withoutEndpointBinding` 信任边界 Javadoc）
- `src/main/java/top/lsfstudio/quic/transport/QuicClientTransport.java`（String 便捷重载 Javadoc：仅 legacy 单 Pin）
- `src/main/java/top/lsfstudio/quic/QuicConfig.java`（Low-2 注释措辞：过期 previous 在握手期拒绝）
- `src/test/java/top/lsfstudio/quic/transport/PinRotationPolicyTest.java`（状态断言 + 归因 fail-closed 新测试）
- `docs/testing-phase4e-pin.md`（本文件）

未修改：`README.md`、`docs/testing-phase4.md`、其它既有源码/测试；没有新配置键；没有服务端证书生成/加载逻辑改动。

## 5. 残余风险与未做事项

- **未做真实游戏/服务端/配置系统集成（复审后更新）**：本轮只有 JUnit 纯单测与真实 Kwik loopback UDP 握手；没有通过 NeoForge 配置加载验证 `QuicConfig` 注释/列表值，也没有通过 Minecraft `QuicClientBridge.redirectResolvedAddress` 端到端驱动（`QuicConfig.CLIENT_*` 读取与真实 fallback 分支仍未在运行时覆盖）。已补的 Medium-2 覆盖是 NeoForge 无关的 bridge 等价入口：`selectPin` 纯决策（含 fail-closed）+ 三条实际调用的 package-private seam（`connectQuicTunnel`/`negotiatePacketAware`/`negotiateMultiStream`）真实 loopback 握手。未启动游戏做端到端 TCP 抓包。
- **无服务端热重载/双证书同时服务**：切换证书需要重启服务端；`auto_generate_certificate` 只在启动加载身份时触发；没有自动续期/到期前告警/证书管理 CLI。
- **`previous_until` 没有硬性上限**：实现强制显式绝对期限并在 `now >= until` 拒绝，但管理员仍可以写一个很远的年份（等价于长期信任，虽然仍是有限时间）。应把 7–30 天作为运维规范；本文 §2.1 已建议。
- **过期判定依赖客户端系统时钟**：用户把客户端时钟回拨可延长 previous 窗口；未引入单调时钟/可信时间。建议 NTP/受控主机时间。
- **配置错误 fail-closed 的边界（复审 Medium-1）**：可归属到端点的 only-previous / 畸形 current → `MISCONFIGURED` → bridge `REFUSE_MISCONFIGURED`（ERROR + `IllegalStateException`，无 QUIC/TCP 拨号；见 §3.3 单测）。仍保留的旧行为：完全未配置端点（`fallback_tcp=true` → 明文 TCP，既有设计）；配置读取本身失败（`QuicConfig...get()` 异常）仍按旧逻辑 WARN 后当未配置处理；无法归属到任何端点的无效条目（裸 HEX、未含 host:port 的字符串）仅 WARN，不会让所有端点 fail-closed；`CertificatePin.endpointScopeMatches` 只做归因，不参与信任。高安全场景仍可设 `client.fallback_tcp=false`。
- **Low-4（复审）**：`withoutEndpointBinding()` 仍是 public —— 这是 bridge/negotiator 在已用 `appliesTo(logicalHost, logicalPort)` 验证逻辑端点后的既有拨号模式；Javadoc 已明确“必须先验证再解绑、不得对未验证用户输入调用”，但 API 层面仍可被误用（既有模式，未收紧）。null 条目的旧告警已恢复。
- **Low-3（复审）**：`QuicClientTransport.connect(..., String pinSpec, ...)` 与 `CertificatePin.parse` 仍不支持 `;previous_until`（仅新的 policy 重载/配置路径支持）；已在 Javadoc 与本文 §1.3 明确，不提供字符串版 rotation 便捷 API（避免再引入一套解析入口）。
- **旧客户端仍是独立信任根**：`previous_until` 只约束"已更新配置"的客户端；只把旧 Pin 当 current 的旧客户端在服务端切换证书前仍会信任旧 Pin，切换后则 `PIN_MISMATCH` 需要带外更新。没有服务端主动推送/吊销 Pin 的机制（按设计，不信任无认证的在线 Pin 更新）。
- **没有远程证明/证书透明度/OCSP**：仍是纯叶子 SHA-256 Pin 自签模型；私钥保护、备份权限、客户端配置分发渠道的可信度仍由部署方负责（文档已说明私钥绝不进入客户端/仓库）。
- **时钟/测试边界**：集成测试的 previous 到期用"过去时刻"构造，未做真实等待 1 秒后到期的 sleep 型测试；边界语义由固定 `Clock` 的纯单测精确覆盖；真实握手只验证 `PREVIOUS_PIN_EXPIRED` 的异常传播。
- **真实网络/弱网/UDP 故障注入、真实 Youer/Minecraft 实机与服务端 25565 均不在本轮范围**，由后续 Phase 4F/验收补足。

## 6. 复审跟进（task-27 findings → task-28 处理）

| Finding | 处理 | 证据 |
|---|---|---|
| Medium-1 only-previous / malformed current 被当未配置 → 明文 TCP | 已修：`ServerPinResolver.Status` + `MISCONFIGURED`，bridge `selectPin` → `REFUSE_MISCONFIGURED`（ERROR + `IllegalStateException`，拨号前，绝不 TCP）；合法完全未配置端点仍 `UNCONFIGURED` 旧行为 | `resolverFailsClosedOnlyWhenPinIntentTargetsTheEndpoint`；`selectPinFailsClosedForOnlyPreviousOrMalformedCurrentButPreservesUnconfiguredPlainTcp`；§1.3/§5 |
| Medium-2 三条 bridge 路径接线无自动测试 | 已加可测 seam：`selectPin` 纯决策 + `connectQuicTunnel` / `negotiatePacketAware` / `negotiateMultiStream`（bridge 实际调用它们）；真实 loopback 测试 active previous/过期 previous/未知证书 | `QuicClientBridgePinRoutingTest` 4 tests；仍未覆盖 `redirectResolvedAddress` 的 NeoForge 配置运行时（见 §5） |
| Low-1 文档仍说未 push/不在 main | 已修：本文头部（e7a3a72 已 merge+push，`be72934`；本次跟进 commit 未 push；README/testing-phase4 未含 Phase4E 说明） | 本文头部 |
| Low-2 “already expired previous pin is rejected” 易读成解析期拒绝 | 已修：`QuicConfig` 注释与本文 §1.3/§1.4 明确：过期 previous 仍保留在 policy，握手旧证书时 `PREVIOUS_PIN_EXPIRED` 拒绝；新证书仍通过 current | `QuicConfig.java`；§1.3 |
| Low-3 字符串便捷 API 不支持新语法 | 已注明：`QuicClientTransport` 两个 String 重载 Javadoc + `CertificatePin` Javadoc + §1.3 注明仅 legacy current 单 Pin；轮换走 policy 重载/配置 | `QuicClientTransport.java`、`CertificatePin.java`、§1.3 |
| Low-4 null 条目静默跳过；withoutEndpointBinding public；无硬上限 | null 条目恢复告警；`withoutEndpointBinding` Javadoc 明确信任边界与前置 `appliesTo` 校验（不改 public，既有模式）；无硬上限保留并列入 §5 残余 | `ServerPinResolver.java`、`PinRotationPolicy.java`、§5 |
| task-31 rebase 到 main `ef85b3b`（含 Phase5 diagnostics `1e3d429`） | 已 rebase（仅 `QuicClientBridge.redirectResolvedAddress` 一个冲突 hunk）：保留 fail-closed `selectPin` 语义与三路径 rotation seam，同时保留 Phase5 `recordFailure`/`recordFallback`/`metricsFor` 接线；`QuicConnectionNegotiator` 的 Phase5 diagnostics 注册自动保留。冲突解决规则：`MISCONFIGURED` 记 `recordFailure(CLIENT,"pin-config","MISCONFIGURED")`、不记 fallback；`USE_PLAIN_TCP_UNCONFIGURED` 仍记 `recordFallback(NO_PIN)` | §3.2；rebase 后全量 50 类 / 276 tests 全过 |
