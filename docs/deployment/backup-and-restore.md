# 备份、恢复与 Spill 磁盘管理

> 适用基线：`main` `a03606b`。配置字段见 [configuration.md](configuration.md)；证书与 Pin 规则见 [certificate-management.md](certificate-management.md)。

## 1. 需要备份什么

| 对象（默认位置相对服务端目录 / `config/`） | 重要性 | 说明 |
|---|---|---|
| `config/lsf_quic/server-cert.pem` 与 `config/lsf_quic/server-key.pem` | **最高**：服务端身份 | 必须**成对**备份。恢复同一对文件 = 同一指纹，客户端 Pin 无需修改；丢失 / 损坏会导致旧 Pin 全部不可用，只能换新身份并带外更新所有客户端。 |
| `config/lsf_quic-common.toml` | 高 | `[server]`、`[multi_stream_spill]` 与 `[client]` 的本地配置。含安全开关（如 `project_remote_address`、`fallback_tcp`）和 Pin 列表；恢复后需要重启。 |
| `server.properties`（`server-port`、`online-mode`、`prevent-proxy-connections=false` 等）、`ops.json`、白名单、`mods/` 列表与每个 JAR 的 SHA-256、Youer / NeoForge / Minecraft / Java 版本 | 高（整服基线） | 排障与回滚时要知道当时到底跑了什么。RCON 密码等凭据不要明文并入备份说明。 |
| 世界存档 `world/`（及你启用的其它维度 / 插件数据） | 高（常规服务器运维） | 属于通用服务端备份，不在模组内自动处理；请在停服或一致的快照点备份。 |
| 服务端指纹台账 | 中 | 从启动日志或 `openssl` 记录的指纹，以及每个 `host:port` 的 current / previous 截止时刻；用于确认恢复后身份仍是客户端信任的那个。指纹不是密钥。 |
| `config/lsf_quic/spool/`（默认 spill 目录） | **不要备份** | 临时明文缓冲区，非恢复日志；见 §4。强制退出后可能有残留，按 §4 清理。 |
| 日志（`logs/`） | 可选、谨慎 | 可能含地址、玩家名、UUID、聊天等；不要长期无保护归档或随工单公开，见 [troubleshooting.md](troubleshooting.md)。 |

> 诊断计数、fallback / reconnect 计数、最近失败只存在内存中，重启清零，**不是**需要备份的状态。

## 2. 备份步骤（建议在每次升级 / 轮换 / 改端口之前做）

1. 正常 `stop` 服务端并等待进程完全退出（备份证书、配置时不要热复制；世界备份也建议停服或使用一致性快照）。
2. 把证书、私钥与配置复制到带日期和版本号的受控目录（建议离线 + 加密 + 严格权限）。PowerShell 示例（把占位路径换成本机路径）：

   ```powershell
   $src = "<server-dir>/config"
   $dst = "<offline-backup>/lsf_quic-<date>"
   New-Item -ItemType Directory -Force -Path $dst | Out-Null
   Copy-Item -LiteralPath "$src/lsf_quic-common.toml", "$src/lsf_quic/server-cert.pem", "$src/lsf_quic/server-key.pem" -Destination $dst
   Get-FileHash "$dst/server-cert.pem" -Algorithm SHA256
   ```

3. 验证备份里的证书与私钥匹配（OpenSSL 环境）：

   ```bash
   openssl x509 -in server-cert.pem -noout -pubkey > cert-pub.pem
   openssl pkey -in server-key.pem -pubout > key-pub.pem
   # 两个文件的 SHA-256 应相同（临时公钥文件用完删除）
   openssl dgst -sha256 cert-pub.pem key-pub.pem
   ```

4. 记录指纹：`openssl x509 -in server-cert.pem -outform DER | openssl dgst -sha256`（转小写、去掉前缀）或 `openssl x509 -in server-cert.pem -noout -fingerprint -sha256`；与启动日志的 `LSF QUIC server certificate SHA-256` 以及客户端 current Pin 核对。
5. 限制访问：私钥与备份只允许管理员 / 服务账户读取；POSIX 上模组生成时为 `rw-------`，复制后请确认权限保持；Windows 请设置 NTFS ACL。不要把备份提交进 Git 或同步到公共网盘。
6. **恢复演练**：把备份复制到独立的测试服务端目录，用 `server-port=25570` 启动，独立客户端 Pin 指向 `127.0.0.1:25570` 验证日志指纹与 QUIC 连接；不要对正式 25565 做恢复演练。演练后删除测试目录或隔离保存。
7. 每次计划轮换前保留旧一对证书；确认所有客户端迁移并过 T 后再按安全策略销毁旧私钥。

## 3. 恢复步骤

### 3.1 同一身份恢复（首选）

1. 正常停止服务端并等待退出。
2. 从备份把 `server-cert.pem` 与 `server-key.pem` **成对**复制回 `server.certificate_path` / `server.private_key_path` 对应路径（默认 `config/lsf_quic/`；若配置了绝对路径则按配置）。确认文件权限。
3. 启动；核对 `LSF QUIC server certificate SHA-256: ...` 与备份记录 / 客户端 Pin 相同；应有 `LSF QUIC listening on udp://...`。
4. 用测试客户端验证 `via QUIC`（或对应 ALPN 日志）；`/lsfquic status` 确认 `RUNNING`。同一身份恢复时**客户端无需修改 Pin**。
5. 如需恢复配置 / 世界，一并恢复后重启并检查日志。

### 3.2 证书缺失、损坏或只有一份

- 先看日志判断：只有一份文件 → `only one of certificate/key exists ... QUIC disabled, TCP unaffected`；自动生成关闭且两份缺失 → `certificate files are missing and auto_generate_certificate=false; QUIC disabled, TCP unaffected`；加载失败 → `LSF QUIC failed to start; ... vanilla TCP only`。此时 TCP 仍可服务，QUIC 不可用。
- 有备份：按 §3.1 恢复两份文件后重启。
- 没有备份 / 身份不可恢复：让服务端生成或安装**全新**证书（见 [certificate-management.md](certificate-management.md) §6），把新指纹带外发给所有客户端，更新他们 `trusted_server_pins` 的 current 行。新身份之前的连接会以 `PIN_MISMATCH` 被拒绝且不回退 TCP，这是预期行为。
- 不要只恢复证书而保留另一把私钥，也不要用「删除 Pin」或「打开 TCP 回退」来处理身份损坏。

### 3.3 配置恢复与版本不一致

- 升级后若新版本重写过配置（日志可能有 `Configuration file ... is not correct. Correcting`），不要直接拿旧配置文件覆盖新版本而不看差异：先对照 [configuration.md](configuration.md) 与发布说明，按 [upgrade.md](upgrade.md) 处理字段新增 / 弃用 / 迁移。
- 回退到旧版本时，配置若被新版本改写过，建议恢复升级前备份的配置（见 [rollback.md](rollback.md)）。
- 恢复配置后重启；核对安全相关项（`trusted_server_pins`、`fallback_tcp`、`project_remote_address` 等）。配置改动按重启生效。

### 3.4 整服 / 换机恢复

1. 准备相同（或已确认兼容的）服务端平台与模组版本，恢复世界、`mods/`、`server.properties`、`config/`（含证书 / 私钥）。
2. 若对外仍是同一个 `host:port`，同证书 = 客户端原 Pin 仍有效；若 host 或 port 改变，客户端 Pin 绑定会失效，需要按新端点重新发布 Pin。
3. 按 §3.1 验证指纹、监听与客户端连接；检查 `prevent-proxy-connections=false`、`server-port` 等。

### 3.5 恢复验证清单

- [ ] 日志显示 `LSF QUIC server certificate SHA-256` 与预期一致（或已按新身份流程带外通知客户端）
- [ ] 日志显示 `LSF QUIC listening on udp://...:<port>`，且 TCP 监听正常
- [ ] 防火墙 UDP / TCP 规则仍在（见 [firewall.md](firewall.md)）
- [ ] 隔离测试客户端能走 QUIC，日志为 `via QUIC` / `via ALPN lsf-quic/...`
- [ ] `/lsfquic status`（权限 ≥2）为 `RUNNING`；`/lsfquic connections` / `diagnostics` 按需查看（注意默认 `/1` raw 不进入逐连接统计）
- [ ] 玩家能正常登录；无持续 `PIN_MISMATCH` / `CERTIFICATE_INVALID` 日志

## 4. Spill 目录、配额与磁盘清理

### 4.1 它是什么

Spill 是 `/3` 五流 relay 的**可选**有界临时缓冲：某条流的内存队列达到高水位时，把该流尚未发送的帧写入会话级临时文件，让其它高优先级流仍能前进；配额满时退回原来的「暂停上传读」行为。它是临时交接区，**不是**恢复日志、不会在崩溃后恢复会话，默认**关闭**。

服务端与客户端使用同一份 `[multi_stream_spill]` common 配置，双方各自读取自己那台的配置；只有实际运行 `/3` 五流 relay 的一侧才会打开 spill。

### 4.2 默认值（`QuicConfig`，a03606b）

```toml
[multi_stream_spill]
enabled = false
directory = "lsf_quic/spool"   # 相对 config/，除非填绝对路径
per_stream_bytes = 8388608     # 8 MiB；含 12 字节记录头
total_bytes = 16777216         # 16 MiB；一个会话全部流合计，含记录头
```

- 范围：`per_stream_bytes` 1024–512 MiB；`total_bytes` 1024–1 GiB；启用时要求 `per_stream_bytes <= total_bytes`，且 `directory` 不能为空；否则配置校验报错。
- 默认的 8 MiB / 16 MiB 指**每个会话**的配额，不是整台服务器总上限。按默认 `max_connections=256` 做最坏情况粗估：256 × 16 MiB = 4 GiB（仅为配额上界估算，不含文件系统开销与其它程序占用）。请为逐会话上限 × 并发会话数预留磁盘余量，或调低配额 / 并发。

### 4.3 磁盘上的形态与生命周期

- 每个 `/3` relay 会话在 `directory` 下创建 `lsf-quic-spool-<随机>/`；每条流第一次 spill 时才惰性创建 `stream-<type>-<随机>.spill`（例如 `stream-bulk-*.spill`）。
- 记录为 `[int wireLength][wire bytes][long enqueueNanos]`，内容是**明文 Minecraft 帧**；FIFO 读取。配额按待处理记录字节（含 12 字节头）计算。
- 部分排空时会 compaction 回收已消费前缀，完全排空会 truncate 到 0；只要 quota 与文件系统正常，文件大小被限制在 per-stream / total 配额内。
- 正常结束（正常断开、失败中止、stop）时 `close()` 尽力删除文件与会话目录；这是 best effort（Windows 句柄占用等可能失败）。没有跨重启清理器或崩溃恢复：强制杀进程 / 断电后可能残留 `lsf-quic-spool-*` 目录，需要人工确认并清理。
- spill 打开 / 读写出错会使该 relay 会话失败并断开（fail-closed），但不会让整个服务端崩溃；日志有对应 WARN（如 `could not open spill valve`、`spill refill failed`、`upload failed`）。

### 4.4 观测与告警

- 启动 relay 时（若启用）：`LSF QUIC multi-stream relay <thread> spill valve enabled: dir=<session dir>, perStreamBytes=..., totalBytes=...`。
- 会话结束：`LSF QUIC multi-stream relay <thread> spill summary: appendedFrames=..., deliveredFrames=..., pendingBytes=...`。
- `/lsfquic connections` / `diagnostics`（需权限 3；仅统计被跟踪的 packet-aware 连接）：`spill: enabled=..., pending ... file ... appended ... delivered ... compactions=..., truncations=...`，每流还有 `spill=...`。`file` 是当前文件逻辑写入量合计，并发瞬间可能与磁盘大小短暂不一致。
- 文件系统检查（只读；服务端运行时不要删除）：Windows `Get-ChildItem -LiteralPath "<server-dir>/config/lsf_quic/spool" -Recurse -File | Measure-Object Length -Sum`；Linux `du -sh <server-dir>/config/lsf_quic/spool`。
- 磁盘写满 / 权限错误 / 目录不可写不属于自动恢复范围：先查日志、释放空间 / 修权限，再让玩家重连。

### 4.5 清理残留 spill

正常停止时无需手工清理。仅在**确认服务端已完全停止**（无残留 Java 进程、无 relay 在使用目录）后，才删除旧的会话目录：

```powershell
$spool = (Resolve-Path "<server-dir>/config/lsf_quic/spool").Path   # 若改过 directory，请改成实际解析后的路径
Get-ChildItem -LiteralPath $spool -Directory -Filter "lsf-quic-spool-*"   # 先列出核对
# 确认服务已停、路径与列表无误后再删除：
Get-ChildItem -LiteralPath $spool -Directory -Filter "lsf-quic-spool-*" | Remove-Item -Recurse -Force
```

- 不要对运行中的服务端删除其会话目录，也不要删除/清空整个 `spool` 根目录以外的路径；若自定义了 `directory`，先确认实际绝对路径。
- 删除 spill 数据不需要恢复；该会话本来就不具备崩溃恢复语义，重连会建立新会话。

### 4.6 隐私与备份

- spill 文件是**明文 Minecraft 帧**，可能包含聊天、命令、容器 / 背包变化、实体与玩家数据等。只放在受控的本地磁盘，限制目录权限；**不要**把它纳入备份、同步盘或分享包。
- 它默认不启用；若启用，请按上面的配额与磁盘监控运行。不要为了「防丢包」把它当持久化机制。

## 5. 相关文档与证据

- [certificate-management.md](certificate-management.md) · [upgrade.md](upgrade.md) · [rollback.md](rollback.md) · [troubleshooting.md](troubleshooting.md)
- [../testing-phase4-spill.md](../testing-phase4-spill.md) — spill 真实自动 harness 与配额 / compaction / cleanup 证据
- [../testing-phase4d-lifecycle.md](../testing-phase4d-lifecycle.md) — 黑洞 / 断线 / 重启下的 spill 目录与线程清理证据
- [../research/phase4-spill-performance.md](../research/phase4-spill-performance.md)
