# WO-VP-01 登录时下发队伍探矿数据（修矿脉枯竭标记跨机不同步）

- 适用版本：GTNH 2.9.x 整合包内的 `visualprospecting-1.5.42.jar`
- 本仓库分支：`feat/team-prospection-on-login`（基点 = 上游 tag `1.5.42`，commit `b85c353`）
- 提出：2026-12-09；实现方：DSH；验收方：Hermes

## 一、现象与已核实的机制

同一账号在台式机和笔记本上玩同一个服务器，矿脉枯竭标记（地图上的 depleted 图标）在 A 机打了，B 机看不到；A 机自己也偶尔复现"下次进游戏标记没了"。

已核实的机制（代码在 tag 1.5.42）：

1. 客户端标记枯竭：`ClientCache.toggleOreVein()` → 改本地 `DimensionCache` 里的 `OreVeinPosition.depleted` → 发 `VeinDepletionMessage`。
2. 服务端收到：`VeinDepletionMessage.ServerHandler` → `TeamProspectionDispatcher.handleDepletionToggle()`。
   - 只在 `Config.enableTeamSharing` 为真、玩家有 GTNHLib 队伍、**且该矿脉已在队伍数据里**时才接受（`data.isVeinDiscovered(...)`）。
   - 接受后写进队伍数据 `TeamProspectionData.depletedVeins`，并**只广播给当时在线的队友**（`forEachOnlineTeamMember`）。
3. 客户端注销时：`HooksFML` 的 `ClientDisconnectionFromServerEvent` → `ClientCache.saveVeinCache()`，写 `visualprospecting/client/<uuid>/<worldId>/DIM<n>.dat`。
4. **登录时服务端只发 `WorldIdNotification`（worldId），不下发队伍数据。** 客户端的地图完全来自自己那份本地缓存。
5. `ProspectorsLog`（探矿者日志）走 `TransferCache`，且读取要求"作者 UUID ≠ 当前玩家"，同账号两台机器 UUID 相同，走不通。
6. `DimensionCache.putOreVein()` 对"已存在且同类型同来源"直接返回 `AlreadyKnown`，**不会把 `depleted` 合进去**；`OreVeinPosition.joinDepletedState()` 的 OR 只用在换类型/换来源的分支。

结论：枯竭状态的持久真值只在服务端队伍数据里，而客户端永远收不到它。

## 二、目标（做到这些就算通过）

1. 玩家登录进服后 5 秒内，客户端地图出现该**队伍**已发现的所有矿脉与地下流体（不只是本机探过的）。
2. 枯竭标记与服务端队伍数据**完全一致**，包括取消标记（队伍里 false 的，客户端也要变回未标记）。
3. 双人以上队伍：A 登录时也能拿到 B 之前发现/标记的内容。
4. 单人存档（无队伍）、`enableTeamSharing=false` 时行为与现状完全一致，不发任何包。

## 三、非目标

- 不动同步 agent（`mc_sync_server`），不给 `visualprospecting/` 目录加同步规则。修好本 WO 后那套同步规则不需要存在。
- 不改 `ServerCache` 的语义（服务端缓存继续不记录枯竭）。
- 不动 `ProspectorsLog` / `TransferCache` 现有流程。
- 不做"边玩边同步"；只做登录时一次性下发。
- 不合并上游 `master` 上与本需求无关的提交（基点固定 tag `1.5.42`）。

## 四、实现方案

改动四处，逐条给到文件与方法。

### 1. `database/OreVeinPosition.java`

新增 `public void setDepleted(boolean depleted)`（现有 `toggleDepleted()` 保留）。

### 2. `database/DimensionCache.java`

新增 `public boolean setDepleted(int chunkX, int chunkZ, boolean depleted)`：
按 `(chunkX, chunkZ)` 查 `oreChunks`；不存在返回 false；与现有值不同则写入并 `markDirty()`，返回值表示是否有变化。

### 3. `database/ClientCache.java`

新增 `public void applyTeamSnapshot(List<OreVeinPosition> veins, List<UndergroundFluidPosition> fluids)`：
- 对每条 vein：本地 `getOreVein(dim, x, z)` 为 `EMPTY_VEIN` → `putOreVein(vein)`（新增，携带下发时的 depleted）；已存在 → 只调用 `setDepleted`，**用下发值覆盖本地值（set 语义），不要 OR**。
- 对每条 fluid：本地 `getUndergroundFluid` 为 `NOT_PROSPECTED` → `putUndergroundFluid`；已存在直接跳过（流体没有枯竭状态）。
- 全程加日志：新增条数 / 更新标记条数 / 跳过条数。

### 4. 新消息 `network/TeamSnapshotMessage.java`（服务端 → 客户端）

- 复用现有序列化：`VPByteBufUtils.WriteOreVeinPositions` / `ReadOreVeinPositions`、`WriteUndergroundFluidPositions` / `ReadUndergroundFluidPositions`（`OreVeinPosition` 的包体重已经带 `depleted`）。
- 字段：`boolean isFirstMessage`、`boolean isLastMessage`、`List<OreVeinPosition> oreVeins`、`List<UndergroundFluidPosition> undergroundFluids`。
- `ClientHandler`：按 `isFirst` 清空累积列表、累加、`isLast` 时调 `ClientCache.instance.applyTeamSnapshot(...)`。
- 在 `HooksShared.fmlLifeCycleEvent(FMLPreInitializationEvent)` 里注册（`Side.CLIENT`），网络 id 顺延。

### 5. 新任务 `task/TeamSnapshotTask.java implements ITask`

构造参数 `EntityPlayerMP player`。`process()` 每次 tick 调一次，返回 true 结束。

- 前置条件（不满足直接返回 true）：`Config.enableTeamSharing` 为真；`TeamManager.getTeamByPlayer(player.getUniqueID())` 非空；`team.getData(TeamProspectionData.DATA_KEY)` 非空；玩家仍在 `playerEntityList` 里。
- 数据来源：`TeamProspectionData`。维度用 `knownDimensions()`，矿脉用 `getDiscoveredVeinKeys(dim)`，流体用 `getDiscoveredFluidKeys(dim)`。
- 每个矿脉坐标：
  - `OreVeinPosition src = ServerCache.instance.getOreVein(dim, chunkX, chunkZ)`；
  - `src == EMPTY_VEIN` 或 `src.veinType == VeinType.NO_VEIN` → 跳过并计数（世界重扫/换 oregen pattern 会留下孤儿坐标）；
  - 否则 `new OreVeinPosition(dim, chunkX, chunkZ, src.veinType, data.isVeinDepleted(dim, chunkX, chunkZ), src.getSource())` 加入待发列表。
- 限速：沿用 `Config.uploadPacketsPerSecond`（`SnapshotDownloadTask` 里有现成写法），每 tick 最多发一包，包大小用 `TeamSnapshotMessage` 内部按 `VP.uploadSizePerPacketInBytes` 分批。
- **必须保证末包一定发出**：列表为空也要发一个 `isFirst=true, isLast=true` 的空包，否则客户端 `ClientHandler` 的静态累积列表不会被 flush（这是现有 `ProspectionSharing.ClientHandler` 的行为，照抄会踩）。
- 结束条件：待发列表空 → 发末包 → 返回 true。玩家掉线 → 返回 true。

### 6. 挂载点 `hooks/HooksFML.java`

`onEvent(PlayerEvent.PlayerLoggedInEvent)` 的 `EntityPlayerMP` 分支：先 `VP.network.sendTo(new WorldIdNotification(...), playerMP)`（现有），再 `TaskManager.SERVER_INSTANCE.addTask(new TeamSnapshotTask(playerMP))`。

顺序不能反：`WorldIdNotification` 让客户端先把本地缓存目录切到正确的 worldId，之后下发的数据才会落到同一个目录里。

### 7. 顺带（可选，一行级）

`TeamProspectionData` 的 `packVein` / `veinChunkX` / `veinChunkZ` 目前是包内可见，`task` 包访问不到。加一个 `public void forEachDiscoveredVein(int dim, LongConsumer action)`（或直接把三个静态方法改 public），任务侧只用这个公开入口。

## 五、边界与风险

- **协议不兼容**：新增消息类，旧客户端连新服务端会因未知消息 id 断开。两端 jar 必须同时替换，写进验收第 0 条。
- 队伍数据里可能有已不存在于 `ServerCache` 的坐标（换世界/重扫），必须跳过，不能造 `NO_VEIN` 条目塞给客户端。
- 取消标记必须能下发（set 语义），否则会出现"A 机取消了、B 机永远显示枯竭"。
- 数据量：实测桌面机 179 条矿脉 ≈ 7 KB；按 `uploadPacketsPerSecond` 限速，2000 条约 80 KB，会分摊到若干秒，属正常。
- 不要在 `ClientStack`（客户端类）里直接引用服务端类，服务端任务类必须能通过 `@SideOnly` 检查/只在服务端加载的类里引用。

## 六、版本与产物

- `gradle.properties` / `build.gradle` 版本改为 `1.5.42-team.1`（jar 名 `visualprospecting-1.5.42-team.1.jar`）。
- 产物放 `build/libs/`，交 Hermes 部署，不要自己往服务器推。
- 分支命名 `feat/team-prospection-on-login`，实现完在**我们自己的 fork** 上开 PR 合到 `master`，不要给上游 GTNewHorizons 提 PR。

## 七、验收（Hermes 复核，必须真机）

0. 两端 jar 同时替换后能正常进服（旧客户端连新服务端应断开，属预期）。
1. A 机标记 3 条枯竭 → 完全退出 → B 机进服，5 秒内这 3 条都显示枯竭。
2. A 机取消 1 条标记 → 退出 → B 机进服，该条变回未标记。
3. B 机在 A 探过、B 没去过的区域能看到矿脉（地图有标签）。
4. 连续 3 次进退，标记不漂、不增不减。
5. 无队伍账号进服：无报错、无下发包。
6. `enableTeamSharing=false` 时：无下发包，行为与改造前一致。
7. 服务端日志 0 ERROR；日志里的"下发 N 条、跳过 M 条"与 `/vp team info` 的 totalDepleted 能对上。
8. 单人存档（本地世界）行为不变。

## 八、部署备忘（Hermes 做）

1. 面板库 `mc_sync_server` 的 `repo/mods/` 里删旧 `visualprospecting-1.5.42.jar`、放新 jar（否则 agent 会把客户端换回旧版）。
2. 停服（`systemctl stop mcsm-daemon`，等 java 进程归零）后换服务端实例 `mods/` 的 jar，再起服。
3. 两台客户端由 agent 自动换，或手动替换（替换前把旧 jar 移出 `mods/`，别留在子目录）。
4. 换完确认 `/api/agent` 的 `clients[]` 里两台都上报了新的 `packName`/版本。
