# 协作与贡献指南

> 适用基线：`main` `a03606b`；Minecraft 1.21.1 · NeoForge 21.1.264 · Java 21 · 模组 `0.1.0-alpha.1`。
> 先读 [../Minecraft-QUIC-Phase5D-to-Release-1.0.md](../Minecraft-QUIC-Phase5D-to-Release-1.0.md) 的现状 / 边界 / 阶段门、[../../README.md](../../README.md) 的已知限制与 [build.md](build.md)。配置字段以 [../deployment/configuration.md](../deployment/configuration.md) 为准。

## 1. 项目当前阶段与共同底线

项目处于 **Phase 6 / Release 1.0 之前**：已有 Phase 1 raw tunnel、可选 Packet-aware `/2`、实验五流 `/3`、Pin 双信任轮换、Spill、诊断命令与可选的地址投影；但很多能力默认关闭，真实公网 / 生产 Modpack / 完整插件组合并未验收。写代码、写测试或写文档时：

- **只写有证据支持的话**。自动化测试通过、loopback 集成通过、真实 Youer 实机通过、真实公网通过是不同层级；没有证据的内容标为「未测试 / 已知限制 / 不支持」，不要包装成「已支持」。
- **不把 loopback 测试等同于真实公网、真实 Modpack 或真实多人验收**；不宣称 QUIC 在所有场景比 TCP 快；没有 HUD / 玩家↔连接映射就不要暗示存在。
- **默认值与安全边界是产品行为**：`server.project_remote_address` 在完成实机验收前保持 `false`；Pin 校验不能默认关闭；安全失败（`Category.SECURITY`）绝不回退 TCP；不接受 in-band 学习 / 更新 Pin；不引入无界队列 / 无界 spill / 无界等待。
- 对不能在本轮验证的功能，留下清晰的限制说明和现状；不要为了阶段编号增加没有必要且未经验证的 Youer 核心补丁或新协议功能。

## 2. 工作方式：分支、worktree 与任务边界

- 从任务指定的基线提交（当前为 `a03606b`）创建**独立 worktree 与分支**，只在其中写入 / 提交。示例（把占位符换成本任务分配的名字 / 基线）：
  ```powershell
  git worktree add .worktrees/<task> -b feature/<topic>-team <base-commit>
  ```
- **不要**在共享主工作区直接开发 / 改写别人的未提交内容；不要修改不代表你负责的文档或文件（例如 `docs/deployment/configuration.md` 由 Phase 6A owner 独占；`README.md` 与其它既有 docs 只在明确分配时改）。
- **不 push**，除非 lead 明确授权 / 要求；不启动、重启、发流量到正式 **25565** 或正式服数据目录。测试用隔离目录 / 25570 / 本机临时 loopback 端口；报告中写清未触碰。
- 一个任务一个分支，提交尽量小而自洽：代码、测试、对应证据 / 文档同一提交或前后紧邻；不要把临时日志、缓存、生成证书、测试目录带进去。
- 现有提交信息风格（`git log` 可查）：`feat(scope): ...`、`fix(scope): ...`、`test(...): ...`、`docs(...): ...`、`merge: ...`、`chore(...): ...`。说明改动范围与验收，不夸大。
- 工作完成后检查 `git status --short` 与 `git diff --stat <base>..HEAD`；向 lead 回报分支 / commit、文件、验证命令与结果、重要假设与残余未验证项。

## 3. 代码变更准则

1. **配置**：唯一 common 配置 `config/lsf_quic-common.toml`，由 [QuicConfig](../../src/main/java/top/lsfstudio/quic/QuicConfig.java) 的 `ModConfigSpec` 定义（client / server / multi_stream_spill 三段）。新增或修改字段时：
   - 同步改 `QuicConfig.java` 的注释、默认值与范围，并添加真实 `ModConfigSpec` 测试；
   - 更新配置参考 owner 的 `docs/deployment/configuration.md`（或把变更交付给该 owner 统一更新，不要并行改同一文件），再检查受影响的操作文档（客户端 / 服务端 / 防火墙 / 证书 / 备份 / 升级 / 回滚 / 排障）里引用的默认值、路径、日志是否仍然正确；
   - 明确**读取时机与是否需重启**。当前所有字段在 NeoForge 层是 `RestartType.NONE`，但服务端只有启动时读取监听 / 协议开关 / 证书 / 上限等，客户端在新连接时读取，spill 在每个多流 session 建立时读取——改行为时别只改标记忽略代码实际读取点。
   - 涉及跨字段约束（如 spill `per_stream_bytes <= total_bytes`；`multi_stream` 的有效前置是 `packet_aware=true` 及 effective 缓冲提升 / 夹紧）必须测试；安全关键字段非法时 fail-closed，不静默纠正。
2. **安全**：Pin / current-previous 轮换 / `PREVIOUS_PIN_EXPIRED` / `PIN_SCOPE_MISMATCH` / `MISCONFIGURED` 的 fail-closed 语义不得放宽；不得引入从未认证连接学习、续期 Pin 的路径；安全异常必须保持 `Category.SECURITY` 且 `fallbackAllowed=false`。相关改动至少覆盖：纯策略单测、真实 Kwik loopback 握手、bridge / 协商器调用路径与失败分类测试（参考 [../testing-phase4e-pin.md](../testing-phase4e-pin.md)）。
3. **协议 / 能力**：修改 Frame v2、StreamInit、ALPN（`lsf-quic/1` `/2` `/3`）或失败分类时，同步更新 `docs/protocol/` 下相关文档与兼容策略（Phase 6B owner），保持 Mod 版本 / 协议 / 能力概念分离；未知必需能力拒绝、未知可选能力忽略 / 禁用；不要静默改变既有 ALPN 内的字段语义。
4. **资源与生命周期**：新队列 / 线程 / 文件必须解释上界、关闭与取消路径；错误路径要释放 socket / thread / spill / context。不要把阻塞 IO 引入 tick 或高频锁区；如确实需要锁内 IO（例如现有 spill），在文档里如实记录风险。
5. **依赖与许可**：尽量不加依赖；必须增加时说明版本、许可证、为何需要，并放入 `jarJar` 与 `THIRD_PARTY_NOTICES.md`（当前 7 个库与说明见该文件）。不要修改 / 重打包第三方 JAR 来绕过许可证；新增嵌套库要确认生产 JAR 与 dev run 都可见。
6. **平台范围**：代码按 Java 21 / MC 1.21.1 / NeoForge 21.1.264 的已知 API 写；如果使用 Youer 或其它版本特有行为，先 README / research 中有证据，并加兼容 guard 与测试。不要基于其他 Youer 分支 / 版本猜行为（见 [../research/baseline.md](../research/baseline.md)）。

## 4. 测试、证据与验收

- 提交前按 [build.md](build.md) 跑干净的 `clean build --no-build-cache --no-daemon --console=plain`（或针对本次改动的 targeted 测试 + 说明未跑全量），确认测试汇总没有 failure / error / skipped 被隐藏；测试数量以 `build/test-results/test/TEST-*.xml` 为准，不照抄 README 的旧数字。
- 新行为 / 修复加回归测试；测试名说明行为与边界。涉及 UDP / QUIC 时优先真实 Kwik loopback + 真实 P2 测试夹具；涉及 Minecraft 集成时注意 JUnit **不会**执行 Mixin 字节码变换或完整客户端 / 服务端生命周期——不要把 test classpath / 单测结果写成实机验证。
- 测试会重写 `docs/evidence/spill-*.log`；不是要更新证据时，提交前 `git checkout -- docs/evidence`。不要把 `logs/`、`run/`、`.research/`、`build/` 提交。隔离测试尽量用 25570 / 临时端口；不要碰 25565。
- 记录证据的文档（`docs/testing*.md`、`docs/evidence/*`）至少写清：日期与时区、基线 / 分支（commit）、环境（OS / Java / MC / NeoForge / Youer / Kwik 等）、执行的命令、实测结果（真实输出 / 计数）、范围声明、未验证 / 残余风险。失败或 flaky 如实记录并追根因，不删 / 改别人的证据文件来让表面通过。
- 报告引用现实：如果只跑了 targeted tests，写「only targeted tests run」而不是「all green」；如果只做启动 smoke，写「只验证启动，不证明运行时行为」。
- 新增依赖或网络测试避免依赖公网 / 固定宿主机端口；loopback 故障注入只证明本机该层行为，不能写成公网 / NAT / MTU 验收。

## 5. 文档与证据规范

- 本仓库文档以中文为主，但配置键、日志片段、ALPN、命令、错误码保持原文小写 / 精确拼写，并放在代码格式中；默认值必须取自真实 `QuicConfig` / `neoforge.mods.toml` / `build.gradle`（或对应发布说明），不要照搬旧路线图示例。
- 部署 / 运维文档都以 [../deployment/configuration.md](../deployment/configuration.md) 为配置权威，不重复维护一份完整字段表；本文档集覆盖操作流程、默认摘要、命令、日志、边界。文档顶部写明适用基线，过时内容要更新或明确标为历史记录。
- 链接用相对路径并验证目标存在（跨任务的文档由对应 owner 合入时存在：`configuration.md` `release-process.md` 等）；不要用失效链接冒充已存在文档。
- 写清安全 / 隐私：不写「绝无问题」「一定更快」「支持所有 Modpack」等无证据承诺；不展示真实私钥、账号邮箱、RCON 密码、未脱敏 IP / 玩家名 / UUID；共享日志与截图前脱敏。文档中的操作示例显式说明占位符与隔离端口（25570 / 非正式服），避免直接复制误操作 25565。
- 变更应同时更新：行为 / 配置 / 迁移 / 回滚 / 排障相关段落与引用证据；完成后在回报中列出「假设 / 未验证 / 需要 follow-up」。

## 6. 完成与回报清单

1. 只改本任务范围内文件；`git diff --check` / 审查 diff；未修改 README 或未授权的其它既有文档。
2. 在 worktree 内提交（不 push），记录 commit hash；不触碰 25565、不连接 / 重启正式服、不泄露密钥 / 个人信息。
3. 向 lead 汇报：分支 / worktree / commit、改了什么、跑了哪些验证与结果（或仅文档改动未重跑全量）、依赖的基线 / 假设、已知残余与建议下一步。
4. 如任务有共享任务板条目：领取并完成后更新状态（write scope 与实际提交一致）。
5. 文档-only 任务不要求重跑完整测试；但至少做：链接目标存在性 / 相对路径检查、配置默认值对照 `QuicConfig`、与仓库日志 / 命令 / 证据逐项核对、diff / 工作区清洁检查——并在回报中诚实说明未运行全量测试。

## 7. 相关文档

- [build.md](build.md) · [release-process.md](release-process.md) · [../deployment/configuration.md](../deployment/configuration.md)
- [../testing-phase4e-pin.md](../testing-phase4e-pin.md) · [../testing-phase4f-compat.md](../testing-phase4f-compat.md) · [../testing-phase5c-command.md](../testing-phase5c-command.md) · [../testing-phase5d-projection.md](../testing-phase5d-projection.md) · [../testing-phase4-spill.md](../testing-phase4-spill.md)
- [../../README.md](../../README.md) · [../Minecraft-QUIC-Phase5D-to-Release-1.0.md](../Minecraft-QUIC-Phase5D-to-Release-1.0.md) · [../../THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md)
