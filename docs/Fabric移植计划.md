# Riichi Arise → Fabric 移植执行计划

> 本文档写给执行移植的 AI 代理。先完整读一遍 [项目总结.md](项目总结.md) 了解项目全貌，再按本文执行。
> **原则：本文只锁定大方向与已核实的事实；具体 API 签名、依赖版本号、逐文件改法由执行代理自行确认**（查 Fabric 官方文档 / `fabric-api` 源码 / 对源项目 grep），不要凭记忆硬编码。
>
> **执行状态（2026-12-12）**：worktree `d:/Code/riichi_arise_fabric` / 分支 `fabric` 已完成代码移植，`gradlew build` 通过（产物 `build/libs/riichi_arise-1.1.0+1.21.1.jar`）。
> 偏差：映射改用 Mojang 官方映射（与 §2 的 Yarn 锁定项不同，原因见 `项目总结.md` 的 Fabric 分支差异）；构建 JVM 使用 JDK 25（Loom 1.19 要求），产物仍为 Java 21。游戏内验证清单尚未逐项完成。

## 1. 背景与目标

- **源项目**：`d:\Code\richi_arise`，NeoForge 1.21.1（NeoForge 21.1.232，moddev 2.0.141，Java 21），包名 `mcr.riichi_arise`，modid `riichi_arise`，版本 1.1.0。约 115 个 Java 文件，其中约 51 个 import 了 `net.neoforged.*`。
- **目标**：移植为 **Fabric 1.21.1** 版本，功能对齐 NeoForge 版。
- **放置方式**：git worktree + 独立分支，**同一个仓库**。在源项目目录执行：
  ```powershell
  git worktree add -b fabric ..\richi_arise_fabric
  ```
  之后所有移植工作在 `d:\Code\richi_arise_fabric`（fabric 分支检出目录）内完成并提交；源目录与 NeoForge 版完全不动。
- 纯逻辑代码两边保持一致，后续互相 cherry-pick 修复时应基本无冲突。

## 2. 已锁定的决策（不要更改）

| 决策 | 内容 |
|---|---|
| MC / Java | MC 1.21.1，Java 21，Yarn 映射 |
| modid / 包名 | 不变：`riichi_arise` / `mcr.riichi_arise` |
| 版本号 | `1.1.0+1.21.1`（Fabric 习惯带 MC 版本后缀） |
| TLM 女仆联动 | **本期砍掉**（Fabric 版 TLM API 不兼容）。删除 `compat/` 包，`TlmCompatBridge` 改为空壳（方法保留、只打日志返回），grep 确认无其他引用后编译通过即可 |
| Patchouli 手册 | **本期砍掉**。`JueyiManualItem` 唯一引用 PatchouliAPI（隔离在单独方法里），把该类及其注册/创造 tab 注释掉或删掉，`data/riichi_arise/patchouli_books/` 资源可留可删，记 TODO |
| 客户端配置 | `RichiConfig`（NeoForge `ModConfigSpec`）改为自己实现的 JSON 配置（Gson，存 `config/riichi_arise.json`），**保持原有静态字段 API 不变**，这样所有 Screen 调用点不用改。NeoForge 的 `IConfigScreenFactory` 扩展点直接去掉 |
| 三方库打包 | mahjong4j、jlayer 用 Fabric 的 `include`（jar-in-jar，即 fabric.mod.json 嵌套 JAR），**不要平铺展开**。mahjong4j 的 POM 会拖进 maven 垃圾依赖链，必须排除 `org.apache.maven` 相关（源项目 build.gradle 里有现成排除规则可抄） |
| 源项目工程残留 | `syncBinMain` / `bin/main` 镜像机制不要带过来；`libs/` 本地 jar 方案不需要（TLM/Patchouli 已砍） |
| 提交规范 | 按阶段分批 commit（脚手架 / 复制 / 注册重写 / 网络 / 客户端 / 收尾），方便回溯 |

## 3. 已核实的关键事实（源项目现状，直接采用）

- **主入口** `RichiiAriseMod`：NeoForge 构造器里做了——注册客户端配置、注册 IConfigScreenFactory、语音资源重载监听 `VoicePackReloadHandler`、挂 `NeoForge.EVENT_BUS`、注册 7 个 `DeferredRegister`、调用 12 个网络 payload 的 `register()`、每 tick 的 `queueServerWork` 调度器 + gamerule 自动开内网端口。Fabric 版要拆成 `ModInitializer` + `ClientModInitializer`。
- **注册类**（都是 NeoForge `DeferredRegister/DeferredHolder`，需改 Fabric 直接 `Registry.register`）：`MahjongItems`、`MahjongBlocks`、`MahjongBlockEntities`、`MahjongComponents`（DataComponents）、`MahjongLoot`（LootItemFunctionType）、`MahjongParticleTypes`、`MahjongTabs`。
- **网络**：`network/` 下 12 个 payload 类 + 主类中央 `addNetworkMessage` 注册表（NeoForge `PayloadRegistrar.playBidirectional`）。payload 类的 `StreamCodec` 编解码代码是原版 API 可原样保留，重写的只是注册与收发上下文（`IPayloadContext` → Fabric 网络上下文；`PacketDistributor` 调用点在 `voice/VoiceClient` 与多个 client Screen 里）。
- **客户端事件触点**（`@EventBusSubscriber(Dist.CLIENT)`）：`RegisterGuiLayersEvent`（Hud/RoomTitle/MahjongClient/PaipuReplay）、`ClientTickEvent.Pre/Post`（多处）、`InputEvent.Key`（Hud/TableOverlay/PaipuReplay 的按键）、`FMLClientSetupEvent`、`EntityRenderersEvent.RegisterRenderers`（麻将牌方块 BER）、`RegisterParticleProvidersEvent`（MahjongParticles）、`RegisterClientReloadListenersEvent`（VoicePackReloadHandler，F3+T 后语音索引失效）。
- **服务端事件触点**（`MahjongTicker`）：`ServerTickEvent.Post`、`BlockEvent.BreakEvent`、`PlayerInteractEvent.EntityInteract`、`AttackEntityEvent`、`PlayerLoggedOutEvent`、`EntityJoinLevelEvent`、`PlayerChangedDimensionEvent`、`ServerStoppingEvent`；另有 `MahjongCommands` 的 `RegisterCommandsEvent`。
- **Access Transformer**（源项目 `META-INF/accesstransformer.cfg`，Fabric 版转 accesswidener，4 条全部保留）：
  - `PlayerRenderer.setupRotations` 方法公开（客户端假玩家渲染）
  - `PlayerModel.slim` 字段公开
  - `ClientPacketListener.playerInfoMap` 字段公开（AI 形象皮肤注入）
- **Mixin**：`riichi_arise.mixins.json` + `mixin/MusicManagerMixin`（压 BGM），逻辑通用，只需在 `fabric.mod.json` 声明。
- **纯逻辑包（预计可原样复制，不用动）**：`game.riichi` 全部、`render/`（TableLayout、DisplayEntityNbt）、`net/`（内网 TCP 接入，与 loader 无关）、`voice/` 中 `VoicePlayer/FanAnnouncer/YakuVoices/VoiceEvents/VoiceCharacters`、`game/` 中 `RichiTableState/RichiTableManager/MahjongTableSavedData/MahjongRankStore/MahjongGameLog/MahjongTileNotation/TileFlag`、`MahjongTicker` 的业务方法（只换事件挂法）。
  - 以 `grep -r "net\.neoforged" src/main/java` 的实际结果为准逐文件确认，不要只信本清单。

## 4. 执行步骤

### 阶段 A：脚手架
1. 建 worktree（命令见 §1），进入 `d:\Code\richi_arise_fabric`。
2. 调整该分支的 `.gitignore` 白名单：在 `/src/`、`/resourcepacks/` 基础上补 `build.gradle`、`settings.gradle`、`gradle.properties`、`gradlew*`、`.gradle/` 排除、`run/` 排除。
3. 用 Fabric 官方 example mod 结构搭 Gradle 脚手架（Fabric Loom；Gradle 8.x + 最新稳定 Loom，Fabric Loader 与 Fabric API 选支持 1.21.1 的最新版，**版本号自行到 FabricMC maven 确认**）。复制源项目 `gradle/wrapper` 可用但 Gradle 版本要核对 Loom 兼容性。
4. 写 `fabric.mod.json`（entrypoints: main = 主 ModInitializer，client = ClientModInitializer；mixins、accesswidener、依赖 fabric-api）、`<modid>.accesswidener`（4 条见 §3）、`riichi_arise.mixins.json` 照搬。
5. 从源项目原样复制：`src/main/resources/assets/`、`data/`、`pack.mcmeta`、`logo.png`、`resourcepacks/` 整目录、`tools/` 整目录。
6. 验证：`gradlew build` 空壳能通过。

### 阶段 B：复制纯逻辑代码
1. 从源项目复制 `src/main/java/mcr/riichi_arise/` 下除 §2 已砍内容（`compat/`、`JueyiManualItem`）外的全部文件。
2. 逐文件 grep `net.neoforged`，纯逻辑文件应零命中；有命中的进入阶段 C/D 处理。
3. 验证：此时编译必然不通过（缺注册类），不需要单独验证。

### 阶段 C：注册系统重写
1. 7 个注册类改为 Fabric 风格（`Registry.register` 于主 initializer 的 `onInitialize` 中执行；`DeferredHolder` 引用改为直接持有注册后的对象或自定义 Holder）。DataComponents 与 LootItemFunctionType 在 1.21.1 均走原版注册表，API 由代理确认。
2. `RichiGameRules`：确认它当前注册方式，改为 Fabric 可用的原版 `GameRules.register` 等价写法，`AUTO_OPEN_NET_PORT` gamerule 行为不变。
3. `RichiConfig` JSON 化（见 §2）。注意原配置里有"宝牌叠加层四角位置预设、观战摊手、AI 姿态、观战显示牌局内容"等键，字段名与默认值照旧。
4. 验证：`gradlew build` 编译通过（网络类暂可先空转）。

### 阶段 D：网络重写
1. 12 个 payload 类：保留 record + `StreamCodec`，注册改为 Fabric networking（S2C 客户端收 → `ClientPlayNetworking`，C2S 服务端收 → `ServerPlayNetworking`；**双向包需两端各注册一次，具体 API 签名以所用 fabric-api 版本文档为准**）。
2. 发送点改写：`PacketDistributor.sendToPlayer(s)/sendToAllTracking` → Fabric 等价（服务端 `ServerPlayNetworking.send`，涉及 `RichiTableSync`、`MahjongLobby`、`RiichiGame` 等调用点逐一处理）；客户端→服务端发送点（各 Screen、`VoiceClient`）→ `ClientPlayNetworking.send`。
3. 处理收包线程：Fabric 网络回调在 netty 线程，**所有 handler 必须 `server.execute(...)` / `client.execute(...)` 包一层**（NeoForge 的 handler 默认主线程执行，这是最容易踩的差异）。
4. 验证：编译 + 进开发客户端连本地服务端，牌桌快照能同步。

### 阶段 E：事件与客户端侧分离
1. 服务端事件按 §3 清单逐个映射到 Fabric 等价回调（tick、命令、断线、实体加入等；无直接对应的如 `PlayerChangedDimensionEvent` 自行选 Fabric 惯用替代并注释说明）。
2. `queueServerWork` / `MahjongTicker` 调度逻辑保留，挂到 `ServerTickEvents`。
3. 客户端所有 `@EventBusSubscriber(Dist.CLIENT)` 类的注册移入 `ClientModInitializer`（HUD 层、按键、BER、粒子工厂、资源重载监听、tick 事件）。**硬性要求：dedicated server 上 client 包不得被类加载**——主 initializer 里不允许出现对 client 类的直接引用（源项目 `VoicePackReloadHandler` 在主类构造器里注册，必须挪走）。
4. 按键：源项目用 `InputEvent.Key` + 按键映射，改 Fabric `KeyBindingHelper` 注册 + tick 轮询，按键名与默认键位保持一致。
5. 验证：编译 + `runClient` / `runServer` 都能启动。

### 阶段 F：收尾
1. 删除源项目残留：`META-INF/neoforge.mods.toml`、`accesstransformer.cfg`（已转 accesswidener）。
2. 移植 `fanVoicePack` 打包任务（纯 Zip 任务，抄源项目改路径即可），挂到 `build`。
3. 全量 grep `net.neoforged`、`neoforge`（不区分大小写）确认清零。
4. 更新本文档状态与 `项目总结.md`（Fabric 版差异单独记一节）。

## 5. 游戏内验证清单（全部通过才算完成）

- [ ] 开发环境 `runClient` + `runServer` 启动无报错；dedicated server 不加载 client 类
- [ ] 风盘桌放置、开桌、四麻完整对局（吃/碰/杠/立直/荣和/自摸/流局/连庄）
- [ ] 三麻：拔北、抢北、禁吃、自摸损点数
- [ ] 四种房间类型（铁/玻璃/紫水晶/钻石）切换与特性生效
- [ ] 结算界面逐条报番节奏、多家荣和并行语音；语音资源包加载生效（act + 报番）
- [ ] 牌谱生成、本地保存、回放
- [ ] `/richi mahjong` 全部子命令（npc join、rank、replace 等）
- [ ] `/richi net` 内网接入 + mahjong_bridge.py 镜像接管
- [ ] 控制面板（大厅管理界面右键）开关接管
- [ ] 观战过滤同步、客户端设置实时生效（含 JSON 配置持久化）
- [ ] AI 对局（`/richi mahjong npc join`）决策正常
- [ ] 段位积分记录与查询
