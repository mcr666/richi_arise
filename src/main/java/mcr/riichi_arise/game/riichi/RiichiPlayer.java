package mcr.riichi_arise.game.riichi;

import java.util.ArrayList;
import java.util.List;

import mcr.riichi_arise.game.MahjongTileNotation;

/**
 * 立直麻雀玩家（纯数据）：手牌/副露/立直/点数。座位 0..3 = 東南西北（東家 = 庄家）。
 * 手牌列表约定：前 13 张（或更少，副露后）保持理牌序，刚摸的牌追加在末尾（渲染为摸牌位）。
 */
public class RiichiPlayer {
	/** 座位（0..3；轮庄座位轮转时可变） */
	public int seat;
	/** 玩家 UUID，AI 为虚拟 id（RiichiBot.aiUuid） */
	public final String uuid;
	/** 显示名（玩家名 / AI 名；踢出换 AI 时更新） */
	public String name;
	/** 是否 AI（踢出后可由 AI 接管，故可变） */
	public boolean ai;
	/** 手牌（末尾为刚摸的牌，若有） */
	public final List<Integer> hand = new ArrayList<>();
	/** 副露（吃碰杠） */
	public final List<Fuuro> melds = new ArrayList<>();
	/** 牌河（打出顺序） */
	public final List<Integer> river = new ArrayList<>();
	/**
	 * 全部舍牌历史（含被吃/碰/明杠鸣走的牌）：牌河中被鸣走的牌会移出 {@link #river}，
	 * 但振听判定必须仍然算作自己打出过，故单独记录，仅用于振听。
	 */
	public final List<Integer> discards = new ArrayList<>();
	/** 立直状态 */
	public boolean riichi;
	/** 立直振听：立直后放过可荣和的牌（永久振听，自摸不受限） */
	public boolean riichiFuriten;
	/** 同巡/后巡振听：放过可荣和的牌（自己的下次打牌时解除，自摸不受限） */
	public boolean tempFuriten;
	/** 双立直（本局首次打牌即立直且无人鸣牌） */
	public boolean doubleRiichi;
	/** 本局已打牌次数（首次摸牌/首打判定用） */
	public int discardCount;
	/** 本局是否已摸过第一次牌（九种九牌判定用） */
	public boolean firstDrawDone;
	/** 本局拔北数（三麻）：每张 +1 翻，和牌时由对局层附加（不计入 melds，不破坏门清）；每局清零 */
	public int kitaCount;
	/** 本局点数（青天井无上限：使用 64 位） */
	public long points;

	public RiichiPlayer(int seat, String uuid, String name, boolean ai, long startPoints) {
		this.seat = seat;
		this.uuid = uuid;
		this.name = name;
		this.ai = ai;
		this.points = startPoints;
	}

	/** 门清（无副露，暗杠不破门清但此处简化为无任何副露即门清） */
	public boolean isMenzen() {
		for (Fuuro f : melds)
			if (f.type != Fuuro.Type.ANKAN)
				return false;
		return true;
	}

	/** 理牌：1-9m → 1-9p → 1-9s → 1-7z，红五（code=0）按 5 排序 */
	public void sortHand() {
		// 归一化排序键：红5万(0)→5、红5饼(10)→15、红5索(20)→25，否则红5饼/索会排到花色开头；
		// 透明牌先去掉标志位再比较（同等牌面的透明/不透明牌相邻）
		hand.sort(java.util.Comparator.comparingInt(c -> {
			// 万能牌（青金石之间）固定排在手牌最左侧：不参与普通牌面排序
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				return Integer.MIN_VALUE;
			int b = mcr.riichi_arise.game.TileFlag.base(c);
			return b == 0 ? 5 : b == 10 ? 15 : b == 20 ? 25 : b;
		}));
	}

	/**
	 * 理牌但把末位刚摸的牌留在末尾（拔北后：移出北风 + 追加岭上牌会让手牌乱序，需要理牌；
	 * 但"末位 = 刚摸的牌"是渲染摸牌位、立直摸切、摸切判定的前提，整手排序会把刚摸的牌并进牌列，
	 * 导致自动摸切切掉别的牌。这里只排序前 n-1 张，末位原样保留）。
	 */
	public void sortHandKeepingDrawn() {
		if (hand.size() <= 1)
			return;
		int drawn = hand.remove(hand.size() - 1);
		sortHand();
		hand.add(drawn);
	}

	/** 手牌记法（渲染用）：理牌序 + 摸牌在末尾 */
	public String handNotation() {
		return MahjongTileNotation.format(hand);
	}

	/** 副露记法（渲染用）：组间 ";"，每组 = "声明家:牌码"，组内声明牌（横置）在末尾；
	 *  加杠组末尾追加 '!'，供渲染层把补的第 4 张与声明牌并排横放（不做成明杠样） */
	public String meldNotation() {
		StringBuilder sb = new StringBuilder();
		for (Fuuro f : melds) {
			if (sb.length() > 0)
				sb.append(';');
			sb.append(f.fromSeat).append(':');
			List<Integer> codes = new ArrayList<>(f.tiles.length);
			for (int t : f.displayOrder())
				codes.add(t);
			sb.append(MahjongTileNotation.format(codes));
			if (f.type == Fuuro.Type.KAKAN)
				sb.append('!');
		}
		return sb.toString();
	}

	/** 牌河记法（渲染用） */
	public String riverNotation() {
		return MahjongTileNotation.format(river);
	}
}
