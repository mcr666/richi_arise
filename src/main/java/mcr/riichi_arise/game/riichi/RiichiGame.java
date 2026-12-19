package mcr.riichi_arise.game.riichi;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import mcr.riichi_arise.block.FengPanBlock;
import mcr.riichi_arise.game.MahjongGameLog;
import mcr.riichi_arise.game.MahjongTileNotation;
import mcr.riichi_arise.game.RichiTableState;
import mcr.riichi_arise.game.RichiTableSync;
import mcr.riichi_arise.network.MahjongSettlementPayload;

/**
 * 立直麻雀完整对局状态机（服务端行为拥有者）。
 * 持有 4 家 RiichiPlayer + RiichiWall，行为执行后写回 RichiTableState 字符串并按需
 * 实体级渲染同步（摸打）或整桌重建（吃碰杠/结算）。东风战单局，庄家 = 座位 0。
 *
 * <p>回合流：beginTurn 摸牌 → 打牌 → 响应窗口 60t（荣和 &gt; 碰/明杠 &gt; 吃，先响应先生效）
 * → 无人响应下家摸牌。杠后岭上摸牌 + 揭新宝。立直需门清听牌且 ≥1000 点（关闭击飞时不受点数限制）。</p>
 */
public class RiichiGame {
	/** 响应窗口保底时长（刻，= 满长考银行 20s；实际结束由各待副露家银行耗尽驱动） */
	private static final int CLAIM_WINDOW_TICKS = 400;
	/** 北风牌 code（1z..7z = 30..36，北 = 4z = 33；三麻拔北专用） */
	private static final int TILE_PEI = 33;

	private final ServerLevel level;
	private final BlockPos origin;
	private final RichiTableState st;
	private final RiichiPlayer[] ps = new RiichiPlayer[4];
	private RiichiWall wall = new RiichiWall();
	/** 剧本牌局（临时，拍视频用）：null = 普通对局 */
	private final FilmScenario film;
	/** 剧本已摸牌次数（开局发牌不计） */
	private int filmDraws;

	private int turn = -1;
	/** 当前局（0 起，庄家 = handIndex % playerCount；场风 = handIndex / playerCount） */
	private int handIndex;
	/** 总局数（对局类型：一局 1 / 东风战 playerCount 局 / 半庄战 2×playerCount 局） */
	private final int totalHands;
	/** 和牌/终局结算数据缓存（finishRound 前构造；多家荣和逐个推送：确认或超时后再弹下一家） */
	private final List<MahjongSettlementPayload.Settlement> pendingSettlements = new ArrayList<>();
	/** 与 pendingSettlements 一一对应的和牌座位（青金石之间跨多次和牌累积，终局统一展示时按此映射） */
	private final List<Integer> pendingSettlementSeats = new ArrayList<>();
	/** 待展示的结算队列（含和牌座位；逐个展示，前一家确认/超时后才推下一家，语音与界面同步不互相打断） */
	private record SettlementShow(MahjongSettlementPayload.Settlement data, int seat) {
	}

	private final java.util.ArrayDeque<SettlementShow> settlementQueue = new java.util.ArrayDeque<>();
	/** 结算确认：全员（人类）确认或 10s 倒计时结束才清桌续局/终局 */
	private final boolean[] settleConfirmed = new boolean[4];
	/** 是否处于结算等待窗口（防重复推进） */
	private boolean settleWaiting;
	/** 结算阶段：0=无 1=和牌结算界面（播报+确认） 2=点数变化界面（5s 自动确认） */
	private int settlePhase;
	/** 本局开始时点数快照（点数变化界面展示全场收支） */
	private long[] pointsBeforeRound = new long[4];
	/** 本次和牌前的点数快照（青金石中盘和牌的精简点数界面只显示"这一次和牌"的收支） */
	private long[] pointsBeforeWin = new long[4];
	/** 待结算界面全部关闭后播报的聊天行（和牌/流局满贯播报延后到点数变化界面结束） */
	private String pendingChat = "";
	/** 报番役种缓存（seat → 英文役名列表）：doMultiRon/doTsumo 填入，finishRound 发送报番包后清空 */
	private final java.util.Map<Integer, List<String>> pendingFan = new java.util.LinkedHashMap<>();
	/** 本局结算后是否轮庄（庄家输牌 / 荒牌流局庄家未听牌 = true；连庄/庄家听牌流局 = false，本场累加） */
	private boolean roundAdvance;
	/** 九种九牌宣言窗口（本回合首次摸牌有效；确认后途中流局） */
	private boolean kyuushuAvailable;
	/** 本局已完成的打牌巡数（天地和判定；每局重置） */
	private int discardsThisHand;
	/** 本局是否已有人鸣牌（双立直判定） */
	private boolean anyCall;
	/** 四风连打追踪：各家第一张打出的牌（-1 = 尚未打出）；前提是到第四张为止无人鸣牌/拔北（anyCall 仍为 false） */
	private final int[] firstDiscards = { -1, -1, -1, -1 };
	/** 摸进的是牌山最后一张（海底捞月判定） */
	private boolean lastTileHand;
	/** 打出的是牌山最后一张（河底捞鱼判定） */
	private boolean houteiFlag;
	/** 岭上摸牌后（岭上开花判定） */
	private boolean rinshanFlag;
	/** 抢杠窗口激活（加杠的牌可被荣和） */
	private boolean chankanWindow;
	/** 抢杠荣和标记（计分用） */
	private boolean chankanFlag;
	/** 抢杠窗口对应的加杠家座位 */
	private int chankanKongSeat = -1;
	/** 拔北窗口激活（三麻抢北：该北风牌可被他家荣和，不加抢杠番） */
	private boolean kitaWindow;
	/** 拔北窗口对应的拔北家座位 */
	private int kitaSeat = -1;
	/** 本打牌阶段是否源于碰（碰后当巡禁止拔北；杠/拔北后的岭上巡允许） */
	private boolean discardFromPon;
	/** 本局是否已有人拔北（拔北后天地和作废） */
	private boolean tenhouVoid;
	/** 响应窗口中已宣言荣和的座位（多家荣和，窗口收口统一结算） */
	private final List<Integer> pendingRons = new ArrayList<>();
	/** 食替禁令：吃/碰后当巡不能打出的牌面（-1 = 无限制；按 standard base 比较，红五归为 5） */
	private final int[] kuikaeBan = { -1, -1, -1, -1 };
	/** 当前回合家已摸牌（或吃碰杠后）等待打牌 */
	private boolean waitingDiscard;
	/** 本回合是否刚摸牌（决定能否自摸） */
	private boolean justDrew;
	/** 本回合是否宣言立直（打牌时生效） */
	private boolean pendingRiichi;
	/** 一发标记（立直宣言巡内无人鸣牌前有效） */
	private final boolean[] ippatsu = new boolean[4];

	// ---- 响应窗口（别人打出的牌） ----
	private long claimWindowEnd;
	/** 响应窗口短考截止时刻：短考（思考档位每巡时限）走完才开始消耗长考银行（与打牌回合同款长短考） */
	private long claimShortEnd;
	/** boss 栏横幅显示截止游戏时间（0 = 无超时）；设置横幅时刷新为 now+60，到期自动清空 */
	private long bannerUntil;
	private int claimDiscarder = -1;
	private int claimTile = -1;
	/** 各家可用响应选项（null = 无） */
	@SuppressWarnings("unchecked")
	private final List<String>[] claimOptions = new List[4];
	/** 吃的组合缓存：选项 "chi:<idx>" → 手牌两张 code */
	private final List<int[]> chiCombos = new ArrayList<>();

	// ---- 延迟任务（多条并存：结算轮播 / AI 荣和延迟宣言 / 10s 续局） ----
	private record DelayedTask(long at, Runnable run) {
	}

	private final List<DelayedTask> tasks = new ArrayList<>();
	/** 10s 续局任务引用（全员结算确认后取消） */
	private Runnable settleTask;
	/** 对局已彻底结束（投票强制终局 / 破产 / 局数打完）：此后不再推进任何延迟任务与响应窗口 */
	private boolean ended;

	/** 整场对局（所有局目，含局间结算窗口）是否已完全结束；风盘占位贴图显隐按此判定，不能按 phase（局间是 FINISHED） */
	public boolean isEnded() {
		return ended;
	}
	/** 待延迟宣言的 AI 荣和数（AI 和牌停 0.5s 再宣布，期间响应窗口不收口） */
	private int aiRonPending;
	/** 待延迟决策的 AI 副露数（速度档中/慢时决策延后，期间响应窗口不收口） */
	private int aiMeldPending;
	/** 当前鸣牌窗口的打牌者座位（-1 = 无窗口）；延迟决策任务用 */
	private int discarderSeat = -1;
	/** 玻璃之间：无红宝牌；每种牌随机 3 张透明牌（见 {@link mcr.riichi_arise.game.TileFlag}） */
	private final boolean glassMode;
	/** 紫水晶之间：摸牌改为从始终公开的备选牌区中选牌（见 {@link #candidates}） */
	private final boolean amethystMode;
	/** 钻石之间：规则同铁之间，但每局发牌对每家保底——向听≤2 或 总宝牌数≥2，否则只重发该家 */
	private final boolean diamondMode;
	/**
	 * 青金石之间（万象修罗）：修罗之战框架（配牌后强制换牌、最多 3 人和牌、立即结算、自摸损、无连庄等）
	 * 叠加万能牌玩法（配牌每座位 12 普通 + 1 万能，万能牌固定留手仅在和牌时生效）。
	 */
	private final boolean lazuriteMode;
	/** 宝牌双刃：开局翻 3 张指示牌（杠最多加到 5）、宝牌 +2/影牌（指示牌自身）-1、立直时里指示牌也产生影牌 */
	private final boolean dualBladeMode;
	/** 青天井（大厅设置 st.aotenjou，开局快照 st.gameAotenjou）：和牌按无上限青天井规则计分 */
	private final boolean aotenjouMode;
	/** 本局青金石是否进行配牌后的强制换牌（大厅设置 st.swap，默认开；关 = 跳过换牌直接开打） */
	private final boolean swapEnabled;
	/** 钻石之间单家重发次数上限（概率上不可能触顶；触顶时采用最后一次结果并写日志，避免卡死 tick） */
	private static final int MAX_DIAMOND_ATTEMPTS = 200;
	/** 备选牌区（紫水晶之间）：庄家首切后从牌山翻出，最多 3 张；未选走的牌一直保留 */
	private final List<Integer> candidates = new ArrayList<>();
	/** 备选牌区是否已建立（庄家首切后置位；此前庄家首摸仍为正常摸牌） */
	private boolean candidatesReady;
	/** 正在等待某家从备选牌区选牌（此时 waitingDiscard=false，turn=选牌家） */
	private boolean pickPending;
	/** 选牌家座位（-1 = 无） */
	private int pickSeat = -1;
	/** 本次选牌是否替代杠/拔北后的岭上摸牌（选中的牌计岭上开花） */
	private boolean pickRinshan;

	/** 青金石之间（修罗之战）：配牌后强制换牌阶段是否进行中 */
	private boolean swapActive;
	/** 青金石之间：换牌阶段各座位已选中的手牌下标（有序，最多 3；满 3 即提交） */
	@SuppressWarnings("unchecked")
	private final List<Integer>[] swapSel = new List[4];
	/** 青金石之间：换牌阶段已提交 3 张的座位 */
	private final boolean[] swapSubmitted = new boolean[4];
	/** 青金石之间：换牌阶段提交截止时刻（tick；0 = 无） */
	private long swapDeadline;
	/** 换牌阶段时长（刻，= 15s；到点未提交者由 AI 兜底） */
	private static final int SWAP_WINDOW_TICKS = 300;
	/** 青金石之间：本局换牌方向（0=顺时针 1=逆时针 2=对换；三麻无对换，只有 0/1） */
	private static final int SWAP_DIR_CW = 0, SWAP_DIR_CCW = 1, SWAP_DIR_ACROSS = 2;
	private int swapDirection = SWAP_DIR_CW;

	/** 青金石之间（修罗之战）：本局已和牌退出的座位（盖伏、不再摸打与响应） */
	private final boolean[] finished = new boolean[4];
	/** 青金石之间：本局累计和牌退出人数（≥3 或活跃≤1 → 本局终了） */
	private int winCount;
	/** 青金石之间：和牌立即结算展示完成后，续打应从该座位的下家开始（-1 = 不续打，正常收局） */
	private int lazuriteResumeSeat = -1;
	/** 青金石之间：中盘和牌的精简点数变化界面是否待确认/已弹出（确认后立即续打，不等倒计时） */
	private boolean lazuriteDeltaPending;
	private boolean lazuriteDeltaShown;

	@SuppressWarnings("unchecked")
	public RiichiGame(ServerLevel level, BlockPos origin, RichiTableState st) {
		this.level = level;
		this.origin = origin;
		this.st = st;
		boolean chaos = st.roomType == RichiTableState.ROOM_CHAOS;
		int mask = chaos ? st.gameChaosMask : 0;
		this.glassMode = st.roomType == RichiTableState.ROOM_GLASS
				|| (mask & RichiTableState.CHAOS_GLASS) != 0;
		this.amethystMode = st.roomType == RichiTableState.ROOM_AMETHYST
				|| (mask & RichiTableState.CHAOS_AMETHYST) != 0;
		this.diamondMode = st.roomType == RichiTableState.ROOM_DIAMOND
				|| (mask & RichiTableState.CHAOS_DIAMOND) != 0;
		this.lazuriteMode = st.roomType == RichiTableState.ROOM_LAZURITE
				|| (mask & RichiTableState.CHAOS_LAZURITE) != 0;
		this.dualBladeMode = st.roomType == RichiTableState.ROOM_DUALBLADE
				|| (mask & RichiTableState.CHAOS_DUALBLADE) != 0;
		this.aotenjouMode = st.gameAotenjou;
		this.swapEnabled = st.swap;
		this.film = st.film; // 剧本牌局（临时）：null = 普通对局
		this.totalHands = switch (st.gameType) {
			case 1 -> st.playerCount; // 东风战（三麻 3 局 / 四麻 4 局）
			case 2 -> 2 * st.playerCount; // 半庄战（三麻 6 局 / 四麻 8 局）
			default -> 1; // 一局
		};
		for (int seat = 0; seat < 4; seat++) {
			boolean ai = st.aiSeat[seat];
			String uuid = st.players[seat] == null ? RiichiBot.aiUuid(seat) : st.players[seat];
			String pname;
			// 外部程序（net 接入）座位：名字取 externalNames（join 时登记），否则退回 uuid 前 8 位
			if (st.players[seat] != null && st.externalUuids.contains(st.players[seat]))
				pname = st.externalNames.getOrDefault(uuid, nameOf(uuid));
			else if (st.players[seat] != null && st.npcUuids.contains(st.players[seat]))
				pname = participantNameOf(uuid);
			else
				pname = ai ? aiSeatName(seat) : nameOf(uuid);
			ps[seat] = new RiichiPlayer(seat, uuid, pname, ai, st.points[seat]);
		}
		for (int i = 0; i < 4; i++)
			swapSel[i] = new ArrayList<>();
	}

	/** AI 结算显示名：统一走 RiichiBot.seatDisplayName（与 Marker 名牌/管理界面形态名同源）。
	 *  直接用角色名，无 "AI:" 前缀；同角色被多个 AI 座位选中时才编号（如 福姬1 / 福姬2）；Murmol NPC 直接叫 "Murmol" */
	private String aiSeatName(int seat) {
		return RiichiBot.seatDisplayName(st, seat);
	}

	private String nameOf(String uuid) {
		try {
			ServerPlayer p = level.getServer().getPlayerList().getPlayer(java.util.UUID.fromString(uuid));
			if (p != null)
				return p.getGameProfile().name();
		} catch (IllegalArgumentException ignored) {
		}
		return uuid.length() > 8 ? uuid.substring(0, 8) : uuid;
	}

	/** 参牌者（女仆/NPC）结算名：经注册表取参牌者名（而非 AI 名） */
	private String participantNameOf(String uuid) {
		Entity e = level.getEntity(java.util.UUID.fromString(uuid));
		mcr.riichi_arise.game.MahjongParticipant p = e == null ? null : mcr.riichi_arise.game.MahjongParticipantRegistry.of(e);
		return p != null ? p.participantName() : (uuid.length() > 8 ? uuid.substring(0, 8) : uuid);
	}

	/** NPC 座位动作反馈：Murmol NPC 执行操作（打牌/鸣牌/和牌等）时挥手 */
	private void swingIfNpc(int seat) {
		if (!ps[seat].ai)
			return;
		String u = st.players[seat];
		if (u == null || !st.npcUuids.contains(u))
			return;
		if (level.getEntity(java.util.UUID.fromString(u)) instanceof net.minecraft.world.entity.LivingEntity living)
			living.swing(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
	}

	// ==================================================================
	// 开局
	// ==================================================================

	/** 本局参战人数（3=三麻只使用座位 0/1/2；4=四麻）：所有座位轮转/结算循环以此为界 */
	private int pc() {
		return st.playerCount;
	}

	/** 终局聊天播报的 pt 变动文本：整数不带小数，带正负号（如 +16pt / -5.5pt / +0pt） */
	private static String formatPtDelta(double pt) {
		if (Math.abs(pt - Math.rint(pt)) < 1e-9)
			return (pt >= 0 ? "+" : "") + (long) Math.rint(pt) + "pt";
		return String.format(java.util.Locale.ROOT, "%+.1fpt", pt);
	}

	/** 当前局庄家座位（東1局=座位0，此后每局按 playerCount 轮转） */
	private int dealerSeat() {
		return handIndex % pc();
	}

	/** 开局 deal 期间置位：resetHand 暂不写 S 行（等 gameStart 写完再补，保证牌谱 G → S 顺序） */
	private boolean deferHandStartLog;

	/** 开局/下一局：重建牌山、清各家手牌区、发 4×13 理牌（点数与立直棒跨局保留，长考银行回满）。
	 *  首局（deal）同时为 AI 座位生成随机形态形象。 */
	public void deal() {
		handIndex = 0;
		st.carriedSticks = 0; // 新对局清空供托（上一局的留存棒不带入）
		// 提前进入对局 + 先解析角色：使本局角色在 resetHand 的 writeBack 广播前就写入，
		// 客户端开局即渲染本局角色，避免先显示上一局角色、发牌后才切换
		st.phase = RichiTableState.PHASE_PLAYING;
		FengPanBlock.resolveAvatars(level, st); // 角色解析同时分配各 AI 流派
		deferHandStartLog = true; // S 行延后到 G 行之后写（牌谱解析要求 G 在前）
		resetHand();
		deferHandStartLog = false;
		// 角色重解析后刷新 AI 结算名——否则名字停留在构造时的旧角色
		for (int s = 0; s < 4; s++)
			if (ps[s].ai && !(st.players[s] != null && st.npcUuids.contains(st.players[s])))
				ps[s].name = aiSeatName(s);
		String[] names = new String[4];
		for (int i = 0; i < 4; i++)
			names[i] = i < pc() ? ps[i].name : "-"; // 三麻第 4 席占位（G 行固定 4 席位）
		MahjongGameLog.gameStart(level, origin, totalHands, names, st.points, aotenjouMode);
		// 开局快照 S 行（已延至此处，保证 G → S 顺序）
		if (!lazuriteMode || !swapEnabled)
			logHandStart();
		// 开局标题（每位参与者屏幕中央弹出）推给座位 0..pc()-1
		pushRoomTitle();
	}

	/** 对局开始标题：铁之间（灰）/ 玻璃之间（浅蓝）/ 占星之战（紫）/ 钻石之间（浅青白）/ 青金石之间（靛蓝）/ 混沌之间（彩色乱码）/ 宝牌双刃（金） */
	private static final String[] ROOM_TITLE_KEYS = { "title.riichi_arise.room_tie",
			"title.riichi_arise.room_glass", "title.riichi_arise.room_amethyst", "title.riichi_arise.room_diamond",
			"title.riichi_arise.room_lazurite", "title.riichi_arise.room_chaos", "title.riichi_arise.room_dualblade" };
	/** 标题行（原版 toast 顶行）：铁之间 / 玻璃之间 / 占星之战 / 钻石之间 / 青金石之间 / 混沌之间 / 宝牌双刃 */
	private static final String[] ROOM_TITLE_HEADER_KEYS = { "gui.riichi_arise.lobby.room_tie",
			"gui.riichi_arise.lobby.room_glass", "gui.riichi_arise.lobby.room_amethyst",
			"gui.riichi_arise.lobby.room_diamond", "gui.riichi_arise.lobby.room_lazurite",
			"gui.riichi_arise.lobby.room_chaos", "gui.riichi_arise.lobby.room_dualblade" };
	private static final int[] ROOM_TITLE_COLORS = { 0xFF9E9E9E, 0xFF9BD8FF, 0xFFC38BFF, 0xFF8FF4FF, 0xFF5A6BFF,
			0xFFC46BFF, 0xFFFFD166 };

	private void pushRoomTitle() {
		int room = Math.floorMod(st.roomType, ROOM_TITLE_KEYS.length);
		var payload = new mcr.riichi_arise.network.MahjongLobbyPayloads.RoomTitlePayload(ROOM_TITLE_KEYS[room],
				ROOM_TITLE_HEADER_KEYS[room], ROOM_TITLE_COLORS[room], st.roomType == RichiTableState.ROOM_CHAOS);
		for (int s = 0; s < pc(); s++) {
			ServerPlayer p = st.playerOf(level, s);
			if (p != null && !ps[s].ai)
				mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(p, payload);
		}
	}

	/** 发一局的公共流程（deal 首局 / nextHand 续局） */
	/** 设置桌心横幅（boss 栏）并刷新显示截止：显示 60 tick 后自动清空 */
	private void setBanner(String text) {
		st.banner = text;
		st.bannerI18n = ""; // 任一单行横幅覆盖时清掉本地化键（需要本地化的横幅在设置后自行补写）
		bannerUntil = text.isEmpty() ? 0 : level.getGameTime() + 60;
	}

	private void resetHand() {
		// 剧本（临时）：用编排好的牌山；其余牌按对局人数构建（三麻 108 张 / 四麻 136 张）
		wall = film != null ? film.buildWall() : new RiichiWall(pc(), glassMode, dualBladeMode ? 3 : 1);
		if (film != null) {
			film.reset();
			filmDraws = 0;
		}
		pointsBeforeRound = st.points.clone(); // 本局起点点数（点数变化界面用）
		for (RiichiPlayer p : ps) {
			p.hand.clear();
			p.river.clear();
			p.discards.clear();
			p.melds.clear();
			p.riichi = false; // 立直不跨局（此前漏重置：下一局每巡被锁定自动摸切）
			p.doubleRiichi = false;
			p.riichiFuriten = false;
			p.tempFuriten = false;
			p.firstDrawDone = false;
			p.discardCount = 0;
			p.kitaCount = 0; // 拔北数每局清零
		}
		java.util.Arrays.fill(st.noClaims, false); // 关闭鸣牌每局目开始自动复位（自动和牌跨局保留）
		// 复位后把偏好当前值同步给在线真人（客户端 Tab 叠加层复选框据此显示）
		for (int s = 0; s < pc(); s++) {
			if (ps[s].ai)
				continue;
			try {
				ServerPlayer sp = level.getServer().getPlayerList()
						.getPlayer(java.util.UUID.fromString(ps[s].uuid));
				if (sp != null)
					mcr.riichi_arise.network.MahjongSettingsPayloads.sendGamePref(sp, st.autoWin[s], st.noClaims[s]);
			} catch (IllegalArgumentException ignored) {
			}
		}
		discardsThisHand = 0;
		anyCall = false;
		java.util.Arrays.fill(firstDiscards, -1); // 四风连打追踪每局重置
		setBanner("");
		lastTileHand = false;
		houteiFlag = false;
		rinshanFlag = false;
		chankanFlag = false;
		tenhouVoid = false; // 本局尚未拔北：天地和仍可成立
		kitaWindow = false;
		kitaSeat = -1;
		discardFromPon = false;
		// 紫水晶之间：备选牌区每局重建（庄家首切后由 revealCandidates 翻牌建立）
		candidates.clear();
		candidatesReady = false;
		pickPending = false;
		pickSeat = -1;
		pickRinshan = false;
		st.candidates = "";
		st.candidatePickSeat = -1;
		// 青金石之间（修罗之战）：换牌阶段复位（配牌后强制换牌由 beginSwapPhase 启动）
		swapActive = false;
		swapDeadline = 0;
		st.tsumoReveal = ""; // 新一局：清除上一局公开的自摸牌
		java.util.Arrays.fill(swapSubmitted, false);
		st.swapPending = false;
		java.util.Arrays.fill(st.swapPicks, "");
		for (int i = 0; i < 4; i++)
			swapSel[i].clear();
		// 青金石之间（修罗之战）：本局和牌退出记录复位
		java.util.Arrays.fill(finished, false);
		winCount = 0;
		lazuriteResumeSeat = -1;
		java.util.Arrays.fill(ippatsu, false);
		java.util.Arrays.fill(st.kita, 0);
		java.util.Arrays.fill(st.kitaGlass, 0);
		java.util.Arrays.fill(st.riichiRiverIdx, -1);
		java.util.Arrays.fill(st.riichiPending, false);
		java.util.Arrays.fill(st.handsExposed, RichiTableState.HAND_STAND);
		java.util.Arrays.fill(st.lastTedashi, 0);
		java.util.Arrays.fill(st.lastDiscardPos, -1);
		java.util.Arrays.fill(kuikaeBan, -1);
		// 玻璃之间：对手视角的透明牌恒排在手牌最左端，跨局无需重置（见 RichiTableSync#glassLeftMask）
		st.drawnSeat = -1;
		// 整桌投影（外部接管）不本地发牌：四家手牌由外部快照下发，这里只清空牌桌
		if (st.mirrorAll) {
			for (RiichiPlayer p : ps)
				p.hand.clear();
			return;
		}
		// 读秒库按思考时限档位重置（此前硬编码 20s，覆盖开局套用的档位）
		for (int i = 0; i < 4; i++)
			st.longBank[i] = RichiTableState.THINK_PRESETS[st.thinkIdx][1] * 20;
		// 发牌：仅参战座位各 13 张（三麻发 3×13，座位 3 留空不参与）
		for (int s = 0; s < pc(); s++) {
			RiichiPlayer p = ps[s];
			if (lazuriteMode && diamondMode && film == null) {
				// 混沌之间：钻石保底配牌取 13 张，再放回 1 张换成青金石万能牌（万能牌至少不弱于被换下的牌）
				p.hand.addAll(drawChaosHand());
			} else if (diamondMode && film == null) {
				// 钻石之间：单家保底配牌（向听≤2 或 宝牌≥2）
				p.hand.addAll(drawDiamondHand());
			} else if (lazuriteMode) {
				// 青金石之间（万象修罗）：12 张普通牌 + 1 张万能牌
				// （万能牌固定留手——不可打出/副露/交换，仅在和牌时按最优替代牌种生效）
				for (int i = 0; i < 12; i++) {
					int code = wall.draw();
					if (code < 0)
						break;
					p.hand.add(code);
				}
				p.hand.add(mcr.riichi_arise.game.TileFlag.wild());
			} else {
				for (int i = 0; i < 13; i++) {
					int code = wall.draw();
					if (code < 0)
						break;
					p.hand.add(code);
				}
			}
			p.sortHand();
		}
		st.round = handIndex % pc() + 1;
		st.roundWind = handIndex / pc();
		st.revealedIndicators = wall.revealedIndicatorCount(); // 宝牌双刃开局 3 张，其余 1 张
		// S 行：开局快照（回放用，末段 = 王牌区岭上 4 张）
		// 青金石之间：换牌会改变手牌，快照延后到换牌完成后补写（见 executeSwap），避免回放看到换牌前手牌
		// 关闭换牌（大厅设置 swap）时没有换牌，仍按普通开局记录
		if (!deferHandStartLog && (!lazuriteMode || !swapEnabled))
			logHandStart();
		writeBack();
		st.phase = RichiTableState.PHASE_PLAYING;
		int dealTicks = FengPanBlock.startDealAnimation(level, origin, st);
		// 局目/本场已由副标题栏显示，不再向动作栏发提示
		// 座位切换（轮庄）只调换牌局中的东南西北，不再把玩家传送归位——世界位置保持不动
		broadcastRoundStart();
		schedule(dealTicks, lazuriteMode && swapEnabled ? this::beginSwapPhase : this::beginFirstTurn);
	}

	/** 写开局快照 S 行（手牌 + 牌山；末段 = 王牌区岭上 4 张）。青金石之间在换牌完成后补写以反映换牌结果 */
	private void logHandStart() {
		String[] hs = new String[4];
		for (int i = 0; i < 4; i++)
			hs[i] = MahjongTileNotation.format(ps[i].hand);
		MahjongGameLog.handStart(level, origin, hs, MahjongTileNotation.format(wall.remainingCodes()),
				MahjongTileNotation.format(wall.doraStackTiles()),
				MahjongTileNotation.format(wall.rinshanStackTiles()));
	}

	// ==================================================================
	// 青金石之间（修罗之战）：配牌后强制换牌
	// ==================================================================

	/** 配牌后强制换牌阶段：各家选 3 张最没用的牌提交 → 四家选完合池随机洗匀 → 各发回 3 张（张数守恒）。
	 *  换牌期间万能牌固定留手不可选；AI 自动提交，未提交者到点由 AI 兜底。 */
	private void beginSwapPhase() {
		if (!swapEnabled) {
			beginFirstTurn(); // 换牌开关关闭：直接开打
			return;
		}
		if (st.mirrorAll) {
			beginFirstTurn(); // 整桌投影：无本地换牌
			return;
		}
		swapActive = true;
		for (int s = 0; s < 4; s++)
			swapSel[s].clear();
		java.util.Arrays.fill(swapSubmitted, false);
		// 换牌方向：顺时针 / 逆时针 / 对换（三麻没有"对家"座位，只有顺时针与逆时针）
		swapDirection = pc() >= 4 ? level.getRandom().nextInt(3) : level.getRandom().nextInt(2);
		st.swapPending = true;
		java.util.Arrays.fill(st.swapPicks, "");
		// 换牌阶段不进入摸打：清掉回合态，避免界面显示谁在行动
		turn = -1;
		waitingDiscard = false;
		justDrew = false;
		pendingRiichi = false;
		st.drawnSeat = -1;
		st.turnSeat = -1;
		st.turnDeadline = 0;
		setBanner(Component.translatable(swapDirBannerKey()).getString());
		st.bannerI18n = swapDirBannerKey();
		bannerUntil = level.getGameTime() + SWAP_WINDOW_TICKS;
		swapDeadline = level.getGameTime() + SWAP_WINDOW_TICKS;
		writeBack();
		// 真人座位：动作栏提示换牌方向与"已选 0/3"，引导点击手牌选牌
		for (int s = 0; s < pc(); s++) {
			ServerPlayer hp = st.playerOf(level, s);
			if (hp != null)
				hp.sendOverlayMessage(swapHint(0));
		}
		for (int s = 0; s < pc(); s++)
			if (ps[s].ai || st.externalUuids.contains(ps[s].uuid)) {
				final int seat = s;
				schedule((8 + level.getRandom().nextInt(8)) * aiMul(), () -> aiPickSwap(seat));
			}
		schedule(SWAP_WINDOW_TICKS + 1, this::forceSwapEnd);
	}

	/** 换牌方向横幅语言键（换牌中（顺时针/逆时针/对换）） */
	private String swapDirBannerKey() {
		return switch (swapDirection) {
			case SWAP_DIR_CCW -> "gui.riichi_arise.table.swapping_ccw";
			case SWAP_DIR_ACROSS -> "gui.riichi_arise.table.swapping_across";
			default -> "gui.riichi_arise.table.swapping_cw";
		};
	}

	/** 换牌方向名语言键（动作栏提示用：顺时针/逆时针/对换） */
	private String swapDirNameKey() {
		return switch (swapDirection) {
			case SWAP_DIR_CCW -> "gui.riichi_arise.swap.dir_ccw";
			case SWAP_DIR_ACROSS -> "gui.riichi_arise.swap.dir_across";
			default -> "gui.riichi_arise.swap.dir_cw";
		};
	}

	/** 换牌动作栏提示（含方向 + 已选张数） */
	private Component swapHint(int picked) {
		return Component.translatable("gui.riichi_arise.table.swap_hint",
				Component.translatable(swapDirNameKey()), picked);
	}

	/** 换牌选牌点击（onTileClick 转发）：切换某张手牌选中态（上限 3 张；选满 3 张推送确认选项）。万能牌不可选 */
	public void swapSelect(int seat, int index) {
		if (!swapActive || seat < 0 || seat > 3 || swapSubmitted[seat])
			return;
		RiichiPlayer p = ps[seat];
		if (index < 0 || index >= p.hand.size())
			return;
		if (mcr.riichi_arise.game.TileFlag.isWild(p.hand.get(index))) {
			ServerPlayer wmsg = st.playerOf(level, seat);
			if (wmsg != null)
				wmsg.sendOverlayMessage(Component.translatable("message.riichi_arise.wild_no_swap"));
			return;
		}
		List<Integer> sel = swapSel[seat];
		if (sel.contains(index))
			sel.remove(Integer.valueOf(index));
		else if (sel.size() < 3)
			sel.add(index);
		// 抬起最近选中的那张作为视觉反馈（换牌阶段无其他选中态）
		st.selectedSeat = seat;
		st.selectedIndex = sel.isEmpty() ? -1 : sel.get(sel.size() - 1);
		writeBack();
		// 选满 3 张 → 弹出"确认换牌"选项（副露式面板）；不足 3 张（含取消）清空选项
		refreshSwapOptions(seat);
	}

	/** 换牌阶段：向真人座位推送确认选项（选满 3 张才出现）；不足 3 张或无该座位则清空 */
	private void refreshSwapOptions(int seat) {
		if (ps[seat].ai || st.externalUuids.contains(ps[seat].uuid))
			return;
		ServerPlayer p = st.playerOf(level, seat);
		if (p == null)
			return;
		List<Integer> sel = swapSel[seat];
		// 动作栏提示已选张数（叠加层已移除，改由手牌选中 + 选项面板反馈）
		p.sendOverlayMessage(swapHint(sel.size()));
		if (swapActive && !swapSubmitted[seat] && sel.size() == 3) {
			StringBuilder codes = new StringBuilder();
			for (int idx : sel) {
				if (idx < 0 || idx >= ps[seat].hand.size())
					continue;
				if (codes.length() > 0)
					codes.append(',');
				codes.append(ps[seat].hand.get(idx));
			}
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "swap:" + codes);
			playOptionSound(p);
		} else {
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
		}
	}

	/** 换牌确认（选项面板"确认换牌"）：已选满 3 张则提交；四家齐则执行换牌 */
	private void confirmSwap(int seat) {
		if (!swapActive || seat < 0 || seat > 3 || swapSubmitted[seat])
			return;
		if (swapSel[seat].size() != 3)
			return;
		swapSubmitted[seat] = true;
		ServerPlayer p = st.playerOf(level, seat);
		if (p != null) {
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
			p.sendOverlayMessage(Component.translatable("gui.riichi_arise.table.swap_done"));
		}
		st.selectedSeat = -1;
		st.selectedIndex = -1;
		writeBack();
		if (allSwapSubmitted())
			executeSwap();
	}

	/** AI 换牌提交（延迟任务）：补 3 张后标记提交，四家齐则执行换牌 */
	private void aiPickSwap(int seat) {
		if (!swapActive || swapSubmitted[seat])
			return;
		aiFillSwap(seat);
		swapSubmitted[seat] = true;
		writeBack();
		if (allSwapSubmitted())
			executeSwap();
	}

	/** 按"最没用"补 3 张：打掉后向听最小（越不伤形）+ 中张度最低（越孤张）优先；万能牌不选 */
	private void aiFillSwap(int seat) {
		RiichiPlayer p = ps[seat];
		List<Integer> idxs = new ArrayList<>();
		for (int i = 0; i < p.hand.size(); i++)
			if (!mcr.riichi_arise.game.TileFlag.isWild(p.hand.get(i)))
				idxs.add(i);
		idxs.sort((a, b) -> {
			int sa = shantenAfterRemove(p.hand, a);
			int sb = shantenAfterRemove(p.hand, b);
			if (sa != sb)
				return sa - sb;
			return centrality(p.hand.get(a)) - centrality(p.hand.get(b));
		});
		List<Integer> sel = swapSel[seat];
		sel.clear();
		for (int k = 0; k < 3 && k < idxs.size(); k++)
			sel.add(idxs.get(k));
	}

	/** 打掉手牌第 removeIdx 张（普通牌）后剩余手牌的向听数（用于判断该张的用途，越大越有用） */
	private static int shantenAfterRemove(List<Integer> hand, int removeIdx) {
		int[] t = new int[34];
		for (int i = 0; i < hand.size(); i++) {
			if (i == removeIdx)
				continue;
			int c = hand.get(i);
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue;
			t[TileEfficiency.codeToIndex(c)]++;
		}
		return TileEfficiency.shanten(t);
	}

	/** 是否四家均已提交换牌 */
	private boolean allSwapSubmitted() {
		for (int s = 0; s < pc(); s++)
			if (!swapSubmitted[s])
				return false;
		return true;
	}

	/** 换牌超时兜底：未提交座位按 AI 策略补 3 张，然后执行换牌 */
	private void forceSwapEnd() {
		if (!swapActive)
			return;
		for (int s = 0; s < pc(); s++)
			if (!swapSubmitted[s]) {
				aiFillSwap(s);
				swapSubmitted[s] = true;
			}
		executeSwap();
	}

	/** 执行换牌：各家删掉选中的 3 张 → 按本局方向（顺时针/逆时针/对换）整组直接交给目标家 → 各理牌 → 进入庄家首巡 */
	private void executeSwap() {
		if (!swapActive)
			return;
		swapActive = false;
		// 先各家取下选中的三张（整组），再按方向一次性交给目标座位
		List<List<Integer>> given = new ArrayList<>();
		for (int s = 0; s < pc(); s++) {
			if (!swapSubmitted[s])
				aiFillSwap(s); // 兜底
			List<Integer> sel = new ArrayList<>(swapSel[s]);
			sel.sort(java.util.Comparator.reverseOrder()); // 逆序删除，避免下标位移
			List<Integer> out = new ArrayList<>(3);
			for (int idx : sel)
				if (idx >= 0 && idx < ps[s].hand.size())
					out.add(ps[s].hand.remove(idx));
			given.add(out);
		}
		for (int s = 0; s < pc(); s++) {
			int target = switch (swapDirection) {
				case SWAP_DIR_CCW -> (s - 1 + pc()) % pc();
				case SWAP_DIR_ACROSS -> (s + pc() / 2) % pc();
				default -> (s + 1) % pc();
			};
			ps[target].hand.addAll(given.get(s)); // 三张一起给目标家
		}
		for (int s = 0; s < pc(); s++)
			ps[s].sortHand();
		// 换牌结束：清提示与选牌态，补写开局快照（回放据此还原换牌后手牌）
		st.swapPending = false;
		java.util.Arrays.fill(st.swapPicks, "");
		st.selectedSeat = -1;
		st.selectedIndex = -1;
		for (int i = 0; i < 4; i++)
			swapSel[i].clear();
		// 清掉各真人座位的"确认换牌"选项面板
		for (int s = 0; s < pc(); s++) {
			ServerPlayer hp = st.playerOf(level, s);
			if (hp != null)
				mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(hp, origin, "");
		}
		setBanner("");
		logHandStart();
		writeBack();
		FengPanBlock.rerenderTable(level, origin); // 手牌牌面变化，重建交互代理
		beginFirstTurn();
	}

	/**
	 * 钻石之间：单家保底配牌——连抽 13 张，直到 向听≤2 或 总宝牌≥2；
	 * 未通过的 13 张放回牌山非摸牌端（牌头）后重抽，牌山张数守恒。
	 */
	private List<Integer> drawDiamondHand() {
		List<Integer> last = new ArrayList<>(13);
		for (int attempt = 0; attempt < MAX_DIAMOND_ATTEMPTS; attempt++) {
			List<Integer> hand = new ArrayList<>(13);
			for (int i = 0; i < 13; i++) {
				int c = wall.draw();
				if (c < 0)
					break;
				hand.add(c);
			}
			last = hand;
			if (hand.size() < 13 || diamondOk(hand))
				return hand; // 牌山不足（异常）时放弃保底
			wall.putBack(hand); // 放回非摸牌端，避免下次 draw() 立刻抽回同一批
		}
		mcr.riichi_arise.RichiiAriseMod.LOGGER.warn("钻石之间：保底配牌重发触顶（{} 次），采用最后一次结果", MAX_DIAMOND_ATTEMPTS);
		return last;
	}

	/**
	 * 混沌之间：钻石之间的保底配牌 + 青金石之间的万能牌。
	 * <p>先按钻石保底取 13 张，再把其中 1 张放回牌山（优先非宝牌，避免破坏"宝牌≥2"的保底），
	 * 换成 1 张万能牌；万能牌可替代任意牌，因此这次替换不会削弱保底条件。</p>
	 */
	private List<Integer> drawChaosHand() {
		List<Integer> hand = new ArrayList<>(drawDiamondHand());
		if (hand.size() >= 13) {
			List<Integer> doras = wall.actualDoras();
			int removeIdx = -1;
			for (int i = hand.size() - 1; i >= 0; i--) {
				int base = mcr.riichi_arise.game.TileFlag.base(hand.get(i));
				boolean dora = doras.contains(base) || base == 0 || base == 10 || base == 20;
				if (!dora) {
					removeIdx = i;
					break;
				}
			}
			if (removeIdx < 0)
				removeIdx = hand.size() - 1;
			wall.putBack(List.of(hand.remove(removeIdx)));
		}
		hand.add(mcr.riichi_arise.game.TileFlag.wild());
		return hand;
	}

	/** 钻石之间保底判定：向听≤2 或 表宝牌 + 赤宝牌 张数≥2 */
	private boolean diamondOk(List<Integer> hand) {
		int[] t = new int[34];
		for (int c : hand)
			t[TileEfficiency.codeToIndex(mcr.riichi_arise.game.TileFlag.base(c))]++;
		if (TileEfficiency.shanten(t) <= 2)
			return true;
		return doraCount(hand) >= 2;
	}

	/** 总宝牌数 = 表宝牌张数 + 赤五张数（不含里宝牌，按张数计） */
	private int doraCount(List<Integer> hand) {
		List<Integer> doras = wall.actualDoras();
		int n = 0;
		for (int c : hand) {
			int base = mcr.riichi_arise.game.TileFlag.base(c);
			if (doras.contains(base))
				n++; // 表宝牌
			if (base == 0 || base == 10 || base == 20)
				n++; // 赤五（红五万 / 红五筒 / 红五索）
		}
		return n;
	}

	/** 每局开始向参与玩家聊天播报局目/本场数及各自座位（自风字黄色），如：[東1局-1本场] 您的座位：西 */
	private void broadcastRoundStart() {
		String[] winds = { "東", "南", "西", "北" };
		// 副标题栏提示：局目 + 本场（如 -東1局 1本场-）；只发给参战玩家
		net.minecraft.network.chat.Component sub = net.minecraft.network.chat.Component.literal(
				"-" + (st.roundWind == 0 ? "東" : "南") + st.round + "局"
						+ (st.honba > 0 ? " " + st.honba + "本场" : "") + "-");
		for (int seat = 0; seat < pc(); seat++) {
			net.minecraft.server.level.ServerPlayer p = st.playerOf(level, seat);
			if (p == null)
				continue;
			// 自风按参战人数轮转：三麻只有东/南/西（三角轮换），不能再按 4 取模（否则会出现"北家"）
			String selfWind = winds[Math.floorMod(seat - dealerSeat(), pc())];
			p.sendSystemMessage(Component.translatable("message.riichi_arise.round_start",
					(st.roundWind == 0 ? "東" : "南"), st.round, st.honba,
					Component.literal(selfWind).withStyle(net.minecraft.ChatFormatting.YELLOW)));
			// 每局开始副标题栏显示一次局目/本场（空格标题触发副标题显现）
			p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket(sub));
			p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket(
					net.minecraft.network.chat.Component.literal(" ")));
		}
	}

	private void beginFirstTurn() {
		beginTurn(dealerSeat());
	}

	// ==================================================================
	// 回合推进
	// ==================================================================

	/** 摸牌回合开始：牌尾摸一张，短考重置，检查九种九牌/自摸/立直/杠选项 */
	private void beginTurn(int seat) {
		if (st.mirrorAll)
			return; // 整桌投影：牌局完全由外部快照驱动，牌桌不自己摸牌推进
		// 紫水晶之间：备选牌区建立后，摸牌改为从公开的备选牌中选一张（含杠/拔北后的岭上摸牌）
		if (amethystMode && candidatesReady) {
			openCandidatePick(seat, false);
			return;
		}
		// 剧本（临时）：前 10 巡摸牌结束后（第 11 巡首次摸牌前），三家手牌瞬间换为目标牌
		if (film != null && !film.isInjected() && filmDraws >= FilmScenario.QUIET_DRAWS)
			film.inject(ps);
		// 剧本（临时）：玩家（座位 3）听牌后，牌山不再让任何人摸到他听的牌（也就不会有人打出）
		java.util.Set<Integer> waits = film == null ? null : filmPlayerWaits();
		int drawn = waits == null || waits.isEmpty() ? wall.draw()
				: wall.drawAvoiding(c -> waits.contains(normCode(c)), FilmScenario::isNeutral, FilmScenario.WIN_TILE);
		if (drawn < 0) {
			ryuukyoku();
			return;
		}
		filmDraws++;
		lastTileHand = wall.isEmpty(); // 海底判定：摸进的是最后一张
		rinshanFlag = false;
		ps[seat].hand.add(drawn);
		// 九种九牌（本局首次摸牌且幺九字牌 ≥9 种）：确认制——本回合可宣言，按数字键确认，不宣则继续
		if (!ps[seat].firstDrawDone) {
			ps[seat].firstDrawDone = true;
			kyuushuAvailable = !anyCall && countTerminalKinds(ps[seat].hand) >= 9;
		}
		startDiscardPhase(seat, true, drawn, false);
	}

	// ==================================================================
	// 紫水晶之间：备选牌
	// ==================================================================

	/** 庄家首切后从牌山翻开 3 张备选牌（不足则翻开剩余的），对四家与旁观者永久公开 */
	private void revealCandidates() {
		candidatesReady = true;
		candidates.clear();
		for (int i = 0; i < 3; i++) {
			int c = wall.draw();
			if (c < 0)
				break;
			candidates.add(c);
		}
		st.candidates = MahjongTileNotation.format(candidates);
	}

	/** 本次摸入的牌（紫水晶之间选牌不是牌山末尾，牌谱需显式记录以便回放还原手牌；-1 = 本次未摸牌） */
	private int lastDrawnCode = -1;

	/** 备选牌区中是否还有可选的牌（-1 = 已被选走、等待下一次摸牌开始时补充的空位） */
	private boolean hasCandidates() {
		for (int c : candidates)
			if (c >= 0)
				return true;
		return false;
	}

	/** 备选牌区剩余可选牌数（空位不计） */
	private int candidateCount() {
		int n = 0;
		for (int c : candidates)
			if (c >= 0)
				n++;
		return n;
	}

	/** 下一次摸牌开始时补充：把已被选走的空位按牌山补满；牌山剩余不足 3 张则不再补充。 */
	private void refillCandidates() {
		for (int i = 0; i < candidates.size(); i++) {
			if (candidates.get(i) >= 0)
				continue;
			if (wall.remaining() < 3)
				return;
			int c = wall.draw();
			if (c < 0)
				return;
			candidates.set(i, c);
		}
	}

	/** 是否允许开杠：紫水晶之间备选牌建立后要求牌山仍够补充（剩余不足 3 张时全部禁止开杠）。
	 *  选走的空位会在下一次摸牌开始时补充，因此只看牌山是否够 3 张即可。 */
	private boolean kongAllowed() {
		if (amethystMode && candidatesReady)
			return wall.remaining() >= 3;
		return wall.rinshanRemaining() > 0;
	}

	/** 选牌阶段：先补充上一巡被选走的空位，再向该家推送备选牌选项（pick:绝对索引:code） */
	private void openCandidatePick(int seat, boolean rinshan) {
		refillCandidates();
		if (!hasCandidates()) {
			ryuukyoku();
			return;
		}
		turn = seat;
		waitingDiscard = false;
		justDrew = false;
		pendingRiichi = false;
		pickPending = true;
		pickSeat = seat;
		pickRinshan = rinshan;
		rinshanFlag = false;
		lastTileHand = false;
		st.drawnSeat = -1;
		st.turnSeat = seat;
		st.turnInLong = false;
		st.turnLimit = RichiTableState.THINK_PRESETS[st.thinkIdx][0] * 20;
		st.turnDeadline = level.getGameTime() + st.turnLimit;
		st.candidatePickSeat = seat;
		// 选牌中提示放到 boss 栏（备选牌叠加层不再绘制，避免与"备选牌"标题重叠）；
		// 持续到本次选牌结束/超时（覆盖 setBanner 默认的 60 tick）
		setBanner(ps[seat].name + " 选牌中");
		st.bannerI18n = "gui.riichi_arise.table.candidate_picking"
				+ mcr.riichi_arise.network.MahjongTablePayload.BANNER_I18N_SEP + ps[seat].name;
		bannerUntil = level.getGameTime() + st.turnLimit;
		writeBack();
		clearAllOptions();
		List<String> opts = new ArrayList<>();
		for (int i = 0; i < candidates.size(); i++)
			if (candidates.get(i) >= 0)
				opts.add("pick:" + i + ":" + candidates.get(i));
		if (ps[seat].ai && !st.mirrorAll) {
			schedule((8 + level.getRandom().nextInt(8)) * aiMul(), () -> aiPickCandidate(seat));
			return;
		}
		if (st.externalUuids.contains(ps[seat].uuid)) {
			mcr.riichi_arise.net.RichiNetManager.pushYourTurn(this, seat, opts);
			return;
		}
		ServerPlayer p = st.playerOf(level, seat);
		if (p != null) {
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, String.join(";", opts));
			playOptionSound(p);
		}
	}

	/** 选走一张备选牌：该格留空（下一次摸牌开始时才补充）→ 入手并视同直接摸到（海底/岭上按规则判定）→ 进入打牌阶段 */
	private void pickCandidate(int seat, int index) {
		if (!pickPending || turn != seat || pickSeat != seat)
			return;
		if (index < 0 || index >= candidates.size() || candidates.get(index) < 0)
			return;
		RiichiPlayer p = ps[seat];
		int code = candidates.set(index, -1); // 选走的那格留空，等下一名玩家摸牌开始时再补
		// 海底捞月：选走的是备选牌区最后一张（牌山不足以补充时才会出现）
		boolean haitei = candidateCount() == 0;
		p.hand.add(code);
		// 役种判定视同直接摸到：岭上开花沿用杠/拔北标记，一发不受选牌影响
		rinshanFlag = pickRinshan;
		lastTileHand = haitei;
		if (!p.firstDrawDone) {
			p.firstDrawDone = true;
			kyuushuAvailable = !anyCall && countTerminalKinds(p.hand) >= 9;
		}
		// 长考阶段完成选牌：结算本次选牌实际消耗的长考银行（随后打牌阶段重新计短考）
		if (st.turnInLong)
			st.longBank[seat] = (int) Math.max(0, st.turnDeadline - level.getGameTime());
		pickPending = false;
		pickSeat = -1;
		pickRinshan = false;
		st.candidatePickSeat = -1;
		setBanner(""); // 选牌结束：清掉 boss 栏"选牌中"提示
		st.candidates = MahjongTileNotation.format(candidates);
		writeBack();
		clearAllOptions();
		startDiscardPhase(seat, true, code, false);
	}

	/** AI 选备选牌：北（能拔北）&gt; 和牌 &gt; 牌效 &gt; 打点 &gt; 中张（断对手）&gt; 宝牌，同分按槽位下标稳定取舍。
	 *  非和牌的一律按"选入后最优切牌"评估，因此不会选出比原手牌更差的形（最坏也只是把这张再切掉）。 */
	private void aiPickCandidate(int seat) {
		if (!pickPending || turn != seat || pickSeat != seat)
			return;
		List<Integer> real = new ArrayList<>();
		List<Integer> slots = new ArrayList<>();
		for (int i = 0; i < candidates.size(); i++)
			if (candidates.get(i) >= 0) {
				real.add(candidates.get(i));
				slots.add(i);
			}
		if (real.isEmpty())
			return;
		int[] visible = buildVisible34(seat);
		boolean[] dora34 = buildDora34();
		int[] left = new int[34];
		for (int i = 0; i < 34; i++)
			left[i] = Math.max(0, 4 - visible[i]);
		CandidateEval best = null;
		for (int i = 0; i < real.size(); i++) {
			CandidateEval e = evaluateCandidate(seat, slots.get(i), real.get(i), visible, dora34, left);
			if (best == null || isBetterCandidate(e, best))
				best = e;
		}
		if (best != null)
			pickCandidate(seat, best.slot());
	}

	/** AI 备选牌评估结果（优先级：北 &gt; 和牌 &gt; 牌效 &gt; 打点 &gt; 中张 &gt; 宝牌） */
	private record CandidateEval(int slot, int code, boolean kita, boolean win, long eff, int value, int central,
			boolean dora) {
	}

	/** 优先级比较：逐级判定，全同分取槽位下标更小者（保证结果稳定可复现） */
	private static boolean isBetterCandidate(CandidateEval a, CandidateEval b) {
		if (a.kita() != b.kita())
			return a.kita(); // 1. 能拔北的北
		if (a.win() != b.win())
			return a.win(); // 2. 能直接自摸和牌
		if (a.eff() != b.eff())
			return a.eff() > b.eff(); // 3. 牌效（选入并最优切牌后的综合进张分）
		if (a.value() != b.value())
			return a.value() > b.value(); // 4. 打点（宝牌/赤五数）
		if (a.central() != b.central())
			return a.central() > b.central(); // 5. 中张：选走对手更可能用到的牌
		if (a.dora() != b.dora())
			return a.dora(); // 6. 宝牌收益
		return a.slot() < b.slot(); // 全同分：槽位靠前者
	}

	/** 评估一张备选牌：能否拔北 / 能否自摸和牌 / 牌效 / 打点 / 中张度 / 宝牌标记 */
	private CandidateEval evaluateCandidate(int seat, int slot, int code, int[] visible34, boolean[] dora34,
			int[] left) {
		boolean win = candidateWins(seat, code);
		boolean dora = dora34[TileEfficiency.codeToIndex(code)];
		long eff;
		int value;
		if (win) {
			// 已和牌：牌效层不再区分（多个和牌张由打点层比较），避免对和牌形做 13 张分析
			eff = Long.MAX_VALUE;
			value = handValue(ps[seat].hand, dora34) + (dora ? 2 : 0);
		} else {
			List<Integer> test = new ArrayList<>(ps[seat].hand);
			test.add(code);
			// 纯牌效选切（不传宝牌：打点单独作为下一级比较），固定随机源保证同分稳定
			int discard = TileEfficiency.chooseDiscard(test, visible34, null, () -> 0.0, false, null, 0, 0);
			if (discard < 0 || discard >= test.size())
				discard = test.size() - 1;
			test.remove(discard);
			int[] tiles = new int[34];
			for (int c : test) {
				if (mcr.riichi_arise.game.TileFlag.isWild(c))
					continue; // 万能牌不计入牌种统计（青金石/混沌之间）
				tiles[TileEfficiency.codeToIndex(c)]++;
			}
			TileEfficiency.Analysis13 a = TileEfficiency.analyze13(tiles, left);
			eff = Math.round(a.mixedScore * 1000);
			value = handValue(test, dora34);
		}
		return new CandidateEval(slot, code, canKitaByPick(code), win, eff, value, centrality(code), dora);
	}

	/** 打出点近似：保留手牌中的宝牌数与赤五数（宝牌 ×2、赤五 ×3） */
	private static int handValue(List<Integer> hand, boolean[] dora34) {
		int v = 0;
		for (int c : hand) {
			int base = mcr.riichi_arise.game.TileFlag.base(c);
			if (base > 36)
				continue; // 万能牌不计入宝牌/赤五估价（青金石/混沌之间）
			if (dora34[TileEfficiency.codeToIndex(base)])
				v += 2;
			if (base == 0 || base == 10 || base == 20)
				v += 3; // 赤五
		}
		return v;
	}

	/** 中张度 0..4（数牌 5 最高、幺九最低；字牌 0）：用于"选走对手更可能用到的中张"的断牌层 */
	private static int centrality(int code) {
		int base = mcr.riichi_arise.game.TileFlag.base(code);
		if (base >= 30)
			return 0;
		int d = base % 10;
		if (d == 0)
			d = 5; // 赤五按 5 计
		return 4 - Math.abs(5 - d);
	}

	/** 选入这张牌后能否拔北（三麻的北；备选牌区/牌山仍够补牌。立直家的刚摸牌即北，同样可拔） */
	private boolean canKitaByPick(int code) {
		if (pc() != 3 || mcr.riichi_arise.game.TileFlag.base(code) != TILE_PEI)
			return false;
		if (!amethystMode || !candidatesReady)
			return false;
		// 选走这张后：还剩其他备选牌，或牌山够 3 张可补充（与 canKita 的补牌条件一致）
		return candidateCount() - 1 > 0 || wall.remaining() >= 3;
	}

	/** 该备选牌入手后是否立即自摸和牌（按本次选牌的岭上/海底判定） */
	private boolean candidateWins(int seat, int code) {
		RiichiPlayer p = ps[seat];
		List<Integer> test = new ArrayList<>(p.hand);
		test.add(code);
		Mahjong4jBridge.Flags flags = new Mahjong4jBridge.Flags(p.doubleRiichi, false, pickRinshan,
				candidateCount() == 1, false, wall.uraDoras());
		return scoreHand(test, p.melds, seat, true, p.riichi, ippatsu[seat], flags, wall.actualDoras(), 0).win();
	}

	/** 幺九字牌种类数（九种九牌判定） */
	private static int countTerminalKinds(List<Integer> hand) {
		java.util.Set<Integer> kinds = new java.util.HashSet<>();
		for (int raw : hand) {
			if (mcr.riichi_arise.game.TileFlag.isWild(raw))
				continue; // 万能牌不算幺九字牌种类
			int c = mcr.riichi_arise.game.TileFlag.base(raw);
			int d = c < 30 ? c % 10 : c - 29;
			if (c >= 30 || d == 1 || d == 9)
				kinds.add(c);
		}
		return kinds.size();
	}

	/** 红五归一到普通五（听牌张比对用） */
	private static int normCode(int code) {
		int c = mcr.riichi_arise.game.TileFlag.base(code);
		return c == 0 ? 5 : c == 10 ? 15 : c == 20 ? 25 : c;
	}

	/**
	 * 剧本（临时）：玩家（座位 {@link FilmScenario#PLAYER_SEAT}）当前听牌的和牌张；未听牌返回空集。
	 * 命中后牌山不再发这些牌给任何人（三家只会摸切，也就不会打出）。
	 */
	private java.util.Set<Integer> filmPlayerWaits() {
		java.util.Set<Integer> waits = new java.util.HashSet<>();
		RiichiPlayer p = ps[FilmScenario.PLAYER_SEAT];
		if (p.hand.size() % 3 != 1)
			return waits; // 13/10/7 张（刚摸牌或已副露的张数不符时不算）
		for (int code = 1; code < 37; code++) {
			if (code == 10 || code == 20)
				continue; // 红五按普通五同判
			List<Integer> test = new ArrayList<>(p.hand);
			test.add(code);
			if (Mahjong4jBridge.isWinnableShape(test, p.melds))
				waits.add(code);
		}
		return waits;
	}

	/** 打牌阶段开始（beginTurn 摸牌后 / 吃碰后不摸 / 杠后岭上摸牌；fromPon=碰后当巡，禁拔北） */
	private void startDiscardPhase(int seat, boolean drew, int drawnCode, boolean fromPon) {
		turn = seat;
		waitingDiscard = true;
		justDrew = drew;
		discardFromPon = fromPon; // 碰后当巡标记（canKita 判定；摸牌/杠/拔北巡恒 false）
		st.drawnSeat = drew ? seat : -1; // 刚摸的牌在手牌末尾（渲染与原手牌隔开一个牌位）
		lastDrawnCode = drew ? drawnCode : -1; // 牌谱回放：记录实际摸入的牌（紫水晶之间并非牌山末尾）
		pendingRiichi = false;
		st.turnSeat = seat;
		st.turnInLong = false;
		st.turnLimit = RichiTableState.THINK_PRESETS[st.thinkIdx][0] * 20; // 每巡时限按思考时限档位
		st.turnDeadline = level.getGameTime() + st.turnLimit;
		if (drew) {
			writeBack(); // 广播含刚摸的牌（客户端整桌重建）
			// 摸到的牌补交互代理（发牌时只有 13 张常驻代理，否则摸牌点不中）
			FengPanBlock.spawnDrawnInteractor(level, origin, seat, ps[seat].hand.size() - 1);
		}
		// 自家选项（自摸/立直/杠）推给本人
		sendSelfOptions(seat);
		// 自动和牌：摸牌后可自摸（含天和/地和）立即宣布；晚 0.5s 与副露响应窗口错开
		if (st.autoWin[seat] && !st.mirrorAll && justDrew
				&& (canWinNow(seat, true) || firstTurnShapeWin(seat)))
			schedule(10, () -> {
				if (turn == seat && waitingDiscard && claimWindowEnd == 0)
					doTsumo(seat);
			});
		// 立直后摸切（日麻规则：立直者打牌锁定）：无自摸/暗杠/拔北机会则自动打出刚摸的牌（AI 与人类一致）；
		// 暗杠需岭上有余（紫水晶之间为牌山仍够补充），岭上耗尽时同样视为无机会；立直家摸到北时可选拔北（canKita），选跳过则摸切。
		// 紫水晶之间同样适用：选牌本身已是手动选择，选完后立直家按普通模式自动摸切。
		if (ps[seat].riichi && !st.mirrorAll && !(justDrew && canWinNow(seat, true))
				&& (findAnkan(seat) < 0 || !kongAllowed()) && !canKita(seat)) {
			int last = autoDiscardIndex(seat); // 跳过万能牌（固定留手不可打出）
			schedule((8 + level.getRandom().nextInt(6)) * aiMul(), () -> playerDiscard(seat, last));
			return;
		}
		if (ps[seat].ai && !st.mirrorAll) {
			int delay = (8 + level.getRandom().nextInt(8)) * aiMul();
			// 副露（吃/碰）后先停 1s 再切牌（原先"切牌后再停 1s"的节奏移到出牌之前）
			if (!drew)
				delay += 20;
			schedule(delay, this::aiTakeTurn);
		}
	}

	/** AI 打牌速度倍率（快=1 中=2 慢=3）：所有 AI 动作延迟统一乘该系数 */
	private int aiMul() {
		return RichiTableState.AI_SPEED_MUL[Math.floorMod(st.aiSpeedIdx, RichiTableState.AI_SPEED_MUL.length)];
	}

	/** 自家回合可用动作：tsumo / kyuushu / riichi / ankan:code / kakan:code（和牌 > 流局 > 宣言 > 副露） */
	private void sendSelfOptions(int seat) {
		List<String> opts = new ArrayList<>();
		// 自摸（含天和/地和——第一巡且确实构成和牌形时无需常规役）
		if (justDrew && (canWinNow(seat, true) || firstTurnShapeWin(seat)))
			opts.add("tsumo:" + ps[seat].hand.get(ps[seat].hand.size() - 1)); // 带摸牌 code（HUD 画牌面）
		if (kyuushuAvailable)
			opts.add("kyuushu");
		if (canRiichi(seat))
			opts.add("riichi");
		// 杠只能在自家摸牌回合宣布（含岭上摸牌 / 紫水晶选牌）：吃碰后的第一打没有摸牌，不得杠
		int ankan = justDrew ? findAnkan(seat) : -1;
		// 杠需岭上补牌：岭上耗尽不再提供杠选项；紫水晶之间牌山不足补充时同样禁止开杠
		if (ankan >= 0 && kongAllowed())
			opts.add("ankan:" + ankan);
		int kakan = justDrew ? findKakan(seat) : -1;
		if (kakan >= 0 && kongAllowed())
			opts.add("kakan:" + kakan);
		// 拔北（三麻）：选项 token = "kita"（客户端 HUD 与 net 层按该串回传 action）
		if (canKita(seat))
			opts.add("kita");
		// 外部程序（net 接入）座位：无 ServerPlayer，回合选项改由 net 层推送（含手牌）
		if (st.externalUuids.contains(ps[seat].uuid)) {
			if (st.mirrorUuids.contains(ps[seat].uuid)) {
				// 镜面座位：手牌由外部牌谱全权投影，这里只通知"该你出牌了"
				// （可选动作 opts 照旧附带，供桥决定是否在牌桌侧自动执行自摸/立直/杠）
				mcr.riichi_arise.net.RichiNetManager.pushMirrorTurn(this, seat, opts,
						justDrew && !ps[seat].hand.isEmpty() ? ps[seat].hand.get(ps[seat].hand.size() - 1) : -1);
			} else {
				mcr.riichi_arise.net.RichiNetManager.pushYourTurn(this, seat, opts);
			}
			return;
		}
		if (ps[seat].ai)
			return;
		ServerPlayer p = st.playerOf(level, seat);
		if (p != null) {
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, String.join(";", opts));
			if (!opts.isEmpty())
				playOptionSound(p);
		}
	}

	/** 1.21.1 playNotifySound 的 26.4 等价：只发给该玩家本人。
	 *  不能用 p.playSound（Level.playSound 以玩家为源会排除本人，玩家自己听不到）。 */
	private static void playToSelf(ServerPlayer p, SoundEvent sound, float vol, float pitch) {
		p.connection.send(new ClientboundSoundPacket(Holder.direct(sound), SoundSource.PLAYERS,
				p.getX(), p.getY(), p.getZ(), vol, pitch, p.level().getRandom().nextLong()));
	}

	/** 有可选动作时对本人播放一声拾取经验球音效（仅该玩家听得见，不公开） */
	private void playOptionSound(ServerPlayer p) {
		playToSelf(p, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.6f, 1.0f);
	}

	/**
	 * 推给客户端的选项 token 追加荣和牌 code（HUD 画牌面用）：
	 * ron/pon/minkan → "ron:&lt;claimTile&gt;"。chi 的 token 在构建时已带完整三张。
	 * 内部 claimOptions 保持原 token（contains 匹配不受影响）。
	 */
	private List<String> withClaimTile(List<String> opts) {
		List<String> out = new ArrayList<>(opts.size());
		for (String t : opts) {
			if (t.equals("ron") || t.equals("pon") || t.equals("minkan"))
				out.add(t + ":" + claimTile);
			else
				out.add(t);
		}
		return out;
	}

	/** 清除所有玩家的选项 HUD */
	private void clearAllOptions() {
		for (int seat = 0; seat < pc(); seat++) {
			if (ps[seat].ai)
				continue;
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null) {
				mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
				FengPanBlock.clearCountdown(p); // 倒计时叠加层一并清掉
			}
		}
	}

	/**
	 * 打出（玩家与 AI 共用）：理牌 → 牌河末尾；实体级同步；立直宣言在此生效；
	 * 随后开响应窗口。
	 */
	public void playerDiscard(int seat, int index) {
		if (!waitingDiscard || turn != seat)
			return;
		RiichiPlayer p = ps[seat];
		if (index < 0 || index >= p.hand.size())
			return;
		// 万能牌（青金石之间）固定留手：不可作为出牌（只能在和牌时按最优牌种生效）
		if (mcr.riichi_arise.game.TileFlag.isWild(p.hand.get(index))) {
			ServerPlayer wmsg = st.playerOf(level, seat);
			if (wmsg != null)
				wmsg.sendOverlayMessage(Component.translatable("message.riichi_arise.wild_no_discard"));
			return;
		}
		// 食替（可选）：吃/碰后当巡不能打出与所鸣相同的那张牌
		int ban = kuikaeBan[seat];
		if (st.kuikae && ban >= 0 && sameTile(p.hand.get(index), ban)) {
			ServerPlayer msgp = st.playerOf(level, seat);
			if (msgp != null)
				msgp.sendOverlayMessage(Component.translatable("message.riichi_arise.kuikae_blocked"));
			return;
		}
		swingIfNpc(seat); // NPC 打牌挥手
		// 副露后 1s 停顿已改到切出之前（见 startDiscardPhase 的 AI 回合调度）
		// 立直宣言待选：校验所选牌打出后仍听牌（防"宣言后打出破坏听牌的牌仍成立立直"漏洞）
		if (pendingRiichi) {
			int removed = p.hand.remove(index);
			boolean keepsTenpai = Mahjong4jBridge.isTenpai(p.hand, p.melds);
			p.hand.add(index, removed);
			if (!keepsTenpai) {
				cancelRiichi();
				ServerPlayer cp = st.playerOf(level, seat);
				if (cp != null)
					cp.sendOverlayMessage(Component.translatable("message.riichi_arise.riichi_invalid"));
				// AI 不等待超时：立即改打一张合法牌，避免听牌切牌卡住
				if (ps[seat].ai && !st.mirrorAll) {
					int alt = autoDiscardIndex(seat);
					if (alt >= 0)
						playerDiscard(seat, alt);
				}
				return;
			}
		}
		// 一发过期：立直后再次打牌（一巡已过）；宣言当巡不受影响（此时 p.riichi 尚未置位）
		if (p.riichi && ippatsu[seat])
			ippatsu[seat] = false;
		p.discardCount++;
		discardsThisHand++;
		kyuushuAvailable = false; // 打出后九种九牌机会消失
		houteiFlag = lastTileHand; // 河底判定：打出的是牌山最后一张
		lastTileHand = false;
		rinshanFlag = false;
		// 长考阶段打出：结算本回合实际消耗的长考银行
		if (st.turnInLong)
			st.longBank[seat] = (int) Math.max(0, st.turnDeadline - level.getGameTime());
		waitingDiscard = false;
		justDrew = false;
		// 回合结束：清掉该玩家的选项叠加层与倒计时（直接点手牌出牌、不点"跳过"时，自摸/立直等按钮与读秒不应残留到下一巡）
		ServerPlayer discarder = st.playerOf(level, seat);
		if (discarder != null) {
			mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(discarder, origin, "");
			FengPanBlock.clearCountdown(discarder);
		}
		// 手切/摸切标记（隐藏手牌的牌背动画 key 错位用）：摸切 = 本巡刚摸牌且打出最右一张
		boolean tsumogiri = st.drawnSeat == seat && index == p.hand.size() - 1;
		st.lastTedashi[seat] = tsumogiri ? 0 : 1;
		// 被切出的那张在打牌前手牌中的位置（各座位独立字段）：客户端据此把手牌飞行动画从正确槽位起飞
		st.lastDiscardPos[seat] = index;
		st.drawnSeat = -1; // 摸牌已打出/摸切
		// 摸牌位的交互代理随打出移除（其余 13 张代理与理牌后的固定槽位对齐）
		FengPanBlock.removeHandInteractor(level, origin, seat, p.hand.size() - 1);
		st.clearSelection(); // 选中牌随广播降下（客户端处理升降）
		p.tempFuriten = false; // 同巡振听到自己的打牌为止
		kuikaeBan[seat] = -1; // 已按规则打出，本巡食替限制解除
		int code = p.hand.remove(index);
		// 四风连打：各家第一切记录（此前无人鸣牌/拔北才有效；鸣牌后 anyCall=true 即不再成立）
		if (!anyCall && !finished[seat] && p.discards.isEmpty())
			firstDiscards[seat] = mcr.riichi_arise.game.TileFlag.base(code);
		boolean riichiDeclared = pendingRiichi; // 牌谱事件旗（置位在下方立直块消费）
		p.sortHand();
		p.river.add(code);
		p.discards.add(code); // 振听判定用：牌河中被鸣走的牌也要留档
		// 立直宣言牌被鸣后：下一张切牌改为横摆，补回立直标记
		if (st.riichiPending[seat]) {
			st.riichiPending[seat] = false;
			st.riichiRiverIdx[seat] = p.river.size() - 1;
		}
		if (pendingRiichi) {
			p.riichi = true;
			// 双立直 = 第一巡立直且无人鸣牌。用 anyCall 而非定时点：未摸牌的闲家在他人拔北后
			// 第一次摸牌时 discardCount 仍为 0（用 ==1 会判成假双立直），拔北已置 anyCall=true，
			// 这里即可一并否决拔北后其他人的双立直
			p.doubleRiichi = p.discardCount < 2 && !anyCall;
			st.riichiSticks[seat]++;
			st.riichiRiverIdx[seat] = p.river.size() - 1; // 宣言牌横摆渲染
			st.points[seat] -= 1000;
			p.points -= 1000;
			ippatsu[seat] = true;
			pendingRiichi = false;
			// boss 栏：最近一次行动（xxx立直）
			setBanner(p.name + "立直");
			// 宣言牌特效：按声明者「立直特效」个人设定（0 = 关闭）播放粒子环并通知客户端绘制
			// AI/空座不使用个人设定，固定「默认」特效
			int riichiStyle = EFFECT_STYLE_DEFAULT;
			if (seat >= 0 && seat < 4 && !st.aiSeat[seat] && st.players[seat] != null)
				riichiStyle = mcr.riichi_arise.game.MahjongTableSavedData.get(level)
						.getRiichiEffect(st.players[seat], 2);
			riichiStyle = resolveEffectStyle(riichiStyle); // 随机档：触发时取一次具体样式
			Vec3 riichiTilePos = FengPanBlock.riverTilePos(level, origin, seat, st.riichiRiverIdx[seat]);
			if (riichiStyle > 0) {
				FengPanBlock.spawnRiichiBurst(level, origin, riichiTilePos);
				var riichiNotice = new mcr.riichi_arise.network.RiichiEffectPayload.Notice(origin, seat, riichiStyle,
						riichiTilePos.x, riichiTilePos.y, riichiTilePos.z);
				for (int s = 0; s < pc(); s++) {
					ServerPlayer p2 = st.playerOf(level, s);
					if (p2 != null && !ps[s].ai)
						mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(p2, riichiNotice);
				}
			}
			broadcast(Component.translatable("message.riichi_arise.riichi_chat", p.name).getString());
			voiceEvent(seat, p.doubleRiichi ? mcr.riichi_arise.voice.VoiceEvents.DRICH
					: mcr.riichi_arise.voice.VoiceEvents.RICH); // 天凤式角色语音：两立直 / 立直宣言
			// 立直音效：敲铁砧
			Vec3 c = FengPanBlock.tableCenter(level, origin);
			level.playSound(null, c.x, c.y, c.z, SoundEvents.ANVIL_USE, SoundSource.PLAYERS, 0.6f, 1.3f);
		}
		// 紫水晶之间：庄家本局首切后，从牌山翻开接下来的 3 张建立备选牌区
		if (amethystMode && !candidatesReady && seat == dealerSeat())
			revealCandidates();
		st.clearSelection();
		writeBack();
		// T 行：切牌事件（旗 r = 本巡宣言立直；紫水晶之间追加第 6 段 = 实际摸入的牌，供回放还原手牌）
		String turnDetail = MahjongTileNotation.format(List.of(code));
		if (amethystMode && lastDrawnCode >= 0)
			turnDetail += "|" + (riichiDeclared ? "r" : "") + "|" + lastDrawnCode;
		else if (riichiDeclared)
			turnDetail += "|r";
		MahjongGameLog.turnEvent(level, origin, seat, "d", turnDetail);
		Vec3 riverPos = FengPanBlock.riverTilePos(level, origin, seat, st.riverCodes(seat).size() - 1);
		level.playSound(null, riverPos.x, riverPos.y, riverPos.z,
				SoundEvents.DECORATED_POT_INSERT_FAIL, SoundSource.PLAYERS, 0.9f, 1.25f);
		// 开响应窗口（无人可选 → 直接下家）；AI 刚立直宣言后打出的牌额外停 1s 再推进（观感节奏）
		openClaimWindow(seat, code, ps[seat].ai && riichiDeclared);
	}

	/** 超时自动处理：可自摸则自动胡牌（倒计时结束自动胡），否则摸切（打最右一张）。
	 *  超时若处于立直宣言待选：取消宣言（不替玩家自动成立立直），再常规摸切。 */
	public void autoDiscard() {
		// 紫水晶之间：选牌阶段超时 → 自动替玩家选择（优先能自摸的，否则按牌效）
		if (pickPending && turn >= 0) {
			aiPickCandidate(turn);
			return;
		}
		if (!waitingDiscard || turn < 0)
			return;
		if (pendingRiichi)
			pendingRiichi = false;
		if (justDrew && (canWinNow(turn, true) || firstTurnShapeWin(turn))) {
			clearAllOptions();
			doTsumo(turn);
			return;
		}
		playerDiscard(turn, autoDiscardIndex(turn));
	}

	// ==================================================================
	// 响应窗口
	// ==================================================================

	/** 打出后开响应窗口：荣和 > 碰/明杠 > 吃（下家），先响应先生效；多家可同时荣和 */
	private void openClaimWindow(int discarder, int tile, boolean pauseAdvance) {
		if (st.mirrorAll)
			return; // 整桌投影：吃碰杠/荣和判定由外部牌谱决定，牌桌不开响应窗口、不推进下家
		claimDiscarder = discarder;
		claimTile = tile;
		discarderSeat = discarder; // 延迟副露决策任务引用
		claimWindowEnd = level.getGameTime() + CLAIM_WINDOW_TICKS;
		claimShortEnd = 0; // 选项收集完由 armClaimTiming 统一设定
		chiCombos.clear();
		pendingRons.clear();
		boolean anyHumanOption = false;
		// 剧本（临时）：换牌前三家还是随机手牌，禁止任何响应（防误荣和把戏搅黄）；
		// 换牌后仍不提供吃碰杠（只保留 AI 荣和，保证玩家打出发时三家能荣和）
		boolean filmQuiet = film != null && !film.isInjected();
		for (int seat = 0; seat < pc(); seat++) {
			claimOptions[seat] = null;
			if (seat == discarder)
				continue;
			if (finished[seat])
				continue; // 青金石：已和牌退出者不参与吃碰杠/荣和响应
			List<String> opts = new ArrayList<>();
			// 荣和：荣和别人打出的牌（地和只成立于自摸，荣和不另开分支）
			if (!filmQuiet && canRon(seat)) {
				opts.add("ron");
				if (ps[seat].ai)
					scheduleAiRon(seat); // AI 停 0.5s 再宣布和牌
			}
			if (!ps[seat].riichi && film == null && !st.noClaims[seat]) {
				// 红五与普通五等价计数（如手里 1 红5 + 2 普通5 也可碰红5声明牌）
				int equiv = 0;
				for (int c : ps[seat].hand)
					if (sameTile(c, tile))
						equiv++;
				if (equiv >= 2)
					opts.add("pon");
				// 明杠需能摸岭上牌；紫水晶之间牌山不足补充时不再提供
				if (equiv >= 3 && kongAllowed())
					opts.add("minkan");
				// 吃：仅下家、数牌；三麻禁吃（雀魂规则，不生成 chi 选项）
				if (pc() == 4 && seat == (discarder + 1) % 4
						&& mcr.riichi_arise.game.TileFlag.base(tile) < 30) {
						int t = mcr.riichi_arise.game.TileFlag.base(tile);
						t = t == 0 ? 5 : t;
						if (t / 10 < 3) {
							for (int[] combo : chiCandidates(ps[seat].hand, t)) {
								chiCombos.add(combo);
								// token 携带完整三张（声明牌 + 手牌两张），HUD 画组合区分不同吃法
								opts.add("chi:" + (chiCombos.size() - 1) + ":" + tile + ","
										+ combo[0] + "," + combo[1]);
							}
						}
					}
			}
			if (!opts.isEmpty()) {
				claimOptions[seat] = opts;
				if (!ps[seat].ai) {
					// 自动和牌：可荣和立即宣布（复用 AI 延迟宣言节奏，窗口期保护一致）
					if (st.autoWin[seat] && opts.contains("ron"))
						scheduleAiRon(seat);
					anyHumanOption = true;
					// 外部程序（net 接入）：无 ServerPlayer，响应选项由 net 层推送
					if (st.externalUuids.contains(ps[seat].uuid)) {
						if (st.mirrorUuids.contains(ps[seat].uuid))
							mcr.riichi_arise.net.RichiNetManager.pushMirrorClaim(this, seat, withClaimTile(opts));
						else
							mcr.riichi_arise.net.RichiNetManager.pushClaimOptions(this, seat, withClaimTile(opts));
					} else {
						ServerPlayer p = st.playerOf(level, seat);
						if (p != null) {
							mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin,
									String.join(";", withClaimTile(opts)));
							playOptionSound(p); // 待副露提示音：仅该玩家听得见（不公开谁可副露）
						}
						// 等待倒计时只推给该家（不公开）：短考秒数 + 长考银行
						sendClaimCountdown(seat,
								RichiTableState.THINK_PRESETS[st.thinkIdx][0],
								(st.longBank[seat] + 19) / 20);
					}
				}
			}
		}
		// AI 副露决策（按流派：仅 3 御无双不副露；2 门清流副露权重低，走 bestMeld 高门槛）：
		// 荣和优先级最高（已在 pendingRons/延迟宣言）；有人可荣和时 AI 不副露（不抢人类荣和机会），
		// 有人可碰/杠时 AI 不吃。决策延迟按速度档执行（快=立即，中/慢停顿后再吃碰）
		armClaimTiming();
		// 只有 AI 真有吃/碰/杠候选时才需要"停顿思考"：没有候选时直接推进下家，
		// 不让回合交接白等 10*速度档 的决策延迟（该延迟长度恰好与切牌移动动画相同，观感像在等动画播完）
		boolean anyAiClaimOption = false;
		for (int s = 0; s < pc(); s++) {
			List<String> opts = claimOptions[s];
			if (!ps[s].ai || opts == null)
				continue;
			for (String o : opts)
				if (!"ron".equals(o)) {
					anyAiClaimOption = true;
					break;
				}
		}
		if (pendingRons.isEmpty() && aiRonPending == 0 && anyAiClaimOption) {
			aiMeldPending++;
			schedule(10 * aiMul(), () -> {
				aiMeldPending--;
				if (claimWindowEnd <= 0 || discarderSeat < 0)
					return;
				int dsc = discarderSeat;
				boolean humanRon = false, humanMeld = false;
				for (int s = 0; s < pc(); s++) {
					if (ps[s].ai || claimOptions[s] == null)
						continue;
					if (claimOptions[s].contains("ron"))
						humanRon = true;
					if (claimOptions[s].contains("pon") || claimOptions[s].contains("minkan"))
						humanMeld = true;
				}
				if (humanRon)
					return; // 有人类可荣和：AI 不副露/不抢荣和（AI 荣和已在开窗时延迟宣言）
				for (int seat = 0; seat < pc(); seat++) {
					if (!ps[seat].ai || seat == dsc || claimOptions[seat] == null)
						continue;
					int flow = Math.floorMod(st.aiFlows[seat], RiichiBot.FLOW_COUNT);
					if (flow == 3)
						continue; // 御无双：不副露（门清流副露权重低，仍在 bestMeld 内按高门槛取舍）
					List<String> opts = claimOptions[seat];
					// 场况：巡目 / 手内宝牌（明杠取舍与鸣牌评估共用）
					int turns = ps[0].river.size() + ps[1].river.size() + ps[2].river.size()
							+ ps[3].river.size();
					List<Integer> doraInds = wall.revealedDoras();
					int ownDora = 0;
					for (int raw : ps[seat].hand) {
						int c = mcr.riichi_arise.game.TileFlag.base(raw);
						if (c == 0 || c == 10 || c == 20)
							ownDora++; // 赤5
						for (int ind : doraInds)
							if (c == wall.doraTileOf(ind)) { // 三麻感知映射（万子 1↔9）
								ownDora++;
								break;
							}
					}
					if (opts.contains("minkan")) {
						boolean opponentRiichi = false;
						for (int s = 0; s < pc(); s++)
							if (s != seat && ps[s].riichi) {
								opponentRiichi = true;
								break;
							}
						// 明杠取舍：门清高价值手牌/防守流对立直时不开明杠；
						// 不开时继续尝试碰/吃（没有候选则进入下一家），不会卡住决策
						if (RiichiBot.shouldOpenMinkan(ps[seat], ps[seat].hand, turns, ownDora,
								opponentRiichi, flow)) {
							execAiMeld(seat, Fuuro.Type.MINKAN, null);
							return;
						}
					}
					boolean canChi = !humanMeld && opts.stream().anyMatch(t -> t.startsWith("chi:"));
					if (opts.contains("pon") || canChi) {
						// CalculateMeld 鸣牌评估：与不鸣牌基线分比较（场况：巡目/手内宝牌/场风/自风）
						int selfWind = 27 + Math.floorMod(seat - dealerSeat(), pc());
						TileEfficiency.MeldOption m = RiichiBot.bestMeld(ps[seat], buildVisible34(seat),
								claimTile, canChi, turns, ownDora, 27 + st.roundWind, selfWind, flow);
						if (m != null && (!m.pon || opts.contains("pon"))) {
							execAiMeld(seat, m.pon ? Fuuro.Type.PON : Fuuro.Type.CHII,
									m.pon ? null : m.selfCodes);
							return;
						}
					}
				}
				// 无 AI 副露：若窗口本应由本方法收口且人类已全部表态，则收口
				boolean anyHuman = false;
				for (int s = 0; s < pc(); s++)
					if (!ps[s].ai && claimOptions[s] != null)
						anyHuman = true;
				if (!anyHuman && pendingRons.isEmpty() && aiRonPending == 0) {
					claimWindowEnd = 0;
					advanceAfterDiscard(pauseAdvance, discarder);
				}
			});
			return;
		}
		if (!anyHumanOption && pendingRons.isEmpty() && aiRonPending == 0 && aiMeldPending == 0) {
			claimWindowEnd = 0;
			advanceAfterDiscard(pauseAdvance, discarder);
		} else {
			resolveWindow(); // 有 AI 荣和宣言且人类均已表态 → 立即多家结算
		}
	}

	/** AI 荣和延迟宣言（按速度档制造"宣布和牌"节奏；期间响应窗口不收口） */
	private void scheduleAiRon(int seat) {
		aiRonPending++;
		schedule(10 * aiMul(), () -> {
			aiRonPending--;
			if (claimWindowEnd <= 0 || claimOptions[seat] == null || !claimOptions[seat].contains("ron"))
				return;
			pendingRons.add(seat);
			claimOptions[seat] = null;
			swingIfNpc(seat); // NPC 荣和宣言挥手
			resolveWindow();
		});
	}

	/** AI 吃决策已并入 RiichiBot.bestMeld（CalculateMeld 鸣牌评估，综合分取舍） */

	/** AI 执行副露（等价 tryClaim 的碰/杠/吃路径） */
	private void execAiMeld(int seat, Fuuro.Type type, int[] chiPair) {
		swingIfNpc(seat); // NPC 副露挥手
		claimWindowEnd = 0;
		clearAllOptions();
		doOpenMeld(seat, type, claimTile, chiPair);
	}

	/**
	 * 响应窗口收口判定：人类全部表态后——有多家荣和 → 统一结算；
	 * 抢杠窗口无人荣和 → 杠家继续岭上；否则正常推进下家。
	 */
	private void resolveWindow() {
		if (claimWindowEnd <= 0)
			return;
		if (aiRonPending > 0)
			return; // 有 AI 荣和待宣言（0.5s 延迟），窗口保持开放
		for (int s = 0; s < pc(); s++)
			if (!ps[s].ai && claimOptions[s] != null)
				return; // 还有未表态的人类
		claimWindowEnd = 0;
		if (!pendingRons.isEmpty()) {
			List<Integer> winners = new ArrayList<>(pendingRons);
			pendingRons.clear();
			boolean wasChankan = chankanWindow;
			boolean wasKita = kitaWindow; // 抢北荣和：特效位置指向被抢的那张北（见 doMultiRon）
			chankanWindow = false;
			kitaWindow = false; // 抢北荣和：chankanFlag 保持 false（抢北不加抢杠番，见 openKitaWindow）
			chankanFlag = wasChankan; // 结算时保持抢杠标记
			doMultiRon(winners, wasKita);
			chankanFlag = false;
		} else if (chankanWindow) {
			chankanWindow = false;
			chankanFlag = false;
			finishKong(chankanKongSeat);
		} else if (kitaWindow) {
			// 抢北无人荣和 → 拔北家继续（岭上补牌已在 actionKita 摸入手中）
			kitaWindow = false;
			finishKita(kitaSeat);
		} else {
			closeWindowAndAdvance();
		}
	}

	/** 吃组合枚举：hand 中能与 tile 组成顺子的两两组合（tile 可为最小/中间/最大张） */
	private List<int[]> chiCandidates(List<Integer> hand, int tile) {
		List<int[]> result = new ArrayList<>();
		tile = mcr.riichi_arise.game.TileFlag.base(tile);
		int suit = tile / 10, d = tile % 10 == 0 ? 5 : tile % 10; // 红五(0/10/20)按 5 计
		// 组合 1：tile 为最小（d+1, d+2）；组合 2：中间（d-1, d+1）；组合 3：最大（d-2, d-1）
		int[][] wants = { { d + 1, d + 2 }, { d - 1, d + 1 }, { d - 2, d - 1 } };
		for (int[] w : wants) {
			if (w[0] < 1 || w[1] > 9)
				continue;
			int a = findCode(hand, suit * 10 + w[0]);
			int b = findCode(hand, suit * 10 + w[1], a);
			if (a >= 0 && b >= 0)
				result.add(new int[] { hand.get(a), hand.get(b) });
		}
		return result;
	}

	private int findCode(List<Integer> hand, int code) {
		return findCode(hand, code, -1);
	}

	private int findCode(List<Integer> hand, int code, int exclude) {
		for (int i = 0; i < hand.size(); i++)
			if (i != exclude && mcr.riichi_arise.game.TileFlag.base(hand.get(i)) == code)
				return i;
		// 找 5 时可用红五（code-5）替代
		if (code % 10 == 5 && code < 30) {
			for (int i = 0; i < hand.size(); i++)
				if (i != exclude && mcr.riichi_arise.game.TileFlag.base(hand.get(i)) == code - 5)
					return i;
		}
		return -1;
	}

	/** 窗口超时：清窗口 → 下家（各家响应超时跳过也视作无人鸣牌，途中流局照常判定） */
	private void closeWindowAndAdvance() {
		claimWindowEnd = 0;
		claimDiscarder = -1;
		claimTile = -1;
		clearAllOptions();
		if (checkSuuchaRiichi() || checkSuufonRenda())
			return;
		advanceTurn();
	}

	/** 无人鸣牌 → 下家回合（一发标记保留：立直一巡内有效，直到该家再次打牌才过期） */
	private void advanceTurn() {
		beginTurn(nextActiveSeat((turn + 1) % pc())); // 三麻轮转跳过北家座位（0→1→2→0）
	}

	/**
	 * 四家立直判定（切牌响应窗口关闭且无人响应时调用）：四麻全员宣言立直 → 途中流局，
	 * 全员亮牌（含未听家）。立直棒留存桌面，庄家连庄、本场+1。三麻无四家立直（雀魂规则）。
	 * 返回 true 表示已触发流局。
	 *
	 * <p>硬性条件：现存立直家数量必须恰为 4（四人同时立直）。青金石之间（修罗之战）有人和牌退出后
	 * 桌上只剩 3 家，此时剩余三家全部立直只是"三家立直"，不构成四家立直，不得途中流局——
	 * 因此已和牌退出的座位不跳过、而是直接判不成立（退出者已不可能补齐第 4 家）。</p>
	 */
	private boolean checkSuuchaRiichi() {
		if (pc() != 4)
			return false; // 三麻只有三家，无四家立直
		int riichiCount = 0;
		for (int s = 0; s < pc(); s++) {
			if (finished[s])
				return false; // 已有人和牌退出：本局不可能再凑满 4 家立直
			if (ps[s].riichi)
				riichiCount++;
		}
		if (riichiCount != 4)
			return false; // 立直家数量不足 4（硬性要求）
		int[] all = new int[pc()];
		for (int s = 0; s < pc(); s++)
			all[s] = s;
		finishRound("message.riichi_arise.suucha_riichi", "", "", "", new int[0], all);
		broadcast(Component.translatable("message.riichi_arise.suucha_riichi").getString());
		return true;
	}

	/**
	 * 四风连打判定（切牌响应窗口关闭且无人响应时调用）：四麻开局各家第一切均为同一张风牌 → 途中流局。
	 * 任一副露/拔北（anyCall）后不再成立；第四家的该牌被荣和时不成立。三麻无四风连打。
	 * 立直棒留存桌面，庄家连庄、本场+1。返回 true 表示已触发流局。
	 */
	private boolean checkSuufonRenda() {
		if (pc() != 4 || anyCall)
			return false;
		int wind = -1;
		for (int s = 0; s < 4; s++) {
			int f = firstDiscards[s];
			if (f < 30 || f > 33)
				return false; // 未打出或非风牌
			if (wind == -1)
				wind = f;
			else if (wind != f)
				return false;
		}
		finishRound("message.riichi_arise.suufon_renda", "", "", "", new int[0]);
		broadcast(Component.translatable("message.riichi_arise.suufon_renda").getString());
		return true;
	}

	/** 青金石之间（修罗之战）：跳过已和牌退出的座位，取下一个仍在局中的座位。
	 *  非青金石时 finished 恒为 false（返回原座位），即等价于原逻辑。 */
	private int nextActiveSeat(int from) {
		int s = ((from % pc()) + pc()) % pc();
		for (int i = 0; i < pc(); i++) {
			if (!finished[s])
				return s;
			s = (s + 1) % pc();
		}
		return s; // 全员和牌退出的极端情形：返回原值，避免死循环（本局应已由终局条件收口）
	}

	/** 青金石之间：本局是否满足终了条件（已 3 人和牌 / 活跃座位 ≤1） */
	private boolean lazuriteHandOver() {
		// 击飞：任一家点数为负 → 本局立即结束（点数每家和牌即时变动，结算界面延后到本局正式结束统一展示）
		if (st.tobi)
			for (int i = 0; i < pc(); i++)
				if (st.points[i] < 0)
					return true;
		if (winCount >= 3)
			return true;
		int active = 0;
		for (int i = 0; i < pc(); i++)
			if (!finished[i])
				active++;
		return active <= 1;
	}

	/** 本巡推进下家；pause=true（AI 刚立直宣言后打牌）时额外停 1s 再推进，便于看清宣言；副露的 1s 停顿在切牌前 */
	private void advanceAfterDiscard(boolean pause, int discarder) {
		// 途中流局判定（切牌无人响应时点）：四家立直 / 四风连打
		if (checkSuuchaRiichi() || checkSuufonRenda())
			return;
		if (!pause) {
			advanceTurn();
			return;
		}
		schedule(20, () -> {
			// 期间已被其他路径推进（或进入结算）则不重复推进
			if (waitingDiscard || claimWindowEnd > 0 || turn != discarder)
				return;
			advanceTurn();
		});
	}

	// ==================================================================
	// 响应处理（吃/碰/明杠/荣和）
	// ==================================================================

	/** 玩家响应（先响应先生效；选项必须仍在窗口内且属于该玩家） */
	private void tryClaim(int seat, String action, int comboIdx) {
		if (claimWindowEnd <= 0 || seat == claimDiscarder)
			return;
		List<String> opts = claimOptions[seat];
		if (opts == null)
			return;
		switch (action) {
				case "ron" -> {
					if (!opts.contains("ron"))
						return;
					// 多家荣和：先记录，待全员表态后统一结算
					pendingRons.add(seat);
					claimOptions[seat] = null;
					ServerPlayer rp = st.playerOf(level, seat);
					if (rp != null)
						mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(rp, origin, "");
					resolveWindow();
				}
			case "pon", "minkan" -> {
				if (!opts.contains(action))
					return;
				claimWindowEnd = 0;
				clearAllOptions();
				doOpenMeld(seat, action.equals("pon") ? Fuuro.Type.PON : Fuuro.Type.MINKAN, claimTile, null);
			}
			case "chi" -> {
				// token 为完整三张格式（"chi:<idx>:<tile>,<a>,<b>"），须按前缀匹配组合索引
				// （全串 contains 永远失配 → 数字键吃牌静默无效；与 bestAiChi 的解析方式一致）
				String key = "chi:" + comboIdx + ":";
				if (comboIdx < 0 || comboIdx >= chiCombos.size() || opts.stream().noneMatch(t -> t.startsWith(key)))
					return;
				int[] combo = chiCombos.get(comboIdx);
				claimWindowEnd = 0;
				clearAllOptions();
				doOpenMeld(seat, Fuuro.Type.CHII, claimTile, combo);
			}
		}
	}

	/** 执行吃/碰/明杠：手牌移除对应牌 + 声明牌移出打牌者牌河 → 副露 → 打牌阶段（不摸牌） */
	private void doOpenMeld(int seat, Fuuro.Type type, int calledTile, int[] chiPair) {
		RiichiPlayer p = ps[seat];
		RiichiPlayer from = ps[claimDiscarder];
		int[] tiles;
		switch (type) {
			case CHII -> {
				// AI 给出的吃组合是不带透明标志的牌面 code：按牌面（忽略标志）移出手牌，保留实际 code（透明标志）
				int[] pair = new int[2];
				for (int k = 0; k < 2; k++) {
					for (int i = 0; i < p.hand.size(); i++)
						if (mcr.riichi_arise.game.TileFlag.same(p.hand.get(i), chiPair[k])) {
							pair[k] = p.hand.remove(i);
							break;
						}
				}
				tiles = new int[] { pair[0], pair[1], calledTile };
			}
			case PON -> tiles = takeMeldTiles(p, calledTile, 2);
			default -> tiles = takeMeldTiles(p, calledTile, 3); // MINKAN
		}
		// 声明牌移出打牌者牌河（渲染随整桌重建更新）
		if (!from.river.isEmpty())
			from.river.remove(from.river.size() - 1);
		// 被取走的若是该家立直宣言牌 → 取消横摆标记，该家下一张切牌改为横摆补回
		if (st.riichiRiverIdx[claimDiscarder] >= from.river.size()) {
			st.riichiRiverIdx[claimDiscarder] = -1;
			st.riichiPending[claimDiscarder] = true;
		}
		// 有人鸣牌 → 全部一发失效；双立直判定失效
		java.util.Arrays.fill(ippatsu, false);
		anyCall = true;
		// 食替（可选）：吃/碰后当巡不能打出所鸣的同一张牌
		if (st.kuikae && (type == Fuuro.Type.CHII || type == Fuuro.Type.PON)) {
			int b = mcr.riichi_arise.game.TileFlag.base(calledTile);
			kuikaeBan[seat] = b == 0 ? 5 : b;
		}
		st.drawnSeat = -1; // 副露家未摸牌（声明牌不在手牌中）
		p.melds.add(new Fuuro(type, tiles, calledTile, claimDiscarder));
		// T 行：吃(c)/碰(p)/明杠(k)
		MahjongGameLog.turnEvent(level, origin, seat,
				type == Fuuro.Type.CHII ? "c" : type == Fuuro.Type.PON ? "p" : "k",
				MahjongTileNotation.format(java.util.Arrays.stream(tiles).boxed().toList())
						+ "|" + claimDiscarder);
		// boss 栏：最近一次行动（xxx碰 / xxx吃 / xxx杠）
		setBanner(p.name + (type == Fuuro.Type.CHII ? "吃" : type == Fuuro.Type.PON ? "碰" : "杠"));
		writeBack();
		clearAllOptions();
		if (type == Fuuro.Type.MINKAN && checkSpecRyuukyoku())
			return; // 四槓散了：途中流局（不再岭上摸牌/播报鸣牌）
		if (type == Fuuro.Type.MINKAN)
			finishKong(seat); // 明杠：与暗杠/加杠一致，岭上摸牌 + 揭新宝
		else
			startDiscardPhase(seat, false, -1, type == Fuuro.Type.PON); // 碰后当巡标记：禁拔北
		messageTable("message.riichi_arise.called", p.name);
		broadcast(Component.translatable("message.riichi_arise.called_chat", p.name, tileName(calledTile)).getString());
		// 天凤式角色语音：吃/碰（明杠的杠语音在 finishKong 内播，避免重复）
		if (type == Fuuro.Type.CHII)
			voiceEvent(seat, mcr.riichi_arise.voice.VoiceEvents.CHI);
		else if (type == Fuuro.Type.PON)
			voiceEvent(seat, mcr.riichi_arise.voice.VoiceEvents.PON);
		// 鸣牌音效：吃 = 吃完食物；碰 = 末影珍珠触地；明杠 = 铁砧放置（finishKong 内已放，避免双重）
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		if (type != Fuuro.Type.MINKAN) {
			var sound = switch (type) {
				case CHII -> SoundEvents.PLAYER_BURP;
				case PON -> SoundEvents.ENDERMAN_TELEPORT;
				default -> SoundEvents.ANVIL_LAND;
			};
			level.playSound(null, c.x, c.y, c.z, sound, SoundSource.PLAYERS, 1.0f, 1.0f);
		}
	}

	/**
	 * 碰/明杠取牌：手牌中与声明牌同种（红五与普通五等价）的 count 张移入副露，
	 * 红五优先（红宝牌立即可见），避免声明牌为红五时按原码匹配凑不齐三张。
	 */
	private int[] takeMeldTiles(RiichiPlayer p, int calledTile, int count) {
		int[] tiles = new int[count + 1];
		tiles[0] = calledTile;
		int n = 1;
		for (int i = 0; i < p.hand.size() && n < tiles.length; i++)
			if (sameTile(p.hand.get(i), calledTile)) {
				tiles[n++] = p.hand.get(i);
				p.hand.remove(i--);
			}
		return tiles;
	}

	// ==================================================================
	// 杠（暗杠/加杠，明杠走 doOpenMeld）
	// ==================================================================

	/** 同种牌判定（红五 0/10/20 与普通五 5/15/25 视为同牌；忽略透明/万能标志） */
	private static boolean sameTile(int a, int b) {
		return normCode(a) == normCode(b);
	}

	/**
	 * 自动摸切用的末张下标：跳过万能牌（青金石之间固定留手，不可打出），
	 * 食替生效时再跳过被禁止的牌，取最靠右的可用牌（避免超时/自动流程卡住）。
	 */
	private int autoDiscardIndex(int seat) {
		List<Integer> hand = ps[seat].hand;
		int ban = st.kuikae ? kuikaeBan[seat] : -1;
		int lastNormal = -1;
		for (int i = hand.size() - 1; i >= 0; i--) {
			int c = hand.get(i);
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue; // 万能牌固定留手，不可打出
			if (lastNormal < 0)
				lastNormal = i;
			if (ban < 0 || !sameTile(c, ban))
				return i;
		}
		return lastNormal; // 异常兜底：至少打出一张可用牌，避免卡住
	}

	/** 暗杠候选：手牌中某牌恰有 4 张，返回手牌中该张实际 code（带透明标志，便于按值移出） */
	private int findAnkan(int seat) {
		int[] count = new int[37];
		for (int c : ps[seat].hand) {
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue; // 万能牌不可暗杠
			count[normCode(c)]++; // 红五 0/10/20 并入普通五 5/15/25 计数
		}
		for (int c = 0; c < 37; c++)
			if (count[c] == 4) {
				for (int h : ps[seat].hand)
					if (normCode(h) == c)
						return h; // 返回实际手牌 code（保留透明标志）
			}
		return -1;
	}

	/** 加杠候选：已有碰副露 + 手牌中有同种牌（红五/普通五互通），返回手牌中实际 code */
	private int findKakan(int seat) {
		RiichiPlayer p = ps[seat];
		if (p.riichi)
			return -1;
		for (Fuuro f : p.melds) {
			if (f.type != Fuuro.Type.PON)
				continue;
			for (int h : p.hand)
				if (sameTile(h, f.calledTile))
					return h; // 返回实际手牌 code（保留透明标志）
		}
		return -1;
	}

	private void doKong(int seat, String kind, int code) {
		// 时机守卫：杠只能在自家摸牌回合宣布（吃碰后未摸牌的第一打不接受任何杠请求，
		// 防止外部接入/过期选项绕过 sendSelfOptions 的过滤）
		if (!justDrew) {
			ServerPlayer hp = st.playerOf(level, seat);
			if (hp != null)
				hp.sendOverlayMessage(Component.translatable("message.riichi_arise.kan_not_draw_turn"));
			return;
		}
		// 岭上/补充守卫：杠必须能摸岭上补牌；紫水晶之间还要求牌山足够补充备选牌区
		if (!kongAllowed()) {
			ServerPlayer hp = st.playerOf(level, seat);
			if (hp != null)
				hp.sendOverlayMessage(Component.literal(amethystMode && candidatesReady
						? "§c牌山剩余不足，无法开杠" : "§c岭上牌已耗尽，无法杠"));
			return;
		}
		swingIfNpc(seat);
		if (code < 0)
			return;
		RiichiPlayer p = ps[seat];
		st.drawnSeat = -1; // 摸进的牌被杠消耗（岭上摸牌后由 startDiscardPhase 重新置位）
		Fuuro fuuro;
		if (kind.equals("ankan")) {
			int n = 0;
			int[] tiles = new int[4];
			for (int i = p.hand.size() - 1; i >= 0 && n < 4; i--) {
				if (sameTile(p.hand.get(i), code)) {
					tiles[n++] = p.hand.get(i); // 保留每张实际 code（透明标志）
					p.hand.remove(i);
				}
			}
			if (n < 4)
				return;
			fuuro = new Fuuro(Fuuro.Type.ANKAN, tiles, code, seat);
		} else { // kakan：找同 code 的碰副露升级
			Fuuro pon = null;
			for (Fuuro f : p.melds) {
				if (f.type == Fuuro.Type.PON && sameTile(f.calledTile, code)) {
					pon = f;
					break;
				}
			}
			if (pon == null || !p.hand.contains(code))
				return;
			p.hand.remove(Integer.valueOf(code));
			int[] tiles = new int[4];
			System.arraycopy(pon.tiles, 0, tiles, 0, 3);
			tiles[3] = code;
			p.melds.remove(pon);
			fuuro = new Fuuro(Fuuro.Type.KAKAN, tiles, code, pon.fromSeat);
		}
		p.melds.add(fuuro);
		anyCall = true;
		// boss 栏：最近一次行动（xxx暗杠 / xxx加杠）
		setBanner(p.name + (kind.equals("ankan") ? "暗杠" : "加杠"));
		// T 行：暗杠(a 四张)/加杠(g 一张)
		MahjongGameLog.turnEvent(level, origin, seat, kind.equals("ankan") ? "a" : "g",
				MahjongTileNotation.format(java.util.Arrays.stream(fuuro.tiles).boxed().toList()));
		broadcast(Component.translatable("message.riichi_arise.kong_chat", p.name, tileName(code)).getString());
		// 加杠 → 抢杠检查：他家可荣和该张则开抢杠窗口，无人抢才岭上摸牌
		if (kind.equals("kakan")) {
			List<Integer> claimers = new ArrayList<>();
			for (int s = 0; s < pc(); s++)
				if (s != seat && canRonTile(s, code))
					claimers.add(s);
			if (!claimers.isEmpty()) {
				openChankanWindow(seat, code, claimers);
				return;
			}
		}
		if (checkSpecRyuukyoku())
			return; // 四槓散了：途中流局（不再岭上摸牌）
		finishKong(seat);
	}

	/** 抢杠窗口开启：仅允许荣和该加杠张；全员响应后统一结算 */
	private void openChankanWindow(int kongSeat, int tile, List<Integer> claimers) {
		chankanWindow = true;
		chankanFlag = true;
		chankanKongSeat = kongSeat;
		claimDiscarder = kongSeat;
		claimTile = tile;
		claimWindowEnd = level.getGameTime() + CLAIM_WINDOW_TICKS;
		claimShortEnd = 0;
		pendingRons.clear();
		chiCombos.clear();
		for (int s : claimers) {
			if (finished[s])
				continue; // 青金石：已和牌退出者不可抢杠
			claimOptions[s] = List.of("ron");
			if (ps[s].ai) {
				scheduleAiRon(s); // AI 抢杠同样停 0.5s 再宣布
			} else {
				ServerPlayer p = st.playerOf(level, s);
				if (p != null) {
					mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "ron:" + tile);
					playOptionSound(p);
					sendClaimCountdown(s, RichiTableState.THINK_PRESETS[st.thinkIdx][0],
							(st.longBank[s] + 19) / 20);
				}
			}
		}
		armClaimTiming();
		writeBack();
		resolveWindow();
	}

	/** 杠收尾：岭上摸牌 + 揭新宝（明牌）+ 进入打牌阶段 */
	private void finishKong(int seat) {
		RiichiPlayer p = ps[seat];
		// 紫水晶之间：岭上摸牌同样改为从备选牌区选择（选中后计岭上开花）
		if (amethystMode && candidatesReady) {
			wall.revealNextDora();
			st.revealedIndicators = wall.revealedIndicatorCount();
			writeBack();
			clearAllOptions();
			openCandidatePick(seat, true);
			voiceEvent(seat, mcr.riichi_arise.voice.VoiceEvents.KAN);
			Vec3 c = FengPanBlock.tableCenter(level, origin);
			level.playSound(null, c.x, c.y, c.z, SoundEvents.ANVIL_LAND, SoundSource.PLAYERS, 0.6f, 1.0f);
			return;
		}
		int rinshan = wall.rinshanDraw();
		if (rinshan >= 0)
			p.hand.add(rinshan);
		wall.revealNextDora();
		st.revealedIndicators = wall.revealedIndicatorCount();
		rinshanFlag = true;
		lastTileHand = wall.isEmpty();
		writeBack();
		clearAllOptions();
		startDiscardPhase(seat, true, rinshan, false);
		voiceEvent(seat, mcr.riichi_arise.voice.VoiceEvents.KAN); // 天凤式角色语音：杠（暗杠/加杠/明杠统一在此）
		// 杠音效：铁砧放置
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		level.playSound(null, c.x, c.y, c.z, SoundEvents.ANVIL_LAND, SoundSource.PLAYERS, 0.6f, 1.0f);
	}

	// ==================================================================
	// 拔北（三麻专用）
	// ==================================================================

	/** 是否可拔北（三麻）：手中持有北风 + 岭上有余 + 非碰后当巡。
	 *  立直家也可拔北，但只能拔刚摸到的那张北（手牌最右一张 = 北）；未立直时手中任意北均可拔。 */
	private boolean canKita(int seat) {
		if (pc() != 3 || discardFromPon)
			return false; // 仅三麻；玻璃之间同样允许拔北
		if (amethystMode && candidatesReady) {
			// 紫水晶之间：拔北后的补牌来自备选牌区（被选走的空位会在下一次摸牌开始时由牌山补上），
			// 既无剩余备选牌、牌山也不够补充时不能拔北
			if (!hasCandidates() && wall.remaining() < 3)
				return false;
		} else if (wall.rinshanRemaining() <= 0) {
			return false; // 岭上耗尽禁止拔北（北风横牌需岭上补牌）
		}
		if (ps[seat].riichi)
			return justDrew && !ps[seat].hand.isEmpty()
					&& mcr.riichi_arise.game.TileFlag.base(ps[seat].hand.get(ps[seat].hand.size() - 1)) == TILE_PEI;
		return countIn(ps[seat].hand, TILE_PEI) > 0;
	}

	/** 执行拔北（三麻）：手中北风移出 → 摸岭上补牌（不揭新宝牌）→ 抢北窗口（无人抢则继续打牌）。
	 *  拔北后一发全体失效、天地和作废；拔北本身不破坏门清、不计入副露。 */
	private void actionKita(int seat) {
		if (!waitingDiscard || turn != seat || !canKita(seat))
			return;
		swingIfNpc(seat);
		RiichiPlayer p = ps[seat];
		int peiIdx = -1;
		for (int i = 0; i < p.hand.size(); i++)
			if (mcr.riichi_arise.game.TileFlag.base(p.hand.get(i)) == TILE_PEI) {
				peiIdx = i;
				break;
			}
		if (peiIdx < 0)
			return;
		// 玻璃之间：拔出的北有可能是该种的"普通牌"，逐张记录其透明位（渲染按位选玻璃/普通牌体）
		boolean peiGlass = mcr.riichi_arise.game.TileFlag.isGlass(p.hand.get(peiIdx));
		p.hand.remove(peiIdx);
		p.kitaCount++;
		int kitaBit = st.kita[seat];
		st.kita[seat]++;
		if (peiGlass)
			st.kitaGlass[seat] |= 1 << Math.min(30, kitaBit);
		tenhouVoid = true; // 本局已拔北：天地和不再成立（雀魂规则）
		anyCall = true; // 拔北同鸣牌：此后不能再成立双立直
		kyuushuAvailable = false; // 拔北后九种九牌途中流局作废
		java.util.Arrays.fill(ippatsu, false); // 拔北为一巡内行动：一发全体失效
		// T 行：拔北（b + 北风牌面，三麻牌谱专用事件）
		MahjongGameLog.turnEvent(level, origin, seat, "b", MahjongTileNotation.format(List.of(TILE_PEI)));
		setBanner(p.name + "拔北"); // boss 栏：最近一次行动
		broadcast(p.name + " 拔北 " + tileName(TILE_PEI));
		// 摸岭上补牌（不调 revealNextDora：拔北不翻新宝牌）；此后自摸可成立岭上开花。
		// 紫水晶之间：岭上补牌同样改为从备选牌区选择（选中后由 pickCandidate 置岭上标记）
		boolean amethystPick = amethystMode && candidatesReady;
		int rinshan = -1;
		if (amethystPick) {
			p.sortHand();
			rinshanFlag = false;
			lastTileHand = false;
		} else {
			rinshan = wall.rinshanDraw();
			if (rinshan >= 0)
				p.hand.add(rinshan);
			// 拔北后立刻理牌：移出北风 + 追加岭上牌会让手牌乱序；连续拔北时若不理牌会一直保持错位。
			// 但必须保留末位 = 刚摸的岭上牌（立直摸切/摸切判定/摸牌位渲染都按末位认刚摸的牌，整手排序会切错牌）
			p.sortHandKeepingDrawn();
			rinshanFlag = true;
			lastTileHand = wall.isEmpty();
		}
		writeBack(); // 拔北数经快照 kita 字段同步（不算副露）
		voiceEvent(seat, mcr.riichi_arise.voice.VoiceEvents.BEI); // 天凤式角色语音：拔北（内置角色 act_babei）
		// 抢北检查：他家可荣和该张北风则开抢北窗口（复用抢杠窗口机制，不加抢杠番、不触发岭上开花）
		List<Integer> claimers = new ArrayList<>();
		for (int s = 0; s < pc(); s++)
			if (s != seat && canRonTile(s, TILE_PEI))
				claimers.add(s);
		if (!claimers.isEmpty()) {
			openKitaWindow(seat, claimers);
			return;
		}
		if (amethystPick) {
			openCandidatePick(seat, true);
			return;
		}
		resumeAfterKita(seat, rinshan);
	}

	/** 拔北后进入打牌阶段：AI 延迟 10 tick（先让岭上补牌/北风横牌渲染出来），人类立即继续。 */
	private void resumeAfterKita(int seat, int rinshan) {
		if (!ps[seat].ai) {
			startDiscardPhase(seat, true, rinshan, false);
			return;
		}
		schedule(10 * aiMul(), () -> {
			if (!waitingDiscard || turn != seat)
				return; // 期间被终局/换局打断
			startDiscardPhase(seat, true, rinshan, false);
		});
	}

	/** 抢北窗口开启：仅允许荣和该张拔出的北风（复用响应窗口机制；kitaWindow 标记，
	 *  chankanWindow/chankanFlag 保持 false → 荣和结算不加抢杠番）。全员响应后统一结算。 */
	private void openKitaWindow(int kitaBy, List<Integer> claimers) {
		kitaWindow = true;
		kitaSeat = kitaBy;
		claimDiscarder = kitaBy;
		claimTile = TILE_PEI;
		claimWindowEnd = level.getGameTime() + CLAIM_WINDOW_TICKS;
		claimShortEnd = 0;
		pendingRons.clear();
		chiCombos.clear();
		for (int s : claimers) {
			if (finished[s])
				continue; // 青金石：已和牌退出者不可抢北
			claimOptions[s] = List.of("ron");
			if (ps[s].ai) {
				scheduleAiRon(s); // AI 抢北同样停 0.5s 再宣布
			} else {
				ServerPlayer p = st.playerOf(level, s);
				if (p != null) {
					mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "ron:" + TILE_PEI);
					playOptionSound(p);
					sendClaimCountdown(s, RichiTableState.THINK_PRESETS[st.thinkIdx][0],
							(st.longBank[s] + 19) / 20);
				}
			}
		}
		armClaimTiming();
		resolveWindow();
	}

	/** 抢北无人荣和 → 拔北家继续：进入打牌阶段（岭上补牌已在 actionKita 摸入手中；AI 同样延迟 10 tick） */
	private void finishKita(int seat) {
		claimDiscarder = -1;
		claimTile = -1;
		clearAllOptions();
		// 紫水晶之间：抢北无人荣和 → 从备选牌区选择岭上补牌
		if (amethystMode && candidatesReady) {
			openCandidatePick(seat, true);
			return;
		}
		resumeAfterKita(seat, ps[seat].hand.isEmpty() ? -1 : ps[seat].hand.get(ps[seat].hand.size() - 1));
	}

	// ==================================================================
	// 荣和 / 自摸 / 流局 / 结算
	// ==================================================================

	/** 荣和结算（多家荣和支持）：放铳者按各家点数支付，本场费每家 300×本场，立直棒给最靠右的和牌者 */
	private void doMultiRon(List<Integer> winners, boolean kitaRon) {
		winners.sort(Integer::compareTo); // 结算按座次顺序展示
		long sticks = totalRiichiSticks() + st.carriedSticks * 1000L;
		// 立直棒归最靠近放铳者右边的和牌者（头跳；三麻无北家，沿参战座位轮转）
		int stickWinner = -1;
		for (int k = 1; k <= pc() && stickWinner < 0; k++)
			if (winners.contains((claimDiscarder + k) % pc()))
				stickWinner = (claimDiscarder + k) % pc();
		// 和牌特效位置：抢北 → 被抢的那张北（拔北家北风横牌末张）；普通荣和 → 放铳家河牌末张。
		// 河为空时取首格，避免 index=-1 导致位置越界
		Vec3 effectPos = kitaRon
				? FengPanBlock.kitaTilePos(level, origin, claimDiscarder,
						Math.max(0, st.kita[claimDiscarder] - 1))
				: FengPanBlock.riverTilePos(level, origin, claimDiscarder,
						Math.max(0, ps[claimDiscarder].river.size() - 1));
		winEffect(winners.get(0), effectPos, false);
		var resultBySeat = new java.util.LinkedHashMap<Integer, Mahjong4jBridge.WinResult>();
		String names = "", details = "", bannerDetails = "";
		long total = 0;
		pointsBeforeWin = st.points.clone(); // 本次荣和前的点数（中盘精简结算界面只显示这一次的收支）
		for (int w : winners) {
			RiichiPlayer p = ps[w];
			List<Integer> full = new ArrayList<>(p.hand);
			full.add(claimTile);
			// 天地和只成立于自摸（见 tryTsumo）：荣和一律按普通和牌计分，不能被判成地和/天和
			var r = scoreHand(full, p.melds, w, false, p.riichi, ippatsu[w], ronFlags(p), wall.actualDoras(),
					p.kitaCount); // 拔北每张 +1 翻
			if (!r.win())
				continue;
			resultBySeat.put(w, r);
			pendingFan.put(w, buildFanKeys(r, w)); // 报番：荣和役种 + 宝牌计数
			long gain = r.score().getRon() + 300L * st.honba;
			st.points[claimDiscarder] -= gain;
			st.points[w] += gain + (w == stickWinner ? sticks : 0);
			ps[claimDiscarder].points -= gain;
			p.points += gain + (w == stickWinner ? sticks : 0);
			total += gain;
			names = names.isEmpty() ? p.name : names + "、" + p.name;
			details = details.isEmpty() ? describeResult(r, p.kitaCount)
					: details + "；" + describeResult(r, p.kitaCount);
			bannerDetails = bannerDetails.isEmpty() ? shortDescribe(r, p.kitaCount)
					: bannerDetails + "；" + shortDescribe(r, p.kitaCount);
		}
		if (resultBySeat.isEmpty())
			return; // 无人真正和牌：不清立直棒、不结束本局（防软锁与棒凭空消失）
		java.util.Arrays.fill(st.riichiSticks, 0);
		st.carriedSticks = 0;
		// 各和牌家结算缓存（finishRound 延迟 2s 起按座次每 2s 轮流推送）
		for (var e : resultBySeat.entrySet()) {
			RiichiPlayer p = ps[e.getKey()];
			List<Integer> full = new ArrayList<>(p.hand);
			full.add(claimTile);
			// 结算界面显示的 gain 不含场供/立直棒（点数变化界面展示全场收支）
			long gain = e.getValue().score().getRon();
			pendingSettlements.add(new MahjongSettlementPayload.Settlement(
					MahjongSettlementPayload.MODE_HAND_WIN, origin.asLong(), p.name, "ron",
					describeResult(e.getValue(), p.kitaCount), csv(full), csvMelds(p), claimTile,
					p.riichi ? csv(wall.uraIndicatorTiles()) : "", csv(wall.revealedDoras()),
					buildYakuList(p, full, e.getValue()), e.getValue().han(), e.getValue().fu(), gain, e.getKey() == dealerSeat(),
					seatNames(), st.points.clone(), pc(), aotenjouMode));
			pendingSettlementSeats.add(e.getKey());
			MahjongGameLog.win(level, origin, handIndex + 1, true, e.getKey(), claimDiscarder,
					String.join("+", yakuOrder(e.getValue().yakuNames()).stream().map(YakuNames::zh).toList()),
					e.getValue().han(), e.getValue().fu(),
					e.getValue().score().getRon() + 300L * st.honba,
					MahjongTileNotation.format(p.hand), csvMelds(p));
		}
		String pay = Component.translatable("message.riichi_arise.pay", ps[claimDiscarder].name, total).getString();
		// 青金石之间（修罗之战）：和牌者退出本局（盖伏）；未达终局条件 → 立即结算后续打
		if (lazuriteMode) {
			for (int w : resultBySeat.keySet()) {
				finished[w] = true;
				winCount++;
			}
			if (!lazuriteHandOver())
				lazuriteResumeSeat = claimDiscarder;
		}
		finishRound("message.riichi_arise.win_ron", names, details, bannerDetails, pay,
				resultBySeat.keySet().stream().mapToInt(Integer::intValue).toArray());
		// 聊天播报延后：结算界面（含点数变化）全部关闭后再发；
		// 修罗之战中盘和牌（本局续打）只播报和牌与点数，不播报具体牌型（牌型留到本局结束的统一结算展示）
		if (lazuriteMode && lazuriteResumeSeat >= 0)
			pendingChat = Component.translatable("message.riichi_arise.win_ron", names,
					" " + Component.translatable("gui.riichi_arise.settlement.pts_only", total).getString()).getString();
		else
			pendingChat = Component.translatable("message.riichi_arise.win_ron", names, details).getString() + " " + pay;
	}

	/** 自摸计分 flags：双立直/岭上开花/海底捞月 + 里宝牌（宝牌双刃另带表/里指示牌原牌供影牌判定） */
	private Mahjong4jBridge.Flags tsumoFlags(RiichiPlayer p) {
		return new Mahjong4jBridge.Flags(p.doubleRiichi, false, rinshanFlag, lastTileHand, false, wall.uraDoras(),
				dualBladeMode, wall.revealedDoras(), wall.uraIndicatorTiles());
	}

	/** 荣和计分 flags：双立直/抢杠/河底捞鱼 + 里宝牌（宝牌双刃另带表/里指示牌原牌供影牌判定） */
	private Mahjong4jBridge.Flags ronFlags(RiichiPlayer p) {
		return new Mahjong4jBridge.Flags(p.doubleRiichi, chankanFlag, false, false, houteiFlag, wall.uraDoras(),
				dualBladeMode, wall.revealedDoras(), wall.uraIndicatorTiles());
	}

	/** 计分分派：开启青天井时走无上限青天井路径，否则走通常规则路径（拔北每张 +1 翻） */
	private Mahjong4jBridge.WinResult scoreHand(List<Integer> handWithWinTile, List<Fuuro> melds, int seat,
			boolean tsumo, boolean riichi, boolean ippatsu, Mahjong4jBridge.Flags flags,
			List<Integer> doraIndicators, int kitaHan) {
		return aotenjouMode
				? Mahjong4jBridge.scoreAotenjou(handWithWinTile, melds, seat, dealerSeat(), st.roundWind, tsumo,
						riichi, ippatsu, flags, doraIndicators, kitaHan, pc())
				: Mahjong4jBridge.score(handWithWinTile, melds, seat, dealerSeat(), st.roundWind, tsumo, riichi,
						ippatsu, flags, doraIndicators, kitaHan, pc());
	}

	/** 天和：庄家在本局无任何打牌时自摸（本局已拔北则作废） */
	private boolean isTenhou(int seat) {
		return !tenhouVoid && discardsThisHand == 0 && seat == dealerSeat();
	}

	/**
	 * 天地和窗口且手里 14 张确实构成和牌形——散牌第一巡不能白吃役满（本局已拔北则作废）。
	 * 天和=庄家本局还没人打牌；地和=闲家自己第一巡（本人尚未打过牌，庄家已打出的第一张不打断）。
	 */
	private boolean firstTurnShapeWin(int seat) {
		if (tenhouVoid || anyCall)
			return false;
		boolean window = seat == dealerSeat() ? discardsThisHand == 0 : ps[seat].discardCount == 0;
		return window && Mahjong4jBridge.isWinnableShape(ps[seat].hand, ps[seat].melds);
	}

	private void doTsumo(int seat) {
		if (finished[seat])
			return; // 青金石：已和牌退出者不再自摸
		swingIfNpc(seat);
		if (!waitingDiscard || !justDrew)
			return;
		RiichiPlayer p = ps[seat];
		// 天和：庄家开局第一摸即和；地和：闲家在自己第一巡（本人尚未打过牌）自摸——都必须先构成和牌形。
		// 地和只看「本人有无打牌」，庄家打出的第一张（无人鸣牌）不打断；任何鸣牌/拔北都已作废
		boolean tenhou = isTenhou(seat);
		boolean chihoTsumo = !tenhouVoid && !anyCall && seat != dealerSeat() && p.discardCount == 0;
		boolean shapeWin = Mahjong4jBridge.isWinnableShape(new ArrayList<>(p.hand), p.melds);
		if (!(tenhou || chihoTsumo) && (!shapeWin || !canWinNow(seat, true)))
			return;
		var r = tenhou || chihoTsumo
				? tenhouChihoResult(seat, true, tenhou, p, new ArrayList<>(p.hand))
				: scoreHand(new ArrayList<>(p.hand), p.melds, seat, true, p.riichi, ippatsu[seat], tsumoFlags(p),
						wall.actualDoras(), p.kitaCount); // 拔北每张 +1 翻
		if (!r.win())
			return;
		winEffect(seat, FengPanBlock.handTilePos(level, origin, seat, p.hand.size() - 1), true);
		boolean parent = seat == dealerSeat();
		long[] pays = new long[4];
		if (parent) {
			long each = r.score().getParentTsumo();
			// 庄家自摸：其余参战家各付亲分（三麻=两家，雀魂自摸损；庄家可能不在 0 号位）；
			// 青金石之间：已和牌退出者不再支付（自摸损）
			for (int i = 0; i < pc(); i++)
				if (i != seat && !finished[i])
					pays[i] = each;
		} else {
			// 闲家自摸：庄家付亲分，其余闲家付子分（三麻仅两家支付 = 自摸损；含 0 号位庄家）
			for (int i = 0; i < pc(); i++)
				if (i != seat && !finished[i])
					pays[i] = i == dealerSeat() ? r.score().getParent() : r.score().getChild();
		}
		long baseTotal = 0;
		for (int i = 0; i < pc(); i++) {
			if (i == seat || finished[i])
				continue;
			baseTotal += pays[i];
		}
		// 自摸本场费：其余参战家各付 100×本场数（不计入结算界面 gain，只计入实际转帐）
		if (st.honba > 0)
			for (int i = 0; i < pc(); i++)
				if (i != seat && !finished[i])
					pays[i] += 100 * st.honba;
		long total = 0;
		pointsBeforeWin = st.points.clone(); // 本次自摸前的点数（中盘精简结算界面只显示这一次的收支）
		for (int i = 0; i < pc(); i++) {
			if (i == seat || finished[i])
				continue;
			st.points[i] -= pays[i];
			ps[i].points -= pays[i];
			total += pays[i];
		}
		// 立直棒/供托棒归和牌家：PS 必须与 ST 同步记入，否则 finishRound→writeBack（st=ps）会把棒钱抹掉
		long sticks = totalRiichiSticks() + st.carriedSticks * 1000L;
		st.points[seat] += total + sticks;
		p.points += total + sticks;
		java.util.Arrays.fill(st.riichiSticks, 0);
		st.carriedSticks = 0;
		StringBuilder payInfo = new StringBuilder();
		for (int i = 0; i < pc(); i++) {
			if (i != seat && pays[i] > 0)
				payInfo.append(ps[i].name).append(" -").append(pays[i]).append(' ');
		}
		pendingSettlements.add(new MahjongSettlementPayload.Settlement(
				MahjongSettlementPayload.MODE_HAND_WIN, origin.asLong(), p.name, "tsumo",
				describeResult(r, p.kitaCount),
				csv(p.hand), csvMelds(p), p.hand.isEmpty() ? -1 : p.hand.get(p.hand.size() - 1),
				p.riichi ? csv(wall.uraIndicatorTiles()) : "", csv(wall.revealedDoras()),
				buildYakuList(p, new ArrayList<>(p.hand), r), r.han(), r.fu(), baseTotal, seat == dealerSeat(), seatNames(),
				st.points.clone(), pc(), aotenjouMode));
		pendingSettlementSeats.add(seat);
		MahjongGameLog.win(level, origin, handIndex + 1, false, seat, -1,
				String.join("+", yakuOrder(r.yakuNames()).stream().map(YakuNames::zh).toList()),
				r.han(), r.fu(), 0, MahjongTileNotation.format(p.hand), csvMelds(p));
		pendingFan.put(seat, buildFanKeys(r, seat)); // 报番：自摸役种 + 宝牌计数
		// 青金石之间（修罗之战）：和牌者退出本局（盖伏）；未达终局条件 → 立即结算后续打
		if (lazuriteMode) {
			finished[seat] = true;
			winCount++;
			if (!lazuriteHandOver())
				lazuriteResumeSeat = seat;
			// 中盘和牌：把自摸的那张牌公开（正面朝上），其余手牌仍盖着
			if (lazuriteResumeSeat == seat && !p.hand.isEmpty())
				st.tsumoReveal = seat + "," + (p.hand.size() - 1) + "," + p.hand.get(p.hand.size() - 1);
		}
		finishRound("message.riichi_arise.win_tsumo", p.name, describeResult(r, p.kitaCount),
				shortDescribe(r, p.kitaCount), payInfo.toString().trim(), seat);
		// 修罗之战中盘和牌（本局续打）只播报和牌与点数，不播报具体牌型（牌型留到本局结束的统一结算展示）
		if (lazuriteMode && lazuriteResumeSeat >= 0)
			pendingChat = Component.translatable("message.riichi_arise.win_tsumo", p.name,
					" " + Component.translatable("gui.riichi_arise.settlement.pts_only", total).getString()).getString();
		else
			pendingChat = Component.translatable("message.riichi_arise.win_tsumo", p.name, describeResult(r, p.kitaCount))
					.getString() + " " + payInfo.toString().trim();
	}

	/** 和牌展示文案：役种（中文，与报番同序）+ 翻符（役满显示役名）；kitaCount = 该家拔北数 */
	private String describeResult(Mahjong4jBridge.WinResult r, int kitaCount) {
		String names = yakuOrder(r.yakuNames()).stream().map(YakuNames::zh)
				.reduce((a, b) -> a + "·" + b).orElse("");
		// 宝牌条目按总数追加（宝牌×N、里宝牌×K、红宝牌×M），不显示具体牌面
		List<String> extras = new ArrayList<>();
		appendDora(extras, "宝牌", r.doraHits());
		appendDora(extras, "红宝牌", r.redHits());
		// 拔北：与结算列表一致（排在红宝牌之后、里宝牌之前）；真役满不计拔北翻，累计役满照常列
		if (kitaCount > 0 && !r.trueYakuman())
			extras.add("拔北×" + kitaCount);
		appendDora(extras, "里宝牌", r.uraHits());
		appendDora(extras, "影牌", r.shadowHits()); // 宝牌双刃：影牌（指示牌自身）每张 -1 翻，排在最后
		if (!extras.isEmpty())
			names = (names.isEmpty() ? "" : names + "·") + String.join("·", extras);
		if (r.aotenjou()) // 青天井：无段位上限，始终显示总翻数与符数
			return names + "　" + r.han() + "翻" + r.fu() + "符";
		if (r.cumulativeYakuman())
			return names + "　" + r.han() + "翻" + r.fu() + "符（累计役满）";
		if (r.yakuman())
			return names + "（" + yakumanTier(r) + "）";
		return names + "　" + r.han() + "翻" + r.fu() + "符";
	}

	/** 天和/地和结算：+1 倍役满，并与手牌役满叠加（雀魂倍数累计；非役满牌型仍按 1 倍役满计）。fullHand 为含和牌张的 14 张手牌 */
	private Mahjong4jBridge.WinResult tenhouChihoResult(int seat, boolean tsumo, boolean tenhou, RiichiPlayer p,
			List<Integer> fullHand) {
		String flag = tenhou ? "TENHO" : "CHIHO";
		if (aotenjouMode) // 青天井：天地和按 1 个役满（13 翻）叠加，可与手牌役满/普通役·宝牌复合
			return Mahjong4jBridge.scoreAotenjou(fullHand, p.melds, seat, dealerSeat(), st.roundWind, tsumo,
					p.riichi, ippatsu[seat], tsumo ? tsumoFlags(p) : ronFlags(p), wall.actualDoras(),
					p.kitaCount, pc(), flag);
		// 先按普通牌型打分：若本身成立役满则叠加倍数（雀魂：天地和与手牌役满累计）
		var inner = Mahjong4jBridge.score(fullHand, p.melds, seat, dealerSeat(), st.roundWind, tsumo,
				p.riichi, ippatsu[seat], tsumo ? tsumoFlags(p) : ronFlags(p), wall.actualDoras(), pc());
		int count = 1;
		List<String> names = new ArrayList<>(List.of(flag));
		if (inner.win() && inner.yakuman()) {
			// 真役满 han 编码倍数；累计役满 han 是真实翻数，按每 13 翻 1 倍折算
			count += inner.cumulativeYakuman() ? Math.max(1, inner.han() / 13) : inner.han();
			names.addAll(inner.yakuNames());
		}
		return new Mahjong4jBridge.WinResult(true, true, count, 0, names,
				Mahjong4jBridge.ScoreVal.yakuman(seat == dealerSeat(), count));
	}

	/** 役满段位文案：真役满按倍数（1 倍"役满"、n 倍"n倍役满"）；累计役满统一"累计役满" */
	private String yakumanTier(Mahjong4jBridge.WinResult r) {
		if (r.cumulativeYakuman())
			return "累计役满";
		return r.han() > 1 ? r.han() + "倍役满" : "役满";
	}

	/** 桌心横幅短描述：不含役种说明，只保留番数符数（真役满显示倍数段位，累计役满保留累计翻） */
	private String shortDescribe(Mahjong4jBridge.WinResult r, int kitaCount) {
		if (r.aotenjou())
			return "　" + r.han() + "翻" + r.fu() + "符" + (kitaCount > 0 ? "　拔北×" + kitaCount : "");
		if (r.cumulativeYakuman())
			return "　" + r.han() + "翻（累计役满）" + (kitaCount > 0 ? "　拔北×" + kitaCount : "");
		if (r.yakuman())
			return "（" + yakumanTier(r) + "）";
		return "　" + r.han() + "翻" + r.fu() + "符" + (kitaCount > 0 ? "　拔北×" + kitaCount : "");
	}

	/**
	 * 结算界面役种条目（";" 分隔，逐条播报）：役种（中文）→ 宝牌×N → 红宝牌×M → 里宝牌×K。
	 * full = 手牌（荣和含荣和牌）；副露牌面另行计入。
	 */
	private String buildYakuList(RiichiPlayer p, List<Integer> full, Mahjong4jBridge.WinResult r) {
		List<String> entries = new ArrayList<>();
		// 报番顺序与语音一致：岭上 > 海底/河底 > 立直 > 一发 > 自摸 > 其他
		for (String n : yakuOrder(r.yakuNames()))
			if (!n.equals("RED_DORA") && !n.equals("URADORA"))
				entries.add(YakuNames.zh(n));
		if (r.trueYakuman())
			return String.join(";", entries); // 真役满：只列役满役种，不追加宝牌/里宝牌/红宝牌
		// 宝牌/红宝牌/里宝牌统一取自结算结果（与报番语音同源）：
		// 含红五并入普通五后命中指示牌的宝牌、万能牌替代为宝牌牌种的计番，以及拔北按北风参与的宝牌
		appendDora(entries, "宝牌", r.doraHits()); // 宝牌双刃：N = 翻倍后的番数（每张宝牌 +2 翻）
		appendDora(entries, "红宝牌", r.redHits());
		// 拔北（三麻）：宝牌计数条目，排在表/红宝牌之后、里宝牌之前（与语音键顺序一致）
		if (p.kitaCount > 0)
			entries.add("拔北×" + p.kitaCount);
		appendDora(entries, "里宝牌", r.uraHits());
		appendDora(entries, "影牌", r.shadowHits()); // 宝牌双刃：影牌条目排在最后（客户端染红显示）
		return String.join(";", entries);
	}

	/** 宝牌条目只计总数（宝牌×2），不显示具体牌面 */
	private static void appendDora(List<String> entries, String label, List<Integer> codes) {
		if (!codes.isEmpty())
			entries.add(label + "×" + codes.size());
	}

	/** 报番顺序：岭上 > 海底/河底 > 立直 > 一发 > 自摸 > 其他（其他保持原顺序，稳定排序）。
	 *  拔北不在此列：它作为宝牌计数条目（表/红之后、里之前）由 buildYakuList/buildFanKeys 追加 */
	private static List<String> orderFanYaku(List<String> names) {
		List<String> out = new ArrayList<>(names);
		out.sort(java.util.Comparator.comparingInt(RiichiGame::fanPriority));
		return out;
	}

	/**
	 * 报番/展示用的役种顺序：在 {@link #orderFanYaku} 之上固定把场风牌排到自风牌之前。
	 * 连风（自风与场风同方位，如东场东家的东）时同一张风牌既是场风牌又是自风牌、共 2 翻，
	 * 结算列表/牌谱/报番统一为「场风牌 → 自风牌」，客户端报番即「东 → 连东」两条；
	 * 非连风（如南场东家同时有东/南刻子）时同样场风在前，避免 mahjong4j 用 HashSet
	 * 返回役种导致的顺序随机（时而自风先、时而场风先）。
	 */
	private static List<String> yakuOrder(List<String> names) {
		List<String> out = orderFanYaku(names);
		int b = out.indexOf("BAKAZE");
		if (b < 0 || !out.contains("JIKAZE"))
			return out;
		out.remove(b);
		out.add(out.indexOf("JIKAZE"), "BAKAZE");
		return out;
	}

	private static int fanPriority(String name) {
		return switch (name) {
			case "RINSHANKAIHOH" -> 0; // 岭上开花
			case "HAITEI", "HOUTEI" -> 1; // 海底捞月 / 河底捞鱼
			case "REACH", "DOUBLE_REACH" -> 2; // 立直 / 双立直
			case "IPPATSU" -> 3; // 一发
			case "TSUMO" -> 5; // 门清自摸
			default -> 6;
		};
	}

	/** 特效「随机」档的持久化取值（1）：与 0=关闭 / 2..7 具体样式 / 8=默认 区分 */
	private static final int EFFECT_STYLE_RANDOM = 1;
	/** 6 种具体特效样式值（与客户端 TableTileEffect.ACTIVE_STYLES 一致） */
	private static final int[] EFFECT_ACTIVE_STYLES = { 2, 3, 4, 5, 6, 7 };
	/** 「默认」特效样式（与客户端 TableTileEffect.STYLE_DEFAULT 一致）：AI/空座固定使用 */
	private static final int EFFECT_STYLE_DEFAULT = 8;

	/**
	 * 随机档在触发层解析：每次立直 / 和牌触发时从 6 种具体样式中随机取一种，
	 * 之后整段动画固定使用该样式（不逐 tick 重掷），全桌看到同一效果。
	 */
	private int resolveEffectStyle(int style) {
		if (style == EFFECT_STYLE_RANDOM)
			return EFFECT_ACTIVE_STYLES[level.getRandom().nextInt(EFFECT_ACTIVE_STYLES.length)];
		return style;
	}

	/**
	 * 和牌特效：烟花发射音 + 通知客户端（按和牌者自己的"和牌特效"设置绘制，全桌可见）。
	 * <p>{@code tsumo} 为真时客户端会把特效延后到自摸砸牌动画落地之后，荣和则立即出现。</p>
	 */
	private void winEffect(int winnerSeat, Vec3 tilePos, boolean tsumo) {
		level.playSound(null, tilePos.x, tilePos.y, tilePos.z,
				SoundEvents.FIREWORK_ROCKET_LAUNCH, SoundSource.PLAYERS, 1.0f, 1.0f);
		int style = winnerSeat >= 0 && winnerSeat < 4 ? st.winEffects[winnerSeat] : EFFECT_STYLE_DEFAULT;
		style = resolveEffectStyle(style);
		var notice = new mcr.riichi_arise.network.WinEffectPayload.Notice(origin, winnerSeat, style,
				tilePos.x, tilePos.y, tilePos.z, tsumo);
		for (int s = 0; s < pc(); s++) {
			ServerPlayer p = st.playerOf(level, s);
			if (p != null && !ps[s].ai)
				mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(p, notice);
		}
	}

	private int totalRiichiSticks() {
		int sum = 0;
		for (int n : st.riichiSticks)
			sum += n * 1000;
		return sum;
	}

	/** 九种九牌宣言确认（C→S）：途中流局（本场+1、连庄、无听牌罚符） */
	private void doKyuushu(int seat) {
		swingIfNpc(seat);
		if (!kyuushuAvailable || turn != seat || !waitingDiscard)
			return;
		kyuushuAvailable = false;
		MahjongGameLog.turnEvent(level, origin, seat, "q", "");
		// 九种九牌途中流局：流局者亮牌，其余三家盖牌
		finishRound("message.riichi_arise.kyuushu", "", "", "", new int[0], new int[] { seat });
		broadcast(Component.translatable("message.riichi_arise.kyuushu", ps[seat].name).getString());
	}

	/**
	 * 四槓散了判定（青金石之间）：本桌累计已成立 4 个杠且并非同一家独杠 → 途中流局。
	 * 同一家独杠 4 个（四槓子）不算。返回 true 表示已触发流局，调用方应立即返回。
	 */
	private boolean checkSpecRyuukyoku() {
		if (!lazuriteMode)
			return false;
		int total = 0, playersWithKan = 0;
		for (int s = 0; s < pc(); s++) {
			int k = 0;
			for (Fuuro f : ps[s].melds)
				if (f.type == Fuuro.Type.MINKAN || f.type == Fuuro.Type.ANKAN || f.type == Fuuro.Type.KAKAN)
					k++;
			total += k;
			if (k > 0)
				playersWithKan++;
		}
		if (total < 4 || playersWithKan < 2)
			return false;
		doSpecRyuukyoku();
		return true;
	}

	/** 四槓散了（途中流局）：不清算不听罚符、立直棒留存桌面；青金石无连庄 → 本场清零轮庄 */
	private void doSpecRyuukyoku() {
		// 与九种九牌一致：立直棒留在桌面（不清零、不并入供托），供托棒同样保留
		finishRound("message.riichi_arise.spec_ryuukyoku", "", "", "", new int[0]);
		broadcast(Component.translatable("message.riichi_arise.spec_ryuukyoku").getString());
	}

	/** 流局满贯（幺九字牌宣言失败）：满贯自摸向其余三家收款，立直棒归流满家 */
	private void doNagashiMangan(java.util.List<Integer> winners) {
		long sticks = totalRiichiSticks() + st.carriedSticks * 1000L;
		int stickWinner = winners.get(winners.size() - 1); // 多家成立归最后一家（简化）
		String names = "", pay = "";
		for (int seat : winners) {
			RiichiPlayer p = ps[seat];
			boolean parent = seat == dealerSeat();
			org.mahjong4j.Score score = org.mahjong4j.Score.calculateScore(parent, 5, 30); // 满贯
			long[] pays = new long[4];
			if (parent) {
				// 满贯自摸：其余参战家各付亲分（三麻=两家）
				for (int i = 0; i < pc(); i++)
					if (i != seat)
						pays[i] = score.getParentTsumo();
			} else {
				// 庄家付亲分，其余闲家付子分（三麻仅两家支付 = 自摸损；跳过和牌家自己）
				for (int i = 0; i < pc(); i++)
					if (i != seat)
						pays[i] = i == dealerSeat() ? score.getParent() : score.getChild();
			}
			long total = 0;
			for (int i = 0; i < pc(); i++) {
				if (i == seat || finished[i])
					continue; // 青金石：已和牌退出的座位不参与流满收款
				st.points[i] -= pays[i];
				ps[i].points -= pays[i];
				total += pays[i];
			}
			long gain = total + (seat == stickWinner ? sticks : 0);
			st.points[seat] += gain;
			// 同 doTsumo：PS 必须与 ST 同步，含立直棒/供托棒（否则 writeBack 会抹掉）
			p.points += gain;
			names = names.isEmpty() ? p.name : names + "、" + p.name;
			String payLine = Component.translatable("message.riichi_arise.pay", p.name, gain).getString();
			pay = pay.isEmpty() ? payLine : pay + " " + payLine;
			// 结算界面显示的 gain 不含立直棒
			pendingSettlements.add(new MahjongSettlementPayload.Settlement(
					MahjongSettlementPayload.MODE_HAND_WIN, origin.asLong(), p.name, "nagashi", "流局满贯",
					csv(p.hand), csvMelds(p), -1, "", csv(wall.revealedDoras()), "流局满贯",
					0, 0, total, seat == dealerSeat(), seatNames(), st.points.clone(), pc()));
			pendingSettlementSeats.add(seat);
		}
		java.util.Arrays.fill(st.riichiSticks, 0);
		st.carriedSticks = 0;
		finishRound("message.riichi_arise.nagashi_mangan", names, "", pay,
				winners.stream().mapToInt(Integer::intValue).toArray());
		pendingChat = Component.translatable("message.riichi_arise.nagashi_mangan", names).getString() + " " + pay;
	}

	/** 流局：牌山摸尽 + 流局满贯检查 + 听牌罚符（不听向听牌者支付；三麻总池 2000 / 四麻 3000） */
	private void ryuukyoku() {
		// 流局满贯：手牌与牌河全部为幺九字牌 → 按自摸满贯向其余参战家收款（多家成立各自结算）
		java.util.List<Integer> nagashi = new ArrayList<>();
		for (int seat = 0; seat < pc(); seat++) {
			if (finished[seat])
				continue; // 青金石：已和牌退出的座位不参与流局满贯判定
			boolean all = !ps[seat].hand.isEmpty() && !ps[seat].river.isEmpty();
			for (int raw : ps[seat].hand) {
				int c = mcr.riichi_arise.game.TileFlag.base(raw);
				if (!(c >= 30 || c % 10 == 1 || c % 10 == 9)) {
					all = false;
					break;
				}
			}
			if (all)
				for (int raw : ps[seat].river) {
					int c = mcr.riichi_arise.game.TileFlag.base(raw);
					if (!(c >= 30 || c % 10 == 1 || c % 10 == 9)) {
						all = false;
						break;
					}
				}
			if (all)
				nagashi.add(seat);
		}
		if (!nagashi.isEmpty()) {
			doNagashiMangan(nagashi);
			return;
		}
		java.util.List<Integer> tenpai = new ArrayList<>();
		java.util.List<Integer> noten = new ArrayList<>();
		for (int seat = 0; seat < pc(); seat++) {
			if (finished[seat])
				continue; // 青金石：已和牌退出的座位不清算听牌罚符
			(Mahjong4jBridge.isTenpai(ps[seat].hand, ps[seat].melds) ? tenpai : noten).add(seat);
		}
		announceDrawVoices(tenpai); // 流局语音：本人只听自己的听牌/未听；观战者听最近一家
		StringBuilder pay = new StringBuilder();
		int pool = pc() == 3 ? 2000 : 3000; // 总罚符（三麻 2000 / 四麻 3000）
		if (!tenpai.isEmpty() && !noten.isEmpty()) {
			// 标准 1-2-1 拆分：每对（听牌×不听）支付 池/(听牌数×不听数)，所有听牌家均按各自配对数收取；
			// 三麻各组合（2000/2=1000）恒整除、支付总额守恒（1听2不听=1000+1000，2听1不听=1000×2）
			int payPair = pool / (tenpai.size() * noten.size());
			for (int t : tenpai) {
				for (int n : noten) {
					st.points[n] -= payPair;
					ps[n].points -= payPair;
					st.points[t] += payPair;
					ps[t].points += payPair;
				}
			}
			pay.append(Component.translatable("message.riichi_arise.noten_pay", pool).getString());
		}
		// 流局时亮出各家听牌：听牌家显示等待张，未听显示"未听牌"
		boolean[] logTenpai = new boolean[4];
		String[] logWaits = new String[4];
		for (int seat = 0; seat < pc(); seat++) {
			if (finished[seat])
				continue; // 青金石：已和牌退出的座位不参与流局播报/摊牌
			String wait = tenpai.contains(seat) ? waitNotation(ps[seat].hand, ps[seat].melds) : "";
			broadcast(ps[seat].name + " "
					+ Component.translatable(wait.isEmpty() ? "message.riichi_arise.noten" : "message.riichi_arise.tenpai_wait",
							wait.isEmpty() ? "" : wait).getString());
			logTenpai[seat] = !wait.isEmpty();
			logWaits[seat] = wait;
		}
		MahjongGameLog.draw(level, origin, handIndex + 1, logTenpai, logWaits);
		// 摊牌规则：听牌家推倒亮牌；四家立直流局时全部亮牌（含未听家）
		// （硬性要求立直家数量为 4：青金石有人和牌退出后剩余三家全立直不算"全员立直"，不亮未听家）
		java.util.List<Integer> faceUp = new ArrayList<>(tenpai);
		boolean allRiichi = pc() == 4;
		for (int s = 0; allRiichi && s < pc(); s++) {
			if (finished[s] || !ps[s].riichi)
				allRiichi = false;
		}
		if (allRiichi)
			for (int s = 0; s < pc(); s++)
				if (!finished[s] && !faceUp.contains(s))
					faceUp.add(s);
		// 荒牌流局：本局各家立直棒转为供托留存（下一局仍摆在王牌指示叠旁，直到有人和牌取走）
		for (int n : st.riichiSticks)
			st.carriedSticks += n;
		java.util.Arrays.fill(st.riichiSticks, 0);
		finishRound("message.riichi_arise.draw", "", "", pay.toString().trim(),
				new int[0], faceUp.stream().mapToInt(Integer::intValue).toArray(),
				!tenpai.contains(dealerSeat())); // 荒牌流局：庄家未听牌 → 轮庄（推进局目）
		broadcast(Component.translatable("message.riichi_arise.draw").getString()
				+ (pay.length() > 0 ? " " + pay : ""));
	}

	/** 局终了：横幅展示结果 + 延迟 2s 推和牌结算界面（多家荣和按座次每 2s 轮流展示；流局不推）；
	 *  全员确认或 10s 后续局/终局。手牌展示：和牌者推倒（面朝上），其余三家仍立着；
	 *  流局听牌家推倒（面朝上，faceUpSeats）、未听家盖牌（四家立直时全部亮牌）；
	 *  九种九牌途中流局仅流局者亮牌。 */
	private void finishRound(String msgKey, String winner, String detail, String pay, int... winnerSeats) {
		finishRound(msgKey, winner, detail, detail, pay, winnerSeats, new int[0], false);
	}

	/** 同上（bannerDetail：桌心横幅专用短描述，如不含役种） */
	private void finishRound(String msgKey, String winner, String detail, String bannerDetail, String pay,
			int... winnerSeats) {
		finishRound(msgKey, winner, detail, bannerDetail, pay, winnerSeats, new int[0], false);
	}

	/** 同上（faceUpSeats：流局时听牌家列表，推倒亮牌面） */
	private void finishRound(String msgKey, String winner, String detail, String pay,
			int[] winnerSeats, int[] faceUpSeats) {
		finishRound(msgKey, winner, detail, detail, pay, winnerSeats, faceUpSeats, false);
	}

	/** 同上（dealerFlowAdvance：荒牌流局庄家未听牌 → 轮庄推进局目） */
	private void finishRound(String msgKey, String winner, String detail, String pay,
			int[] winnerSeats, int[] faceUpSeats, boolean dealerFlowAdvance) {
		finishRound(msgKey, winner, detail, detail, pay, winnerSeats, faceUpSeats, dealerFlowAdvance);
	}

	/** 局终了主体：bannerDetail 专用于桌心横幅（可传不含役种的短描述），detail 用于聊天播报 */
	private void finishRound(String msgKey, String winner, String detail, String bannerDetail, String pay,
			int[] winnerSeats, int[] faceUpSeats, boolean dealerFlowAdvance) {
		st.phase = RichiTableState.PHASE_FINISHED;
		st.turnSeat = -1;
		st.turnDeadline = 0;
		st.turnInLong = false;
		waitingDiscard = false;
		pickPending = false;
		pickSeat = -1;
		st.drawnSeat = -1;
		clearAllOptions();
		boolean lazuriteContinue = lazuriteResumeSeat >= 0; // 青金石：和牌立即结算后本局续打
		// 收局亮牌规则：和牌收局只亮和牌者；荒牌流局只亮听牌者（与流局满贯和牌者），未听牌者盖牌
		for (int seat = 0; seat < pc(); seat++) {
			if (lazuriteMode && lazuriteContinue) {
				// 修罗之战中盘和牌（本局还要续打）：不摊开手牌，和牌者直接盖牌，
				// 牌型与结算留到本局正式结束后的统一结算界面展示；仍在场的活跃家保持立牌
				st.handsExposed[seat] = contains(winnerSeats, seat) || finished[seat]
						? RichiTableState.HAND_FACE_DOWN
						: RichiTableState.HAND_STAND;
			} else if (lazuriteMode) {
				// 修罗之战本局终了：本局所有和牌者（含此前已和牌退出的）亮牌，其余按立牌保持/盖牌
				if (contains(winnerSeats, seat) || contains(faceUpSeats, seat) || finished[seat])
					st.handsExposed[seat] = RichiTableState.HAND_FACE_UP;
				else
					st.handsExposed[seat] = winnerSeats.length > 0 ? RichiTableState.HAND_STAND
							: RichiTableState.HAND_FACE_DOWN;
			} else if (contains(winnerSeats, seat) || contains(faceUpSeats, seat))
				st.handsExposed[seat] = RichiTableState.HAND_FACE_UP;
			else if (winnerSeats.length > 0)
				st.handsExposed[seat] = RichiTableState.HAND_STAND;
			else
				st.handsExposed[seat] = RichiTableState.HAND_FACE_DOWN;
		}
		// boss 栏：只显示最近一次行动（xxx放铳xxx / xxx自摸 / xxx流局满贯）；
		// 荣和只显示放铳关系（不显示支付点数），自摸/流局满贯点数放第二行；
		// 荒牌流局等其他情况沿用原文案
		String payLine = pay.isEmpty() ? "" : "\n" + pay;
		if (msgKey != null && msgKey.contains("win_ron")) {
			String discarder = claimDiscarder >= 0 && claimDiscarder < 4 ? ps[claimDiscarder].name : "";
			// 荣和横幅只显示放铳关系（不显示支付点数）；文本按客户端语言渲染（服务端只下发键 + 参数）
			setBanner(discarder + "放铳" + winner);
			st.bannerI18n = "message.riichi_arise.banner.ron"
					+ mcr.riichi_arise.network.MahjongTablePayload.BANNER_I18N_SEP
					+ discarder + mcr.riichi_arise.network.MahjongTablePayload.BANNER_I18N_SEP + winner;
		} else if (msgKey != null && msgKey.contains("win_tsumo")) {
			setBanner(winner + "自摸" + payLine);
		} else if (msgKey != null && msgKey.contains("nagashi_mangan")) {
			setBanner(winner + "流局满贯" + payLine);
		} else {
			setBanner(Component.translatable(msgKey, winner, bannerDetail).getString());
		}
		writeBack();
		// 和牌播报只走桌心横幅 + 结算界面，不再刷动作栏文本（流局等其他情况仍保留动作栏提示）
		boolean tsumoWin = msgKey != null && msgKey.contains("win_tsumo");
		boolean ronWin = msgKey != null && msgKey.contains("win_ron");
		boolean winAnnounce = tsumoWin || ronWin
				|| (msgKey != null && msgKey.contains("nagashi_mangan"));
		if (!winAnnounce)
			messageTable(msgKey, winner, detail);
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		if (winnerSeats.length > 0) {
			// 和牌升级音只发给和牌者本人（此前公开播在桌心，放铳者/旁观者也会听到"叮"）
			for (int w : winnerSeats) {
				ServerPlayer wp = st.playerOf(level, w);
				if (wp != null)
					playToSelf(wp, SoundEvents.PLAYER_LEVELUP, 1.0f, 1.0f);
			}
		} else
			level.playSound(null, c.x, c.y, c.z, SoundEvents.PLAYER_LEVELUP, SoundSource.PLAYERS, 1.0f, 1.0f);
		// 天凤式角色语音：和牌（荣 / 自摸按 msgKey 区分）。多家荣和同时喊（客户端并行播放），
		// 结算界面在语音播完后才由客户端打开；报番仍随各自结算界面逐个播放
		int voiceKind = tsumoWin ? 2 : (ronWin ? 1 : 0); // 0=无（流局满贯等）1=荣和 2=自摸
		if (voiceKind > 0)
			for (int w : winnerSeats)
				voiceEvent(w, voiceKind == 2
						? mcr.riichi_arise.voice.VoiceEvents.TUMO
						: mcr.riichi_arise.voice.VoiceEvents.RON);
		mcr.riichi_arise.game.MahjongLobby.broadcastSync(level, origin, st);
		// 点数变化数据不在此时下发：多人荣和要等所有和牌家的结算界面都展示完，
		// 由 showPointDelta 统一推送（否则先确认的和牌家早早弹出点数结算，与还没看的结算界面叠在一起）
		// 结算确认门控：全员（人类）确定或 10s 倒计时结束 → 清桌续局 / 终局
		// 连庄规则：庄家和牌或流局 → 本场+1、庄家连庄；庄家输牌 → 局数+1、本场清零
		// 荒牌流局修正：庄家听牌才连庄，庄家未听牌 → 轮庄（推进局目）
		roundAdvance = false;
		if (lazuriteMode) {
			// 修罗之战：无连庄——局终后一律轮庄、本场清零；和牌立即结算续打时不推进局目
			if (!lazuriteContinue) {
				roundAdvance = true;
				st.honba = 0;
			}
		} else {
			if (winnerSeats.length > 0) {
				// 多家荣和时只要庄家在和牌家之列即连庄（不能因"有闲家和牌"就轮庄）
				boolean dealerWon = false;
				for (int w : winnerSeats)
					if (w == dealerSeat())
						dealerWon = true;
				roundAdvance = !dealerWon;
			}
			if (dealerFlowAdvance)
				roundAdvance = true; // 荒牌流局且庄家未听牌 → 轮庄（局数+1、本场清零）
			if (roundAdvance)
				st.honba = 0;
			else
				st.honba++;
		}
		// 青金石之间（修罗之战）：每一次和牌（含本局最后一人）都先弹一次精简点数结算；
		// 中盘和牌 → 直接续打；本局终了 → 再逐个展示本局各家和牌结算，之后不再弹累积点数界面
		if (lazuriteMode && winnerSeats.length > 0) {
			settleWaiting = true;
			settlePhase = 2;
			java.util.Arrays.fill(settleConfirmed, false);
			lazuriteDeltaPending = true;
			lazuriteDeltaShown = false;
			cancelSettleTask();
			// 0.5s 后弹精简点数变化界面（只含本次和牌的收支）
			schedule(10, () -> {
				if (ended)
					return;
				sendLazuritePointDelta(true);
				lazuriteDeltaShown = true;
			});
			// 兜底：约 6.5s 后关闭界面并继续（客户端精简时间轴约 3.5s 自动确认；
			// 全员确认会由 confirmSettle 立即推进，不必等满兜底）
			settleTask = lazuriteContinue ? this::resumeLazuriteAfterDelta : this::startLazuriteFinalSettlements;
			schedule(130, settleTask);
			return;
		}
		java.util.Arrays.fill(settleConfirmed, false);
		settleWaiting = true;
		settlePhase = 1;
		cancelSettleTask(); // 防御：清掉上一局遗留的结算计时
		settlementQueue.clear();
		for (int i = 0; i < pendingSettlements.size(); i++)
			settlementQueue.add(new SettlementShow(pendingSettlements.get(i),
					i < pendingSettlementSeats.size() ? pendingSettlementSeats.get(i) : -1));
		if (settlementQueue.isEmpty()) {
			// 无结算界面（荒牌流局 / 九种九牌）：3s 后直接进点数变化界面（不留和牌报番那么长的等待）
			settleTask = this::showPointDelta;
			schedule(3 * 20, settleTask);
		} else {
			// 和牌后等 2s 弹第一个结算界面；后续结算在确认/超时后逐个推送
			settleTask = this::showNextSettlement;
			schedule(2 * 20, settleTask);
		}
	}

	/** 是否至少有一名参战人类玩家当前在线（在线才有客户端倒计时自动确认，服务端只留兜底时限；
	 *  掉线/切维度中的座位既不会回确认也没有界面要看，按无客户端处理） */
	private boolean hasRealClient() {
		for (int i = 0; i < pc(); i++)
			if (!ps[i].ai && !st.externalUuids.contains(ps[i].uuid) && st.playerOf(level, i) != null)
				return true;
		return false;
	}

	/**
	 * 推送队列里的下一个结算界面（含该家的 act 语音与报番），并重置确认状态与兜底计时。
	 * 多家荣和逐家展示（前一家确认/超时后才推下一家，语音与界面同步、不会互相打断），
	 * 但整局只结算一次：队列全部展示完后才统一进入点数变化界面。
	 */
	private void showNextSettlement() {
		if (!settleWaiting || settlePhase != 1)
			return;
		cancelSettleTask();
		SettlementShow next = settlementQueue.poll();
		if (next == null) {
			// 所有和牌家的结算界面都展示完毕：先关掉这些界面
			closeAllSettlements();
			// 青金石之间（修罗之战）：中盘和牌立即结算，未达终局条件 → 关掉界面后本局续打
			if (lazuriteResumeSeat >= 0) {
				resumeLazuriteRound();
				return;
			}
			// 青金石本局终了：每次和牌都已用精简点数界面展示过收支，这里不再弹累积点数界面
			if (lazuriteMode) {
				proceedNext();
				return;
			}
			showPointDelta();
			return;
		}
		// act 语音已在和牌时统一发出（多家同时喊）；这里只发该家的报番包，与结算界面同步
		List<String> fan = next.seat() >= 0 ? pendingFan.remove(next.seat()) : null;
		if (fan != null && !fan.isEmpty())
			mcr.riichi_arise.network.VoicePayloads.sendFan(level, origin, next.seat(), fan);
		sendSettlementToAll(next.data());
		java.util.Arrays.fill(settleConfirmed, false);
		// 确认时限与客户端界面同一时间线：正常由每位玩家的确认包推进（关闭界面 / 倒计时归零都会确认），
		// 这里的定时只是挂机/掉线兜底
		int n = next.data().yakuList().isEmpty() ? 0 : next.data().yakuList().split(";").length;
		// 报番语音条数（多宝牌/长报番时可能多于列表行数）：有语音时按每条 2s 的保守时长估算，
		// 与客户端 MahjongSettlementScreen 的估算一致；否则服务端按"列表行数 × 0.5s"低估语音长度，
		// 会在报番播完前关屏把语音吞掉
		int voiceItems = fan == null ? 0 : fan.size();
		int announce = voiceItems > 0
				? RichiTableState.SETTLE_ANNOUNCE_DELAY + 15 + RichiTableState.SETTLE_VOICE_TICKS * voiceItems + 20
				: n == 0
						? RichiTableState.SETTLE_ANNOUNCE_DELAY + 20
						: RichiTableState.SETTLE_ANNOUNCE_DELAY + 15
								+ RichiTableState.SETTLE_ANNOUNCE_STEP * (n - 1) + 20;
		int delay = announce + RichiTableState.SETTLE_TIER_OFFSET + RichiTableState.SETTLE_CONFIRM_TICKS;
		if (hasRealClient())
			// 青金石之间（本局终了会逐个回放本局各家和牌结算）：兜底缩短，确认后立即推进
			delay += lazuriteMode ? 5 * 20 : RichiTableState.SETTLE_FALLBACK_TICKS;
		else
			// 没有可回确认的在线参战者（纯 AI / 只剩观战）：留出客户端时间轴跑完的余量
			delay += 20;
		settleTask = this::showNextSettlement;
		schedule(delay, settleTask);
	}

	private static boolean contains(int[] arr, int v) {
		for (int a : arr)
			if (a == v)
				return true;
		return false;
	}

	/** 向对局四家（人类）推送结算界面；规则开启时 8 格内观战者也会被打开 */
	private void sendSettlementToAll(MahjongSettlementPayload.Settlement s) {
		for (int seat = 0; seat < pc(); seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				MahjongSettlementPayload.sendTo(p, s);
		}
		sendToSpectators(p -> MahjongSettlementPayload.sendTo(p, s));
	}

	/** 关闭各家（含观战者）的和牌结算界面 */
	private void closeAllSettlements() {
		for (int seat = 0; seat < pc(); seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				MahjongSettlementPayload.sendClose(p);
		}
		sendToSpectators(MahjongSettlementPayload::sendClose);
	}

	/** 结算阶段 1 结束 → 推送点数变化界面（阶段 2；客户端动画+倒计时后自动确认）。
	 *  青金石之间（含三名和牌者全部和完的本局终了）统一用精简时间轴：延迟小、自动确认 1s，
	 *  全员确认后立即续局/终局，不必等满正常结算的长倒计时。 */
	private void showPointDelta() {
		if (!settleWaiting || settlePhase != 1)
			return;
		settlePhase = 2;
		// 阶段 2 重新计确认：每人类座位都要在点数变化界面点确定，全员确认后才续局
		java.util.Arrays.fill(settleConfirmed, false);
		settleTask = this::proceedNext;
		for (int seat = 0; seat < pc(); seat++) {
			if (ps[seat].ai)
				continue;
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.MahjongPointDeltaPayload.sendTo(p, origin.asLong(), pc(), seatNames(),
						pointsBeforeRound, st.points, lazuriteMode);
		}
		sendToSpectators(p -> mcr.riichi_arise.network.MahjongPointDeltaPayload.sendTo(p, origin.asLong(), pc(),
				seatNames(), pointsBeforeRound, st.points, lazuriteMode));
		// 服务端权威兜底：客户端动画 + 倒计时共 6s（青金石精简版约 2s），超出后无论界面是否还开着都推进
		// （按 ESC/切维度/掉线关掉界面都不会丢自动确认；正常流程仍由各人类的确认包提前推进）。
		// 纯 AI 对局没有人类确认包，用同量级的短兜底（否则旁观者要等很久才进下一局）
		int fallback = lazuriteMode ? 3 * 20 : (hasRealClient() ? 8 * 20 : 7 * 20);
		schedule(fallback, settleTask);
	}

	/** 青金石中盘和牌：推送点数变化界面（fast = 精简时间轴：延迟小、自动确认 1s）。
	 *  只展示本次和牌造成的收支（pointsBeforeWin → 当前点数），不含本局此前各次和牌的变化。 */
	private void sendLazuritePointDelta(boolean fast) {
		for (int seat = 0; seat < pc(); seat++) {
			if (ps[seat].ai)
				continue;
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.MahjongPointDeltaPayload.sendTo(p, origin.asLong(), pc(), seatNames(),
						pointsBeforeWin, st.points, fast);
		}
		sendToSpectators(p -> mcr.riichi_arise.network.MahjongPointDeltaPayload.sendTo(p, origin.asLong(), pc(),
				seatNames(), pointsBeforeWin, st.points, fast));
	}

	/** 关闭四家与观战者的点数变化界面 */
	private void closeLazuritePointDelta() {
		for (int seat = 0; seat < 4; seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.MahjongPointDeltaPayload.sendClose(p);
		}
		sendToSpectators(mcr.riichi_arise.network.MahjongPointDeltaPayload::sendClose);
	}

	/** 结算确认后推进：连庄（局数不变、本场累加）或轮庄（局数+1）；终局不清桌，下一把开始前才清 */
	private void proceedNext() {
		settleWaiting = false;
		settlePhase = 0;
		pendingSettlements.clear();
		pendingSettlementSeats.clear();
		settlementQueue.clear();
		pendingFan.clear();
		settleTask = null;
		// 关闭各家的结算界面与点数变化界面
		closeAllSettlements();
		for (int seat = 0; seat < 4; seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.MahjongPointDeltaPayload.sendClose(p);
		}
		sendToSpectators(mcr.riichi_arise.network.MahjongPointDeltaPayload::sendClose);
		// 聊天播报在结算界面全部消失后发出
		if (!pendingChat.isEmpty()) {
			broadcast(pendingChat);
			pendingChat = "";
		}
		// 击飞（雀魂规则）：任一家点数 < 0 立即破产终局，不再续局
		int busted = -1;
		for (int i = 0; i < pc(); i++)
			if (st.points[i] < 0) {
				busted = i;
				break;
			}
		if (st.tobi && busted >= 0) {
			broadcast(Component.translatable("message.riichi_arise.bankrupt", ps[busted].name).getString());
			endGame();
			return;
		}
		// 终局判定看庄家是否已轮到最后一家（局目由庄家座位决定，连庄不推进局目）：
		// 三麻只有东/南/西三个庄位，庄家连庄时 handIndex 会超过 totalHands，用 handIndex+1 判断会漏终局、
		// 并让场风算出"西场"这种三麻不存在的圈
		if (roundAdvance && dealerSeat() >= pc() - 1)
			endGame();
		else
			nextHand();
	}

	/**
	 * 青金石之间（修罗之战）：和牌立即结算展示完毕、未达终局条件 → 本局续打。
	 * 从放铳者（荣和）/自摸者本人的下家继续摸牌，轮转时跳过已和牌退出的座位。
	 */
	private void resumeLazuriteRound() {
		if (ended)
			return; // 对局已终局（投票/破产）：不再续打
		int resume = lazuriteResumeSeat;
		lazuriteResumeSeat = -1;
		settleWaiting = false;
		settlePhase = 0;
		lazuriteDeltaPending = false;
		lazuriteDeltaShown = false;
		// 注意：pendingSettlements / pendingSettlementSeats / pendingFan 不在此清空——
		// 修罗之战的各家和牌结算要累积到本局正式结束后统一展示
		settlementQueue.clear();
		pendingRons.clear();
		chiCombos.clear();
		settleTask = null;
		claimWindowEnd = 0;
		claimShortEnd = 0;
		claimDiscarder = -1;
		claimTile = -1;
		chankanWindow = false;
		kitaWindow = false;
		chankanKongSeat = -1;
		kitaSeat = -1;
		clearAllOptions();
		setBanner("");
		st.phase = RichiTableState.PHASE_PLAYING;
		st.tsumoReveal = ""; // 本轮结束：取消自摸牌公开
		// 和牌退出者保持盖伏，其余恢复立牌
		for (int s = 0; s < pc(); s++)
			st.handsExposed[s] = finished[s] ? RichiTableState.HAND_FACE_DOWN : RichiTableState.HAND_STAND;
		if (!pendingChat.isEmpty()) {
			broadcast(pendingChat);
			pendingChat = "";
		}
		writeBack();
		turn = resume;
		advanceTurn();
	}

	/** 青金石中盘和牌：关闭精简点数变化界面并续打（确认或兜底时限到达时调用） */
	private void resumeLazuriteAfterDelta() {
		lazuriteDeltaPending = false;
		lazuriteDeltaShown = false;
		settleWaiting = false;
		settlePhase = 0;
		closeLazuritePointDelta();
		resumeLazuriteRound();
	}

	/**
	 * 青金石本局终了：精简点数界面结束后，逐个展示本局各家的和牌结算界面，
	 * 全部确认后直接收局（不再弹累积的点数变化界面——每次和牌都已单独展示过）。
	 */
	private void startLazuriteFinalSettlements() {
		lazuriteDeltaPending = false;
		lazuriteDeltaShown = false;
		closeLazuritePointDelta();
		settleWaiting = true;
		settlePhase = 1;
		java.util.Arrays.fill(settleConfirmed, false);
		cancelSettleTask();
		settlementQueue.clear();
		for (int i = 0; i < pendingSettlements.size(); i++)
			settlementQueue.add(new SettlementShow(pendingSettlements.get(i),
					i < pendingSettlementSeats.size() ? pendingSettlementSeats.get(i) : -1));
		if (settlementQueue.isEmpty()) {
			proceedNext();
			return;
		}
		settleTask = this::showNextSettlement;
		schedule(2 * 20, settleTask);
	}

	/** 结算确认（C→S）：阶段 1 确认 → 进点数变化界面；阶段 2 确认 → 立即推进 */
	private void confirmSettle(int seat) {
		if (!settleWaiting)
			return;
		settleConfirmed[seat] = true;
		for (int i = 0; i < pc(); i++) {
			// 青金石之间：中盘和牌后的精简点数界面不等已和牌退出者（不看界面也不阻塞续打）；
			// 本局终了的和牌结算回放则要求每位在线参战玩家（含已和牌退出者）都确认后才推进，
			// 服务端不会在报番语音播完前关屏把语音吞掉
			if (finished[i] && !(lazuriteMode && settlePhase == 1))
				continue;
			// AI 与外部程序接入座位没有结算界面、不会回确认，不计入等待
			if (ps[i].ai || st.externalUuids.contains(ps[i].uuid))
				continue;
			// 掉线/切维度中的座位当前没有在线玩家，永远等不到确认，不阻塞推进
			// （此时该座位已按 handlePlayerLeave 移出牌桌，界面也不可能回包）
			if (st.playerOf(level, i) == null)
				continue;
			if (!settleConfirmed[i])
				return;
		}
		// 青金石和牌的精简点数变化界面：全员确认即刻推进（不等兜底倒计时）
		// 终局结算（ended=true）：全员确认后只关闭界面，不走 proceedNext（不清桌、不续局）
		if (ended) {
			cancelSettleTask();
			closeFinalSettlement();
			return;
		}
		if (lazuriteDeltaPending) {
			if (!lazuriteDeltaShown)
				return; // 界面还没弹出，忽略提前到达的确认
			cancelSettleTask();
			if (lazuriteResumeSeat >= 0)
				resumeLazuriteAfterDelta(); // 中盘和牌 → 续打
			else
				startLazuriteFinalSettlements(); // 本局终了 → 逐个展示和牌结算
			return;
		}
		cancelSettleTask();
		if (settlePhase == 1)
			showNextSettlement(); // 还有下一家荣和 → 继续逐个展示；否则进点数变化界面
		else
			proceedNext();
	}

	/** 取消当前结算阶段的倒计时任务 */
	private void cancelSettleTask() {
		if (settleTask != null) {
			tasks.removeIf(t -> t.run() == settleTask);
			settleTask = null;
		}
	}

	/** 续局：连庄则局数不变（本场累加），轮庄则局数+1 重新发牌。
	 *  注意：轮庄只推进 handIndex（庄家 = handIndex%4，自风按相对庄家偏移计算），
	 *  玩家不换座位——此前额外做了一次玩家座位轮转，导致東2局起庄家判定/自风整体错位，
	 *  连庄与轮庄判断、庄家支付随之出错（终局尤甚）。 */
	private void nextHand() {
		if (roundAdvance)
			handIndex++;
		resetHand();
	}

	/** 投票结束：全员同意后强制终局（聊天播报 + 终局结算界面，不清桌） */
	public void forceEnd() {
		if (st.phase != RichiTableState.PHASE_PLAYING)
			return;
		st.turnSeat = -1;
		st.turnDeadline = 0;
		st.turnInLong = false;
		waitingDiscard = false;
		pickPending = false;
		pickSeat = -1;
		st.drawnSeat = -1;
		tasks.clear();
		aiRonPending = 0;
		aiMeldPending = 0;
		discarderSeat = -1;
		// 关闭响应窗口：否则 tick 仍会走窗口超时 → closeWindowAndAdvance → AI 继续摸打（牌自己打）
		claimWindowEnd = 0;
		claimShortEnd = 0;
		claimDiscarder = -1;
		claimTile = -1;
		java.util.Arrays.fill(claimOptions, null);
		chiCombos.clear();
		pendingRons.clear();
		kitaWindow = false; // 拔北窗口一并关闭（强制终局不再回收窗口）
		kitaSeat = -1;
		clearAllOptions();
		endGame();
	}

	/** 终局：聊天框向全场播报排名 + 风盘处挑战解锁音效 + 推终局结算界面，回到等待重开 */
	private void endGame() {
		ended = true;
		st.phase = RichiTableState.PHASE_FINISHED;
		// 对局结束：恢复风盘桌面贴图（与 startDealAnimation 里的 setGameActive(true) 成对；
		// 缺了这一步时 game_active 会一直停在 true，blockstate 恒取 block/empty → 桌面贴图「透明」消失，
		// 只有手动清桌/拆桌才会复原）
		mcr.riichi_arise.block.FengPanBlock.setGameActive(level, origin, false);
		// 上一局人类玩家自动回到等待队列：管理界面（含清桌重置后）保留上一局玩家的队列座位，可直接再开
		for (int seat = 0; seat < pc(); seat++)
			if (!st.aiSeat[seat] && st.players[seat] != null && !st.queue.contains(st.players[seat]))
				st.queue.add(st.players[seat]);
		// NPC 参战者终局回到等候队列：保留排队资格并解除钉位（对局结束即可动弹，下一局开局重新入座）
		// 以 pc() 为界：三麻座位 3 无玩家（players[3]=null），fromString(null) 会抛 NPE
		for (int seat = 0; seat < pc(); seat++) {
			String u = st.players[seat];
			Entity e = level.getEntity(java.util.UUID.fromString(u));
			mcr.riichi_arise.game.MahjongParticipant p = e == null ? null : mcr.riichi_arise.game.MahjongParticipantRegistry.of(e);
			if (u != null && st.npcUuids.contains(u) && p != null) {
				if (!st.queue.contains(u))
					st.queue.add(u);
				p.unpin(); // 解除钉位：女仆恢复自由，可走动/被击退；保留排队资格
			}
		}
		st.turnSeat = -1;
		st.turnDeadline = 0;
		writeBack(); // phase=FINISHED：同步包不再携带形象信息，客户端假玩家随之移除
		mcr.riichi_arise.game.MahjongLobby.broadcastSync(level, origin, st);
		Integer[] order = new Integer[pc()];
		for (int i = 0; i < pc(); i++)
			order[i] = i;
		java.util.Arrays.sort(order, (a, b) -> Long.compare(st.points[b], st.points[a]));
		MahjongGameLog.gameEnd(level, origin, st.points);
		// 天凤算法段位结算：顺位马 + pt（AI 席只播报不入库；pt 增量 一局×0/东风×0.5/半庄×1；
		// 数据存存档 data/mahjong/ranks.json；三麻传 pc() 供马点/基点按人数取值）
		// 青天井模式不参与 pt 结算：不写入段位库、不累计场数，播报的 pt 变动恒为 0
		double[][] uma;
		if (st.gameAotenjou) {
			uma = new double[4][3];
		} else {
			String[] rankUuids = new String[4];
			for (int i = 0; i < pc(); i++)
				rankUuids[i] = st.aiSeat[i] ? null : st.players[i];
			uma = mcr.riichi_arise.game.MahjongRankStore.recordEnd(level, seatNames(), rankUuids, st.points,
					st.gameType, pc());
		}

		// 女仆/NPC 参牌者：按本场天凤 pt 增量结算好感度（与 pt 量成正比，见 MahjongParticipant.onGameSettled）
		for (int seat = 0; seat < pc(); seat++) {
			String u = st.players[seat];
			if (u == null || !st.npcUuids.contains(u))
				continue;
			Entity e = level.getEntity(java.util.UUID.fromString(u));
			mcr.riichi_arise.game.MahjongParticipant p = e == null ? null : mcr.riichi_arise.game.MahjongParticipantRegistry.of(e);
			if (p != null)
				p.onGameSettled(uma[seat][2]);
		}
		// 聊天框播报（全场玩家）：顺位 + 点数 + 本局 pt 变动（青天井不参与 pt 结算，固定 +0pt）
		var header = Component.translatable("message.riichi_arise.gameover");
		for (ServerPlayer p : level.getServer().getPlayerList().getPlayers()) {
			p.sendSystemMessage(header);
			for (int rank = 0; rank < order.length; rank++) {
				int s = order[rank];
				p.sendSystemMessage(Component.translatable("message.riichi_arise.standing_pt",
						rank + 1, ps[s].name, st.points[s], formatPtDelta(uma[s][2])));
			}
		}
		// 风盘位置挑战进度解锁音效
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		level.playSound(null, c.x, c.y, c.z,
				net.minecraft.sounds.SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, SoundSource.PLAYERS, 1.0f, 1.0f);
		// 终局结算界面（对局四家）
		MahjongSettlementPayload.Settlement finalS = new MahjongSettlementPayload.Settlement(
				MahjongSettlementPayload.MODE_FINAL, origin.asLong(), ps[order[0]].name, "", "",
				"", "", -1, "", "", "", 0, 0, 0, false, seatNames(), st.points.clone(), pc());
		for (int seat = 0; seat < pc(); seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				MahjongSettlementPayload.sendTo(p, finalS);
		}
		sendToSpectators(p -> MahjongSettlementPayload.sendTo(p, finalS));
		// 终局结算进入确认阶段：全员确认（或 30s 兜底）后统一下发关闭（终局不清桌、不续局）。
		// 此前终局从不进入确认阶段、也不发 MODE_CLOSE，GUI 靠"确定"本地关闭，
		// 叠加层/世界悬浮模式没有按钮，面板只能干等客户端兜底（表现为"无法消失"）
		java.util.Arrays.fill(settleConfirmed, false);
		settleWaiting = true;
		settlePhase = 2;
		settleTask = this::closeFinalSettlement;
		schedule(30 * 20, settleTask);
	}

	/** 终局结算确认后/兜底到时：只关闭各家结算与点数变化界面（终局不清桌、不续局） */
	private void closeFinalSettlement() {
		settleWaiting = false;
		settleTask = null;
		closeAllSettlements();
		for (int seat = 0; seat < pc(); seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.MahjongPointDeltaPayload.sendClose(p);
		}
		sendToSpectators(mcr.riichi_arise.network.MahjongPointDeltaPayload::sendClose);
	}

	// ---- 结算数据工具 ----

	private String[] seatNames() {
		String[] names = new String[4];
		for (int i = 0; i < 4; i++)
			names[i] = ps[i].name;
		return names;
	}

	private static String csv(List<Integer> codes) {
		StringBuilder sb = new StringBuilder();
		for (int c : codes) {
			if (sb.length() > 0)
				sb.append(',');
			sb.append(c);
		}
		return sb.toString();
	}

	/** 副露组 → "a,b,c;d,e,f,g"（组间 ';'，声明牌在组末） */
	private static String csvMelds(RiichiPlayer p) {
		StringBuilder sb = new StringBuilder();
		for (Fuuro f : p.melds) {
			if (sb.length() > 0)
				sb.append(';');
			for (int t : f.tiles)
				sb.append(t).append(',');
			sb.setLength(sb.length() - 1);
		}
		return sb.toString();
	}

	// ==================================================================
	// 玩家操作入口
	// ==================================================================

	/** C→S 动作分发（MahjongGamePayloads 调用） */
	public static void handleAction(ServerPlayer sp, BlockPos origin, String action, String data) {
		RiichiGame g = mcr.riichi_arise.game.RichiTableManager.getGame(origin);
		if (g != null)
			g.onAction(sp, action, data);
	}

	private void onAction(ServerPlayer sp, String action, String data) {
		int seat = seatOf(sp.getUUID().toString());
		if (seat < 0)
			return;
		applyAction(seat, action, data);
	}

	/** 外部程序（net 端口接入）操作入口：按外部玩家 uuid 定位座位并执行动作。
	 *  返回 false = 未入座或动作无效（供 net 层 ack）。 */
	public boolean externalAction(String uuid, String action, String data) {
		int seat = findSeat(uuid);
		if (seat < 0)
			return false;
		applyAction(seat, action, data);
		return true;
	}

	/** 外部程序（net 端口 mirror 源）驱动本家整手出牌：直接切到指定座位并打出手牌。
	 *  绕过真人交互的 HUD/倒计时清理（该座位没有 ServerPlayer），其余与 playerDiscard 完全一致。
	 *  返回 false = 未轮到此座位或下标非法。 */
	public boolean mirrorDiscard(int seat, int index) {
		if (!waitingDiscard || turn != seat)
			return false;
		RiichiPlayer p = ps[seat];
		if (index < 0 || index >= p.hand.size())
			return false;
		// 立直宣言配牌：镜面操作不做"打后仍听牌"校验（外部牌谱已成立立直），按宣言牌直接打出
		if (pendingRiichi)
			pendingRiichi = false;
		if (p.riichi && ippatsu[seat])
			ippatsu[seat] = false;
		p.discardCount++;
		discardsThisHand++;
		kyuushuAvailable = false;
		houteiFlag = lastTileHand;
		lastTileHand = false;
		rinshanFlag = false;
		if (st.turnInLong)
			st.longBank[seat] = (int) Math.max(0, st.turnDeadline - level.getGameTime());
		waitingDiscard = false;
		justDrew = false;
		boolean tsumogiri = st.drawnSeat == seat && index == p.hand.size() - 1;
		st.lastTedashi[seat] = tsumogiri ? 0 : 1;
		boolean wasDrawn = st.drawnSeat == seat;
		st.lastDiscardPos[seat] = index;
		st.drawnSeat = -1;
		st.clearSelection();
		p.tempFuriten = false;
		int code = p.hand.remove(index);
		boolean riichiDeclared = pendingRiichi;
		p.sortHand();
		// 镜面接入时 river 已整体投影（可能已含本次这张），避免重复追加
		if (p.river.isEmpty() || p.river.get(p.river.size() - 1) != code || wasDrawn)
			p.river.add(code);
		p.discards.add(code); // 振听判定用：牌河中被鸣走的牌也要留档
		if (st.riichiPending[seat]) {
			st.riichiPending[seat] = false;
			st.riichiRiverIdx[seat] = p.river.size() - 1;
		}
		if (riichiDeclared) {
			p.riichi = true;
			p.doubleRiichi = p.discardCount < 2 && !anyCall;
			st.riichiSticks[seat]++;
			st.riichiRiverIdx[seat] = p.river.size() - 1;
			st.points[seat] -= 1000;
			p.points -= 1000;
			ippatsu[seat] = true;
			pendingRiichi = false;
			setBanner(p.name + "立直");
		}
		writeBack();
		MahjongGameLog.turnEvent(level, origin, seat, "d",
				MahjongTileNotation.format(List.of(code)) + (riichiDeclared ? "|r" : ""));
		openClaimWindow(seat, code, false);
		return true;
	}

	/** 内部回合计时/响应窗口读写（仅 net 镜面接入使用） */
	public long mirrorClaimWindowEnd() {
		return claimWindowEnd;
	}

	/** 响应窗口开启中（谁该出牌暂未定：等各家表态或窗口保底推进） */
	public boolean mirrorWaitingDiscardAfterClaim() {
		return claimWindowEnd > 0;
	}

	public boolean mirrorWaitingDiscard() {
		return waitingDiscard;
	}

	public int mirrorTurnSeat() {
		return turn;
	}

	/** 牌河最后一张是否可被 seat 鸣牌（镜面放铳判定：外部牌河出现他家鸣牌/和牌时，令本家打出该牌） */
	public int mirrorLastRiverTile(int seat) {
		if (seat < 0 || seat >= 4)
			return -1;
		java.util.List<Integer> river = ps[seat].river;
		return river.isEmpty() ? -1 : river.get(river.size() - 1);
	}

	/** 镜面操作失败时的兜底：本家强制摸切（tick 超时路径，带断连/卡死保护） */
	public void mirrorAutoDiscard() {
		if (waitingDiscard && turn >= 0)
			autoDiscard();
	}

	/** 按玩家 uuid 定位座位（外部程序用；-1 = 不在本局） */
	public int findSeat(String uuid) {
		return seatOf(uuid);
	}

	private void applyAction(int seat, String action, String data) {
		switch (action) {
			case "pick" -> {
				// 紫水晶之间：data = "<备选牌索引>:<牌 code>"（牌 code 仅 HUD 画牌面用）
				if (pickPending && turn == seat) {
					String idxPart = data.contains(":") ? data.substring(0, data.indexOf(':')) : data;
					pickCandidate(seat, parseInt(idxPart, -1));
				}
			}
			case "discard" -> {
				// 外部程序打牌：data = 手牌下标（net 层已把牌面记法解析为下标）
				if (turn == seat && waitingDiscard)
					playerDiscard(seat, parseInt(data, -1));
			}
			case "chi" -> {
				// data = "<组合索引>:<荣和牌>"（荣和牌仅客户端画牌面用）
				String idxPart = data.contains(":") ? data.substring(0, data.indexOf(':')) : data;
				tryClaim(seat, "chi", parseInt(idxPart, -1));
			}
			case "pon" -> tryClaim(seat, "pon", -1);
			case "minkan" -> tryClaim(seat, "minkan", -1);
			case "ron" -> tryClaim(seat, "ron", -1);
			case "tsumo" -> {
				if (turn == seat && waitingDiscard)
					doTsumo(seat);
			}
			case "riichi" -> {
				if (turn == seat && waitingDiscard && canRiichi(seat) && !pendingRiichi) {
					// 立直两段式：先宣言（清选项 HUD），随后确定打出哪张（真人右键点牌 / 外部程序收 riichi_pick 后发 discard）
					pendingRiichi = true;
					if (st.externalUuids.contains(ps[seat].uuid)) {
						mcr.riichi_arise.net.RichiNetManager.pushRiichiPick(this, seat);
					} else {
						ServerPlayer p = st.playerOf(level, seat);
						if (p != null) {
							mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
							p.sendOverlayMessage(Component.translatable("message.riichi_arise.riichi_pick"));
						}
					}
				}
			}
			case "skip" -> onSkip(seat);
			case "swap" -> confirmSwap(seat); // 青金石之间：确认换牌（已在手牌中选满 3 张）
			case "settle_confirm" -> confirmSettle(seat);
			case "kyuushu" -> doKyuushu(seat);
			case "ankan" -> {
				if (turn == seat && waitingDiscard)
					doKong(seat, "ankan", parseInt(data, -1));
			}
			case "kakan" -> {
				if (turn == seat && waitingDiscard)
					doKong(seat, "kakan", parseInt(data, -1));
			}
			case "kita" -> {
				// 拔北（三麻）：本回合打牌阶段执行（摸岭上补牌，开抢北响应窗口）
				if (turn == seat && waitingDiscard)
					actionKita(seat);
			}
		}
	}

	/** 手牌点击（FengPanBlock.handleHandInteract 转发）：本家回合选中/打出；响应窗口期右键 = 无操作 */
	public void onTileClick(Player player, int seat, int index) {
		// 只能操作本家手牌：seat 由"最近牌位"推断，点到别家手牌一律忽略
		// （否则别家回合时点其手牌会替其选牌/打出，立直待选时还会用别家的牌序打自己的牌）
		if (st.playerOf(level, seat) != player)
			return;
		// 青金石之间：换牌阶段——点击自己手牌 = 选/取消选（上限 3 张；选满 3 张弹出确认选项）
		if (swapActive) {
			swapSelect(seat, index);
			return;
		}
		// 立直待选：本家右键手牌 = 确定立直打出该张
		if (pendingRiichi && seat == turn) {
			playerDiscard(seat, index);
			return;
		}
		// 响应窗口期右键：无操作（荣和走键盘数字键，左键 = 跳过）
		if (turn != seat && claimWindowEnd > 0)
			return;
		// 紫水晶之间：选牌阶段先要求从备选牌区选择，手牌点击不生效
		if (pickPending && seat == turn) {
			player.sendOverlayMessage(Component.translatable("message.riichi_arise.candidate_pick_first"));
			return;
		}
		if (turn != seat || !waitingDiscard) {
			if (pendingRiichi) {
				// 点到错误的牌（别家手牌）→ 取消立直
				cancelRiichi();
				player.sendOverlayMessage(Component.translatable("message.riichi_arise.riichi_cancel"));
			} else {
				// 提示中的当前回合家名取自桌面同步用的座位显示名（整桌投影时用外部昵称，AI 用流派 AI 名），
				// 避免与桌面/座位列表显示的玩家名不一致
				String turnName = turn >= 0
						? mcr.riichi_arise.game.RichiTableSync.seatName(level, st, turn)
						: "";
				if (turnName.isEmpty())
					turnName = turn >= 0 ? ps[turn].name : "-";
				player.sendOverlayMessage(Component.translatable("message.riichi_arise.not_your_turn", turnName));
			}
			return;
		}
		if (st.selectedSeat == seat && st.selectedIndex == index) {
			playerDiscard(seat, index);
		} else {
			st.selectedSeat = seat;
			st.selectedIndex = index;
			writeBack(); // 广播选中状态，客户端抬升对应手牌（±SELECT_LIFT）
		}
	}

	/** 左键手牌：立直待选时取消 / 回合家可自摸则确认自摸，否则摸切 / 窗口期可荣和则确认荣和，否则跳过 */
	public void onTileAttack(Player player, int seat) {
		if (pendingRiichi && seat == turn) {
			cancelRiichi();
			player.sendOverlayMessage(Component.translatable("message.riichi_arise.riichi_cancel"));
			return;
		}
		// 紫水晶之间：选牌阶段左键手牌不生效，先要求从备选牌区选择
		if (pickPending && seat == turn) {
			player.sendOverlayMessage(Component.translatable("message.riichi_arise.candidate_pick_first"));
			return;
		}
		if (turn == seat && waitingDiscard) {
			// 可自摸时左键 = 确认自摸（防止误摸切跳过自摸）
			if (justDrew && canWinNow(seat, true)) {
				clearAllOptions();
				doTsumo(seat);
			} else {
				playerDiscard(seat, autoDiscardIndex(seat)); // 摸切（食替时跳过被禁止的末张）
			}
			return;
		}
		// 响应窗口：左键自己手牌 = 可荣和则确认荣和（防止误跳过；计入多家荣和），否则跳过
		if (claimWindowEnd > 0 && seat != claimDiscarder && claimOptions[seat] != null) {
			if (claimOptions[seat].contains("ron") && canRon(seat)) {
				claimOptions[seat] = null;
				pendingRons.add(seat);
				resolveWindow();
			} else {
				onSkip(seat);
			}
		}
	}

	/** 取消立直宣言（左键点/点错牌）：恢复本家选项 */
	private void cancelRiichi() {
		pendingRiichi = false;
		sendSelfOptions(turn);
	}

	/** 跳过：响应窗口中放弃鸣牌/荣和（所有人表态后提前收口）；自家回合放弃自摸/杠选项 */
	private void onSkip(int seat) {
		if (claimWindowEnd > 0 && seat != claimDiscarder && claimOptions[seat] != null) {
			// 放过可荣和的牌 → 振听（立直家永久振听，否则同巡振听到自己下次打牌）
			if (claimOptions[seat].contains("ron")) {
				if (ps[seat].riichi)
					ps[seat].riichiFuriten = true;
				else
					ps[seat].tempFuriten = true;
			}
			claimOptions[seat] = null;
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null) {
				mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
				FengPanBlock.clearCountdown(p);
				p.sendOverlayMessage(Component.translatable("message.riichi_arise.skip_call"));
			}
			resolveWindow(); // 人类全部表态后收口（多家荣和 / 抢杠 / 正常推进）
			return;
		}
		// 自家回合：放弃自摸/暗杠/加杠（保留打牌，选项清空即可）
		if (turn == seat && waitingDiscard) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null) {
				mcr.riichi_arise.network.MahjongGamePayloads.sendOptions(p, origin, "");
				FengPanBlock.clearCountdown(p);
				p.sendOverlayMessage(Component.translatable("message.riichi_arise.skip_call"));
			}
			// 立直家跳过自摸/拔北选项 → 立即摸切刚摸的牌（不等超时）；
			// 紫水晶之间选牌本身就是手动选择，选完后同样按普通模式摸切
			if (ps[seat].riichi && justDrew && st.drawnSeat == seat)
				playerDiscard(seat, autoDiscardIndex(seat));
		}
	}

	/** 管理员踢出 → AI 接管该座位 */
	public void makeAI(int seat) {
		if (seat < 0 || seat > 3)
			return;
		ps[seat].ai = true;
		ps[seat].name = aiSeatName(seat);
		st.aiSeat[seat] = true;
		st.players[seat] = RiichiBot.aiUuid(seat);
	}

	public RiichiPlayer player(int seat) {
		return ps[seat];
	}

	/** 镜面中途接管：把座位改成外部程序（UUID/名字原地替换，手牌点数等沿用当前对局） */
	public void renameSeat(int seat, String uuid, String name) {
		RiichiPlayer old = ps[seat];
		RiichiPlayer p = new RiichiPlayer(seat, uuid, name, false, old.points);
		p.hand.addAll(old.hand);
		p.melds.addAll(old.melds);
		p.river.addAll(old.river);
		p.riichi = old.riichi;
		p.kitaCount = old.kitaCount;
		p.discardCount = old.discardCount;
		p.firstDrawDone = old.firstDrawDone;
		ps[seat] = p;
		st.players[seat] = uuid;
		st.aiSeat[seat] = false;
		writeBack();
	}

	/** 桌角原点（net 层推送定位用） */
	public net.minecraft.core.BlockPos origin() {
		return origin;
	}

	/** 当前局庄家座位（net 层推算外部玩家自风用） */
	public int gameDealerSeat() {
		return dealerSeat();
	}

	/** 当前响应窗口的出牌家座位（net 层 claim_options 附带用；-1 = 无窗口） */
	public int claimDiscarderSeat() {
		return claimDiscarder;
	}

	/** 牌局状态（net 层读取渲染层数据源） */
	public RichiTableState tableState() {
		return st;
	}

	/** 当前有牌局进行中的座位数（三麻 3 / 四麻 4） */
	public int playerCount() {
		return pc();
	}

	/** 当前打牌阶段的摸牌家座位（-1 = 无）；镜面桥用它决定是否需要在牌桌侧补摸一张 */
	public int drawnSeat() {
		return st.drawnSeat;
	}

	/** 镜面座位注入一张牌（外部牌谱摸到的牌）：直接追加到手牌末尾（渲染为摸牌位），
	 *  不改变回合状态。返回 false = 座位非法。 */
	public boolean mirrorInjectDraw(int seat, int code) {
		if (seat < 0 || seat >= 4)
			return false;
		ps[seat].hand.add(code);
		writeBack();
		return true;
	}

	/**
	 * 整桌投影（外部对局转播）：用外部快照整体覆盖四家状态，牌桌自身不摸打、不响应。
	 * 每个座位一份 {@code {hand, river, melds, kita, riichi, points}}（记法串；未给的字段沿用当前值），
	 * {@code drawnSeat} = 刚摸牌的家（该家手牌末张为摸牌，渲染隔牌位），{@code turnSeat} = 当前打牌家。
	 * 局终快照（{@code handsExposed} / {@code round} / {@code points} 非空）同时覆盖展示与局目。
	 * {@code names} 为四家座位显示名（外部对局的玩家昵称，缺省/null 项沿用原座位名）。
	 */
	public void mirrorTable(java.util.List<com.google.gson.JsonObject> seats, int drawnSeat, int turnSeat,
			String banner, int round, int roundWind, int honba, int carriedSticks, int[] handsExposed,
			long[] points, String wallNotation, java.util.List<Integer> doraIndicators,
			String[] names) {
		st.mirrorAll = true;
		if (names != null)
			for (int s = 0; s < Math.min(4, names.length); s++)
				if (names[s] != null && !names[s].isEmpty())
					st.seatNameOverride[s] = names[s];
		for (int seat = 0; seat < 4; seat++) {
			RiichiPlayer p = ps[seat];
			com.google.gson.JsonObject o = seat < seats.size() ? seats.get(seat) : null;
			if (o == null)
				continue;
			String hand = optString(o, "hand");
			if (hand != null) {
				p.hand.clear();
				p.hand.addAll(notationCodes(hand));
				if (seat == drawnSeat)
					p.sortHand(); // 摸牌位固定在末尾（整桌投影：全部暗牌都下发给牌桌渲染）
			}
			String river = optString(o, "river");
			if (river != null) {
				p.river.clear();
				p.river.addAll(notationCodes(river));
				p.discards.clear();
				p.discards.addAll(p.river); // 整桌投影没有"被鸣走"的信息：振听按当前牌河兜底
			}
			String melds = optString(o, "melds");
			if (melds != null) {
				p.melds.clear();
				for (Fuuro f : parseFuuroNotation(melds))
					p.melds.add(f);
			}
			int kita = o.has("kita") ? toInt(o.get("kita"), -1) : -1;
			if (kita >= 0)
				p.kitaCount = kita;
			if (o.has("riichi"))
				p.riichi = optBool(o, "riichi");
			int pts = o.has("points") ? toInt(o.get("points"), Integer.MIN_VALUE) : Integer.MIN_VALUE;
			if (pts != Integer.MIN_VALUE)
				p.points = pts;
			if (o.has("riichi_river_idx"))
				st.riichiRiverIdx[seat] = optInt(o, "riichi_river_idx", -1);
		}
		if (handsExposed != null)
			System.arraycopy(handsExposed, 0, st.handsExposed, 0, Math.min(4, handsExposed.length));
		if (points != null)
			for (int i = 0; i < Math.min(4, points.length); i++)
				st.points[i] = points[i];
		if (round >= 0)
			st.round = round;
		if (roundWind >= 0)
			st.roundWind = roundWind;
		if (honba >= 0)
			st.honba = honba;
		if (carriedSticks >= 0)
			st.carriedSticks = carriedSticks;
		if (banner != null) {
			st.banner = banner;
			st.bannerI18n = ""; // 外部/旧格式传入的原文横幅：不做本地化覆盖
		}
		st.drawnSeat = drawnSeat;
		if (turnSeat >= 0)
			st.turnSeat = turnSeat;
		if (wallNotation != null)
			st.wall = wallNotation;
		if (doraIndicators != null) {
			st.doraWall = MahjongTileNotation.format(doraIndicators);
			st.revealedIndicators = Math.max(1, doraIndicators.size());
		}
		// 牌桌侧的回合标记：整桌投影下不再有本地摸打推进，置为"未在等打牌"
		waitingDiscard = false;
		pickPending = false;
		pickSeat = -1;
		turn = turnSeat;
		claimWindowEnd = 0;
		writeBack();
	}

	private static String optString(com.google.gson.JsonObject o, String k) {
		com.google.gson.JsonElement v = o.get(k);
		return v == null || !v.isJsonPrimitive() ? null : v.getAsString();
	}

	private static boolean optBool(com.google.gson.JsonObject o, String k) {
		com.google.gson.JsonElement v = o.get(k);
		return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean() && v.getAsBoolean();
	}

	private static int optInt(com.google.gson.JsonObject o, String k, int def) {
		com.google.gson.JsonElement v = o.get(k);
		return v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber() ? def : v.getAsInt();
	}

	private static int toInt(Object v, int def) {
		if (v instanceof Number n)
			return n.intValue();
		try {
			return Integer.parseInt(String.valueOf(v).trim());
		} catch (Exception e) {
			return def;
		}
	}

	/** 牌面记法 → 牌码列表（非法/空 = 空列表） */
	private static List<Integer> notationCodes(String notation) {
		if (notation == null || notation.isEmpty())
			return List.of();
		try {
			return MahjongTileNotation.parse(notation);
		} catch (Exception e) {
			return List.of();
		}
	}

	/** 副露记法 → Fuuro 列表（组间 ";"，每组 "[来源席:]牌码[!]"；来源席缺省 = 本家，4 张同种无来源 = 暗杠） */
	private static List<Fuuro> parseFuuroNotation(String notation) {
		List<Fuuro> out = new ArrayList<>();
		if (notation == null || notation.isEmpty())
			return out;
		for (String part : notation.split(";")) {
			if (part.isEmpty())
				continue;
			boolean kakan = part.endsWith("!");
			if (kakan)
				part = part.substring(0, part.length() - 1);
			int from = -1;
			int colon = part.indexOf(':');
			if (colon > 0) {
				from = toInt(part.substring(0, colon), -1);
				part = part.substring(colon + 1);
			}
			List<Integer> codes = notationCodes(part);
			if (codes.isEmpty())
				continue;
			int[] tiles = new int[codes.size()];
			for (int i = 0; i < tiles.length; i++)
				tiles[i] = codes.get(i);
			Fuuro.Type type;
			boolean same = true;
			for (int t : tiles)
				if (normCode(t) != normCode(tiles[0]))
					same = false;
			if (tiles.length >= 4)
				type = kakan ? Fuuro.Type.KAKAN
						: (from < 0) ? Fuuro.Type.ANKAN : Fuuro.Type.MINKAN;
			else
				type = same ? Fuuro.Type.PON : Fuuro.Type.CHII;
			out.add(new Fuuro(type, tiles, tiles[0], Math.max(from, -1)));
		}
		return out;
	}

	// ==================================================================
	// 判定辅助
	// ==================================================================

	private boolean canRon(int seat) {
		if (finished[seat])
			return false; // 青金石：已和牌退出者不再参与响应
		return canRonTile(seat, claimTile);
	}

	/** 是否可荣和指定牌（含地和/河底等荣和役判定；振听时不可荣和，自摸不受限） */
	private boolean canRonTile(int seat, int tile) {
		if (finished[seat])
			return false; // 青金石：已和牌退出者不再参与响应
		if (ps[seat].riichiFuriten || ps[seat].tempFuriten || riverFuriten(seat))
			return false;
		List<Integer> full = new ArrayList<>(ps[seat].hand);
		full.add(tile);
		return scoreHand(full, ps[seat].melds, seat, false, ps[seat].riichi, ippatsu[seat], ronFlags(ps[seat]),
				wall.actualDoras(), 0).win();
	}

	/** 临时振听（河内和牌张）：自己的舍牌中存在当前听牌时，荣和全部振听（按牌面去重逐张试和）。
	 *  舍牌取「全部舍牌历史 + 当前牌河」：牌河中被吃/碰/明杠鸣走的牌已移出 {@code river}，
	 *  但仍算自己打出过，必须参与振听判定。
	 *  <p>振听只看<b>牌形</b>（补上该舍牌能否成和牌形），不看役：多面听时各张和牌张带来的役可能不同
	 *  （如听 147，补 1 无役、补 7 有三色同顺），按役判定会漏掉「1 已在自己牌河」的振听。</p> */
	private boolean riverFuriten(int seat) {
		RiichiPlayer p = ps[seat];
		java.util.Set<Integer> allDiscards = new java.util.TreeSet<>(p.discards);
		allDiscards.addAll(p.river);
		for (int t : allDiscards) {
			int code = mcr.riichi_arise.game.TileFlag.base(t);
			code = code < 30 && code % 10 == 0 ? code + 5 : code; // 红五与普通五同判
			List<Integer> full = new ArrayList<>(p.hand);
			full.add(code);
			if (Mahjong4jBridge.isWinnableShape(full, p.melds))
				return true;
		}
		return false;
	}

	private boolean canWinNow(int seat, boolean tsumo) {
		if (finished[seat])
			return false; // 青金石：已和牌退出者不再参与摸打
		return scoreHand(new ArrayList<>(ps[seat].hand), ps[seat].melds, seat, tsumo, ps[seat].riichi,
				ippatsu[seat], tsumoFlags(ps[seat]), wall.actualDoras(), 0).win();
	}

	private boolean canRiichi(int seat) {
		RiichiPlayer p = ps[seat];
		// 立直点数条件：击飞开启时需 ≥1000 点；击飞关闭时允许持点数不足 1000（甚至负数）立直
		if (p.riichi || !p.isMenzen() || (st.tobi && st.points[seat] < 1000) || p.hand.isEmpty())
			return false;
		// 尾巡：牌山只剩 4 张以下时不能立直（摸牌后剩余，含本次摸牌已扣除）
		if (wall.remaining() <= 4)
			return false;
		// 立直宣言牌待定：打出任一张后仍听牌（万能牌固定留手，不可作为宣言牌）
		for (int i = 0; i < p.hand.size(); i++) {
			if (mcr.riichi_arise.game.TileFlag.isWild(p.hand.get(i)))
				continue;
			if (discardKeepsTenpai(seat, i))
				return true;
		}
		return false;
	}

	/** 打出该下标的手牌后是否仍听牌（含万能牌替代判定；万能牌本身不可打出） */
	private boolean discardKeepsTenpai(int seat, int index) {
		RiichiPlayer p = ps[seat];
		if (index < 0 || index >= p.hand.size())
			return false;
		if (mcr.riichi_arise.game.TileFlag.isWild(p.hand.get(index)))
			return false;
		int removed = p.hand.remove(index);
		boolean ok = Mahjong4jBridge.isTenpai(p.hand, p.melds);
		p.hand.add(index, removed);
		return ok;
	}

	private static int countIn(List<Integer> hand, int code) {
		int n = 0;
		int b = mcr.riichi_arise.game.TileFlag.base(code);
		for (int c : hand)
			if (mcr.riichi_arise.game.TileFlag.base(c) == b)
				n++;
		return n;
	}

	// ==================================================================
	// AI / tick / 工具
	// ==================================================================

	/** 每服务端 tick（MahjongTicker 转发） */
	public void tick(long now) {
		if (ended)
			return; // 已终局：延迟任务与响应窗口一律不再推进（否则窗口超时会把牌局继续打下去）
		if (!tasks.isEmpty()) {
			List<DelayedTask> due = null;
			for (DelayedTask t : tasks)
				if (now >= t.at())
					(due == null ? due = new ArrayList<>() : due).add(t);
			if (due != null) {
				tasks.removeAll(due);
				for (DelayedTask t : due)
					t.run().run();
			}
		}
		if (claimWindowEnd > 0)
			tickClaimWindow(now);
		// 镜面座位（内部状态由外部牌谱投影）的响应窗口兜底：外部未在时限内表态则自动跳过，
		// 否则无人回应的窗口会一直挂到保底时长（400t）才推进，桥接时表现为牌局卡住
		if (claimWindowEnd > 0 && now >= claimShortEnd) {
			for (int s = 0; s < pc(); s++) {
				if (claimOptions[s] == null || s == claimDiscarder || ps[s].ai)
					continue;
				if (!st.externalUuids.contains(ps[s].uuid) || !st.mirrorUuids.contains(ps[s].uuid))
					continue;
				onSkip(s);
				if (claimWindowEnd == 0)
					break;
			}
		}
		// boss 栏横幅显示 60 tick 后自动清空（无新行动覆盖时；新行动会刷新 bannerUntil）
		if (bannerUntil > 0 && now >= bannerUntil) {
			st.banner = "";
			st.bannerI18n = "";
			bannerUntil = 0;
		}
	}

	/**
	 * 响应窗口长短考计时：短考段 = 思考档位每巡时限；之后逐 tick 消耗各家长考银行（与打牌回合同款）。
	 * 全局保底 cap = 短考 + 可响应人类中最大的长考银行（正常由各家表态/耗尽提前关窗）。
	 */
	private void armClaimTiming() {
		long now = level.getGameTime();
		int shortTicks = RichiTableState.THINK_PRESETS[st.thinkIdx][0] * 20;
		claimShortEnd = now + shortTicks;
		int maxBank = 0;
		for (int s = 0; s < pc(); s++)
			if (!ps[s].ai && claimOptions[s] != null)
				maxBank = Math.max(maxBank, st.longBank[s]);
		claimWindowEnd = claimShortEnd + maxBank + 40; // 40t 余量防边界竞态
	}

	/**
	 * 响应窗口倒计时：短考段先行（与打牌回合同款），耗尽后实时消耗各待副露家长考银行
	 * （不公开——倒计时只推给该家自己）。长短考均耗尽：可荣和则自动胡牌，否则自动跳过。
	 */
	private void tickClaimWindow(long now) {
		for (int seat = 0; seat < pc(); seat++) {
			if (seat == claimDiscarder || ps[seat].ai || claimOptions[seat] == null)
				continue;
			if (now < claimShortEnd) {
				// 短考段：每秒推送（短考秒数 + 长考银行秒数）
				if ((claimShortEnd - now) % 20 == 0) {
					int sec = (int) ((claimShortEnd - now) / 20);
					sendClaimCountdown(seat, sec, (st.longBank[seat] + 19) / 20);
					if (sec <= 3 && st.longBank[seat] <= 0)
						playHarp(seat); // 最后 3 秒每秒一声竖琴提示（还有长考银行时不提示）
				}
				continue;
			}
			if (st.longBank[seat] > 0) {
				// 长考段：逐 tick 消耗银行
				st.longBank[seat]--;
				if (st.longBank[seat] % 20 == 0) {
					sendClaimCountdown(seat, 0, (st.longBank[seat] + 19) / 20);
					if (st.longBank[seat] <= 60)
						playHarp(seat);
				}
				continue;
			}
			// 短考与长考均耗尽：有荣和 → 自动荣和（计入多家荣和）；否则自动跳过
			if (claimOptions[seat].contains("ron") && canRon(seat)) {
				pendingRons.add(seat);
				claimOptions[seat] = null;
				resolveWindow();
				return;
			}
			onSkip(seat);
			if (claimWindowEnd == 0)
				return; // 全员表态关窗
		}
		if (claimWindowEnd > 0 && now >= claimWindowEnd)
			closeWindowAndAdvance(); // 保底（正常由各家表态/银行耗尽驱动结束）
	}

	/** 副露/荣和等待倒计时（短考白色 + 长考黄色，只发给该家） */
	private void sendClaimCountdown(int seat, int shortSec, int longSec) {
		ServerPlayer p = st.playerOf(level, seat);
		if (p != null)
			mcr.riichi_arise.fabric.PacketDistributor.sendToPlayer(p,
					new mcr.riichi_arise.network.MahjongCountdownPayload.CountdownMessage(
							Math.max(0, shortSec), Math.max(0, longSec)));
	}

	/** 倒计时末 3 秒提示音：音符盒竖琴 A 音，仅该家可闻 */
	private void playHarp(int seat) {
		ServerPlayer p = st.playerOf(level, seat);
		if (p != null)
			playToSelf(p, SoundEvents.NOTE_BLOCK_HARP.value(), 1.0f, 0.891f);
	}

	private void schedule(long delayTicks, Runnable task) {
		tasks.add(new DelayedTask(level.getGameTime() + delayTicks, task));
	}

	private void aiTakeTurn() {
		int seat = turn;
		if (!waitingDiscard || seat < 0 || !ps[seat].ai)
			return;
		// 剧本（临时）：前 10 巡按预排顺序手切（不鸣牌/不立直/不自摸/不九种九牌）；
		// 换牌后鹫巢岩/八木唯强制立直，赤木默听（只摸切），三家都摸切
		if (film != null) {
			if (film.isInjected() && !ps[seat].riichi && seat != FilmScenario.NO_RIICHI_SEAT)
				pendingRiichi = true;
			int index = film.isInjected() ? ps[seat].hand.size() - 1
					: film.nextDiscardIndex(ps[seat].hand, seat);
			playerDiscard(seat, index);
			return;
		}
		if (kyuushuAvailable && !anyCall) {
			doKyuushu(seat); // AI 直接宣言九种九牌
			return;
		}
		// 决策优先级：①自摸 ②立直 ③拔北 ④其余（暗杠/打牌）。
		// ① 自摸：能和即和（天和/地和/岭上开花同路径），按速度档延迟后宣布
		// （立直摸切家立即和，避免与自动摸切任务竞态）
		if (justDrew && (canWinNow(seat, true) || firstTurnShapeWin(seat))) {
			if (ps[seat].riichi)
				doTsumo(seat);
			else
				schedule(10 * aiMul(), () -> doTsumo(seat));
			return;
		}
		int flow = Math.floorMod(st.aiFlows[seat], RiichiBot.FLOW_COUNT);
		boolean defensiveFlow = flow == 2 || flow == 4;
		boolean opponentRiichi = defendActive(seat);
		// 鬼神境：知他家手牌——可见牌计入他家手牌（剩余枚数即真实牌山）
		int[] visible = flow == mcr.riichi_arise.game.riichi.AiCharacters.FLOW_ONIGAMI
				? buildOmniscient34(seat) : buildVisible34(seat);
		// 立直决策（原为门清听牌无条件立直）：宣言立直则本巡直接切牌成立，优先于拔北/杠
		// 听 0 张（无牌可和）绝不立直；早巡立直用于压制对手并提升打点（无役带宝牌尤其需要），
		// 好型（存活听 ≥4）同样立直——两者优先于防守流克制；打点够高（荣和 ≥5200）时听张少也立；
		// 仅终盘防守流（门清流/魂天流）面对别家立直、听张少（≤4）且打点不高时放弃立直
		if (canRiichi(seat)) {
			int waits = countWaits(seat, visible);
			boolean early = wall.remaining() >= 60;
			boolean goodShape = waits >= 4;
			boolean highValue = waits > 0 && estimateRiichiValue(seat, visible) >= 5200;
			if (waits > 0 && (early || goodShape || highValue
					|| !(defensiveFlow && opponentRiichi && waits <= 4)))
				pendingRiichi = true;
		}
		// 拔北（三麻）：手中有北且允许即拔（每张 +1 翻；立直宣言让位；立直家摸到北时同样在此拔，
		// 仅刚摸的那张，见 canKita）
		if (!pendingRiichi && canKita(seat)) {
			actionKita(seat);
			return;
		}
		// 开杠决策：防守型（门清流/魂天流）视情况——场上有立直家时不杠（不暴露新宝牌信息、
		// 加杠有被抢杠风险且延迟防守）；无立直威胁时照常开杠，其余流派恒开；
		// 宣言立直当巡不再杠（直接按立直要求切牌）
		// 杠只能在自家摸牌回合宣布：吃碰后的第一打（justDrew=false）不得杠
		int ankan = (pendingRiichi || !justDrew) ? -1 : findAnkan(seat);
		// 岭上/补充守卫：杠需能摸岭上补牌（紫水晶之间还要求牌山够补充），不足时 AI 不再选择杠
		if (ankan >= 0 && kongAllowed() && !(defensiveFlow && opponentRiichi)) {
			doKong(seat, "ankan", ankan);
			return;
		}
		// 立直后打牌锁定（规则）：除自摸/暗杠/拔北外只能摸切，杜绝任何手切路径
		if (ps[seat].riichi) {
			playerDiscard(seat, autoDiscardIndex(seat));
			return;
		}
		int kakan = (pendingRiichi || !justDrew) ? -1 : findKakan(seat);
		if (kakan >= 0 && kongAllowed() && !(defensiveFlow && opponentRiichi)) {
			doKong(seat, "kakan", kakan);
			return;
		}
		// 防守权重按流派：野猪流 0（不防）；一般流/御无双 1.0；魂天流 1.2（略高）；
		// 门清流 1.5（高）；鬼神境全知他家手牌——不主动防守，唯一例外：打得出去的牌"确实是炮"绝不打
		double[] danger = null;
		double dangerWeight = 0;
		boolean onigami = flow == mcr.riichi_arise.game.riichi.AiCharacters.FLOW_ONIGAMI;
		switch (flow) {
			case 1 -> dangerWeight = 0; // 野猪流：不防守
			case 3 -> dangerWeight = 1.0; // 御无双：防守适中
			case 4 -> dangerWeight = 1.2; // 魂天流：防守略高
			case 2 -> dangerWeight = 1.5; // 门清流：防守高
			case mcr.riichi_arise.game.riichi.AiCharacters.FLOW_ONIGAMI -> {
				danger = omniscientDanger(seat);
				dangerWeight = 1.0;
			}
			default -> dangerWeight = 1.0; // 一般流：标准防守
		}
		if (dangerWeight > 0 && !onigami && defendActive(seat)) {
			// 非鬼神境：场上有立直家才生成铳率表
			List<Integer> doraCodes = new ArrayList<>();
			for (int c : wall.revealedDoras())
				doraCodes.add(c);
			List<Integer> riichiSeats = new ArrayList<>();
			List<List<Integer>> rivers = new ArrayList<>();
			List<Integer> kitaCounts = new ArrayList<>(); // 各立直家拔北数（三麻打点修正：拔北多打点高）
			for (int s = 0; s < pc(); s++)
				if (s != seat && ps[s].riichi) {
					riichiSeats.add(s);
					rivers.add(ps[s].river);
					kitaCounts.add(st.kita[s]);
				}
			danger = RiichiBot.defenseDanger(riichiSeats, rivers, visible, doraCodes, 27 + st.roundWind,
					dealerSeat(), pc(), kitaCounts);
		}
		int idx = RiichiBot.chooseDiscard(ps[seat], visible, buildDora34(),
				level.getRandom()::nextDouble, pendingRiichi, danger, dangerWeight, 0);
		// 玻璃之间：同种牌优先打透明牌（卖掉透明的那张，保留不透明的同等牌；其它模式不受影响）
		if (wall.isGlassMode() && idx >= 0 && idx < ps[seat].hand.size()) {
			int chosenBase = mcr.riichi_arise.game.TileFlag.base(ps[seat].hand.get(idx));
			for (int alt = 0; alt < ps[seat].hand.size(); alt++) {
				int code = ps[seat].hand.get(alt);
				if (mcr.riichi_arise.game.TileFlag.isGlass(code)
						&& mcr.riichi_arise.game.TileFlag.base(code) == chosenBase) {
					idx = alt;
					break;
				}
			}
		}
		// 食替：AI 也必须避开刚鸣的那张牌，换成任意其他可打出的牌（万能牌固定留手，不可打出）
		if (st.kuikae && kuikaeBan[seat] >= 0)
			for (int alt = ps[seat].hand.size() - 1; alt >= 0; alt--) {
				int altCode = ps[seat].hand.get(alt);
				if (mcr.riichi_arise.game.TileFlag.isWild(altCode))
					continue; // 万能牌固定留手，不可打出
				if (!sameTile(altCode, kuikaeBan[seat])) {
					idx = alt;
					break;
				}
			}
		// 立直宣言校验（含万能牌）：所选牌打出后必须仍听牌，否则改选一张能保持听牌的牌；
		// 一张都没有则放弃宣言直接切牌——避免 playerDiscard 内部校验失败后卡住不推进
		if (pendingRiichi && !discardKeepsTenpai(seat, idx)) {
			int alt = -1;
			for (int i = ps[seat].hand.size() - 1; i >= 0; i--)
				if (discardKeepsTenpai(seat, i)) {
					alt = i;
					break;
				}
			if (alt >= 0)
				idx = alt;
			else
				pendingRiichi = false;
		}
		playerDiscard(seat, idx);
	}

	/**
	 * 鬼神境铳率表（全知）：不主动防守（不算安全牌、不做终局电报权衡），唯一例外是
	 * "打得出去的牌确实是炮"——他家手牌可见，能直接和出的牌 = 100% 铳率绝不打；
	 * 其余牌铳率 0，评分自然按进攻价值选择。
	 */
	private double[] omniscientDanger(int seat) {
		double[] danger = new double[34];
		// 鬼神境不防守（不做安全牌/终局电报权衡），唯一的例外：打得出去的牌"确实是炮"
		// （他家手牌可见，能直接和出的牌）——这种牌 100 罚分绝不打，其余照常评分自然回落
		for (int s = 0; s < 4; s++) {
			if (s == seat)
				continue;
			for (int i = 0; i < 34; i++) {
				if (danger[i] > 0)
					continue;
				// 索引 → 牌面码：1m..9m=1..9、1p..9p=11..19、1s..9s=21..29、1z..7z=30..36
				int code = i < 27 ? (i / 9) * 10 + i % 9 + 1 : i - 27 + 30;
				List<Integer> test = new ArrayList<>(ps[s].hand);
				test.add(code);
				if (Mahjong4jBridge.isWinnableShape(test, ps[s].melds))
					danger[i] = 100;
			}
		}
		return danger;
	}

	/** 防守启用判定：场上有立直家（除自己）即防 */
	private boolean defendActive(int seat) {
		for (int s = 0; s < 4; s++)
			if (s != seat && ps[s].riichi)
				return true;
		return false;
	}

	/** 全知可见牌 34 数组（自己手牌 + 他家手牌 + 各家牌河/副露；鬼神境用，剩余枚数 = 真实牌山） */
	private int[] buildOmniscient34(int seat) {
		int[] visible = buildVisible34(seat);
		for (int s = 0; s < 4; s++)
			if (s != seat)
				for (int c : ps[s].hand) {
					if (mcr.riichi_arise.game.TileFlag.isWild(c))
						continue; // 万能牌不计入牌种统计
					visible[TileEfficiency.codeToIndex(c)]++;
				}
		return visible;
	}

	/** 全场可见牌 34 数组（自己手牌 + 各家牌河 + 各家副露；供 AI 推算剩余枚数） */
	private int[] buildVisible34(int seat) {
		int[] visible = new int[34];
		for (int c : ps[seat].hand) {
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue; // 万能牌不计入牌种统计
			visible[TileEfficiency.codeToIndex(c)]++;
		}
		for (int s = 0; s < 4; s++) {
			for (int c : ps[s].river)
				visible[TileEfficiency.codeToIndex(c)]++;
			for (Fuuro f : ps[s].melds)
				for (int c : f.tiles)
					visible[TileEfficiency.codeToIndex(c)]++;
		}
		return visible;
	}

	/** 立直打点估算：对每种打牌选择的每个存活听牌按“立直荣和（点闲家）”试算，取最大支付（打点高时听张少也值得立直） */
	private int estimateRiichiValue(int seat, int[] visible) {
		int[] own = new int[34];
		for (int c : ps[seat].hand) {
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue; // 万能牌不计入牌种统计
			own[TileEfficiency.codeToIndex(c)]++;
		}
		List<Integer> doraInd = new ArrayList<>();
		for (int c : wall.revealedDoras())
			doraInd.add(mcr.riichi_arise.game.TileFlag.base(c)); // 透明标志不影响宝牌匹配
		long best = 0;
		List<Integer> hand = ps[seat].hand;
		// 枚举每种打牌（14 张去掉任意一张 = 13 张基牌）——只试“打刚摸牌”会漏掉打别的牌才成立的听牌形
		for (int d = 0; d < hand.size(); d++) {
			if (mcr.riichi_arise.game.TileFlag.isWild(hand.get(d)))
				continue; // 万能牌不可打出，跳过该"打牌选择"
			int removed = hand.remove(d);
			for (int i = 0; i < 34; i++) {
				if (4 - (visible[i] - own[i]) <= 0)
					continue;
				int code = i < 27 ? (i / 9) * 10 + i % 9 + 1 : i - 27 + 30;
				List<Integer> test = new ArrayList<>(hand);
				test.add(code);
				if (!Mahjong4jBridge.isWinnableShape(test, ps[seat].melds))
					continue;
				var r = scoreHand(test, ps[seat].melds, seat, false, true, false, Mahjong4jBridge.Flags.NONE,
						doraInd, 0);
				if (r.win())
					best = Math.max(best, r.score().getRon());
				if (best >= 5200)
					break; // 早停：打点门槛只有一档
			}
			hand.add(d, removed);
			if (best >= 5200)
				break;
		}
		return (int) Math.min(Integer.MAX_VALUE, best);
	}

	/** 当前听牌的可和枚数：枚举每种打牌选择，对每张仍“存活”的候选牌试和，取最大活听
	 *  （剩余 4 - 场外可见数，自己手牌不计入场外；只试“打刚摸牌”会漏掉打别的牌才成立的听牌形 → waits=0 → 拖一巡才立） */
	private int countWaits(int seat, int[] visible) {
		int[] own = new int[34];
		for (int c : ps[seat].hand) {
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				continue; // 万能牌不计入牌种统计
			own[TileEfficiency.codeToIndex(c)]++;
		}
		int best = 0;
		List<Integer> hand = ps[seat].hand;
		for (int d = 0; d < hand.size(); d++) {
			if (mcr.riichi_arise.game.TileFlag.isWild(hand.get(d)))
				continue; // 万能牌不可打出，跳过该"打牌选择"
			int removed = hand.remove(d);
			int waits = 0;
			for (int i = 0; i < 34; i++) {
				int remain = 4 - (visible[i] - own[i]); // 场外可见 = visible - own
				if (remain <= 0)
					continue;
				int code = i < 27 ? (i / 9) * 10 + i % 9 + 1 : i - 27 + 30;
				List<Integer> test = new ArrayList<>(hand);
				test.add(code);
				if (Mahjong4jBridge.isWinnableShape(test, ps[seat].melds))
					waits += remain;
			}
			hand.add(d, removed);
			best = Math.max(best, waits);
		}
		return best;
	}

	/** 当前宝牌（指示牌下一张）34 布尔 */
	private boolean[] buildDora34() {
		boolean[] dora = new boolean[34];
		for (int c : wall.revealedDoras())
			dora[TileEfficiency.codeToIndex(c)] = true;
		return dora;
	}

	/** 听牌等待张记法（流局显示/牌谱 H|d 用，如 "37m1z"；无等待张返回 ""）。
	 *  与流局听牌判定（{@link Mahjong4jBridge#isTenpai}）同一套 {@link Mahjong4jBridge#isWinnableShape} 和牌形判定：
	 *  此前用 {@link RiichiBot#shantenOf}（仅一般型向听）会把七对子/国士无双听牌家判成"未听牌"，
	 *  流局播报与牌谱漏报该听牌家（罚符照收但显示成未听牌）。副露家（手牌不足 13 张）同样按副露参与判定。 */
	private String waitNotation(List<Integer> hand, List<Fuuro> melds) {
		java.util.Set<Integer> waitIdx = new java.util.LinkedHashSet<>();
		for (int code = 1; code <= 36; code++) {
			if (code == 10 || code == 20)
				continue; // 红五与普通五同索引（10/20 为红五编码位，非 34 种牌面）
			int idx = TileEfficiency.codeToIndex(code);
			int cnt = 0;
			for (int c : hand)
				if (TileEfficiency.codeToIndex(c) == idx)
					cnt++;
			if (cnt >= 4)
				continue; // 该种牌已全可见，不可能等
			List<Integer> h = new ArrayList<>(hand);
			h.add(code);
			if (Mahjong4jBridge.isWinnableShape(h, melds))
				waitIdx.add(idx);
		}
		StringBuilder sb = new StringBuilder();
		for (int idx : waitIdx) {
			// 34 索引 → code（红五按普通 5 显示）
			int code = idx < 9 ? idx + 1 : idx < 18 ? idx - 8 + 10 : idx < 27 ? idx - 17 + 20 : idx - 27 + 30;
			if (sb.length() > 0)
				sb.append(' ');
			sb.append(MahjongTileNotation.format(List.of(code)));
		}
		return sb.toString();
	}

	/** 管理指令：替换某座位手牌（/murmol mahjong replace）。仅对局中有效；返回 false = 座位/张数非法 */
	public boolean replaceHand(int seat, List<Integer> codes) {
		if (seat < 0 || seat > 3 || codes.isEmpty() || codes.size() > 14)
			return false;
		RiichiPlayer p = ps[seat];
		p.hand.clear();
		p.hand.addAll(codes);
		p.sortHand();
		st.clearSelection();
		if (turn == seat && waitingDiscard) {
			// 该家正待打牌：14 张 = 含刚摸的牌（保留摸牌位渲染），否则视为无摸牌
			boolean hasDrawn = codes.size() % 3 == 2;
			justDrew = hasDrawn;
			st.drawnSeat = hasDrawn ? seat : -1;
			st.turnDeadline = level.getGameTime() + st.turnLimit; // 重置本巡思考时间
		} else {
			st.drawnSeat = -1;
		}
		writeBack();
		FengPanBlock.rerenderTable(level, origin); // 重建交互代理（手牌张数可能变化）
		broadcast(p.name + " 的手牌已被管理员替换为 " + MahjongTileNotation.format(codes));
		return true;
	}

	private int seatOf(String uuid) {
		for (int i = 0; i < 4; i++)
			if (ps[i].uuid.equals(uuid))
				return i;
		return -1;
	}

	/** 写回 RichiTableState（渲染层唯一数据源）并按观看者过滤广播整桌快照 */
	private void writeBack() {
		for (int i = 0; i < pc(); i++) {
			st.hands[i] = ps[i].handNotation();
			// 玻璃之间：透明牌的真实牌面单独同步，对手可透过玻璃牌背看到（位置见 RichiTableSync）。
			// 用开局固定的 glassMode，不读可变的 st.roomType：终局后改大厅配置不应改写上一局的透明牌数据
			List<Integer> glass = new ArrayList<>();
			if (glassMode)
				for (int c : ps[i].hand)
					if (mcr.riichi_arise.game.TileFlag.isGlass(c))
						glass.add(c);
			st.glassHands[i] = MahjongTileNotation.format(glass);
			// 拔北不算副露：只更新 st.kita（快照独立字段同步），不掺进副露串
			st.melds[i] = ps[i].meldNotation();
			st.rivers[i] = ps[i].riverNotation();
			st.points[i] = ps[i].points;
		}
		// 三麻空座（座位 3）：手牌/副露/牌河清空串，防止残留上一局渲染
		if (pc() == 3) {
			st.hands[3] = "";
			st.glassHands[3] = "";
			st.melds[3] = "";
			st.rivers[3] = "";
		}
		st.wall = MahjongTileNotation.format(wall.remainingCodes());
		st.doraWall = MahjongTileNotation.format(wall.doraStackTiles());
		st.revealedIndicators = wall.revealedIndicatorCount();
		// 紫水晶之间：公开备选牌区 + 当前选牌座位
		st.candidates = MahjongTileNotation.format(candidates);
		st.candidatePickSeat = pickPending ? pickSeat : -1;
		// 青金石之间：换牌阶段状态同步（各座位选中手牌下标；客户端据此高亮已选牌）
		st.swapPending = swapActive;
		for (int i = 0; i < 4; i++) {
			StringBuilder sw = new StringBuilder();
			for (int idx : swapSel[i]) {
				if (sw.length() > 0)
					sw.append(',');
				sw.append(idx);
			}
			st.swapPicks[i] = sw.toString();
		}
		RichiTableSync.broadcast(level, origin);
		mcr.riichi_arise.net.RichiNetManager.pushTableSnapshot(level, origin, st); // 内网订阅者快照同步
	}

	private static int parseInt(String s, int def) {
		try {
			return Integer.parseInt(s.trim());
		} catch (Exception e) {
			return def;
		}
	}

	private void messageTable(String key, Object... args) {
		FengPanBlock.messageTable(level, st, key, args);
	}

	/** 天凤式角色语音：对局事件 → 通知桌周附近客户端播报某座玩家的语音（声音文件由客户端按各座语音自行播） */
	private void voiceEvent(int seat, mcr.riichi_arise.voice.VoiceEvents ev) {
		mcr.riichi_arise.network.VoicePayloads.sendVoice(level, origin, seat, ev.code());
	}

	/**
	 * 流局听牌/未听语音：每位参战玩家只听到自己那家的"听牌/未听"语音（不同结果不交叉播报）；
	 * 未入座的观战者则按距离取最近一家（角色或玩家），播报该家的结果语音。
	 */
	private void announceDrawVoices(java.util.List<Integer> tenpai) {
		for (int seat = 0; seat < pc(); seat++) {
			ServerPlayer p = st.playerOf(level, seat);
			if (p != null)
				mcr.riichi_arise.network.VoicePayloads.sendVoiceTo(p, origin, seat, drawVoiceCode(tenpai, seat));
		}
		mcr.riichi_arise.render.TableLayout.Geom geom = mcr.riichi_arise.render.TableLayout.of(level, origin);
		for (ServerPlayer p : level.players()) {
			if (p.level() != level || seatOf(p.getUUID().toString()) >= 0)
				continue; // 参战者已按自己的结果单独播报
			if (p.distanceToSqr(geom.center()) > 24 * 24)
				continue;
			int nearest = -1;
			double best = Double.MAX_VALUE;
			for (int seat = 0; seat < pc(); seat++) {
				double d = p.distanceToSqr(geom.rows()[seat]);
				if (d < best) {
					best = d;
					nearest = seat;
				}
			}
			if (nearest >= 0)
				mcr.riichi_arise.network.VoicePayloads.sendVoiceTo(p, origin, nearest,
						drawVoiceCode(tenpai, nearest));
		}
	}

	/** 流局语音事件码：听牌家 TENPAI / 未听家 NOTEN */
	private static int drawVoiceCode(java.util.List<Integer> tenpai, int seat) {
		return (tenpai.contains(seat) ? mcr.riichi_arise.voice.VoiceEvents.TENPAI
				: mcr.riichi_arise.voice.VoiceEvents.NOTEN).code();
	}

	/** 自风/场风方位后缀（索引 0..3 = 東南西北，与 mjsdb 报番音频文件对应） */
	private static final String[] WIND_KEYS = { "TON", "NAN", "SHAA", "PEI" };

	/**
	 * 报番键列表（S→C 发给客户端，客户端 YakuVoices 解析）：
	 * <ol><li>役种英文名，其中自风/场风替换为带具体方位的 JIKAZE_TON / BAKAZE_NAN 等（报牌名）</li>
	 * <li>宝牌计数：表宝牌、红宝牌、拔北（三麻）、里宝牌按 DORA/RED/KITA/URA + 数量（如 DORA3、URA13），
	 * 顺序为表 → 红 → 拔北 → 里（客户端把 KITA 按张数报 dora 系列，与宝牌同音）</li></ol>
	 */
	private List<String> buildFanKeys(Mahjong4jBridge.WinResult r, int seat) {
		List<String> keys = new ArrayList<>();
		int selfWind = Math.floorMod(seat - dealerSeat(), pc());
		for (String n : yakuOrder(r.yakuNames())) {
			if (n.equals("JIKAZE"))
				keys.add("JIKAZE_" + WIND_KEYS[selfWind]);
			else if (n.equals("BAKAZE"))
				keys.add("BAKAZE_" + WIND_KEYS[st.roundWind]);
			else
				keys.add(n);
		}
		// 真役满不计宝牌/拔北（与 buildYakuList 一致）：否则会多报一条界面列表里不存在的宝牌语音
		// 累计役满照常报宝牌/拔北/里宝牌
		if (r.trueYakuman())
			return keys;
		appendDoraKeys(keys, "DORA", r.doraHits().size()); // 表宝牌
		appendDoraKeys(keys, "RED", r.redHits().size()); // 红宝牌
		appendDoraKeys(keys, "KITA", ps[seat].kitaCount); // 拔北（三麻）：表/红之后、里之前（与宝牌同音）
		appendDoraKeys(keys, "URA", r.uraHits().size()); // 里宝牌
		return keys;
	}

	/** 追加宝牌计数键：0 张不报；1 张报牌名；2-12 报数量；13+ 报"一大堆" */
	private static void appendDoraKeys(List<String> keys, String base, int count) {
		if (count > 0)
			keys.add(count == 1 ? base : base + Math.min(count, 13));
	}

	/** 聊天框向桌心 16 格内所有玩家播报（副露/立直/和牌/流局等每次操作实时通知；个人提示走动作栏不受影响）。
	 *  观战者是否收到桌况聊天跟随客户端配置"观战显示牌局内容"（关闭时观战者收不到牌局聊天，参战四家始终可见） */
	private void broadcast(String text) {
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		var box = new net.minecraft.world.phys.AABB(c.x - 16, c.y - 16, c.z - 16,
				c.x + 16, c.y + 16, c.z + 16);
		for (ServerPlayer p : level.getEntitiesOfClass(ServerPlayer.class, box))
			if (isGamePlayer(p) || spectatorShowEnabled())
				p.sendSystemMessage(Component.literal("§6<麻雀>§r " + text));
	}

	/** 该玩家是否为本桌参战雀士（4 家中任一家） */
	private boolean isGamePlayer(ServerPlayer p) {
		String u = p.getUUID().toString();
		for (int s = 0; s < 4; s++)
			if (u.equals(st.players[s]))
				return true;
		return false;
	}

	/** 观战显示牌局内容（mod 客户端配置，默认开）；专用服务器未加载客户端配置时按默认启用 */
	private static boolean spectatorShowEnabled() {
		try {
			return mcr.riichi_arise.RichiConfig.SPECTATOR_SHOW_TABLE.get();
		} catch (RuntimeException e) {
			return true;
		}
	}

	/** 配置开启时，向桌心 8 格内观战者（非参战玩家）执行 action（和牌/结算界面同步用） */
	private void sendToSpectators(java.util.function.Consumer<ServerPlayer> action) {
		if (!spectatorShowEnabled())
			return;
		Vec3 c = FengPanBlock.tableCenter(level, origin);
		var box = new net.minecraft.world.phys.AABB(c.x - 8, c.y - 8, c.z - 8, c.x + 8, c.y + 8, c.z + 8);
		for (ServerPlayer p : level.getEntitiesOfClass(ServerPlayer.class, box))
			if (!isGamePlayer(p))
				action.accept(p);
	}

	/** 牌面显示名（播报用） */
	private static String tileName(int code) {
		return mcr.riichi_arise.MahjongTileItem.create(code).getHoverName().getString();
	}
}

