# 回滚步骤

> 适用基线：`main` `a03606b`（模组 `0.1.0-alpha.1`）。配置字段见 [configuration.md](configuration.md)；升级步骤见 [upgrade.md](upgrade.md)。

## 1. 什么时候回滚

出现以下情况时优先恢复到上一个已知良好版本，再离线定位问题：

- 服务端升级后无法启动、启动后没有 `LSF QUIC listening`，或错误只在回退版本后消失；
- 大量玩家 / 客户端升级后出现非防火墙、非 Pin 配置原因的连接失败或回归；
- 新版本有安全、资源或兼容性问题（证书校验相关回归不要继续运行）。

如果只是个别玩家 Pin 写错、客户端漏装模组、UDP 未放行或配置笔误，先按 [troubleshooting.md](troubleshooting.md) 修正，不要用回滚掩盖配置错误。回滚不能也不会绕过 Pin 校验。

## 2. 回滚依赖的前置准备（升级前就应完成）

- 保留上一个已知良好版本的 JAR 文件及其 SHA-256、版本号；不要只保留新版本；
- 备份旧版 `config/lsf_quic-common.toml`、证书与私钥（成对）、`server.properties`、世界与 `mods/` 列表；
- 在隔离目录 / 25570 测试端口预演过恢复（绝不使用正式 25565 做演练）；
- 知道旧版 / 新版对 `/1` `/2` `/3` 的配置要求与证书身份；清晰记录当前的证书指纹与客户端 Pin 台账（current / previous，含 `previous_until`）。

如果这些准备没做：先立刻把现状日志、配置、证书备份出来，再以下文尽可能回退，并接受配置 / 证书可能无法精确还原的风险。

## 3. 服务端回滚步骤

1. **先保存现场**：把当前 `logs/` 相关日志、`/lsfquic status|players|connections|diagnostics` 输出（权限 3 / 控制台）、当前 JAR 文件名与哈希、当前配置复制到受控的证据目录。不要先覆盖日志；这些内容可能含地址 / 玩家标识，按 [troubleshooting.md](troubleshooting.md) 脱敏后再外发。
2. 正常停服：控制台 / 受控 RCON 执行 `stop`，等待进程完全退出；确认 `<server-port>` 的 TCP 与 UDP 已释放。必须强制结束时，注意 spill 目录可能残留（见第 5 节）。
3. 替换 JAR：从 `mods/` 移除新版本，把**升级前保留的旧版 JAR** 放回；确认 `mods/` 中只有一个 `lsf_quic-*.jar`。
4. 恢复配置：若新版本在升级时校正 / 改写过 `config/lsf_quic-common.toml`，或在排查中发现配置被改，恢复升级前备份；否则对配置做 diff 后保留原样即可。配置文件丢失时 NeoForge 可能重新生成默认值、丢掉自定义设置或安全项，**务必用备份恢复并逐项核对**。
5. 处理证书 / 私钥：
   - 如果升级没有动证书且文件完好：保留原样（身份相同，客户端 Pin 不用改）；
   - 如果升级期间损坏 / 被替换 / 你正在撤回一次证书轮换：只有 **T 之前**可以恢复旧证书 / 旧私钥并继续依赖已更新客户端的 previous Pin；T 之后旧 Pin 已过期，恢复旧证书必须重新带外发布 Pin（见 [certificate-management.md](certificate-management.md) §5）；
   - 如果证书已换新且部分客户端已更新，不要盲目「回滚」证书让已更新客户端失去信任；先明确你要回到哪一对证书身份，再按 Pin 台账同步客户端配置。绝不要通过删除 Pin / 关闭校验解决 `PIN_MISMATCH`。
6. 启动旧版本；核对日志：模组加载成功、`LSF QUIC server certificate SHA-256` 与目标一致、`LSF QUIC listening on udp://...:<port>`、无启动异常或配置错误。
7. 用隔离测试客户端验证 `via QUIC` / 对应 ALPN 日志、登录移动正常；执行 `/lsfquic status` 确认 `RUNNING`。观察一段时间的日志后再宣布恢复。
8. 确认 TCP / UDP 防火墙规则仍正确；若升级时调整过端口或规则，记得一起恢复。

## 4. 客户端回滚步骤

1. 关闭 Minecraft；保存当前客户端日志与配置。
2. 从 `mods/` 移除新版本，放回旧版 JAR；保持只存在一个版本。
3. 若客户端配置被新版本改写，恢复升级前备份的 `config/lsf_quic-common.toml`；确保 `trusted_server_pins` 中的 current / previous 与服务端所持证书一致。
4. 重启并连接；确认日志出现 `via QUIC` 或 `via ALPN lsf-quic/2` / `lsf-quic/3`。若只回滚了一端（服务端仍是新版或客户端仍是新版），双方会按 ALPN 能力探测；这种混合组合只有传输层 loopback 证据，请尽快把两端恢复到同一已知良好版本。
5. 如回滚后出现 `PIN_MISMATCH` / `CERTIFICATE_INVALID`：这是证书身份与本地 Pin 不一致，应核对服务端日志指纹并按 [certificate-management.md](certificate-management.md) 带外更新；不要用删除 Pin 或让服务器关闭校验来解决。

> **应急降级为原版 TCP**：如果必须在排查期间先恢复玩家连通性，管理员可以在维护窗口内让受影响的客户端移除 `lsf_quic` 模组（或设置 `client.enabled=false`），或在服务端停止模组（移除 JAR 并重启）。这会让所有客户端回到原版 TCP，是明确的传输层降级而不是「修复 Pin 错误」；记录该变更并在问题解决后按 Pin 流程恢复。不要为此开启 `prevent-proxy-connections` 或忽略证书错误。

## 5. 特殊回滚情形

| 情形 | 处理要点 |
|---|---|
| 只回滚服务端 / 只回滚客户端 | 双方按 ALPN `/1` `/2` `/3` 取共同能力；失败时可能回退到更低层或 TCP（非安全失败）。这仅是兼容路径，不等同于完整验证；尽量两端一起回滚。 |
| 证书轮换窗口内回滚服务端证书 | T 之前：恢复旧证书对并重启；已更新客户端（旧指纹记为 previous）可继续连，旧客户端（旧指纹仍为 current）也可连。T 之后：旧 previous 已拒绝，需要重新带外配置 Pin。 |
| 证书 / 私钥损坏或丢失 | 有备份按 [backup-and-restore.md](backup-and-restore.md) 成对恢复；无备份只能生成新身份并带外更新所有客户端 Pin，不能回滚成旧身份。 |
| 配置被新版本改写 / 校验失败 | 恢复升级前备份；以 [configuration.md](configuration.md) 核对新版本字段；不要手改范围外值绕过校验。 |
| 强制杀进程 / 崩溃后的 spill 残留 | 确认进程退出后，只清理配置的 spill 目录内 `lsf-quic-spool-*` 会话目录；spill 不参与回滚且无崩溃恢复（[backup-and-restore.md](backup-and-restore.md) §4）。 |
| 升级同时升级了 Minecraft / NeoForge / Youer | 世界与平台数据可能已被新版本改写，平台本身未必能安全降级。先还原整个服务端目录与世界的升级前备份，并确认支持矩阵；模组回滚不能替代平台回滚。 |
| 新版本新增了配置字段 / 默认值 | 恢复旧配置备份（不要拿新配置直接配旧版本）；字段说明与兼容性见 [configuration.md](configuration.md) 与发布说明。 |

## 6. 回滚后的验证与收尾

- [ ] 只有一个已知良好版本的 JAR；启动日志无异常；证书指纹与 Pin 台账一致
- [ ] `LSF QUIC listening` 出现；TCP（`Starting Minecraft server on`）正常
- [ ] `/lsfquic status` 为 `RUNNING`；如相关，检查 `/lsfquic diagnostics` 的最近失败标签
- [ ] 隔离测试客户端日志为 `via QUIC` / `via ALPN lsf-quic/...`；玩家实际登录与游戏正常
- [ ] 没有遗留临时防火墙规则、测试端口开放或过宽的权限；私钥 / 备份访问受控
- [ ] 升级前备份与世界仍保留；将故障日志、时间线、版本与 JAR 哈希记录到事件 / 问题单（脱敏后）
- [ ] 在找到根因并经过隔离验证前，不要再次升级；更新运行手册与已知问题清单

## 7. 相关文档

- [upgrade.md](upgrade.md) · [backup-and-restore.md](backup-and-restore.md) · [certificate-management.md](certificate-management.md)
- [troubleshooting.md](troubleshooting.md) · [configuration.md](configuration.md) · [firewall.md](firewall.md)
- [../development/release-process.md](../development/release-process.md)
