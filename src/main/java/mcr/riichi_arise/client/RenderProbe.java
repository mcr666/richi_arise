package mcr.riichi_arise.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 临时诊断探针（RICHI_PROBE=1 时启用，其余情况零开销）：
 * 进世界后自动找最近的风盘方块，传送/ spectator 到其正上方俯视，存一张截图，
 * 用于人工核对 2x2 桌面贴图在 26.4 下的真实渲染效果。用完即删。
 */
public final class RenderProbe {
	private static final BlockPos[] FOUND = { null };

	private RenderProbe() {
	}

	public static void tick(Minecraft mc) {
		if (!"1".equals(System.getenv("RICHI_PROBE")))
			return;
		if (mc.level == null || mc.player == null) {
			return;
		}
		if (FOUND[0] == null) {
			if (mc.player.tickCount < 100)
				return; // 等区块加载
			BlockPos center = mc.player.blockPosition();
			BlockPos hit = null;
			for (BlockPos p : BlockPos.betweenClosed(center.offset(-24, -6, -24), center.offset(24, 4, 24))) {
				BlockState s = mc.level.getBlockState(p);
				if (s.getBlock() instanceof mcr.riichi_arise.block.FengPanBlock) {
					hit = p.immutable();
					break;
				}
			}
			if (hit == null) {
				if (mc.player.tickCount > 600) {
					System.out.println("PROBE_FAIL no fengpan near " + center.toShortString());
					System.getenv().put("RICHI_PROBE", "0");
				}
				return;
			}
			FOUND[0] = hit;
			BlockState s = mc.level.getBlockState(hit);
			BlockPos origin = mcr.riichi_arise.block.FengPanBlock.getOrigin(s, hit);
			System.out.println("PROBE_HIT " + hit.toShortString() + " state=" + s + " origin=" + origin.toShortString());
			// 直接调服务端（单人同 JVM）复位贴图，绕过"旧存档残留 game_active"干扰
			if (mc.getSingleplayerServer() != null) {
				var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
				if (sl != null)
					mcr.riichi_arise.block.FengPanBlock.setGameActive(sl, origin, false);
			}
			return;
		}
		int t = mc.player.tickCount % 100000;
		// 第二阶段： spectator + 悬停 + 俯视
		var ssp = mc.getSingleplayerServer() == null ? null
				: mc.getSingleplayerServer().getPlayerList().getPlayers().get(0);
		if (ssp != null && t % 10 == 0) {
			BlockPos p = FOUND[0];
			var sl = mc.getSingleplayerServer().getLevel(mc.level.dimension());
			if (sl != null) {
				ssp.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
				ssp.teleportTo(sl, p.getX() + 0.5, p.getY() + 8, p.getZ() + 0.5,
						java.util.Set.of(), 0.0F, 90.0F, false);
			}
		}
		mc.player.setXRot(90.0F); // 垂直向下看
		if (t % 100 == 50) {
			Screenshot.grab(mc.gameDirectory, "probe_shot_" + System.currentTimeMillis() % 100000,
					mc.gameRenderer.mainRenderTarget(), 1, c -> {
					});
			System.out.println("PROBE_SHOT taken, fengpan state=" + mc.level.getBlockState(FOUND[0]));
		}
	}
}
