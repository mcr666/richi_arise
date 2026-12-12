package mcr.riichi_arise.compat;

/**
 * TLM 联动桥占位。Fabric 版 API 不兼容，按移植计划本期砍掉女仆联动；
 * 保留方法签名以便后续按需恢复，调用只打日志。
 */
public final class TlmCompatBridge {
	private TlmCompatBridge() {
	}

	public static boolean isTlmLoaded() {
		return false;
	}

	public static void init() {
		mcr.riichi_arise.RichiiAriseMod.LOGGER.info("[TLM Compat] disabled in Fabric build (cut by port plan)");
	}
}
