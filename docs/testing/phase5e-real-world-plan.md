# Phase 5E 真实环境验收 — 操作计划与验收清单（未执行）

> **状态：PLAN ONLY / 未执行。** 本文件是 task-48 的只读盘点结果与可执行操作计划。本任务**没有**启动 Youer、PCL、Minecraft 客户端或任何服务器，**没有**连接/触碰 25565，**没有**修改 `.research` 环境，**没有**执行任何 5E 实测。下文所有“预期 / 通过标准”都是待验证条件；目前没有任何实机项目可视为通过。

- 任务：task-48（Phase5E 隔离真实测试环境操作计划与验收清单）
- 分支 / worktree：`feature/p5e-plan` / `.worktrees/p5e-plan`；从 `main=a03606bd5b0d5422af2d7a12b13802690e83c0dd` 创建。只提交本计划文档，不 push。
- 只读盘点时间：2026-12-22 22:29–22:45 HKT。
- 规范依据：`docs/Minecraft-QUIC-Phase5D-to-Release-1.0.md` §1（§1.1–§1.6）及 §12；相关边界见 `docs/testing-phase5d-projection.md`、`docs/testing-phase5d-peer.md`、`docs/testing-phase5c-command.md`、`docs/testing-phase4e-pin.md`、`docs/testing-phase4f-compat.md`、`docs/research/phase5d-youer-remote-ip.md`。
- 执行后才创建的交付物（本轮**均未创建**）：`docs/testing/phase5e-real-world.md`、`docs/testing/phase5e-fallback.md`、`docs/testing/phase5e-address-projection.md`、`docs/testing/phase5e-public-network.md`、`docs/evidence/phase5e/`。
- 相关旧文档位于仓库根的 `docs/` 平铺目录；新路线要求的 `docs/testing/` 与 `docs/evidence/phase5e/` 是本轮新建目录。

---

## 0. 红线、边界与状态词

### 0.1 25565 / 25575 绝对红线

1. **不连接、不 ping/status、不发 TCP/UDP、不做 RCON、不改配置/世界、不 stop/start/restart 25565**。测试端口的监听、连通性检查、客户端列表连接也只能指向 25570/25576（及经用户批准的临时测试 relay 端口）。
2. **不占用 25575**。只读快照显示 25575 TCP 归 25565 的同一 Java 进程所有（见 §1.4）；测试 RCON 必须用 **25576**，且只在 `.research/youer-test/server.properties` 临时开启，结束后恢复。
3. **历史 PID 不可信**。旧文档里有 23540 / 3688 / 21700 等历史 PID；本次快照 25565/25575 的 owner 是 **PID 37964（java）**；`.research/youer-test/current-pid.txt`、`phase3-smoke.pid`、`run-info.json` 与实际进程不符。永远用端口→OwningProcess 的实时检查，不按旧 PID 文件杀进程，不按进程名 `java` 批量杀进程。
4. 每次运行前后记录 25565 的 TCP+UDP owner 作为基线。若 25570 的 owner 等于 25565 的 owner、或 25565 owner 在测试窗口内异常变化，立即停止测试并向用户报告；**不尝试修复或重启 25565**。
5. 5E-D 公网阶段只允许转发/放行独立的 **25570 TCP+UDP**；**绝不把 25565 暴露、转发或变更**。公网阶段关闭 RCON（`enable-rcon=false`）且不向公网开放 25576。若只能通过会波及 25565 的端口转发/DMZ 才能做 5E-D，则该阶段阻塞，不做。
6. 不修改生产 Youer 目录、生产配置、生产 JAR；不运行 `.research/start-youer-smoke.ps1` 未经审阅的副本。

### 0.2 本轮 / 执行阶段边界

- 本计划任务只读检查：已读 `.research/youer-test`、`.research/start-youer-smoke.ps1`、`.research/lsf-quic-client-config.phase3.bak`、PCL 与客户端 instance、旧日志/证书/端口/配置。**未**运行启动脚本、未启动/停止任何服务或客户端、未写 `.research`、未碰 25565。
- 执行阶段才允许（且须先得到用户对 §10 的确认）：改写 `.research/youer-test` 的配置/世界并在测试后恢复；临时安装候选 JAR；启动/停止隔离 Youer；启动 PCL 做人工交互；写入 `docs/evidence/phase5e/` 与 `.research/p5e-runs/`。
- **不得改代码默认值**：`server.project_remote_address` 在源码中保持默认 `false`。5E-C 的 `true` 只是 `.research/youer-test/config/lsf_quic-common.toml` 里的**显式试验开关**。是否改变默认值是在全部验收通过后的独立决策，不是本阶段动作。
- 不把自动测试、旧日志、loopback fault proxy、dev 客户端或 dev 服务端的结果当作 5E 实机通过或公网验收。
- 旧证据仅作历史背景，不能替代本轮重跑。特别是：当前已安装的客户端/服务端 JAR 是更旧的 0.1.0-alpha.1（9,675,640 bytes, F356…CC4C），尚无本轮要部署的 projection 代码。

### 0.3 证据状态词（仅执行后使用）

| 状态 | 含义 |
|---|---|
| **未执行** | 计划中，尚无本轮实测证据；本文所有项目初始为此状态 |
| **PASS** | 有本轮原始日志/截图/命令输出，满足该项全部通过标准 |
| **FAIL** | 有本轮证据表明行为不符合预期；记录复现与影响 |
| **PARTIAL** | 只覆盖了子集/某一 ALPN、某一实例或某些 API；必须写清未覆盖部分 |
| **BLOCKED** | 缺用户确认、目标 Modpack、插件、公网环境或工具，不能执行 |
| **NOT-TESTED** | 本轮未覆盖，不能写为通过 |

---

## 1. 只读基线快照（2026-12-22 22:29–22:45 HKT）

### 1.1 仓库与候选构建

| 项 | 只读观测值 |
|---|---|
| 仓库 | `D:\lsfdc\Projects\Minecraft-QUIC` |
| main HEAD | `a03606bd5b0d5422af2d7a12b13802690e83c0dd`（文档提交；工作区此前仅有未跟踪 `.worktrees/`） |
| 本计划分支 / worktree | `feature/p5e-plan` / `.worktrees/p5e-plan`，HEAD `a03606bd…` |
| 现有 JAR | `build/libs/lsf_quic-0.1.0-alpha.1.jar`：**9,845,491 bytes**，SHA-256 `07F6BAABD2A0B63BBDF408CF1464B3647A291831276B5DD10657C64BE03C6C25`（mtime 2026-12-22 01:58:37） |
| 旧构建报告 | 新路线记录 320 tests / 61 suites / 0 failures（`main=51820bd` 基线）。**本任务没有重跑 clean build**；执行前必须按 §3.2 重新构建、重记大小/哈希/测试数 |
| 旧构建风险 | `build/libs` 可能被并行工作或其他 agent 覆盖；JAR 的可用性必须以“从指定 commit 的干净构建 + 重新计算 SHA-256”为准，不直接信任残留产物 |

### 1.2 隔离 Youer 测试服务端（当前停止；仅只读读取）

| 项 | 只读观测值 |
|---|---|
| 数据目录 | `D:\lsfdc\Projects\Minecraft-QUIC\.research\youer-test`（已 ignored） |
| Youer JAR | `youer-1.21.1-b85b26e0-server.jar`：124,369,052 bytes；SHA-256 `C91552AA68FB998979A17B6DF2AED3817BD29280266B16630DBD31BCCE351767` |
| 版本（旧日志） | Youer 1.21.1-b85b26e0；Minecraft 1.21.1；NeoForge 21.1.264；Java 21.0.11（Oracle HotSpot） |
| 服务 Java | `D:\lsfdc\IDE\jdk-21\bin\java.exe`（21.0.11）；启动参数来自旧脚本：`-Xmx2G -jar youer-1.21.1-b85b26e0-server.jar --nogui` |
| 已安装 MOD | `.research\youer-test\mods\lsf_quic-0.1.0-alpha.1.jar`：9,675,640 bytes，SHA-256 `F356CA69D07FB74FB465B285CC3FE4B320E5E4FC37130B803A638E87D4ACCC4C`（旧 Phase 2D 构建，**不是**本轮候选） |
| 旧备份 | `lsf_quic-phase2d-f356-backup.jar` 与已装 JAR 同哈希；不可把它当本次新备份；安装新 JAR 前仍要再备份 |
| 世界 / 数据量 | `world/` 约 11,303,130 bytes / 46 files（复制备份成本低）；`.research/youer-test` 全目录约 506 MB（含 libraries/JAR，不必全量复制） |
| 证书 / Pin | `config\lsf_quic\server-cert.pem` / `server-key.pem`（2026-12-20 19:41:48）；证书 SHA-256（证书 DER）`023A19080955F507E1B993B2E8BBAF8E3283C224B2126D32D4DAF929FC1116C1`；与客户端 pin 一致；私钥**绝不进日志/证据/提交** |
| 旧日志 | `logs\latest.log` 最后一次会话 07:16:19 启动、07:16:47 出现 `LSF QUIC listening on udp:///127.0.0.1:25570`、07:17:47 五流连接、07:18:05 断开；最后一行 `Dev退出了游戏`。当前没有 25570 监听 → 测试服停止 |
| 过期状态文件 | `current-pid.txt`=15248、`phase3-smoke.pid`=27796、`run-info.json` 声称 state=running、`.research\pcl-copy.pid`=11176 均为旧状态（15248 当前甚至不是服务器进程）。**只信端口和实时进程** |
| 启动脚本 | `.research\start-youer-smoke.ps1`：从主工作区 `build\libs` 覆盖安装 JAR；仅在备份不存在时创建旧备份；只检查 25570；使用固定旧 stdout/err/pid 路径；启动前不备份配置/世界、不改 RCON/online-mode。**不得原样执行**；执行阶段按 §3 手工步骤或经审阅的当次脚本执行 |
| 旧 RCON helper | `.research\logs\rcon-query.ps1` 硬编码旧一次性密码和 127.0.0.1:25576；只作协议参考，执行时使用当次密码（不放文档/日志） |
| dev run 目录 | 仓库 `run\` 是旧 `gradlew runServer` smoke 数据（server-port=25570；config 中 `project_remote_address=false`）；**不是 5E 的隔离 Youer 环境**，不要用它，避免与 25570 抢端口 |

**当前 LSF 配置快照**（`.research/youer-test/config/lsf_quic-common.toml`，67 行，无 projection 字段）：

| 段 | 当前值（只读） |
|---|---|
| `[client]` | `enabled=true`, `prefer_quic=true`, `packet_aware=true`, `multi_stream=true`, `fallback_tcp=true`, `connect_timeout_ms=1500`, `idle_timeout_ms=30000`, `trusted_server_pins=["127.0.0.1:25570=023a1908…1116c1"]` |
| `[server]` | `enabled=true`, `packet_aware=true`, `multi_stream=true`, `integrated_enabled=false`, `bind_address="127.0.0.1"`, `backend_address="127.0.0.1"`, `certificate_path="lsf_quic/server-cert.pem"`, `private_key_path="lsf_quic/server-key.pem"`, `auto_generate_certificate=true`, `handshake_timeout_ms=3000`, `idle_timeout_ms=30000`, `max_bidirectional_streams=1`（启动时 WARN 提升 effective 8）, `max_connections=256`, `stream_buffer_bytes=1048576`, `connection_buffer_bytes=4194304`（启动时 WARN 提升 effective 8 MiB） |
| 缺失字段 | 文件中**没有** `server.project_remote_address`。旧日志两次出现 `Configuration file … is not correct. Correcting`（NeoForge 会重写配置）：新 JAR 首次启动**可能自动补上 `project_remote_address = false`**，所以必须先备份原文件并记录“启动前/后”的 diff |

**当前 `server.properties` 关键值**：`server-ip=127.0.0.1`、`server-port=25570`、`query.port=25570`、`online-mode=false`、`prevent-proxy-connections=false`、`enable-rcon=false`、`rcon.port=25575`、`rcon.password=`（空）、`white-list=false`、`enforce-whitelist=false`、`log-ips=true`、`max-players=4`、`level-name=world`、`level-type=minecraft\:flat`、`difficulty=peaceful`、`allow-nether=false`、`enforce-secure-profile=true`、`max-tick-time=60000`、`enable-status=true`。`server.properties.offline-backup` 存在（旧）。

**其他环境事实**：`bukkit.yml` 中 `connection-throttle: 4000`（4 秒，注意 loopback `127.0.0.1` 在旧代码中被豁免；projection 后不能假设豁免）；`spigot.yml` `bungeecord: false`；`paper-config/paper-global.yml` `proxy-protocol: false`、`velocity.secret: ''`；`plugins/` 只有 `.paper-remapped`、`bStats`，**无第三方插件**；`banned-ips.json`/`banned-players.json`/`whitelist.json` 基本为空；`eula.txt` 已接受。

### 1.3 客户端 / PCL

| 项 | 只读观测值 |
|---|---|
| PCL | `D:\minecraft\PCL2_CE_Release_x64 - 副本.exe`（22,366,273 bytes，2026-11-08）存在；路径含空格，命令一律 `-LiteralPath`。旧文档称以非提权 PCL 用于正版登录（历史，不证明本轮） |
| 当前测试 instance | `D:\minecraft\.minecraft\versions\1.21.1-NeoForge_21.1.264`（PCL 版本 id 相同；MC 1.21.1 / NeoForge 21.1.264） |
| 客户端 Java | PCL `LatestLaunch.bat` 最后启动使用 `C:\Program Files\Java\latest\jdk-21\bin\java.exe`（21.0.11）；不是服务端用的 `D:\lsfdc\IDE\jdk-21`，但版本相同 |
| 客户端 mods | `…\1.21.1-NeoForge_21.1.264\mods\lsf_quic-0.1.0-alpha.1.jar` 与 `lsf_quic-phase2d-before-online.jar.bak` 均为 9,675,640 bytes / F356…CC4C；**两个都是旧 JAR**（.bak 不会作为 mod 加载） |
| 客户端配置 | `…\1.21.1-NeoForge_21.1.264\config\lsf_quic-common.toml`：`client.enabled=true`, `prefer_quic=true`, `packet_aware=true`, `multi_stream=true`, `fallback_tcp=true`, `connect_timeout_ms=1500`, `idle_timeout_ms=30000`, `trusted_server_pins=["127.0.0.1:25570=023a1908…1116c1"]`；没有 projection 字段（server-only，客户端无关） |
| 客户端旧日志 | `…\logs\latest.log` 最后会话 2026-12-21 01:58:27 Connecting to 127.0.0.1:25570 → 01:58:28 `LSF QUIC multi-stream preflight ready … via ALPN lsf-quic/3` → `multi-stream connected` → 01:58:54 `ended (closed)`。这是 **旧 JAR 的历史日志**，不是本轮通过证据；它也显示过 `Configuration file … is not correct. Correcting` |
| 旧 config 备份 | `.research/lsf-quic-client-config.phase3.bak` 是旧客户端配置（当时 `bind_address="0.0.0.0"` 等，已过时）；不要用它恢复当前测试 instance |
| 其他 instance | `SweetPotatoClient`（id “你好，新蒸程！V1.8.2 特供版”）：MC 1.21.1、NeoForge loader（BootstrapLauncher）、351 个 mod 条目；**未装 lsf_quic**，是用户主整合包，不是隔离测试环境。`26.2-Fabric_0.19.5`（MC 26.2、Fabric）与 `自然之需YSM兼容整合1.6.2+2.1.0`（MC 1.21.11、Fabric）**不兼容**此 NeoForge 1.21.1 构建。是否选 SweetPotatoClient 的克隆作为目标 Modpack 必须由用户确认 |
| **目标 Modpack 缺口** | 以上当前测试 instance **只有 lsf_quic / 空 NeoForge**，不满足路线“至少在目标实际 Modpack 上完整游玩”。必须由用户指定实际 1.21.1 NeoForge Modpack 的隔离副本（含所需服务端/客户端 mod、版本清单和存档）；未提供前 5E-A 只能在空环境做 smoke，**不能**完成 5E-A 验收 |

### 1.4 端口 / 进程只读快照（2026-12-22 22:29 HKT）

| 端口 | 协议 | 观测 | 用途 / 规则 |
|---|---|---|---|
| **25565** | TCP + UDP (0.0.0.0 / ::) | 监听中，owner **PID 37964 (java)** | **正式服；绝对禁止触碰**；只读记录 owner 用于前后对比 |
| **25575** | TCP (0.0.0.0 / ::) | 监听中，owner **PID 37964 (java)** | 正式服 RCON（快照显示同 owner）；**禁止使用** |
| **25570** | TCP + UDP | 未监听 | 隔离 Youer 测试服 Minecraft/QUIC 端口（server-port + UDP QUIC；同号） |
| **25576** | TCP | 未监听 | 仅隔离测试服临时 RCON |
| **25572**（拟新增） | TCP + UDP | 未监听 | 可选、仅 loopback 的故障 relay（TCP→25570；UDP 可丢弃/黑洞）。**需用户确认**；不是现有环境 |
| 25570–25579 其他 | — | 快照无可疑监听（除 25575） | 使用前再查 |

只读检查示例（**不是本轮执行**；执行阶段每步前后做同样检查）：

~~~powershell
Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
  Where-Object LocalPort -in 25565,25570,25575,25576,25572 |
  Select-Object LocalAddress,LocalPort,OwningProcess | Sort-Object LocalPort
Get-NetUDPEndpoint -ErrorAction SilentlyContinue |
  Where-Object LocalPort -in 25565,25570,25575,25576,25572 |
  Select-Object LocalAddress,LocalPort,OwningProcess | Sort-Object LocalPort
~~~

### 1.5 只读快照得到的注意事项

- `project_remote_address` 是 5D 新增字段，当前 `.research/youer-test` 配置文件没有它。旧日志表明 NeoForge 会对“旧 schema”显示 `Configuration file … is not correct. Correcting` 并改写；**首次用新 JAR 启动前必须备份**，启动后检查是否自动补了 `project_remote_address = false`。不能在未备份时直接启动。
- 现有 `connection-throttle: 4000` 与旧 loopback 豁免：projection 打开后，4 秒内同 IP 重连可能被拒；测试需显式覆盖并要求不同 peer 不被误伤。不要把这误判为新 bug，应记录真实行为。
- 已有 `paper/bungee/velocity/proxy-protocol` 全部关闭；5E-C 不得在没有专门计划和用户确认时打开它们。可预期边界：开启 Bungee/Velocity/PROXY 后 LSF 的 IP 保证不成立（见 §6）。
- 旧日志和旧路线里的 PID、构建哈希、文件大小只属历史；不要拿它们当本轮实机通过证据。

---

## 2. 命名、目录与端口约定（执行阶段使用）

### 2.1 目录与命名

- `$Root = D:\lsfdc\Projects\Minecraft-QUIC`
- 每个 run 用时间戳 `$Run = Get-Date -Format 'yyyyMMdd-HHmmss'`；run 内不要复用旧目录。建议 id：`5EA-03-quic3-online`、`5EB-06-pin-mismatch` 等，写进 `run-meta.md`。
- 备份（ignored，不提交）：`$Root\.research\p5e-runs\$Run\backup\server\…`、`…\backup\client\…`。**必须在 `mods/`、`config/` 之外**，避免被游戏加载或 NeoForge 再次改写。
- 证据：`$Root\docs\evidence\phase5e\$Run\…`（最终需提交的原始证据）；可选大文件原件留在 `.research\p5e-runs\$Run\raw\` 并在报告中写相对引用。
- 当次脚本/测试插件源/哈希：`.research\p5e-runs\$Run\tools\`（不提交到 `docs/evidence`，报告写路径 + SHA-256）。
- 证据中**绝不**包含：`server-key.pem`、`rcon.password`、PCL/微软账号 token、`launcher_profiles.json`、任何带密码的配置副本。配置快照先脱敏再进 `docs/evidence`。

### 2.2 端口用途

| 端口 | 用途 | 约束 |
|---|---|---|
| 25570 TCP+UDP | 隔离 Youer 的 Minecraft TCP 与 LSF QUIC（同号，跟随 `server.getPort()`） | 仅测试环境；不得与 25565 重叠 |
| 25576 TCP | 隔离 Youer 临时 RCON（console 权限） | 只绑定/授权本机；一次性随机密码；结束恢复 `enable-rcon=false`、`rcon.port=25575`、空密码 |
| 25565 | 正式服 | 永不动 |
| 25575 | 正式服 RCON（快照） | 永不使用 |
| 25572 TCP+UDP（拟） | 仅 127.0.0.1 的故障 relay（B2/B3/B10 用，需确认） | 只转发到 25570；结束后进程/防火墙规则必须清理；不能用于 5E-D 的“公网验收” |

---

## 3. P0 — 执行前置（用户确认后才做）

### 3.1 P0-1：确认门与只读基线

1. 得到 §10 的确认；未确认时**停在这里**。
2. 新建 `.research\p5e-runs\$Run\`；记录 `Get-Date -Format o`、`git rev-parse HEAD`、`git status --short`、`java -version`、`build.gradle`、`gradle.properties`、PCL 文件哈希（不复制账号文件）。
3. 保存 `ports-before.txt` / `process-before.txt`：所有 25565/25570/25575/25576（及 25572）TCP/UDP 监听与 owner PID；25565/25575 owner 记作 `$RedLineOwners`。
4. 记录 `server.properties`、`lsf_quic-common.toml`、`server-cert.pem` 的 SHA-256；证书 DER 指纹校验为 `023A…1116C1`（`X509Certificate2.GetCertHashString('SHA256')`）。
5. **中止条件**：25570 或 25576 已被占用；25565 owner 无法读取或与当天检查不符；备份无法写；JAR 哈希不符合预期；端口项含义不明。遇到任意一项停止并报告，不试探性操作 25565。

### 3.2 P0-2：候选 JAR 干净构建与身份记录

1. 确认候选 commit（默认 `main=a03606b…`；若主线已前进，先由 lead 冻结新 SHA，不改写本文件历史）。
2. 在可写 checkout 上执行（**不在本计划任务执行**）：
   ~~~powershell
   $env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'
   .\gradlew.bat clean build --no-build-cache --no-daemon --console=plain
   ~~~
3. 记录构建日志、测试汇总（`build/test-results/test/TEST-*.xml`：suite/test/failure/error/skipped 数）、JAR 路径/大小/SHA-256。**验收依据是本次干净构建**；本快照观察到的 9,845,491 / 07F6…6C25 只是当前残留产物对照。若大小或 SHA 与记录不同，先查清原因（代码变动、脏文件、并行构建），不要直接把 `build/libs` 当候选。
4. 候选 ≥ 2 个相同 JAR：server 与 client 必须来自同一 SHA；不能混用旧 F356 或 dev 构建。将 SHA 写进 `run-meta.md`。
5. 建议验证候选 JAR 内 `project_remote_address` 仍为默认 false（对照源文件）；不要在本阶段改 Java。

### 3.3 P0-3：备份（必须在任何写操作前）

将以下复制到 `$Backup\server\…`、`$Backup\client\…`（保留相对名字），对每份记录源/目标大小与 SHA-256：

- **server（`.research\youer-test`）**：`config\lsf_quic-common.toml`；`config\lsf_quic\`（含 cert/key/spool；key 视为敏感）；`server.properties`；`bukkit.yml`；`spigot.yml`；`paper-config\`；`youer-config\`；`ops.json`、`whitelist.json`、`banned-ips.json`、`banned-players.json`、`usercache.json`、`usernamecache.json`；`mods\lsf_quic-0.1.0-alpha.1.jar`；`world\`（递归，约 11.3 MB / 46 files）；可复制 `logs\latest.log`、`logs\debug.log` 作为“测试前日志”（不是恢复必需）。
- **client（`D:\minecraft\.minecraft\versions\1.21.1-NeoForge_21.1.264`）**：`config\lsf_quic-common.toml`（以及该 config 下其他可能被改的文件）、`mods\lsf_quic-0.1.0-alpha.1.jar`、`mods\lsf_quic-phase2d-before-online.jar.bak`、`servers.dat`、`options.txt`、`logs\latest.log`。可选整个 `versions\1.21.1-NeoForge_21.1.264\` 除 assets 外；**不要**复制 PCL 账号数据库。
- 不可遗漏：旧 `trusted_server_pins` 行、`bind_address`、`online-mode`、`prevent-proxy-connections`、`enable-rcon`、`rcon.port`、`rcon.password`、`log-ips`、`connection-throttle` 的原值。备份脚本/哈希清单放 `$RunDir\backup-manifest.json`。
- `.research/youer-test/mods/lsf_quic-phase2d-f356-backup.jar` 虽已存在也不能替代本次新备份。

**备份 PowerShell 示意**（路径含空格时必须 `-LiteralPath`；执行前打印目标并核对；**本轮不执行**）：

~~~powershell
$Root = 'D:\lsfdc\Projects\Minecraft-QUIC'
$Run  = Get-Date -Format 'yyyyMMdd-HHmmss'
$Backup = Join-Path $Root ".research\p5e-runs\$Run\backup"
New-Item -ItemType Directory -Force -Path (Join-Path $Backup 'server'),(Join-Path $Backup 'client') | Out-Null

$srv = Join-Path $Root '.research\youer-test'
Copy-Item -LiteralPath (Join-Path $srv 'config\lsf_quic-common.toml') (Join-Path $Backup 'server\lsf_quic-common.toml')
Copy-Item -LiteralPath (Join-Path $srv 'server.properties'),(Join-Path $srv 'bukkit.yml'),(Join-Path $srv 'spigot.yml') (Join-Path $Backup 'server')
Copy-Item -LiteralPath (Join-Path $srv 'config\lsf_quic') (Join-Path $Backup 'server\lsf_quic') -Recurse
Copy-Item -LiteralPath (Join-Path $srv 'mods\lsf_quic-0.1.0-alpha.1.jar') (Join-Path $Backup 'server\lsf_quic-0.1.0-alpha.1.jar')
Copy-Item -LiteralPath (Join-Path $srv 'world') (Join-Path $Backup 'server\world') -Recurse
# 其余清单中的文件同样复制；不要打印/提交 server-key.pem 或任何密码

$cli = 'D:\minecraft\.minecraft\versions\1.21.1-NeoForge_21.1.264'
Copy-Item -LiteralPath (Join-Path $cli 'config\lsf_quic-common.toml') (Join-Path $Backup 'client\lsf_quic-common.toml')
Copy-Item -LiteralPath (Join-Path $cli 'mods\lsf_quic-0.1.0-alpha.1.jar') (Join-Path $Backup 'client\lsf_quic-0.1.0-alpha.1.jar')
Copy-Item -LiteralPath (Join-Path $cli 'servers.dat'),(Join-Path $cli 'options.txt') (Join-Path $Backup 'client')
~~~

（示意只覆盖核心文件；`ops/whitelist/banned/paper-config/youer-config` 等按上表补齐。恢复时先停服。）

### 3.4 P0-4：安装新 JAR（server + client）

1. 确认 25570 没有监听（如旧测试服还在：按 §9 正常停服并等端口释放；不要直接杀）。
2. 覆盖前核对 `$Backup` 里旧 JAR 的 SHA = F356…CC4C。
3. 只替换 **当前测试 instance** 的 `mods\lsf_quic-0.1.0-alpha.1.jar`，保持同一 basename；**删除/移走其它 lsf_quic 的 .jar**（不是改 `.bak`）以防重复 mod。目标 Modpack 的隔离副本另按同样步骤。
4. 复制后计算 server/client 两处 SHA-256，必须都等于本次 clean build 的 SHA；记录 `run-meta.md`。
5. `.bak` 或其他备份不要放在 `mods` 中；`start-youer-smoke.ps1` 不会做上述校验和备份，**不要用**。
6. 首次启动会由 NeoForge 纠正旧配置文件；启动前已备份，启动后比对 diff。不得跳过备份。

### 3.5 P0-5：本地 A/B/C 基础配置（仅 `.research/youer-test`）

**`config\lsf_quic-common.toml`（server）**：保持现有 `packet_aware=true`、`multi_stream=true`、`enabled=true`、`bind_address="127.0.0.1"`、`backend_address="127.0.0.1"`、证书路径不变；**`project_remote_address=false`**（5E-A/B 基线；首次启动自动补字段后核对为 false）。客户端同一文件的 `[client]` 保持 `packet_aware=true`、`multi_stream=true`、`fallback_tcp=true`、`trusted_server_pins=["127.0.0.1:25570=023a1908…1116c1"]`。若做 `/2` 单流测试，才临时把 **client** `multi_stream=false`（server 仍可多流）；若做 `/1` 测试，才临时把 client `packet_aware=false`。每次改后重启客户端并记录。

**`server.properties`（仅隔离测试服）**：
- 本地阶段：`server-ip=127.0.0.1`，`server-port=25570`，`online-mode=false`（5E-A2 才切 true，见 §4），`prevent-proxy-connections=false`，`log-ips=true`，`white-list=false`，`enforce-whitelist=false`，`max-players=4`，`level-name=world`；
- **临时 RCON**：`enable-rcon=true`、`rcon.port=25576`、`rcon.password=<当次随机一次性密码>`。用环境变量/安全输入给 helper，不复用旧密码，不写进 `docs`/`run-meta`/截图。`rcon.port` 原 25575 仅用于恢复，绝不临时使用。测试完立即改回 `enable-rcon=false`、`rcon.port=25575`、`rcon.password=`（空）。
- 不在本轮改 `query.port`、`level-type` 等无关项；`difficulty` 等保持快照。若测试需要 `online-mode=true`，须先经用户确认（§10），改后重启并记录。
- 只使用 `.research/youer-test`；不要启动 `run/` 或正式服。

### 3.6 P0-6：启动、就绪判定与 RCON smoke

1. 在 `$RunDir\console\` 下用独立 stdout/stderr（不要覆盖旧日志）：
   ~~~powershell
   $java = 'D:\lsfdc\IDE\jdk-21\bin\java.exe'
   $wd   = 'D:\lsfdc\Projects\Minecraft-QUIC\.research\youer-test'
   $out  = Join-Path $RunDir 'console\youer.out.log'
   $err  = Join-Path $RunDir 'console\youer.err.log'
   $p = Start-Process -FilePath $java -ArgumentList '-Xmx2G','-jar','youer-1.21.1-b85b26e0-server.jar','--nogui' -WorkingDirectory $wd -RedirectStandardOutput $out -RedirectStandardError $err -PassThru -WindowStyle Hidden
   Set-Content -LiteralPath (Join-Path $RunDir 'server.pid') -Value $p.Id
   ~~~
   （示意；执行前确认 `$RunDir` 已建、`$wd` 精确、`25570` 无监听。记录 PID 后再次核对 `$p.Id -ne $RedLineOwners`。）
2. 等待 `logs\latest.log` 出现 `Done (`、`LSF QUIC listening on udp://…:25570`、`LSF QUIC server certificate SHA-256: 023A…1116C1`、`LSF QUIC Phase 2D multi-stream enabled`；没有 `Mixin`/启动致命异常。出现 `Configuration file … is not correct. Correcting` 是预期的旧 schema 迁移，记录 diff。
3. 验证监听：`25570 TCP+UDP` owner 是本次 `$p.Id`；`25576 TCP` 仅测试 RCON；`25565` owner 仍等于 `$RedLineOwners`。
4. 用当次 RCON helper（127.0.0.1:25576，当次密码）执行并保存输出：`lsfquic status`、`lsfquic diagnostics`、`lsfquic connections`、`lsfquic players`、`list`。预期 `server: RUNNING`、`listen: udp://127.0.0.1:25570 (packet_aware=true, multi_stream=true)`、`active quic connections: 0`、0 failures；`players` 仍为 “0 mapped” 说明（无真实玩家映射，勿当在线人数）。
5. 记录无新异常后，才进入 5E-A。**若启动失败/端口 owner 异常/出现 25565 绑定迹象：停，不继续。**

### 3.7 P0-7：每个用例后的取证与停服（统一收尾）

1. 用例结束先在客户端退出世界/PCL（正常退出或按用例要求断线），服务端确认 `lost connection`；立即复制 **server `logs\latest.log`、`debug.log`** 和 **client `logs\latest.log`、`debug.log`** 到 `docs\evidence\phase5e\$Run\…`（latest 会被下一次启动覆盖/轮转）；保存必要的 F3/界面/聊天截图（`screenshot-*.png`）。
2. 通过 RCON 取 `lsfquic status|connections|diagnostics` 输出到 `rcon-*.txt`；记录 `ports-after.txt`、`process-after.txt`。
3. 停测试服：RCON `stop`（或控制台 `stop`），等待 `Stopping the server` / 进程退出 / `25570、25576` 释放；超时只允许按 `$RunDir\server.pid` 精确核对后处理，禁止杀 `java` 进程名或 25565 owner。
4. 如果本用例改了配置，按 §9 局部回滚到该用例前备份并确认 SHA；再进入下一个用例。失败证据保留，不覆盖。

## 4. 5E-A — 真实基础连接（PCL 与隔离 Youer）

**入口条件**：§10 的用户确认已取得；P0 完成；候选 JAR 的 server/client SHA 一致；`project_remote_address=false`（5E-C 前不打开）；25565 owner 与 §3.1 基线相同；25570 无监听。

### 4.1 子阶段顺序

| 顺序 | 内容 | 目的 / 边界 |
|---:|---|---|
| A0 | 空 `1.21.1-NeoForge_21.1.264` + PCL 的 ALPN /3 offline smoke | 只验证新 JAR 在真实 PCL 生命周期下能进服；**不算**目标 Modpack 验收 |
| A1 | 同 instance 的 ALPN /3 手动全项（§4.3） | 真实基础连接主体：登录/Configuration/Play/五流/交互/退出/重启 |
| A2 | `online-mode=true`，正版账号由 PCL 登录 | 验证未绕过 Minecraft 身份认证；`prevent-proxy-connections=false` 仍保持（避免把 C 的项混入 A） |
| A3 | 临时 `client.multi_stream=false` → ALPN `lsf-quic/2`（单流） | /2 登录/进服/移动/退出；记录与 /3 的差异 |
| A4 | 临时 `client.packet_aware=false` → ALPN `lsf-quic/1`（raw tunnel） | 只做兼容 smoke，并记录 /1 不捕获 peer、不投影的已知边界 |
| A5 | **用户指定的目标 Modpack 隔离副本**的完整游玩（§4.3 全清单） | **5E-A 真正门槛**；空环境结果不能代替 |

### 4.2 操作步骤（每一步都保存证据；`$RunDir` 见 §2.1）

1. 启动隔离服（§3.6）；在 RCON 记录 `lsfquic status` baseline（expected: server RUNNING, active 0, created 0, fallback 0, reconnect 0）。
2. **人工启动 PCL**（不得由脚本/agent 自动启动或输入账号）：用 `-LiteralPath` 路径 `D:\minecraft\PCL2_CE_Release_x64 - 副本.exe`；选择 `1.21.1-NeoForge_21.1.264`；多人游戏 → 添加/进入 `127.0.0.1:25570`。A1 用 offline 模式的测试用户名（如 `Dev`，与旧测试一致即可，不涉及生产账号）；A2 用 PCL 已登录的正版账号（旧日志称 `LiSFeDCo_`，不记录任何 token）。
3. 观察客户端日志（`…\logs\latest.log`；必要时 `debug.log`）出现：
   - `LSF QUIC multi-stream preflight ready for 127.0.0.1:25570 via ALPN lsf-quic/3; streams={…}`
   - `LSF QUIC multi-stream connected to 127.0.0.1:25570 via ALPN lsf-quic/3 … transport is now immutable for this session`
   - `LSF QUIC packet-aware pipeline attached …`、`skipped Minecraft stream cipher setup via setEncryptionKey`、`skipped vanilla compression setup`（具体行随版本）
   - 服务端 `LSF QUIC multi-stream group N accepted (context N, source port P)`、`… joined the game`/`joined the game`。
4. 进入世界后按 §4.3 做完整人工操作：每个操作后截图/记时间，标出在客户端日志里的关键行；RCON 实时执行 `lsfquic connections`、`lsfquic diagnostics` 记录 active/流/队列/失败计数。
5. 退出后立即复制 logs 到证据目录，执行 §3.7 收尾。A1 的任何失败都先保存日志，再决定修复/重跑；**不要删失败日志**。

### 4.3 5E-A 验收矩阵（全部初始为“未执行”）

| ID | 验收项 | 操作 / 观测（本轮假设，待实测） | 通过标准 / 证据 | 状态 |
|---|---|---|---|---|
| A-01 | QUIC/TLS 1.3 握手 + Pin | PCL 进入服务器；对照服务端启动日志的证书 SHA-256 与 client `trusted_server_pins`；保存两条连接日志 | 出现 `lsf-quic/3`（或 /2）preflight ready + connected；server 端 accepted 同 source port；Pin 值精确一致；无 mixin/classload 错误；可选抓包确认 TLS 1.3 | 未执行 |
| A-02 | 正版 Login，不绕过认证 | A2 切 `online-mode=true` 后用正版账号；保存 server 日志 UUID 与 client 登录画面 | 服务端 `logged in` / `joined the game`，UUID 为账号真实 UUID；无 `OFFLINE/INSECURE MODE`；无 authlib/session 失败导致绕过 | 未执行 |
| A-03 | Configuration | 完整登录流程的日志 | 客户端完成 CONFIGURATION（`custom payload … classified as CONTROL (state=CONFIGURATION…)` 双向）、进入 PLAY；无卡在配置阶段 | 未执行 |
| A-04 | Play | 进入实际世界，截图 F3 坐标、游戏内画面 | 玩家进入世界，无 disconnect/crash；server `joined the game` | 未执行 |
| A-05 | 五条逻辑 Stream S0–S4 | 一次会话中做移动、攻击/交互、实体、区块/容器、命令等；RCON 中途 `lsfquic connections`，退出后看 group summary | 出现 `streams={CONTROL=0, REALTIME=4, INTERACTION=8, ENTITY=12, BULK=16}`；`accepted … streams=5`；退出 `ended (closed)`；五流均出现真实帧数（方向合理：如 INTERACTION 主要 C→S，ENTITY 主要 S→C），无残留 active/queue | 未执行 |
| A-06 | 玩家移动 | 按 W 跑 20–30 s、跳跃、冲刺、转向；记录起止坐标 | 无明显回退/卡顿/位置异常；F3 截图；两端无 relay error | 未执行 |
| A-07 | 攻击与交互 | 攻击实体、左/右键、放置/破坏方块、使用物品 | 无丢失/重复/因果倒置（客户端看到的伤害/方块变化与服务端一致）；日志无 error | 未执行 |
| A-08 | 实体同步 | `/summon` 实体并在客户端观察其移动/状态；RCON 查实体 | 实体生成/位置/状态与服务器一致；无重复实体 | 未执行 |
| A-09 | 区块与光照 | `/tp` 到远处（例如 `1000 100 1000`）触发新区块；放置火把/打开 F3 light；再传回 | 区块正常加载/更新、无黑块/永久未加载；光照变化正常；无 BULK reader/writer error | 未执行 |
| A-10 | 容器操作 | 放置箱子并开关、放入/取出物品；`data get block` 校验 | 容器 UI 正常，权限/槽位/物品数量一致；无重包/丢包 | 未执行 |
| A-11 | NeoForge Custom Payload 双向 | 观察 Configuration/Play 期间自带 payload；目标 Modpack 的网络 Mod 也覆盖 | 客户端日志出现 `CLIENTBOUNDCustomPayloadPacket` 与 `SERVERBOUNDCustomPayloadPacket` 分类（或等价双向证据），无 unknown-payload 错误 | 未执行 |
| A-12 | 传送 | RCON `/tp` 玩家到不同坐标/维度（如允许） | 传送成功、客户端收到正确位置；无断线/回退；证据截图 | 未执行 |
| A-13 | Server Transfer | 由隔离服 RCON/控制台执行 1.21.1 `/transfer` 到受测端自身或用户批准的第二隔离端点；记录跟随后结果 | 行为明确：若支持则新连接仍走既定 QUIC 路径并出现新登录；若拒绝/失败，精确记录客户端提示与日志；无旧 Session 继续承载新登录；**未测/行为不明 = BLOCKED，不得算 PASS** | 未执行 |
| A-14 | 正常退出 | Pause → Disconnect；等 2 s 后查 RCON | 客户端 `session N … ended (closed)`；server `group N ended (closed)` + lost connection；`lsfquic diagnostics` active 0、队列/spill/dependency pending 0 | 未执行 |
| A-15 | 异常断开 | 会话中强关客户端或断网（需记录方式）；另用新会话验证 | 服务端在 idle/超时后清理；不见旧 context 泄漏；`lsfquic connections/diagnostics` 回到 0 active；随后新登录成功 | 未执行 |
| A-16 | 服务端重启 | RCON `stop` 优雅停服 → 重新启动 → 新登录 | 旧 session 不复用；`connections created/closed` 重置来自新 JVM；新会话正常进服；无端口残留冲突 | 未执行 |
| A-17 | **目标 Modpack 完整游玩** | 在用户确认的隔离副本（同 MC 1.21.1/NeoForge 21.1.264/JDK 21）安装同一 JAR，重复 A-02..A-16 并记录 Mod 清单/版本 | 目标包完整登录、配置、游玩；至少一个完整游玩周期及关键操作；证据包含 mod 列表与版本；仅在空环境做的不算 | 未执行 |
| A-18 | /2 与 /1 兼容 | A3：仅 client `multi_stream=false`；A4：client `packet_aware=false`；每次改后重启 PCL | /2：日志 `ALPN lsf-quic/2`、`packet-aware connected`、进入世界/退出；/1：`via QUIC … stream 0`；**记录 /1 的 context/peer 不存在、地址为 loopback** | 未执行 |

**补充要求**：A-05 的“五流均承载真实帧”不能只凭握手日志；需要会话 summary 的行数/流计数（或 RCON `lsfquic connections` 输出）证明五条流实际承载数据。若只看到握手未看到五流数据，标 `PARTIAL`。

## 5. 5E-B — TCP fallback 与安全降级

**入口条件**：5E-A 的 /3 基本连接已通过（至少 A-01..A-05、A-14）；先做本节的“正向”回退（B-01/B-02/B-03），再做安全负向（B-06/B-07/B-08/B-09/B-10）。每个用例都是独立 run，只改一个变量；改前备份、改后恢复。**空 instance 上的 fallback 结果写清 instance 边界；目标 Modpack 至少复测 B-01、B-02、B-06、B-10（若未做则总报告注明）。**

**公共做法**：每次只改 `client/config/lsf_quic-common.toml` 的 `trusted_server_pins` / `fallback_tcp`，或只改 `server` 的 `enabled`/`packet_aware` 或临时停服；重启对应进程；启动 PCL 尝试连接；截图用户可见错误/成功世界画面；保存双方最新日志；恢复前一文件（并核对 SHA）。对每例记录：实际设置的脱敏 diff、用户可见结果、客户端日志原文、服务端日志、RCON `lsfquic status|connections|diagnostics` 输出。

### 5.1 汇总矩阵（全部初始为“未执行”）

| ID | 场景 | 精确设置（隔离环境） | 预期用户结果 | 预期 failure kind / fallback reason | 必须检查的服务端日志 / 禁止项 | 状态 |
|---|---|---|---|---|---|---|
| B-01 | UDP 端口关闭 / 无 QUIC listener（TCP 仍在） | `.research/youer-test/config/lsf_quic-common.toml` 的 `[server] enabled=false`；重启 Youer；保留 `server-port=25570` TCP | 客户端经 TCP 进服（原版连接） | 客户端日志出现 multi-stream/packet-aware unavailable，然后 `LSF QUIC unavailable … falling back to TCP`、`LSF TCP fallback connected`；kind 大概率为 `QUIC_TIMEOUT`/`NO_QUIC_LISTENER`/`NETWORK_UNAVAILABLE`（4F 已证 Windows 上不精确，记录实际值）；fallback reason 应为 `PREFLIGHT_UNAVAILABLE`（按日志映射） | 服务端仅普通 TCP join（无 `LSF QUIC multi-stream group`/pipeline attached）；`lsfquic status` 显示 QUIC 未 RUNNING/无 active；25565 owner 不变 | 未执行 |
| B-02 | 客户端 UDP 出站被阻断（等价模拟） | 需用户批准 `25572`：loopback 故障 relay 监听 TCP 25572→25570、UDP 25572 丢弃/不回包；client 在 127.0.0.1:25572 增加同指纹 pin；Minecraft 进 `127.0.0.1:25572` | QUIC 失败后 TCP 经 25572 转发进服 | 日志显示不可用 → `falling back to TCP` → `LSF TCP fallback connected to 127.0.0.1:25572`；kind 记录实际（可能 `QUIC_TIMEOUT`/`NO_QUIC_LISTENER`） | 服务端普通 TCP join；无 LSF QUIC pipeline；**此结果是 loopback 故障代理，不是 OS 级出站阻断；不得当作 5E-D 公网证据** | 未执行 |
| B-03 | UDP 黑洞 → 握手超时 | 同 B-02 的 25572 relay，UDP 收包但不回应（drop）；client `connect_timeout_ms=1500`（原值）；记录尝试耗时 | 等待超时后回退 TCP 进服；用户可见总等待明显增加但可连接 | 日志含 `Connection timed out after 1500 ms`（或实际 timeout）；kind `QUIC_TIMEOUT`；fallback reason 按日志映射 `PREFLIGHT_UNAVAILABLE`；总耗时 = 多 ALPN 尝试之和（记录秒表/日志时间戳，不预填） | 与 B-02 相同；记录超时后仍没有任何 pin/TLS 安全绕过 | 未执行 |
| B-04 | ALPN 不匹配 | server `[server] packet_aware=false`（保留 `enabled=true`）；client 仍 `packet_aware=true`、`multi_stream=true`；重启 | 按既定能力选择策略：首选 /3、/2 都不可用后，若 server 提供 /1 则记录 `via QUIC` 或落到 TCP；无论哪种都必须记录 | 客户端应出现 `multi-stream negotiation unavailable … falling back to Phase 2C/TCP selection` 与 `packet-aware negotiation unavailable … continuing with the Phase 1/TCP selection path`；若落到 /1 则 `LSF QUIC connected …`；不要求精确 `ALPN_MISMATCH`（4F：Windows 常为 `QUIC_TIMEOUT`/`NO_QUIC_LISTENER`）；不得绕过 Pin（可用错 pin 复测一次安全拒绝） | 服务端仅相应 ALPN 参与；记录实际是否走 /1 或 TCP；**/1 仍无 peer 上下文**；无安全绕过 | 未执行 |
| B-05 | 服务端 QUIC 不可用（整个服务不可用） | 正常停掉隔离 Youer，确认 25570 TCP/UDP 均无监听后，PCL 尝试连接 | 连接失败/用户看到 Couldn’t connect；不存在可成功回退的 TCP | 日志有 QUIC 不可用 → 尝试 TCP fallback → `LSF TCP fallback to … failed`/超时；记录 kind 与原因 | 服务端无新日志（已停）；无崩溃/挂起；25565 不受影响 | 未执行 |
| B-06 | Pin 不匹配 | client `trusted_server_pins=["127.0.0.1:25570=0000000000000000000000000000000000000000000000000000000000000000"]`（64 个 0，仅测试） | 被拒绝，不进入世界；界面显示安全/指纹失败类错误 | 客户端 ERROR 含 `security failure … refusing any fallback` 与 `(PIN_MISMATCH)`；failureKind `PIN_MISMATCH`、category `SECURITY`、`fallbackAllowed=false`；**不得出现** `LSF TCP fallback connected` | 服务端无成功 group/login；记录 TLS 握手失败；RCON 无新连接 | 未执行 |
| B-07 | Previous Pin 到期 | client pins = 随机/全零 current + `127.0.0.1:25570=023A…1116C1;previous_until=2026-12-01T00:00:00Z`（已过期，日期小于测试日）；可选先测 previous_until 为未来时能通过作为对照 | 被拒绝，不进入世界；不 TCP 回退 | 日志含 `PREVIOUS_PIN_EXPIRED`（粗粒度 failureKind 仍 `PIN_MISMATCH`、SECURITY、fallbackAllowed=false）；无 `LSF TCP fallback connected`；到期后旧 cert 不接受 | 服务端握手失败；无成功登录/组；不得出现旧 Pin 被静默接受 | 未执行 |
| B-08a | 完全未配置该端点 Pin（legacy 路径） | client `trusted_server_pins=[]`（或只有其他 host:port） | **直接普通 TCP**进入世界；不尝试 QUIC（这是代码的已记录 legacy 行为，不是“从安全 QUIC 静默降级”） | 日志 `no certificate pin configured for 127.0.0.1:25570; using normal TCP`；fallback reason `NO_PIN`；无 QUIC 握手尝试 | 服务端普通 TCP join；**报告必须把它与 B-08b 的 fail-closed 区分**，不能写成“Pin 缺失被拒绝” | 未执行 |
| B-08b | 当前 Pin 缺失/损坏（有配置意图） | 8b-1：仅 previous 条目（无 current）；8b-2：`127.0.0.1:25570=NOT-HEX`（畸形 current）。分别测 | 连接被拒绝，**不 QUIC 也不 TCP** | ERROR 含 `certificate pin configuration … is invalid … refusing to connect and refusing plaintext TCP fallback` 或 `has no usable current pin; fix client.trusted_server_pins (refusing TCP fallback)`；`MISCONFIGURED`、无 fallback；无 `LSF TCP fallback connected` | 服务端无新连接/无 group；用户看到错误提示；与 B-08a 明确区分 | 未执行 |
| B-09 | TCP fallback 被关闭 | 在 B-01 状态（server `enabled=false`）下，client `fallback_tcp=false`；保留正确 pin | 连接失败，不能进服 | 日志 `LSF QUIC unavailable … fallback_tcp=false, closing connection` 或等价；无 `LSF TCP fallback connected`；记录 kind/原因 | 服务端无新连接；确认关闭 UDP listener 与 TCP fallback 开关的组合同样不能登录 | 未执行 |
| B-10 | QUIC 会话建立后中途断开 | 已进服后，通过经批准的 `25572` relay 或用户批准的 OS 级规则使 UDP 中断，而 TCP 通路仍在；保持默认 `idle_timeout_ms=30000`（或经记录改为 5000 以缩短等待） | 客户端最终断开、**不自动迁移到 TCP**；重新连接后重新 Login（新 QUIC 会话） | 客户端日志 `LSF QUIC multi-stream session N … ended unexpectedly; no TCP fallback after session establishment`（或等价）；之后无 `LSF TCP fallback connected`；成功重连有**新的** `multi-stream connected` 与 `session` id / server 新 group | server `relay ended (closed)`、`group N ended`、lost connection；RCON active 回 0；重连（等过 throttle 或使用另一 peer）正常；旧 session 不承载新登录 | 未执行 |

### 5.2 证据与判定补充

- **用户可见结果**：每个用例各一张截图（成功世界画面 或 连接失败画面），文件名带用例 id。
- **failure kind / fallback reason 现状缺口**：客户端 `LsfDiagnosticsManager` 只在内存、**不写盘**；`/lsfquic` 是服务端命令，只反映服务端状态。真实 PCL 客户端没有可读取这些枚举的 UI/导出。当前可从客户端日志原文读出 `PIN_MISMATCH`、`PREVIOUS_PIN_EXPIRED`、`MISCONFIGURED` 等 kind/原因文本；`LsfFallbackReason` 枚举本身**不打印**。执行时：
  1. 保留客户端日志原文与时间戳；在报告中写“日志文本映射 + 源码依据”，不得伪称导出了枚举。
  2. 若要求逐项提供机器枚举（尤其 `fallback count` / `fallbacksByReason`），则需先得到用户同意做最小的诊断导出/日志增强（另立任务，不在本计划擅改代码）。
  3. 不能取得证据的项标 `PARTIAL`/`BLOCKED`，不能写 `PASS`。
- **服务端日志**：每次连接后保存 `logs/latest.log`；找 `multi-stream group accepted` / `packet-aware pipeline attached` / `lost connection` / `logged in`；对安全拒绝应有 TLS 握手失败/无新 group（具体措辞以日志为准）。
- **B-02/B-03/B-10 的模拟边界**：loopback 故障 relay 不是 OS 防火墙、不是真实公网。若用户要求“真实客户端 UDP 出站被阻断”，则需要在非 loopback 网络路径或第二台机器上完成并记录网络拓扑；否则相应项只能算 loopback 模拟（放在证据里，5E-D 才有公网结论）。不得用 4F 自动 fault proxy 结果替代 PCL 实机。
- **每例收尾**：按 §3.7 复制日志/截图、RCON 快照、停服（或切回基线路由），恢复被改配置与 SHA；确认 25565 owner 未变。

## 6. 5E-C — 真实远端地址投影（只在隔离服显式 opt-in 试验）

**入口条件**：5E-A 基本通过；5E-B 的安全负向（B-06/B-07/B-08b/B-10）已通过；用户明确批准；源码默认值仍是 `false`。**在 5E-C 之前的所有 run 中 `server.project_remote_address` 必须为 `false`。**

### 6.1 显式开启方式（只改隔离测试服，不改仓库默认）

1. 停隔离服 → 备份 `.research/youer-test/config/lsf_quic-common.toml` → 编辑（**仅**测试服）`[server]` 段：
   ~~~
   project_remote_address = true
   ~~~
   其余 `packet_aware=true`、`multi_stream=true`、`bind_address="127.0.0.1"` 保持；client 无需也不应开启该键（server-only）。源码 `QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS` 默认仍为 `false`；本阶段不修改仓库代码/默认值。
2. 启动隔离服，记录 config 全文（脱敏）与启动日志。**注意：启动日志/命令没有直接输出该开关的字段；不要把“配置里写了 true”当成唯一证据**，必须用下行成功日志 + API 工具观测。
3. 成功投影时服务端应出现类似 `LSF QUIC Phase 5D: projected server-observed initial UDP endpoint onto Connection.address (port=<UDP 源端口>)` 的 INFO；若出现 `cannot project … vanilla/loopback address semantics are retained …` 则记录为 FAIL/降级，不继续宣称投影生效。
4. 结束 5E-C 后必须把 `project_remote_address` 恢复为 `false`（或恢复原配置备份）并重启验证；**不得把 true 带进 5E-D 公网或任何生产/默认配置**，除非后续另有决定。

### 6.2 观测工具与非 loopback 源地址（需要用户确认）

现有 PCL/空 Youer 没有可查看 `Connection.address`、Bukkit 事件的现成入口；仅有服务端日志与 RCON `/lsfquic`。为满足路线中的 API 检查，执行阶段需用户批准以下**测试专用**手段（都不进生产提交）：

- **测试用临时 Youer 插件**（放在 `.research/youer-test/plugins/`，记录 jar/源 SHA-256，测试结束移走）：在 LOWEST 监听并记录（写独立 `p5e-address.log` + 屏幕/RCON 摘要）：
  - `AsyncPlayerPreLoginEvent`：`getAddress()`、`getRawAddress()`；
  - `PlayerPreLoginEvent`：`getAddress()`；
  - `PlayerLoginEvent`：`getAddress()`、`getRealAddress()`；
  - `PlayerJoinEvent`：`Player#getAddress()`、`Player#getIpAddress()`、`Player#spigot().getRawAddress()`、`getHAProxyAddress()`；
  - Paper/Youer 的 `PlayerConnectionCloseEvent`（按实际 API 名）的 address；
  - 一个管理命令（例如 `/p5e-addr <player>`）读取 `ServerPlayer.connection.getRemoteAddress()`、`ServerPlayer.getIpAddress()`、`Connection.getLoggableAddress(true/false)`、并记录 `Connection.address` 直读/有效 getter 的差异；
  - 记录 `PlayerHandshakeEvent` 的 hostname/socketAddressHostname（用于伪造测试观察）。
- **需要非 127.0.0.1 的源地址**：只连 `127.0.0.1` 时，IP 仍是 loopback，不能证明 IP 语义。执行阶段优先让 PCL 连接本机的 LAN IP（例如 `192.168.x.x:25570`；需把 `server.properties` `server-ip` 临时改为空或 `0.0.0.0`、`server.bind_address="0.0.0.0"`，并为私有 LAN 配置放行 TCP+UDP 25570 的防火墙规则，**仅私有 profile/网段**）。这样服务端看到非 loopback 源 IP。若无法/未获批准：只能做 127.0.0.1 下的端口级对比并标 `PARTIAL`，**不得**宣称 IP 地址验收通过。
- 在客户端连接时用只读方式（PCL 启动的 java 进程的 `Get-NetUDPEndpoint -OwningProcess <clientPid>`）记录客户端 QUIC UDP 源端口，与服务端 `source port`/插件记录对比；不要把服务端 `channel.remoteAddress()` 的 loopback backend 临时端口当成投影结果。注意 `lsfquic` 的 SERVER 行 `backend=` 是本地 listener，不是客户端地址；`/lsfquic players` 仍是未实现映射的 0 行说明，**不能**当作地址证据。

### 6.3 5E-C 验收矩阵（全部初始为“未执行”）

| ID | 检查项 | 操作 / 预期观测 | 通过标准 / 证据 | 状态 |
|---|---|---|---|---|
| C-01 | /3 显式 opt-in 基本投影 | 以 projection=true 启动；PCL 经 `lsf-quic/3` 用非 loopback 源登录；对照 server logs/插件 | 日志有 `Phase 5D: projected … (port=P)`；`Connection.getRemoteAddress()` = server-observed UDP 端点（IP+port 精确等于插件/抓取值）；不是 127.0.0.1 backend 端口；无 projection 失败 warn | 未执行 |
| C-02 | /2（2C）同样投影 | 临时 client `multi_stream=false`，server 仍 true；重复 C-01 | ALPN `lsf-quic/2` 下同样得到 peer；不能只在 /3 验证就写“全部 ALPN” | 未执行 |
| C-03 | 地址 API：Connection/Player/事件 | 测试插件记录：`Connection.getRemoteAddress()`、`Player#getAddress()`、`Player#getIpAddress()`、`PlayerConnectionCloseEvent` 地址、`AsyncPlayerPreLoginEvent`/`PlayerPreLoginEvent`/`PlayerLoginEvent` 的 logical 地址 | 这些 logical API 返回 peer（端口按各自 API 类型）；不是 loopback。**raw API**（`getRawAddress()`、`getRealAddress()`、`Player#spigot().getRawAddress()`）按 5D 文档仍为 loopback → 单独记录为已知限制/不通过，不能算所有这些 API 都通过 | 未执行 |
| C-04 | `getLoggableAddress()` 与 IP 隐藏 | `log-ips=true` 登录查看日志/插件值；再切 `log-ips=false` 连接（改后重启）再观察 | true 时记录 peer；false 时显示 `IP hidden` 且日志/插件不泄露 peer；测后恢复 true | 未执行 |
| C-05 | connection-throttle | 保持 `bukkit.yml connection-throttle: 4000`；同一 peer 4 秒内快速两次连接；另一不同 peer（如 LAN vs loopback）在窗口内尝试；等过 4 秒再试 | 同 peer 第二次被 vanilla throttle 拒绝并记录日志/用户提示；不同 peer 不受影响；>4s 后恢复。若与预期不符，记录发现，不静默改大/改小来“通过” | 未执行 |
| C-06 | IPv4 IP Ban 查/写/踢/在线匹配 | 备份 `banned-ips.json`；projection=true 且玩家在线：① RCON `ban-ip <peerIP>` → 新连接被拒；② 在线玩家时 `ban-ip <player>` → 检查 `banned-ips.json` 写入的是 peer IP（非 127.0.0.1）且该玩家被踢；③ 记录 `getPlayersWithAddress` 行为；④ 另一 peer 不在场时不能验证误伤则标未测；⑤ `pardon-ip` 后恢复 | 所有实际执行的项与证据；任何写 127.0.0.1 或误踢 = FAIL；IPv6 另列 C-13。测试后恢复 `banned-ips.json` 备份 | 未执行 |
| C-07 | online-mode + prevent-proxy-connections | ① online-mode=true、prevent-proxy=false（projection=true）正版登录；② 经用户同意后 online-mode=true、`prevent-proxy-connections=true` 再登录，并记录结果；③ 记录 `hasJoinedServer(username, hash, ip)` 第三参证据（需要经批准的最小测试 instrumentation；若拿不到则只能报告结果，标 `PARTIAL`）；④ 恢复 false/false | ①成功且无 auth 绕过；②若第三参为 peer IP 则按测试结果记录（外部 session server 可能拒绝，不能伪造成功）；③读取点/参数有直接证据；④不把 offline-mode 当作该验收 | 未执行 |
| C-08 | 至少一个真实第三方 IP 检查/审计插件 | 用户提供/批准 jar 及来源，在隔离服安装（记录 SHA-256、版本）；以 allow/deny 或查看命令观察真实 peer | 插件实际读到并展示/执行正确 peer；保留插件日志/截图；**当前 `plugins` 无第三方插件，未提供则 BLOCKED**；不得用自写插件冒充“第三方” | 未执行 |
| C-09 | 普通 TCP 不受影响、无 LSF attr | client `enabled=false`（或不装模组）经 `127.0.0.1:25570` 普通 TCP 登录（projection 仍 true） | 服务端无 `LSF QUIC pipeline attached`；插件读到普通 TCP 的 loopback 语义地址，无 peer attribute；登录正常；不能因 projection=true 被改写 | 未执行 |
| C-10 | 断开/重连/服务端 stop+restart 不残留旧 peer | 在 projection=true 下断开→重连（注意 throttle 等待）；RCON `stop`→启动→重新登录 | 断开后 context/active=0；新会话的 peer 来自新握手（可以换端口/换源 IP 验证）；没有旧地址或旧 context 被复用；重启 logs 重新开始 | 未执行 |
| C-11 | 伪造 hostname / Bungee 风格握手 / 自定义 payload 不能覆盖 peer | 测试专用 harness 或临时 probe（不在生产）发送含 `NUL`/伪造 IP 的 server address、Bungee 风格字段、`X-Forwarded-For`/`CLIENT_IP` 等 payload（`spigot.yml bungeecord=false` 基线；若开 bungee=true 只在隔离服并明确“不支持/另测”）；测试插件检查 peer API/ban 键 | 验证过的 peer 在所有 logical 读取点、ban 键不被伪造值替代；`bungee=true` 等代理覆盖路径若未覆盖，记录其不支持边界；本项无工具/未执行 = BLOCKED，不得假设通过 | 未执行 |
| C-12 | Bungee/Velocity/PROXY 边界 | 只读确认 `spigot.yml bungeecord=false`、paper `proxy-protocol=false`、velocity secret 空；不启用它们。若另有开启需求，先在隔离环境单独测试并记录 `Connection.address` 直接字段风险 | 文档清楚写明：LSF 直连部署要求这些代理转发关闭；启用它们的兼容性未验收、不作真实 IP 保证。不能因 getter 有 override 就宣称 proxy 场景全部安全 | 未执行 |
| C-13 | IPv6 地址语义/IP Ban（已知缺陷） | 若 dual-stack 可用（`bind_address` 或 `server-ip` 设为 IPv6/双栈，需用户确认），从 `::1` 或公网 IPv6 登录；记录 `getRemoteAddress()` 与 IP Ban | getRemoteAddress 或许能显示 IPv6 peer，但 Youer `IpBanList.getIpFromAddress` 的既有解析缺陷会把键变成 `[2001` 之类 → **IPv6 IP Ban 标 FAIL/不支持**，且不将 IPv6 列入“已通过”的支持声明（除非另有修复任务） | 未执行 |
| C-14 | /1 raw 未解决边界 | projection=true 下临时 client `packet_aware=false` 经 `lsf-quic/1` 登录；看日志/插件 | 应仍为 loopback 语义（无 context/peer 捕获）；记录为**已知未支持**，不要宣称所有 ALPN 都修复；结束恢复 client `packet_aware=true` | 未执行 |
| C-15 | 关闭投影回归 | 恢复 `project_remote_address=false` 重启；用 /3 重复登录 + A-01 基本检查 | 不再出现 “Phase 5D: projected …”；地址回到原 loopback 语义；5E-A 基本连接正常；默认仍 false | 未执行 |

### 6.4 默认值决策与安全边界（写进最终报告）

- `getInitialRemoteAddress()` 是 **server-observed initial UDP endpoint**，不是终端用户身份；NAT/CGNAT/VPN/QUIC 代理后看到的是出口/代理地址；不是账号认证；不要把 UDP 源端口当身份。
- 在 Kwik connection migration 未启用时才有“初始 peer”语义；若 JVM 属性 `tech.kwik.server.connection-migration.enabled=true`，实现 fail closed、不产生可投影 context；不能在启用 migration 时继续宣称当前路径地址。
- 不信任客户端自报 IP/hostname/CustomPayload/X-Forwarded-For；raw API 与 `channel.remoteAddress()` 仍是内部 loopback；`haProxyAddress` 不写。
- 默认值：只有 C-01..C-08 全部通过（包括 online-mode、throttle、IPv4 Ban、第三方插件、非 loopback 源），并明确 IPv6 Ban、raw API、/1 的限制后，才可**另行提议**改默认；本计划默认保持 `false`，不修改。

## 7. 5E-D — 真实公网网络

**状态依赖**：本轮只读快照只能看到本机 loopback/LAN 环境，没有公网端口转发、VPS、IPv6 或弱网工具的现成证据。**5E-D 目前为 BLOCKED，需用户提供/批准公网基础设施**；loopback fault proxy、4F 自动测试、dev 环境均不能替代公网验收。

### 7.1 公网阶段门槛与暴露前清单

1. 5E-A（含目标 Modpack）与 5E-B 核心项通过；5E-C 结论已记录。
2. **绝不使用 25565**：不能做“25565→25570 转发”、不能 DMZ 到测试服、不能改正式服防火墙/绑定的 25565。只允许独立的公网主机/VPS，或在路由器上**仅**转发 TCP+UDP **25570** 到隔离测试机；若同一公网 IP 的 25565 已有服务，先用独立公网 IP 或独立主机，避免任何误触。
3. 暴露前修改隔离服：`server.properties` `server-ip=`（空）或 `0.0.0.0`；`config/lsf_quic-common.toml` `server.bind_address="0.0.0.0"`；**`enable-rcon=false`、不开放 25576**；只放行入站 TCP+UDP 25570（最小来源范围/仅测试窗口），其余端口拒绝。管理员通过受控远程桌面/SSH 或本地 console，不在公网跑 RCON。
4. 公网地址的 pin：Minecraft 里输入的 host:port 必须与 `trusted_server_pins` 的键一致，例如 `mc.example.net:25570=023A1908…1116C1`（如证书更换，用新证书指纹并重新记录；不能关闭 pin 校验，不能信任未知证书）。若沿用现有自签证书，指纹仍为 `023A…1116C1`；不要将私钥放公网可下载目录。
5. 记录：两端公网/出口 IP（或“共享 NAT/移动运营商”）、ISP/网络类型、server 所在地区/云厂商、客户端所在的物理位置（如可分享）、路径 RTT/丢包/抖动、测试时长、客户端/服务端版本、JAR SHA、配置（脱敏）。**某一运营商/地点的结果不能泛化成“所有网络”。**
6. 若需要 `online-mode=true`/`prevent-proxy=true` 或真实账号隐私，仍按 §10 的用户确认执行；公网记录不得泄露账号 token/私钥。
7. 5E-D 期间 `project_remote_address` 保持 `false`（除非用户另行明确把 5E-C 开关用于单独一项试验并记录；默认不混做）。

### 7.2 5E-D 测试矩阵（全部初始为“未执行”或“BLOCKED”）

| ID | 场景 | 如何制造 / 前提（需用户资源） | 观察与通过标准（记录实际） | 状态 |
|---|---|---|---|---|
| D-01 | 正常宽带基线 | 客户端家庭宽带 → 公网 VPS（或仅转发 25570 的主机）；先 TCP 基线，再 QUIC；固定世界/位置/操作 | 记录路径 RTT、抖动、丢包、吞吐感知、登录/游玩是否正常；留存双方日志、ping/tracert、截图；**不预设 QUIC 更快**，按实测报告 | BLOCKED（待公网） |
| D-02 | 高 RTT | 跨地区/跨洲 VPS 或经批准的 `tc netem delay`（只作用于测试主机/端口）；记录设定与实际 RTT | 观察登录耗时、移动/交互响应、队列/重传；记录是否超时/断线；给出数值，不写模糊“正常” | BLOCKED |
| D-03 | RTT 抖动 | `tc netem delay <base> <jitter>` 或真实移动网络；记录参数 | 观察调度/交互稳定性、重传、掉线；记录时长与日志；报告方差/极值 | BLOCKED |
| D-04 | 轻度丢包 | `tc netem loss` 低比例（如 1–2%，以实际记录为准）或公共弱网；保持 TCP/UDP 对照 | 观察恢复/重传、是否保持可用、日志错误；记录实际 loss 设置和持续时长 | BLOCKED |
| D-05 | 持续丢包 | 较高 loss（如 10%+，实际记录）持续 ≥1 个 idle 周期 | 验证超时/关闭路径、无挂死/无泄漏、恢复后新连接正常；记录断线耗时与结果，不伪装成功 | BLOCKED |
| D-06 | UDP 阻断（公网） | 在测试服务器防火墙仅丢弃 UDP 25570、保留 TCP 25570；或客户端所在网络阻断 UDP；**不动 25565** | 客户端在超时后回退 TCP 并进服（若 fallback 允许）；记录日志/耗时；恢复 UDP 后再验证 QUIC 可用 | BLOCKED |
| D-07 | NAT / CGNAT | 客户端用手机热点/家用 NAT/CGNAT 出口；服务端必须有可达的公网入口（独立主机/转发）。记录 NAT 类型 | 客户端可主动出站时记录是否能 QUIC；若服务端在 CGNAT 后无法入站，明确记为不可达/限制并给建议，不伪装通过；记录源地址是出口而不是终端内网 IP | BLOCKED |
| D-08 | IPv4 | 公网 IPv4 直连 25570 TCP/UDP | 登录/基本游玩/日志地址；记录端口和可达性 | BLOCKED |
| D-09 | IPv6 / 双栈 | VPS/ISP 提供 IPv6；客户端/服务端 IPv6 可用；将 Minecraft 输入 `[v6地址]:25570`，client pin 使用 `[v6地址]:25570=<hex>`；必要时临时改 `bind_address` | 记录 IPv6 是否可达、登录与地址语义；**已知 IpBanList IPv6 解析缺陷仍存在 → IPv6 IP Ban 不得写通过**；若任一端无 IPv6，标 BLOCKED 并注明 | BLOCKED |
| D-10 | 网络切换 | 会话中 Wi-Fi↔有线或热点↔Wi-Fi 切换；记录切换时间与路径变化 | 观察连接是否断开/超时、客户端是否关闭旧 session，再重连是否重新 Login；当前实现不宣称 connection migration/无缝切网，按实际记录 | BLOCKED |
| D-11 | MTU / 分片边界 | 公网路径（或经批准测试路径）记录 path MTU；观察大区块/大包传输、片段/重传、超时 | 记录大包行为与是否异常断开/卡顿；报告测量值和条件；不能以一次测试宣称所有 MTU 可用 | BLOCKED |

### 7.3 5E-D 记录规范

- 每个 D 场景：日期时间、网络拓扑图/描述、两端版本/公网 IP/ASN/ISP、客户端是否 NAT/CGNAT/VPN、RTT min/avg/max、抖动、丢包率、带宽（如测得）、设定命令与实际参数（如 `tc qdisc show` 输出）、测试时长、操作脚本/路径、客户端/服务端日志、截图、结果。
- 不给非实测网络作承诺；不将 D-01 的一次结果泛化到全部宽带/移动网络；不将“可登录”写成“性能收益”。
- 若 5E-D 无法在本轮执行：报告明确写 `BLOCKED`，保留 5E-A/B/C 证据；不能声称“已通过公网”。

## 8. 证据采集、目录与验收清单

### 8.1 每个 run 的最小证据集

建议目录（最终提交的以脱敏后的为准）：

~~~text
docs/evidence/phase5e/<run-id>/
  run-meta.md
  ports-before.txt / ports-after.txt
  server/latest.log / server/debug.log / server/rcon-status.txt / server/rcon-connections.txt / server/rcon-diagnostics.txt
  client/latest.log / client/debug.log
  screenshot-*.png
  config/server-lsf_quic-common.redacted.toml / config/client-lsf_quic-common.redacted.toml / config/server.properties.redacted
  notes.md（操作时间线、命令、观察、FAIL 复现）
~~~

`run-meta.md` 至少包含：run-id、日期时间（含时区）、执行人、任务/矩阵 ID（如 B-06）、`git rev-parse HEAD`、JAR 路径/大小/SHA-256、server/client Java 版本、Youer/JAR 版本、实例路径、关键配置 diff（脱敏）、用例步骤、观察结果、状态、证据文件列表与哈希。可用模板：

~~~text
# <run-id> / <matrix-id>
date: 2026-..-..T..:..:..+08:00
result: 未执行|PASS|FAIL|PARTIAL|BLOCKED|NOT-TESTED
commit: a03606bd...
jar: build/libs/lsf_quic-0.1.0-alpha.1.jar  <size>  <sha256>
server: Youer 1.21.1-b85b26e0 / MC 1.21.1 / NeoForge 21.1.264 / Java 21.0.11
client-instance: ...
config-delta: ...
steps:
  1. ...
observed:
  user-visible: ...
  client-log: ...
  server-log: ...
  rcon: ...
follow-up: ...
~~~

**取证注意**：
- `logs/latest.log` 在下一次启动会轮转/覆盖，`debug.log` 也会滚动；每例结束**立即**复制到证据目录。要保留完整 debug 的话一并复制，不要截断失败行。
- 截图放 `screenshot-<用例>-<序号>.png`；包含 F3 坐标或错误信息时保留原始画面，不要只留裁剪文字。
- 配置快照必须脱敏（`rcon.password`、tokens、`server-key.pem`、账号信息一律去掉）；未经脱敏的原始备份只留 `.research/p5e-runs/$Run/backup`（ignored，受限）。若有任何秘密误入 `docs/`，停止并报告，清理后再提交。
- 每个结论必须能回溯到 `matrix ID → evidence path → 日志时间戳`。FAIL/PARTIAL/BLOCKED 也必须保留并写清；不能只提交成功截图。
- 最终交付（执行后）：`docs/testing/phase5e-real-world.md`（总览、结果、限制）、`phase5e-fallback.md`、`phase5e-address-projection.md`、`phase5e-public-network.md`、`docs/evidence/phase5e/`。本计划文件保持为计划；**当前没有这些实测结论文件**。

### 8.2 新路线 §1.6 验收清单（本计划阶段全部未勾选）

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

**本计划任务没有勾选上述任何一项；没有任何 PASS 状态。** 执行后由实测逐项更新，并在每个 PASS 后附本轮证据路径；`docs/testing/phase5e-real-world-plan.md` 中的矩阵 ID（A-xx/B-xx/C-xx/D-xx）作为细项可追溯编号。

### 8.3 不可用的替代证据

- 旧 `docs/evidence/*`、旧 `docs/testing-phase*.md` 的实机记录不是本轮 5E 结果。
- JUnit 320 tests、loopback fault proxy、dev 客户端、旧 PCL 日志、只读配置检查都只能做背景/冒烟，不能代替 PCL + 目标 Modpack + 隔离 Youer 的 5E 验收。
- 只看到握手日志不等同于五流、交互、退出清理、投影 API、fallback 安全策略通过。

---

## 9. 回滚与恢复

### 9.1 原则

- 任何改动前已有 `$Backup` + manifest；所有回滚使用备份而不是凭记忆重写配置。
- 回滚不以“重启试试/改大 throttle/放开 pin”代替；失败要记录根因，不在 5E 中擅改默认。
- 不删失败证据；恢复环境完成后把恢复动作、时间、校验 SHA 写入 `run-meta.md`。
- 任何一步若误触 25565（例如端口 owner 变化/出现新连接），立即停止后续步骤并向用户报告，**不尝试重启/修复 25565**。

### 9.2 完整回滚（5E 结束、取消或阶段退出时）

1. **停止隔离测试服**：RCON `stop`（或 console `stop`），等待 `Stopping the server` / 全部 chunk saved / 进程退出 / `25570、25576` 释放。若超时：只对 `$RunDir\server.pid` 中本 run 的 PID，用 `Get-Process -Id` 确认 executable、排除 `$RedLineOwners` 后，才可用 `Stop-Process -Id <pid>`；禁止 `Stop-Process -Name java` 或杀旧 PID。
2. **恢复服务端**：把 `$Backup\server\` 的 `lsf_quic-common.toml`、`config\lsf_quic\`（含证书/key/spool 原状）、`server.properties`、`bukkit.yml`、`spigot.yml`、`paper-config\`、`youer-config\`、`ops.json`、`whitelist.json`、`banned-ips.json`、`banned-players.json`、`usercache.json`、`usernamecache.json`、`world\`、`mods\lsf_quic-0.1.0-alpha.1.jar` 复制回原路径（使用 `-LiteralPath`，先确认目标根是 `.research\youer-test`）。核对 manifest 的 SHA。删除测试期间产生的 `config\lsf_quic\spool\…`、测试插件 jar/日志（只删本 run 产生并已记录路径的文件）。
3. **恢复客户端**：`…\1.21.1-NeoForge_21.1.264` 的 `config\lsf_quic-common.toml`、`mods\lsf_quic-0.1.0-alpha.1.jar`、`servers.dat`、`options.txt` 从 `$Backup\client\` 复制回；核对 SHA。若使用了目标 Modpack 隔离副本，按其备份恢复/删除副本，**不要恢复或覆盖用户原 `SweetPotatoClient`**。
4. **恢复配置开关与网络**：`server.bind_address="127.0.0.1"`、`server-ip=127.0.0.1`、`online-mode=false`、`prevent-proxy-connections=false`、`log-ips=true`、`enable-rcon=false`、`rcon.port=25575`、`rcon.password=`空、`project_remote_address=false`（或原文件）、`client` 各开关回原值。删除临时防火墙规则（TCP/UDP 25570 的 LAN/公网放行、UDP 阻断规则）、端口转发/DMZ、`25572` relay；停掉 relay 进程；恢复 `white-list`/`ops`/`banned` 原状。
5. **校验**：`Get-FileHash` 对照 manifest；`Get-NetTCPConnection`/`Get-NetUDPEndpoint` 确认 25570/25576/25572 不再有本 run 监听，25565 的 owner 仍等于 `$RedLineOwners`；记录 `ports-after-rollback.txt` 与回滚日志。
6. **保留证据**：`docs/evidence/phase5e/$Run` 与 `.research/p5e-runs/$Run` 保留（含失败）；不要用回滚覆盖证据。

### 9.3 各阶段局部回滚

- **5E-A/B 的每个配置变体**：只恢复本用例修改的 `trusted_server_pins`/`fallback_tcp`/`multi_stream`/`packet_aware` 或 `server.enabled`；重启对应进程；确认回到 `project_remote_address=false` 的基线再跑下一项。
- **5E-C**：测试结束、判失败、或任何登录/ban 异常 → 立即把 `project_remote_address` 改回 `false`（或恢复 `.research/youer-test/config/lsf_quic-common.toml` 备份）并重启，确认不再出现 `Phase 5D: projected`。**不要把 `true` 留在环境里。**
- **5E-D**：撤销公网转发/防火墙/`bind_address=0.0.0.0`/`server-ip` 改写，恢复 `127.0.0.1` 绑定；关闭 `enable-rcon` 保持关闭；验证 25565 无影响。
- **代码/候选 JAR 失败**：恢复 `$Backup` 中旧 JAR（F356…CC4C）并校验；如需新修复，另开分支/任务，不把调试 JAR 留在环境或提交中；保留失败日志供复现。
- **中断/取消**：无论因何中断，先执行 §9.2 停服 + 恢复配置；如果 `.research/youer-test` 仍处于试验开关状态，恢复 `project_remote_address=false` 和原始备份。

---

## 10. 需用户确认 / 人工参与事项（执行前集中确认）

> 本计划阶段**没有**执行以下任何动作。除明确“可后置”的项外，未确认的对应阶段不开始；不能把“未确认”当作默认同意。建议用户逐项回复 U-01…U-14。

| ID | 需用户确认 / 人工提供 | 影响的阶段 | 级别 |
|---|---|---|---|
| **U-01** | 批准进入执行阶段：允许启动/停止**隔离** Youer（25570）、启动 PCL（由用户或现场人工点击/登录）、改写 `.research/youer-test` 的隔离配置与测试世界并最终回滚；确认不会用这些步骤动正式服 | 全部 | **阻塞全部** |
| **U-02** | 批准测试端口：25570 TCP+UDP、临时 RCON 25576 + 当次一次性密码；不触碰 25565/25575；如采用 loopback fallback relay，批准新增 25572 TCP+UDP（仅 127.0.0.1） | P0、5E-A/B | **阻塞**（若要 B-02/B-03/B-10 的 relay 方案） |
| **U-03** | 指定**目标实际 Modpack**（1.21.1 + NeoForge 21.1.264）并批准其**隔离副本**路径、服务端所需 Mod/版本清单、测试存档；不要把现有 `SweetPotatoClient` 主实例直接改掉；当前空 `1.21.1-NeoForge_21.1.264` 只能做 smoke，不能完成 A-17 | 5E-A / 全部最终验收 | **阻塞最终 5E-A** |
| **U-04** | 冻结待测 commit；批准对该 commit 做 clean build、记录新 JAR size/SHA/测试数，并安装到隔离 server/client（同一 SHA）；若与快照 9,845,491 / 07F6…6C25 不同须先核对 | P0、全部 | **阻塞** |
| **U-05** | 批准在隔离服临时切 `online-mode=true`，并由用户用 PCL 已登录正版账号登录（人工步骤；不记录 token）；用于 A-02/C-07；无真实账号/网络则相关项 BLOCKED | 5E-A2、5E-C | **阻塞该项** |
| **U-06** | 明确批准 5E-C 在 `.research/youer-test/config/lsf_quic-common.toml` 的 `[server]` **仅测试服**显式设 `project_remote_address=true`，并确认测后恢复 `false`、仓库默认不改 | 5E-C | **阻塞 5E-C** |
| **U-07** | 批准非 loopback 验证所需临时网络改动：`server-ip`/`server.bind_address` 放开到 LAN、Windows 防火墙仅私有网段放行 25570 TCP+UDP（或提供第二台 LAN 主机）；否则 C 的 IP 结论只能 `PARTIAL` | 5E-C（C-01/C-05/C-06 等） | 建议必需 |
| **U-08** | 批准临时测试插件（`.research/youer-test/plugins`，记录源/jar SHA，测后移除）用于 address API/事件记录；**提供或批准一个真实第三方 IP 检查/审计插件**（来源、版本、SHA-256）；批准伪造 hostname/Bungee/custom payload 测试工具及 `hasJoinedServer` 第三参观测的最小 instrumentation | 5E-C（C-03/C-07/C-08/C-11） | **阻塞相应项** |
| **U-09** | 批准 `online-mode=true` 时临时实验 `prevent-proxy-connections=true`（可能被外部 session 服务拒绝；无论成败按实测记录，结束恢复 `false`）；如不允许则 C-07 的该项为 BLOCKED | 5E-C | 条件性 |
| **U-10** | 为“真实 UDP 出站阻断”和 5E-D 提供资源/批准：公网 VPS 或只转发 25570 TCP+UDP 的路由器端口映射（**永不转发 25565/DMZ**）、防火墙 UDP 阻断规则、IPv6/双栈、第二客户端网络（手机热点等）、高 RTT/抖动/丢包工具（如测试主机 `tc netem`）；允许必要时管理员权限。仅 loopback relay = 模拟，不可当 5E-D | 5E-B 的严格版、5E-D | 5E-D **阻塞** |
| **U-11** | 对 B/C 的“failure kind / fallback reason / hasJoinedServer 第三参”证据缺口作决定：接受**日志文本 + 源码映射**并在报告标 `PARTIAL`；或批准先另开小任务增加日志/导出（不改默认安全策略）；不允许用推断冒充实测枚举 | 5E-B、5E-C | 需决策 |
| **U-12** | 确认证据隐私：`docs/evidence/phase5e` 将包含真实来源 IP、用户名、路径、日志原文；是否允许提交？哪些需脱敏/只留本地？确认不提交 `server-key.pem`、`rcon.password`、账号 token、`launcher_profiles.json` | 全部 | **提交前必需** |
| **U-13** | 确认接受本轮公开的已知边界（不以未修项宣称通过）：`/1 raw` 不捕获/不投影；raw API（getRawAddress/getRealAddress）仍 loopback；IPv6 IP Ban 既有解析缺陷未支持；Bungee/Velocity/PROXY 转发不保证真实 IP（直连须关闭）；`project_remote_address` 默认继续 `false` 直到全部通过后再另行决定；`/lsfquic players` 无真实玩家映射 | 全部 | 需确认 |
| **U-14** | 执行窗口与人工操作：PCL 会话、游戏操作、切换网络/防火墙、重启等需要用户或现场人员按步骤操作；确认 5E-D 是否本轮执行或标 `BLOCKED` 后另排期 | 全部 | 需协调 |

**一句话回复模板（供用户）**：`U-01 批准；U-02 端口 25570/25576（+25572 同意/不同意）；U-03 目标 Modpack 路径=…；U-04 commit=…；U-05 可用正版账号；U-06 C 可 opt-in；U-07 LAN 可/不可；U-08 插件=…/同意临时插件；U-09 prevent-proxy 可/不可；U-10 5E-D 资源=…；U-11 接受日志映射/增加导出；U-12 证据可提交（脱敏规则=…）；U-13 已知边界接受；U-14 时间窗=…。`

---

## 11. 建议执行顺序与阶段门（Gate）

| Gate | 触发 | 必须满足才能继续 | 不满足时 |
|---|---|---|---|
| G0 | 用户回复 §10 | U-01/U-02/U-04 等明确批准；目标/资源缺口有处理方案 | 停在计划；不做启动/写操作 |
| G1 | P0 预检 | 25565 owner 基线记录且未变；25570/25576 free；备份 manifest 完成；clean build 的 JAR SHA 已确认；server/client 同 SHA 安装；`project_remote_address=false` | 中止，报告，不触碰 25565 |
| G2 | 5E-A 空环境 | A0..A4 基本项有 PASS 证据；无 Mixin/启动异常；25565 未变 | 保存 FAIL 日志，修复另开任务，不开始 B/C |
| G3 | 5E-A 目标 Modpack | A-17 完成并有 mod 列表/日志/截图 | 5E-A 不宣告完成；不开始 C 默认评估 |
| G4 | 5E-B | B-01..B-10 全部有真实结果；安全项无 TCP fallback；用户可见/kind/reason/服务端日志均归档（或明确 `PARTIAL`） | 记录 FAIL；不开始 C |
| G5 | 5E-C | C-01..C-08 等有 PASS（含非 loopback 源、online-mode、IPv4 Ban、第三方插件、throttle）；C-13/C-14 已知限制写明 | 保持 projection=false；只修缺陷，另立任务 |
| G6 | 5E-D | D-01..D-11 至少关键项有真实公网证据；所有未测/失败均标出 | 标 BLOCKED/PARTIAL；不得用 loopback 结果代替 |
| G7 | 交付与决策 | 四份 `phase5e-*.md` + `docs/evidence/phase5e/` 完整；§1.6 清单逐项有结论；独立复核；再决定默认值 | 不发布通过声明；默认仍 false |

**首个可执行动作（用户确认后）**：做 §3.1 只读基线与 §3.3 备份；之后按 §3.2 做干净构建确认；再启动 §3.6 的隔离 Youer。**在用户确认前，不改任何环境。**

---

## 12. 当前明确的未完成事项（不得包装为通过）

- 5E-A..D 全部**未执行**；本文无任何实测通过结论。
- 目标 Modpack 未指定/未隔离；当前空 NeoForge instance 不能完成 §1.2 的“实际 Modpack 完整游玩”门槛。
- 无第三方 IP 检查/审计插件；第三方插件验收 BLOCKED，除非用户提供。
- 无公网基础设施/弱网环境证据；5E-D BLOCKED。
- 无 `hasJoinedServer` 第三参/严格 UDP 出站阻断的当前实机取证手段；需按 U-08/U-10/U-11 批准工具或明确标 PARTIAL/BLOCKED。
- `/1 raw`、raw address API、IPv6 IP Ban、Bungee/Velocity/PROXY 转发等 5D 已记录边界**仍然存在**，不得在 5E 中顺带宣称已修。
- 源码的 `server.project_remote_address` 默认仍为 `false`；本任务不改默认，也没有改任何源码/配置/环境。

---

## 附录 A — 只读复核锚点（本轮已观察）

- 仓库与分支：`git rev-parse main` = `a03606bd5b0d5422af2d7a12b13802690e83c0dd`；`git -C .worktrees/p5e-plan rev-parse --abbrev-ref HEAD` = `feature/p5e-plan`。
- 候选残留 JAR：`build/libs/lsf_quic-0.1.0-alpha.1.jar` 9,845,491 bytes，SHA-256 `07F6BAABD2A0B63BBDF408CF1464B3647A291831276B5DD10657C64BE03C6C25`；本任务未重跑构建。
- 已安装 server/client JAR：9,675,640 bytes，SHA-256 `F356CA69D07FB74FB465B285CC3FE4B320E5E4FC37130B803A638E87D4ACCC4C`。
- Youer JAR：124,369,052 bytes，`C91552AA68FB998979A17B6DF2AED3817BD29280266B16630DBD31BCCE351767`；日志版本 Youer 1.21.1-b85b26e0 + NeoForge 21.1.264 + MC 1.21.1。
- 证书 DER SHA-256：`023A19080955F507E1B993B2E8BBAF8E3283C224B2126D32D4DAF929FC1116C1`；client pin 与旧 server 日志一致。
- 端口快照（2026-12-22 22:29 HKT）：25565 TCP+UDP 与 25575 TCP → PID 37964（java）；25570 TCP/UDP、25576 TCP、25572 TCP/UDP 未监听。旧 PID 文件/旧文档 PID 不可作为杀进程依据。
- 旧日志锚点：server `logs/latest.log` 07:16:47 `LSF QUIC listening on udp:///127.0.0.1:25570 (alpn=lsf-quic/1, packet_aware=true, multi_stream=true)`、`Phase 2D multi-stream enabled: … effective max_bidirectional_streams=8, connection_buffer_bytes=8388608`；client `logs/latest.log` 01:58:28 `multi-stream preflight ready … via ALPN lsf-quic/3` / `connected`、01:58:54 `ended (closed)`（均为旧 JAR，非本轮）。
- 配置缺失字段：`.research/youer-test/config/lsf_quic-common.toml` 当前无 `project_remote_address`；NeoForge 旧日志会 `Correcting` 改写，启动前必须备份；`run/config/lsf_quic-common.toml` 的 `project_remote_address=false` 仅是旧 dev smoke 配置，不是本试验服。
- 相关环境限制：`bukkit.yml connection-throttle: 4000`；`spigot.yml bungeecord: false`；`paper-config paper-global.yml proxy-protocol: false`、`velocity.secret: ''`；无第三方插件（仅 `bStats` 等）；`online-mode=false`、`prevent-proxy-connections=false`、`log-ips=true`。

（本文件为 Phase 5E 操作计划；待用户确认后才进入执行。任何状态更新必须以真实证据为准。）
