# Phase 4F — 兼容性矩阵（可自动验证部分）与 loopback UDP 故障注入

- 日期：2026-12-21（初审）；2026-12-22 复审跟进 task-34（Asia/Hong_Kong）
- 工作树/分支：`.worktrees/p4f-compat` / `feature/p4f-compat-team`（初始 commit 9984683 基于 `main f1c8f99`；task-34 修正前 fast-forward 到 main `4cd1845`，未修改 `README.md` / `docs/testing-phase4.md`）
- 初始轮：基线 203 tests / 37 suites；4F 新增 **19 tests / 3 suites** → **40 suites / 222 tests**，0 failures / 0 errors / 0 skipped。
- task-34 复审跟进后（基于 main 4cd1845，树内已有 4D/4E/5A 测试）：**50 suites / 276 tests / 0 failures / 0 errors / 0 skipped**（全量 `gradlew test --offline`；见 §6、§9）。
- 环境：Windows 11、JDK 21.0.11、Gradle wrapper 9.8.1、Kwik 0.12.5、agent15 4.0；只用 127.0.0.1 loopback UDP；**没有启动 Minecraft 客户端/服务端，没有碰 25565**
- 只修改测试代码与本文件（另有证据 log 与 4D 测试的复审跟进）；**没有修改生产代码**

> **范围声明（先看）**：本轮的“真实 UDP 故障”是指**真实内核 UDP socket 上的 Kwik QUIC 数据报**经过一个**用户态 loopback 代理**时被加延迟、丢包、阻断与恢复。代理在 127.0.0.1 上转发 UDP，不是 Linux `tc netem`，也不是公网、NAT、MTU、无线网络或网络切换环境。下文所有结论只限于这一层；不能把本轮结果外推为 4F 的真实网络验收。**Phase 4F 仍未完成**，未验证项见 §5。

## 1. 新增/可复用文件

| 文件 | 用途 |
| --- | --- |
| `src/test/java/top/lsfstudio/quic/fault/UdpFaultProxy.java` | 可复用的 loopback UDP 故障注入代理（测试代码，不进入 JAR） |
| `src/test/java/top/lsfstudio/quic/fault/UdpFaultProxyTest.java` | 6 个代理自身行为的纯 UDP socket 自测 |
| `src/test/java/top/lsfstudio/quic/fault/UdpFaultInjectionTransportTest.java` | 7 个真实 Kwik QUIC 经过故障代理的测试（握手、帧回声、阻断/恢复、pin） |
| `src/test/java/top/lsfstudio/quic/compat/CompatibilityMatrixTest.java` | 6 个 ALPN 能力/旧新客户端矩阵与各层 pin 错误测试 |
| `docs/evidence/phase4f-compat-test.log` | 本轮测试计数、新增测试名与诊断输出的摘录（来自 `build/test-results/test/TEST-*.xml`） |

### 复现

```powershell
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
cd .worktrees\p4f-compat
# 只跑本轮新增测试（约 35 s 测试时间 + Gradle 启动时间）
.\gradlew.bat cleanTest test --tests "top.lsfstudio.quic.fault.*" --tests "top.lsfstudio.quic.compat.CompatibilityMatrixTest" --console=plain
# 全量
.\gradlew.bat test --console=plain
```

环境备注：在全新 worktree 里首次 `gradlew test` 时，ModDevGradle 的 `createMinecraftArtifacts` 尝试访问 `maven.neoforged.net` 超时失败（与代码无关）；把主工作树已被 gitignore 的 `.research/local-maven` 镜像复制到本 worktree 的 `.research/local-maven` 后，全量测试正常。该目录不进入提交。

## 2. UDP 故障注入器 `UdpFaultProxy`

测试代码：`top.lsfstudio.quic.fault.UdpFaultProxy`（仅测试 source set；无生产依赖改动）。

- 结构：两个绑定在 `127.0.0.1:0` 的 `DatagramSocket`（client-facing / server-facing）加两个 daemon 接收线程；有延迟时用单线程 `ScheduledExecutorService` 延迟发送。客户端把地址指向 `proxy.port()`，代理把 client→server 数据报发给指定 server 的 loopback UDP 端口，把 server 回包发给**最近一次**收到数据的客户端源地址（一个代理实例对应一个客户端 endpoint；并发客户端请各用一个代理）。
- `close()` 幂等：关闭两个 socket、关闭延迟调度器并 join 接收线程。
- 所有故障设置都可在流量进行中修改；已被准入并排入延迟队列的数据报**不会**因之后 `block()` 而被撤回。

| API | 行为 |
| --- | --- |
| `setDelayMillis(ms)` | 两个方向各自增加相同的单程延迟 |
| `setJitterMillis(ms)` | 每个已准入数据报再加 `0..ms` 的随机延迟 |
| `setDropEveryNth(n)` | 每个方向**分别**计数，每第 n 个数据报丢弃；设置新值会重置两个计数序列；`n=0` 关闭 |
| `block()` / `recover()` | 完全阻断（丢弃两个方向所有新数据报）/ 恢复转发（UDP 完全阻断与恢复） |
| `setIntermittent(periodMs, blockedMs)` / `clearIntermittent()` | 从设置时刻起按周期时钟交替阻断：每个周期前 `blockedMs` 阻断、其余开放（UDP 间歇阻断） |
| `setBandwidthLimit(bytesPerSecond, burstBytes)` | 每个方向一个 token bucket；超过突发/速率的报文被**丢弃**（无排队 shaping；不是 tc 的整形） |
| `stats()` → `Stats` record | 记录双向 received/forwarded/dropped、delayed、blockedDrops、lossDrops、throttleDrops、bytesForwarded、sendFailures；`resetStats()` 重置计数 |
| `isBlockingNow()` / `isBlocking()` | 当前是否因显式/间歇阻断而丢包 |

**它不做什么**：不改包内容、不重复、不篡改、不分片/重组，不模拟队列排队延迟/整形、不改变 MTU、不模拟 NAT 映射/rebinding、多网卡或移动网络切换，也不代理 TCP。因此不能写成“已测真实公网/NAT/MTU/tc netem”。

**关于顺序**：没有延迟且没有抖动时，每个方向按代理收到数据报的顺序发出。代理没有显式的乱序功能；但 `jitter` 会给每个数据报加独立随机延迟，运行中调整 `delayMillis` 也可能让后发数据报超过仍在延迟队列里的先发数据报——这两种模式下**可能乱序**，测试不依赖该模式下的顺序。

## 3. 代理自测（`UdpFaultProxyTest`，6 tests，约 3.3 s）

测试只用普通 `DatagramSocket` 的 loopback echo 服务，验证代理自身行为：

| 测试 | 验证点 |
| --- | --- |
| `passThroughForwardsBothWaysAndCountsDatagrams` | 默认透传双向字节一致；双向计数/字节计数正确，无丢包 |
| `delayAndJitterApplyInBothDirectionsWithoutBreakingEcho` | 70 ms 单程 + 0..30 ms 抖动：回声正确，往返 ≥120 ms，`delayedDatagrams ≥ 2`（请求与回声都走了延迟） |
| `dropEveryNthIsDeterministicPerDirection` | `n=2`：4 个 client 报文 forward 2 / drop 2；server 收到的 2 个回包 forward 1 / drop 1；`lossDrops=3`，客户端恰收到 1 个回声，payload=第一个请求 |
| `blockDropsAllDatagramsUntilRecover` | 阻断后两个请求均超时，`blockedDrops=2`，server 收到数不增加；`recover()` 后同一路径恢复回声 |
| `intermittentBlockingAlternatesOnAClockAndRecoveryRestoresPassThrough` | `period=400 ms, blocked=240 ms` 下约 1.4 s 的持续尝试同时出现 blockedDrops 与 forwarded；`clearIntermittent()` 后不再产生阻断丢弃且回声正常 |
| `bandwidthLimitDropsExcessBurstThenAllowsTrafficAfterRefill` | 8000 B/s、burst 1600 B 下紧凑 6×1000 B 突发必有丢包（`throttleDrops ≥ 1`）且第一个仍通过；等待 350 ms token 回填后再发 1 个 1000 B 报文可到 server |

## 4. 真实 QUIC 经故障代理（`UdpFaultInjectionTransportTest`，7 tests，约 10 s）

全部使用真实 pin + 真实 Kwik 握手（无 insecure 选项）、127.0.0.1 loopback。默认 server 为 v1 raw + v2 packet-aware echo。`roundTrip` 发送真实 Frame v2（`MINECRAFT_PACKET/CONTROL`）并要求服务器 echo 序列号与 payload 一致。

| 测试 | 注入 | 结果/断言 |
| --- | --- | --- |
| `delayedUdpCompletesPacketV2NegotiationAndFrameEcho` | 40 ms 单程延迟（双向） | v2 握手 + 2048 B 帧回声成功；耗时下限放在 **≥100 ms**（仅作宽松 sanity，主证据是 `delayedDatagrams ≥ 6`）；无丢包。本轮打印：`elapsed=213 ms; delayedDatagrams=15` |
| `sparseDeterministicPacketLossIsRetransmittedByQuic` | 先无丢包 warm-up；再每方向每第 5 个数据报丢弃（20%）并发送 32768 B 帧 | 32 KB 帧回声完整一致（QUIC 重传，不截断/不重复）；等待统计到 **`lossDrops ≥ 3`**（本轮实测 22：`c2s=55/66 s2c=51/62`）；双向有转发、无发送失败。丢包从 warm-up 后开启，避免只看握手 13–17 个数据报里偶然丢 1 个的脆弱证据 |
| `blackholedHandshakeTimesOutAsFallbackAllowedAndRecoveryAllowsConnection` | 连接前 `block()`，分别尝试 `negotiateMultiStreamV2` 与 `negotiatePacketV2`（connectTimeout=500 ms） | 两次均抛 `QuicUnavailableException`：`kind=QUIC_TIMEOUT`、`Category.UNAVAILABLE`、`fallbackAllowed=true`、`isSecurityFailure=false`、各自等待 ≥350 ms；server 两个 handler 调用均为 0；`blockedDrops>0`；server 仍存活；`recover()` 后新 v2 连接回声成功（v2 handler=1） |
| `blackholedEstablishedSessionClosesOnIdleTimeoutAndNewConnectionWorksAfterRecovery` | 已建立 v2 会话（idle 2.5 s）并先完成一次回声后 `block()` | 阻断期间发起的一次回声 500 ms 内未完成（Future 读超时，`blockedDrops>0`，本轮 22 个）；会话在 15 s 等待窗口内变为 `isOpen()==false`；**client ConnectionListener 恰收到 1 次终止事件且 `closeReason` 为 `IdleTimeout` 或 `ConnectionLost`（本轮 `ConnectionLost`，3009 ms）；断言关闭耗时 ≥ idle 下限 2500 ms**；server 仍存活；`recover()` 后**新建** v2 连接回声成功（server v2 handler=2） |
| `shortBlackholeBelowIdleTimeoutResumesTheExistingConnectionAfterRecovery` | 已建立 v2 会话（idle 20 s）后 `block()` 约 500 ms 再 `recover()`，期间成功发送一帧等待回声 | 阻断中 `pending.isDone()==false` 且会话仍 open；恢复后在 12 s 内收到该在途帧的重传回声（`server.v2HandlerCalls==1`，未新建流/连接）；之后再发一帧仍成功 |
| `delayedFiveStreamPhase2DHandshakeAndBulkFrameStillWorkThroughTheProxy` | 25 ms 单程延迟 + real v3 `negotiateMultiStreamV2`（5 条 StreamInit） | 五条流全部完成 StreamInit（streamIds=5），server `LsfServerStreamGroup` 变 READY；BULK 4096 B 帧双向一致；`delayedDatagrams ≥ 20`，无丢包 |
| `wrongPinThroughFaultProxyIsAlwaysASecurityFailureAndNeverFallbackAllowed` | 15 ms 延迟 + 错误 pin 的 v2 握手，经代理 | `QuicSecurityException`，kind=`PIN_MISMATCH`，`fallbackAllowed==false`，`isSecurityFailure==true`，server v2 handler 未调用；随后正确 pin 可回声（handler=1） |

### 恢复语义（本轮实际证明的边界）

- **短时 UDP 完全阻断（500 ms，远小于 idle 20 s）**：现有 QUIC 连接不关闭；阻断期间已写入的在途帧由 QUIC 重传，恢复后自动到达；没有新建连接。这是 QUIC 传输连接恢复，不是 Minecraft 游戏会话恢复。
- **持续 UDP 完全阻断（超过协商 idle timeout 2.5 s）**：已建立会话最终关闭（`isOpen()==false`），server 不崩、其他/新连接仍可服务；`recover()` 后**新**连接成功。代码/测试没有“应用层自动重连”；“按设计重新连接”= 调用方重新发起连接（Minecraft 会话应按 4D 规则重新 Login）。本轮**没有**测试 Minecraft 层的自动/手动重连行为。
- **握手阶段 UDP 完全阻断**：按设计得到可回退的 `QUIC_TIMEOUT`（`fallbackAllowed=true`），不崩溃；`recover()` 后重试成功。

## 5. 兼容性矩阵（4F.1）：本轮自动验证到哪一层

能力由 ALPN 决定；本轮用真实 `QuicServerTransport` 注册集合模拟不同版本/开关组合：

| 模拟服务器能力 | 注册的 ALPN | 对应现有配置/版本 |
| --- | --- | --- |
| `LEGACY_V1` | 仅 `lsf-quic/1`（raw tunnel） | 旧 Phase 1 build；或当前 server `packet_aware=false`（默认） |
| `PACKET_V2` | `lsf-quic/1` + `lsf-quic/2` | server `packet_aware=true`、`multi_stream=false` |
| `MULTI_V3` | `lsf-quic/1` + `lsf-quic/2` + `lsf-quic/3` | server `packet_aware=true`、`multi_stream=true` |

客户端层：`QuicTransport.connect(ALPN=lsf-quic/1)` 对应 `client.packet_aware=false`；`negotiatePacketV2` 对应 `packet_aware=true, multi_stream=false` 的 /2 层；`negotiateMultiStreamV2` 对应 `multi_stream=true` 的 /3 层。真实 `QuicClientBridge` 的尝试顺序是 /3 → /2 → /1（全部不可用且 `fallback_tcp=true` 时才是 TCP）；矩阵逐层验证的正是这些 preflight 的失败类型与下一层是否可用。

| 客户端 | 服务端 | 路线预期 | 本轮自动证据（loopback/Kwik，不含 Minecraft） | 状态 |
| --- | --- | --- | --- | --- |
| 无 Mod | 无 Mod | 原版 TCP | 未运行 Minecraft/NeoForge；无可执行自动化 | ❌ 未自动验证 |
| 有 Mod | 无 Mod | TCP | 部分：UDP 不可用/未提供 ALPN 时抛 `QuicUnavailableException` 且 `fallbackAllowed=true`（本轮 v3/v2 失败 + 既有 closed-port 测试）；`QuicClientBridge` 真正 TCP 回退与游戏内登录未在本轮执行（见下） | ◐ 部分 |
| 无 Mod | 有 Mod | TCP | 未运行 Minecraft/NeoForge；QUIC listener 设计上附加、不改 TCP listener 只是静态结论 | ❌ 未自动验证 |
| 有 Mod | 有 Mod | QUIC | ✅ `CompatibilityMatrixTest`：v1 raw echo、v2 packet frame echo、v3 五流握手 + 实时流 echo 全部通过；故障代理亦通过 | ✅ 传输层 |
| 有 Mod | 有 Mod，但 UDP 不可用 | TCP fallback | 部分：`blackholedHandshake...` 证明 /3、/2 握手被阻断时是 `UNAVAILABLE + fallbackAllowed=true` 且超时约 500 ms；`CompatibilityMatrixTest` 证明对未提供 ALPN 的 server 同為 fallbackAllowed；`recover()` 后重试成功。**没有执行** `QuicClientBridge.redirectResolvedAddress` 里读配置后走 `tcpFallback` 的真实分支，也没有游戏内实测 | ◐ 策略/传输层 |
| 有 Mod | 有 Mod，但 Pin 错误 | 安全拒绝 | ✅ `CompatibilityMatrixTest.wrongPinIsRejectedAtEveryAlpnLayer...`：v1/v2/v3 三层均 `QuicSecurityException(PIN_MISMATCH)`，`fallbackAllowed=false`，`isSecurityFailure=true`，三层 server handler 均 0 调用，server 随后仍能服务正确 pin 客户端 | ✅ 传输层 |
| 新版本 Mod | 旧版本 Mod | 按能力协商 | ✅（能力=ALPN）：v3 客户端对 `LEGACY_V1`：/3、/2 各抛可回退的可用性失败（`QUIC_TIMEOUT` 或 `NO_QUIC_LISTENER` + TLS error 120，随运行变化），随后 /1 raw echo 成功；对 `PACKET_V2`：/3 不可用 → /2 成功 echo | ✅ 能力层 |
| 旧版本 Mod | 新版本 Mod | 按能力协商 | ✅（能力=ALPN）：只支持 /1 的客户端连接 `MULTI_V3` server（v1 计数=1，v2/v3=0）成功 raw echo；只支持 /2 的客户端连接 `MULTI_V3` server 成功 v2 echo | ✅ 能力层 |

### 矩阵细节与限定

- **版本不是数字协商**：协议里没有“Mod 版本号”握手；版本/能力兼容由 ALPN token（/1、/2、/3）门控。若双方共享同一 ALPN 但帧协议不兼容，`FrameDecoder` 会以 `UNSUPPORTED_VERSION` 拒绝（既有 `FrameCodecTest`/`FrameDecoderTest` 覆盖）；`StreamInit` 的 init/frame version 不支持时 `decode` 抛 `IllegalArgumentException`，server 直接 abort 该流（既有 `StreamInitTest`；`docs/protocol/stream-routing.md` 已注明不会发送结构化 REJECT）。不是“自动降级到旧帧协议”。
- **不匹配时的 failure kind 不精确**：Windows/agent15 上“服务端未提供该 ALPN”实测表现为 `QUIC_TIMEOUT` 或 `NO_QUIC_LISTENER`（TLS error 120 “Server closed connection”），同一用例在不同轮次可在两者间变化，从未得到可区分的 ALPN 文本。测试只断言 `Category.UNAVAILABLE`、`fallbackAllowed=true`、非安全失败，并接受 QUIC_TIMEOUT / NO_QUIC_LISTENER / ALPN_MISMATCH / NETWORK_UNAVAILABLE 这些宽可用性类别，不宣称已精准识别 ALPN mismatch。
- **“TCP fallback 仅对允许错误触发”验证到策略层**：代码里只有 `Category.UNAVAILABLE` 的 `fallbackAllowed()` 为 true（`QuicTransportException`），pin/TLS 安全异常为 `SECURITY` 且 `fallbackAllowed=false`；`QuicClientBridge` 的三处 preflight/raw 失败判断都只在 `fallbackAllowed()` 为 true 时继续/回退，session 建立后不再回退 TCP（`QuicClientBridge.java:172-183, 243-254, 486-508`）。本轮实测：握手超时/阻断 → true；各层 pin 错 → false；矩阵/故障代理中的失败均按此分类。
- **未自动验证的配置层**：`client.enabled`、`client.prefer_quic`、`client.packet_aware`、`client.multi_stream`、`client.fallback_tcp`、`trusted_server_pins` 缺失/非法等开关组合，以及 `QuicClientBridge` 的 `redirectResolvedAddress`/`tcpFallback` 真实分支没有被本轮 JUnit 执行：`QuicConfig` 依赖 NeoForge `ModConfigSpec`，不在 JUnit 测试 runtime classpath（实测 `NoClassDefFoundError: net/neoforged/neoforge/common/ModConfigSpec$Builder`）。这些需要 NeoForge dev client/server 实机 smoke 或未来引入可注入的纯策略层。不要在报告里把上面的 ALPN 测试等同于“所有开关组合已验证”。
- 既有实机证据（Phase 2C/2D 的 fallback/pin、online-mode 等）可作为历史参考，但**不是本轮重跑**的；本轮没有新增 Minecraft 实机日志/截图。

### 4F.1 “继续覆盖”项

Online-mode、Offline-mode、NeoForge Custom Payload、多 Mod 组合、Server Transfer、服务端重启、客户端网络切换：**本轮均未做自动化或实机验证**（无 Minecraft/NeoForge/Youer 进程启动）。历史文档里的相应验证记录不等同于本轮覆盖。

## 6. 测试结果与证据

- **全量（task-34 复审跟进后；基于 main 4cd1845，树内含 4D/4E/5A 测试）**：`.gradlew.bat test --offline --console=plain` → `BUILD SUCCESSFUL in 1m 48s`；汇总 `build/test-results/test/TEST-*.xml`：**50 suites / 276 tests / 0 failures / 0 errors / 0 skipped**（suite time 合计 80.3 s）。
- **初始 4F 轮（已归档）**：`gradlew test` → 40 suites / 222 tests / 0 failures（2m 19s）；新增 19 tests / 3 suites。
- **task-34 针对性运行**：`gradlew.bat test --offline --tests "top.lsfstudio.quic.fault.*" --tests "top.lsfstudio.quic.compat.CompatibilityMatrixTest" --tests "top.lsfstudio.quic.transport.UdpFaultInjectionIntegrationTest"` → 4 suites / 24 tests（4F 19 + 4D 5）/ 0 failures / 0 errors（套件时间约 32.5 s）。
- **4F 套件在本轮全量的耗时**：`CompatibilityMatrixTest` 6 tests（5.2 s）、`UdpFaultInjectionTransportTest` 7 tests（10.3 s）、`UdpFaultProxyTest` 6 tests（3.2 s）；4D `UdpFaultInjectionIntegrationTest` 5 tests（8.5 s）也通过。
- 复审跟进后的重复运行：两次额外 targeted 运行均 **4 suites / 24 tests / 0 failures / 0 errors**（各 29.0 s 套件时间）；逐项时间与诊断见 `docs/evidence/phase4f-compat-test.log`。
- 关键打印（本次全量运行摘录；完整列表见证据 log）：
  - `[4f-fault] delayed run: elapsed=213 ms; delayedDatagrams=15`
  - `[4f-fault] loss run: dropped=22 c2s=55/66 s2c=51/62`
  - `[4f-fault] established blackhole closed in 3009 ms; reason=ConnectionLost; blockedDrops=22`
  - `[p4d-udp] blackout closed client session in 2019 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`
  - `[p4d-udp] switched path: old blackholed session closed in 2018 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`
  - `[4f-fault] blackholed multi-stream/packet-v2 handshake: QuicUnavailableException kind=QUIC_TIMEOUT ... Connection timed out after 500 ms`
  - `[4f-matrix]` 的不匹配失败：本轮多为 `QUIC_TIMEOUT`，其中一次 `QUIC_TIMEOUT` / `NO_QUIC_LISTENER (TLS error 120)` 混合出现；均断言 `fallbackAllowed=true`、非安全。
- 观察：agent15 在 pin 模式会打印既有告警 `SECURITY WARNING: INSECURE configuration! Server hostname verification is disabled`（`QuicClientTransport` 只关闭 DNS/CN 匹配，指纹 pin 校验仍在）；这不是本轮引入，也不是“已禁用证书校验”。

## 7. 4F.2 故障场景覆盖表（对照路线）

| 4F.2 场景 | 本轮状态 | 说明/证据 |
| --- | --- | --- |
| 高延迟 | ◐ 仅小延迟 | 40 ms 单程（v2 握手+2048 B 帧，实测 elapsed 213 ms）与 25 ms 单程（v3 五流）通过；不是公网高延迟，未测百毫秒 RTT/长时间高延迟 |
| 抖动 | ◐ 仅代理层 | 代理自测 70 ms + 0..30 ms jitter 回声正常；**没有** QUIC 级抖动下行为/性能测试；jitter 可能导致乱序，未断言该模式下的顺序 |
| 丢包 | ◐ 确定性 20% | clear 路径 warm-up 后每方向每第 5 个数据报丢弃：32 KB v2 帧回声成功并观察到重传（本轮 dropped=22：c2s=55/66, s2c=51/62），断言 lossDrops≥3；非随机高丢包/无丢包率统计/无吞吐数据 |
| 带宽限制 | ◐ 仅代理层 | token bucket（8000 B/s、1600 B burst）自测：超额被丢、回填恢复；未做 QUIC 级限速/吞吐/尾延迟，也不是 shaping |
| UDP 完全阻断 | ✅（loopback 代理） | 握手阻断→`QUIC_TIMEOUT`+`fallbackAllowed`；已建立会话阻断（在途帧/心跳产生实际 drop）→1 次终止事件、closeReason=ConnectionLost/IdleTimeout、耗时≥idle 下限；恢复后新连接成功；server 不崩 |
| UDP 间歇阻断 | ◐ 仅代理层 | 400/240 ms 周期阻断自测同时有 blockedDrops 和 forwarded，清除后恢复；**没有**在 QUIC 会话中验证间歇阻断的完整行为 |
| TCP 正常但 UDP 不通 | ❌ 未测 | 需 Minecraft/NeoForge bridge 与真实 TCP listener；代理只处理 UDP |
| 网络切换 | ❌ 未测 | 无 NAT rebinding/多网卡/切换；代理只按最近客户端源地址回发，不等于网络切换 |
| NAT 环境 | ❌ 未测 | loopback 代理不模拟 NAT |
| 不同 MTU | ❌ 未测 | 代理不改 MTU/不分片、不生成大包，不声明覆盖 |
| 长时间弱网 | ❌ 未测 | 测试为秒级（4F 最长单测试约 3.2 s），不是 soak |

## 8. 残余风险 / 下一步

1. **仍有大块 4F 未完成**：真实公网/弱网、NAT、MTU、网络切换、长时间弱网、tc netem 级注入，以及 Phase 4F.1 的 Minecraft/NeoForge/Youer 实机矩阵（无 Mod 组合、online/offline、Custom Payload、多 Mod、Server Transfer、服务端重启、客户端切网）都没有本轮证据。要完成 4F 验收，需要在隔离环境做这些实机/网络测试。
2. **配置层选择与真实 TCP fallback 分支未被执行**：见 §5。本轮没有为测试而重构 `QuicClientBridge`（避免与并行 Pin 轮换分支冲突，也避免无法实机验证的纯策略抽离）；建议在 dev client 用可切换配置对 `client.enabled=false`、`prefer_quic=false`、无 pin（`fallback_tcp=true/false`）、`packet_aware`/`multi_stream` 组合与 `fallback_tcp=false` 的 UDP 阻断分别做 smoke，并补纯策略单测。
3. **代理/测试的边界**：代理是用户态、单客户端 endpoint、last-seen 地址；丢包按每方向固定 N 计数且在重新设置时重置；“带宽限制”是丢包 token bucket，不是整形；**jitter 或运行中调整 delay 可能导致数据报乱序**（无延迟/无抖动时每方向按收到顺序转发，代理没有显式乱序功能）；延迟测试依赖调度器与 Windows 时钟粒度（断言留了余量并用 @Timeout）。故障测试包含少量时间断言（≥100 ms、≥350 ms、500 ms 未完成、close 耗时 ≥ idle 下限）与真实线程调度，慢/负载高的 CI 可能需要调大超时；本轮未做跨平台（Linux/macOS）验证。
4. **既有的协议边界**：不同版本共享同一 ALPN 时不兼容帧/StreamInit 只会被拒绝/abort 该流（无结构化版本协商/降级）；能力不匹配的 failure kind 在 Windows 上不能精确区分 ALPN mismatch（仍为 QUIC_TIMEOUT/NO_QUIC_LISTENER 宽类）。本轮没有改动这些语义。
5. 新增测试会占用多个本机临时 UDP 端口并要求 127.0.0.1 loopback 可用；全量测试时间增加约 25 s（本机）。未触碰 25565，也未启动任何 Minecraft 进程。

## 9. 2026-12-22 task-34 复审跟进（4 个 Medium）

review 来源：task-33（Phase4F 9984683 / Phase4D 83e6bc4 只读复审）。分支 `feature/p4f-compat-team` 先把已合并 main 快进到 `4cd1845`，再追加一个固定提交（见 `git log` 最新提交）；只改测试与文档，不改生产代码。

1. **Medium-1（4D 黑洞测试可能假阳性）**：`UdpFaultInjectionIntegrationTest` 的 `completeBlackoutEndsOldSessionByIdleTimeoutAndRecoveryNeedsFreshConnection` 与 `switchingToANewUdpPathReconnectsWithNewConnectionAndOldPathSessionStaysDead` 原先 `blackhole()` 后不再发任何数据，只等 `isOpen()==false`；可能只是“本来就没流量的 idle timeout”。现改为：
   - 新增 `pulseUntilClosed(...)`：黑洞后每 100 ms 在旧流写 1 字节（ack-eliciting 心跳）直到会话关闭，断言心跳写尝试 > 0；
   - 断言 `droppedToServer() > 0` —— 黑洞真的吞掉了发出的数据报；
   - 断言 `closeMillis >= idle.toMillis()` —— 不是提前/瞬时关闭；
   - 断言 client ConnectionListener 恰好 1 次，`closeReason` 为 `IdleTimeout` 或 `ConnectionLost`（switch 测试此前没有 closeReason 断言，已补）。
   - 全量运行实测：`[p4d-udp] blackout closed client session in 2019 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`；`[p4d-udp] switched path: old blackholed session closed in 2018 ms; reason=ConnectionLost; heartbeats=20; droppedToServer=22`（idle=1200 ms）。4D 文档也加了对应注记（`docs/testing-phase4d-lifecycle.md` 末尾）。
2. **Medium-2（`setDropEveryNth(11)` 贴边易 flaky / delayed 阈值）**：`UdpFaultInjectionTransportTest`：
   - 丢包测试改为 clear 路径 warm-up 后，`setDropEveryNth(5)`（每方向 20%）+ 32768 B 帧；断言回声完整并等待/断言 `lossDrops >= 3`（本轮实测 22）。不再依赖握手中 13–17 个 datagram 里只丢 1 个。
   - 延迟测试改为 40 ms 单程延迟，时间下限放宽到 `elapsedMillis >= 100`（主证据为 `delayedDatagrams >= 6`，本轮 15、实测 elapsed=213 ms）。
3. **Medium-3（4F established-blackhole 只等 isOpen false）**：`blackholedEstablishedSessionClosesOnIdleTimeoutAndNewConnectionWorksAfterRecovery` 现在监听 client `ConnectionTerminatedEvent`：断言 listener 恰好 1 次、`closeReason` 为 `IdleTimeout` 或 `ConnectionLost`（本轮 `ConnectionLost`），并断言从 `block()` 到关闭的 elapsed ≥ idle 2500 ms（本轮 3009 ms）。仍断言 `blockedDrops>0`、server 存活、恢复后新连接成功。
4. **Medium-4（“不重排”表述与 jitter/动态 delay 矛盾）**：`UdpFaultProxy` 类 Javadoc 与本文件 §2/§8 改为：无延迟/无抖动时每方向按收到顺序转发；代理没有显式乱序功能；但 jitter 或运行中修改 delay 可能让后发数据报超车（可能乱序），这些模式下不保证顺序。也顺手修正了 Javadoc 中不存在的 `{@link #clientFacing()}` 引用。
