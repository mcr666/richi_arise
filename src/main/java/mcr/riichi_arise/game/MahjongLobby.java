package mcr.riichi_arise.game;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import mcr.riichi_arise.block.FengPanBlock;
import mcr.riichi_arise.game.riichi.RiichiBot;
import mcr.riichi_arise.game.riichi.RiichiGame;
import mcr.riichi_arise.network.MahjongLobbyPayloads;

/**
 * 麻雀大厅（服务端行为拥有者）：等待队列交互、AI 座位预约、开局分配、队列悬浮文本、状态广播。
 * 非潜行右击风盘 = 加入/退出等待队列；潜行右击 = 打开管理界面（GUI 走 Action 包）。
 * 队列人数 + 预约 AI 满 4 自动开局；管理员（2 级权限）或队首可随时开局（空位自动补 AI）。
 */
public final class MahjongLobby {
	private MahjongLobby() {
	}

	/** 队列悬浮文本：桌心上方格数 */
	private static final double QUEUE_HEIGHT = 1.0;

	// ==================================================================
	// 入口
	// ==================================================================

	/** C→S 动作分发（MahjongLobbyPayloads 调用；管理界面与队列交互共用） */
	public static void handleAction(ServerPlayer sp, BlockPos origin, int action, int extra) {
		handleAction(sp, origin, action, extra, "");
	}

	/** C→S 动作分发（含可选文本；text 仅 ACT_SET_AVATAR_SEAT 用 = 角色 id，空 = 旧协议角色下标） */
	public static void handleAction(ServerPlayer sp, BlockPos origin, int action, int extra, String text) {
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null)
			return;
		switch (action) {
			case MahjongLobbyPayloads.ACT_JOIN_QUEUE, MahjongLobbyPayloads.ACT_LEAVE_QUEUE ->
				toggleQueue(sp, origin);
			case MahjongLobbyPayloads.ACT_START -> tryStart(sp, origin, st);
			case MahjongLobbyPayloads.ACT_ADD_AI -> {
				if (canManage(sp))
					setReservedAI(sp, origin, st, extra, true);
			}
			case MahjongLobbyPayloads.ACT_REMOVE_AI -> {
				if (canManage(sp))
					setReservedAI(sp, origin, st, extra, false);
			}
			case MahjongLobbyPayloads.ACT_SET_TYPE -> {
				// 对局设置等待/终局未清理阶段可改（对局中不可调整，避免结算期改规则）
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING && extra >= 0 && extra <= 2) {
					st.gameType = extra;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_THINK -> {
				// 思考时间档位切换（等待/终局未清理）：extra = 档位索引
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING
						&& extra >= 0 && extra < RichiTableState.THINK_PRESETS.length) {
					st.thinkIdx = extra;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_SPEED -> {
				// AI 打牌速度档（等待/终局未清理）：extra = 0 快 / 1 中 / 2 慢
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING
						&& extra >= 0 && extra < RichiTableState.AI_SPEED_MUL.length) {
					st.aiSpeedIdx = extra;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
		case MahjongLobbyPayloads.ACT_SET_PLAYERS -> {
				// 对局人数切换（等待/终局未清理）：extra = 3 / 4；队列人数超出目标人数时拒绝切换
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING
						&& (extra == 3 || extra == 4) && extra != st.playerCount) {
					if (st.queue.size() > extra) {
						sp.sendOverlayMessage(Component.translatable(
								"message.riichi_arise.lobby_players_busy", st.queue.size(), extra));
					} else {
						st.playerCount = extra;
						if (extra == 3) {
							// 三人模式：第 4 席（座位 4 / 北家）不再存在——清掉该席 AI 预约与形象，
							// 广播时 syncAiMarkers 会按 playerCount 移除该席 AI 代理实体（"踢出 AI"）
							st.reservedAI[3] = false;
							st.aiAvatarModes[3] = "";
							st.aiSeatModes[3] = "";
						}
						saveSettings(sp, origin, st);
					}
					broadcastSync(sp.level(), origin, st);
				}
			}
		case MahjongLobbyPayloads.ACT_SET_ROOM -> {
				// 房间类型切换（等待/终局未清理）：extra = 0 铁之间 / 1 玻璃之间 / 2 紫水晶之间 / 3 钻石之间 / 4 青金石之间 / 5 混沌之间 / 6 宝牌双刃（开局时生效）
				// 对局进行中切换：只提示不改配置，并照常下发原值（房间按钮回到当前实际类型）
				if (canManage(sp) && (extra == RichiTableState.ROOM_TIE || extra == RichiTableState.ROOM_GLASS
						|| extra == RichiTableState.ROOM_AMETHYST || extra == RichiTableState.ROOM_DIAMOND
						|| extra == RichiTableState.ROOM_LAZURITE || extra == RichiTableState.ROOM_CHAOS
						|| extra == RichiTableState.ROOM_DUALBLADE)) {
					if (st.phase != RichiTableState.PHASE_PLAYING) {
						st.roomType = extra;
						saveSettings(sp, origin, st);
					} else {
						sp.sendOverlayMessage(Component.translatable("message.riichi_arise.room_locked"));
					}
					broadcastSync(sp.level(), origin, st);
				}
			}
		case MahjongLobbyPayloads.ACT_SET_CHAOS_MASK -> {
				// 混沌之间纳入规则：extra = 1 透明 / 2 紫水晶 / 4 钻石 / 8 青金石（位或，开局时生效）
				if (canManage(sp)) {
					if (st.phase != RichiTableState.PHASE_PLAYING) {
						st.chaosMask = extra & RichiTableState.CHAOS_ALL;
						saveSettings(sp, origin, st);
					} else {
						sp.sendOverlayMessage(Component.translatable("message.riichi_arise.room_locked"));
					}
					broadcastSync(sp.level(), origin, st);
				}
			}
		case MahjongLobbyPayloads.ACT_CLEAR -> {
				// 终局后可用：彻底清掉牌面实体与 AI 形象（假玩家/盔甲架），桌面回到空白等待状态
				if (canManage(sp) && st.phase == RichiTableState.PHASE_FINISHED) {
					ServerLevel level = sp.level();
					RichiTableState fresh = RichiTableManager.reset(level, origin); // 清实体 + 删对局
					FengPanBlock.setGameActive(level, origin, false); // 保险：无论此前 game_active 状态，清桌后风盘必恢复占位模型
					java.util.Arrays.fill(fresh.reservedAI, false); // AI 预约席一并清空
					RichiTableSync.broadcastGone(level, origin); // 客户端清掉牌面 + AI 假玩家/盔甲架
					// 解除所有参牌者（女仆）钉位：清桌后实体不再定住（保留排队资格，下一局开局重新入座）
					for (String uid : fresh.npcUuids) {
						net.minecraft.world.entity.Entity e = level.getEntity(java.util.UUID.fromString(uid));
						MahjongParticipant p = e == null ? null : MahjongParticipantRegistry.of(e);
						if (p != null)
							p.unpin();
					}
					broadcastSync(level, origin, fresh);
					sp.sendOverlayMessage(Component.translatable("message.riichi_arise.clear_done"));
				}
			}
			case MahjongLobbyPayloads.ACT_VOTE_END -> {
				// 对局中投票结束对局：人类座位投票，全员同意 → 强制终局；管理员可直接强制结束（纯 AI 局无人可投票）
				if (st.phase == RichiTableState.PHASE_PLAYING) {
					if (canManage(sp)) {
						RiichiGame g = RichiTableManager.getGame(origin);
						if (g != null)
							g.forceEnd();
						else
							broadcastSync(sp.level(), origin, st);
					} else {
						int seat = seatIndexOf(st, sp);
						if (seat < 0) {
							// 座位已被 AI 接管（断线/换维度/被踢）：原真人玩家重连后仍按开局快照找到席位投票
							String uuid = sp.getUUID().toString();
							for (int i = 0; i < 4; i++)
								if (uuid.equals(st.humanPlayers[i])) {
									seat = i;
									break;
								}
						}
						if (seat >= 0 && !st.endVotes[seat]) {
							st.endVotes[seat] = true;
							// 全员同意 = 开局时所有真人席位均已投票（AI 席不参与；
							// 席位中途被 AI 接管不豁免，须原玩家本人回来投票，避免两人局一人投票即通过）
							boolean all = true;
							for (int i = 0; i < 4; i++)
								if (st.humanPlayers[i] != null && !st.endVotes[i])
									all = false;
							if (all) {
								RiichiGame g = RichiTableManager.getGame(origin);
								if (g != null)
									g.forceEnd();
								else
									broadcastSync(sp.level(), origin, st);
							} else
								broadcastSync(sp.level(), origin, st);
						}
					}
				}
			}
			case MahjongLobbyPayloads.ACT_SET_AVATAR_SEAT -> {
				// 双格式：text 非空 = 新格式（extra 低 16 位忽略，text = 角色 id）；否则旧格式「座位<<16 | 内置角色下标」。
				// 越界/非法 = 还原为默认角色；等待/终局阶段均可
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING) {
					int seat = extra >> 16;
					if (seat >= 0 && seat <= 3) {
						st.aiAvatarModes[seat] = mcr.riichi_arise.game.riichi.AiCharacters
								.resolveSeatAvatar(extra, text);
						st.avatarsDirty = true; // 角色变化：下次广播时重新解析
						saveSettings(sp, origin, st);
						broadcastSync(sp.level(), origin, st);
					}
				}
			}
			case MahjongLobbyPayloads.ACT_SET_OPEN -> {
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING) {
					st.openHand = extra == 1;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_TOBI -> {
				// 击飞：有人点数 < 0 立即终局（默认开）
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING) {
					st.tobi = extra == 1;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_KUIKAE -> {
				// 食替：吃/碰后当巡不能打出所鸣的同一张牌（默认关）
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING) {
					st.kuikae = extra == 1;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_SWAP -> {
				// 换牌开关：青金石之间每局开始时选三张牌互换的环节（默认开）
				if (canManage(sp) && st.phase != RichiTableState.PHASE_PLAYING) {
					st.swap = extra == 1;
					saveSettings(sp, origin, st);
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_SET_AOTENJOU -> {
				// 青天井开关：开启后和牌按日麻青天井规则计分（默认关；开局时生效，对局中不可改）
				if (canManage(sp)) {
					if (st.phase != RichiTableState.PHASE_PLAYING) {
						st.aotenjou = extra == 1;
						saveSettings(sp, origin, st);
					} else {
						sp.sendOverlayMessage(Component.translatable("message.riichi_arise.room_locked"));
					}
					broadcastSync(sp.level(), origin, st);
				}
			}
			case MahjongLobbyPayloads.ACT_KICK -> {
				if (canManage(sp))
					kick(sp, origin, st, extra);
			}
			case MahjongLobbyPayloads.ACT_TAKEOVER_ON -> {
				// 雀魂连接控制面板：开始连接 → 开启内网端口并由外部接管该桌
				if (canManage(sp)) {
					String err = mcr.riichi_arise.net.RichiNetManager.takeover(sp.level().getServer(),
							origin, mcr.riichi_arise.net.RichiNetConfig.SOURCE_CLIENT);
					if (err != null)
						sp.sendOverlayMessage(Component.literal("§c<雀魂连接>§r " + err));
					pushNetState(sp, origin);
				}
			}
			case MahjongLobbyPayloads.ACT_TAKEOVER_OFF -> {
				// 控制面板内手动关闭：解除接管，该桌恢复常规交互
				if (canManage(sp)) {
					mcr.riichi_arise.net.RichiNetManager.release(origin);
					pushNetState(sp, origin);
				}
			}
			case MahjongLobbyPayloads.ACT_TAKEOVER_STATUS -> {
				// 控制面板打开时拉一次状态（面板渲染依赖 NetState）
				pushNetState(sp, origin);
			}
		}
	}

	/** 推一包雀魂连接状态给指定玩家（控制面板渲染用） */
	public static void pushNetState(ServerPlayer sp, BlockPos origin) {
		RichiTableState.NetStatus st = mcr.riichi_arise.net.RichiNetManager.status(origin);
		mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(sp,
				new MahjongLobbyPayloads.NetStateMessage(origin.asLong(),
						new MahjongLobbyPayloads.NetState(st.port(), st.running(), st.connections(),
								st.linked(), st.takeover(), st.source(), st.phase())));
	}

	/** 非潜行右击风盘：加入/退出等待队列（对局中提示等待） */
	public static void toggleQueue(ServerPlayer sp, BlockPos origin) {
		ServerLevel level = sp.level();
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null || !(level.getBlockState(origin).getBlock() instanceof FengPanBlock))
			return;
		if (st.externalTakeover) {
			// 外部接管期间：本桌交互统一由连接控制面板管理，不接受排队
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby_takeover"));
			return;
		}
		if (st.phase == RichiTableState.PHASE_PLAYING) {
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby_in_game"));
			return;
		}
		if (st.phase == RichiTableState.PHASE_FINISHED) {
			// 终局后桌面保留（不自动清空），排队仍可继续
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby.finished"));
		}
		String uuid = sp.getUUID().toString();
		if (st.queue.contains(uuid)) {
			st.queue.remove(uuid);
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.queue_left"));
		} else {
			// 座位满且有待约 AI：踢出一个 AI 预约，给该玩家腾位；仍满则请出队内 NPC（可被移出）
			if (st.queue.size() + aiCount(st.reservedAI) >= st.playerCount) {
				int freed = -1;
				for (int seat = 0; seat < 4 && freed < 0; seat++)
					if (st.reservedAI[seat])
						freed = seat;
				if (freed >= 0) {
					st.reservedAI[freed] = false;
					sp.sendOverlayMessage(Component.translatable("message.riichi_arise.queue_ai_freed"));
				} else {
					for (String q : new ArrayList<>(st.queue))
						if (st.npcUuids.contains(q)) {
							st.queue.remove(q);
							Entity e = level.getEntity(java.util.UUID.fromString(q));
							MahjongParticipant p = e == null ? null : MahjongParticipantRegistry.of(e);
							if (p != null)
								p.unpin();
							sp.sendOverlayMessage(Component.literal("§6<幻星麻雀>§r 已请出等候队列中的参牌者"));
							break;
						}
				}
			}
			st.queue.add(uuid);
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.queue_joined", st.queue.size(), st.playerCount));
		}
		updateQueueDisplay(level, origin, st);
		broadcastSync(level, origin, st);
		// 入队不再自动开局：由管理界面「开始对局」按钮（ACT_START）手动启动
	}

	/**
	 * 右击风盘（无论是否潜行）：请求客户端打开管理界面，并先推一包当前大厅状态（界面打开即有数据渲染）。
	 * 该桌已被雀魂连接接管时改推连接控制面板状态，客户端据此直接打开控制面板（不打开大厅管理界面）。
	 */
	public static void openLobby(ServerPlayer sp, BlockPos origin) {
		ServerLevel level = sp.level();
		RichiTableState st = RichiTableManager.get(origin);
		if (st != null)
			broadcastSync(level, origin, st); // 界面加载依赖 SyncMessage；此前仅潜行路径路过 toggleQueue 才有广播
		// 无论是否接管都推一次连接状态：客户端据 takeover 决定打开大厅管理界面还是连接控制面板
		pushNetState(sp, origin);
		mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(sp,
				new MahjongLobbyPayloads.OpenMessage(origin.asLong()));
	}

	// ==================================================================
	// 开局
	// ==================================================================

	private static int aiCount(boolean[] flags) {
		int n = 0;
		for (boolean b : flags)
			if (b)
				n++;
		return n;
	}

	/** 手动开局：管理员（2 级权限）或队首；空位自动补 AI。终局未清桌也可直接重开（重开会重置点数/本场） */
	private static void tryStart(ServerPlayer sp, BlockPos origin, RichiTableState st) {
		if (st.phase == RichiTableState.PHASE_PLAYING)
			return;
		boolean isHead = !st.queue.isEmpty() && st.queue.get(0).equals(sp.getUUID().toString());
		if (!canManage(sp) && !isHead) {
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby_no_perm"));
			return;
		}
		startGame(sp.level(), origin, st);
	}

		/**
		 * 开局：预约 AI 与队列玩家**随机洗牌**后依次入座 1-4 号位（不按排队顺序，每局随机），
		 * 清队列与悬浮文本，创建 RiichiGame 发牌，并把玩家传送到对应座位上。
		 */
		public static void startGame(ServerLevel level, BlockPos origin, RichiTableState st) {
				if (st.phase == RichiTableState.PHASE_PLAYING)
					return;
			// 开局前自动清桌一次：清掉上一场残影/残留交互实体与延迟任务（对局结束、风盘被挖后遗留）
			mcr.riichi_arise.MahjongTicker.cancel(origin); // 只清残留任务
			st.phase = RichiTableState.PHASE_WAITING; // 客户端按等待快照清掉桌面残影
			FengPanBlock.clearDisplaysAt(level, origin);
			RichiTableSync.broadcast(level, origin);
				record Entry(String uuid, boolean ai, String avatarMode) {
				}
				java.util.List<Entry> entries = new ArrayList<>();
				for (int seat = 0; seat < 4; seat++)
					if (st.reservedAI[seat])
						entries.add(new Entry(RiichiBot.aiUuid(seat), true, st.aiAvatarModes[seat]));
				for (String uuid : st.queue)
					entries.add(new Entry(uuid, st.npcUuids.contains(uuid), null)); // NPC/女仆排队视作 AI 座位，但不带角色形象
			// 每局随机洗牌入座：洗 4 个座位号，把入场者放进随机座位（避免单人/少人时永远坐东=庄家，也不按排队顺序）；
			// 空位再补 AI。RandomSource 不兼容 Collections.shuffle，手写 Fisher-Yates。
			// 剧本牌局（临时）：不洗座位——预约 AI 0/1/2 坐東南西、玩家坐北（三家先立直、玩家最后摸牌）
			int[] seatOrder = { 0, 1, 2, 3 };
			if (st.film == null) {
				// 洗牌域只取前 playerCount 个座位（三麻不使用座位 3，防止入场者被洗到空置席）
				int sc = Math.min(st.playerCount, seatOrder.length);
				for (int i = sc - 1; i > 0; i--) {
					int j = level.getRandom().nextInt(i + 1);
					int t = seatOrder[i];
					seatOrder[i] = seatOrder[j];
					seatOrder[j] = t;
				}
			}
			java.util.Arrays.fill(st.players, null);
			java.util.Arrays.fill(st.humanPlayers, null); // 本局真人席位快照：投票结束按此要求全员投票
			java.util.Arrays.fill(st.aiSeat, false);
			java.util.Arrays.fill(st.aiSeatModes, ""); // 本局座位角色：按洗牌结果重新写入（不改预约设置 aiAvatarModes）
			int n = Math.min(entries.size(), st.playerCount);
			for (int i = 0; i < n; i++) {
				int seat = seatOrder[i];
				Entry en = entries.get(i);
				// AI 座位 uuid 随实际座位生成（AI 名按座位显示）；NPC/女仆排队座位直接存实体 uuid，
				// 供 pinNpcSeats 钉位与 endGame 终局回归定位真实实体
				if (en.ai() && !st.npcUuids.contains(en.uuid()))
					st.players[seat] = RiichiBot.aiUuid(seat);
				else
					st.players[seat] = en.uuid();
				st.aiSeat[seat] = en.ai();
				// 真人席位快照（NPC/女仆与 AI 席不参与投票）
				if (!en.ai())
					st.humanPlayers[seat] = en.uuid();
				// 角色形象跟着 AI 本人换座位（洗牌后若仍按原座位取角色，新座位会掉成默认角色、原座位角色凭空消失）
				if (en.ai() && en.avatarMode() != null)
					st.aiSeatModes[seat] = en.avatarMode();
			}
			st.gamesStarted++;
		// 空位补 AI（三麻只补到座位 2：座位 3 为空置席，players[3] 保持 null）
		for (int seat = 0; seat < st.playerCount; seat++) {
			if (st.players[seat] == null) {
				st.players[seat] = RiichiBot.aiUuid(seat);
				st.aiSeat[seat] = true;
			}
		}
		st.queue.clear();
		java.util.Arrays.fill(st.endVotes, false);
		// 开局此刻才确定"随机"形象：按对局中语义重解析（stand 占位 → 具体形态）
		st.phase = RichiTableState.PHASE_PLAYING;
		st.avatarsDirty = true;
		FengPanBlock.resolveAvatars(level, st);
		st.avatarsDirty = false; // 开局已解析完毕：终局时不要重算（重算会换随机名/皮肤 UUID，客户端据此重建假玩家 → 形象突然位移）
		st.honba = 0;
		// 开局点数重置：空座 0，参战座位按人数取起始点（三麻 35000 / 四麻 25000；青天井三麻 100000 / 四麻 75000）
		java.util.Arrays.fill(st.points, 0);
		for (int seat = 0; seat < st.playerCount; seat++)
			st.points[seat] = RichiTableState.startPoints(st.playerCount, st.aotenjou);
		java.util.Arrays.fill(st.riichiSticks, 0);
		java.util.Arrays.fill(st.riichiRiverIdx, -1);
		java.util.Arrays.fill(st.handsExposed, RichiTableState.HAND_STAND);
		// 套用思考时间档位：{每巡时限秒, 读秒秒} → tick
		st.turnLimit = RichiTableState.THINK_PRESETS[st.thinkIdx][0] * 20;
		for (int i = 0; i < 4; i++)
			st.longBank[i] = RichiTableState.THINK_PRESETS[st.thinkIdx][1] * 20;
		// 锁定本局房间类型：此后大厅 roomType 只影响下一局，终局残影始终按本局类型渲染
		st.gameRoomType = st.roomType;
		st.gameChaosMask = st.chaosMask;
		st.gameAotenjou = st.aotenjou;
		RiichiGame game = new RiichiGame(level, origin, st);
		RichiTableManager.setGame(origin, game);
		clearQueueDisplay(level, origin);
		game.deal();
		teleportSeats(level, origin, st);
		pinNpcSeats(level, origin, st);
		broadcastSync(level, origin, st);
	}

	/** 对局中的参牌者座位：把真实参牌者实体钉在座位站位（面向桌心），取代客户端假玩家形象 */
	private static void pinNpcSeats(ServerLevel level, BlockPos origin, RichiTableState st) {
		for (int seat = 0; seat < 4; seat++) {
			String uuid = st.players[seat];
			if (uuid == null || !st.npcUuids.contains(uuid))
				continue;
			Entity e = level.getEntity(java.util.UUID.fromString(uuid));
			MahjongParticipant p = e == null ? null : MahjongParticipantRegistry.of(e);
			if (p == null)
				continue;
			Vec3 pos = FengPanBlock.seatStandPos(level, origin, seat);
			Vec3 center = FengPanBlock.tableCenter(level, origin);
			float yaw = (float) Math.toDegrees(Math.atan2(-(center.x - pos.x), center.z - pos.z));
			p.pinForGame(pos, yaw); // 对局钉定：面向桌心，不注视玩家
		}
	}

	// ==================================================================
	// 参牌者（NPC / 女仆等）参战
	// ==================================================================

	/** 参牌者加入指定桌等候队列（/murmol npc join 与右键确认调用；距离与实体校验在调用侧）。
	 *  经 {@link MahjongParticipantRegistry} 把实体解析为参牌者，解析不到则拒绝。
	 *  每桌参牌者上限 {@link RichiTableState#MAX_NPC_SEATS}（放开多女仆）；占据方式与玩家相同（队列 UUID）；
	 *  满员时顶替 AI 预约或队内参牌者（可被移出）。 */
	public static boolean npcJoinTable(ServerLevel level, Entity npc, BlockPos origin) {
		MahjongParticipant p = MahjongParticipantRegistry.of(npc);
		if (p == null)
			return false;
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null || !(level.getBlockState(origin).getBlock() instanceof FengPanBlock)
				|| st.phase == RichiTableState.PHASE_PLAYING || st.queue.contains(npc.getStringUUID())
				|| st.npcUuids.size() >= RichiTableState.MAX_NPC_SEATS)
			return false;
		String uuid = npc.getStringUUID();
		if (st.queue.size() + aiCount(st.reservedAI) >= st.playerCount) {
			int freed = -1;
			for (int seat = 0; seat < 4 && freed < 0; seat++)
				if (st.reservedAI[seat])
					freed = seat;
			if (freed >= 0) {
				st.reservedAI[freed] = false;
			} else {
				// 满队：顶替队内另一名参牌者
				for (String q : new ArrayList<>(st.queue))
					if (st.npcUuids.contains(q)) {
						st.queue.remove(q);
						Entity other = level.getEntity(java.util.UUID.fromString(q));
						MahjongParticipant otherP = other == null ? null : MahjongParticipantRegistry.of(other);
						if (otherP != null)
							otherP.unpin();
						break;
					}
				if (!st.npcUuids.contains(uuid) && st.queue.size() + aiCount(st.reservedAI) >= st.playerCount)
					return false;
			}
		}
		st.queue.add(uuid);
		st.npcUuids.add(uuid);
		p.setQueuedTable(origin.asLong());
		p.pinWaiting(npc.position(), npc.getYRot()); // 等候期间原地停驻
		updateQueueDisplay(level, origin, st);
		broadcastSync(level, origin, st);
		return true;
	}

	/** 参牌者退出队列/牌局（右键再点或队列被顶替）：清桌状态并解除钉定 */
	public static void leaveNpc(ServerLevel level, Entity npc) {
		String uuid = npc.getStringUUID();
		for (BlockPos origin : RichiTableManager.originsIn(level)) {
			RichiTableState st = RichiTableManager.get(origin);
			if (st == null)
				continue;
			boolean dirty = false;
			if (st.queue.remove(uuid))
				dirty = true;
			for (int seat = 0; seat < 4; seat++)
				if (uuid.equals(st.players[seat])) {
					st.players[seat] = null;
					dirty = true;
				}
			if (st.npcUuids.remove(uuid))
				dirty = true;
			if (dirty) {
				updateQueueDisplay(level, origin, st);
				broadcastSync(level, origin, st);
			}
		}
		MahjongParticipant p = MahjongParticipantRegistry.of(npc);
		if (p != null) {
			p.unpin();
			p.setQueuedTable(-1); // 退出牌桌后重置排队标记，避免参牌行为误判为"仍在队列"而假死不再入队
		}
	}

	// ==================================================================
	// 外部程序（net 端口接入）玩家
	// ==================================================================

	/**
	 * 整桌投影接入（牌谱播放器模式）：外部对局（如雀魂转播）接管整张牌桌，四家全部改由外部快照驱动。
	 * 对局中 → 原地接管；等待/终局 → 直接开一局"外部投影局"（无需本地开局，桌面即自动播放器）。
	 * 会话坐在首个座位。
	 */
	public static boolean externalJoinAll(ServerLevel level, BlockPos origin, String uuid, String name) {
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null)
			return false;
		if (st.phase == RichiTableState.PHASE_PLAYING) {
			st.mirrorAll = true;
			for (int s = 0; s < st.playerCount; s++) {
				if (st.npcUuids.contains(st.players[s]))
					continue; // Murmol NPC 等实体参牌者保持不动（只投影牌面）
				st.aiSeat[s] = false;
			}
		} else {
			// 等待/终局：开一局"投影局"——四席为 AI 占位（名字由外部快照覆盖），mirrorAll 下不发牌、不摸打
			if (st.phase == RichiTableState.PHASE_FINISHED)
				RichiTableManager.reset(level, origin); // 清上局残影与对局
			RichiTableState st2 = RichiTableManager.getOrCreate(level, origin);
			st2.queue.clear();
			java.util.Arrays.fill(st2.endVotes, false);
			for (int s = 0; s < st2.playerCount; s++) {
				st2.players[s] = RiichiBot.aiUuid(s);
				st2.aiSeat[s] = true;
				st2.humanPlayers[s] = null;
			}
			st2.honba = 0;
			java.util.Arrays.fill(st2.points, 0);
			for (int seat = 0; seat < st2.playerCount; seat++)
				st2.points[seat] = RichiTableState.startPoints(st2.playerCount, st2.aotenjou);
			java.util.Arrays.fill(st2.riichiSticks, 0);
			java.util.Arrays.fill(st2.riichiRiverIdx, -1);
			java.util.Arrays.fill(st2.handsExposed, RichiTableState.HAND_STAND);
			st2.gameRoomType = st2.roomType;
			st2.gameChaosMask = st2.chaosMask;
			st2.gameAotenjou = st2.aotenjou;
			st2.mirrorAll = true; // 必须先置位：new RiichiGame → deal → resetHand 据此跳过本地发牌
			RiichiGame game = new RiichiGame(level, origin, st2);
			RichiTableManager.setGame(origin, game);
			clearQueueDisplay(level, origin);
			game.deal();
			broadcastSync(level, origin, st2);
		}
		st = RichiTableManager.get(origin);
		st.players[0] = uuid;
		st.externalUuids.add(uuid);
		st.mirrorUuids.add(uuid);
		st.externalNames.put(uuid, name);
		RichiTableManager.markDirty(origin);
		return true;
	}

	/**
	 * 镜面中途接入：把外部程序直接接管到进行中对局的一个"可投影"座位。
	 * 优先空座位（含已离桌的真人座位），其次未预约的 AI 座位（改为无 ServerPlayer 的外部座位）。
	 * 接管后该座位由外部牌谱全权投影（手牌/牌河/副露），无玩家输入。
	 */
	public static boolean externalJoinPlaying(ServerLevel level, BlockPos origin, String uuid, String name) {
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null || st.phase != RichiTableState.PHASE_PLAYING)
			return false;
		int seat = -1;
		for (int s = 0; s < st.playerCount && seat < 0; s++)
			if (st.players[s] == null)
				seat = s;
		if (seat < 0)
			for (int s = 0; s < st.playerCount; s++) {
				String u = st.players[s];
				if (u != null && u.equals(RiichiBot.aiUuid(s)) && !st.npcUuids.contains(u)) {
					seat = s;
					break;
				}
			}
		if (seat < 0)
			return false;
		st.players[seat] = uuid;
		st.aiSeat[seat] = false;
		st.externalUuids.add(uuid);
		st.mirrorUuids.add(uuid);
		st.externalNames.put(uuid, name);
		RichiTableManager.markDirty(origin);
		return true;
	}

	/**
	 * 外部程序玩家加入指定桌等候队列（net 层 join 调用；无 ServerPlayer/实体）。
	 */
	public static boolean externalJoinTable(ServerLevel level, BlockPos origin, String uuid, String name) {
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null || !(level.getBlockState(origin).getBlock() instanceof FengPanBlock)
				|| st.phase == RichiTableState.PHASE_PLAYING || st.queue.contains(uuid)
				|| st.externalUuids.contains(uuid))
			return false;
		if (st.queue.size() + aiCount(st.reservedAI) >= st.playerCount) {
			int freed = -1;
			for (int seat = 0; seat < 4 && freed < 0; seat++)
				if (st.reservedAI[seat])
					freed = seat;
			if (freed >= 0) {
				st.reservedAI[freed] = false;
			} else {
				for (String q : new ArrayList<>(st.queue))
					if (st.npcUuids.contains(q)) {
						st.queue.remove(q);
						Entity e = level.getEntity(java.util.UUID.fromString(q));
						MahjongParticipant p = e == null ? null : MahjongParticipantRegistry.of(e);
						if (p != null)
							p.unpin();
						break;
					}
				if (st.queue.size() + aiCount(st.reservedAI) >= st.playerCount)
					return false;
			}
		}
		st.queue.add(uuid);
		st.externalUuids.add(uuid);
		st.externalNames.put(uuid, name);
		updateQueueDisplay(level, origin, st);
		broadcastSync(level, origin, st);
		return true;
	}

	/** 外部程序玩家离开牌局/队列（net 层断开或 leave 调用）：对局中座位由 AI 接管，等待阶段清空座位 */
	public static void externalLeaveTable(ServerLevel level, BlockPos origin, String uuid) {
		RichiTableState st = RichiTableManager.get(origin);
		if (st == null)
			return;
		boolean dirty = st.queue.remove(uuid);
		st.externalUuids.remove(uuid);
		st.externalNames.remove(uuid);
		for (int seat = 0; seat < 4; seat++) {
			if (!uuid.equals(st.players[seat]))
				continue;
			if (st.phase == RichiTableState.PHASE_PLAYING && !st.aiSeat[seat]) {
				var game = RichiTableManager.getGame(origin);
				if (game != null)
					game.makeAI(seat); // 对局中断开：座位由 AI 接管
			} else if (st.phase != RichiTableState.PHASE_PLAYING) {
				st.players[seat] = null;
			}
			dirty = true;
		}
		if (dirty) {
			updateQueueDisplay(level, origin, st);
			broadcastSync(level, origin, st);
		}
	}

	// ==================================================================
	// 服务端 Marker 代理：每个 AI 座位一个 Marker 实体，可被选择器选中/tp
	// ==================================================================

	/** 同步 AI 座位的服务端 Marker：广播时调用，保证 Marker 生命周期与座位状态一致 */
	private static void syncAiMarkers(ServerLevel level, BlockPos origin, RichiTableState st) {
		// 先移除不再需要的 Marker（座位不再是 AI 或实体已消失）
		for (int seat = 0; seat < 4; seat++) {
			java.util.UUID markerUuid = st.aiMarkerUuids.get(seat);
			if (markerUuid == null)
				continue;
			net.minecraft.world.entity.Entity e = level.getEntity(markerUuid);
			boolean needMarker = needsAiMarker(st, seat);
			if (!needMarker || e == null || e.isRemoved()) {
				if (e != null && !e.isRemoved())
					e.discard();
				st.aiMarkerUuids.remove(seat);
			} else {
				// 更新名字（形象变化后重算）
				String expectedName = RiichiBot.seatDisplayName(st, seat);
				String curName = e.getCustomName() != null ? e.getCustomName().getString() : "";
				if (!expectedName.equals(curName))
					e.setCustomName(net.minecraft.network.chat.Component.literal(expectedName));
			}
		}
		// 为需要但缺失的座位创建 Marker
		for (int seat = 0; seat < 4; seat++) {
			if (!needsAiMarker(st, seat))
				continue;
			if (st.aiMarkerUuids.containsKey(seat))
				continue;
			double x, y, z;
			if (st.phase == RichiTableState.PHASE_PLAYING) {
				Vec3 p = FengPanBlock.seatStandPos(level, origin, seat);
				x = p.x;
				y = p.y;
				z = p.z;
			} else {
				// 等待/终局阶段：固定随机位置（基于 origin+seat 的确定性随机），与客户端随机站位大致对齐
				Vec3 center = FengPanBlock.tableCenter(level, origin);
				java.util.Random r = new java.util.Random(origin.asLong() * 31L + seat);
				double ang = r.nextDouble() * Math.PI * 2;
				double rad = 1.75 + r.nextDouble() * 1.4;
				x = center.x + Math.cos(ang) * rad;
				y = origin.getY();
				z = center.z + Math.sin(ang) * rad;
			}
			net.minecraft.world.entity.Marker marker = new net.minecraft.world.entity.Marker(
					net.minecraft.world.entity.EntityTypes.MARKER, level);
			marker.snapTo(x, y, z);
			marker.setCustomName(net.minecraft.network.chat.Component.literal(RiichiBot.seatDisplayName(st, seat)));
			marker.setCustomNameVisible(true);
			marker.addTag("richi_ai_marker");
			level.addFreshEntity(marker);
			st.aiMarkerUuids.put(seat, marker.getUUID());
		}
	}

	/** 某座位是否需要 AI Marker：对局中/终局按本局 aiSeat（参牌者除外）；等待阶段按下一局预约。
	 *  终局不能按预约判定——预约席是洗牌前的座位号，会在人类座位上多出名字标记。 */
	private static boolean needsAiMarker(RichiTableState st, int seat) {
		if (seat >= st.playerCount)
			return false; // 三麻没有座位 3：该席 AI 代理实体一并移除（切换人数时"踢出 AI"）
		if (st.phase == RichiTableState.PHASE_PLAYING) {
			// 参牌者（女仆/NPC）座位：真实实体钉在座位，无需 AI Marker 代理
			if (st.players[seat] != null && st.npcUuids.contains(st.players[seat]))
				return false;
			return st.aiSeat[seat];
		}
		return st.aiSeat[seat] || (st.phase == RichiTableState.PHASE_WAITING && st.reservedAI[seat]);
	}

	/** 把四位玩家传送到对应座位外侧站位（面向桌心）：开局随机入座后与每局开始时调用 */
	public static void teleportSeats(ServerLevel level, BlockPos origin, RichiTableState st) {
		for (int seat = 0; seat < 4; seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p == null)
				continue;
			Vec3 pos = FengPanBlock.seatStandPos(level, origin, seat);
			Vec3 center = FengPanBlock.tableCenter(level, origin);
			float yaw = (float) Math.toDegrees(Math.atan2(-(center.x - pos.x), center.z - pos.z));
			p.teleportTo(level, pos.x, pos.y, pos.z, java.util.Set.of(), yaw, 0.0f, true);
		}
	}

	/** 玩家所在座位下标（未入座返回 -1） */
	private static int seatIndexOf(RichiTableState st, ServerPlayer sp) {
		String uuid = sp.getUUID().toString();
		for (int i = 0; i < 4; i++)
			if (uuid.equals(st.players[i]))
				return i;
		return -1;
	}

	// ==================================================================
	// 管理操作
	// ==================================================================

	/**
	 * AI 座位角色（管理界面右键菜单切换，顺序即菜单显示顺序，与
	 * {@link mcr.riichi_arise.game.riichi.AiCharacters#IDS} 一一对应）。
	 * 直接复用 AiCharacters 的 id 列表，避免两处维护。
	 */
	public static final String[] AVATAR_MODES = mcr.riichi_arise.game.riichi.AiCharacters.IDS;

	/** 管理权限：所有玩家均可修改对局设置（用户要求，26.4 移植调整） */
	public static boolean canManage(ServerPlayer sp) {
		return true;
	}

	/**
	 * 玩家设置自己的角色语音（C→S 经 VoiceSetMessage 到达）。
	 * 仅可设置自己的（无管理鉴权要求）；空串 = 关闭语音。校验角色 id 合法后
	 * 全局持久化（跨桌跟随），并广播玩家所在/附近各桌的 Sync，使他人可见其语音。
	 */
	public static void setVoice(ServerPlayer sp, String voiceId) {
		if (voiceId == null)
			voiceId = mcr.riichi_arise.network.VoicePayloads.NONE;
		if (!voiceId.isEmpty() && !mcr.riichi_arise.voice.VoiceCharacters.isValidId(voiceId))
			return; // 未知角色忽略
		ServerLevel level = sp.level();
		MahjongTableSavedData.get(level).setVoice(sp.getUUID().toString(), voiceId);
		for (BlockPos origin : RichiTableManager.originsIn(level)) {
			RichiTableState st = RichiTableManager.get(origin);
			if (st != null)
				broadcastSync(level, origin, st);
		}
		String name = voiceId.isEmpty() ? ""
				: mcr.riichi_arise.voice.VoiceCharacters.displayName(voiceId);
		sp.sendOverlayMessage(Component.translatable(voiceId.isEmpty()
				? "message.riichi_arise.voice_off" : "message.riichi_arise.voice_set", name));
	}

	/**
	 * 和牌特效（个人设定，0..8；0 = 关闭，1 = 随机，2..4 光环·星环·光柱，5..7 星陨·金阁·极光，8 = 默认）：
	 * 仅可设置自己的；全局持久化并广播各桌 Sync，使他人也按其设置看到和牌特效。
	 */
	public static void setWinEffect(ServerPlayer sp, int style) {
		if (style < 0 || style > 8)
			return;
		ServerLevel level = sp.level();
		MahjongTableSavedData.get(level).setWinEffect(sp.getUUID().toString(), style);
		for (BlockPos origin : RichiTableManager.originsIn(level)) {
			RichiTableState st = RichiTableManager.get(origin);
			if (st != null)
				broadcastSync(level, origin, st);
		}
	}

	/**
	 * 立直特效（个人设定，0..8：0 = 关闭 / 1 = 随机 / 2..4 光环·星环·光柱 / 5..7 星陨·金阁·极光 / 8 = 默认）：
	 * 仅可设置自己的；全局持久化并广播各桌 Sync，立直时由服务端按声明者设置向全桌发送特效通知。
	 */
	public static void setRiichiEffect(ServerPlayer sp, int style) {
		if (style < 0 || style > 8)
			return;
		ServerLevel level = sp.level();
		MahjongTableSavedData.get(level).setRiichiEffect(sp.getUUID().toString(), style);
		for (BlockPos origin : RichiTableManager.originsIn(level)) {
			RichiTableState st = RichiTableManager.get(origin);
			if (st != null)
				broadcastSync(level, origin, st);
		}
	}

	/**
	 * 玩家退出游戏或切换维度时自动退出牌局：
	 * 对局中座位由 AI 接管（makeAI），等待/结束阶段清空座位并移出队列。
	 */
	public static void handlePlayerLeave(net.minecraft.server.MinecraftServer server, String uuid) {
		for (net.minecraft.server.level.ServerLevel lvl : server.getAllLevels()) {
			for (BlockPos origin : RichiTableManager.originsIn(lvl)) {
				RichiTableState st = RichiTableManager.get(origin);
				if (st == null)
					continue;
				boolean dirty = false;
				if (st.queue.remove(uuid))
					dirty = true;
				for (int seat = 0; seat < 4; seat++) {
					if (!uuid.equals(st.players[seat]))
						continue;
					if (st.phase == RichiTableState.PHASE_PLAYING && !st.aiSeat[seat]) {
						var game = RichiTableManager.getGame(origin);
						if (game != null) {
							game.makeAI(seat);
							broadcastLeave(lvl, origin, st, seat);
						}
					} else if (st.phase != RichiTableState.PHASE_PLAYING) {
						st.players[seat] = null;
					}
					dirty = true;
				}
				if (dirty) {
					updateQueueDisplay(lvl, origin, st);
					broadcastSync(lvl, origin, st);
				}
			}
		}
	}

	/** 离席播报（对局四家） */
	private static void broadcastLeave(ServerLevel level, BlockPos origin, RichiTableState st, int seat) {
		String msg = Component.translatable("message.riichi_arise.player_left",
				new String[] { "東", "南", "西", "北" }[seat]).getString();
		for (int s = 0; s < 4; s++) {
			ServerPlayer p = st.playerOf(level, s);
			if (p != null)
				p.sendSystemMessage(Component.literal("§6<幻星麻雀>§r " + msg));
		}
	}

	/**
	 * 预约/取消 AI 座位（等待/终局阶段）。
	 * 座位已被队列玩家占据（非预约座位按序分配给排队玩家）时不能预约为 AI。
	 */
	private static void setReservedAI(ServerPlayer sp, BlockPos origin, RichiTableState st, int seat, boolean on) {
		if (st.phase == RichiTableState.PHASE_PLAYING || seat < 0 || seat > 3)
			return;
		if (on && seatTakenByQueue(st, seat)) {
			sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby_seat_taken", seatName(seat)));
			return;
		}
		st.reservedAI[seat] = on;
		st.avatarsDirty = true; // 预约变化：下次广播时重新解析形象
		saveSettings(sp, origin, st);
		broadcastSync(sp.level(), origin, st);
	}

	/** 设置变更后写入风盘持久化存档（记住该桌上一次的配置，服务器重启/清桌后仍保留） */
	private static void saveSettings(ServerPlayer sp, BlockPos origin, RichiTableState st) {
		MahjongTableSavedData.get(sp.level()).set(sp.level(), origin, st);
	}

	/** 该座位是否会由队列玩家入座：非预约座位按序分配队列玩家，序号 < 队列长度即被占据 */
	private static boolean seatTakenByQueue(RichiTableState st, int seat) {
		int idx = -1;
		for (int s = 0; s <= seat; s++)
			if (!st.reservedAI[s])
				idx++;
		return idx >= 0 && idx < st.queue.size();
	}

	/** 踢出：对局中该座位由 AI 接管；等待阶段无座位可踢（忽略） */
	private static void kick(ServerPlayer sp, BlockPos origin, RichiTableState st, int seat) {
		if (seat < 0 || seat > 3)
			return;
		if (st.phase == RichiTableState.PHASE_PLAYING) {
			RiichiGame game = RichiTableManager.getGame(origin);
			if (game != null && !st.aiSeat[seat]) {
				game.makeAI(seat);
				sp.sendOverlayMessage(Component.translatable("message.riichi_arise.lobby_kicked", seatName(seat)));
				broadcastSync(sp.level(), origin, st);
			}
		}
	}

	private static String seatName(int seat) {
		return new String[] { "東", "南", "西", "北" }[seat];
	}

	// ==================================================================
	// 队列悬浮文本（text_display，桌心上方 1 格，标签 richi_queue）
	// ==================================================================

	/** 等待期间悬浮提示：首行“等待中 n/4”，随后每行一名排队玩家；空队列显示加入提示；非等待阶段删除 */
	public static void updateQueueDisplay(ServerLevel level, BlockPos origin, RichiTableState st) {
		if (st.phase != RichiTableState.PHASE_WAITING) {
			clearQueueDisplay(level, origin);
			return;
		}
		StringBuilder text = new StringBuilder(
				Component.translatable("message.riichi_arise.queue_status", st.queue.size(), st.playerCount).getString());
		int reserved = 0;
		for (boolean b : st.reservedAI)
			if (b)
				reserved++;
		for (int i = 0; i < st.queue.size(); i++) {
			text.append('\n').append(playerName(level, st, st.queue.get(i)))
					.append("（座位 ").append(reserved + i + 1).append('）');
		}
		if (st.queue.isEmpty())
			text.append('\n')
					.append(Component.translatable("message.riichi_arise.queue_hint").getString());
		// 删旧重生（简单可靠；排队事件频率低）
		for (Entity e : level.getEntitiesOfClass(Entity.class, queueBox(origin),
				x -> x.entityTags().contains("richi_queue")))
			e.discard();
		Vec3 pos = FengPanBlock.tableCenter(level, origin).add(0, QUEUE_HEIGHT, 0);
		FengPanBlock.spawnTextDisplay(level, pos, "richi_queue", text.toString());
	}

	private static void clearQueueDisplay(ServerLevel level, BlockPos origin) {
		for (Entity e : level.getEntitiesOfClass(Entity.class, queueBox(origin),
				x -> x.entityTags().contains("richi_queue")))
			e.discard();
	}

	private static AABB queueBox(BlockPos origin) {
		return AABB.encapsulatingFullBlocks(origin, origin).inflate(6, 5, 6);
	}

	private static String playerName(ServerLevel level, RichiTableState pst, String uuid) {
		// 参牌者（NPC/女仆）直接显示其参牌者名（uuid 是生物实体 id，不可读）
		if (pst != null && pst.npcUuids.contains(uuid)) {
			Entity e = level.getEntity(java.util.UUID.fromString(uuid));
			MahjongParticipant p = e == null ? null : MahjongParticipantRegistry.of(e);
			return p != null ? p.participantName() : "NPC";
		}
		try {
			ServerPlayer p = level.getServer().getPlayerList().getPlayer(java.util.UUID.fromString(uuid));
			if (p != null)
				return p.getGameProfile().name();
		} catch (IllegalArgumentException ignored) {
		}
		return uuid.length() > 8 ? uuid.substring(0, 8) : uuid;
	}

	// ==================================================================
	// 状态广播（Sync 按收件人分别构造：canManage 因人而异）
	// ==================================================================

	public static void broadcastSync(ServerLevel level, BlockPos origin, RichiTableState st) {
		syncAiMarkers(level, origin, st);
		// 等待/终局阶段有预约 AI：解析形象（惰性，预约变化后自动重算）并广播桌面快照，
		// 客户端在大厅即可渲染 AI 假玩家（终局不点清理也能看到/调整下一局预约形象）
		if (st.phase != RichiTableState.PHASE_PLAYING) {
			if (st.avatarsDirty) {
				mcr.riichi_arise.block.FengPanBlock.resolveAvatars(level, st); // 仅预约/形象变化后解析一次
				st.avatarsDirty = false;
			}
			RichiTableSync.broadcast(level, origin);
		}
		AABB box = AABB.encapsulatingFullBlocks(origin, origin).inflate(24, 24, 24);
		List<ServerPlayer> nearby = level.getEntitiesOfClass(net.minecraft.server.level.ServerPlayer.class, box);
		// 座位名与 AI 标记
		String[] seatNames = new String[4];
		java.util.Arrays.fill(seatNames, ""); // 空座位必须给非 null（writeUtf(null) 会断连）
		int aiMask = 0;
		// 对局中显示实际入座玩家；等待/终局阶段显示下一局的预约与队列占位（终局未清桌也可管理）
		boolean playing = st.phase == RichiTableState.PHASE_PLAYING;
		for (int seat = 0; seat < 4; seat++) {
			if (playing) {
				boolean ai = st.aiSeat[seat];
				// 参牌者（女仆/NPC）座位优先显示其名字（aiSeat=true 但非 AI，不标 AI 徽章）
				if (st.players[seat] != null && st.npcUuids.contains(st.players[seat])) {
					seatNames[seat] = playerName(level, st, st.players[seat]);
				} else if (ai) {
					aiMask |= 1 << seat;
					seatNames[seat] = RiichiBot.aiName(seat);
				} else if (st.players[seat] != null) {
					seatNames[seat] = playerName(level, st, st.players[seat]);
				}
			} else {
				// 等待阶段：预约 AI 只占位（名字空串，aiMask 标记）
				if (st.reservedAI[seat])
					aiMask |= 1 << seat;
			}
		}
		// 等待阶段：队列玩家依次占入剩余空座位显示（仅占位，不改 st.players 真值）
		if (!playing) {
			int q = 0;
			for (int seat = 0; seat < 4 && q < st.queue.size(); seat++) {
				if (seatNames[seat].isEmpty() && !st.reservedAI[seat])
					seatNames[seat] = playerName(level, st, st.queue.get(q++));
			}
		}
		List<String> queueNames = new ArrayList<>();
		for (String uuid : st.queue)
			queueNames.add(playerName(level, st, uuid));
		int voteCount = 0;
		for (int i = 0; i < 4; i++)
			if (st.humanPlayers[i] != null && st.endVotes[i])
				voteCount++;
		// 各座位独立 AI 形象模式（空串 = 随机）
		List<String> seatModes = new ArrayList<>(4);
		for (int seat = 0; seat < 4; seat++) {
			String m = st.aiAvatarModes[seat];
			seatModes.add(m == null ? "" : m);
		}
		// 各座玩家的角色语音（人类 = 个人设置所选；AI = 其座位角色的内置语音；参牌 NPC 无）——对他人可见
		MahjongTableSavedData sd = MahjongTableSavedData.get(level);
		String[] seatVoices = new String[4];
		for (int seat = 0; seat < 4; seat++) {
			String voice = "";
			if (st.players[seat] != null && !st.aiSeat[seat]) {
				String v = sd.getVoice(st.players[seat]);
				voice = v == null ? "" : v;
			} else if (st.aiSeat[seat]) {
				// 语音跟随本局实际座位角色（洗牌后不能再用预约座位的设置）
				String mode = st.phase == RichiTableState.PHASE_WAITING ? st.aiAvatarModes[seat] : st.aiSeatModes[seat];
				voice = mcr.riichi_arise.game.riichi.AiCharacters.voice(mode);
			}
			seatVoices[seat] = voice;
			// 和牌特效风格：人类 = 个人设定（全局持久化），AI/空座 = 8（默认特效）
			st.winEffects[seat] = st.players[seat] != null && !st.aiSeat[seat]
					? sd.getWinEffect(st.players[seat], 2)
					: 8;
		}
		for (ServerPlayer p : nearby) {
			String ownVoice = sd.getVoice(p.getUUID().toString());
			int ownWinEffect = sd.getWinEffect(p.getUUID().toString(), 2);
			int ownRiichiEffect = sd.getRiichiEffect(p.getUUID().toString(), 2);
			mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(p,
					new MahjongLobbyPayloads.SyncMessage(origin.asLong(), st.phase,
						java.util.Arrays.asList(seatNames), aiMask, queueNames, canManage(p), st.gameType,
						voteCount, st.openHand, seatModes, st.thinkIdx, st.aiSpeedIdx,
						ownVoice == null ? "" : ownVoice, java.util.Arrays.asList(seatVoices), st.playerCount,
						st.roomType, ownWinEffect, ownRiichiEffect, st.tobi, st.kuikae, st.swap, st.chaosMask,
						st.aotenjou));
		}
		// 悬浮提示随状态同步：等待期显示（空队列给加入提示），其它阶段清除
		if (st.phase == RichiTableState.PHASE_WAITING)
			updateQueueDisplay(level, origin, st);
		else
			clearQueueDisplay(level, origin);
	}
}
