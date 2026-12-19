package mcr.riichi_arise.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import mcr.riichi_arise.event.Dist;
import mcr.riichi_arise.event.SubscribeEvent;
import mcr.riichi_arise.event.EventBusSubscriber;
import mcr.riichi_arise.event.client.ClientTickEvent;
import mcr.riichi_arise.event.client.InputEvent;
import mcr.riichi_arise.event.client.RegisterGuiLayersEvent;

import mcr.riichi_arise.RichiiAriseMod;
import mcr.riichi_arise.game.RichiTableState;
import mcr.riichi_arise.network.MahjongSettlementPayload;
import mcr.riichi_arise.network.MahjongTablePayload;

/**
 * 牌谱回放（屏幕叠加层，非 Screen——不遮挡鼠标、不暂停游戏输入）：读取服务端发来的 .log 全文，
 * 逐事件回放到风盘实体牌上——每步快照合成 ViewMessage 走 {@link MahjongTableClient#applyReplay}
 * 同一渲染管线（增量 diff），回放期间该桌实时同步被屏蔽，退出（{@link #end}）时恢复真实状态。
 * 左侧半透明叠加层为控制/说明：局目/巡目/指示牌 + 四家手牌/副露/牌河 + 当前动作。
 * 键盘：↑↓ 巡目步进，←→ 切换局目，PgUp/PgDn 切换对局（同桌多局牌谱），Pause 播放/暂停，End/Esc 退出回放。
 * 回放推导：摸牌 = 牌山尾（吃/碰/明杠后该家不摸，暗杠/加杠后岭上摸）；指示牌数 = 1 + 暗杠/加杠次数。
 */
@EventBusSubscriber(modid = RichiiAriseMod.MODID, value = Dist.CLIENT)
public final class PaipuReplay {
	private static final int PANEL_W = 132;
	private static final int PLAY_INTERVAL = 15; // 播放速度：每 15tick 一步

	private PaipuReplay() {
	}

	// ==================================================================
	// 会话状态（null session = 未在回放）
	// ==================================================================

	private static Session session;

	/** 一次回放会话（一张桌的 .log 全文解析结果 + 播放进度） */
	private static final class Session {
		final long originPacked;
		final boolean fromList; // 从牌谱列表打开：Esc 退出后返回列表
		final List<Game> games = new ArrayList<>();
		int gameIdx, handIdx, cursor; // cursor = 事件下标（0..events.size()，=size 时显示结果）
		List<Snap> frames; // 当前手牌 0..events.size() 的快照缓存
		boolean playing;
		int playCooldown;
		boolean pendingFinal; // 已到最后一局终局帧：等结算界面关闭后展示终局结算
		String errorMsg; // 解析失败/无记录提示

		Session(long originPacked, String content, boolean fromList) {
			this.originPacked = originPacked;
			this.fromList = fromList;
			PaipuReplay.parse(this, content);
		}
	}

	/** 从牌谱列表打开回放（点击条目，内容到达时调用；startGame = 列表点选的对局序号） */
	public static void open(long originPacked, String content, boolean fromList, int startGame) {
		open(originPacked, content, fromList, startGame, null);
	}

	/** 打开回放（通用）：returnTo = Esc 退出后的返回界面（null = 按原逻辑返回服务端牌谱列表） */
	public static void open(long originPacked, String content, boolean fromList, int startGame, Runnable returnTo) {
		end();
		// 回放是 HUD 叠加层，必须关闭当前 Screen（列表/详情），否则键盘事件被界面挡住
		Minecraft.getInstance().gui.setScreen(null);
		session = new Session(originPacked, content, fromList);
		MahjongTableClient.beginReplay(originPacked); // 回放驱动风盘实体，实时同步暂时屏蔽
		if (startGame > 0 && !session.games.isEmpty())
			session.gameIdx = Math.min(startGame, session.games.size() - 1);
		prepareHand();
		PaipuReplay.returnTo = returnTo;
	}

	/** 从本地牌谱库打开回放（Esc 返回本地列表） */
	public static void openLocal(long originPacked, String content) {
		open(originPacked, content, true, 0, () -> PaipuLocalScreen.open());
	}

	/** 列表屏点击条目时置位：下一次收到牌谱全文按"来自列表"处理（Esc 返回列表） */
	public static boolean pendingFromList;

	/** PaipuPayload.Data 到达时取用（消费式） */
	public static boolean consumePendingFromList() {
		boolean v = pendingFromList;
		pendingFromList = false;
		return v;
	}

	/** 结束回放，恢复桌面真实状态；returnTo 优先，其次 fromList 返回服务端牌谱列表 */
	public static void end() {
		if (session == null)
			return;
		boolean backToList = session.fromList;
		session = null;
		MahjongTableClient.endReplay();
		Runnable ret = returnTo;
		returnTo = null;
		if (ret != null)
			ret.run();
		else if (backToList)
			PaipuListScreen.open();
	}

	/** 回放退出后的自定义返回界面（本地牌谱库用；null = 默认逻辑） */
	private static Runnable returnTo;

	public static boolean active() {
		return session != null;
	}

	// ==================================================================
	// 解析
	// ==================================================================

	/** 一局的开局数据 + 事件序列 + 结果行 */
	private static final class Hand {
		final String[] init = new String[4];
		String wall = "", dora = "", rinshan = ""; // rinshan = 王牌区岭上 4 张（旧格式日志为空）
		final List<String[]> events = new ArrayList<>(); // T 行 token（不含 T）
		String result = ""; // H 行结果（展示文本，含支付点数）
		String bannerResult = ""; // boss 栏横幅文本（与实时 boss 条一致：荣和不含支付点数）
		String drawResult = ""; // 流局听牌说明
		boolean ron; // 荣和（供终帧点数结算）
		int winSeat = -1, fromSeat = -1;
		long pay; // 荣和支付（终帧点数；青天井可超出 32 位）
		String winType = ""; // "ron"/"tsumo"（结算界面用；流局为空）
		String yaku = ""; // 役种（H 行原文，+ 分隔）
		int han, fu; // 翻/符
	}

	private static final class Game {
		final String[] names = new String[4];
		final long[] startPoints = { 25000, 25000, 25000, 25000 };
		int playerCount = 4; // 三麻判定：G 行第 4 席名占位 "-"（见 MahjongGameLog.gameStart）
		final List<Hand> hands = new ArrayList<>();
		String end = ""; // E 行
		final long[] endPoints = { 25000, 25000, 25000, 25000 };
		boolean hasEnd; // E 行是否出现
		boolean aotenjou; // G 行第 11 段：青天井模式（旧日志缺省 false）
	}

	/** 某一步的整桌快照（含驱动风盘实体所需全部字段） */
	private static final class Snap {
		@SuppressWarnings("unchecked")
		final List<Integer>[] hands = new List[4];
		@SuppressWarnings("unchecked")
		final List<Integer>[] rivers = new List[4];
		final String[] melds = new String[4];
		final boolean[] riichi = new boolean[4];
		final int[] riichiRiverIdx = { -1, -1, -1, -1 };
		final int[] riichiSticks = new int[4];
		final int[] kita = new int[4]; // 各家拔北数（三麻，T|席|b 行累加）
		final long[] points = new long[4];
		int indicators = 1;
		int discards;
		int wallCount;
		int turnSeat = -1;
	}

	private static void parse(Session s, String content) {
		if (content == null || content.isEmpty()) {
			s.errorMsg = "gui.riichi_arise.paipu.none";
			return;
		}
		Game g = null;
		Hand h = null;
		// 旧格式日志每局第一手的 S 行写在 G 行之前（已修复写入顺序）：前看一行，S 后紧跟 G 则挂到该 G 的对局
		Hand pendingFirst = null;
		String[] lines = content.split("\n");
		for (int li = 0; li < lines.length; li++) {
			String line = lines[li].trim();
			if (line.isEmpty())
				continue;
			String[] t = line.split("\\|", -1);
			switch (t[0]) {
				case "G" -> {
					g = new Game();
					s.games.add(g);
					h = null;
					for (int i = 0; i < 4 && 3 + i < t.length; i++)
						g.names[i] = t[3 + i];
					for (int i = 0; i < 4 && 7 + i < t.length; i++)
						g.startPoints[i] = parseLong(t[7 + i]);
					g.playerCount = "-".equals(g.names[3]) ? 3 : 4; // 三麻第 4 席名占位 "-"
					g.aotenjou = t.length > 11 && "1".equals(t[11]); // 青天井标记（旧日志缺省 false）
					if (pendingFirst != null) {
						g.hands.add(pendingFirst); // 旧格式：该局第一手 S 行在 G 行之前
						pendingFirst = null;
					}
				}
				case "S" -> {
					Hand nh = new Hand();
					for (int i = 0; i < 4 && 1 + i < t.length; i++)
						nh.init[i] = t[1 + i];
					nh.wall = t.length > 5 ? t[5] : "";
					nh.dora = t.length > 6 ? t[6] : "";
					nh.rinshan = t.length > 7 ? t[7] : "";
					if (g == null || nextMark(lines, li).equals("G")) {
						pendingFirst = nh; // S 在 G 前（旧格式）或尚无对局：先暂存
					} else {
						h = nh;
						g.hands.add(h);
					}
				}
				case "T" -> {
					if (h != null && t.length >= 3)
						h.events.add(t);
				}
				case "H" -> {
					if (h == null || g == null)
						continue;
					if (t.length > 2 && t[2].equals("d")) {
						// 流局：掩码 + 待张（按席序）
						int mask = parseInt(t.length > 3 ? t[3] : "0");
						StringBuilder sb = new StringBuilder();
						int k = 0;
						for (int seat = 0; seat < 4; seat++)
							if ((mask & 1 << seat) != 0)
								sb.append(g.names[seat]).append(" 听牌 ")
										.append(t.length > 4 + k ? t[4 + k++] : "").append("  ");
						h.drawResult = sb.toString().trim();
					} else {
						// 荣和：H|n|r|和席|放铳席|翻|符|点数|役种|... / 自摸：H|n|t|和席|翻|符|役种|...
						boolean ron = t.length > 2 && t[2].equals("r");
						int win = parseInt(t.length > 3 ? t[3] : "0");
						String name = nameOf(g, win);
						String body, bannerBody;
						if (ron) {
							h.ron = true;
							h.winType = "ron";
							h.winSeat = win;
							h.fromSeat = parseInt(t.length > 4 ? t[4] : "0");
							h.pay = parseLong(t.length > 7 ? t[7] : "0");
							h.han = parseInt(t.length > 5 ? t[5] : "0");
							h.fu = parseInt(t.length > 6 ? t[6] : "0");
							h.yaku = t.length > 8 ? t[8] : "";
							String yaku = h.yaku;
							body = name + " 荣和自 " + nameOf(g, h.fromSeat) + "：" + yaku + "　"
									+ (t.length > 5 ? t[5] : "?") + "翻" + (t.length > 6 ? t[6] : "?") + "符　"
									+ (t.length > 7 ? t[7] : "?") + "点";
							// 横幅与实时 boss 条一致：去掉支付点数（点数仍保留在 result 供牌谱列表展示）
							bannerBody = name + " 荣和自 " + nameOf(g, h.fromSeat) + "：" + yaku + "　"
									+ (t.length > 5 ? t[5] : "?") + "翻" + (t.length > 6 ? t[6] : "?") + "符";
						} else {
							h.winType = "tsumo";
							h.winSeat = win;
							h.han = parseInt(t.length > 4 ? t[4] : "0");
							h.fu = parseInt(t.length > 5 ? t[5] : "0");
							h.yaku = t.length > 6 ? t[6] : "";
							String yaku = h.yaku;
							body = name + " 自摸：" + yaku + "　" + (t.length > 4 ? t[4] : "?") + "翻"
									+ (t.length > 5 ? t[5] : "?") + "符";
							bannerBody = body;
						}
						h.result = h.result.isEmpty() ? body : h.result + "\n" + body;
						h.bannerResult = h.bannerResult.isEmpty()
								? bannerBody : h.bannerResult + "\n" + bannerBody;
					}
				}
				case "E" -> {
					if (g != null) {
						g.end = "终局点数 " + (t.length > 1 ? t[1] : "");
						String[] pts = (t.length > 1 ? t[1] : "").split(",");
						for (int i = 0; i < 4 && i < pts.length; i++)
							g.endPoints[i] = parseLong(pts[i]);
						g.hasEnd = true;
					}
				}
			}
		}
		if (s.games.isEmpty())
			s.errorMsg = "gui.riichi_arise.paipu.none";
	}

	private static long parseLong(String str) {
		try {
			return Long.parseLong(str.trim());
		} catch (RuntimeException e) {
			return 0L;
		}
	}

	private static int parseInt(String str) {
		try {
			return Integer.parseInt(str.trim());
		} catch (Exception e) {
			return 0;
		}
	}

	/** 向后找第一个非空行的行类型标记（G/T/H/E/S），供"旧格式 S 在 G 前"的归属判断 */
	private static String nextMark(String[] lines, int from) {
		for (int j = from + 1; j < lines.length; j++) {
			String l = lines[j].trim();
			if (!l.isEmpty())
				return l.split("\\|", -1)[0];
		}
		return "";
	}

	private static String nameOf(Game g, int seat) {
		return g != null && seat >= 0 && seat < 4 && g.names[seat] != null && !g.names[seat].isEmpty()
				? g.names[seat]
				: "P" + (seat + 1);
	}

	// ==================================================================
	// 快照重建（切局时一次性构建全部帧，事件数 <150，开销可忽略）
	// ==================================================================

	private static void prepareHand() {
		Session s = session;
		if (s == null)
			return;
		s.frames = null;
		Game g = curGame();
		if (g == null || g.hands.isEmpty()) {
			// 不完整对局（无 S 行）没有可回放内容
			if (g != null)
				s.errorMsg = "gui.riichi_arise.paipu.none";
			return;
		}
		s.handIdx = Math.floorMod(s.handIdx, g.hands.size());
		Hand h = g.hands.get(s.handIdx);
		List<Snap> out = new ArrayList<>();
		Snap s0 = new Snap();
		for (int seat = 0; seat < 4; seat++) {
			s0.hands[seat] = tryParse(h.init[seat]);
			s0.rivers[seat] = new ArrayList<>();
			s0.melds[seat] = "";
			s0.points[seat] = g.startPoints[seat];
		}
		ArrayDeque<Integer> wall = new ArrayDeque<>(tryParse(h.wall));
		// 岭上牌（王牌区 4 张）：暗杠/加杠后的补牌从岭上取，与普通牌山无关。
		// 旧格式日志（无岭上段）退回旧规则：岭上 ≈ 牌山尾。
		ArrayDeque<Integer> rinshan = new ArrayDeque<>(tryParse(h.rinshan));
		s0.wallCount = wall.size();
		out.add(s0);
		// 紫水晶之间：T 行带"实际摸入牌"（d 事件第 6 段）即本局启用备选牌区。
		// 回放按真实规则维护备选区：庄家首切后从牌山尾翻 3 张，选走一张后牌山仍够 3 张则补 1 张。
		// 备选牌在翻出时即离开牌山，因此回放的牌山存量与真实对局一致。
		boolean amethystHand = false;
		for (String[] t : h.events)
			if (t.length > 5 && t[2].equals("d") && t[5].trim().matches("\\d+")) {
				amethystHand = true;
				break;
			}
		final int dealerSeat = g.playerCount > 0 ? s.handIdx % g.playerCount : 0;
		ArrayDeque<Integer> cand = new ArrayDeque<>();
		boolean candReady = false;
		String lastMeldNoDrawSeat = null; // 上次吃/碰/明杠的席位（该家切牌不摸）
		boolean lastKong = false; // 上一步是暗杠/加杠（下一步摸岭上）
		for (String[] t : h.events) {
			Snap prev = out.get(out.size() - 1);
			Snap snap = copy(prev);
			int seat = parseInt(t[1]);
			String action = t[2];
			switch (action) {
				case "d" -> {
					// 摸牌推导：日志显式记录了本次摸入的牌（紫水晶之间选牌）时优先采用；
					// 否则按旧规则：吃/碰/明杠后该家不摸；暗杠/加杠后摸岭上；其余摸牌山尾
					int loggedDraw = t.length > 5 && t[5].trim().matches("\\d+") ? parseInt(t[5]) : -1;
					boolean noDraw = String.valueOf(seat).equals(lastMeldNoDrawSeat);
					if (loggedDraw >= 0) {
						snap.hands[seat].add(loggedDraw);
						lastMeldNoDrawSeat = null;
						// 备选牌在翻牌时已离开牌山：优先从备选区扣除，不在备选区才从牌山扣
						if (!(amethystHand && candReady && cand.remove(Integer.valueOf(loggedDraw))))
							wall.remove(Integer.valueOf(loggedDraw));
					} else if (noDraw)
						lastMeldNoDrawSeat = null;
					else if (lastKong && !rinshan.isEmpty())
						snap.hands[seat].add(rinshan.pollLast());
					else if (!wall.isEmpty())
						snap.hands[seat].add(wall.pollLast());
					lastKong = false;
					List<Integer> disc = tryParse(t.length > 3 ? t[3] : "");
					if (!disc.isEmpty()) {
						int code = disc.get(0);
						if (!snap.hands[seat].remove(Integer.valueOf(code))) {
							// 红五与普通五等价兜底
							for (int i = snap.hands[seat].size() - 1; i >= 0; i--) {
								int c = snap.hands[seat].get(i);
								if (sameTile(c, code)) {
									snap.hands[seat].remove(i);
									break;
								}
							}
						}
						snap.rivers[seat].add(code);
					}
					snap.discards++;
					if (t.length > 4 && t[4].contains("r")) {
						snap.riichi[seat] = true;
						snap.riichiRiverIdx[seat] = snap.rivers[seat].size() - 1;
						snap.riichiSticks[seat] = 1;
						snap.points[seat] -= 1000;
					}
					if (amethystHand) {
						if (!candReady && seat == dealerSeat) {
							// 庄家首切后：从牌山尾翻出接下来的 3 张备选牌
							candReady = true;
							for (int k = 0; k < 3 && !wall.isEmpty(); k++)
								cand.add(wall.pollLast());
						} else if (candReady && loggedDraw >= 0 && wall.size() >= 3) {
							// 选走一张后牌山仍够 3 张：补 1 张进备选区（不足则不再补充）
							cand.add(wall.pollLast());
						}
					}
					snap.turnSeat = seat;
					snap.wallCount = wall.size();
				}
				case "c", "p", "k" -> {
					snap.melds[seat] = appendMeld(snap.melds[seat], t.length > 3 ? t[3] : "");
					int from = parseInt(t.length > 4 ? t[4] : "0");
					if (from >= 0 && from < 4 && !snap.rivers[from].isEmpty())
						snap.rivers[from].remove(snap.rivers[from].size() - 1);
					snap.turnSeat = seat;
					lastMeldNoDrawSeat = String.valueOf(seat);
				}
				case "a", "g" -> {
					for (int code : tryParse(t.length > 3 ? t[3] : ""))
						snap.hands[seat].remove(Integer.valueOf(code));
					// 加杠（g）追加 '!'：渲染层把第 4 张叠在横放牌上，不做成明杠
					snap.melds[seat] = appendMeld(snap.melds[seat],
							(t.length > 3 ? t[3] : "") + ("g".equals(t[2]) ? "!" : ""));
					snap.indicators = Math.min(5, snap.indicators + 1); // 暗杠/加杠揭新宝
					snap.turnSeat = seat;
					lastKong = true; // 下一步摸岭上
				}
				case "b" -> {
				// 拔北（三麻）：北风从手牌移出（拔北数累加，syncToTable 经独立 kita 字段交给渲染，不算副露）；
					// 与内核 actionKita 一致：拔北后摸岭上补牌、不翻新宝牌（指示牌数仅暗杠/加杠递增）
					List<Integer> tiles = tryParse(t.length > 3 ? t[3] : "");
					for (int code : tiles)
						snap.hands[seat].remove(Integer.valueOf(code));
					snap.kita[seat] += Math.max(1, tiles.size());
					snap.turnSeat = seat;
					lastKong = true; // 下一步摸岭上（与暗杠/加杠同路径）
				}
			}
			out.add(snap);
		}
		// 终帧点数：荣和收付（自摸/流局日志无分账，不推算）
		Snap lastFrame = out.get(out.size() - 1);
		if (h.ron && h.winSeat >= 0 && h.winSeat < 4 && h.fromSeat >= 0 && h.fromSeat < 4) {
			lastFrame.points[h.winSeat] += h.pay;
			lastFrame.points[h.fromSeat] -= h.pay;
		}
		s.frames = out;
		// cursor 夹到 [0, size-1]：step(-1) 跨局时 cursor 为 -1，未夹紧会导致 frames.get(-1) 崩溃
		s.cursor = Math.max(0, Math.min(s.cursor, out.size() - 1));
		syncToTable();
	}

	/** 当前快照合成 ViewMessage → 驱动风盘实体走同一渲染管线（增量 diff，只动变化的牌） */
	private static void syncToTable() {
		Session s = session;
		Game g = curGame();
		if (g == null || s.frames == null || s.frames.isEmpty())
			return;
		Snap snap = s.frames.get(s.cursor);
		Hand h = g.hands.get(s.handIdx);
		String[] hands = new String[4], rivers = new String[4];
		for (int i = 0; i < 4; i++) {
			snap.hands[i].sort(java.util.Comparator.comparingInt(PaipuReplay::handOrder)); // 回放自动理牌（真实对局手牌由服务端排序，回放侧补齐）
			hands[i] = mcr.riichi_arise.game.MahjongTileNotation.format(snap.hands[i]);
			rivers[i] = mcr.riichi_arise.game.MahjongTileNotation.format(snap.rivers[i]);
		}
		// 拔北不算副露：走快照独立 kita 字段（由 T|席|b| 行累加），副露串保持纯净
		String[] melds = new String[4];
		for (int i = 0; i < 4; i++)
			melds[i] = snap.melds[i];
		String[] names = new String[4];
		for (int i = 0; i < 4; i++)
			names[i] = g.names[i] == null ? "" : g.names[i];
		String banner = "";
		if (s.cursor == h.events.size()) {
			banner = !h.bannerResult.isEmpty() ? h.bannerResult.replace("\n", "  ")
					: (!h.drawResult.isEmpty() ? "【流局】" + h.drawResult : "【流局】");
		}
		MahjongTableClient.applyReplay(new MahjongTablePayload.ViewMessage(
				s.originPacked, 0, true, 0, // viewerSeat/openHand/dealAnim（回放全部明牌）
				hands, new int[4], new int[4], new int[4], rivers, melds, snap.kita.clone(), new int[4],
				snap.riichiRiverIdx.clone(), snap.riichiSticks.clone(),
				new int[] { 1, 1, 1, 1 }, snap.points.clone(), // handsExposed=1：回放手牌全部摊开朝上
				names, new int[4], new String[4], new String[4], new String[4], // 回放无 AI 形象
				h.dora, snap.indicators, snap.wallCount,
				snap.turnSeat, Math.floorMod(s.handIdx, g.playerCount) + 1,
				Math.floorMod(s.handIdx / g.playerCount, 4), 0, 0,
				-1, -1, -1, RichiTableState.PHASE_PLAYING, g.playerCount, banner, "", new int[] { -1, -1, -1, -1 },
				RichiTableState.ROOM_TIE, "", -1, new int[4], false, new String[4], "", 0));
	}

	private static boolean sameTile(int a, int b) {
		a = mcr.riichi_arise.game.TileFlag.base(a);
		b = mcr.riichi_arise.game.TileFlag.base(b);
		int na = a == 0 ? 5 : a, nb = b == 0 ? 5 : b;
		if (na == nb)
			return true;
		// 花色相同数字相同（10-19 与 11-19 等）
		return a / 10 == b / 10 && (a % 10 == 0 ? 5 : a % 10) == (b % 10 == 0 ? 5 : b % 10);
	}

	/** 手牌理牌序：红五（code 0/10/20）按数字 5 归位（原自然排序会使其排到花色最前） */
	private static int handOrder(int c) {
		c = mcr.riichi_arise.game.TileFlag.base(c);
		int suit = c / 10, d = c % 10;
		int n = d == 0 ? 5 : d;
		return suit * 20 + n * 2 - (d == 0 ? 1 : 0); // 红五紧挨普通五之前
	}

	private static String appendMeld(String melds, String not) {
		return melds.isEmpty() ? not : melds + " " + not;
	}

	private static Snap copy(Snap p) {
		Snap s = new Snap();
		for (int i = 0; i < 4; i++) {
			s.hands[i] = new ArrayList<>(p.hands[i]);
			s.rivers[i] = new ArrayList<>(p.rivers[i]);
			s.melds[i] = p.melds[i];
			s.riichi[i] = p.riichi[i];
			s.riichiRiverIdx[i] = p.riichiRiverIdx[i];
			s.riichiSticks[i] = p.riichiSticks[i];
			s.kita[i] = p.kita[i];
			s.points[i] = p.points[i];
		}
		s.indicators = p.indicators;
		s.discards = p.discards;
		s.wallCount = p.wallCount;
		s.turnSeat = p.turnSeat;
		return s;
	}

	private static List<Integer> tryParse(String not) {
		try {
			return mcr.riichi_arise.game.MahjongTileNotation.parse(not);
		} catch (Exception e) {
			return new ArrayList<>();
		}
	}

	private static Game curGame() {
		Session s = session;
		return s != null && !s.games.isEmpty() ? s.games.get(Math.floorMod(s.gameIdx, s.games.size())) : null;
	}

	/** 当前手牌当前步骤的事件说明（overlay 当前动作行） */
	private static String eventText(Session s) {
		Game g = curGame();
		if (g == null || s.frames == null)
			return "";
		Hand h = g.hands.get(s.handIdx);
		if (s.cursor == 0)
			return "开局";
		if (s.cursor == h.events.size()) {
			if (!h.result.isEmpty())
				return "【和牌】" + h.result.replace("\n", "  ");
			if (!h.drawResult.isEmpty())
				return "【流局】" + h.drawResult;
			return "【流局】途中流局";
		}
		String[] t = h.events.get(s.cursor - 1);
		int seat = parseInt(t[1]);
		String name = nameOf(g, seat);
		String detail = t.length > 3 ? t[3] : "";
		return switch (t[2]) {
			case "d" -> name + " 切 " + detail + (t.length > 4 && t[4].contains("r") ? "（立直）" : "");
			case "c" -> name + " 吃 " + detail + "（← " + nameOf(g, parseInt(t.length > 4 ? t[4] : "0")) + "）";
			case "p" -> name + " 碰 " + detail + "（← " + nameOf(g, parseInt(t.length > 4 ? t[4] : "0")) + "）";
			case "k" -> name + " 明杠 " + detail + "（← " + nameOf(g, parseInt(t.length > 4 ? t[4] : "0")) + "）";
			case "a" -> name + " 暗杠 " + detail;
			case "g" -> name + " 加杠 " + detail;
			case "b" -> name + " 拔北"; // 三麻拔北（每次一张北风）
			case "q" -> name + " 九种九牌途中流局";
			default -> "";
		};
	}

	// ==================================================================
	// 输入 / 播放（无 Screen，事件总线全局键盘）
	// ==================================================================

	private static void step(int dir) {
		Session s = session;
		Game g = curGame();
		if (g == null || s.frames == null)
			return;
		int end = g.hands.get(s.handIdx).events.size();
		int before = s.cursor;
		s.cursor += dir;
		if (s.cursor < 0) {
			if (g.hands.size() > 1) {
				s.handIdx = Math.floorMod(s.handIdx - 1, g.hands.size());
				prepareHand();
				s.cursor = s.frames.size() - 1;
			} else
				s.cursor = 0;
		} else if (s.cursor > end) {
			if (s.handIdx < g.hands.size() - 1) {
				// 进入下一局；已是最后一局则停在终局帧（终局结算像真实对局一样结束后不绕回开局）
				s.handIdx++;
				s.cursor = 0;
				prepareHand();
			} else
				s.cursor = end;
		}
		syncToTable();
		// 正向步进首次到达本局终局帧：像真实对局一样弹出结算界面
		if (dir > 0 && s.cursor == end && before < end)
			onHandEnd(s);
	}

	private static void switchHand(int dir) {
		Session s = session;
		Game g = curGame();
		if (s == null || g == null || g.hands.isEmpty())
			return;
		s.handIdx = Math.floorMod(s.handIdx + dir, g.hands.size());
		s.cursor = 0;
		prepareHand();
	}

	/** 切换对局（同桌多份牌谱按 G…E 段依次排列） */
	private static void switchGame(int dir) {
		Session s = session;
		if (s == null || s.games.size() <= 1)
			return;
		s.gameIdx = Math.floorMod(s.gameIdx + dir, s.games.size());
		s.handIdx = 0;
		s.cursor = 0;
		prepareHand();
	}

	@SubscribeEvent
	public static void onKey(InputEvent.Key event) {
		if (event.getAction() != com.mojang.blaze3d.platform.InputConstants.PRESS || session == null)
			return;
		// 有 Screen 打开（如结算界面）时不接管键盘，避免 Esc 同时关闭结算与退出回放
		if (Minecraft.getInstance().gui.screen() != null)
			return;
		Session s = session;
		switch (event.getKey()) {
			case com.mojang.blaze3d.platform.InputConstants.KEY_UP -> {
				s.playing = false;
				step(-1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_DOWN -> {
				s.playing = false;
				step(1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_LEFT -> {
				s.playing = false;
				switchHand(-1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_RIGHT -> {
				s.playing = false;
				switchHand(1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP -> {
				s.playing = false;
				switchGame(-1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN -> {
				s.playing = false;
				switchGame(1);
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_PAUSE -> {
				s.playing = !s.playing;
				s.playCooldown = 0;
			}
			case com.mojang.blaze3d.platform.InputConstants.KEY_END, com.mojang.blaze3d.platform.InputConstants.KEY_ESCAPE -> end();
		}
	}

	@SubscribeEvent
	public static void onClientTick(ClientTickEvent.Post event) {
		Session s = session;
		if (s == null)
			return;
		// 单人暂停：回放整体定格（含终局结算弹出），恢复后从原帧继续
		if (ClientPause.paused())
			return;
		// 最后一局终局帧：等和牌结算界面关闭后，像真实对局一样接着弹终局结算
		if (s.pendingFinal && !MahjongSettlementScreen.showing()) {
			s.pendingFinal = false;
			showFinalSettlement(s);
		}
		if (!s.playing)
			return;
		if (--s.playCooldown > 0)
			return;
		s.playCooldown = PLAY_INTERVAL;
		Game g = curGame();
		if (g != null && s.frames != null) {
			int end = g.hands.get(s.handIdx).events.size();
			if (s.cursor < end) {
				s.cursor++;
				syncToTable();
				if (s.cursor == end) {
					s.playing = false; // 播放到终局帧暂停并弹结算，像真实对局一样等待确认
					onHandEnd(s);
				}
			} else if (s.handIdx < g.hands.size() - 1) {
				// 本局播完进入下一局；已是最后一局则停在终局帧（不绕回开局，避免像"跳到下一对局"）
				s.handIdx++;
				s.cursor = 0;
				prepareHand();
			} else
				s.playing = false;
		} else
			s.playing = false;
	}

	// ==================================================================
	// 结算界面（回放到达终局帧时像真实对局一样弹出）
	// ==================================================================

	/** 到达本局终局帧：弹和牌结算（流局不弹，与真实对局一致）；最后一局则记下待弹终局结算 */
	private static void onHandEnd(Session s) {
		Game g = curGame();
		if (g == null)
			return;
		if (s.handIdx == g.hands.size() - 1 && g.hasEnd)
			s.pendingFinal = true;
		showHandSettlement(s);
	}

	/** 用日志数据合成和牌结算（复用真实结算界面：报番/语音/段位/倒计时全部一致） */
	private static void showHandSettlement(Session s) {
		Game g = curGame();
		if (g == null || s.frames == null || s.frames.isEmpty())
			return;
		Hand h = g.hands.get(s.handIdx);
		if (h.winType.isEmpty() || h.winSeat < 0 || h.winSeat >= 4)
			return;
		Snap snap = s.frames.get(s.frames.size() - 1);
		boolean dealer = h.winSeat == Math.floorMod(s.handIdx, g.playerCount);
		long gain = "ron".equals(h.winType) ? h.pay : tsumoGain(h, dealer, g.aotenjou);
		MahjongSettlementPayload.last = new MahjongSettlementPayload.Settlement(
				MahjongSettlementPayload.MODE_HAND_WIN, s.originPacked,
				nameOf(g, h.winSeat), h.winType, "", // yakuInfo 留空（役种走 yakuList 播报）
				mcr.riichi_arise.game.MahjongTileNotation.format(snap.hands[h.winSeat]),
				meldGroups(snap.melds[h.winSeat]),
				-1, // 和牌张无法从日志还原，不高亮
				"", csvOf(h.dora), h.yaku.replace("+", ";"), h.han, h.fu, gain, dealer,
				namesOf(g), snap.points.clone(), g.playerCount, g.aotenjou);
		MahjongSettlementScreen.replayMode = true; // 回放不回传 settle_confirm
		MahjongSettlementScreen.openWhenVoiceDone();
	}

	/** 终局结算（E 行点数排名，与真实对局的终局界面一致） */
	private static void showFinalSettlement(Session s) {
		Game g = curGame();
		if (g == null || !g.hasEnd)
			return;
		MahjongSettlementPayload.last = new MahjongSettlementPayload.Settlement(
				MahjongSettlementPayload.MODE_FINAL, s.originPacked,
				"", "", "", "", "", -1, "", "", "", 0, 0, 0, false,
				namesOf(g), g.endPoints.clone(), g.playerCount, g.aotenjou);
		MahjongSettlementScreen.replayMode = true;
		MahjongSettlementScreen.openWhenVoiceDone();
	}

	private static String[] namesOf(Game g) {
		String[] ns = new String[4];
		for (int i = 0; i < 4; i++)
			ns[i] = g.names[i] == null ? "" : g.names[i];
		return ns;
	}

	/** 副露记法串（空格分隔的组）→ 结算界面 meldsGroups 格式（组间 ';'，组内 ','） */
	private static String meldGroups(String melds) {
		if (melds == null || melds.isEmpty())
			return "";
		StringBuilder sb = new StringBuilder();
		for (String grp : melds.split(" ")) {
			List<Integer> codes = tryParse(grp.replace("!", ""));
			if (codes.isEmpty())
				continue;
			if (sb.length() > 0)
				sb.append(';');
			for (int i = 0; i < codes.size(); i++)
				sb.append(i > 0 ? "," : "").append(codes.get(i));
		}
		return sb.toString();
	}

	/** 牌记法串 → 结算界面 csv 格式（',' 分隔） */
	private static String csvOf(String notation) {
		List<Integer> codes = tryParse(notation == null ? "" : notation);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < codes.size(); i++)
			sb.append(i > 0 ? "," : "").append(codes.get(i));
		return sb.toString();
	}

	/**
	 * 自摸总收（日志 H|t 行不含支付点数，按翻符标准点法推算；不含本场棒——日志无本场数）：
	 * 基准点 = 符×2^(翻+2) 封顶满贯 2000（役满符=0 → 8000），庄家自摸 ×6，闲家自摸 ×4。
	 * 青天井：不封顶，各家支付以 100 点无条件进位（庄家自摸 3×⌈2×基本点⌉；闲家自摸 ⌈2×基本点⌉+2×⌈基本点⌉）。
	 */
	private static long tsumoGain(Hand h, boolean dealer, boolean aotenjou) {
		if (aotenjou) {
			int sh = Math.max(0, h.han + 2);
			long base = sh >= 62 ? Long.MAX_VALUE / 16 : ((long) Math.max(0, h.fu) << sh);
			long twice = ceil100Up(satMul(base, 2));
			return dealer ? satMul(twice, 3) : satAdd(twice, satMul(ceil100Up(base), 2));
		}
		long base;
		if (h.fu == 0 && h.han > 0)
			base = 8000; // 役满
		else if (h.han >= 13)
			base = 8000;
		else if (h.han >= 11)
			base = 6000;
		else if (h.han >= 8)
			base = 4000;
		else if (h.han >= 6)
			base = 3000;
		else {
			base = (long) h.fu * (1L << Math.min(Math.max(0, h.han) + 2, 9));
			base = Math.min((base + 99) / 100 * 100, 2000);
		}
		return dealer ? base * 6 : base * 4;
	}

	private static long satMul(long a, long b) {
		long hi = Math.multiplyHigh(a, b), lo = a * b;
		return hi == 0 && lo >= 0 ? lo : Long.MAX_VALUE;
	}

	private static long satAdd(long a, long b) {
		long r = a + b;
		return r < a ? Long.MAX_VALUE : r;
	}

	private static long ceil100Up(long v) {
		return v > Long.MAX_VALUE - 99 ? Long.MAX_VALUE : (v + 99) / 100 * 100;
	}

	// ==================================================================
	// 渲染：左侧半透明叠加层（HUD）
	// ==================================================================

	@SubscribeEvent
	public static void onRegisterGuiLayers(RegisterGuiLayersEvent event) {
		event.registerAboveAll(Identifier.fromNamespaceAndPath(RichiiAriseMod.MODID, "paipu_replay"),
				gfx -> render(gfx));
	}

	private static void render(GuiGraphicsExtractor gfx) {
		Session s = session;
		if (s == null)
			return;
		var font = Minecraft.getInstance().font;
		int left = 6, top = 6;
		int screenH = gfx.guiHeight();

		if (s.errorMsg != null) {
			gfx.fill(left, top, left + 140, top + 24, 0x990E141C);
			gfx.text(font, Component.translatable(s.errorMsg).getString(), left + 6, top + 8, 0xFFFFCC66, false);
			return;
		}
		Game g = curGame();
		if (g == null || s.frames == null)
			return;
		Snap snap = s.frames.get(s.cursor);
		Hand h = g.hands.get(s.handIdx);

		// 面板底：先量高度（四家块 + 头尾），再画（超出屏幕截断）
		List<List<String>> seatBlocks = new ArrayList<>();
		for (int seat = 0; seat < g.playerCount; seat++)
			seatBlocks.add(seatLines(snap, seat));
		int bh = 30; // 标题+指示牌+动作标题
		for (List<String> b : seatBlocks)
			bh += 14 + b.size() * 11 + 6;
		bh += 38; // 动作说明 + 两行播放提示
		int bottom = Math.min(screenH - 8, top + bh);
		gfx.fill(left, top, left + PANEL_W, bottom, 0x990E141C);
		gfx.fill(left, top, left + PANEL_W, top + 1, 0xFF5588FF);
		gfx.fill(left, bottom - 1, left + PANEL_W, bottom, 0xFF5588FF);

		// 标题行：局目 / 巡目 / 步数（风/局与服务端一致：round=handIdx%参战人数+1，wind=handIdx/参战人数）
		String[] winds = { "東", "南", "西", "北" };
		String wind = winds[Math.floorMod(s.handIdx / g.playerCount, 4)];
		int roundNo = Math.floorMod(s.handIdx, g.playerCount) + 1;
		String title = wind + roundNo + "局　巡 " + (snap.discards / g.playerCount + 1) + "　" + (s.cursor) + "/" + h.events.size()
				+ (s.playing ? " ▶" : " ‖");
		gfx.text(font, title, left + 6, top + 6, 0xFFFFFFA0, false);
		// 宝牌指示牌
		List<Integer> doraStack = tryParse(h.dora);
		StringBuilder ind = new StringBuilder("指示 ");
		for (int i = 0; i < snap.indicators && 2 * i + 1 < doraStack.size(); i++)
			ind.append(mcr.riichi_arise.game.MahjongTileNotation
					.format(List.of(doraStack.get(2 * i + 1)))).append(' ');
		gfx.text(font, ind.toString(), left + 6, top + 17, 0xFF88CCFF, false);

		int y = top + 30;
		for (int seat = 0; seat < g.playerCount && y < bottom - 24; seat++) {
			List<String> lines = seatBlocks.get(seat);
			boolean riichi = snap.riichi[seat];
			gfx.text(font, (riichi ? "[立直] " : "") + nameOf(g, seat), left + 6, y,
					seat == Math.floorMod(s.handIdx, g.playerCount) ? 0xFFFFCC66 : 0xFFFFFFFF, false);
			y += 12;
			for (String l : lines) {
				gfx.text(font, l, left + 6, y, 0xFFE0E0E0, false);
				y += 11;
			}
			y += 5;
		}
		// 当前动作 / 结果
		if (y < bottom - 34) {
			if (s.cursor == h.events.size() && !h.result.isEmpty()) {
				for (String l : h.result.split("\n")) {
					gfx.text(font, l, left + 6, y, 0xFF7FFF7F, false);
					y += 11;
				}
				if (!h.drawResult.isEmpty()) {
					gfx.text(font, "【流局】" + h.drawResult, left + 6, y, 0xFFFFCC66, false);
					y += 11;
				}
				if (s.handIdx == g.hands.size() - 1 && !g.end.isEmpty())
					gfx.text(font, g.end, left + 6, y, 0xFF88CCFF, false);
			} else {
				gfx.text(font, eventText(s), left + 6, y, 0xFF7FFF7F, false);
			}
		}
		gfx.text(font, "↑↓ 巡目　←→ 局目", left + 6, bottom - 23, 0xFF909090, false);
		gfx.text(font, "PgUp/Dn 对局　Pause 播放　End 退出", left + 6, bottom - 12, 0xFF909090, false);
	}

	/** 单座位展示行：点数 + 副露（拔北数单列显示；手牌/牌河由风盘实体渲染，不再显示文本） */
	private static List<String> seatLines(Snap s, int seat) {
		List<String> out = new ArrayList<>();
		out.add(s.points[seat] + " 点");
		String melds = s.melds[seat].replace("!", ""); // 加杠标记只给渲染层用，文本流不显示
		if (s.kita[seat] > 0) // 拔北（三麻）：文本流显示"拔北×n"，桌面实体由独立 kita 字段渲染（不算副露）
			melds = (melds.isEmpty() ? "" : melds + " ") + "拔北×" + s.kita[seat];
		if (!melds.isEmpty())
			out.add(melds);
		return out;
	}
}
