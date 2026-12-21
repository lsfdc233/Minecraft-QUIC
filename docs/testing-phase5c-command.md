# Phase 5C 服务端诊断命令 — NeoForge 真实注册、权限与数据边界

- 日期：2026-12-22（Asia/Hong_Kong）。
- 分支 / 基线：`feature/p5c-command-team`，worktree `.worktrees/p5c-command`，从 `main` `6a8d20c` 创建；未 push、未改主工作区。
- 结论：已通过真实的 NeoForge `RegisterCommandsEvent` 监听器注册 `/lsfquic status|players|connections|diagnostics`。命令树、权限、脱敏与输出复用现有 `LsfDiagnosticsAccess` / `LsfDiagnosticsCommand` / `LsfDiagnosticsFormatter`，快照来自现有 `LsfDiagnosticsManager.snapshot()`。`players` 没有可信的玩家→QUIC 连接映射，因此如实返回 0 行并带显式说明，不伪造玩家行。
- 全量验证：`gradlew.bat --offline build`（包含 `compileJava`、`jarJar`、`jar`、`test`、`check`）→ `BUILD SUCCESSFUL in 1m 44s`；JUnit XML 合计 **58 suites / 304 tests / 0 failures / 0 errors / 0 skipped**（测试执行时间合计 72.13 s）。基线 main 为 56 suites / 295 tests，本轮新增 2 suites / 9 tests。
- 范围声明：全部验证是 JVM 内测试（含真实 `RegisterCommandsEvent` 对象、真实 Brigadier `CommandDispatcher` 与 `CommandSourceStack` 的 source-only 测试实例），**没有启动 Minecraft 客户端/服务端、没有连接或占用 25565、没有 Youer 实机、没有 push**。
- 文档关系：本文件取代 `docs/testing-phase5-diag.md` §4/§6 中 Phase 5C“未注册命令”的历史表述；旧文档保留为 Phase 5A/5C 当时的实现记录（顶部已加一行后续指针）。未修改 `README.md` 与 `docs/testing-phase4.md`。

## 1. 实现概览

### 1.1 新增文件

| 文件 | 作用 |
|---|---|
| `src/main/java/top/lsfstudio/quic/command/LsfQuicCommand.java` | 真实 NeoForge 命令适配器：`onRegisterCommands(RegisterCommandsEvent)` 监听事件，在 `event.getDispatcher()` 上注册 `/lsfquic` 及四个 literal 子节点；把 `CommandSourceStack` 的权限与消息反馈接到纯 runtime。 |
| `src/main/java/top/lsfstudio/quic/command/LsfQuicCommandRuntime.java` | 不引用 Minecraft/NeoForge 的运行时与适配路由层：默认接线 `LsfDiagnosticsManager::snapshot` + 空 players + 说明；`execute`、`reply` 反馈路由、`effectivePermissionLevel`、`usageMessage`、`serverDefaults()`。 |
| `src/test/java/top/lsfstudio/quic/command/LsfQuicCommandRuntimeTest.java` | 6 个纯逻辑/路由测试（权限、延迟采样、脱敏、players 说明、反馈路由、权限级别还原）。 |
| `src/test/java/top/lsfstudio/quic/command/LsfQuicCommandAdapterTest.java` | 3 个适配器测试：构造真实 `RegisterCommandsEvent` 触发监听器、检查真实 Brigadier 命令树、用记录式 `CommandSource` + source-only `CommandSourceStack` 真正执行 `/lsfquic ...`。 |
| `docs/testing-phase5c-command.md` | 本文件。 |

### 1.2 修改的现有文件

| 文件 | 修改 |
|---|---|
| `src/main/java/top/lsfstudio/quic/LsfQuic.java` | 构造器新增 `NeoForge.EVENT_BUS.addListener(LsfQuicCommand::onRegisterCommands);`（与既有 server 生命周期监听同一总线）。 |
| `src/main/java/top/lsfstudio/quic/diagnostics/LsfDiagnosticsCommand.java` | 新增 `dispatchLazy(raw, permissionLevel, snapshotSupplier, playersSupplier, playerMappingNote)`：先解析与权限判定，再只对选中的视图取样；原 `dispatch(...)` 保留并委托给它，旧调用方与旧输出不变。 |
| `src/main/java/top/lsfstudio/quic/diagnostics/LsfDiagnosticsFormatter.java` | 新增 `formatPlayers(players, mappingNote)` 重载：note 非空时标题计数标为 `mapped` 并追加 `note: ...` 行；既有 `formatPlayers(players)` 输出保持不变。 |
| `src/main/java/top/lsfstudio/quic/diagnostics/LsfDiagnosticsAccess.java` | 仅更新 Javadoc（不再是“future / 未注册”）。权限策略本身未改。 |
| `src/main/java/top/lsfstudio/quic/diagnostics/LsfPlayerStatus.java` | 仅更新 Javadoc，说明当前无真实映射、默认返回空列表 + 说明的边界。 |
| `build.gradle` | 让 **test source set** 继承 `modDevCompileDependencies` / `modDevRuntimeDependencies`，使适配器测试可使用真实 Minecraft/Brigadier/NeoForge 类；不改变主代码 classpath 或打包内容（jar 中已确认含 `command/LsfQuicCommand*.class`）。 |
| `.gitignore` | 追加 `logs/`：测试加载 Minecraft 日志实现时会在 worktree 根生成 `logs/*.log*`，不入提交。 |

## 2. 命令树、调用链与反馈语义

```text
LsfQuic 构造器
  └─ NeoForge.EVENT_BUS.addListener(LsfQuicCommand::onRegisterCommands)
       └─ RegisterCommandsEvent.getDispatcher()
            └─ dispatcher.register(literal("lsfquic")
                 ├─ executes             → 发送 "Usage: /lsfquic status|players|connections|diagnostics"，返回 0
                 ├─ literal("status")      → executes
                 ├─ literal("players")     → executes
                 ├─ literal("connections") → executes
                 └─ literal("diagnostics") → executes
                      └─ execute(source, subcommand, runtime)
                           ├─ effectivePermissionLevel(source::hasPermission)
                           ├─ Feedback(success → source.sendSuccess(..., false), failure → source.sendFailure(...))
                           └─ LsfQuicCommandRuntime.reply(...) → runtime.execute(...) → LsfDiagnosticsCommand.dispatchLazy(...)
```

- 四个子命令都是无参数 literal；没有注册 argument 类型，没有客户端/服务端包或网络协议变化。
- **没有使用 Brigadier `.requires(...)`**。若用 `.requires`，低权限调用者只会得到 Brigadier 的 unknown command，而不是统一的通用拒绝；当前做法让每个已知子命令都进入 handler，由 `LsfDiagnosticsAccess` 在 `dispatchLazy` 中统一判定，所有权限不足都得到同一句 `LsfDiagnosticsAccess.DENIED_MESSAGE`，且格式化器不会被调用。
- 允许时：`source.sendSuccess(() -> Component.literal(message), false)`，命令返回 `1`。第二个参数为 `false`，成功输出只发给执行者，不广播给其他管理员（diagnostics 输出可能含目标地址与故障信息）。
- 拒绝时：`source.sendFailure(Component.literal(message))`，命令返回 `0`；消息就是通用常量 `You do not have permission to run this command.`。
- 裸 `/lsfquic`：发送 `Usage: ...`（failure 样式）并返回 `0`，不触碰任何数据源。
- 未知子命令（如 `/lsfquic drop-tables`）：由 Brigadier 按未知命令/语法错误拒绝（`CommandSyntaxException`）；纯 `dispatchLazy` 自身对未知子命令仍返回 `Unknown LSF QUIC subcommand. Usage: ...`，供非 Brigadier 调用方与测试使用。
- `effectivePermissionLevel(IntPredicate)` 从 `hasPermission(4)` 向下探测到 0，恢复调用者的 vanilla 权限级别；权限阈值仍只在 `LsfDiagnosticsAccess` 中定义。

## 3. 权限与脱敏

| 子命令 | 最低权限 | 权限级别 0–1 | 级别 2（gamemaster） | 级别 3–4（admin/owner/console） |
|---|---|---|---|---|
| `status` | 2 | 通用 DENIED | 允许：服务状态、监听端口、连接数、fallback/reconnect 汇总 | 允许（同左） |
| `players` | 2 | 通用 DENIED | 允许：目前固定为 0 mapped + 映射不可用说明 | 允许（同左） |
| `connections` | 3 | 通用 DENIED | 通用 DENIED | 允许：逐连接标识、target/backend、RTT/loss、队列/spill |
| `diagnostics` | 3 | 通用 DENIED | 通用 DENIED | 允许：aggregate、每流明细、最近故障（含源标签与 detail） |

- 脱敏完全复用 `LsfDiagnosticsCommand.dispatchLazy` 的既有策略：未知子命令不因高权限变成成功；权限判定先于任何 supplier 调用，权限不足与未知子命令时**不会调用** `LsfDiagnosticsManager.snapshot()`，也不会读取玩家行（测试用计数 supplier 断言 0 次）。
- 拒绝消息不含连接 id、目标 host、最近故障 detail、玩家名或任何快照字段；`LsfQuicCommandAdapterTest` 通过实际 `dispatcher.execute(...)` 验证级别 0/1（全部子命令）与级别 2（`connections`/`diagnostics`）只收到通用 `DENIED_MESSAGE`，且不出现 `very-secret` / `SECRET_DETAIL`。
- 原有 formatter 语义保留：`status` 不输出逐连接 target；`connections` 的 `SERVER backend=` 仍是本地 Minecraft 监听端点（不是远端客户端地址），`reconnect=n/a` 等 Phase 5 既有约定未改。
- 高权限 `connections` / `diagnostics` 的敏感输出只通过 `sendSuccess(..., false)` 回给发起者；不会由本命令主动广播到其他管理员。

## 4. 数据来源、延迟采样与主线程边界

| 子命令 | 权限 | 实际数据源 | 调用 |
|---|---|---|---|
| `status` | 2 | `LsfDiagnosticsManager::snapshot`（每次查询现场构建） | `LsfDiagnosticsFormatter.formatStatus` |
| `players` | 2 | 默认空 `List<LsfPlayerStatus>` + `PLAYERS_UNAVAILABLE_NOTE`（**不取 snapshot**） | `LsfDiagnosticsFormatter.formatPlayers(players, note)` |
| `connections` | 3 | `LsfDiagnosticsManager::snapshot` | `LsfDiagnosticsFormatter.formatConnections` |
| `diagnostics` | 3 | `LsfDiagnosticsManager::snapshot` | `LsfDiagnosticsFormatter.formatDiagnostics` |

- **无全局缓存**：每次允许的 `status`/`connections`/`diagnostics` 都调用现有 `LsfDiagnosticsManager.snapshot()` 取当前内存快照；没有新增后台线程、定时器、缓存或持久化，也没有新增 `LsfDiagnosticsManager` 访问器（现有 `public static snapshot()` 已足够）。
- **延迟采样**：`dispatchLazy` 先 `LsfDiagnosticsSubcommand.parse` → `LsfDiagnosticsAccess.isAllowed`；拒绝/未知时不触碰任何 supplier。允许后只调用当前视图需要的 supplier：`players` 不构建 snapshot，其余三个不读取玩家 supplier。
- **主线程/阻塞**：命令由服务端命令调度线程同步执行（vanilla 命令模型），命令本身不发起网络请求、不读写磁盘、不等待 future、不 sleep、不启动线程。`snapshot()` 仅遍历 `ACTIVE` 注册表（O(活动连接数)）、读取原子计数器与采样器并排序；它可能短暂获取 relay 采样锁 / `RECENT_FAILURES` monitor。**重要边界（复审 Medium-1）**：relay 的 upload/refill 在持有同一把 relay lock 时同步做 spill 文件读写（`LsfStreamSpill.tryAppend/poll`），慢盘或 Windows 文件抖动时，server 命令线程可能在 snapshot 等锁时被间接阻塞超过“短临界区”。因此不宣称主线程无阻塞、无锁、硬实时或适合高频轮询；没有 benchmark/soak，见 §8。

## 5. `players` 数据边界（诚实空视图）

当前仓库中**不存在**可信的 Minecraft 玩家（UUID/名称）→ 服务端 `LsfConnectionContext` 的映射：服务端连接快照只含连接 id/role/mode/state/本地 backend 端点等，`LsfPlayerStatus` 没有填充来源；服务端 2C/2D 注册的 `LsfConnectionContext` 也未绑定玩家身份。本轮要求是“若无真实映射则诚实返回空/说明”，因此：

- `LsfQuicCommandRuntime.serverDefaults()` 的玩家 supplier 是 `List::of`，`playersNote = PLAYERS_UNAVAILABLE_NOTE`；不读取 `PlayerList`，不按连接顺序/端口猜玩家，不伪造名字、Transport Mode 或 QUIC 状态。
- 真实 `/lsfquic players` 的完整输出（级别 2–4）：

```text
LSF QUIC players (0 mapped)
note: per-player transport mapping is not implemented; no player rows are fabricated and this is not an online-player count
```

- 标题计数标为 `mapped` 而不是 `online`，并带 `note:`；**“0 mapped”不代表服务器没有在线玩家**，也不能当作在线人数。
- `LsfDiagnosticsFormatter.formatPlayers(rows)`（无 note）保留原来的 `N online` 格式与既有测试；`formatPlayers(rows, note)` 与 `LsfDiagnosticsCommand.dispatchLazy` 的 `playerMappingNote` 是给未来真实映射预留的扩展点：等有可信映射后再填充 `LsfPlayerStatus` 并决定是否传 note。
- 未验证/未做：多玩家实机显示、断线后玩家行清理、真实 Transport Mode/QUIC 状态归因；这些依赖未来的玩家身份映射和实机验收，本文件不宣称。

## 6. 自动化测试与证据

### 6.1 新增测试

| 测试类 | 数量 | 耗时 (JUnit, 本次全量) | 覆盖 |
|---|---|---|---|
| `command.LsfQuicCommandRuntimeTest` | 6 | 0.011 s | ① 权限不足与未知子命令不取样、不泄漏且返回通用 DENIED；② 允许的子命令只取自己的数据源并复用既有 formatter（`status`/`players`/`connections`/`diagnostics`，含大小写/空白）；③ players note 改动标题为 mapped 并追加说明、旧格式不变；④ `serverDefaults()` 读取 live manager 快照且 players 为诚实空映射；⑤ `effectivePermissionLevel` 还原 0..4；⑥ `reply` 成功/拒绝分流到不同反馈通道。 |
| `command.LsfQuicCommandAdapterTest` | 3 | 0.379 s | ① 直接构造真实 `RegisterCommandsEvent` 调用监听器，检查真实 Brigadier 树恰好包含四个可执行 literal、无参数、无 `.requires`（level 0 source 也能解析到各 literal）；② 用真实 `dispatcher.execute("lsfquic ...", source)` 验证 0/1/2/3/4 权限矩阵、实际输出、通用 DENIED 不泄漏，以及 `sendSuccess`/`sendFailure` 经 `CommandSourceStack` 到达记录式 `CommandSource`；③ 裸 `/lsfquic` 返回 usage，未知子命令抛 Brigadier `CommandSyntaxException`。 |

新增合计：**9 tests / 2 suites**，0 failures / 0 errors / 0 skipped。既有 `diagnostics.LsfDiagnosticsCoreTest` 18 个测试继续通过（未改其断言）。

### 6.2 适配器测试如何做到“不是 server 实例”

- `LsfQuicCommandAdapterTest` 创建真实 `new CommandDispatcher<>()` 与真实 `new RegisterCommandsEvent(dispatcher, null, null)`，直接调用 NeoForge 事件监听入口 `LsfQuicCommand.onRegisterCommands(event)`（事件对象的构造器只保存参数，不要求 server/build context）。
- 用 `new CommandSourceStack(recordingSource, Vec3.ZERO, Vec2.ZERO, null, permissionLevel, ..., null, null)` 作为 source：`server=null`、`level=null`、无实体/玩家；只注入 `permissionLevel` 与实现 `CommandSource` 的记录器（`acceptsSuccess/acceptsFailure=true`、`shouldInformAdmins=false`）。成功路径调用 `sendSuccess(..., false)` 不会触发 server 广播；拒绝的 `sendFailure` 只调用 `CommandSource.sendSystemMessage`。用 `Component.getString()` 取回纯文本断言。
- 为让测试类能加载这些 Minecraft/Brigadier/NeoForge 类，`build.gradle` 把 `modDevCompileDependencies` / `modDevRuntimeDependencies` 继承进 test source set；这是测试 classpath 的构建配置变化，不启动游戏、不加载世界/注册表/玩家，也不改主代码 classpath。
- 本次全量测试由 `gradlew.bat --offline build` 执行；JUnit XML 汇总见开头。测试过程中 `Phase4ASpillAcceptanceTest` 刷新过的 `docs/evidence/*.log` 已用 `git checkout -- docs/evidence` 还原，不在提交差异中。

### 6.3 复现

```powershell
# 在 .worktrees/p5c-command 下；本机先把主工作区未跟踪的 .research/local-maven 镜像（本 worktree 用 junction）放到 .research/local-maven
$env:JAVA_HOME='D:\lsfdc\IDE\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat --offline compileJava
.\gradlew.bat --offline test --tests "top.lsfstudio.quic.command.*" --tests "top.lsfstudio.quic.diagnostics.*"
.\gradlew.bat --offline build
git checkout -- docs/evidence   # 全量测试会刷新这些已跟踪证据日志
Remove-Item -Recurse -Force logs # 可选：测试加载 Minecraft 日志实现生成的已忽略目录
```

定向运行结果：命令/诊断过滤测试 `BUILD SUCCESSFUL`（3 suites / 27 tests，0 failures / 0 errors / 0 skipped）；最终全量 `build` 结果见开头。

## 7. 明确未验证 / 风险与后续边界

1. **实机范围有限**：2026-12-22 已用 dev `runServer` 启动真实 dedicated server（25570），并通过临时 RCON 实际执行 `/lsfquic status|players|connections|diagnostics`（见 §9，证据 `docs/evidence/phase5c-real-command-rcon.log`）。但仍**没有**真实 Minecraft 客户端/PCL、没有在玩家聊天栏输入、没有连接 25565；命令的多人玩家/聊天栏排版仍未验证。RCON 是 console permission=4，不等同于普通玩家/OP 实机。
2. **权限只做了单测 + RCON console=4 实机**：低权限 0–3 仅由真实 Brigadier 的 `CommandSourceStack.hasPermission(int)` 注入测试验证；未在 OP 列表、普通玩家聊天栏、单机作弊开关、权限插件（如 LuckPerms）下实机验证。`effectivePermissionLevel` 只探测 0..4 级，反映 vanilla/NeoForge 级别阈值；对权限系统返回的非标准/超过 4 级行为不宣称。
3. **未验证实际聊天 UI 的多行排版**：测试断言的是 `Component.getString()` 的完整多行文本；客户端聊天栏是否按行换行显示未实机查看（服务端控制台/日志文本为原始多行字符串）。
4. **`players` 无真实映射**：如上，只有故意空的视图与说明；多玩家显示准确性、断线清理、每玩家 transport 归因都未实现/未验收。
5. **性能无 benchmark / 可能被 spill IO 间接阻塞**：`snapshot()` 的 O(连接数) 遍历与锁竞争未做延迟测量/压力测试；不建议把 `/lsfquic` 作为高频轮询接口。命令在 server 线程同步执行，没有异步调度/超时保护；snapshot 获取的 relay lock 可能正被持锁的同步 spill 文件 IO 占用（复审 Medium-1），慢盘下 server 线程可能被间接阻塞。极大连接数或慢盘下仍可能占用主线程时间。
6. **错误边界**：未知子命令交给 Brigadier 标准语法错误；若需要自定义 usage 错误文本或更严格隐藏子命令存在性（tab 补全会显示四个 literal 名称），需要另行决策；当前四个子命令名本身不视为敏感信息。
7. **既有 Phase 5 数据边界仍适用**：只覆盖注册到 `LsfDiagnosticsManager` 的 packet-aware 2C/2D 连接；Phase 1 raw tunnel 与普通 TCP 不在表中；`SERVER backend=` 是本地 Minecraft 后端而不是远端客户端地址；`congestion` 仍是 `n/a`。这些来自既有 Phase 5A 快照语义，本轮未改变，详见 `docs/testing-phase5-diag.md`。
8. **变更范围**：未改 `README.md`、`docs/testing-phase4.md`、既有测试源码或生产协议/配置默认值；`docs/testing-phase5-diag.md` 仅顶部增加指向本文件的后续说明。
## 8. 真实 dedicated server 启动 smoke（2026-12-22，部分验证）

- 在 `main 8bf668d` 用 `gradlew.bat runServer --no-daemon --console=plain` 启动 dev dedicated server；`run/server.properties`：`server-port=25570`, `online-mode=false`。日志证据：`docs/evidence/phase5-real-server-smoke.log`。
- 结果：Mod 列表含 `LSF QUIC Transport 0.1.0-alpha.1`；`LSF QUIC Transport loaded`；`Done (...)`；UDP 25570 进入 `LSF QUIC listening`（multi-stream enabled）；启动期间无 command/mixin 异常。**说明真实 mod 生命周期加载与 `RegisterCommandsEvent` 监听器注册至少没有导致启动失败**。
- 初次尝试通过终端 stdin 向 server console 输入 `lsfquic status` 未观察到响应（Gradle `runServer` 在该测试终端下 stdin 未有效送达）；随后启用仅测试用的本地 RCON 成功完成真实命令验收（§9）。
- 两次启动均无新异常；通过 RCON `stop` / SIGINT 停止后 `25570` 未监听；启动前后 25565 始终只由既有 PID 23540 监听，未触碰、未重启、未发流量。

## 9. 真实 `/lsfquic` 命令通过 RCON 验收（2026-12-22）

- 在 `run/server.properties` **临时**启用 `enable-rcon=true`、`rcon.port=25576`、一次性密码后启动 dev dedicated server（25570, offline）；测试结束已用备份恢复原配置（`enable-rcon=false`、空 rcon.password、rcon.port 原 25575）。
- 通过自写最小 RCON 客户端（`.research/logs/rcon-query.ps1`，临时未入库）以 **console permission level 4** 执行：

| 命令 | 实际响应摘要 |
|---|---|
| `/lsfquic status` | `LSF QUIC status`；`server: RUNNING`；`listen: udp://0.0.0.0:25570 (packet_aware=true, multi_stream=true)`；`active quic connections: 0`；`connections created: 0, closed: 0`；`fallback count: 0`；`reconnect count: 0` |
| `/lsfquic players` | `LSF QUIC players (0 mapped)` + `note: per-player transport mapping is not implemented; ... not an online-player count` |
| `/lsfquic connections` | `LSF QUIC connections (0 active)` + `(none)` |
| `/lsfquic diagnostics` | 服务 RUNNING/listen/created/closed/fallback/reconnect；aggregate queued/mailbox/spill/dependency/tx/rx 全 0；congestion `n/a`；SERVER backend note；connections0；recent failures0 |
| `/lsfquic nope` | Brigadier `Incorrect argument for command` + usage marker（未崩溃、无数值泄露） |

- 证据：`docs/evidence/phase5c-real-command-rcon.log`。用 RCON `stop` 触发正常保存并停服（日志显示 `Stopping the server`、all chunks saved、RCON Listener stopped、BUILD SUCCESSFUL）；25570/25576 已确认释放，25565 仍仅 PID23540。
- 这证明：**真实 dedicated server 生命周期中命令注册成功且四个子命令可实际执行并返回格式化快照**。仍不证明：低权限玩家实机、多人玩家映射、聊天栏多行显示、权限插件。
