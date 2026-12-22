# 版本治理（Versioning）

> 状态：**Phase 6B 冻结候选（pre-release）**，对应当前 main a03606b + Phase 6B 文档/测试提交。当前 gradle.properties 的 mod_version 为 **0.1.0-alpha.1**，本阶段没有发布 1.0.0、没有打 tag、也没有提升任何协议版本。
>
> 相关文档：[Frame v2 冻结线格式](../protocol/lsf-quic-v2.md)、[能力协商与兼容策略](../protocol/capability-negotiation.md)、[变更记录](../../CHANGELOG.md)。路线依据：docs/Minecraft-QUIC-Phase5D-to-Release-1.0.md §4（Phase 6B）。

## 1. 原则

1. **版本轴分离**：Minecraft 版本、NeoForge 版本、Java 版本、Mod 版本、Frame 协议版本、StreamInit 版本、传输能力（ALPN）代际、服务端实现版本、Kwik 依赖版本彼此独立。**Mod Version 升级不必然意味着 Frame Protocol 升级**；一次 bug fix、性能改动或文档/测试改动不应改变线上字节。
2. **协议兼容性只看显式握手标识**：ALPN token、Frame 头版本字节、StreamInit 的 InitVersion/FrameVersion 与固定枚举。**不比较 Mod/服务端版本号**，不猜测“新一点就能兼容”，不发送服务端实现版本。
3. **新增能力不能悄悄改变既有字段语义**：如果新能力改变线格式或既有字段解释，必须提升相应协议版本并（对传输层）引入新 ALPN token；旧 token 保持旧语义。未知值 fail-closed（见 [capability-negotiation.md](../protocol/capability-negotiation.md) §6）。
4. **有记录的变更**：任何协议相关变更都要进 CHANGELOG（“未发布”段）并同步冻结文档、契约测试和兼容测试。没有“只在代码里改、不发版本号”的隐蔽破坏性变更。
5. **版本号不是能力广告**：能力由 ALPN 代际 + 帧内版本枚举表达，不由语义化版本号的大小比较推导。

## 2. 版本概念与当前值（真相源）

| 版本概念 | 当前值 | 定义/真相源 | 是否在 LSF 线上传输 | 变更影响 |
|---|---|---|---|---|
| Minecraft Version | **1.21.1** | `gradle.properties` 的 `minecraft_version`；`neoforge.mods.toml` 依赖范围 `[1.21.1,1.21.2)` | 否（由 Minecraft/NeoForge 自身管理） | 游戏协议/Mixin/包类变化；属于兼容范围变更，必须重测 |
| NeoForge Version | **21.1.264** | `gradle.properties` 的 `neo_version`；`neoforge.mods.toml` 要求 `[21.1.264,)` | 否 | 模组加载/事件/API 兼容变更；不能只改版本范围就宣称支持 |
| Java | **21** | `build.gradle`: `java.toolchain.languageVersion = 21`、`options.release = 21` | 否 | 运行时门槛；升级需构建/CI/玩家环境确认 |
| Mod Version | **0.1.0-alpha.1** | `gradle.properties` 的 `mod_version`；**同时** `neoforge.mods.toml` 中 `version="0.1.0-alpha.1"`（当前为手写字面量，未做构建期替换）；Gradle `version = mod_version` 决定 JAR 版本 | **否**（无握手字段） | 只表示模组发布/兼容承诺；不是协议协商输入 |
| Frame Protocol Version | **2** | `ProtocolVersion.V2/CURRENT/MIN_SUPPORTED/MAX_SUPPORTED = 2`；写入 Frame 第 3 字节；`ProtocolVersion.CURRENT` 用于编码 | 是（每帧 1 字节） | 任何布局/字段语义/枚举/Flags/依赖编码/限额 profile 的不兼容改变需新版本；当前只接受 2 |
| StreamInit Version | **1** | `StreamInit.SUPPORTED_VERSION = 1`；另有 `QuicProtocol.STREAM_INIT_VERSION = 1`（两个常量须一致） | 是（仅 `/3` 的 HANDSHAKE payload 第 4 字节） | 改 StreamInit 布局/字段语义需提升 InitVersion（通常伴随新 ALPN token） |
| StreamInit 内 FrameVersion | **2** | 直接与 `ProtocolVersion.CURRENT` 比较；payload 第 6 字节 | 是（仅 `/3`） | 必须与 Frame 版本一致；声明其他值会被拒绝 |
| Transport Capability / 代际 | **ALPN `lsf-quic/1`、`lsf-quic/2`、`lsf-quic/3`** | `QuicProtocol.ALPN` / `ALPN_PACKET_V2` / `ALPN_MULTI_STREAM_V2`；服务器注册见 `QuicServerService`；客户端顺序见 `QuicClientBridge` | 是（TLS ALPN，精确字符串） | 新传输能力 = 新 token；旧 token 不能改语义；/1=/1 是代际编号，不是 Frame 版本或 Mod SemVer |
| Server Implementation Version | **不存在线上字段** | 仅本地 JAR 元数据/日志/发布说明可提供；`mod_version` 与 `neoforge.mods.toml` 的 `version` 可作为构建标识 | **否** | 不得用于兼容判定；增加线上版本字段本身就是协议变更 |
| Kwik Dependency Version | **0.12.5** | `build.gradle`：`implementation 'tech.kwik:kwik:0.12.5'` 与 `bundledLibraries` 中同版本；同时打包 agent15 4.0、hkdf 2.0.0、siphash 2.0.1、BouncyCastle 1.78.1 | 否 | 依赖升级需单独兼容/安全测试；不自动改 Frame/StreamInit/ALPN 版本 |
| 传输协议限额 profile | **PACKET_TRANSPORT**：maxPacketSize=2,097,151、maxFrameSize=2,097,176 等 | `ProtocolLimits.PACKET_TRANSPORT`；生产 `/2`、`/3` 路径都使用它 | 值不在线上发送；对端按自身限制校验 | 降低/改变可接受范围是线格式兼容性变更；见 lsf-quic-v2.md §2.3 |

补充：

- 加载器声明范围（`loader_version_range=[4,)` / `loaderVersion="[4,)"`）是包管理元数据，不是 LSF 协议协商；它不扩大本版已测试的 NeoForge 版本范围。
- 生产环境对 `ProtocolLimits.DEFAULT` 的使用不是默认路径：DEFAULT 只是 codec 默认和单测起点；/2、/3 入口传 `PACKET_TRANSPORT`。

## 3. 定义位置与漂移风险（当前实际）

| 项目 | 位置 | 说明 / 风险 |
|---|---|---|
| Mod 版本 | `gradle.properties`（`mod_version`） + `src/main/resources/META-INF/neoforge.mods.toml`（`version` 字面量） | **两处手写，必须同步更新**；当前没有 Gradle 模板替换。升级版本时两处都要改，否则 JAR 名/日志与模组元数据会不一致。CI 自动校验属 Phase 6E（未完成） |
| Minecraft/NeoForge 版本 | `gradle.properties` + `neoforge.mods.toml` 依赖范围 | 依赖范围不是“已验证范围”；实际验证到 1.21.1 / 21.1.264 / Youer b85b26e0（历史证据见 docs/testing-phase2d.md 等） |
| 协议常量 | `ProtocolVersion`、`StreamInit.SUPPORTED_VERSION`、`QuicProtocol.STREAM_INIT_VERSION`、`FrameCodec`、`FrameType`、`StreamType`、`FrameFormatException.ErrorCode`、`ProtocolLimits` | 由 `ProtocolFreezeContractTest` 固定；修改常量必须是有意协议变更并同步文档/测试/CHANGELOG |
| 依赖版本 | `build.gradle`：`implementation` + `bundledLibraries`（jarJar） | Kwik 等版本在依赖与打包列表各出现一次，须保持一致；升级需全量测试/shade 检查 |
| 线上字段 | Frame v2 头、StreamInit v1、ALPN 常量 | 由 `ProtocolVersion`/`StreamInit`/`QuicProtocol` 与帧编解码器决定；没有服务端版本握手字段 |
| 发布版本 / tag | git tag、Gradle `version`、JAR 名 | 当前没有 v1.0.0 tag/发布；tag 与最终构建流程见路线 §10（Phase 6E 尚未完成） |

不要把手写 `neoforge.mods.toml` 中的版本与 `gradle.properties` 不一致当成“协议兼容”——这是需要在发布前修正的构建元数据漂移。

## 4. 改什么 → 提升什么（决策表）

| 变更类型 | Mod Version | Frame Protocol | StreamInit | ALPN 代际 | 说明 |
|---|---|---|---|---|---|
| 文档、注释、测试、内部重构（线格式与行为语义不变） | 视发布需要 PATCH/无变化 | 不变 | 不变 | 不变 | Phase 6B 就属于这一类：没有生产代码改动 |
| Bug fix / 安全修复 / 生命周期修复（不改变线格式、既有字段语义与支持范围） | PATCH（如 1.0.1） | 不变 | 不变 | 不变 | 涉及安全/fail-closed 行为变化要更新文档并加测试；不要悄悄放宽回退策略 |
| 向后兼容的新本地能力（如内部调度/诊断/优化，不新增线上字段） | MINOR（如 1.1.0/1.2.0） | 不变 | 不变 | 不变 | 不能修改 Frame 头既有字段含义；不能复用 Flags 位 |
| 新传输层能力，需要线上协商 | MINOR（或按破坏程度 MAJOR） | 如线格式变则提升 | 如需要则提升 InitVersion | **必须新增 token**（如下一代 `lsf-quic/4`），旧 token 保持旧语义 | 不能用 Mod 版本号代替协商；未知值不能当作旧语义继续 |
| 修改既有 Frame 布局/字段含义/枚举集合/Flags/限额 profile/Dependency 打包 | MAJOR（如 2.0.0） | **提升 FrameVersion**（当前常量改为新值；保留/拒绝旧值要有明确规则） | 通常同时需要新 ALPN 代际 | 新 token | 旧客户端/新客户端必须明确拒绝或落回旧 ALPN，不能两端以不同语义继续同一 token |
| 修改 StreamInit 布局/版本域/状态含义 | 视兼容性 MAJOR/MINOR | 若同时改帧语义则提升 | **提升 InitVersion** | 通常新 token（当前 /3 服务器遇到不支持的 InitVersion 是 abort，不是结构化 REJECT） | 旧 /3 不应被复用成新 InitVersion 语义 |
| 新增 FrameType 或 StreamType | 视兼容性 | 1.0 冻结下不能直接加；旧对端会把未知枚举当协议错误 | 不变或随新版本 | 新 token/新 Frame 版本 | 不能假装“旧客户端忽略未知枚举” |
| 新增可选线上能力（例如新的调度/Spill 线格式） | MINOR/MAJOR | 需按设计决定 | 新版本或新 token | 新 token | 1.0 没有可忽略的未知可选通道；需定义显式接受规则 |
| Pin/fallback 安全策略改变（仍为 1.0 wire） | 视影响 MAJOR/MINOR/PATCH | 不变 | 不变 | 不变 | 不是 wire version 但这属于兼容/安全承诺变更：必须更新文档+安全测试+CHANGELOG，保守处理 |
| Kwik/依赖升级 | 视发布需要 | 通常不变（除非引入新的线能力/缺陷修复改变行为） | 通常不变 | 通常不变 | 精确锁定版本；升级需全量测试、打包/许可证/安全复核，并记录进 CHANGELOG |
| Minecraft/NeoForge 目标升级 | MAJOR 或按项目政策 | 视游戏协议适配而定 | 视情况 | 视情况 | 不得仅改 `neoforge.mods.toml` 的版本范围；需实际构建/测试/证据 |

### 4.1 Mod SemVer 约定（1.0 起的计划）

- **MAJOR**：不兼容的 API/协议/配置/支持范围变化（包括破坏性 Frame 协议升级、移除仍在承诺期的 ALPN 代际）。
- **MINOR**：向后兼容的新能力（包括新增 ALPN 代际而旧代际保持语义；新增不破坏旧行为的本地能力）。
- **PATCH**：bug/安全/生命周期/兼容修复，不新增能力，不改变线格式。
- 1.0 之前（当前 `0.1.0-alpha.1`）SemVer 的稳定承诺尚未生效；但这不豁免“协议变更必须记录/测试”的要求。
- 路线图建议（**规划，不是已发布事实**）：1.0.1 bug/安全修复；1.0.2 兼容修复；1.1.0 向后兼容新能力（例如 HUD/诊断 UI）；1.2.0 性能/诊断增强；2.0.0 必要时破坏性协议升级。是否发布、版本号由 Release 流程决定，不由本文擅自提升。

### 4.2 ALPN 代际不是 SemVer

- ALPN 后缀 `/1`、`/2`、`/3` 只是代际标识，不能按数值大小推断能力（例如不能因为 3>2 就假设“/3 包含 /2 的全部能力”而跳过协商；实际客户端必须按配置显式尝试并回退）。
- 新代际通常“在旧代际能力之上增加传输能力”，但协议层必须为每个 token 单独注册/测试；不能通过比较字符串大小或 Mod 版本号做决定。
- **不要复用旧 token** 表达修改后的语义；也不要在旧 token 的连接中偷加带内版本号（除非版本化设计已写入协议与文档）。

## 5. 协议变更检查清单（提交前）

对任何声称“协议相关”的 PR / 提交：

- [ ] 判断变更类别（§4）：仅本地/文档，还是改变线上格式、字段语义、枚举、限额、Pin/fallback 策略？
- [ ] 若改变线上语义：提升正确的版本常量（Frame / StreamInit / ALPN）；不能只改常量不改协商/兼容路径。
- [ ] 同步更新 `docs/protocol/lsf-quic-v2.md`、`docs/protocol/capability-negotiation.md`、本文件（若版本策略变化）。
- [ ] 在 `CHANGELOG.md` 的“未发布”段记录：改了什么、是否破坏性、如何迁移/回退；未发布记录不得省略。
- [ ] 如常量/ID/limits 有意变化：更新 `ProtocolFreezeContractTest`（该测试失败是提醒，不是障碍；不得默默改测试来掩盖意外漂移）。
- [ ] 增加/调整新旧组合、未知能力、版本拒绝测试（参考 `CompatibilityMatrixTest`、`ProtocolVersionRejectionTest`）。
- [ ] 不改既有字段语义；若必须改，按新版本处理并对旧版本明确拒绝/明确不能继续通信。
- [ ] Pin/fallback 相关变更：检查 security failure 永不被 fallback 绕过，补对应安全测试。
- [ ] 跑 targeted + 全量 test，记录命令/结果与未验证项；不把 loopback 测试当实机验收。
- [ ] 不改 README/其它既有文档，除非任务明确授权（本轮 Phase 6B 只允许三份目标文档 + CHANGELOG + 新测试）。
- [ ] 若改 Mod 版本，同时更新 `gradle.properties` 与 `neoforge.mods.toml`；Phase 6B 本身不提升 Mod 版本。

## 6. 弃用与移除政策

- **ALPN 代际**：代际在一个发布系列内保持注册和可用；弃用先在 CHANGELOG 与兼容矩阵中声明，并保留迁移期；**移除旧 token 只在 MAJOR 发布中进行**，且要在版本治理/部署文档写明。当前 `/1`、`/2`、`/3` 都保留，没有弃用/移除计划；`/3` 仍需显式配置开启（默认 `multi_stream=false`）。
- **FrameVersion**：当前 `MIN_SUPPORTED = MAX_SUPPORTED = 2`（只接受 2）。若未来同时支持多个 Frame 版本，需要显式协商/接受规则；不能只改这两个常量就声称支持多版本，因为当前 decoder 只接受 `CURRENT`。移除旧 Frame 版本同样是破坏性变更。
- **StreamInit 版本**：只有 `SUPPORTED_VERSION=1`；新 InitVersion 的协商方式必须显式设计（推荐新 ALPN token 伴随），不能假设旧服务器会发结构化 REJECT。
- **Pin/fallback 策略**：安全策略的放宽/收紧不是 wire 版本，但会影响连接成败与安全；按 §4 升级 Mod 版本并在 CHANGELOG/文档公开，不得静默改变默认值。
- 任何移除/弃用都要有自动测试证明旧组合的明确结果（拒绝或兼容），不允许“静默不工作”。

## 7. 当前 Phase 6B 状态与限制

- 本轮**没有提升任何协议版本/Mod 版本**：Frame=2、StreamInit InitVersion=1、ALPN /1,/2,/3 保持；相对 a03606b 线格式未变；mod_version 仍 0.1.0-alpha.1。
- 本轮把版本/能力契约写进文档与测试：`ProtocolFreezeContractTest` 锁定常量与枚举；`ProtocolVersionRejectionTest` 锁定未知 ALPN/非法帧值/StreamInit 版本拒绝/REJECT→/2 回退（测试为 loopback 与模拟拒绝）。
- **未验证/残余**：无 CI 自动版本一致性校验（6E）；两处 Mod 版本手写有漂移风险；没有服务端实现版本可观测字段（这是有意冻结，不要私自加）；真实 Minecraft/NeoForge/Youer 实机与公网/长稳/性能未由本轮覆盖。Phase 6B 完成不自动意味着 1.0 可发布：5E、5F、6A、6C、6D、6E、6F、RC 的门槛仍按路线文档执行。
- 相关资产：[CHANGELOG](../../CHANGELOG.md)、[lsf-quic-v2.md](../protocol/lsf-quic-v2.md)、[capability-negotiation.md](../protocol/capability-negotiation.md)、[testing-phase4e-pin.md](../testing-phase4e-pin.md)、[testing-phase4f-compat.md](../testing-phase4f-compat.md)。

## 8. 修改本文件

版本治理本身是发布契约的一部分。修改本文件需在提交说明中说明原因，并与 [CHANGELOG.md](../../CHANGELOG.md) 的对应条目一起评审；如果修改涉及版本号规则/当前值，请同步更新 `ProtocolFreezeContractTest` 与相关文档。
