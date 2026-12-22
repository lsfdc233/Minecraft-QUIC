# 证书、Pin 与轮换

> 适用基线：`main` `a03606b`。本文依据 `QuicTls`、`PinnedTrustManager`、`PinRotationPolicy`、`ServerPinResolver`、`QuicServerService` 的实际实现与 [../testing-phase4e-pin.md](../testing-phase4e-pin.md) 的证据。配置字段总表见 [configuration.md](configuration.md)。

## 1. 身份模型（必须先理解）

- 服务端用一张**自签叶子证书**证明身份，TLS 1.3 承载 QUIC。客户端只信任本地配置里该端点的**叶子证书 DER 的 SHA-256 指纹（Pin）**。
- Pin 模式下不做主机名校验（身份由指纹承担），但叶子证书自身的有效期仍然强制校验（`checkValidity()`）。
- 没有 CA / PKI、OCSP、CRL、证书透明度；没有 TOFU（首次使用即信任），也没有任何通过 QUIC / TCP 在线学习、续期或替换 Pin 的协议。新 Pin 只能通过可信带外渠道人工写入客户端本地配置。
- 私钥只留在服务端；客户端只需要 64 位十六进制指纹。私钥泄露 = 旧身份泄露，应立刻换新密钥并取消旧 Pin 的宽限。
- 当前实现只用**一张服务端证书**，不能同时持新旧两张证书或热切换；轮换靠客户端的 current + previous 双 Pin 过渡在重启时完成。

## 2. 证书文件与默认行为

| 配置键 | 默认值（相对 `config/`，除非填绝对路径） |
|---|---|
| `server.certificate_path` | `lsf_quic/server-cert.pem` |
| `server.private_key_path` | `lsf_quic/server-key.pem` |
| `server.auto_generate_certificate` | `true` |

当 `server.auto_generate_certificate=true` 且**两个文件都不存在**时，服务端首次启动会生成：

- RSA-2048 密钥对与自签叶子证书，签名算法 SHA256withRSA；CN 为 `LSF QUIC Server`，SAN 含 `localhost` 与 `127.0.0.1`；有效期 **3650 天**（`notBefore` 略早于生成时刻 5 分钟）；
- `server-cert.pem`（`CERTIFICATE`）与 `server-key.pem`（未加密的 PKCS#8 `PRIVATE KEY`）；生成时在支持 POSIX 权限的文件系统上把私钥设为 `rw-------`；**Windows 不自动设置 ACL**，需要管理员限制 NTFS 权限。

实际文件状态与行为：

| 状态 | 行为 | 日志线索 |
|---|---|---|
| 两份都存在且可加载 | 使用现有身份；启动日志打印其 SHA-256 | `LSF QUIC server certificate SHA-256: ...` |
| 两份都缺失且 `auto_generate_certificate=true` | 生成**全新身份**（指纹改变，旧 Pin 全部失效） | `LSF QUIC generated self-signed certificate at ...` |
| 两份都缺失且 `auto_generate_certificate=false` | 禁用 QUIC，TCP 照常服务 | `LSF QUIC: certificate files are missing and auto_generate_certificate=false; QUIC disabled, TCP unaffected` |
| 只有证书或只有私钥 | 禁用 QUIC，TCP 照常服务 | `LSF QUIC: only one of certificate/key exists (... vs ...); fix or remove both. QUIC disabled, TCP unaffected` |
| 文件存在但读取 / 解析失败、证书与私钥不匹配 | 启动 QUIC 失败，TCP 照常服务 | `LSF QUIC failed to start; the server keeps running with vanilla TCP only`（带异常栈） |

其他边界：没有自动续期、没有到期前告警、没有证书管理 CLI；修改 / 替换证书需要**重启服务端**。证书过期后即使指纹匹配，客户端也会以 `CERTIFICATE_EXPIRED` 拒绝（`Category.SECURITY`，不回退 TCP），所以必须提前计划轮换。

## 3. 获取指纹

最可靠来源是服务端启动日志：

```text
LSF QUIC server certificate SHA-256: <64 hex>
Add a client pin line: <server-host>:<port>=<64 hex> (in config/lsf_quic-common.toml, [client] trusted_server_pins)
```

也可以从证书文件自行计算（需要 OpenSSL；指纹是**证书 DER 的 SHA-256**，不是 PEM 文件文本的哈希）：

```bash
openssl x509 -in config/lsf_quic/server-cert.pem -outform DER | openssl dgst -sha256
# 输出形如  SHA2-256(stdin)= <64 hex>，去掉前缀并转为小写后使用
```

把指纹发给客户端时请走**可信带外渠道**（管理员亲自编辑 / 受控分发 / 服务端控制台等）。日志里的指纹是公开身份，不是私钥，但不要连带泄露配置文件或私钥。

## 4. 客户端 Pin 语法与匹配规则

客户端配置键是 `[client] trusted_server_pins`（字符串列表）：

```toml
[client]
trusted_server_pins = [
  # current：当前证书指纹（无后缀）
  "play.example.com:25565=<NEW_FINGERPRINT_64_HEX>",
  # previous：旧证书指纹，只在 previous_until 之前被接受
  "play.example.com:25565=<OLD_FINGERPRINT_64_HEX>;previous_until=2027-01-15T00:00:00Z",
]
```

**端点匹配**

- `host` 必须与玩家在 Minecraft 多人游戏界面输入的主机名一致（大小写不敏感）；`port` 必须精确匹配。用域名连接就不要只写解析后的 IP；未绑定端点的裸指纹会被警告并忽略。
- IPv6 必须加方括号：`[::1]:25565=<hex>`。
- 指纹可以是 64 位 hex，也接受冒号、空格、短横线分隔（解析时会去除）；建议统一用连续小写 hex。

**current 与 previous**

- `host:port=HEX`（无分号属性）= current。每个端点只使用配置顺序中**第一个** current；后续 current 会 WARN 并忽略。
- `host:port=HEX;previous_until=<instant>` = previous。`previous_until` 必须显式存在，采用带 `Z` 或 offset 的 ISO-8601 date-time（如 `2027-01-15T00:00:00Z`、`2027-01-15T08:00:00+08:00`）；纯日期、无时区时间、未知属性名（如 `expires=`）、重复或空属性、非法 hex 都会让该条目无效。
- 每个端点至多一个 previous（第一个生效）；previous 与 current 指纹相同会被警告并忽略。
- previous 仅在 `now < previous_until`（严格早于）时被接受；`now == previous_until` 及之后一律拒绝，返回 `PREVIOUS_PIN_EXPIRED`。到期判断用**客户端系统 UTC 时钟**（每次 TLS 握手判断）；客户端时钟回拨可能延长窗口，建议启用 NTP。
- 已过期的 previous 条目仍在解析后的策略中（不是解析期报错）；当服务端出示旧证书时会被拒绝，而新证书仍可经 current 正常连接。
- `previous_until` 没有硬性上限；请按运维规范取切换后 7–30 天，并保证它**早于旧证书的 `notAfter`**（留安全余量）。

**配置错误与 fail-closed**

| 配置情况 | 结果 | 客户端日志线索 |
|---|---|---|
| 该端点没有任何可归属条目 | `UNCONFIGURED`：`fallback_tcp=true` 时直接普通 TCP；`fallback_tcp=false` 时拒绝连接 | `LSF QUIC: no certificate pin configured for ...; using normal TCP` |
| 有 Pin 意图但没有可用 current（只有 previous，或该端点的 current / previous 条目畸形） | `MISCONFIGURED`：**拨号前**拒绝，既不 QUIC 也不 TCP，即使 `fallback_tcp=true` | `LSF QUIC: certificate pin configuration for ... is invalid (...); refusing to connect and refusing plaintext TCP fallback` |
| 有效 current + 同端点畸形附加条目 | `CONFIGURED`，使用 current；附加条目只告警 | `LSF QUIC: ignoring invalid client pin entry ...` 等 WARN |
| 无法归属到任何端点的垃圾 / 裸 hex | 只告警并忽略，不影响其它端点 | `ignoring endpoint-independent pin; bind it as <host>:<port>=<sha256>` |

常见 WARN：`ignoring invalid client pin entry ...`、`previous pin configured for <host>:<port> without a current pin; ignoring the previous pin`、`multiple current pins configured for <host>:<port>; using the first one`、`previous pin for <host>:<port> repeats the current fingerprint; ignoring the previous pin`。

**安全失败（`Category.SECURITY`，`fallbackAllowed=false`，绝不回退 TCP）**

| 触发 | `SecurityFailureReason` | 粗 `failureKind` |
|---|---|---|
| 服务端证书指纹匹配不到任何允许的 Pin | `PIN_MISMATCH` | `PIN_MISMATCH` |
| 只匹配 previous，但 `now >= previous_until` | `PREVIOUS_PIN_EXPIRED` | `PIN_MISMATCH` |
| Pin 绑定到了别的 `host:port` | `PIN_SCOPE_MISMATCH` | `PIN_MISMATCH` |
| 指纹匹配但叶子证书已过期 | `CERTIFICATE_EXPIRED` | `CERTIFICATE_INVALID` |
| 指纹匹配但叶子证书尚未生效 | `CERTIFICATE_NOT_YET_VALID` | `CERTIFICATE_INVALID` |
| 证书缺失 / 无效 / 其它校验失败 | `NO_SERVER_CERTIFICATE` / `CERTIFICATE_INVALID` 等 | `CERTIFICATE_INVALID` |

错误消息会包含 expected（当前 / previous 指纹与截止时刻（如有））、actual 指纹以及「通过带外渠道更新 `trusted_server_pins`」的指引；不包含私钥。

## 5. 计划内轮换（current / previous 双 Pin 过渡）

核心原则：**先让客户端同时信任新（current）与旧（previous，带到期时刻 T），然后再在 T 之前把服务端证书换成新身份。** 旧客户端不会被悄悄升级信任；切换后会得到明确的 `PIN_MISMATCH`，需要带外补发新 Pin。

时间线：

| 阶段 | 服务端证书 | 已更新客户端配置 | 旧客户端 |
|---|---|---|---|
| 0 初始 | 旧 | 旧 current | 旧 current |
| 1 发布新 Pin | 旧 | 新 current + 旧 previous（T 前） | 旧 current |
| 2 切换服务端（T 前） | 新 | 新 current 命中 | 旧 current 不匹配 → `PIN_MISMATCH`，需补发 |
| 3 T 之后 | 新 | 旧 previous 到期被拒（`PREVIOUS_PIN_EXPIRED`）；新 current 正常 | 更新后才可连接 |

**操作步骤**

1. **确定 T 并记录现状**：T 是旧 Pin 的绝对截止时刻，必须早于旧证书 `notAfter`，建议为切换完成后 7–30 天（不要设成多年）；确认服务端与所有客户端系统时钟正确（NTP）。记录旧指纹、旧证书 `notAfter`（`openssl x509 -in server-cert.pem -noout -dates`）和客户端使用的所有 `host:port` 端点。
2. **备份旧身份**：把旧 `server-cert.pem` / `server-key.pem` 成对备份到受控离线位置并验证可读（见 [backup-and-restore.md](backup-and-restore.md)）。旧私钥一旦泄露，旧 Pin 不应再被信任。
3. **准备新身份**（先不要覆盖正在使用的文件；留待第 5 步停服时一起替换）：
   - 方案 A（推荐，最少手工步骤；实际在第 5 步停服切换时执行）：让模组自行生成。停服后移走 / 删除旧的**两个**文件，启动一次即生成新证书；新指纹从启动日志读取，核对后再继续。生成前必须有已备份的旧证书与私钥。
   - 方案 B（自定义证书）：用 OpenSSL 生成同规格的 RSA-2048 自签证书与未加密私钥（应用可加载 PKCS#8 `PRIVATE KEY` 或 PKCS#1 `RSA PRIVATE KEY`；客户端在 Pin 模式下不做主机名校验，但建议仍带 `localhost` SAN）。示例（需 OpenSSL 1.1.1+，请先在隔离目录验证）：

     ```bash
     openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -keyout server-key.new.pem -out server-cert.new.pem -subj "/CN=LSF QUIC Server" -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" -addext "basicConstraints=critical,CA:FALSE" -addext "keyUsage=critical,digitalSignature,keyEncipherment" -addext "extendedKeyUsage=serverAuth"
     openssl x509 -in server-cert.new.pem -outform DER | openssl dgst -sha256
     ```

   - 记录**新指纹**（新证书 DER 的 SHA-256），不要用 PEM 文本哈希。
4. **先更新所有客户端的本地配置（带外）**：把新指纹作为 plain 行（current）加入 `trusted_server_pins`，旧行加上 `;previous_until=T`。此时服务端还持旧证书：已更新客户端通过 previous 正常连接（要求 `now < T`）；未更新客户端继续用旧 current。检查客户端日志没有 invalid pin / previous-without-current 等 WARN。**不要**通过任何在线路径分发或学习 Pin。
5. **在 T 之前切换服务端证书**：正常 `stop` 服务端并等待退出 → 把新 `server-cert.pem` 与 `server-key.pem` 成对放到配置路径（或按方案 A 让服务端用新生成的一对）→ 启动 → 核对启动日志 `LSF QUIC server certificate SHA-256` 等于已发布的新 current → 让已更新客户端连接，确认客户端日志走 QUIC 并通过。旧客户端此时会得到明确的 `PIN_MISMATCH` 错误（不回退 TCP、不自动接受新证书），请通过可信渠道补发新 Pin。
6. **T 之前可回滚**：若需撤回本次切换，停服恢复旧证书 / 旧私钥并重启；已更新客户端在 T 前可用 previous 继续信任旧证书。**T 之后** previous 过期，回滚旧证书必须重新带外发布旧指纹作为 current / previous 并重走轮换，见 [rollback.md](rollback.md)。
7. **T 之后清理**：确认所有客户端都已迁移后，从客户端配置删除旧 `;previous_until=...` 行（保留也只会被拒绝，但清理更清晰）；旧证书 / 私钥按策略归档或销毁。

## 6. 丢失、损坏、泄露与过期

| 情形 | 处理 |
|---|---|
| 有备份（首选） | 停服 → 把备份的证书与私钥**成对**恢复到配置路径 → 确认权限 → 启动 → 日志指纹应与原来一致（同一身份 = 原 Pin），客户端无需修改。 |
| 只有一份文件 / 文件损坏 / 加载失败 / 没有备份 | 先停服并修好文件对（可从备份恢复；没有备份则让服务端生成 / 安装**全新**身份）。从服务端日志取新指纹，带外发给所有客户端，把 current 行改成新指纹。**旧身份已不存在时不要**把旧 Pin 加成 previous（没有旧证书可匹配，只是扩大风险）。在客户端收到新 Pin 前，连接会以 `PIN_MISMATCH` 失败关闭；这是预期，不能用 TCP 回退或关闭校验来绕过。 |
| 私钥泄露（不是丢失） | 视为紧急事件：立刻生成**全新密钥对**（不要复用泄露密钥），马上切换，**不要给旧 Pin 任何 previous 宽限**，从所有客户端删除旧 Pin。 |
| 证书过期（即使 Pin 仍是 current） | 客户端以 `CERTIFICATE_EXPIRED` 拒绝、不回退；按 §5 提前轮换。自动生成默认 3650 天，自定义证书请注意 `notAfter`。 |
| 客户端把新 Pin 抄错 / 写错配置 | 如果该端点仍有合法 current，则认证失败为 `PIN_MISMATCH`（安全失败，无回退）；如果配置里只有 previous 或可归属条目畸形，则为 `MISCONFIGURED`（拨号前拒绝）。先核对服务端日志指纹与客户端条目，再按 §5 在窗口内回滚。**不要**关闭校验或允许 TCP 回退。 |
| 更换 `server-port` 或对外 host | Pin 绑定在客户端输入的 `host:port` 上，需要按新端点重新发布 Pin 并更新客户端配置。 |

## 7. 安全与运维要求

- 私钥文件（`server-key.pem`）只能是服务端进程 / 管理员可读；POSIX 上模组会设为 600，Windows 请自行设置 NTFS ACL。不要在工单、聊天或仓库中粘贴私钥或整套证书备份；仓库 `.gitignore` 已忽略 `*.pem`、`*.key` 等，但不要依赖它兜底。
- 备份与恢复：始终把证书与私钥成对保存；离线加密保存；换机 / 升级前备份并定期做恢复演练（见 [backup-and-restore.md](backup-and-restore.md)）。
- 只通过可信带外渠道分发指纹；客户端与服务端时间同步（NTP）；不要把 `previous_until` 设得过远。
- 不要用 `fallback_tcp=true` 或删除 Pin 来处理证书错误——安全失败在设计上就不回退，删除 Pin 只会退化为不加密的普通 TCP，失去 QUIC 与身份校验。
- 服务端启动 / 报错日志会包含指纹与异常消息（可能含端点 / 文件路径）；客户端失败日志包含 expected / actual 指纹与端点。共享日志前请按 [troubleshooting.md](troubleshooting.md) 的隐私一节脱敏。

## 8. 相关文档与证据

- [../testing-phase4e-pin.md](../testing-phase4e-pin.md) — 双 Pin 实现、测试与操作流程原始记录
- [backup-and-restore.md](backup-and-restore.md) · [upgrade.md](upgrade.md) · [rollback.md](rollback.md) · [troubleshooting.md](troubleshooting.md)
- [configuration.md](configuration.md) · [../protocol/lsf-quic-v2.md](../protocol/lsf-quic-v2.md)
