# Phase 4–5 集成最终记录（团队验收，2026-12-22）

- 代码基线：main `bddeefe`（随后仅补本文档与 README 计数）。
- 最终 clean build：`gradlew.bat clean build --no-build-cache --no-daemon --console=plain` → **BUILD SUCCESSFUL**；**295 tests / 56 suites / 0 failures / 0 errors / 0 skipped**。
- JAR：**9,834,345 bytes**；SHA-256 `045BF8AF9CD41E68174B69A3317722BF143E72405C9F83FC890E114219D14EC0`。
- 25565 服务本轮没有启动/重启/发送流量；所有验证都是 JUnit / loopback 进程内测试。

## 团队成果（task-22 至 task-35）

| 范围 | 关键交付 | 独立复审/边界 |
|---|---|---|
| 4A Spill | 自动 harness 三组真实 spill（load/multi/long churn）；部分排空 compaction 修复；配置校验；Windows cleanupFailures/可重试 close | 自动 harness 非 Youer 实机；无 server-wide quota；锁内 IO 未优化 |
| 4B Failure Kind | `TransportFailureKindTest`；closed UDP port 实测只能得 QUIC_TIMEOUT/NO_QUIC_LISTENER 宽类 | 不伪造 ALPN_MISMATCH；日志层分类有单测，底层不能精准区分 |
| 4C Hostile Frame | 单字节变异矩阵、部分 Frame 有界缓冲、8 并发畸形流+resetStream 后正常连接可回显 | 大量未完成 Frame 的超时生命周期、资源耗尽总指标仍有缺口 |
| 4D Lifecycle | `83e6bc4` real-UDP blackout/recover、idle 后旧 session dead 新连接成功、relay 黑洞 remoteAbort、spill 目录 2→0、线程全退、部分 FIN、单流 reset、stop/restart、8 轮清理；短会话/强制 server close | 未实机；未 kill -9；未真网卡切换；Windows 偶发目录句柄 flaky 已记录 |
| 4E Pin 轮换 | `e7a3a72` + `4cd1845`：current/previous Pin，previous_until 必填到期、到期拒绝、SECURITY 不 fallback、三路径接线；复审后 only-previous/malformed current fail-closed（不静默 TCP），桥接 seam 测试 4 个 | 未实机 NeoForge 配置/真实 TCP fallback 抓包；previous_until 无硬上限（文档已建议 7–30 天） |
| 4F 兼容/故障 | `9984683` + `34c3cf0`：loopback UDP fault proxy（延迟/丢包/黑洞/恢复/间歇/限速）、真实 Kwik pin 握手、ALPN 能力矩阵；复审后黑洞测试周期心跳+dropped>0+closeReason+elapsed 下界、丢包率稳健化、纠正不重排文档 | loopback 用户态代理，不是 tc netem/WAN/NAT/MTU；未实机 Mod / NeoForge fallback；真实版本协商能力仅 ALPN 层 |
| Phase 3 final | `c8fe885`+merge：WDRR 核心权重/字节窗口精确、relay 200 handoff、依赖因果 S0/S1/S2、5s vs 30s timeout 失配已修（依赖超时=max(5s, writerStall+5s)，默认35s）、handler coalescing staged16/replaced15/emitted1、spill 下 backpressure 隔离 | writer 全阻塞时按 mailbox 每流 4 而非权重，不得宣称阻塞下公平；真实游戏 coalescing 收益未证；S3/S4/epoch 未扩展；WDRR 线速/RTT/congestion 未测 |
| Phase 5 diagnostics | `1e3d429`+`cbe7f2a`+merge：内存 metrics/snapshot/formatter/权限纯逻辑，client/server/relay/scheduler 接线；复审后关闭竞态修正、SERVER target=本地 backend/reconnect n/a、stopped 时间、失败标签稳定；真实 relay 测试计数/隔离/spill 与文件逐字节一致 | 未注册真实 NeoForge 命令/HUD/玩家映射；未实机；无性能 benchmark/soak；全局静态计数 resetForTests |

## 复审

- task-27：Phase4E 复审无 High/Blocker；Medium-1 fail-open TCP 已由 task-28/31 修复（4cd1845）。
- task-30：Phase5 复审无 High/Blocker；Medium-1 snapshot 关闭竞态、Medium-2 server target/ordinal 语义等已由 task-32/35 修复（cbe7f2a→bddeefe）。
- task-33：Phase4F/4D 测试复审无 High；4F Medium-1..4 已由 task-34 修复（34c3cf0）；4D Low（夹具无 CLOSED guard、线程阈值等）为残余测试边界。

## 结论与残余

Phase 4A–5A 的可自动验证主路径、安全 pin 轮换、lifecycle/fault harness 与 Phase 3 确定性验收已实现/合并/推送，最终 clean build 全绿。**不能据此宣称** Youer/Minecraft 实机、真实公网 tc netem/NAT/MTU、真实长时间弱网/性能、HUD/服务端命令实机、Youer 真实 IP 修复、Phase 6 生产化或 Release 1.0 完成；这些保留为后续实机/人工验收项。