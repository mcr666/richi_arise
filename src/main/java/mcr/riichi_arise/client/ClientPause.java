package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Util;

/**
 * 单人暂停（Esc / 任意 isPauseScreen 界面）感知：客户端牌局表现统一走这里。
 *
 * <p>背景：{@code Minecraft.tick()} 在暂停时仍会被调用（Fabric 的 START/END_CLIENT_TICK
 * 回调照常触发，只是方法内部跳过了世界/实体的 tick），因此仅靠 tick 驱动的客户端逻辑
 * ——发牌与倒牌级联动画、牌桌特效时间线、结算/点数界面的自动确认倒计时、报番语音排期、
 * 读秒时效判断、标题与万能牌动画——在暂停时仍会推进，表现为「按了暂停牌局还在走」。</p>
 *
 * <p>服务端状态机按 level.getGameTime() / 服务端 tick 推进，暂停时本就停摆；
 * 客户端这边用 {@link #paused()} 冻结 tick 推进、用 {@link #millis()} 冻结真实时间计时，
 * 让表现与服务端一致，恢复后从原点继续。多人或「对局域网开放」时原版本就不暂停
 * （{@code Minecraft.pause} 为 false），这里也随之为 false，行为与改动前一致。</p>
 */
public final class ClientPause {
	private ClientPause() {
	}

	/** 累计已暂停的真实毫秒数 */
	private static long pausedTotalMillis;
	/** 本次暂停开始的真实毫秒（-1 = 当前未暂停） */
	private static long pauseBeganMillis = -1;

	/**
	 * 当前是否处于原版的单人暂停状态（暂停菜单 / 其它 isPauseScreen 界面）。
	 * 顺带维护暂停区间记账，{@link #millis()} 依赖该记账。
	 */
	public static boolean paused() {
		Minecraft mc = Minecraft.getInstance();
		boolean paused = mc != null && mc.isPaused();
		long now = Util.getMillis();
		if (paused) {
			if (pauseBeganMillis < 0)
				pauseBeganMillis = now;
		} else if (pauseBeganMillis >= 0) {
			pausedTotalMillis += now - pauseBeganMillis;
			pauseBeganMillis = -1;
		}
		return paused;
	}

	/**
	 * 暂停期间不前进的毫秒时钟：等于「真实时间 − 累计暂停时长」，暂停时返回定值。
	 * 用于「只该在游戏运行时推进」的计时：读秒包时效、标题演出、贴图动画帧等。
	 */
	public static long millis() {
		boolean paused = paused(); // 顺带记账（暂停开始/结束都以真实时间采样）
		long now = Util.getMillis();
		return (paused ? pauseBeganMillis : now) - pausedTotalMillis;
	}
}
