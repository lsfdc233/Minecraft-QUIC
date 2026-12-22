# LSF QUIC Transport：当前基线至 Release 1.0 收尾方案

> 方案版本：1.0-draft  
> 适用基线：Minecraft 1.21.1 / NeoForge 21.1.264 / Java 21  
> 项目基线：本地 `main` = `51820bd`  
> 文档依据：本轮提供的 `docs.zip`，结合当前最终进度说明修订  
> 目标：完成真实环境验收、生产化、Release Candidate 和 1.0.0 正式发布

---

## 0. 当前状态与方案边界

### 0.1 已完成基线

当前项目已完成 Phase 4A–4F、Phase 3 最终补验，以及 Phase 5A、5C、5D 的可自动验证范围。

最终基线记录：

- Git：`main @ 51820bd`，工作区干净（本轮上传的 `docs.zip` 是外部文档输入，不属于项目代码变更）。
- Clean build：`gradlew.bat clean build --no-build-cache --no-daemon --console=plain`。
- 测试：320 tests / 61 suites / 0 failures / 0 errors / 0 skipped。
- JAR：9,845,491 bytes。
- SHA-256：`07F6BAABD2A0B63BBDF408CF1464B3647A291831276B5DD10657C64BE03C6C25`。
- 25565 全程由既有 PID 23540 监听；未连接、未重启、未发流量。
- 临时测试服、RCON、worktree 和分支已清理。
- GitHub 推送尚未完成：`origin/main` 停在 `8bf668d`，本地领先 6 个提交。

### 0.2 已完成的关键能力

- Spill Valve 已进行真实 relay + loopback TCP + Frame v2 + permit-gated BULK 验收；覆盖单 session、8 session / 40 stream、300 轮 long/churn；实际 appended/delivered 大于 0，FIFO 和 payload 正确，pending 清零。
- Spill 持续部分排空时可能超 quota 的问题已修复；初始化失败、Windows 文件句柄占用、重复 close 清理均有处理和可观测状态。
- Failure Kind、Hostile Frame、生命周期、Pin 轮换、UDP 故障注入和兼容性自动测试已完成。
- Phase 3 的 WDRR、依赖因果、coalescing、spill 下优先级隔离及 backpressure 已补验。
- Phase 5A/5C：metrics、snapshot、formatter、权限逻辑和真实 NeoForge 命令注册已完成；真实 dedicated server + RCON 已验证四个子命令。
- Phase 5D：Kwik `getInitialRemoteAddress()` 已经接入 `/2`、`/3` 对应路径；地址投影可选，`server.project_remote_address` 默认 `false`。

### 0.3 明确未完成的事情

以下事项不得因自动化测试通过而视为完成：

1. 真实 PCL 客户端 + Youer 服务端的完整实机验收。
2. 显式启用 `server.project_remote_address` 后，对连接节流、IP Ban、`prevent-proxy-connections`、插件地址 API 和在线模式的实机验证。
3. `/1 raw` 与 `channel.remoteAddress()` 仍存在 loopback 语义边界；不能宣称所有 ALPN 路径的远端地址语义均已修复。
4. `/lsfquic players` 尚无真实玩家 ↔ QUIC 连接映射。
5. IPv6 IP Ban 存在 Youer 地址解析缺陷；地址投影本身不能修复它。
6. 4F 的 loopback 用户态 UDP fault proxy 不是公网 NAT、真实 MTU、ISP 或长时间弱网验收。
7. 真实 Mod 组合、完整 TCP fallback 实机路径仍需验证。
8. HUD/UI、Youer 核心集成、Phase 6 和 Release 1.0 尚未完成。
9. GitHub 推送尚未完成。

### 0.4 收尾原则

- 不为完成阶段编号而增加没有实际必要的 Youer 核心补丁。
- 不把 HUD/UI 作为 1.0 的强制前置条件；现有诊断命令和快照可支撑首发运维。
- 不在 RC 阶段增加大型协议功能或未经验证的 Packet 分类。
- 不把自动化 loopback 测试等同于真实公网验收。
- 不把 QUIC 描述为任何网络条件下都比 TCP 快；性能结论必须由可复现 A/B 数据支持。
- 对不能验证的功能明确标为未支持、限制或未验收，不作推测性承诺。

---

# 1. Phase 5E — 真实环境集成验收

**目标：** 证明当前已实现的传输功能能在真实 PCL 客户端、目标 Modpack 和 Youer 服务端中完整工作。

**性质：** 以验证和缺陷修复为主，不预设必须修改 Youer 核心。

## 1.1 建立隔离测试环境

必须使用独立测试环境，不直接占用正式服 25565。

建议具备：

- 独立 Youer 测试服务端和世界目录。
- 独立 TCP 端口、QUIC UDP 端口和 RCON 端口。
- 独立证书、Pin 和配置目录。
- 独立客户端实例及测试账号。
- 可控制 UDP 阻断、TCP 阻断和网络延迟的测试网络。
- 服务端、客户端、Modpack、Java、NeoForge、Youer、Kwik 版本记录。

测试期间保存配置快照、启动日志、客户端日志、服务端日志、诊断输出和复现步骤。不得让测试操作触碰正式服进程或数据。

## 1.2 5E-A：真实基础连接

按真实 Minecraft 生命周期逐项验证：

| 项目 | 验收要求 |
|---|---|
| QUIC 握手 | TLS 1.3 握手成功，Pin 正确 |
| Login | 正常登录，不绕过 Minecraft 身份认证 |
| Configuration | 能力协商和配置阶段正常 |
| Play | 正常进入世界 |
| 五条逻辑 Stream | S0–S4 建立、收发、关闭符合协议 |
| 玩家移动 | 无明显回退、卡顿或位置异常 |
| 攻击与交互 | 不丢失、不重复、不违反因果关系 |
| 实体同步 | 正常 |
| 区块与光照 | 正常加载和更新 |
| 容器操作 | 正常 |
| NeoForge Custom Payload | 双向正常 |
| 传送 | 正常 |
| Server Transfer | 行为明确；不支持时明确拒绝或走既定兼容路径 |
| 正常退出 | 资源和状态清理 |
| 异常断开 | 资源和状态清理 |
| 服务端重启 | 新连接正常，不复用旧 Session 状态 |

至少在目标实际 Modpack 上完整游玩，而不只在空白 NeoForge 环境中验证。

## 1.3 5E-B：TCP fallback 与安全降级

至少覆盖以下故障：

1. UDP 端口关闭或无 QUIC Listener。
2. 客户端 UDP 出站被阻断。
3. UDP 黑洞导致握手超时。
4. ALPN 不匹配。
5. 服务端 QUIC 不可用。
6. Pin 不匹配。
7. Previous Pin 到期。
8. 当前 Pin 缺失或格式错误。
9. TCP fallback 被关闭。
10. QUIC 会话建立后中途断开。

预期策略：

| 场景 | 预期行为 |
|---|---|
| UDP 不通 / QUIC 无监听 | 仅在配置允许且属于可回退错误时回退 TCP |
| ALPN 不兼容 | 按既定能力/失败策略处理，不得绕过安全校验 |
| Pin 不匹配 | SECURITY，拒绝，不得 TCP fallback |
| Pin 配置损坏 | fail closed，不得静默降级 |
| Previous Pin 到期 | 拒绝旧 Pin，不得降级绕过 |
| fallback 禁用 | QUIC 失败即连接失败 |
| 已建立 QUIC 会话中断 | 关闭旧会话；重新连接和登录，不把旧 Packet 透明迁移到 TCP |

验收必须同时检查用户可见结果、failure kind、fallback reason 和服务端日志。

## 1.4 5E-C：真实远端地址投影

当前 `server.project_remote_address=false`。默认值在完成下列验收前保持不变。

先在隔离 Youer 测试服显式开启，测试 `/2`、`/3`，并单独记录 `/1 raw` 尚未解决的边界。

检查：

- `Connection.getRemoteAddress()`。
- `Player#getAddress()`。
- `Player#getIpAddress()`。
- `PlayerConnectionCloseEvent` 地址。
- `AsyncPlayerPreLoginEvent` / `PlayerPreLoginEvent` / `PlayerLoginEvent` 地址 API。
- `getLoggableAddress()` 与 IP 隐藏配置。
- connection-throttle。
- IP Ban 查、写、踢和在线玩家匹配。
- `prevent-proxy-connections` 与正版 online-mode。
- 至少一个真实第三方 IP 检查/审计插件。
- 普通 TCP 连接不获得 LSF peer attribute，也不改变原有地址语义。
- 断开、重连、服务端 stop/restart 后不残留旧 peer。
- 客户端伪造 hostname、Bungee 风格握手字段或自定义 payload 不能覆盖已验证 peer。
- Bungee、Velocity、PROXY protocol 等代理配置的兼容/拒绝边界清楚。

安全约束：

- `getInitialRemoteAddress()` 表示 QUIC 初始网络对端，不等同于终端用户真实公网身份。
- NAT、CGNAT、VPN 或 QUIC 代理后，观察到的地址可能是出口/代理地址。
- 不信任客户端自报 IP、hostname、CustomPayload 或 X-Forwarded-For。
- Kwik connection migration 未启用时才可将初始 peer 按当前实现语义使用；若启用迁移，不能继续把初始地址声称为当前路径地址。
- 不要将 UDP 源端口当作玩家身份。
- IPv6 IP Ban 缺陷必须独立修复并回归，或在 1.0 支持矩阵中明确不支持 IPv6 Ban。

**默认值决策：** 只有 `/2`、`/3` 的目标地址 API、throttle、IP Ban、online-mode 和插件验收全部通过，才评估是否把投影默认改为 `true`。否则保持 `false`，并将限制写入部署文档。

## 1.5 5E-D：真实公网网络

loopback fault proxy 测试不能替代本节。

| 场景 | 目标 |
|---|---|
| 正常宽带 | 建立公网基准 |
| 高 RTT | 观察队列和响应时间 |
| RTT 抖动 | 检查调度和交互稳定性 |
| 轻度丢包 | 观察恢复和重传 |
| 持续丢包 | 验证超时与关闭 |
| UDP 阻断 | 验证 TCP fallback |
| NAT / CGNAT | 验证实际可达性 |
| IPv4 | 基础公网路径 |
| IPv6 | 双栈连接与地址语义 |
| 网络切换 | 验证连接失败和重新连接行为 |
| MTU / 分片边界 | 观察真实网络中的大包行为 |

测试记录应包括网络类型、两端公网/出口类型、RTT、丢包、抖动、测试时长、客户端与服务端版本。不要把某一次运营商网络结果泛化为所有网络结论。

## 1.6 5E 交付物与门槛

交付：

- `docs/testing/phase5e-real-world.md`
- `docs/evidence/phase5e/` 下的客户端、服务端日志和必要截图。
- `docs/testing/phase5e-address-projection.md`
- `docs/testing/phase5e-fallback.md`
- `docs/testing/phase5e-public-network.md`

验收清单：

- [ ] PCL 真实客户端连接目标 Youer。
- [ ] Login / Configuration / Play 全流程通过。
- [ ] 实际 Modpack 完整游玩通过。
- [ ] TCP 与 QUIC 两种模式均通过。
- [ ] Pin 错误和 SECURITY 不降级通过。
- [ ] 断线、重连、服务端重启通过。
- [ ] 地址投影的支持范围经实机验证。
- [ ] 普通 TCP 语义不受影响。
- [ ] 公网 UDP、NAT 和 IPv6 的实际边界有证据。
- [ ] 未通过项已标注，不被包装为通过。

---

# 2. Phase 5F — 兼容性与互操作性

**目标：** 冻结 1.0 实际支持的环境和兼容策略，不追求无边界兼容。

## 2.1 平台与运行时矩阵

至少记录：

- Windows 客户端。
- Linux 服务端。
- Java 21。
- Minecraft 1.21.1。
- NeoForge 21.1.264。
- 目标 Youer 1.21.1 构建。
- 普通 NeoForge 服务端（若项目声明支持）。
- 项目锁定的 Kwik 版本。
- 未安装 LSF 的普通 TCP 客户端。

每个组合记录：支持 / 不支持 / 未测试，并附测试证据。

## 2.2 Mod 网络兼容性

优先选择可能影响网络管线的 Mod：

- 注册和发送自定义 Payload 的 Mod。
- 登录阶段扩展。
- Configuration 阶段扩展。
- 高频实体同步。
- 玩家位置与移动同步。
- 传送和维度切换。
- 大型数据包、地图、区块或光照相关 Mod。
- 会改变 Connection、PacketEncoder、PacketDecoder 或 Netty pipeline 的 Mod。

对每个测试组合记录 Mod 名称、版本、加载器版本、测试动作、日志和结果。

## 2.3 未知 Packet 与能力协商

- 未知 Packet 不得未经分类直接进入 BULK。
- 未知可选能力按协议规定忽略或禁用。
- 未知必需能力拒绝建立不兼容会话。
- 不兼容版本不得静默继续通信。
- 无法证明跨 Stream 因果关系安全时，使用兼容路径或拒绝相关能力。
- TCP fallback 不得被用来绕过 Pin / SECURITY 错误。

交付：`docs/testing/compatibility-matrix.md`。

验收：

- [ ] 支持环境列表有证据。
- [ ] 目标 Modpack 通过。
- [ ] 自定义 Payload 通过。
- [ ] 未知 Packet 策略明确。
- [ ] 新旧客户端/服务端组合有结果。
- [ ] 不支持组合有明确错误或说明。

---

# 3. Phase 6A — Production Hardening：配置与默认值

**目标：** 让首次安装、升级、配置错误和重启行为可预测。

## 3.1 配置盘点

先从代码中的真实 Config Schema 导出配置清单，不要直接照搬旧路线图中的示例 TOML。

每个字段记录：

- 名称和类型。
- 客户端 / 服务端归属。
- 默认值。
- 合法范围。
- 是否需要重启。
- 安全影响。
- 与其他字段的约束。
- 版本迁移行为。

重点盘点：

- 总开关和 transport mode。
- TCP fallback。
- QUIC 监听地址与端口。
- 握手和 idle timeout。
- KeepAlive。
- Pin 和 current/previous 轮换。
- Frame / Packet 限制。
- 多流能力。
- Scheduler 权重。
- 队列上限和 backpressure。
- Spill enable、目录、单流 quota、总 quota。
- `server.project_remote_address`。
- 诊断信息和 IP 日志隐私。

## 3.2 配置行为

- 首次启动生成默认配置。
- 缺失字段使用明确默认值。
- 非法值给出可定位错误，不静默纠正安全关键字段。
- 配置版本迁移有测试。
- 客户端配置与服务端配置分离。
- 配置变更记录旧值/新值时不得泄露密钥或 Pin secret。
- 需要重启的配置明确提示。
- Spill 配额、Frame 上限、队列上限进行交叉校验。
- 路径规范化和目录权限检查。
- Windows 与 Linux 路径行为一致。

## 3.3 默认配置策略

默认值应保守：

- `server.project_remote_address` 在实机验收完成前保持 `false`。
- Spill 是否默认开启必须基于 4A 实测、磁盘风险和真实负载决定；若不开启，应保留 opt-in 说明。
- TCP fallback 仅对允许回退的非安全故障生效。
- Pin 校验不能默认关闭。
- 不允许无界队列、无界等待或无界 spill 文件增长。

交付：

- `docs/deployment/configuration.md`
- 配置字段参考表。
- 配置迁移测试。

验收：

- [ ] 默认配置可启动。
- [ ] 非法配置错误可读。
- [ ] 旧配置迁移测试通过。
- [ ] 客户端和服务端职责清楚。
- [ ] 资源上限交叉校验通过。
- [ ] 敏感字段不进入日志。
- [ ] 所有默认值有设计理由。

---

# 4. Phase 6B — 协议冻结与版本治理

**目标：** 冻结 1.0 的 Frame v2 和能力协商行为，防止 Mod 版本与协议版本耦合。

## 4.1 版本概念分离

至少分开：

- Minecraft Version。
- NeoForge Version。
- Mod Version。
- Frame Protocol Version。
- Transport Capability Version。
- Server Implementation Version。
- Kwik Dependency Version。

Mod Version 升级不必然意味着 Frame Protocol 升级；能力增加也不应悄悄改变既有字段语义。

## 4.2 冻结内容

- Frame v2 字段、字节序和编码规则。
- Frame / Packet 最大长度。
- 未知 Frame type / flag 的处理。
- Sequence 与回绕语义。
- Dependency 保留值、超时和失败行为。
- Stream type、方向和能力协商。
- 错误码与 failure kind。
- Pin current / previous 轮换语义。
- fallback 规则。
- Spill 和 scheduler 能力标识。

## 4.3 兼容策略

明确并测试：

| 组合 | 预期 |
|---|---|
| 新客户端 + 新服务端 | 协商共同能力 |
| 新客户端 + 旧服务端 | 禁用不支持的可选能力或拒绝 |
| 旧客户端 + 新服务端 | 按明确兼容策略处理 |
| 不支持 Frame v2 | 不得误入 v2 数据路径 |
| 不支持 Multi-Stream | 仅在协议明确允许时使用兼容模式 |
| 不支持 Spill | 不协商该能力 |
| 未知可选能力 | 按规范忽略/禁用 |
| 未知必需能力 | 拒绝连接 |

禁止静默解释未知必需字段或让两端以不同协议语义继续通信。

交付：

- `docs/protocol/lsf-quic-v2.md`
- `docs/protocol/capability-negotiation.md`
- `docs/development/versioning.md`
- `CHANGELOG.md` 中的协议变更记录。

验收：

- [ ] Frame v2 文档与实现一致。
- [ ] 能力协商测试覆盖新旧组合。
- [ ] 未知可选/必需能力行为明确。
- [ ] Mod Version 与 Protocol Version 独立。
- [ ] 没有未记录的破坏性协议变更。

---

# 5. Phase 6C — 性能 Benchmark

**目标：** 用可复现数据判断 QUIC、多流、WDRR、Spill 和 Coalescing 的实际成本与收益。

## 5.1 对照组

至少建立：

1. 原版 TCP。
2. QUIC 单流。
3. QUIC 多流。
4. QUIC + WDRR。
5. QUIC + Spill。
6. QUIC + Coalescing。

如果某项功能无法独立关闭或隔离，应明确说明对照限制，不能伪造独立收益。

## 5.2 测试控制变量

尽量固定：

- 同一客户端硬件和 JVM 参数。
- 同一服务端硬件和 JVM 参数。
- 同一 Minecraft / NeoForge / Youer / Modpack。
- 同一世界副本、区块状态和玩家路线。
- 同一网络路径和网络条件。
- 同一玩家数量和操作脚本。
- 同一预热时间、采样时长和重复次数。

区块加载对照必须区分已生成区块与新生成区块，避免把世界生成耗时误算为传输耗时。

## 5.3 指标

至少记录：

- 平均、P50、P95、P99 延迟。
- QUIC RTT。
- Packet queue delay。
- 玩家操作响应时间。
- 区块可见/加载时间。
- 吞吐量。
- 服务端 TPS / MSPT。
- 客户端 FPS。
- CPU 使用率。
- JVM Heap / GC。
- Native Memory。
- 磁盘 I/O 与 Spill 使用量。
- 丢包、重传和连接失败。
- 每种 Stream 的字节量与队列状态。

## 5.4 结论规范

- 不只比较吞吐量。
- 不以单次测试得出结论。
- 报告重复次数、样本量、环境和方差。
- 说明 QUIC 在哪些网络和负载下改善、持平或退化。
- 若多流在某些条件下无优势，应如实记录。
- 不为了得到“QUIC 更快”的结论调整或筛选样本。

交付：`docs/testing/performance-benchmarks.md` 和原始数据。

验收：

- [ ] TCP / QUIC 对照可重复。
- [ ] 单流 / 多流数据分离。
- [ ] WDRR 公平性数据存在。
- [ ] Spill 开销数据存在。
- [ ] Coalescing 收益数据存在。
- [ ] 高延迟和丢包数据存在。
- [ ] TPS / MSPT 没有不可接受退化。
- [ ] 报告可由他人按步骤复现。

---

# 6. Phase 6D — 长时间稳定性与容量边界

**目标：** 证明资源上限在持续运行和异常负载下有效。

## 6.1 测试矩阵

建议分级执行：

- 2 小时 smoke。
- 8 小时 soak。
- 24 小时连续运行。
- 多玩家并发。
- 长时间 BULK 传输。
- 高频连接 / 断开。
- 多次服务端 stop / restart。
- current / previous Pin 多轮轮换。
- 网络黑洞与恢复。
- Spill 长时间开启。
- 磁盘空间不足或临时文件无法删除的恢复测试。

24 小时测试是建议目标；如果资源有限，先完成 8 小时并记录尚未完成的 24 小时门槛，不能把 8 小时写成 24 小时。

## 6.2 采集指标

- JVM Heap。
- Native Memory。
- Thread Count。
- QUIC Session Count。
- Stream Count。
- 每连接与全局 Queue Bytes。
- Spill Disk Usage。
- 打开文件数 / 文件句柄。
- CPU。
- TPS / MSPT。
- 连接建立与关闭速率。
- cleanupFailures / cleanupComplete。
- 断开后的资源回收时间。

## 6.3 验收

- [ ] 无持续内存增长趋势。
- [ ] 无线程泄漏。
- [ ] 无 Session / Stream 泄漏。
- [ ] 无文件句柄泄漏。
- [ ] Spill 不超配额且可清理。
- [ ] 磁盘异常可观测且不会破坏服务端。
- [ ] 长时间运行后仍可建立新连接。
- [ ] stop / restart 后旧状态清空。
- [ ] 测试数据和环境完整归档。

---

# 7. Phase 6E — CI / CD 与自动发布

**目标：** 确保正式产物由可追溯、可重复的构建产生。

## 7.1 CI

每次 Push / Pull Request 至少执行：

1. Checkout。
2. Setup Java 21。
3. Gradle clean build。
4. JUnit tests。
5. Windows 构建。
6. Linux 构建。
7. 生成 JAR。
8. SHA-256。
9. 上传 CI artifact。

CI 不应依赖开发机上的残留构建缓存或本地未提交文件。

## 7.2 Release 流水线

正式发布必须：

1. 验证 tag。
2. 检查工作区干净。
3. 检查 tag 指向的 commit。
4. 执行 clean build。
5. 执行完整测试。
6. 生成 JAR。
7. 计算 SHA-256。
8. 生成 Release Notes。
9. 检查 LICENSE 与 THIRD_PARTY_NOTICES。
10. 发布不可变产物。

建议发布目录：

```text
release/
├── lsf_quic-1.0.0.jar
├── checksums.txt
├── README.md
├── CHANGELOG.md
├── LICENSE
└── THIRD_PARTY_NOTICES.md
```

交付：CI workflow、Release workflow、`docs/development/release-process.md`。

验收：

- [ ] PR 自动测试。
- [ ] Windows / Linux 构建。
- [ ] Tag 和 commit 对应关系校验。
- [ ] Clean build。
- [ ] 测试结果归档。
- [ ] SHA-256 自动生成。
- [ ] Release 产物完整。
- [ ] 未通过测试的构建不能发布。

---

# 8. Phase 6F — 部署与运维文档

**目标：** 让没有参与开发的人也能安装、配置、诊断、升级和回滚。

必须覆盖：

- 客户端安装。
- 服务端安装。
- 支持的 Minecraft / NeoForge / Java / Youer 版本。
- UDP 端口和防火墙。
- QUIC 监听端口。
- TCP fallback 端口和行为。
- Pin 获取、配置与轮换。
- 证书备份和恢复。
- 配置文件说明。
- Spill 目录、配额和磁盘清理。
- `/lsfquic` 命令及权限。
- 常见 failure kind。
- 连接失败排查。
- online-mode 和代理限制。
- 地址投影的风险、默认值和支持边界。
- 升级步骤。
- 回滚步骤。
- 日志隐私和敏感数据说明。

建议文档结构：

```text
docs/
├── deployment/
│   ├── client-installation.md
│   ├── server-installation.md
│   ├── firewall.md
│   ├── certificate-management.md
│   ├── configuration.md
│   ├── troubleshooting.md
│   ├── backup-and-restore.md
│   ├── upgrade.md
│   └── rollback.md
├── testing/
│   ├── phase5e-real-world.md
│   ├── compatibility-matrix.md
│   ├── performance-benchmarks.md
│   ├── long-running-tests.md
│   └── release-checklist.md
└── development/
    ├── build.md
    ├── contributing.md
    ├── release-process.md
    └── versioning.md
```

验收：

- [ ] 新用户可按文档独立部署。
- [ ] UDP 端口要求明确。
- [ ] Pin 配置和轮换可操作。
- [ ] 证书备份与恢复可操作。
- [ ] 配置升级有流程。
- [ ] 回滚可执行。
- [ ] 常见故障可根据日志定位。
- [ ] 文档与实际配置、命令、默认值一致。

---

# 9. Release Candidate — 功能冻结与发布审查

**目标：** 在 RC 阶段停止扩大功能范围，集中处理发布阻断项。

## 9.1 功能冻结

进入 RC 后：

- 不加入大型新功能。
- 不随意改变 Frame v2。
- 不增加未经验证的 Packet 分类。
- 不增加未经验证的 Coalescing 规则。
- 不修改默认安全策略而不补测试。
- 所有修改必须有对应测试。
- 仅接受 Blocker / High、安全问题、回归问题和明确的发布阻断修复。

建立发布分支：

```powershell
git switch main
git pull --ff-only
git switch -c release/1.0.0
```

前提：GitHub 推送已恢复，远端 main 与本地基线已核对。若远端仍落后，不得用上述命令盲目覆盖或重置本地提交。

## 9.2 RC 完整测试

### 平台

- Windows 客户端。
- Linux 服务端。
- Java 21。
- 普通 NeoForge（仅在声明支持时）。
- Youer。

### Minecraft 生命周期

- Login。
- Configuration。
- Play。
- Online-mode。
- Offline-mode。
- Custom Payload。
- 玩家移动。
- 玩家交互。
- 实体更新。
- 区块加载。
- 光照。
- 容器。
- 传送。
- Server Transfer（明确支持范围）。
- 正常退出。

### 网络与安全

- QUIC 正常连接。
- TCP fallback。
- Pin 错误拒绝。
- Previous Pin 到期。
- UDP 阻断。
- 高延迟、丢包、抖动。
- 中途断线。
- 重连。
- 真实公网测试。

### 多流

- 五条 Stream。
- WDRR。
- Backpressure。
- Dependency。
- Coalescing。
- Spill。
- 高负载。
- 多玩家。
- 长时间运行。

## 9.3 独立审查

只读审查范围：

- 架构。
- 协议。
- 安全。
- TLS / Pin / fallback。
- 生命周期。
- 资源上限。
- 线程模型。
- 地址投影与代理边界。
- 兼容性。
- 文档与实现一致性。
- 第三方依赖许可证。
- 发布产物和构建可重复性。

门槛：

- Blocker = 0。
- High = 0。
- Medium / Low 全部有处置状态、责任范围和是否影响发布的结论。
- 不得把未解决的 Medium / Low 隐藏在“测试通过”后面。

交付：`docs/testing/release-review.md`、`docs/testing/release-checklist.md`。

---

# 10. Release 1.0.0 — 最终构建与正式发布

## 10.1 发布前检查

- [ ] Phase 5E 实机验收达到声明的支持范围。
- [ ] Phase 5F 兼容性矩阵完成。
- [ ] Phase 6A 配置系统验收通过。
- [ ] Phase 6B 协议冻结。
- [ ] Phase 6C 性能报告完成。
- [ ] Phase 6D 长稳测试达到声明门槛。
- [ ] Phase 6E CI / CD 可用。
- [ ] Phase 6F 部署文档完成。
- [ ] 独立审查无 Blocker / High。
- [ ] README / CHANGELOG / LICENSE / THIRD_PARTY_NOTICES 完整。
- [ ] 所有已知限制公开记录。

## 10.2 最终构建

在干净的 release commit / tag 上执行：

```powershell
git status --short
git log --oneline -20

.\gradlew.bat clean build --no-build-cache --no-daemon --console=plain

Get-FileHash .\path\to\lsf_quic-1.0.0.jar -Algorithm SHA256
```

具体 JAR 路径以项目 Gradle 输出为准，不要假设文件名或路径。

检查：

- 工作区干净。
- 全量测试通过。
- JAR 版本正确。
- JAR 大小记录。
- SHA-256 记录。
- README / CHANGELOG 正确。
- 发布文件完整。
- 产物与 tag 指向的源码一致。

## 10.3 Tag 与发布

只有在最终构建和审查通过后：

```powershell
git tag -a v1.0.0 -m "LSF QUIC Transport 1.0.0"
git push origin v1.0.0
```

如果 tag 已存在，先核对其指向，不要覆盖或强制移动正式 tag。

正式产物：

```text
lsf_quic-1.0.0.jar
checksums.txt
README.md
CHANGELOG.md
LICENSE
THIRD_PARTY_NOTICES.md
```

发布说明必须公开：

- 支持的 Minecraft 版本。
- 支持的 NeoForge 版本。
- 支持的 Java 版本。
- 支持的服务端实现和版本。
- TCP fallback 行为。
- Pin 配置说明。
- 地址投影的默认值与限制。
- 已知不支持项。
- 性能测试条件与结果。
- 兼容性矩阵。
- SHA-256。

---

# 11. Release 1.0 之后的维护

建议版本方向：

| 版本 | 目标 |
|---|---|
| 1.0.1 | Bug fixes、安全与生命周期修复 |
| 1.0.2 | 兼容性修复 |
| 1.1.0 | 向后兼容的新能力，例如 HUD / 客户端诊断界面 |
| 1.2.0 | 性能和诊断增强 |
| 2.0.0 | 必要时进行破坏性协议升级 |

持续维护：

- 安全问题。
- Connection / Stream 生命周期。
- Mod 组合兼容性。
- Minecraft / NeoForge 更新。
- Kwik 依赖更新和漏洞审查。
- Youer 兼容性。
- Frame Protocol 兼容性。
- 性能回归。
- 自动化测试和 CI。

---

# 12. 推荐执行顺序与阶段门

不要把整份方案一次性交给编程 Agent 执行。每一阶段独立分支、独立验收、独立提交；涉及真实服务器的步骤先给出操作计划，确认测试端口和数据目录后再执行。

| 顺序 | 工作项 | 优先级 | 通过条件 |
|---:|---|---|---|
| 0 | 核对本地 `51820bd` 与远端 `origin/main`，推送 6 个提交 | P0 | 远端包含最终基线 |
| 1 | 建立隔离 PCL + Youer 测试环境 | P0 | 不触碰正式服 |
| 2 | Phase 5E-A 基础真实连接 | P0 | 真实 Modpack 完整游玩 |
| 3 | Phase 5E-B TCP fallback / Pin | P0 | 安全降级行为符合策略 |
| 4 | Phase 5E-C 地址投影 | P0 | 地址 API 与安全语义实测 |
| 5 | Phase 5E-D 公网网络 | P0 | 公网边界有证据 |
| 6 | Phase 5F 兼容性矩阵 | P1 | 支持范围明确 |
| 7 | Phase 6A 配置与默认值 | P1 | 配置迁移和校验通过 |
| 8 | Phase 6B 协议冻结 | P1 | 协商与版本兼容测试通过 |
| 9 | Phase 6C Benchmark | P1 | TCP / QUIC 可复现对照 |
| 10 | Phase 6D 长时间稳定性 | P1 | 资源无泄漏，达到声明时长 |
| 11 | Phase 6E CI / CD | P1 | 干净环境自动构建发布 |
| 12 | Phase 6F 部署与运维文档 | P1 | 新用户可独立部署和回滚 |
| 13 | RC 功能冻结与独立审查 | P0 | Blocker / High 清零 |
| 14 | Release 1.0.0 clean build | P0 | 测试、产物、SHA 一致 |
| 15 | Tag、GitHub Release、发布公告 | P0 | 正式产物可获取 |

## 12.1 建议立即开始的唯一任务

**先完成第 0 项：同步 GitHub，再建立隔离的 PCL + Youer 实机测试环境。**

原因：

1. 当前 `51820bd` 已是本地最终回归基线，必须先让远端获得完整源码和证据。
2. 不应在未同步的代码状态上开始后续发布分支工作。
3. Phase 5E 是目前最大的不确定性来源，优先级高于 HUD、额外协议功能或 UI。
4. 地址投影默认仍为关闭，必须先验证真实 Youer 行为，不能先改默认值再找证据。

建议同步前先核对：

```powershell
cd D:\lsfdc\Projects\Minecraft-QUIC

git status --short
git log --oneline --decorate -10
git rev-parse main
git rev-parse origin/main
git rev-list --left-right --count origin/main...main
```

确认远端没有独立的新提交、工作区状态符合预期后，再执行：

```powershell
git push origin main
```

推送成功后核对远端 HEAD 与本地 `51820bd` 一致。

---

# 13. 1.0 发布声明边界

只有真实证据支持的能力才能写入“已支持”。

建议在发布说明中明确区分：

| 类别 | 声明方式 |
|---|---|
| 自动化测试通过 | Automated tests passed |
| loopback 集成通过 | Loopback integration verified |
| 真实 Youer 实机通过 | Verified on tested Youer build |
| 真实公网通过 | Verified under documented network conditions |
| 未覆盖环境 | Not tested |
| 已知限制 | Known limitation |
| 不支持 | Not supported |

尤其不得在没有实机证据时宣称：

- 所有 Youer 版本均支持。
- `/1`、`/2`、`/3` 所有路径都能正确投影真实地址。
- 所有代理插件都能读取正确 IP。
- IPv6 IP Ban 已完整支持。
- 所有 NAT / ISP / MTU 环境都可用。
- QUIC 在所有场景都比 TCP 更快。
- 所有 Modpack 均兼容。

**Release 1.0 的完成标准不是功能数量，而是支持范围可说明、行为可复现、失败可诊断、资源有边界、产物可追溯。**
