# Phase 3 — 真实 Minecraft 1.21.1 Packet 的 Coalescing / Dependency 语义审查

- 任务：`task-14` / `tree-d5e0fda78404bc73`（只读研究；本文件是唯一写入）。
- 日期：2026-12-21。基线：`feature/phase-3-scheduler` @ `4d8a4b7`。工作树里另有 4 个进行中的文件改动（`MultiStreamRelay`、`LsfConnectionContext`、`LsfFrameInboundHandler`、`QuicConnectionNegotiator`），不涉及 `coalescing/`、`ordering/`、`LsfPacketClassifier`；本审查基于当前文件内容。
- 记号：
  - **R** = 本仓库 `src/main/java/top/lsfstudio/quic/`。
  - **N** = 仓库内 `.research/mc-pipeline/neoforge-src/`（483 个文件的解包源码子集；以下 N 行号均实测与其一致）。
  - **S** = `build/moddev/artifacts/neoforge-21.1.264-sources.jar`（完整 7345 项源码；行号按该 jar 内 `net/minecraft/...` 条目；为阅读只解压到 `%TEMP%\lsf-mc-src-1.21.1`。N 中已有的 6 个关键文件与 S 的 SHA-256 实测相同：`ServerGamePacketListenerImpl`、`ClientPacketListener`、`ServerboundMovePlayerPacket`、`ClientboundMoveEntityPacket`、`VecDeltaCodec`、`ClientboundRotateHeadPacket`）。
  - **Y** = `D:\lsfdc\Projects\Youer\.agents\worktrees\fix-clip-overload-compat\projects\youer\src\main\java\`（Youer b85b26e0；本任务目标服务端 Youer 的 Paper 补丁）。
- 方法：逐个方法读 1.21.1 的 **payload 写读代码、客户端发送代码、服务端/客户端 handler 的副作用**，再对照 `LsfPacketSemantics` 的六种快照类别与 `LsfPacketCoalescer`「整包替换队尾」原语；没有只看类名。**未运行 Gradle、未启动游戏/服务器；以下「实机风险」是源码推导，需按 §7 测试。**

## 0. 结论速览（给 lead）

### 0.1 Coalescing

| 真实 1.21.1 类 | 方向 / 状态 / 当前流 | 对应语义枚举 | 结论 |
|---|---|---|---|
| `ClientboundMoveEntityPacket.Rot` | CLIENTBOUND / PLAY / S3 ENTITY | `ENTITY_ROTATION_SNAPSHOT` | **唯一可直接考虑登记的真实候选**（见 §2.3 的严格条件）。payload 是绝对值、handler 只改客户端插值目标；但收益仅每帧数字节，必须验证 slotKey 含 entityId 且 onGround 一致。 |
| `ClientboundRotateHeadPacket` | CLIENTBOUND / PLAY / S3 ENTITY | 无（建议新 `ENTITY_HEAD_ROTATION_SNAPSHOT`） | 纯客户端的绝对头部 yaw 目标（`lerpHeadTo`）；现有六个枚举没有准确类别。若团队愿新增语义，可列为第二个窄候选。 |
| `ClientboundMoveEntityPacket.Pos` / `.PosRot` | CLIENTBOUND / PLAY / S3 ENTITY | `ENTITY_POSITION_SNAPSHOT` / `ENTITY_POSITION_ROTATION_SNAPSHOT` | **不可用当前原语登记**：位置字段是相对上一 base 的 short 差分（`VecDeltaCodec` 链）；把后一包整体替换前一包会丢前一段位移、位置直接错。需要专门的 payload 合并器（求和 + 溢出回退）才可再议。 |
| `ServerboundMovePlayerPacket.Pos` / `.PosRot` / `.Rot` / `.StatusOnly` | SERVERBOUND / PLAY / S1 REALTIME | 前三个有对应枚举；`StatusOnly` 无 | **不登记**。每个包都会走完整 `handleMovePlayer`：物理碰撞、摔落伤害累计、跳跃/落地、统计/饥饿、反作弊「moved too quickly / moved wrongly」、区块跟踪、Paper 的 PlayerMoveEvent/JumpEvent 等逐次副作用。跨 tick 合并会改变游戏结果（§2.1 给具体反例）。 |
| `ServerboundPlayerInputPacket` | SERVERBOUND / PLAY / S1 | 无 | 不登记。实际只在**乘骑**时由客户端每 tick 发送；服务端 `ServerPlayer.setPlayerInput` 只在 `isPassenger()` 时保存 `xxa/zza/jumping/shift`，被马等载具的 tick 逐 tick 消费，不是「末值覆盖」快照。 |
| `ServerboundMoveVehiclePacket` / `ClientboundMoveVehiclePacket` | SB / CB，PLAY；当前都 S0 | 无 | 不登记。`handleMoveVehicle` 同样有速度/碰撞/防作弊/统计与纠正回包；客户端收到 CB 包会立刻回发 SB 包（`ClientPacketListener:1922-1929`）。 |
| `ClientboundPlayerPositionPacket` / `ServerboundAcceptTeleportationPacket` | CB / SB，PLAY，S1 | 无（绝不在枚举内） | **硬禁止**：teleport id 一一对应，见 §2.6。 |
| `ClientboundTeleportEntityPacket` / `ClientboundPlayerLookAtPacket` / `ClientboundSetEntityMotionPacket` / `SetEntityData` 等 | CB，PLAY，S3/S0 | 无 | 不登记：绝对纠正会重置 `VecDeltaCodec` base、一次性命令/锚点即时计算、速度脉冲、增量元数据等，均非「末值可覆盖快照」。 |

**保守建议：本轮 `LsfPacketSemanticRegistry` 保持 0 条生产注册**，并在文档中把「语义结论」与「未来可选的 Rot 候选」分开写；若 lead 一定要一条真实注册来验收白名单，只登记 `ClientboundMoveEntityPacket.Rot`（条件见 §2.3），同时明确它尚未接线、未实机验证、收益极小。**不要因为数组里有 `PLAYER_*_SNAPSHOT` 就登记任何 `ServerboundMovePlayerPacket.*`。**

### 0.2 Dependency

- 「S2 交互依赖 S1 位置」**在真实协议里成立，但要精确表述为**：客户端/服务端同一 TCP 发送顺序中，**排在 S2 之前的 S1 帧**不能让 S2 越过。服务端交互 handler 用 `player.getEyePosition()` 做距离校验（`canInteractWithBlock`/`canInteractWithEntity`），位置只由 S1 移动包/传送确认更新；`UseItemOn` 还检查 `awaitingPositionFromClient == null`（要先处理 S1 的 `AcceptTeleportation`）。见 §4.2。
- 但它**只是一条必要关系，远非充分**：排在同一 S2 之前的 **S0 serverbound** 帧同样被这些 handler 读取（`SetCarriedItem` 改手持物品、`PlayerCommand` 的 START_SPRINTING / PRESS_SHIFT_KEY 在同一 tick 的移动包之前由客户端发出、`ContainerClick`、`ClientInformation`/`PlayerAbilities`…）；反向也有（S1 移动/碰撞要看到前面 S2 的放置/使用效果）。**一帧只能带一个 Dependency**，所以 S2→S1 标注无法同时补上 S0 的先后，不能据此声称「跨流顺序已恢复」。
- 标注必须：在**合并已完成、本次及目标帧的 sequence 已定/已保留之后**，用发送端 per-direction、per-stream 的 latest prior sequence 编码（`LsfFrameRef.encodeDependency`）；目标必须是**本方向（同端 outbound）已发出的 prior 帧**；`seq > 0x1FFFFFFF` 必须 fail-closed；无先前 S1 帧则不设依赖（0）。跨方向（如 CB teleport → SB accept、CB MoveVehicle → SB MoveVehicle）**不能也没有必要**标注。
- **现在不能接线**：真实发送路径 `LsfFrameOutboundHandler:54` 恒 `Frame.DEPENDENCY_NONE`；`LsfStreamRouter.validateInboundData:84-86` 明确拒绝非 0 dependency；`LsfPacketOrderingManager` 没有任何线上调用者。另有两个先行缺陷需要在标注前解决：`LsfDependencyTracker` 的 delivered-history 上限只有 `maxPendingFrames`（默认 4096），已交付但被逐出的目标会被当成未交付而等到超时；`maxDependencyWaitMs` 默认 250 ms，S1 一旦排队就很容易让 S2 等待超时并触发整连接失败（§4.5）。
- 结论：**本轮不写任何真实 Packet 的 dependency 标注；先完成接线、历史/水位修正与超时策略评审**。如果要做最小试点，只做 S2→S1 的「latest prior S1 seq」helper + 单测 + 开关，不作为「已解决」验收。

## 1. 当前 Coalescing 原语实际保证什么（读码）

- `LsfPacketSemanticRegistry`（R:coalescing/…）：key = 精确 `Class<?>` + `Direction` + `ProtocolState`；无生产注册；默认空。
- `LsfCoalescingPolicy.canCoalesce`：要求 queued/incoming 的 streamType、**精确 class**、direction、state、slotKey、语义全等；仅此而已，**不看 payload 内容**。
- `LsfPacketCoalescer.offer`：只可能替换**该 StreamType 队列队尾**（`queue.peekLast()`→`pollLast`→`addLast(new payload)`）；没有「同 slot 的多个位置合并」；没有 payload 合并回调——**整包替换**。
- `LsfPacketDescriptor.slotKey` 完全由调用方给（`entity:<id>`、`player`…）；当前真实编码路径未构造 descriptor，也未调用 coalescer。
- 因此本文判定能否登记时按「**后继包整包替换同流队尾的先前包**」来审；任何需要「把两帧 payload 相加/合并」的类（尤其 `ClientboundMoveEntityPacket.Pos/PosRot`）都不满足当前原语。
- 关键接线约束（与现有注释一致）：合并必须发生在 **Frame sequence 分配之前**；合并后被替换帧不能留下 sequence gap；`poll()` 后不可再合并。

## 2. 逐类语义审查

### 2.1 `ServerboundMovePlayerPacket` 四子类（SERVERBOUND / PLAY / S1）— 不登记

**Payload 与变体（N:net/minecraft/network/protocol/game/ServerboundMovePlayerPacket.java）**

- 基类字段：`x,y,z`（double）、`yRot,xRot`（float）、`onGround`、`hasPos`、`hasRot`；`getX(cur)` 等在 `hasPos=false` 时回退到传入的当前值（:38-56）。
- `Pos`（:70-98）：x/y/z double + onGround byte，`hasPos=true, hasRot=false`；`PosRot`（:100-132）：位置+两个 float 旋转+onGround；`Rot`（:134-160）：yRot/xRot + onGround，`hasPos=false`；`StatusOnly`（:162-184）：仅 onGround，`hasPos/hasRot=false`。**四个类四个 wire ID，不是同一个包。**
- 客户端：`LocalPlayer.tick()` 每 tick 最多调一次 `sendPosition()`（S:net/minecraft/client/player/LocalPlayer.java:202-215）；`sendPosition()`（:233-283）按位移/旋转/接地变化选 `PosRot`→`PosRot(passenger 特例)`→`Pos`→`Rot`→`StatusOnly` 之一。**所以任何有实际带宽收益的合并都必然跨 tick**（同 tick 内至多一个移动包）。
- 顺序事实：同一 tick 里客户端先发 S0 的 `ServerboundPlayerCommandPacket`（PRESS/RELEASE_SHIFT_KEY、START/STOP_SPRINTING，`LocalPlayer:233-293`）再发 S1 移动包；这是 S0→S1 真实顺序依赖的直接证据。
- 乘客分支：`LocalPlayer.tick()` :205-212 在 `isPassenger()` 时每 tick 发 **`ServerboundMovePlayerPacket.Rot`** + `ServerboundPlayerInputPacket` + `ServerboundMoveVehiclePacket`（不再走 `sendPosition`）；而 `sendPosition` 的 passenger `PosRot(x=速度x, y=-999, z=速度z)` 分支（:253-256）在正常 tick 中不可达。服务端对乘客的 `Rot` 走 `if (player.isPassenger())` 分支（N:ServerGamePacketListenerImpl.java:874-876）只 `absMoveTo(当前x,y,z,f,f1)` + `chunkSource.move`，忽略 `onGround`；**同一个类在乘客/步行两种模式下 handler 路径不同**，类级白名单无法区分，是登记该类的一个结构性风险。

**服务端 `handleMovePlayer` 的真实消费（N:net/minecraft/server/network/ServerGamePacketListenerImpl.java:857-986）**

1. `containsInvalidValues` 检查 NaN/Inf → 直接 disconnect（:859-860）。
2. `tickCount==0` 时 `resetPosition()`；`updateAwaitingTeleport()`：只要 `awaitingPositionFromClient != null`，**整包被忽略**（:868、:988-1006），并每 20 tick 重发 teleport。
3. 反作弊「moved too quickly」：`receivedMovePacketCount++`，`i = received - known`，`i>5` 时日志并把 `i=1`；`d10 = d6²+d7²+d8²`（相对 `firstGood`）与 `d9 = player.getDeltaMovement().lengthSqr()` 比较，`d10 - d9 > 100*i`（鞘翅 300*i）→ 记 warn 并 **server teleport 回去**（:878-909）。`receivedMovePacketCount++` 也在乘客分支之外。
4. 跳跃触发：`if (player.onGround() && !packet.isOnGround() && d7>0) player.jumpFromGround()`（:915-918）——只依赖**当前这一包**的 onGround 与相对 `lastGood` 的 dy，中间包被合并后这一触发可能丢失或改变（sprint 消耗、`Stats.JUMP`、`PlayerJumpEvent`）。
5. `player.move(MoverType.PLAYER, delta-from-lastGood)`（:921）→ 服务端实际做碰撞/贴地/ stepping/fallDistance 更新；`absMoveTo(target)`（:944）；`moved wrongly` 判定（:931-938）与碰撞重检，失败走 `teleport(...)`（:977-980）。
6. 逐包副作用：`setOnGroundWithMovement(packet.onGround, movedVec)`（:957）、`doCheckFallDamage(dx,dy,dz,packet.onGround)`（:958）、`setKnownMovement(vec3)`（:959）、`dy>0` 时 `resetFallDistance()`（:960-962）、`tryResetCurrentImpulseContext()`（:964-971）、`checkMovementStatistics(dx,dy,dz)`（:973；S:ServerPlayer.java:1253-1301 按当前是否游泳/在水中/攀爬/在地/鞘翅/飞行分别加不同统计并造成不同 food exhaustion）、`chunkSource.move(player)`（:955）。
7. `lastGoodX/Y/Z` 更新（:974-976）；`firstGood` 由 tick 开头 `resetPosition()` 重置（:250-263、:325-331）。`tick` 期间玩家会 `doTick()` 并把位置 `absMoveTo(firstGood…)` 恢复，所以 firstGood 近似服务器上一 tick 的位置。

**为什么「整体替换为末值」会改变语义（具体反例，均可从源码直接推出）**

- **摔落伤害可被抹掉**：`Entity.checkFallDamage(dy, onGround, …)`（S:net/minecraft/world/entity/Entity.java:1174-1192）是「onGround=false 且 dy<0 就 `fallDistance -= dy`；onGround=true 才用 `fallDistance` 触发 `fallOn` 并清零」。`ServerPlayer.doCheckFallDamage`（S:ServerPlayer.java:1073-1087）调用它。设同类的两包：A=`Pos(x,y-2,z,onGround=false)`，B=`Pos(x,y-2,z,onGround=true)`。不合并：A 把 fallDistance 加到 2，B 落地结算伤害。只发 B（整体替换 A）：服务端相对 lastGood 的 dy=-2、onGround=true，但此时 `fallDistance==0`，`checkFallDamage` 走 onGround 分支只看到 0，**不结算任何摔落伤害**并清零。
- **反作弊误伤/橡皮筋**：积压时 N 个 tick 的位置被末尾一个包替代；`firstGood` 已随服务器 tick 更新到旧位置，`d10` 是整段位移的平方，而 `i=1`（合并后一 tick 只收到 1 包）。例如约 30 tick 的自由落体（约 30 格）`d10≈900` 远大于 `100+d9`，触发 `moved too quickly` → 服务端 teleport 回拉；非背包时 `i` 还会因包合并而变小，阈值变小。
- **碰撞/穿墙**：`player.move` 对多 tick 做成一次大步长与逐 tick 小步长结果不同；`moved wrongly`、`isPlayerCollidingWithAnythingNew`、台阶/半砖/边缘的贴地判定都可能不同。
- **玩家/实体事件与插件**：Youer 的 `handleMovePlayer`（Y:ServerGamePacketListenerImpl.java:1176-1458）在每次移动包上触发 `PlayerMoveEvent`（:1394-1413；可 cancel 或改 to→teleport）、`PlayerJumpEvent`（:1290-1318）、`PlayerFailMoveEvent`（:1269-1281）；并有 `allowedPlayerTicks`/`SpigotConfig.movedTooQuicklyMultiplier`（:1230-1244、:1269）。合并减少事件次数并跨越中间 from→to，区域保护/反作弊/插件语义直接改变。
- **统计/饥饿**：`checkMovementStatistics` 使用**处理后**的 onGround/游泳/攀爬状态；跨状态（入水、落地、起飞）合并会把整段距离算到最终状态类别下，统计与 food exhaustion 变化。
- **模式不可区分**：乘客 `Rot` 是相对干净的「旋转+onGround 被忽略」状态更新（见上），非乘客 `Rot` 仍走完整物理/事件/统计；同一 class 的 `slotKey` 只有调用方给 `player`，registry 只按类/方向/状态查。除非调用方额外保证只在乘客态 offer/in-flight、并在 slotKey 中编入 riding 位，否则不能登记。

**可采用性判断**：即使再加上「onGround 相同才合并」「只在同一 tick 合并」等守卫，也解决不了跨 tick（同 tick 至多一包→无收益）、`moved too quickly` `i` 计数、插件事件次数与 `PlayerMoveEvent` 的 from→to 序列。**结论：不登记 `ServerboundMovePlayerPacket` 的任何子类（含 `StatusOnly`——枚举里也没有对应语义）。** 若未来一定要做「客户端移动快照合并」，需要游戏层显式 ACK/重放/事件重放协议，超出传输层白名单的范畴。

### 2.2 `ServerboundPlayerInputPacket` / 载具移动 — 不登记

- `ServerboundPlayerInputPacket`（N:…/ServerboundPlayerInputPacket.java:12-55）字段 `xxa/zza` float、`jumping/shiftKeyDown` bit；`handlePlayerInput` 仅调用 `player.setPlayerInput`（N:ServerGamePacketListenerImpl.java:371-374）。
- `ServerPlayer.setPlayerInput`（S:ServerPlayer.java:1220-1233）**只有 `if (this.isPassenger())` 才更新** `xxa/zza/jumping/shiftKeyDown`；客户端 `LocalPlayer.tick()`:205-212 也只在乘客分支发送它。载具/座骑的 tick 每 tick 读取控制者的 `xxa/zza`（如 `AbstractHorse:798-799`、`Camel:234`、`FollowBoatGoal:33-74`），是逐 tick 控制输入，不是末值状态。且没有 `PLAYER_INPUT_SNAPSHOT` 枚举。不登记。
- `ServerboundMoveVehiclePacket`（N:…/ServerboundMoveVehiclePacket.java:13-33）：x/y/z double + 两 float 旋转。`handleMoveVehicle`（N:ServerGamePacketListenerImpl.java:389-466）做 NaN 检查、`updateAwaitingTeleport`、`vehicleFirstGood` 的「moved too quickly」（:405-414）、`entity.move` 碰撞（:425）、`moved wrongly` 回滚（:434-449）、`checkMovementStatistics`/`checkRidingStatistics`（:454-455）、`clientVehicleIsFloating`、`vehicleLastGood` 等；逐次副作用与玩家移动同类。它当前在 S0（不是 S1），无对应枚举 → 不登记。
- `ClientboundMoveVehiclePacket` 的客户端 handler 直接 `entity.absMoveTo(...)` 并立刻回发 `ServerboundMoveVehiclePacket`（S:ClientPacketListener.java:1922-1929）→ 成对回显/纠正，绝不能当快照覆盖。
- `ServerboundPaddleBoatPacket`（划桨布尔）是逐 tick 控制/动画状态，S0/无枚举，不登记。

### 2.3 `ClientboundMoveEntityPacket` 家族（CLIENTBOUND / PLAY / S3）— 重点陷阱

**Payload 与生成端（N:net/minecraft/network/protocol/game/ClientboundMoveEntityPacket.java；S:net/minecraft/server/level/ServerEntity.java）**

- `Pos`（:93-123）：`entityId` VarInt + `xa,ya,za` 三个 **short 差分** + onGround boolean；`PosRot`（:125-159）：再加两个 **绝对** byte 旋转；`Rot`（:161-189）：`entityId` + 两个 **绝对** byte 旋转 + onGround；没有 Position。
- 生成在 `ServerEntity.sendChanges()`（S:ServerEntity.java:86-227）：`positionCodec`（:58，初始 base=:77 的 `trackingPosition()`）→ `encodeX/Y/Z(vec31)`（:146-148）得到相对**上一 base**的差分；`flag2`（任一维超出 short 范围）或 `teleportDelay>400`、`wasRiding`、`wasOnGround != entity.onGround()` → 改发 `ClientboundTeleportEntityPacket`（:150-155）；否则按 `flag5/flag6` 发 `Pos`/`Rot`/`PosRot`（:156-172）；发完 `broadcast.accept(packet1)`（:196-198）后 `positionCodec.setBase(vec31)`（:201-203）。同一 tick 会先发 `ClientboundSetEntityMotionPacket`（:174-194）再发 move，之后 `sendDirtyEntityData()`（:200），再在 :213-217 发 `ClientboundRotateHeadPacket`。

**客户端消费（N:net/minecraft/client/multiplayer/ClientPacketListener.java:588-609）**

- 取 `level.getEntity(id)`；若 `entity.isControlledByLocalInstance()` 则整包跳过（本地操控实体如自己的船/坐骑）。
- 有位置：`VecDeltaCodec codec = entity.getPositionCodec(); vec3 = codec.decode(xa,ya,za); codec.setBase(vec3);` 再 `entity.lerpTo(vec3, f/f1, 3)`（:593-599）。**解码 base 是客户端实体上自己的 `positionCodec`，只由收到的位置包推进**。
- 无位置有旋转：`lerpTo(entity.lerpTargetX(), lerpTargetY(), lerpTargetZ(), f2, f3, 3)`（:600-604），不碰 positionCodec。
- 最后 `entity.setOnGround(isOnGround)`（:606）。
- `VecDeltaCodec`（N:…/VecDeltaCodec.java:11-45）：`decode` 用 `encode(base)+delta`；`encode` 是 `Math.round(x*4096)`；`encodeX` 是 `encode(target)-encode(base)`。因此**单帧的差分只相对它产生时的 base 有意义**。

**为什么 `Pos`/`PosRot` 不能用「整包替换」**

例：实体 client base=0；A=(10,0,0)（server base 0→A 后设为 10）；B=(10,0,0)（相对 10，目标 20）。若把 A 丢掉只发 B：客户端 base 仍为 0，`decode(10)`=10，而不是 20。**最终位置少走一半**。
虽然差分是整数四舍五入且可望远镜求和（`encode(C)-encode(B0)` 等于逐段差分和），但要安全合并必须：**把同一 `(entityId)` 的队尾 A 的 `xa/ya/za` 与后继 B 相加**，确认和不超 short；旋转取最新（绝对）；onGround 需一致；若溢出则不能合并，甚至需由游戏层改发 `TeleportEntity`。这不是 `LsfPacketCoalescer.offer` 的「同槽替换 payload」能做的，而且当前 `LsfPacketDescriptor`/`LsfPendingPacket` 没有合并函数。**所以 `ENTITY_POSITION_SNAPSHOT` / `ENTITY_POSITION_ROTATION_SNAPSHOT` 在当前原语下不登记 `Pos`/`PosRot`**。

**`ClientboundMoveEntityPacket.Rot` — 唯一可直接考虑的候选**

- 旋转两 byte 是绝对值（`(byte)floor(angles*256/360)`，生成端见 :137-139、:162-164/:167-168；客户端 `handleMoveEntity`:600-604 按 `*360/256` 还原），不依赖 `VecDeltaCodec`；`hasPosition=false` 走独立分支，不更新 position base。
- handler 除 `entity.lerpTo(当前 lerpTarget…, 新角, 3)` 和 `setOnGround(onGround)` 外无其他调用；`lerpTo` 的实现：`LivingEntity` 只写 `lerpX/Y/Z/lerpYRot/lerpXRot/lerpSteps`（S:net/minecraft/world/entity/LivingEntity.java:2910-2917），`Entity` 基础实现直接 `setPos/setRot`（S:net/minecraft/world/entity/Entity.java:2108-2111），`Boat` 设 lerp 字段并 `lerpSteps=10`（S:…/vehicle/Boat.java:233-240）；`Display` 仅重置其插值目标（S:…/entity/Display.java:299-303），`Painting` 只 setPos（S:…/decoration/Painting.java:170-173）。**都是客户端表现状态，没有服务端/背包/世界/攻击效果；最新绝对角覆盖先前目标，最终朝向 = 最后一包的角度。** 只是插值路径/帧数略变（少一个中间目标）。
- Youer 的 `ClientPacketListener.handleMoveEntity` 与 vanilla 逐行一致（Y:ClientPacketListener.java:588-609）；NeoForge 也没有在该路径插入事件。
- **登记条件（缺一不可）**：精确 `Class<?>` = `ClientboundMoveEntityPacket.Rot.class`，`Direction.CLIENTBOUND`，`ProtocolState.PLAY`，`LsfPacketSemantics.ENTITY_ROTATION_SNAPSHOT`；`StreamType.ENTITY`；`slotKey` 必须含 **entityId**（建议 `entity:<id>`），并把 `onGround` 编入 slotKey（如 `entity:<id>:g:<0|1>`，虽然 `ServerEntity` 在 ground 变化时本应发 Teleport 而非 Rot，仍应保守拒绝跨 onGround 合并）；只在「同 Stream S3 的未定序 staging 队尾、尚未分配 sequence」时合并；不得跨越 `AddEntity`/`TeleportEntity`/`RemoveEntities`/`SetEntityData`/`SetEntityMotion`/`RotateHead` 等其他 S3 包（队尾规则天然保证）；respawn/换维度（epoch）时必须清空 staging；不能合并非队尾/已入队 frame。
- 实现注意：1.21.1 的 `ClientboundMoveEntityPacket.entityId` 是 `protected final`，**没有 public `getEntityId()`**（N:…:12）；`ClientboundRotateHeadPacket.entityId` 是 `private final`（N:…:14）。构造 slotKey 需要在 `PacketEncoder` HEAD 的 Packet 对象上通过 accessor mixin 取字段，或解码 payload 首个 VarInt；不要从类名启发。
- 收益：Rot payload 为 VarInt(id)+2 byte 角+boolean ≈ 5-7 字节 + 帧头；仅当同一实体连续发 Rot 且中间没有其他 S3 包时（单实体、强制旋转等）才可能合并。**即使登记，收益很小，不应拿它宣称显著的带宽/延迟改进。**

### 2.4 `ClientboundRotateHeadPacket`（CLIENTBOUND / PLAY / S3）— 可选，需新语义

- Payload：`entityId` VarInt + `yHeadRot` byte（N:…/ClientboundRotateHeadPacket.java:14-30），绝对角；客户端 `handleRotateMob`（N:ClientPacketListener.java:612-619）只 `entity.lerpHeadTo(f,3)`；`LivingEntity.lerpHeadTo` 写 `lerpYHeadRot/lerpHeadSteps`（S:LivingEntity.java:2945-2948），基础 `Entity.lerpHeadTo` 直接 `setYHeadRot`（S:Entity.java:2133-2135）。纯客户端表现。
- 与 body Rot 一样可末值覆盖；但现有枚举没有 `ENTITY_HEAD_ROTATION_SNAPSHOT`；若为它复用 `ENTITY_ROTATION_SNAPSHOT`，请确认团队接受「头/身旋转混用同一语义标签」并仍靠 exact Class 区分。**建议先不加，若加则单独枚举名并同样要求 slotKey=entityId、S3 队尾、未定序。**

### 2.5 表面像状态快照、但不应登记的其他类

- `ClientboundTeleportEntityPacket`：S3；客户端 `handleTeleportEntity`（N:ClientPacketListener.java:543-558）先 `entity.syncPacketPositionCodec(x,y,z)`（**重置**位置差分 base）再 `lerpTo(...,3)`、`setOnGround`；服务端在 `wasOnGround` 变化或 `wasRiding` 退出、传送延迟 >400 tick 等时发。它是纠正/断链点，不是可覆盖的普通位置快照；且会重置 VecDeltaCodec。不登记。
- `ClientboundSetEntityMotionPacket`：`handleSetEntityMotion` 只 `entity.lerpMotion`（N:ClientPacketListener.java:525-531）；`Entity.lerpMotion` 是 `setDeltaMovement`（S:Entity.java:2205-2207）。速度是客户端逐 tick 模拟的输入，丢中间值会改轨迹，不是末值覆盖。不登记（无对应枚举）。
- `ClientboundSetEntityDataPacket`（:534-540）是 dirty 的 metadata 子集 `assignValues`；`SetEquipmentPacket`、`UpdateAttributesPacket`、`UpdateMobEffectPacket`、`SetPassengersPacket`、`SetEntityLinkPacket` 也包含部分/增量更新或一次状态迁移，合并会丢非重叠字段，枚举也无对应。不登记。
- `ClientboundPlayerLookAtPacket`：`handleLookAt` 在客户端 `getPosition(level)` **即时**用实体 anchor（N:ClientPacketListener.java:1510-1516；N:…/ClientboundPlayerLookAtPacket.java:86-94）；是服务端一次性命令（/tp facing 等），取决于执行时刻的实体位置，不是快照。不登记。
- `ClientboundAnimatePacket` / `ClientboundHurtAnimationPacket` / `EntityEventPacket` / `BlockDestructionPacket` / `BlockEventPacket` / 声音/粒子：离散的逐次事件/动画，不合并。
- `ClientboundBlockUpdatePacket` / `SectionBlocksUpdatePacket` / `BlockEntityDataPacket`、`LevelChunkWithLight` / `LightUpdate` / `ForgetLevelChunk`、`SetChunkCacheCenter/Radius`、`ChunkBatch*`：世界/缓存状态迁移或按 chunk/位置键控；不是玩家/实体槽位，且属于 S0/S4，不在六个枚举。不登记（跨流风险见 §4.3）。
- `ClientboundBundleDelimiterPacket`：bundle 边界；当前 `LsfOutboundRouting` 把 delimiter 和全部 child 强制 S0（R:connection/LsfOutboundRouting.java:28-42；LsfPacketPipeline.java:36-77），不能合并。
- `ClientboundPlayerInfoUpdatePacket`/`Remove`：玩家列表状态（单条 entry 可增删改），S0；不是枚举类别，不合并。

### 2.6 绝对不可合并（攻击 / 交互 / 使用物品 / 传送确认 / 逐次操作）— 证据

| 类（均为 PLAY） | 为什么每包都必须按序送达 |
|---|---|
| `ServerboundInteractPacket`（SB/S2） | payload `entityId + ActionType(INTERACT/ATTACK/INTERACT_AT) + secondary`（N:…/ServerboundInteractPacket.java:55-67）；`handleInteract`（N:ServerGamePacketListenerImpl.java:1546-1619）分派 `onAttack→player.attack(entity)`（:1595-1614，伤害/冷却/击退）、`interactOn`/`interactAt`（:1580-1592），并用 `player.canInteractWithEntity(...)` 距离校验（:1557-1558）。丢失/替换 = 丢一次攻击或交互，战斗结果改变。 |
| `ServerboundSwingPacket`（SB/S2） | `handleAnimate`（:1437 附近）只做挥手动画，但它是**逐次事件**（每次左/右键/挥手），丢包即丢动画/客户端预测反馈；不是状态快照。 |
| `ServerboundUseItemOnPacket`（SB/S2） | `BlockHitResult + hand + sequence`（N:…/ServerboundUseItemOnPacket.java:14-33）；`handleUseItemOn`（:1102-1155）校验 `canInteractWithBlock`、`blockpos.y<maxBuildHeight`、`awaitingPositionFromClient==null`、`mayInteract`，调 `gameMode.useItemOn`（可放方块/消耗物品/改世界），并 `ackBlockChangesUpTo=sequence`、回发 BlockUpdate。逐次使用不可合并。 |
| `ServerboundUseItemPacket`（SB/S2） | `hand + sequence + yRot + xRot`（N:…/ServerboundUseItemPacket.java:13-33）；`handleUseItem`（:1158-1177）把服务端朝向改到包的旋转、调 `gameMode.useItem`（吃/射/投/用物品）并可能 `swing`。每包都会消耗/生效，不能少。 |
| `ServerboundPlayerActionPacket`（SB/S2） | `action + pos + direction + sequence`（N:…/ServerboundPlayerActionPacket.java:14-34）；`handlePlayerAction`（:1045-1090）里 SWAP_ITEM_WITH_OFFHAND/DROP_ITEM(S)/RELEASE_USE_ITEM 都是一次性物品操作；START/ABORT/STOP_DESTROY_BLOCK 调 `ServerPlayerGameMode.handleBlockBreakAction`（S:…/ServerPlayerGameMode.java:138-247）维护 `destroyPos/destroyProgressStart/isDestroyingBlock` 状态机并结算挖掘进度。丢一帧就会卡住/多掉/误挖。 |
| `ServerboundAcceptTeleportationPacket`（SB/S1） | 只带 `id`（N:…/ServerboundAcceptTeleportationPacket.java:8-17）；`handleAcceptTeleportPacket`（N:ServerGamePacketListenerImpl.java:492-517）仅当 `id == awaitingTeleport` 时 `absMoveTo(awaitingPositionFromClient)`、`lastGood=…`、清空 `awaitingPositionFromClient`。丢包/替换 id 会让客户端永远不被确认（后续移动被 `updateAwaitingTeleport` 忽略）；错误 id 被忽略也不能重放。 |
| `ClientboundPlayerPositionPacket`（CB/S1） | payload 含 `relativeArguments` 与 **`id`**（N:…/ClientboundPlayerPositionPacket.java:14-52）；`ClientPacketListener.handleMovePlayer`（N:ClientPacketListener.java:628-699）按相对/绝对设置位置、旋转与速度，然后**立刻发送** `ServerboundAcceptTeleportationPacket(id)` 和 `ServerboundMovePlayerPacket.PosRot(...)`（:697-698）。替换/丢掉一个 = id 序列与确认错配、位置错误。 |
| `ClientboundTeleportEntityPacket` / `RemoveEntitiesPacket` / `SetEntityDataPacket` | 实体状态机/世界状态的逐次变更，非快照（见 §2.5）。 |
| `ServerboundContainerClickPacket`/`Close`/`ButtonClick`/`SetCarriedItem`/`SetCreativeModeSlot`/`EditBook`/`SignUpdate`/`SelectTrade`/`SetBeacon`/`SetCommandBlock`…（S0） | 容器/物品/区块实体的一次性状态机操作；`handleSetCarriedItem` 还 `stopUsingItem()` 并改 `inventory.selected`（:1228-1240）；丢失会复制/吞物品。均不合并。 |
| `ClientboundBlockUpdatePacket` / `ClientboundSetBlockDestroyStage`（BlockDestruction）/ `ClientboundBlockChangedAckPacket` 等（S0） | 方块世界状态与预测序列确认；每包对应一个位置/seq，不合并。 |
| `ServerboundChunkBatchReceivedPacket`（SB/S4，是收到 chunk 后的流控反馈，非状态） | 每批一个 `desiredChunksPerTick`；`ServerGamePacketListenerImpl.handleChunkBatchReceived` 调 `chunkSender.onChunkBatchReceivedByClient` 调整发送量。是逐批反馈，不能丢。 |

**总原则：只有「同一主体（slotKey）的绝对可覆盖状态」才考虑；任何 read-modify-write、计数/ID 配对、事件/动画、物品/世界操作、按 tick 物理/统计消费的包一律不登记。**

## 3. 当前接线状态（决定研究结论怎么用）

- `R:connection/LsfFrameOutboundHandler.java:54` 构造的每帧 `dependency` 恒 `Frame.DEPENDENCY_NONE`。
- `R:stream/LsfStreamRouter.java:42-59` 的 `newOutboundPacketFrame` 恒 `DEPENDENCY_NONE`；`:84-86` 的 `validateInboundData` 对 `dependency != 0` 直接抛 `IllegalArgumentException("Phase 2D does not support frame dependencies")`。真实 2C/2D 路径还在用 `LsfStreamContext` 的 per-stream sequence，而不是 `LsfSequenceTracker/LsfPacketOrderingManager`。
- `LsfPacketSemanticRegistry`/`LsfCoalescer` 在 `src/main/java` 没有实例化处；`PacketEncoderMixin`/`LsfPacketPipeline` 只做 StreamType 选择（以及 bundle 强制 S0，`LsfPacketPipeline:36-77`、`LsfOutboundRouting:28-42`）。
- 因此：**本研究的所有「注册」「依赖标注」都是待接线建议；当前线上行为没有改变，不能声称任何真实 Packet 已合并/依赖已生效。**

## 4. 跨流 Dependency：真实关系、标注方法与缺口

### 4.1 编码约束（R:ordering/LsfFrameRef.java:8-62；R:protocol/v2/Frame.java:35-36）

- `dependency(uint32)`：0 = 无依赖；非 0 = `(StreamType.ordinal() << 29) | targetSeq`，targetSeq ∈ [1, 0x1FFFFFFF]。`MAX_DEPENDENCY_SEQUENCE = (1<<29)-1`；超限时 `dependencyId()` 抛错（不截断）。`fromDependency` 拒绝 ordinal 5..7、seq=0。
- 命名空间是**同一方向**的 per-stream sequence（`LsfPacketOrderingManager` 每个方向一个实例；`LsfSequenceTracker` per stream × OUTBOUND/INBOUND 独立，初始 1，0xFFFFFFFF→1 回绕；0 不可作 seq）。发送端必须引用「同向已发送的 prior 帧」。
- 目标必须在发送端已经有确定 sequence；`LsfFrameRef` 无 direction 位，客户端与服务端各自编号，**绝不能拿对向 sequence 来填**。
- 重连/重建：`reset()`/`reconnect()` 归零序列、历史、等待；Frame dependence 跨 epoch 无效。

### 4.2 Serverbound：S2 → S1 成立（但只是一部分），且 S0 也参与

**成立证据（服务端 handler 在 S2 处理时读取 S1 更新出的玩家位置/旋转/状态）**

- `Player.canInteractWithEntity(AABB, 1.0)` / `canInteractWithBlock(BlockPos, 1.0)`（S:net/minecraft/world/entity/player/Player.java:2224-2232）用 `this.getEyePosition()` 与 `entityInteractionRange()/blockInteractionRange()`（属性默认 3.0 / 4.5，:127-128、231-232）。玩家位置/朝向由 `handleMovePlayer` 的 `absMoveTo` 更新（N:ServerGamePacketListenerImpl.java:944；乘客分支 :875）；S2 的 `handleInteract`（:1557-1558）、`handleUseItemOn`（:1112，另 :1120 要求 `awaitingPositionFromClient==null`）、`ServerPlayerGameMode.handleBlockBreakAction`（S:ServerPlayerGameMode.java:143）都以此为准。如果 S2 超过先前发出的 S1 到达，`canInteractWith*` 会用旧眼位 → 误判「too far」/选错方块/实体。
- `ServerboundUseItemPacket` 自身带 `yRot/xRot`，handler 用 `absRotateTo` 采纳（N:ServerGamePacketListenerImpl.java:1166-1170），但物品的使用（光线追踪 `pick`、眼位方向）仍依赖玩家当时位置/朝向；`handleUseItemOn` 的 `BlockHitResult` 位置还要求和眼位在范围内。
- `handleUseItemOn` :1120 的 `awaitingPositionFromClient == null` 意味着：客户端收到 server 传送后发的 `AcceptTeleportationPacket`（S1）若晚于紧随其后的 S2 使用包，S2 会被静默跳过（“if” 分支不执行）。所以 S2→「最新先前 S1」也覆盖「先处理 teleport ack 再交互」这一真实顺序。
- 客户端发的顺序：每 tick 先 `PlayerCommand`（S0 sprint/shift），再移动包（S1）；输入/相互作用由客户端本地 tick 发起，通常在前一 tick 的移动包之后；S2 的 `UseItem/UseItemOn/Interact/PlayerAction` 按客户端当前本地位置，服务端只有处理完其已发 S1 才看到同一位置（客户端位置预测本就领先服务端，这是 vanilla 常态；依赖只用于**不逆转已发顺序**，不能消除既有延迟）。

**为什么仅 S2→S1 不够**

- 在同 tick 中，`LocalPlayer.sendPosition()` 先发 `ServerboundPlayerCommandPacket`（`PRESS_SHIFT_KEY`/`RELEASE_SHIFT_KEY`、`START_SPRINTING`/`STOP_SPRINTING`，:235-242、:285-293），再发移动包（:251-266）；它们属于 **S0**。`handlePlayerCommand`（N:ServerGamePacketListenerImpl.java:1444-1492）设置 `shiftKeyDown`/`sprinting` 等，影响：`handleMovePlayer` 的统计/食物（`checkMovementStatistics` 里的 `isSprinting/isCrouching`）、`isSecondaryUseActive`（潜行时「使用方块」走副手/不交互）等。若 S0 晚于 S1/S2 到达，状态判断用旧值。
- `ServerboundSetCarriedItemPacket`（S0，`handleSetCarriedItem`:1228-1240）改 `inventory.selected`；`handleUseItemOn:1107`、`handleUseItem:1163`、`handleInteract:1562`、`handlePlayerAction` 的 DROP/SWAP 都读 `getItemInHand` → 这是 S0→S2 的顺序。`ServerboundContainerClickPacket` 等（S0）改背包/光标物品同理；`ServerboundPlayerAbilitiesPacket`（S0）改 `mayFly/flying`，影响移动/`clientIsFloating` 判断。
- 反向：S2 的 `UseItem`（风弹/末影珍珠等改玩家速度）、`UseItemOn`（放方块改变碰撞体）、`PlayerAction`（交换/丢弃/使用状态）会影响紧随其后的 S1 移动/碰撞。`handleUseItem` 后客户端同 tick 再发移动包（通常 S1 在 S2 后）；一帧一个依赖无法同时让 S1 等 S2 与 S2 等 S1（会成环）。
- `ServerboundChunkBatchReceivedPacket`（S4）只反馈 chunk 批处理流控，不需要也不应依赖 S1/S2。

**结论**：`S2→S1` 的依赖是真实的**位置/朝向/传送确认**顺序要求，但只是「全序变偏序」里的一小条边；S0↔S1↔S2 都可能互相影响。单依赖模型下无法无损恢复 vanilla 全序。可选路线只有：
1. （推荐，若追求兼容）在依赖支持多目标/水位/barrier 前，把有顺序耦合的 serverbound 高敏包（S0 命令/槽位/容器 + S1 + S2）先留在同一条流（退化为 S0/S2 合并），不要宣称并发无损；
2. 先设计扩展（多依赖、每方向 delivery watermark、或「S2 等待 S1+S0 都到齐」的 barrier），再接线；
3. 只做 S2→S1 试点时明确声明它**只补 S1 位置一族**，不覆盖 S0 物品/潜行/疾跑顺序，不据此关掉 2D 风险登记项。

### 4.3 Clientbound：哪些真实依赖值得记、哪些根本不能用单 dep 表达

- **PlayerInfoUpdate(S0) → AddEntity(player)(S3)** 在 vanilla 语义上真实：`ClientPacketListener.createEntityFromPacket`（N:ClientPacketListener.java:479-491）对 `EntityType.PLAYER` 需要 `getPlayerInfo(uuid)`，为 null 就 warn 并 return（:482-485），实体被跳过。**但当前 2D 的 bundle 策略实际上把初始 spawn 整组强制进了 S0**：`ServerEntity.addPairing` 把 `sendPairingData` 的 AddEntity+metadata+attributes+equipment+passengers…包进 `ClientboundBundlePacket`（S:ServerEntity.java:239-245），`ChunkMap:1309` 只从这里 addPairing；`LsfOutboundRouting` 使 bundle 所有 child 都走 S0（`LsfPacketPipeline:36-77`），而 PlayerInfoUpdate 本身也是 S0 → 大多数情况下同流有序，已被掩蔽。只有 NeoForge filter 后单 child 无 delimiter、或其他代码路径直接发 AddEntity 时才可能进 S3；如果以后改 bundle 策略，应把这条列为必需依赖。
- **S4 chunk ↔ S0 block/S1 teleport / S3 entity**：现 2D 风险登记（`.research/packet-taxonomy.md` §7.3-4）仍是最大真实跨流风险。`ClientPacketListener.handleBlockUpdate`（:804-807）→ `ClientLevel.setServerVerifiedBlockState`（S:ClientLevel.java:139-143）在区块未载入时如何落块/是否被覆盖未在实机验证；`handleLevelChunkWithLight`（:708-721）直接 `updateLevelChunk`+延迟 light 更新；`ClientboundSetChunkCacheCenter/Radius` 也在 S0（N 的 `LsfPacketClassifier` 映射之外→默认 S0）。这些不是「等最新 S4 帧」就正确：需要的是**针对具体 chunk/blockPos 的 chunk 数据帧**，以及 `ForgetLevelChunk`、batch 边界等；当前发送端没有 per-chunk 的 last-frame 记录，单 dep 也没有「等所有覆盖该位置的帧」的语义。**本轮不要给它们乱标 0 以外的依赖，也不要声称 dependency 已解决 chunk 顺序**；要么维持 2D 风险接受，要么后续设计 per-chunk dependency/barrier 并实机验证。
- **Login / Respawn / StartConfiguration / ConfigurationAcknowledged 的 epoch barrier**：`ClientboundLoginPacket`（S0）、`ClientboundRespawnPacket`（S0）、`ClientboundStartConfigurationPacket`(S0) 以及反向 `ServerboundConfigurationAcknowledgedPacket`(S0) 是状态切换边界；正确做法是**接收端/发送端在切换时排空旧 epoch 的 S1–S4 队列或带 epoch 隔离**（2D 文档已有建议），而不是给每包加一个依赖。当前 `LsfPacketOrderingManager` 没有 epoch 概念；`reset()` 会连同序列期望全清，不能用来做平滑切换（会丢在途帧）；这是接线前必须设计的。
- **同流内已有的顺序**不需依赖：S3 的 AddEntity bundle 内包（被强制 S0）另说；后续 S3 `SetEntityData/SetEntityMotion/RotateHead/TeleportEntity/RemoveEntities` 在同一 S3 FIFO；S4 的 Chunk/ChunkBatchStart/Finished 在同一 S4 FIFO；S0 login→config→play 的顺序由 S0 本身保证（但在途其它流帧仍是跨流风险，见上）。
- **`ClientboundPlayerPositionPacket`(S1) → `ServerboundAcceptTeleportationPacket`(S1 SB)**、**`ClientboundMoveVehiclePacket` → `ServerboundMoveVehiclePacket`**：是跨方向、由客户端 handler 收到后同步生成的因果（N:ClientPacketListener.java:697-698、1922-1929）。**不需要也无法用 Dependency 表达**（字段按同向 sequence 解释）；永远不要尝试把 CB seq 写进 SB 的依赖。

### 4.4 「如何标注」——如果只是做 S2→S1 试点，精确规则

前置：先完成 inbound/outbound 接线（弃用 `LsfStreamRouter.validateInboundData` 的 dependency!=0 拒绝、按方向各一个 `LsfPacketOrderingManager`、发帧用 per-direction sequence）并修掉 §4.5 的缺陷。然后在**发送端**（例如 `LsfFrameOutboundHandler` 处 Packet 类型/slot 仍可得的早期阶段**或者**在编码前记录 descriptor 处）按下面规则：

```text
// 每个连接、每个发送方向独立；仅本端 outbound 的 sequence
long[] lastSeq = new long[StreamType.values().length]; // 0 = 尚无

long dep = 0;
if (state == PLAY && frameStream == INTERACTION) { // 仅 S2，且仅位置相关类或全部 S2
    long s1 = lastSeq[REALTIME];
    if (s1 != 0) {
        if (!LsfFrameRef.isEncodableDependencyTarget(s1))
            failClosed(...);            // >0x1FFFFFFF：不截断、不静默发无依赖
        else dep = LsfFrameRef.encodeDependency(REALTIME, s1);
    }
}
long seq = reserveOutbound(frameStream);   // 先确保合并/定序已经完成
lastSeq[frameStream] = seq;
// Frame(..., seq, dep, ...)
```

必须遵守的细节：

1. **先合并、先冻结目标**：S2 定序时若 S1 staging 还压着未定序的移动快照，必须先 `poll`/定序该 S1 尾部（保证它获得 seq，不能再被 coalesce 掉），再把该 seq 作为目标；否则 S2 依赖的是旧的 S1 已发帧，S2 可能越过已发送但未定序的新 S1 帧，或依赖被丢弃的快照造成等待超时。合并后 S1 序列连续（不能出现 gap）。
2. **用 last prior S1，而不是固定帧/远未来帧**：S1 FIFO 所以等这个 seq 等价于等所有更早 S1；不要依赖尚未发送/尚未定序的 seq（接收端会等到超时）。无 S1 帧时 dep=0（首包不能编 seq 0）。
3. **粒度**：简单做法所有 S2 都依赖最新 prior S1；更省延迟可只对 `ServerboundInteractPacket`、`ServerboundUseItemOnPacket`、`ServerboundUseItemPacket`、`ServerboundPlayerActionPacket`（全部 action 或按 `getAction()` 只对 START/ABORT/STOP_DESTROY_BLOCK）标注；`ServerboundSwingPacket` 不需要位置。**注意按类级 registry 不能细分 PlayerAction.Action，需在标注 helper 的 payload 判定中做。**
4. **同向**：S2→S1 仅 serverbound；clientbound 绝不能用「S1 clientbound teleport」去 gate `ServerboundAcceptTeleportation`（跨方向）。
5. **回绕/超限**：`lastSeq` 超过 `0x1FFFFFFF` 后，要么关闭/重启连接，要么先发一个不设依赖的「锚」帧并让需要聚合的帧依赖它；不能截断 29 位（`LsfFrameRef.dependencyId()` 会抛）。注意 seq 是 uint32 且会 1 回绕；回绕后的新帧与历史中的同 seq 旧目标冲突（`deliveredHistory` 以 `(stream,seq)` 为键）→ 必须在回绕前重建连接/epoch 或扩展标识。
6. **receiving 端**：同一方向一个 `LsfPacketOrderingManager`；`submit` 必须对**所有**该方向帧（包括 dep=0 的）执行，以推进每流 next；`checkTimeouts(now)` 必须周期性调用（当前只在 `submit` 的 `drain` 末尾调用；若没有新帧到达，等待帧永远不超时）。

### 4.5 现有 ordering 核心在真实标注前必须补的洞（源码实测）

- **delivered history 逐出导致「已交付目标」变永远等待**：`LsfDependencyTracker` 的 `maxDeliveredHistory` 构造参数来自 `limits.maxPendingFrames()`（默认 4096；`LsfDependencyTracker:35-38,203-215`）。`isSatisfied` 只查 `deliveredHistory`（:71-77）。S1 是高频流（20 包/s + 输入/确认）；若目标 S1 帧已交付但被逐出（且逐出时没有 waiter），之后到达的 S2 帧 `await` 会把它当未交付并登记 WAITED；以后不会再有该目标 `satisfy` → 等 `maxDependencyWaitMs` 到期抛 `OrderingException` → 必须关会话。**修法建议**：每流维护「已交付的最大 seq 水位」（因为 per-stream FIFO，target.seq ≤ watermark 即已交付）；`LsfSequenceTracker.expectedInbound` 是 accept 时推进（submit 即 accept，可能仍在排队）**不能**直接当交付水位。另需在 `trimDeliveredHistory` 保留仍被等待的目标（已有部分）。
- **默认超时 250 ms**：`ProtocolLimits.DEFAULT.maxDependencyWaitMs=250`；`LsfPacketOrderingManager.checkTimeouts` 在 `drain` 末尾检查，`expire` 返回非空即抛 `OrderingException("Dependency wait exceeded…")`。若 S1 因调度/拥塞/队列 >250 ms 未交付，S2 等待直接导致**整连接失败**（不是仅丢弃该帧）。默认值只是开发起点（注释自述），接线前需按真实上行 RTT/积压调大并测试。
- **只有 `submit` 时检查超时**：若没有新帧到达，已等超时的帧不会自己报错（`checkTimeouts` 需外部周期调用）。
- **队首阻塞/顺序**：`drain` 仅处理每流队首、每流 FIFO；`for (StreamType.values())` 按枚举 S0→S1→S2→S3→S4 顺序反复扫描（:146-195）。一次 submit 解锁多流时可能按枚举优先级而非精确发送先后交付（S1 先于 S2 是有利方向；但 S0 永远先于 S1/S2 即使其原始发送更晚）。这会影响「依赖只保证局部」的证明，不要声称全局顺序。
- **`pendingFrames` 上限**：默认 4096（`ProtocolLimits.DEFAULT`）；S2 等待 S1 期间后续 S2 全部排在队首后（同流 FIFO），大量积压可触发 `pending limit` → 关会话。
- **未接线**：`LsfPacketOrderingManager` 无生产调用者；`LsfStreamRouter.validateInboundData` 仍拒绝 dependency!=0；`LsfFrameOutboundHandler` 仍恒 0；`LsfSequenceTracker` 与 2D `LsfStreamContext` 序号并存，必须统一否则 seq 域不一致。
- **reconnect/epoch**：只有 `reset()` 才能清等待/历史/序号；`reset()` 会丢所有在途队列，不能当作 respawn/config 切换的平滑 barrier 使用。

## 5. 给 lead 的建议（分档，可直接写进 Phase3 收尾文档）

**档 A（最保守，推荐本轮）：registry 保持空。**
- 把本报告作为「已认真审过、为什么没有登记」的证据：`LsfPacketSemanticRegistry` 保持 0 生产注册；更新 `docs/protocol/scheduling-and-ordering.md` 的「尚无真实注册」为「已完成 1.21.1 语义审查，结论：暂不登记；唯一候选 Rot 需…」。
- 验收项不能说「真实 Packet 合并已验证」；只能说「白名单默认拒绝 + 负向测试通过 + 真实候选审查」。`LsfPacketSemanticRegistryTest` 已覆盖未登记默认拒绝/禁止启发式；不要为验收而硬塞注册。

**档 B（若团队坚持要一条真实语义登记）：只登记 `ClientboundMoveEntityPacket.Rot`。**
- 精确注册 `(ClientboundMoveEntityPacket.Rot.class, Direction.CLIENTBOUND, ProtocolState.PLAY, ENTITY_ROTATION_SNAPSHOT)`；加注释引用本报告 §2.3。
- 接线时 `slotKey = "entity:" + entityId + ":g:" + onGround`；需 accessor 取 `entityId`；只在 S3 staging 尾部、未定序合并；不要登记 `Pos/PosRot/ServerboundMovePlayerPacket.*`；加 feature flag，默认关闭/可观测计数。
- 明确「仅客户端旋转插值目标，约 5-7 字节/帧，无实机性能结论」。

**档 C（依赖）：本轮不做真实标注。**
- 保留 `LsfFrameRef` 编码与核心单测，不把任何真实帧的 dep 设为非 0；在文档里保留「S2→S1 真实但不足」的结论。
- 若要做试点：先修 §4.5 的 history 水位问题、调超时、接 ordering manager；仅对 S2→最新先前 S1 做 helper + 单测 + 开关，且不宣称解决 S0 物品/疾跑顺序或 chunk/epoch 顺序。
- 对 chunk/epoch 等真实大风险另开任务设计 per-chunk/per-epoch barrier；不要用「最新 S4」这种泛化依赖去伪装正确性。

## 6. 必须的测试建议

**6.1 白名单/注册表（纯 Java，无需 MC 运行时）**
1. 显式断言不登记：全部 `ServerboundMovePlayerPacket$Pos/.PosRot/.Rot/.StatusOnly`、`ServerboundPlayerInputPacket`、`ServerboundMoveVehiclePacket`、`ClientboundMoveEntityPacket$Pos/.PosRot`、`ClientboundPlayerPositionPacket`、`ServerboundAcceptTeleportationPacket`、`ClientboundTeleportEntityPacket`、`ClientboundMoveVehiclePacket`、`ClientboundPlayerLookAtPacket`、`ClientboundSetEntityDataPacket`、`ClientboundSetEntityMotionPacket`、`ServerboundInteractPacket`、`ServerboundSwingPacket`、`ServerboundUseItemPacket`、`ServerboundUseItemOnPacket`、`ServerboundPlayerActionPacket` → `lookup` empty。
2. 若登记 Rot：仅 `(Rot.class, CLIENTBOUND, PLAY)` 命中；`SERVERBOUND`、`CONFIGURATION`、`Pos/PosRot`、有 class-name Move/Rot 的无关类 → empty；重复注册抛错；`size` 精确。
3. 断言「不同 class 即使同一枚举也不可互换」（已有 policy 测试）与「同 class 不同 slotKey 不可合并」。

**6.2 Coalescer + Policy（若登记 Rot）**
1. 同 entityId、同 onGround、同 stream 连续两 Rot → 第 2 次 `REPLACED`，pending 只剩一条、payload 是第 2 条、位置/计数正确、时间戳最新；随后 `poll` 后不可再替换。
2. 不同 entityId → `APPENDED`；onGround 不同 → 不合并；不同 stream（S0/S1/S4）或 direction/state → 不合并。
3. 两 Rot 之间插入任一 S3 包（Pos、TeleportEntity、SetEntityData、SetEntityMotion、RotateHead、RemoveEntities、AddEntity）→ 后面的 Rot `APPENDED`，不跨包；插入 S0/S4 包不会进入同一 staging 队尾（但要另测跨流依赖不因此改变）。
4. 模拟接线顺序：合并后 sequencing 的 S3 seq 连续无 gap；被替换掉的旧 payload 不得已被分配 sequence；`reset()` 清空 staging 与计数。
5. 反向回归（负向）：把 `ClientboundMoveEntityPacket.Pos` 强行按整体替换合并 → 在测试里用 `VecDeltaCodec`/客户端公式断言最终位置 ≠ 正确最终位置（这个测试可用来防止未来误登记）。

**6.3 Dependency 标注 helper（若试点 S2→S1）**
1. 无 prior S1 → dep=0；有 S1 seq=7 → `(1L<<29)|7`，`fromDependency` 回读 REALTIME/7；S1 seq=0x1FFFFFFF 可编码；0x20000000 → 抛/fail-closed（不截断）。
2. 在 S1 staging 尚压着未定序快照时提交 S2 → helper 先冻结 S1 尾部、其 seq 被引用；S1 的已合并快照只产生 1 个 seq；换一种顺序不能引用被替换掉的旧 seq。
3. S2 帧的 S1 依赖只来自**同一方向**的 lastSeq；重置/重连后 lastSeq 归零、下一个 S2 无依赖（直到新 S1）。
4. 回绕边界（seq=0xFFFFFFFF→1）与新 epoch 行为：不允许把回绕后的 seq 1 与旧历史中的 seq 1 混淆（需设计/测试）。

**6.4 OrderingManager 接线测试（先修 §4.5 再加依赖）**
1. S2 先 submit（依赖 S1 seq 7）、S1 seq 7 后到 → S2 先不交付，S1 达到后同次/下次提交交付 S2；S2 的后续同流帧在它未交付前也都不交付（已有测试）。
2. S1 seq 7 已交付且在 history 中 → S2 立即交付；**构造 history 超过 maxDeliveredHistory 逐出 7 后再 submit S2** → 期望仍立即 READY（水位修好后）；当前实现会等到超时（作为回归失败用例记录）。
3. 超时：> maxDependencyWaitMs 抛 `OrderingException`；无新帧时的周期 `checkTimeouts` 能触发；不静默丢弃。
4. 无效目标（ordinal 5..7/seq 0/超 uint32）、自依赖、同流未来目标、环、重复等待、`maxPendingFrames` 上限：抛出且不推进/污染序列（多数已有测试，新增跨流 S2→S1 场景）。
5. 双方向隔离：serverbound 的 manager 不会认 clientbound 的 seq，各自 reset；重连后全部归零。
6. 跨流多帧混合（S0/S1/S2/S3/S4）时交付顺序按枚举优先扫描，记录并断言你接受该顺序（不要假设全局发送序）。

**6.5 实机/验收（必须，不能只靠单测）**
- **移动**：常规步行/疾跑（尤其开始/停止疾跑同 tick）、潜行、跳跃、上下半砖/台阶/梯子、游泳/进水、创造飞行、鞘翅、自由落体 3+/10+/30+ 格摔落伤害、落地、床/传送远距离、末影珍珠。对比 TCP 基线：位置、摔落伤害、统计、food exhaustion、`moved too quickly/wrongly` 日志/服务器回拉。
- **Youer/Paper 插件**：装一个取消 `PlayerMoveEvent` 或修改 to 的插件、一个反作弊/区域插件；确认合并（若启用）下事件次数/from-to/取消语义变化被接受。
- **实体**：多实体旋转、强制旋转/插件实体、载具旋转、头盔/头旋转；检查最终朝向与插值；实体重生成/跨维度/远距离；确认 Rot 不跨 Add/Teleport/Remove 合并。
- **交互**：在人为把 S1 writer 延迟/排队的情况下做攻击、挖掘 START/STOP/ABORT、放置/破坏方块、使用弓/末影珍珠/食物/桶/盾、打开容器/切换物品栏、骑马/划船；确认无「too far」误判或错物品；对比无依赖（乱序）是否失败、有依赖是否等待后成功。
- **依赖超时/压力**：S1 积压 >250 ms 时观察是否断线；高负载（Bulk 流同时大量数据）下 S2 等待、pending 限制、history 逐出；日志必须显示无 sequence gap/duplicate。
- **协议切换**：登录→配置→Play、Respawn/换维度、StartConfiguration→Ack→Config 往返期间制造 S1–S4 在途帧；验证无「旧 epoch 帧污染新 epoch」；这是独立于本报告 dependency 的 blocker。
- 记录：合并计数（若启用 Rot）、被拒绝的合并、dependency 等待分布、超时次数；没有实机数据前不要写性能/正确性结论。

## 7. 局限与未做

- 只读源码审查，**未编译/未跑 Gradle/未跑游戏/Youer 服务器**；没有抓包（没有实际 wire 对比）。
- 源码为 `neoforge-21.1.264-sources.jar` 的 NeoForge 21.1.264（Minecraft 1.21.1）反编译（S），与 N 的 483 文件子集比对过 6 个关键文件一致；Youer b85b26e0 只核对了 `ServerGamePacketListenerImpl.handleMovePlayer` 与 `ClientPacketListener.handleMoveEntity/handleRotateMob` 等直接相关段，未审计全部 Youer/Paper 补丁或第三方插件。Youer 运行时加载的 jar 是否与工作树一致沿用 2C/2D 前提，未重新核对。
- 未评估全 223 个 Packet 槽位；只评估了与六种 `LsfPacketSemantics` 相关、名字含 Move/Position/Rot/Teleport/Input/Vehicle 以及明显冒充候选的类（§2.5/2.6）。其它 S0/S3/S4 包按默认「不登记」处理。
- 未验证「S2→S1 依赖能恢复全部 vanilla 结果」——本报告结论是相反：单依赖不够，S0 顺序/epoch/chunk 顺序是剩余风险。
- 行号来自上述 jar 条目；升级/重新反编译后需重核。

## 8. 证据索引（核心）

- 移动 payload/序列化：N:net/minecraft/network/protocol/game/ServerboundMovePlayerPacket.java:38-56,70-184；N:…/ClientboundMoveEntityPacket.java:12-89,93-189；N:…/VecDeltaCodec.java:11-45。
- 客户端发送：S:net/minecraft/client/player/LocalPlayer.java:202-215,233-283,285-310；N:net/minecraft/client/multiplayer/ClientPacketListener.java:466-491,525-531,543-558,588-609,612-619,628-699,708-721,804-807,1510-1516,1922-1929。
- 服务端移动/交互/命令：N:net/minecraft/server/network/ServerGamePacketListenerImpl.java:250-331,371-374,389-466,492-517,857-1006,1022-1042,1045-1090,1102-1177,1228-1240,1444-1492,1546-1619；S:net/minecraft/world/entity/player/Player.java:2224-2232；S:net/minecraft/server/level/ServerPlayerGameMode.java:138-247,303-400；S:net/minecraft/server/level/ServerPlayer.java:1073-1087,1220-1233,1253-1301。
- 实体差分生成/消费：S:net/minecraft/server/level/ServerEntity.java:58,77,86-227,239-245；S:net/minecraft/world/entity/Entity.java:572-575,1174-1192,2108-2111,2133-2135,2205-2207；S:net/minecraft/world/entity/LivingEntity.java:2910-2917,2945-2948；S:net/minecraft/world/entity/vehicle/Boat.java:233-240；S:net/minecraft/client/multiplayer/ClientLevel.java:139-143。
- Youer/Paper 移动事件：Y:net/minecraft/server/network/ServerGamePacketListenerImpl.java:1176-1458（1290-1318 JumpEvent；1394-1413 PlayerMoveEvent；1269-1281 FailMoveEvent；1230-1244 allowedPlayerTicks），Y:net/minecraft/client/multiplayer/ClientPacketListener.java:588-619。
- Coalescing 原语：R:coalescing/LsfPacketSemantics.java:9-16；LsfPacketSemanticRegistry.java:17-58；LsfCoalescingPolicy.java:31-51；LsfPacketCoalescer.java:44-59；LsfPacketDescriptor.java:14-34。
- Ordering/依赖：R:ordering/LsfFrameRef.java:8-62；LsfSequenceTracker.java:24-91；LsfDependencyTracker.java:28-38,67-116,149-215；LsfPacketOrderingManager.java:77-195；R:protocol/v2/ProtocolLimits.java:9-24；R:connection/LsfFrameOutboundHandler.java:54；R:stream/LsfStreamRouter.java:42-59,84-86；R:connection/LsfOutboundRouting.java:28-49；R:connection/LsfPacketPipeline.java:36-77。
- 文档基线：`docs/protocol/scheduling-and-ordering.md` §4–5；`.research/packet-taxonomy.md` §7（chunk/teleport/bundle 风险）。
