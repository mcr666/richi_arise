package mcr.riichi_arise.game.riichi;

import java.util.ArrayList;
import java.util.List;

import org.mahjong4j.GeneralSituation;
import org.mahjong4j.Mahjong4jYakuConfig;
import org.mahjong4j.PersonalSituation;
import org.mahjong4j.Player;
import org.mahjong4j.Score;
import org.mahjong4j.hands.Hands;
import org.mahjong4j.hands.Kantsu;
import org.mahjong4j.hands.Kotsu;
import org.mahjong4j.hands.Mentsu;
import org.mahjong4j.hands.MentsuComp;
import org.mahjong4j.hands.Shuntsu;
import org.mahjong4j.tile.Tile;
import org.mahjong4j.tile.TileType;
import org.mahjong4j.yaku.normals.NormalYaku;
import org.mahjong4j.yaku.normals.NormalYakuResolver;
import org.mahjong4j.yaku.yakuman.Yakuman;

/**
 * 牌面代码 ↔ Mahjong4j 桥接（纯逻辑）。
 * 内部代码：0m..9m=0..9、0p..9p=10..19、0s..9s=20..29（0=红五，判定按普通 5）、1z..7z=30..36。
 * Mahjong4j Tile 枚举序：M1..M9=0..8、P1..P9=9..17、S1..S9=18..26、TON/NAN/SHA/PEI/HAK/HAT/CHN=27..33。
 * 判定模式照抄源项目：Hands(int[34], lastTile, mentsuList) → Player.calculate() → 役/翻/符/点。
 */
public final class Mahjong4jBridge {
	private Mahjong4jBridge() {
	}

	/** 北风牌面码（4z）：三麻拔北专用（与 RiichiGame.TILE_PEI / TableLayout.TILE_PEI 一致） */
	private static final int TILE_PEI = 33;

	/** 万能牌（青金石之间）可替代的牌种（内部代码）：1-9m / 1-9p / 1-9s / 1z-7z，排除赤宝牌 0/10/20 */
	private static final int[] WILD_SUBSTITUTES = buildWildSubstitutes();

	private static int[] buildWildSubstitutes() {
		List<Integer> list = new ArrayList<>();
		for (int suit = 0; suit < 3; suit++)
			for (int d = 1; d <= 9; d++)
				list.add(suit * 10 + d);
		for (int z = 1; z <= 7; z++)
			list.add(30 + z - 1); // 1z..7z = 30..36
		int[] arr = new int[list.size()];
		for (int i = 0; i < arr.length; i++)
			arr[i] = list.get(i);
		return arr;
	}

	/** 手牌中万能牌张数 */
	private static int countWild(List<Integer> codes) {
		int n = 0;
		for (int c : codes)
			if (mcr.riichi_arise.game.TileFlag.isWild(c))
				n++;
		return n;
	}

	/** 把全部万能牌替换为 sub（普通牌码）；无万能牌时原样返回 */
	private static List<Integer> replaceAllWilds(List<Integer> codes, int sub) {
		List<Integer> out = new ArrayList<>(codes.size());
		for (int c : codes)
			out.add(mcr.riichi_arise.game.TileFlag.isWild(c) ? sub : c);
		return out;
	}

	/** 内部代码 → Mahjong4j Tile */
	public static Tile toTile(int code) {
		code = mcr.riichi_arise.game.TileFlag.base(code); // 透明牌标志位不参与判定
		if (code < 30) {
			int suit = code / 10;
			int digit = code % 10;
			if (digit == 0)
				digit = 5; // 红五按普通 5 判定
			return Tile.values()[suit * 9 + (digit - 1)];
		}
		return Tile.values()[27 + (code - 30)];
	}

	/** 34 长度计数数组（下标 = Tile 序） */
	private static int[] toComp(List<Integer> codes) {
		int[] comp = new int[34];
		for (int c : codes)
			comp[toTile(c).ordinal()]++;
		return comp;
	}

	/** 副露 → 已知面子列表（暗杠按闭处理，不破坏门清判定） */
	private static List<Mentsu> toMentsuList(List<Fuuro> melds) {
		List<Mentsu> list = new ArrayList<>();
		for (Fuuro f : melds) {
			boolean open = f.type != Fuuro.Type.ANKAN;
			switch (f.type) {
				case CHII -> {
					// 三张直接给 4 参构造（内部自行校验顺子），避免中张识别与受检异常
					Tile a = toTile(f.tiles[0]);
					Tile b = toTile(f.tiles[1]);
					Tile c = toTile(f.tiles[2]);
					list.add(new Shuntsu(open, a, b, c));
				}
				case PON -> list.add(new Kotsu(open, toTile(f.calledTile)));
				default -> list.add(new Kantsu(open, toTile(f.calledTile)));
			}
		}
		return list;
	}

	/** 和牌形判定（不含役）：handCodes 必须含和牌张，共 14 张（副露后为 14-3×副露数）。
	 *  注意：Mahjong4j 的 Hands 要求 comp 数组包含和牌张在内的全部牌（13+last 形式恒判不能和）。
	 *  <p>含万能牌（青金石之间）时枚举替代牌种（排除赤宝牌），任一可成和牌形即成立。</p> */
	public static boolean isWinnableShape(List<Integer> handCodes, List<Fuuro> melds) {
		if (countWild(handCodes) == 0)
			return isWinnableShapeRaw(handCodes, melds);
		for (int sub : WILD_SUBSTITUTES)
			if (isWinnableShapeRaw(replaceAllWilds(handCodes, sub), melds))
				return true;
		return false;
	}

	private static boolean isWinnableShapeRaw(List<Integer> handCodes, List<Fuuro> melds) {
		try {
			int last = handCodes.get(handCodes.size() - 1);
			int[] comp = toComp(handCodes);
			Hands hands = new Hands(comp, toTile(last), toMentsuList(melds));
			return hands.getCanWin();
		} catch (Exception e) {
			return false;
		}
	}

	/** 听牌判定：对 34 种牌逐一试补，任一能成和牌形即听牌（立直宣言用） */
	public static boolean isTenpai(List<Integer> hand13, List<Fuuro> melds) {
		for (int code = 0; code < 37; code++) {
			if (code == 0 || code == 10 || code == 20)
				continue; // 红五与普通五同码判定，跳过重复
			List<Integer> test = new ArrayList<>(hand13);
			test.add(code);
			if (isWinnableShape(test, melds))
				return true;
		}
		return false;
	}

	/**
	 * 结算点数（ron / 庄家自摸各付 / 闲家自摸庄付 / 闲家自摸闲付）——替代 mahjong4j Score 枚举（其役满表缺 n≥2 值）。
	 * <p>青天井规则下点数没有上限（可轻松超过 32 位），统一使用 long 存储。</p>
	 */
	public record ScoreVal(long ron, long parentTsumo, long parent, long child) {
		public static final ScoreVal ZERO = new ScoreVal(0, 0, 0, 0);

		public long getRon() {
			return ron;
		}

		public long getParentTsumo() {
			return parentTsumo;
		}

		public long getParent() {
			return parent;
		}

		public long getChild() {
			return child;
		}

		public static ScoreVal of(org.mahjong4j.Score s) {
			return new ScoreVal(s.getRon(), s.getParentTsumo(), s.getParent(), s.getChild());
		}

		/**
		 * 役满结算：单役满 庄家荣和 48000 / 闲家荣和 32000；庄家自摸各家 16000；
		 * 闲家自摸庄家付 16000、闲家付 8000。n 个役满（倍数役满）按 n 倍计。
		 */
		public static ScoreVal yakuman(boolean isParent, int count) {
			long k = Math.max(1, count);
			return isParent ? new ScoreVal(48000L * k, 16000L * k, 16000L * k, 16000L * k)
					: new ScoreVal(32000L * k, 16000L * k, 16000L * k, 8000L * k);
		}

		/**
		 * 青天井结算：基本点 = 符 × 2^(翻+2)，无满贯/役满上限；支付点数以 100 点为单位无条件进位。
		 * 庄家荣和 ×6、闲家荣和 ×4；庄家自摸各家 ×2；闲家自摸庄家 ×2、其余闲家 ×1。
		 */
		public static ScoreVal aotenjou(boolean isParent, int fu, int han) {
			long basic = aotenjouBasic(fu, han);
			long once = ceil100Up(basic);
			long twice = ceil100Up(satMul(basic, 2));
			long quad = ceil100Up(satMul(basic, 4));
			long six = ceil100Up(satMul(basic, 6));
			return isParent ? new ScoreVal(six, twice, twice, twice)
					: new ScoreVal(quad, twice, twice, once);
		}
	}

	/** 基本点饱和上限：保证 ×6 与进位到 100 时不会溢出 long */
	private static final long MAX_BASIC = Long.MAX_VALUE / 16;

	/** 青天井基本点 = 符 × 2^(翻+2)（过大时饱和到 MAX_BASIC，避免长整溢出） */
	private static long aotenjouBasic(int fu, int han) {
		long base = Math.max(1, fu);
		int shift = Math.max(0, han) + 2;
		if (shift >= 62 || base > (MAX_BASIC >> shift))
			return MAX_BASIC;
		return base << shift;
	}

	/** 饱和乘法（青天井支付倍率 ×2/×4/×6） */
	private static long satMul(long v, long mul) {
		if (v > MAX_BASIC)
			return MAX_BASIC * mul;
		return v * mul;
	}

	/** 无条件进位到 100 点（青天井支付点数单位） */
	private static long ceil100Up(long v) {
		if (v <= 0)
			return 0;
		if (v > Long.MAX_VALUE - 100)
			return (Long.MAX_VALUE / 100) * 100;
		return ((v + 99) / 100) * 100;
	}

	/** 和牌结算结果（点数以庄家/闲家语义给出；doraHits/uraHits/redHits = 命中宝牌的牌面码，供播报聚合）。
	 *  <p>役满分两类，以 fu 区分：</p>
	 *  <ul><li>真役满（役满役种 / 天地和）：fu = 0，han 编码倍数</li>
	 *  <li>累计役满（普通役+宝牌累计到 13 翻以上）：fu 为真实符数，han 为真实累计翻数</li></ul>
	 *  宝牌条目只在真役满时省略；累计役满照常列/报（靠 {@link #trueYakuman()} 判定） */
	public record WinResult(boolean win, boolean yakuman, int han, int fu,
			List<String> yakuNames, ScoreVal score, List<Integer> doraHits, List<Integer> uraHits,
			List<Integer> redHits, List<Integer> shadowHits, boolean aotenjou) {
		public WinResult(boolean win, boolean yakuman, int han, int fu, List<String> yakuNames, ScoreVal score) {
			this(win, yakuman, han, fu, yakuNames, score, List.of(), List.of(), List.of(), List.of(), false);
		}

		public WinResult(boolean win, boolean yakuman, int han, int fu, List<String> yakuNames, ScoreVal score,
				List<Integer> doraHits, List<Integer> uraHits, List<Integer> redHits) {
			this(win, yakuman, han, fu, yakuNames, score, doraHits, uraHits, redHits, List.of(), false);
		}

		public WinResult(boolean win, boolean yakuman, int han, int fu, List<String> yakuNames, ScoreVal score,
				List<Integer> doraHits, List<Integer> uraHits, List<Integer> redHits, List<Integer> shadowHits) {
			this(win, yakuman, han, fu, yakuNames, score, doraHits, uraHits, redHits, shadowHits, false);
		}

		/** 真役满（役满役种 / 天地和）：宝牌、拔北、里宝牌不列不计、不播报（青天井不适用，役满按 13 翻复合） */
		public boolean trueYakuman() {
			return yakuman && !aotenjou && fu == 0;
		}

		/** 累计役满（宝牌/翻数堆到 13 翻以上）：宝牌、拔北、里宝牌照常列/播（青天井不设 13 翻上限） */
		public boolean cumulativeYakuman() {
			return yakuman && !aotenjou && fu != 0;
		}
	}

	/**
	 * 役种 + 翻符 + 点数结算。
	 *
	 * @param handWithWinTile 手牌（最后一张为和牌张；自摸时即摸牌，荣和时为荣和牌）
	 * @param winnerSeat      和牌者座位（0=庄家）
	 * @param tsumo           是否自摸
	 * @param doraIndicators  已揭开宝牌指示牌
	 */
	/** 场况附加标记（双立直/抢杠/岭上/海底/河底/里宝牌）。
	 *  宝牌双刃（dualBlade）：宝牌每张 +2 翻（界面/语音条目按翻倍后的番数计）；
	 *  shadowIndicators/uraShadowIndicators 为表/里指示牌原牌，命中手牌+副露时每张 -1 翻（影牌，
	 *  里指示牌仅在立直和牌时计入）。影牌按指示牌张数与手牌张数双向累计，红五指示牌与普通五同面、
	 *  三麻拔北的北仍按牌面参与（见 {@link #shadowKey(int)}）。 */
	public record Flags(boolean doubleRiichi, boolean chankan, boolean rinshan,
			boolean haitei, boolean houtei, List<Integer> uraDoras,
			boolean dualBlade, List<Integer> shadowIndicators, List<Integer> uraShadowIndicators) {
		public static final Flags NONE = new Flags(false, false, false, false, false, List.of(),
				false, List.of(), List.of());

		/** 兼容构造：非宝牌双刃对局（无影牌） */
		public Flags(boolean doubleRiichi, boolean chankan, boolean rinshan,
				boolean haitei, boolean houtei, List<Integer> uraDoras) {
			this(doubleRiichi, chankan, rinshan, haitei, houtei, uraDoras, false, List.of(), List.of());
		}
	}

	/**
	 * 役种 + 翻符 + 点数结算（多局版：自风随庄家轮转，场风随局数）。
	 *
	 * @param dealerSeat 当前局庄家座位（自风=座位相对庄家的偏移）
	 * @param roundWind  局风（0=東 1=南）
	 * @param doraIndicators 已揭开宝牌（注意：应传"实际宝牌"，即指示牌下一张）
	 */
	public static WinResult score(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int playerCount) {
		return score(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi, ippatsu,
				flags, doraIndicators, 0, playerCount);
	}

	/**
	 * 役种 + 翻符 + 点数结算（三麻拔北版）。
	 *
	 * @param kitaHan 和牌者拔北数（三麻）：每张 +1 翻，在宝牌之后追加（役名 KITA/拔北），
	 *                计入 13 翻累计役满的翻数；不影响"有役才能和"的判定（无役时拔北不单独成和）
	 * @param playerCount 参战人数（4=四麻 / 3=三麻）：自风按三角轮转，三麻不出现"北家"
	 */
	public static WinResult score(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int kitaHan, int playerCount) {
		if (countWild(handWithWinTile) == 0)
			return scoreRaw(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi,
					ippatsu, flags, doraIndicators, kitaHan, playerCount, false, null);
		return scoreWild(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi, ippatsu,
				flags, doraIndicators, kitaHan, playerCount, false, null);
	}

	/**
	 * 青天井结算（无满贯/役满上限）：基本点 = 符 × 2^(翻+2)，无上限；支付点数无条件进位到 100 点。
	 * <p>役满视为 13 翻（双倍役满 26 翻…），可与普通役·宝牌·拔北复合；按规则表剔除不复合的役
	 * （四暗刻不计三暗刻/对对和、国士不计混老头、字一色不计混全/混老头、清老头不计纯全/混老头、
	 * 四杠子不计三杠子、大四喜不计对对和、天地和不计门清自摸和）。国士符固定 30，七对子 25。</p>
	 */
	public static WinResult scoreAotenjou(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int kitaHan, int playerCount) {
		return scoreAotenjou(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi, ippatsu,
				flags, doraIndicators, kitaHan, playerCount, null);
	}

	/** 青天井结算（天地和等额外役满：extraYakuman = "TENHO"/"CHIHO"，按 1 个役满 = 13 翻叠加） */
	public static WinResult scoreAotenjou(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int kitaHan, int playerCount, String extraYakuman) {
		if (countWild(handWithWinTile) == 0)
			return scoreRaw(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi,
					ippatsu, flags, doraIndicators, kitaHan, playerCount, true, extraYakuman);
		return scoreWild(handWithWinTile, melds, winnerSeat, dealerSeat, roundWind, tsumo, riichi, ippatsu,
				flags, doraIndicators, kitaHan, playerCount, true, extraYakuman);
	}

	/**
	 * 万能牌（青金石之间）结算：把万能牌视为能带来最高打点的牌种（排除赤宝牌；选牌阶段不计里宝牌）。
	 * <p>枚举替代牌种 → 逐一 {@link #scoreRaw} → 取打点最高（平局按 番 &gt; 符）；选定后用真实场况
	 * （含里宝牌）重算。若选定替代牌种属表宝牌牌种，则额外 +1 番并追加伪役名 {@code WILD_DORA}
	 * （真役满不加，因其宝牌本就不计）。</p>
	 */
	private static WinResult scoreWild(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int kitaHan, int playerCount, boolean aotenjou,
			String extraYakuman) {
		// 选牌阶段只清空里宝牌：宝牌双刃的表宝牌翻倍/影牌必须保留，否则选出来的替代牌种
		// 是按"没有双刃"的打点算的（影牌多的牌种会被高估，宝牌牌种被低估）
		Flags noUra = new Flags(flags.doubleRiichi(), flags.chankan(), flags.rinshan(), flags.haitei(),
				flags.houtei(), List.of(), flags.dualBlade(), flags.shadowIndicators(), List.of());
		WinResult best = null;
		int bestSub = -1;
		for (int sub : WILD_SUBSTITUTES) {
			WinResult r = scoreRaw(replaceAllWilds(handWithWinTile, sub), melds, winnerSeat, dealerSeat,
					roundWind, tsumo, riichi, ippatsu, noUra, doraIndicators, kitaHan, playerCount, aotenjou,
					extraYakuman);
			if (!r.win())
				continue;
			if (best == null || betterThan(r, best)) {
				best = r;
				bestSub = sub;
			}
		}
		if (best == null)
			return new WinResult(false, false, 0, 0, List.of(), ScoreVal.ZERO);
		// 用真实场况（含里宝牌）重算选定替代方案
		WinResult real = scoreRaw(replaceAllWilds(handWithWinTile, bestSub), melds, winnerSeat, dealerSeat,
				roundWind, tsumo, riichi, ippatsu, flags, doraIndicators, kitaHan, playerCount, aotenjou,
				extraYakuman);
		// 万能牌计为表宝牌牌种 → 额外 +1 番，并计入「宝牌」命中列表（与正常宝牌合并播报）
		if (!real.trueYakuman() && doraIndicators.contains(bestSub))
			return addWildDoraHan(real, winnerSeat == dealerSeat, bestSub, aotenjou);
		return real;
	}

	/** 打点比较：先比荣和总点（通用打点基准），再比番、符 */
	private static boolean betterThan(WinResult a, WinResult b) {
		if (a.score().ron() != b.score().ron())
			return a.score().ron() > b.score().ron();
		if (a.han() != b.han())
			return a.han() > b.han();
		return a.fu() > b.fu();
	}

	/** 万能牌替代为表宝牌牌种时的额外 +1 番：重算点数，并把该牌种计入「宝牌」命中列表（与正常宝牌合并播报） */
	private static WinResult addWildDoraHan(WinResult r, boolean isParent, int doraCode, boolean aotenjou) {
		int han = r.han() + 1;
		List<Integer> doraHits = new ArrayList<>(r.doraHits());
		doraHits.add(doraCode);
		if (aotenjou) {
			ScoreVal s = ScoreVal.aotenjou(isParent, r.fu(), han);
			return new WinResult(true, r.yakuman(), han, r.fu(), r.yakuNames(), s, doraHits, r.uraHits(),
					r.redHits(), r.shadowHits(), true);
		}
		int k = han / 13;
		ScoreVal s = k > 0 ? ScoreVal.yakuman(isParent, k)
				: ScoreVal.of(Score.calculateScore(isParent, han, r.fu()));
		// 影牌条目必须原样带过来：混沌之间同开青金石+宝牌双刃时，走万能牌这条路会把
		// 已经算进番数的影牌从结算列表/报番里删掉（界面显示影牌×0，与番数对不上）
		return new WinResult(true, k > 0, han, r.fu(), r.yakuNames(), s, doraHits, r.uraHits(), r.redHits(),
				r.shadowHits());
	}

	/**
	 * 影牌（宝牌双刃）比对用的牌面：剥掉透明/万能标志，红五（0/10/20）按普通五计。
	 * 手牌侧的红五早已并入普通五（c = 5），指示牌侧若直接比原码，
	 * 「红五当指示牌」这一叠就永远命中不了，四张指示牌少算一张。
	 */
	private static int shadowKey(int code) {
		int c = mcr.riichi_arise.game.TileFlag.base(code);
		return c == 0 || c == 10 || c == 20 ? c / 10 * 10 + 5 : c;
	}

	private static WinResult scoreRaw(List<Integer> handWithWinTile, List<Fuuro> melds, int winnerSeat,
			int dealerSeat, int roundWind, boolean tsumo, boolean riichi, boolean ippatsu,
			Flags flags, List<Integer> doraIndicators, int kitaHan, int playerCount, boolean aotenjou,
			String extraYakuman) {
		try {
			int last = handWithWinTile.get(handWithWinTile.size() - 1);
			int[] comp = toComp(handWithWinTile); // 含和牌张（Mahjong4j 要求全量）
			List<Mentsu> mentsu = toMentsuList(melds);
			Hands hands = new Hands(comp, toTile(last), mentsu);
			if (!hands.getCanWin())
				return new WinResult(false, false, 0, 0, List.of(), ScoreVal.ZERO);

			// 场况：场风随局数（東/南），自风 = 座位相对庄家偏移，按参战人数轮转（三麻东→南→西）
			Tile bakaze = roundWind == 0 ? Tile.TON : Tile.NAN;
			Tile jikaze = Tile.values()[27 + Math.floorMod(winnerSeat - dealerSeat, Math.max(1, playerCount))];
			GeneralSituation general = new GeneralSituation(false, false, bakaze,
					toTiles(doraIndicators), List.of());
			boolean isParent = winnerSeat == dealerSeat;
			// 参数序照源项目：isTsumo, isIppatsu, isRiichi, isDoubleRiichi, isChankan, isRinshanKaihoh, jikaze
			PersonalSituation personal = new PersonalSituation(tsumo,
					ippatsu && riichi, riichi, flags.doubleRiichi(), flags.chankan(), flags.rinshan(), jikaze);
			Player player = new Player(hands, general, personal);
			player.calculate();
			// 宝牌翻数用原始手牌分解（重建手牌会把荣和刻移出 comp，导致漏计那 3 张的宝牌翻）
			int[] doraCompForHan = hands.getHandsComp();

			// 荣和双碰听：mahjong4j 把 4 组刻子全按暗刻算，直接给出四暗刻；但被荣和补成的那组只能算明刻。
			// 撤销四暗刻：把该刻当副露明刻重建手牌重算 → 只剩三暗刻 + 其余常规役。
			// 单骑听（和牌张补雀头）不重建，四暗刻（雀魂双倍即四暗刻单骑）仍成立。
			Tile winTile = toTile(last);
			if (!tsumo && comp[winTile.ordinal()] >= 3
					&& player.getYakumanList().contains(Yakuman.SUANKO)
					&& !hasAnkoExcludingWin(hands, winTile, 4)) {
				int[] comp2 = comp.clone();
				comp2[winTile.ordinal()] -= 3;
				List<Mentsu> mentsu2 = new ArrayList<>(mentsu);
				mentsu2.add(new Kotsu(true, winTile)); // 荣和补成的刻 = 明刻
				hands = new Hands(comp2, winTile, mentsu2);
				player = new Player(hands, general, personal);
				player.calculate();
			}

			List<Yakuman> yakumanList = player.getYakumanList();
			List<String> names = new ArrayList<>();
			boolean open = melds.stream().anyMatch(f -> f.type != Fuuro.Type.ANKAN);
			// 青天井：役满不提前返回，而是按 13 翻/个与普通役、宝牌复合（先整理役满名与倍数）
			List<String> yakumanNames = new ArrayList<>();
			int yakumanCount = 0;
			if (!yakumanList.isEmpty()) {
				int count = yakumanList.size();
				for (Yakuman y : yakumanList)
					yakumanNames.add(y.name());
				// 雀魂倍役满补判（mahjong4j 无对应 resolver）：大四喜/四暗刻单骑/纯正九莲宝灯/国士十三面 各 +1 倍
				if (yakumanList.contains(Yakuman.DAISUSHI))
					count++; // 雀魂：大四喜 = 倍役满
				if (yakumanList.contains(Yakuman.SUANKO) && hasAnkoExcludingWin(hands, winTile, 4)) {
					yakumanNames.remove(Yakuman.SUANKO.name()); // 单骑覆盖四暗刻，不重复显示/计倍
					yakumanNames.add("SUANKO_TANKI"); // 和牌张为雀头 → 单骑听，倍役满
					count++;
				}
				if (yakumanList.contains(Yakuman.KOKUSHIMUSO) && isKokushi13(comp, winTile)) {
					yakumanNames.remove(Yakuman.KOKUSHIMUSO.name());
					yakumanNames.add("KOKUSHIMUSO_13");
					count++;
				}
				if (yakumanList.contains(Yakuman.CHURENPOHTO) && isChurenPure9(comp, winTile)) {
					yakumanNames.remove(Yakuman.CHURENPOHTO.name());
					yakumanNames.add("CHURENPOHTO_PURE");
					count++;
				}
				// 大四喜覆盖小四喜（理论互斥，防御去重）
				if (yakumanList.contains(Yakuman.DAISUSHI) && yakumanList.contains(Yakuman.SHOSUSHI)) {
					yakumanNames.remove(Yakuman.SHOSUSHI.name());
					count--;
				}
				yakumanCount = count;
			}
			if (extraYakuman != null) { // 天和/地和：青天井按 1 个役满（13 翻）叠加并排在役满列表最前
				yakumanNames.add(0, extraYakuman);
				yakumanCount++;
			}
			if (!yakumanNames.isEmpty() && !aotenjou) {
				// 役满点数自行计算：mahjong4j 的 calculateYakumanScore 对 n≥2 返回 SCORE0（复合役满变零点）
				// han 编码役满倍数（fu=0 标记役满），供结算界面/播报显示"N倍役满"
				return new WinResult(true, true, yakumanCount, 0, yakumanNames,
						ScoreVal.yakuman(isParent, yakumanCount));
			}
			// 青天井：役满名排在最前，随后追加可复合的普通役
			if (aotenjou)
				names.addAll(yakumanNames);
			// 一般役：吃碰后役翻减半（kuisagari），宝牌在有役后另计（源项目同款）
			// 役满手牌时 mahjong4j 的 Player.calculate() 会提前返回（普通役列表为空）：
			// 按各面子分解自行重算普通役（取翻数最高的分解，与库内 findNormalYaku 同口径）
			boolean yakumanHand = !yakumanList.isEmpty();
			NormalPick pick = aotenjou && yakumanHand ? collectNormalYaku(hands, general, personal) : null;
			List<NormalYaku> normalYakuList = yakumanHand
					? (pick == null ? List.of() : pick.yaku())
					: player.getNormalYakuList();
			// 青天井役满手牌：普通役已由 collectNormalYaku 按「能成立役满的分解」重算完毕，
			// 下方针对 mahjong4j 普通手牌漏判/误判的补丁会遍历全部分解（如顺子分解）注入不属于役满分解的役，须跳过
			boolean aotenjouYakuman = aotenjou && yakumanHand;
			int han = 0;
			for (NormalYaku y : normalYakuList) {
				if (y == NormalYaku.DORA)
					continue; // 宝牌在下方手计（手牌+副露+红宝牌），跳过 mahjong4j 内置项避免重复计翻
				names.add(y.name());
				han += open ? y.getKuisagari() : y.getHan();
			}
			// 岭上开花补判：mahjong4j 的 RinshankaihohResolver 要求手牌含杠子（kantsuCount > 0）才判定，
			// 而拔北（三麻）不算副露、不构成杠子 → 拔北后的岭上自摸在库内永远判不出。
			// flags.rinshan 为真（杠/拔北后岭上摸牌自摸）而役种列表缺失时手动补 1 翻；
			// 带杠子的普通岭上开花由库正常给出，已存在则不重复计
			if (flags.rinshan() && !names.contains(NormalYaku.RINSHANKAIHOH.name())) {
				names.add(NormalYaku.RINSHANKAIHOH.name());
				han += open ? NormalYaku.RINSHANKAIHOH.getKuisagari() : NormalYaku.RINSHANKAIHOH.getHan();
			}
			// 两立直替代立直（不叠加显示/计翻）：mahjong4j 的 DoubleReachResolver 要求
			// isDoubleReach && isReach 同时成立，ReachResolver 又会因 isReach 再发一次 REACH，
			// 导致双立直手牌列出「立直+两立直」。撤销多余的 REACH，并把 DOUBLE_REACH 补足为 2 翻
			// （库内 DOUBLE_REACH 仅记 1 翻，靠与 REACH 凑成 2 翻）。结算列表/报番/牌谱都基于
			// yakuNames 与总翻数，一并修正；一发、门清自摸等仍按 isReach 正常叠加。
			if (names.contains(NormalYaku.DOUBLE_REACH.name())) {
				if (names.remove(NormalYaku.REACH.name()))
					han -= open ? NormalYaku.REACH.getKuisagari() : NormalYaku.REACH.getHan();
				han += 2 - (open ? NormalYaku.DOUBLE_REACH.getKuisagari() : NormalYaku.DOUBLE_REACH.getHan());
			}
			// mahjong4j 的三色同顺/一气通贯判定在顺子列表中同数字/同花色顺子不相邻时漏判
			// （副露顺子固定追加在门清分解之后）——按全部面子分解自行补判
			if (!aotenjouYakuman) {
				for (org.mahjong4j.hands.MentsuComp mc : hands.getMentsuCompSet()) {
					List<Shuntsu> sh = mc.getShuntsuList();
					if (!names.contains(NormalYaku.SANSHOKUDOHJUN.name()) && detectSanshoku(sh)) {
						names.add(NormalYaku.SANSHOKUDOHJUN.name());
						han += open ? NormalYaku.SANSHOKUDOHJUN.getKuisagari() : NormalYaku.SANSHOKUDOHJUN.getHan();
					}
					if (!names.contains(NormalYaku.IKKITSUKAN.name()) && detectIttsu(sh)) {
						names.add(NormalYaku.IKKITSUKAN.name());
						han += open ? NormalYaku.IKKITSUKAN.getKuisagari() : NormalYaku.IKKITSUKAN.getHan();
					}
				}
			}
			// 一杯口/二杯口（均须门清）：
			// 1) mahjong4j 的 PeikoResolver 只比对顺子列表里前两个不同顺子，重复顺子排在第三个不同顺子之后
			//    会漏判（123m456m789p789p55s 这种常见形只剩自摸）；
			// 2) 它只看顺子本身是否副露，手里有明刻/明杠时仍会误判。
			// 门清时按全部面子分解重算（二杯口优先、与一杯口互斥），非门清一律撤销。
			if (!aotenjouYakuman) {
				boolean hasIpeiko = names.contains(NormalYaku.IPEIKO.name());
				boolean hasRyanpeiko = names.contains(NormalYaku.RYANPEIKO.name());
				if (open) {
					if (hasIpeiko) {
						names.remove(NormalYaku.IPEIKO.name());
						han -= NormalYaku.IPEIKO.getKuisagari();
					}
					if (hasRyanpeiko) {
						names.remove(NormalYaku.RYANPEIKO.name());
						han -= NormalYaku.RYANPEIKO.getKuisagari();
					}
				} else {
					int peiko = 0;
					for (org.mahjong4j.hands.MentsuComp mc : hands.getMentsuCompSet())
						peiko = Math.max(peiko, detectPeiko(mc.getShuntsuList()));
					// 以本手牌的全部分解重算为准：mahjong4j 给出的二杯口可能来自与顺子无关的重复计数，
					// 分解里只有一对相同顺子时一律按一杯口计（撤销二杯口时去掉原本已加的两杯口翻）
					if (hasRyanpeiko) {
						names.remove(NormalYaku.RYANPEIKO.name());
						han -= NormalYaku.RYANPEIKO.getHan();
						hasRyanpeiko = false;
					}
					if (peiko >= 2) {
						if (hasIpeiko) { // 升级为二杯口：撤掉已计的一杯口
							names.remove(NormalYaku.IPEIKO.name());
							han -= NormalYaku.IPEIKO.getHan();
							hasIpeiko = false;
						}
						names.add(NormalYaku.RYANPEIKO.name());
						han += NormalYaku.RYANPEIKO.getHan();
					} else if (peiko == 1 && !hasIpeiko) {
						names.add(NormalYaku.IPEIKO.name());
						han += NormalYaku.IPEIKO.getHan();
					}
				}
			}
			// 混全/纯全带幺九：mahjong4j 只看面子不看雀头，且两者会同时给出——按面子分解重算。
			// 规则：所有面子 + 雀头都含 1/9（纯全）或 1/9+字牌（混全）；至少有一个顺子（全刻子属混老头/清老头）。
			if (!aotenjouYakuman) {
				boolean hasChanta = names.contains(NormalYaku.CHANTA.name());
				boolean hasJunchan = names.contains(NormalYaku.JUNCHAN.name());
				if (hasChanta || hasJunchan) {
					int idx = Integer.MAX_VALUE;
					if (hasChanta)
						idx = Math.min(idx, names.indexOf(NormalYaku.CHANTA.name()));
					if (hasJunchan)
						idx = Math.min(idx, names.indexOf(NormalYaku.JUNCHAN.name()));
					if (hasChanta) {
						names.remove(NormalYaku.CHANTA.name());
						han -= open ? NormalYaku.CHANTA.getKuisagari() : NormalYaku.CHANTA.getHan();
					}
					if (hasJunchan) {
						names.remove(NormalYaku.JUNCHAN.name());
						han -= open ? NormalYaku.JUNCHAN.getKuisagari() : NormalYaku.JUNCHAN.getHan();
					}
					int chanta = 0;
					for (org.mahjong4j.hands.MentsuComp mc : hands.getMentsuCompSet())
						chanta = Math.max(chanta, detectChanta(mc));
					if (chanta > 0) {
						boolean junchan = chanta == 2;
						names.add(idx >= names.size() ? names.size() : idx,
								junchan ? NormalYaku.JUNCHAN.name() : NormalYaku.CHANTA.name());
						han += junchan
								? (open ? NormalYaku.JUNCHAN.getKuisagari() : NormalYaku.JUNCHAN.getHan())
								: (open ? NormalYaku.CHANTA.getKuisagari() : NormalYaku.CHANTA.getHan());
					}
				}
			}
			// 三暗刻规则：荣和时由和牌张凑成的刻不算暗刻——若无不含和牌张的 3 暗刻分解则撤销该役
			if (!aotenjouYakuman && !tsumo && names.contains(NormalYaku.SANANKO.name())
					&& !hasAnkoExcludingWin(hands, toTile(last), 3)) {
				names.remove(NormalYaku.SANANKO.name());
				han -= open ? NormalYaku.SANANKO.getKuisagari() : NormalYaku.SANANKO.getHan();
			}
			// 平和规则：听坎张/边张/单骑不算平和（mahjong4j 不校验听形）——存在两面听分解才成立
			boolean pinfuRevoked = false;
			if (!aotenjouYakuman && names.contains(NormalYaku.PINFU.name())
					&& !hasRyanmenDecomposition(handWithWinTile)) {
				names.remove(NormalYaku.PINFU.name());
				han -= open ? NormalYaku.PINFU.getKuisagari() : NormalYaku.PINFU.getHan();
				pinfuRevoked = true;
			}
			if (aotenjou && !yakumanNames.isEmpty()) {
				// 青天井：剔除与役满不复合的普通役后，每个役满按 13 翻叠加（双倍役满 26 翻…）
				han -= stripAotenjouExcluded(names, open, yakumanNames);
				han += 13 * yakumanCount;
			}
			if (han <= 0)
				return new WinResult(false, false, 0, 0, names, ScoreVal.ZERO);
			// 宝牌（含红宝牌简化：红五不算宝）；宝牌双刃：宝牌每张 +2 翻
			int[] fullComp = doraCompForHan;
			int doraHan = 0;
			for (Tile doraTile : general.getDora())
				doraHan += fullComp[doraTile.ordinal()];
			han += flags.dualBlade() ? doraHan * 2 : doraHan;
			// 符数取整：Mahjong4j 的 getFu() 可能返回未取整值（如 22/24），非法符会导致计分异常被吞
			int fu;
			if (aotenjou && yakumanHand) {
				// 青天井：役满手牌也照常计算符数（Player 提前返回导致 getFu()=0，按面子分解重算）
				fu = calcYakumanAotenjouFu(hands, pick, tsumo, open, general, personal);
			} else {
				int rawFu = Math.max(player.getFu(), 20);
				if (pinfuRevoked)
					rawFu += tsumo ? 4 : 2; // 撤销平和后补回被抵消的自摸符(2)与听牌符(2：坎张/边张/单骑)
				fu = rawFu == 25 ? 25 : (rawFu + 9) / 10 * 10;
				// 副露底符 30：含明副露（非暗杠）的手牌不存在 20 符（喰い平和等按 30 计）
				if (melds.stream().anyMatch(f -> f.type != Fuuro.Type.ANKAN) && fu < 30)
					fu = 30;
			}
			// 宝牌命中明细（含红宝牌/里宝牌，供播报按牌面聚合）；红五优先归入红宝牌。
			// 表宝牌与里宝牌独立判定：同一张牌可能既是表宝牌又是里宝牌（两张指示牌指向同一种牌），
			// 必须两边都记，否则结算列表明明有"里宝牌×N"却报不出来。
			List<Integer> allCodes = new ArrayList<>(handWithWinTile);
			for (Fuuro f : melds)
				for (int t : f.tiles)
					allCodes.add(t);
			List<Integer> doraHits = new ArrayList<>(), uraHits = new ArrayList<>(), redHits = new ArrayList<>();
			List<Integer> shadowHits = new ArrayList<>();
			for (int raw : allCodes) {
				int c = mcr.riichi_arise.game.TileFlag.base(raw); // 透明牌标志不影响宝牌判定
				if (c == 0 || c == 10 || c == 20) {
					redHits.add(c);
					// 红五按普通五参与表/里宝牌判定：指示牌为 4（宝牌 = 5）时红五同样计 1 张宝牌，
					// 与番数计算（comp 把红五并入 5）保持一致
					c = c / 10 * 10 + 5;
				}
				// 多张指示牌指向同一种宝牌时按张数重复累计（如两张指示牌都是 4m → 每张 5m 计 2 张宝牌），
				// 与上方番数累计（general.getDora() 逐张累加）保持一致
				int doraMul = 0;
				for (int d : doraIndicators)
					if (mcr.riichi_arise.game.TileFlag.base(d) == c)
						doraMul++;
				// 宝牌双刃：条目数 = 翻倍后的番数（宝牌每张 +2 翻，界面/语音按番数报）
				for (int i = 0; i < doraMul * (flags.dualBlade() ? 2 : 1); i++)
					doraHits.add(c);
				if (riichi) {
					int uraMul = 0;
					for (int u : flags.uraDoras())
						if (mcr.riichi_arise.game.TileFlag.base(u) == c)
							uraMul++;
					// 宝牌双刃：条目数同样按翻倍后的番数（里宝牌每张 +2 翻，界面/语音与番数一致）
					for (int i = 0; i < uraMul * (flags.dualBlade() ? 2 : 1); i++)
						uraHits.add(c);
				}
				// 宝牌双刃：影牌 = 指示牌自身（表指示牌恒计；立直和牌时里指示牌同样产生影牌），每张 -1 翻。
				// 指示牌须按 shadowKey 归一化后比对：红五（0/10/20）作指示牌时牌面仍是"五"，
				// 直接比原码会和已并入普通五的手牌（c=5）对不上，导致这张指示牌完全不产生影牌
				if (flags.dualBlade()) {
					int shadowMul = 0;
					for (int s : flags.shadowIndicators())
						if (shadowKey(s) == c)
							shadowMul++;
					if (riichi)
						for (int s : flags.uraShadowIndicators())
							if (shadowKey(s) == c)
								shadowMul++;
					for (int i = 0; i < shadowMul; i++)
						shadowHits.add(c);
				}
			}
			// 红宝牌翻数：手牌+副露中的红五（0/10/20）每张 +1 翻
			int red = redHits.size();
			if (red > 0)
				han += red;
			// 里宝牌：立直和牌时按里指示牌计（宝牌双刃：每张同样 +2 翻）
			if (riichi && !flags.uraDoras().isEmpty()) {
				int ura = 0;
				for (Tile ind : toTiles(flags.uraDoras()))
					ura += fullComp[ind.ordinal()];
				if (ura > 0)
					han += flags.dualBlade() ? ura * 2 : ura;
			}
			// 拔北（三麻）：拔出的北风每张 +1 翻抜きドラ；同时它仍按牌面参与表/里宝牌判定，
			// 三种来源各自成立、互不吞并（指示牌为西 → 表宝牌再 +1；立直且里宝牌为北 → 里宝牌再 +1）。
			// 拔北本身不进役名列表，报番由 RiichiGame 按宝牌计数条目分别播报「拔北/宝牌/里宝牌」，
			// 因此这里把北同步写入 doraHits/uraHits，供结算列表与语音按张数聚合。
			if (kitaHan > 0) {
				han += kitaHan; // 抜きドラ
				// 同种指示牌多张时按张数重复累计（与手牌宝牌同规则）
				int peiMul = 0;
				for (int d : doraIndicators)
					if (mcr.riichi_arise.game.TileFlag.base(d) == TILE_PEI)
						peiMul++;
				if (peiMul > 0) {
					han += kitaHan * peiMul;
					for (int i = 0; i < kitaHan * peiMul; i++)
						doraHits.add(TILE_PEI);
				}
				int uraPeiMul = 0;
				if (riichi)
					for (int u : flags.uraDoras())
						if (mcr.riichi_arise.game.TileFlag.base(u) == TILE_PEI)
							uraPeiMul++;
				if (uraPeiMul > 0) {
					han += kitaHan * uraPeiMul;
					for (int i = 0; i < kitaHan * uraPeiMul; i++)
						uraHits.add(TILE_PEI);
				}
				// 宝牌双刃：被拔走的北已不在手牌/副露里，但仍按牌面参与影牌判定
				// （表/里指示牌为北 → 每张拔北的北 -1 翻），与上面把北计入表/里宝牌同口径
				if (flags.dualBlade()) {
					int peiShadow = 0;
					for (int s : flags.shadowIndicators())
						if (shadowKey(s) == TILE_PEI)
							peiShadow++;
					if (riichi)
						for (int s : flags.uraShadowIndicators())
							if (shadowKey(s) == TILE_PEI)
								peiShadow++;
					for (int i = 0; i < kitaHan * peiShadow; i++)
						shadowHits.add(TILE_PEI);
				}
			}
			// 宝牌双刃：影牌扣减（全部来源统计完毕后统一扣，最低降至 1 番在下方钳制）
			if (flags.dualBlade() && !shadowHits.isEmpty())
				han -= shadowHits.size();
			// 海底捞月（最后一自摸）/ 河底捞鱼（最后一张荣和）
			if (flags.haitei() && tsumo) {
				han++;
				names.add("HAITEI");
			}
			if (flags.houtei() && !tsumo) {
				han++;
				names.add("HOUTEI");
			}
			// 宝牌双刃：影牌扣减后总番最低降至 1 番（影牌不影响役满牌型——真役满在上方已提前返回）
			if (flags.dualBlade() && han < 1)
				han = 1;
			if (aotenjou) {
				// 青天井：无满贯/役满上限，按 符 × 2^(翻+2) 直接计算支付点数并无条件进位到 100；
				// 役满只是 13 翻/个的役种（标记 yakuman 供界面/语音使用，不截断点数）
				ScoreVal sc = ScoreVal.aotenjou(isParent, fu, han);
				return new WinResult(true, !yakumanNames.isEmpty(), han, fu, names, sc,
						doraHits, uraHits, redHits, shadowHits, true);
			}
			// 累计役满（雀魂规则）：一般役累计翻数每满 13 翻按 1 个役满计（26 翻 = 双倍役满）；
			// mahjong4j 的 calculateScore 对 han≥13 一律只给单倍役满。
			// 保留真实 han/fu（fu 非 0）以区别真役满：宝牌/拔北照常列出与播报
			int k = han / 13;
			if (k > 0)
				return new WinResult(true, true, han, fu, names,
						ScoreVal.yakuman(isParent, k), doraHits, uraHits, redHits, shadowHits);
			ScoreVal s = ScoreVal.of(Score.calculateScore(isParent, han, fu));
			return new WinResult(true, false, han, fu, names, s, doraHits, uraHits, redHits, shadowHits);
		} catch (Exception e) {
			return new WinResult(false, false, 0, 0, List.of(), ScoreVal.ZERO);
		}
	}

	/**
	 * 平和两面听判定：枚举 4 顺子 + 1 对子分解，存在使和牌张所在顺子构成两面听的分解即成立。
	 * 坎张（和牌张居中）/ 边张（持 12 和 3 或持 89 和 7）/ 单骑（和牌张成对）均不两面。
	 * 同一牌面有多张时必须枚举和牌张的所有归属：如 12345 听 3/6 和 3，既可分解为 123（边张），
	 * 也可分解为 345（两面），取两面分解才算平和（日麻按点数最大的分解计番）。
	 */
	private static boolean hasRyanmenDecomposition(List<Integer> handWithWinTile) {
		Tile winTile = toTile(handWithWinTile.get(handWithWinTile.size() - 1));
		if (winTile.getNumber() == 0)
			return false; // 字牌不可能两面
		int[] comp = toComp(handWithWinTile);
		return ryanmenSearch(comp, winTile.ordinal(), 0, false, false);
	}

	/**
	 * 递归分解（仅顺子+对子；平和不含刻子）。
	 * <p>{@code winAssigned} 表示和牌张已归属某个两面顺子。当前顺子包含和牌张所在牌面时，
	 * 既可能"本顺子用掉和牌张"，也可能"本顺子用另一张同牌、把和牌张留给其它顺子"，
	 * 两种归属都要尝试（前者仅在两面听成立时算数）。<br>
	 * 对子分支：和牌张成对 = 单骑，不成立；仅当该牌 ≥3 张（或和牌张已在别处归属）时，
	 * 雀头才能用非和牌张。</p>
	 */
	private static boolean ryanmenSearch(int[] comp, int winOrd, int from, boolean pairUsed, boolean winAssigned) {
		int i = from;
		while (i < 34 && comp[i] == 0)
			i++;
		if (i == 34)
			return pairUsed && winAssigned; // 全部牌分解完，且和牌张已归入某个两面顺子
		// 对子分支（雀头）
		if (!pairUsed && comp[i] >= 2) {
			boolean jantoOk = i != winOrd || winAssigned || comp[i] >= 3;
			comp[i] -= 2;
			boolean ok = jantoOk && ryanmenSearch(comp, winOrd, i, true, winAssigned);
			comp[i] += 2;
			if (ok)
				return true;
		}
		// 顺子分支
		if (i < 27 && i % 9 <= 6 && comp[i + 1] > 0 && comp[i + 2] > 0) {
			boolean winInMeld = winOrd >= i && winOrd <= i + 2;
			boolean ryanmen = winOrd == i ? i % 9 <= 5 // 持 (i+1,i+2) 和 i：边张仅 i%9==6（持 89 和 7）
					: winOrd == i + 2 ? i % 9 >= 1 // 持 (i,i+1) 和 i+2：边张仅 i%9==0（持 12 和 3）
							: false; // 和牌张居中 = 坎张
			// A：本顺子用掉和牌张（仅两面听成立时才算一次有效归属）
			if (winInMeld && ryanmen && !winAssigned) {
				comp[i]--;
				comp[i + 1]--;
				comp[i + 2]--;
				boolean ok = ryanmenSearch(comp, winOrd, i, pairUsed, true);
				comp[i]++;
				comp[i + 1]++;
				comp[i + 2]++;
				if (ok)
					return true;
			}
			// B：本顺子用另一张同牌、和牌张仍待分配（和牌张已归属过，或该牌面还有 ≥2 张时才可行）
			if (!winInMeld || winAssigned || comp[winOrd] >= 2) {
				comp[i]--;
				comp[i + 1]--;
				comp[i + 2]--;
				boolean ok = ryanmenSearch(comp, winOrd, i, pairUsed, winAssigned);
				comp[i]++;
				comp[i + 1]++;
				comp[i + 2]++;
				if (ok)
					return true;
			}
		}
		return false;
	}

	/** 是否存在不含和牌张（荣和所成之刻不计）仍凑满 count 个暗刻的面子分解（暗杠恒计入） */
	private static boolean hasAnkoExcludingWin(Hands hands, Tile winTile, int count) {
		for (org.mahjong4j.hands.MentsuComp mc : hands.getMentsuCompSet()) {
			int anko = 0;
			for (Kotsu k : mc.getKotsuList())
				if (!k.isOpen() && k.getTile() != winTile)
					anko++;
			for (Kantsu k : mc.getKantsuList())
				if (!k.isOpen())
					anko++; // 暗杠恒为暗刻且不可能由荣和张凑成
			if (anko >= count)
				return true;
		}
		return false;
	}

	/** 老幺九牌种（1/9 数牌 + 全部字牌）的 Tile 序号 */
	private static boolean isYaochuu(int ord) {
		return ord == 0 || ord == 8 || ord == 9 || ord == 17 || ord == 18 || ord == 26 || ord >= 27;
	}

	/** 国士十三面听：扣去和牌张后 13 种老幺九各恰好 1 张（和牌张成对） */
	private static boolean isKokushi13(int[] comp, Tile winTile) {
		if (!isYaochuu(winTile.ordinal()))
			return false;
		int[] c = comp.clone();
		c[winTile.ordinal()]--;
		for (int i = 0; i < 34; i++)
			if (isYaochuu(i) ? c[i] != 1 : c[i] != 0)
				return false;
		return true;
	}

	/** 纯正九莲宝灯（九面听）：扣去和牌张后同花色 1112345678999（1/9 各 3 张、2-8 各 1 张） */
	private static boolean isChurenPure9(int[] comp, Tile winTile) {
		int suit = winTile.getType().ordinal();
		if (suit > 2)
			return false;
		int[] c = comp.clone();
		c[winTile.ordinal()]--;
		for (int d = 0; d < 9; d++)
			if (c[suit * 9 + d] != (d == 0 || d == 8 ? 3 : 1))
				return false;
		return true;
	}

	private static List<Tile> toTiles(List<Integer> codes) {
		List<Tile> tiles = new ArrayList<>();
		for (int c : codes)
			tiles.add(toTile(c));
		return tiles;
	}

	/** 三色同顺补判：某数字的顺子覆盖三种花色即成立（副露含明顺，吃碰减 1 翻由调用方处理） */
	private static boolean detectSanshoku(List<Shuntsu> shuntsu) {
		for (Shuntsu a : shuntsu) {
			int num = a.getTile().getNumber();
			int types = 0;
			for (Shuntsu b : shuntsu)
				if (b.getTile().getNumber() == num)
					types |= 1 << b.getTile().getType().ordinal();
			if (Integer.bitCount(types & 0b111) == 3) // 三种数牌花色齐
				return true;
		}
		return false;
	}

	/** 一气通贯补判：同花色 123/456/789 三顺齐即成立（顺子的标识牌是中张：123=2、456=5、789=8） */
	private static boolean detectIttsu(List<Shuntsu> shuntsu) {
		for (int suit = 0; suit < 3; suit++) {
			int mask = 0;
			for (Shuntsu s : shuntsu)
				if (s.getTile().getType().ordinal() == suit)
					mask |= 1 << s.getTile().getNumber();
			if ((mask & 0b100100100) == 0b100100100) // 2、5、8 三个顺子齐
				return true;
		}
		return false;
	}

	/**
	 * 一杯口/二杯口补判：成对的相同顺子组数（0/1/2）。
	 * mahjong4j 的 PeikoResolver.peiko() 只跟踪前两个不同的顺子，重复顺子若排在第三个不同顺子之后
	 * 会漏判（如 123m 456m 789p 789p 55s 只算自摸）；这里按全部顺子两两配对统计。
	 * 有副露顺子时返回 0（一杯口/二杯口须门清）。
	 */
	private static int detectPeiko(List<Shuntsu> shuntsu) {
		for (Shuntsu s : shuntsu)
			if (s.isOpen())
				return 0;
		boolean[] used = new boolean[shuntsu.size()];
		int pairs = 0;
		for (int i = 0; i < shuntsu.size(); i++) {
			if (used[i])
				continue;
			for (int j = i + 1; j < shuntsu.size(); j++) {
				if (used[j] || !shuntsu.get(i).equals(shuntsu.get(j)))
					continue;
				used[i] = true;
				used[j] = true;
				pairs++;
				break;
			}
		}
		return Math.min(pairs, 2);
	}

	/**
	 * 混全/纯全带幺九补判：0 = 不成立，1 = 混全带幺九，2 = 纯全带幺九。
	 * 要求：所有面子与雀头都含老头牌(1/9)（纯全）或老头牌+字牌（混全）；至少有一个顺子
	 * （全刻子的幺九手属混老头/清老头，交给 mahjong4j）；纯全还要求整手无字牌。
	 */
	private static int detectChanta(org.mahjong4j.hands.MentsuComp mc) {
		if (mc.getShuntsuCount() == 0)
			return 0;
		boolean honor = false;
		// 雀头
		Tile janto = mc.getJanto().getTile();
		if (!janto.isYaochu())
			return 0;
		if (isHonor(janto))
			honor = true;
		// 面子：顺子看是否 123/789（顺子的标识牌是中张：123=2、789=8），刻子/杠看牌面
		for (org.mahjong4j.hands.Mentsu m : mc.getAllMentsu()) {
			Tile t = m.getTile();
			if (m instanceof Shuntsu) {
				int n = t.getNumber();
				if (n != 2 && n != 8)
					return 0;
			} else {
				if (!t.isYaochu())
					return 0;
				if (isHonor(t))
					honor = true;
			}
		}
		return honor ? 1 : 2;
	}


	// ==================================================================
	// 青天井（Aotenjou）
	// ==================================================================

	/** 普通役重算结果：役种列表 + 产生它的面子分解（用于符数计算） */
	private record NormalPick(List<NormalYaku> yaku, MentsuComp comp) {
	}

	/**
	 * 役满手牌按全部面子分解重算普通役：mahjong4j 的 Player.calculate() 在发现役满时提前返回，
	 * 拿不到普通役列表。这里对每个分解迭代 NormalYakuResolver 取命中役种，保留翻数最高的分解
	 * （与库内 findNormalYaku 的口径一致）；DORA/URADORA 由调用方按宝牌规则另行计算，跳过。
	 */
	private static NormalPick collectNormalYaku(Hands hands, GeneralSituation general,
			PersonalSituation personal) {
		List<NormalYaku> best = List.of();
		MentsuComp bestComp = null;
		int bestYakuman = -1;
		int bestHan = -1;
		for (MentsuComp mc : hands.getMentsuCompSet()) {
			// 只在能成立役满的面子分解中选普通役（如 11122233344455m 的 123×3 分解无四暗刻，不能据它计二杯口）
			int yk = 0;
			for (var yr : Mahjong4jYakuConfig.getYakumanResolverSet(mc, general, personal))
				if (yr.isMatch())
					yk++;
			List<NormalYaku> list = new ArrayList<>();
			for (NormalYakuResolver r : Mahjong4jYakuConfig.getNormalYakuResolverSet(mc, general, personal)) {
				if (!r.isMatch())
					continue;
				NormalYaku y = r.getNormalYaku();
				if (y == NormalYaku.DORA || y == NormalYaku.URADORA)
					continue;
				list.add(y);
			}
			int sum = 0;
			for (NormalYaku y : list)
				sum += y.getHan();
			if (yk > bestYakuman || (yk == bestYakuman && sum > bestHan)) {
				bestYakuman = yk;
				bestHan = sum;
				best = list;
				bestComp = mc;
			}
		}
		return new NormalPick(best, bestComp);
	}

	/**
	 * 青天井役满复合排除表（wiki 青天井規則「不複計的役」）：
 * 四暗刻不计三暗刻/对对和；四杠子不计三杠子；国士不计混老头/混全；
 * 字一色不计混全/混老头/混一色（全字牌无花色）；清老头不计纯全/混老头；
 * 大四喜不计对对和/场风/自风；大三元不计白/发/中役牌（wiki 例）；天和/地和不计门前清自摸和。
	 * @return 应从 han 中扣除的翻数（仅针对已计入的普通役）
	 */
	private static int stripAotenjouExcluded(List<String> names, boolean open, List<String> yakumanNames) {
		int removed = 0;
		boolean suanko = yakumanNames.contains("SUANKO") || yakumanNames.contains("SUANKO_TANKI");
		boolean sukantsu = yakumanNames.contains("SUKANTSU");
		boolean kokushi = yakumanNames.contains("KOKUSHIMUSO") || yakumanNames.contains("KOKUSHIMUSO_13");
		boolean tsuiso = yakumanNames.contains("TSUISO");
		boolean chinroto = yakumanNames.contains("CHINROTO");
		boolean daisushi = yakumanNames.contains("DAISUSHI");
		boolean daisangen = yakumanNames.contains("DAISANGEN");
		boolean tenchi = yakumanNames.contains("TENHO") || yakumanNames.contains("CHIHO");
		if (suanko)
			removed += removeNormalYaku(names, open, NormalYaku.SANANKO.name(), NormalYaku.TOITOIHO.name());
		if (sukantsu)
			removed += removeNormalYaku(names, open, NormalYaku.SANKANTSU.name());
		if (kokushi)
			removed += removeNormalYaku(names, open, NormalYaku.HONROHTOH.name(), NormalYaku.CHANTA.name());
		if (tsuiso)
			removed += removeNormalYaku(names, open, NormalYaku.HONROHTOH.name(), NormalYaku.CHANTA.name(),
					NormalYaku.HONITSU.name()); // 字一色无花色，mahjong4j 对全字牌会误给混一色
		if (chinroto)
			removed += removeNormalYaku(names, open, NormalYaku.HONROHTOH.name(), NormalYaku.JUNCHAN.name());
		if (daisushi)
			removed += removeNormalYaku(names, open, NormalYaku.TOITOIHO.name(), NormalYaku.BAKAZE.name(),
					NormalYaku.JIKAZE.name()); // 四风刻已含于大四喜，不再计场风/自风役牌
		if (daisangen)
			removed += removeNormalYaku(names, open, NormalYaku.HAKU.name(), NormalYaku.HATSU.name(),
					NormalYaku.CHUN.name()); // 三元刻已含于大三元，不计役牌（wiki 例：大三元+混一色+对对和+宝牌8=25翻）
		if (tenchi)
			removed += removeNormalYaku(names, open, NormalYaku.TSUMO.name());
		return removed;
	}

	private static int removeNormalYaku(List<String> names, boolean open, String... keys) {
		int removed = 0;
		for (String key : keys) {
			if (!names.remove(key))
				continue;
			try {
				NormalYaku y = NormalYaku.valueOf(key);
				removed += open ? y.getKuisagari() : y.getHan();
			} catch (IllegalArgumentException ignored) {
			}
		}
		return removed;
	}

	/**
	 * 青天井役满/天地和手牌的符数：按通常符数计算规则（副底 20 + 自摸 2 / 门前荣和 10 +
	 * 面子符 + 听牌符 + 雀头符，进位到 10；副露不足 30 按 30）；国士无双固定 30 符、七对子 25 符。
	 * 注意开杠/暗刻按 Mahjong4j 的面子符计（与普通手牌同源）。
	 */
	private static int calcYakumanAotenjouFu(Hands hands, NormalPick pick, boolean tsumo, boolean open,
			GeneralSituation general, PersonalSituation personal) {
		List<NormalYaku> yaku = pick == null ? List.of() : pick.yaku();
		if (hands.getIsKokushimuso())
			return 30; // 国士无双：固定 30 符（荣和 20+10，自摸 20+2 进位同为 30）
		if (yaku.contains(NormalYaku.CHITOITSU))
			return 25; // 七对子：固定 25 符
		MentsuComp comp = pick == null ? null : pick.comp();
		if (comp == null)
			for (MentsuComp mc : hands.getMentsuCompSet()) {
				comp = mc;
				break;
			}
		if (comp == null)
			return 30;
		if (yaku.contains(NormalYaku.PINFU) && tsumo)
			return 20; // 平和自摸：固定 20 符
		int fu = 20;
		fu += tsumo ? 2 : (open ? 0 : 10);
		for (Mentsu m : comp.getAllMentsu())
			fu += m.getFu();
		Tile win = hands.getLast();
		if (comp.isKanchan(win) || comp.isPenchan(win) || comp.isTanki(win))
			fu += 2;
		Tile janto = comp.getJanto().getTile();
		if (janto == general.getBakaze())
			fu += 2;
		if (janto == personal.getJikaze())
			fu += 2;
		if (janto.getType() == TileType.SANGEN)
			fu += 2;
		if (open && fu < 30)
			fu = 30;
		return fu == 25 ? 25 : (fu + 9) / 10 * 10;
	}

	/** 字牌（东南西北白发中）：Tile 枚举里排在数牌之后 */
	private static boolean isHonor(Tile t) {
		return t.ordinal() >= Tile.TON.ordinal();
	}
}
