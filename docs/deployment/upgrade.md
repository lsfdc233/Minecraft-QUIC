# 升级步骤

> 适用基线：`main` `a03606b`（模组 `0.1.0-alpha.1`）。配置与迁移规则以 [configuration.md](configuration.md) 为准；正式发布 / CI 流程见 [release-process.md](../development/release-process.md)。

## 1. 升级前必须知道的

- 当前仓库没有 `CHANGELOG.md`，也没有正式 1.0 发布产物；`0.1.0-alpha.1` 仍是 alpha。将来升级前请先读对应版本的发布说明 / CHANGELOG 与 [configuration.md](configuration.md)，并以其中写明的支持范围和已知限制为准。
- 平台要求（`neoforge.mods.toml` / `gradle.properties`）：Minecraft 1.21.1、NeoForge `>= 21.1.264`、Java 21。超出这些范围需要重新评估兼容性。
- **两端应尽量同步升级到同一版本**。已经验证过的混合版本行为只在传输层 ALPN 层面：高版本客户端按 `/3` → `/2` → `/1` 探测，低版本服务端/客户端按自己支持的能力响应；自动测试覆盖了 `/1` `/2` `/3` 的 ALPN 能力组合，但没有完整实机混合版本矩阵。不要让这个结论外推到同 ALPN 内的不兼容帧格式或所有开关组合。
- 升级通常会复用现有 `config/lsf_quic-common.toml` 和 `config/lsf_quic/` 证书 / 私钥；**只要证书文件未变、端点未变，客户端 Pin 就不需要改**。任何涉及证书、端口或默认值的变更都要按发布说明另行处理。
- 5F 兼容矩阵与 6A 配置迁移 / 6E CI 发布由各自任务维护；如这些文档与本节基线描述不同，先以对应文档 / 发布说明为准并在隔离环境验证。

## 2. 升级前检查清单

- [ ] 读新版本发布说明、配置参考与协议变更说明；确认 Minecraft / NeoForge / Java / Youer 版本以及 `/1`、`/2`、`/3` 能力要求。
- [ ] 记录当前版本：JAR 文件名、`SHA-256`、模组版本；保存 `/lsfquic status` 与 `/lsfquic diagnostics`（权限 3）升级前快照；记录服务端证书指纹与客户端 Pin 台账。
- [ ] 备份：证书与私钥成对、`config/lsf_quic-common.toml`、`server.properties`、`mods/` 列表与世界（见 [backup-and-restore.md](backup-and-restore.md)）。
- [ ] **保留旧版 JAR**（以及其 SHA-256），准备好 [rollback.md](rollback.md) 的回滚步骤。
- [ ] 在独立目录 / 隔离端口（如 25570，独立证书与客户端实例）用备份副本预演升级；不要对正在服务的 25565 做试验，不要用正式服的 RCON / 世界做演练（[server-installation.md](server-installation.md) §2）。
- [ ] 安排维护窗口；通知玩家；确认磁盘余量（如启用了 spill）与防火墙规则。

## 3. 服务端升级步骤

1. 在维护窗口内通知玩家，使用控制台 / 受控 RCON 执行 `stop`，等待进程完全退出，并确认 TCP / UDP 端口已释放。
2. 复制并保存升级前日志与诊断输出；完成 §2 备份。
3. 替换 JAR：从 `mods/` 移除旧 `lsf_quic-*.jar`，放入新版本 JAR（**只保留一个** `lsf_quic` 版本）。
4. 启动服务端，观察日志：
   - `LSF QUIC Transport loaded`（模组加载）与 `Done`；
   - 是否有配置校正 / 迁移相关日志（见 §5）；
   - `LSF QUIC server certificate SHA-256: ...` 是否与升级前一致（未计划换证书时应一致）；
   - `LSF QUIC listening on udp://...:<port> (alpn=lsf-quic/1, packet_aware=..., multi_stream=...)`；
   - 是否有 `LSF QUIC failed to start`、证书文件错误、effective 配置 WARN 等。
5. 若配置被改写 / 出现新的配置项或校验警告：先停服（或至少不要放流量）并对比升级前备份；按 [configuration.md](configuration.md) 与发布说明确认新默认值和安全字段（`trusted_server_pins` 在客户端一侧、`fallback_tcp`、`project_remote_address`、spill 目录与配额）。不要靠手改范围外 / 安全关键字段来绕过校验错误。
6. 用隔离测试客户端验证：日志出现 `via QUIC` / `via ALPN lsf-quic/...`；登录、移动、执行命令、断开正常；`/lsfquic status|connections|diagnostics` 输出合理。
7. 验证通过后再放玩家进入；观察日志与性能。旧 JAR 与旧配置保留到确认不再需要回滚为止。

## 4. 客户端升级步骤

1. 完全关闭 Minecraft；备份客户端 `config/lsf_quic-common.toml`（含 Pin 列表）与旧 JAR。
2. 用新 JAR 替换 `mods/` 中的旧 `lsf_quic-*.jar`（同样只保留一个版本）。
3. 保留原配置与 Pin，重启客户端；核对日志（`LSF QUIC connected ...` / `via ALPN ...`）并连接服务器。
4. 如服务端仍在滚动升级的旧版本：客户端可能自动探测并落到双方共有的 `/1`、`/2` 或 `/3`，也可能走 TCP；关注日志确认实际路径。优先缩短版本不一致窗口并两端一起升级；不要假设所有混合组合都通过实机验证。
5. 如客户端启动报配置相关警告，按 [configuration.md](configuration.md) 处理；安全字段不要绕过。

## 5. 配置、证书与磁盘在升级时的注意事项

- **配置迁移**：截至 a03606b，没有自定义配置版本号或迁移器；`QuicConfig` 由 NeoForge `ModConfigSpec` 定义，字段变更依赖 NeoForge 的配置加载 / 校正行为。实际 smoke 中看到过 `Configuration file ... is not correct. Correcting`（NeoForge 会纠正不合法配置）。具体字段迁移、默认值变化与范围校验以 [configuration.md](configuration.md) 和发布说明为准；升级前备份，升级后对比。
- 读取时机：NeoForge 层面所有字段均为 `RestartType.NONE`（无强制重启标记），但服务端监听 / 协议开关 / 证书 / 限制与超时等只在服务端启动时读取，修改后需重启才生效；客户端配置在每个新连接时读取（已有连接不变）；spill 配置在每个多流 session 建立时读取。不要热改后立即判断生效；完整说明见 [configuration.md](configuration.md)。
- **证书**：升级不改变证书身份时应保留 `certificate_path` / `private_key_path` 指向的文件；若日志显示指纹变新，说明服务端用了不同证书（例如两份文件都缺失且自动生成了新身份）——在让玩家连接前先按 [certificate-management.md](certificate-management.md) 走带外 Pin 更新，或恢复正确的证书对。
- **Spill**：升级前正常停服；`config/lsf_quic/spool/` 下的临时目录不是迁移数据，残留可在确认停服后清理（[backup-and-restore.md](backup-and-restore.md) §4.5）。启用 spill 时先用 `per_stream_bytes <= total_bytes` 的有效配置，并核对磁盘余量。
- **诊断数据**：活动连接 / 计数 / 最近失败只在内存中，重启清零；升级前要留存的输出自行保存。
- **日志 / 隐私**：升级前后日志都可能包含地址 / 玩家标识；保存与提交问题材料前先脱敏（[troubleshooting.md](troubleshooting.md)）。

## 6. 升级后验收清单

- [ ] 服务端：模组加载、`LSF QUIC listening`、证书指纹符合预期；无非法配置 / 启动错误
- [ ] 日志中的 `packet_aware` / `multi_stream` 与你的配置目标一致
- [ ] `/lsfquic status` 为 `RUNNING`、监听端口正确、计数正常（记住 `/1` raw 不计入 active connections）
- [ ] 测试客户端：`via QUIC` / 对应 ALPN 日志；登录、移动、常用命令与断开正常
- [ ] 若启用了 `project_remote_address` 或 spill：在隔离环境按各自文档验证并确认边界
- [ ] 记录新版本 / JAR SHA-256 / 升级时间 / 验证结果；保留旧 JAR 与备份

## 7. 失败时

若启动失败、明显回归或范围外断连：先保存现场，再按 [rollback.md](rollback.md) 回滚；不要用删除 Pin、关闭校验或打开不安全的 TCP 回退来「修复」。

## 8. 相关文档

- [rollback.md](rollback.md) · [backup-and-restore.md](backup-and-restore.md) · [certificate-management.md](certificate-management.md)
- [configuration.md](configuration.md) · [troubleshooting.md](troubleshooting.md)
- [../development/release-process.md](../development/release-process.md) · [../development/build.md](../development/build.md)
- [../testing-phase4f-compat.md](../testing-phase4f-compat.md) — 目前仅 ALPN 层的混合版本 / 能力矩阵证据
