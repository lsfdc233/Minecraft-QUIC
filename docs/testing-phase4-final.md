# Phase 4–5 集成最终记录（团队验收，2026-12-22）

- 代码基线：main `4b0cd2a`（合并 Phase5C/5D 后；随后仅补本文档与 README 计数）。
- 最终 clean build：`gradlew.bat clean build --no-build-cache --no-daemon --console=plain` → **BUILD SUCCESSFUL**；**320 tests / 61 suites / 0 failures / 0 errors / 0 skipped**。
- JAR：**9,845,450 bytes**；SHA-256 `6A2F633E6109DB63F409605886EE8229B6BD68EBE61632895262F4976EEE9627`。
- 25565 服务本轮没有启动/重启/发送流量；所有验证都是 JUnit / loopback 进程内测试。

## 团队成果（task-22 至 task-39）

| 范围 | 关键交付 | 独立复审/边界 |
|---|---|---|
| 4A Spill | 自动 harness 三组真实 spill（load/multi/long churn）；部分排空 compaction 修复；配置校验；Windows cleanupFailures/可重试 close | 自动 harness 非 Youer 实机；无 server-wide quota；锁内 IO 未优化 |
| 4B Failure Kind | `TransportFailureKindTest`；closed UDP port 实测只能得 QUIC_TIMEOUT/NO_QUIC_LISTENER 宽类 | 不伪造 ALPN_MISMATCH；日志层分类有单测，底层不能精准区分 |
| 4C Hostile Frame | 单字节变异矩阵、部分 Frame 有界缓冲、8 并发畸形流+resetStream 后正常连接可回显 | 大量未完成 Frame 的超时生命周期、资源耗尽总指标仍有缺口 |
| 4D Lifecycle | `83e6bc4` real-UDP blackout/recover、idle 后旧 session dead 新连接成功、relay 黑洞 remoteAbort、spill 目录 2→0、线程全退、部分 FIN、单流 reset、stop/restart、8 轮清理；短会话/强制 server close | 未实机；未 kill -9；未真网卡切换；Windows 偶发目录句柄 flaky 已记录 |
| 4E Pin 轮换 | `e7a3a72` + `4cd1845`：current/previous Pin，previous_until 必填到期、到期拒绝、SECURITY 不 fallback、三路径接线；复审后 only-previous/malformed current fail-closed（不静默 TCP），桥接 seam 测试 4 个 | 未实机 NeoForge 配置/真实 TCP fallback 抓包；previous_until 无硬上限（文档已建议 7–30 天） |
| 4F 兼容/故障 | `9984683` + `34c3cf0`：loopback UDP fault proxy（延迟/丢包/黑洞/恢复/间歇/限速）、真实 Kwik pin 握手、ALPN 能力矩阵；复审后黑洞测试周期心跳+dropped>0+closeReason+elapsed 下界、丢包率稳健化、纠正不重排文档 | loopback 用户态代理，不是 tc netem/WAN/NAT/MTU；未实机 Mod / NeoForge fallback；真实版本协商能力仅 ALPN 层 |
| Phase 3 final | `c8fe885`+merge：WDRR 核心权重/字节窗口精确、relay 200 handoff、依赖因果 S0/S1/S2、5s vs 30s timeout 失配已修（依赖超时=max(5s, writerStall+5s)，默认35s）、handler coalescing staged16/replaced15/emitted1、spill 下 backpressure 隔离 | writer 全阻塞时按 mailbox 每流 4 而非权重，不得宣称阻塞下公平；真实游戏 coalescing 收益未证；S3/S4/epoch 未扩展；WDRR 线速/RTT/congestion 未测 |
| Phase 5 diagnostics | `1e3d429`+`cbe7f2a`+merge：内存 metrics/snapshot/formatter/权限纯逻辑，client/server/relay/scheduler 接线；复审后关闭竞态修正、SERVER target=本地 backend/reconnect n/a、stopped 时间、失败标签稳定；真实 relay 测试计数/隔离/spill 与文件逐字节一致 | HUD/玩家映射未实机；无性能 benchmark/soak；全局静态计数 resetForTests |
| Phase 5C command | `92adf60` + merge 9230dc5：真实 NeoForge `RegisterCommandsEvent` 注册 `/lsfquic status|players|connections|diagnostics`；纯 runtime 路由；真实 Brigadier 权限 0–4 测试9个；拒绝前不取样、players 诚实空映射；复审 Medium-1 文档已补充 snapshot 可能在 relay lock 后被同步 spill IO 拖住 | 未实机聊天栏/console/真实权限提供者；players 无真实玩家→连接映射；报告任务36/复审39 |
| Phase 5D peer | `1dae497` Youer remote IP 研究报告（450行，file:line+patch 草案）；`aa77441` LSF 侧捕获 server-observed initial QUIC UDP remote endpoint（Kwik `getInitialRemoteAddress`）并只读暴露于 /2 /3 的服务器上下文；普通TCP不继承、不读客户端输入、migration启用时fail-closed；task-38 初版7 tests，task-41 补生产 /2 /3 handler 接线测试2个（累计9） | /1 raw tunnel 仍未捕获 peer；未做 Youer Mixin/地址投影；未实机/未真迁移；Youer核心未改；remoteAddress 仅 observed initial UDP endpoint，非 authenticated/unforgeable identity（Kwik acceptEarlyData=true 0-RTT 边界） |

## 真实 dedicated server smoke（2026-12-22）

- 在 dev 环境用 `gradlew runServer` 启动 dedicated server（25570，offline），Mod 成功加载并监听 UDP 25570；日志见 `docs/evidence/phase5-real-server-smoke.log`。
- 启动加载成功；终端 stdin 不可观测后改用**临时本地 RCON**，以 console 权限真实执行四个 `/lsfquic` 子命令并得到正确输出（证据 `docs/evidence/phase5c-real-command-rcon.log`）；RCON 配置已恢复，通过 RCON stop 正常停服，25570/25576 free，25565 PID23540 始终未动。低权限玩家/聊天栏未实机。

## 复审

- task-27：Phase4E 复审无 High/Blocker；Medium-1 fail-open TCP 已由 task-28/31 修复（4cd1845）。
- task-30：Phase5 复审无 High/Blocker；Medium-1 snapshot 关闭竞态、Medium-2 server target/ordinal 语义等已由 task-32/35 修复（cbe7f2a→bddeefe）。
- task-33：Phase4F/4D 测试复审无 High；4F Medium-1..4 已由 task-34 修复（34c3cf0）；4D Low（夹具无 CLOSED guard、线程阈值等）为残余测试边界。
- task-39：Phase5C 复审无 High/Blocker；Medium-1（server 线程可能在 snapshot 等 relay lock 时被同步 spill IO 挡住）已更新文档；Low-1 broadcast 断言已强化（shouldInformAdmins=true）；实际事件总线/实机未验。
- task-37/38/41：Phase5D 研究报告确认 Youer 看到的是 loopback backend 地址、服务端观察来源只能是 Kwik getInitialRemoteAddress；/2 /3 已捕获，/1、Youer 投影和实机不在范围。task-41 追加生产 handler 反射接线测试并澄清该值只是 observed initial UDP endpoint，不是身份认证/不可伪造保证。

## 结论与残余

Phase 4A–5C 的可自动验证主路径、安全 pin 轮换、lifecycle/fault harness、Phase 3 确定性验收、Phase5A诊断与真实命令注册、Phase5D LSF-side observed initial UDP endpoint捕获已实现/合并/推送，最终 clean build 全绿。**不能据此宣称** Youer/Minecraft 实机、真实公网 tc netem/NAT/MTU、真实长时间弱网/性能、HUD/真实命令实机、Youer 完整真实 IP 修复（/1与Youer投影未做）、Phase 6 生产化或 Release 1.0 完成；这些保留为后续实机/人工验收项。