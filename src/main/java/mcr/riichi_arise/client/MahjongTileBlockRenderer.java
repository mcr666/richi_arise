package mcr.riichi_arise.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import mcr.riichi_arise.MahjongTileItem;
import mcr.riichi_arise.block.MahjongTileBlock;
import mcr.riichi_arise.block.entity.MahjongTileBlockEntity;

/**
 * 麻将牌方块的 BER：把对应牌面的麻将牌物品渲染为平放或竖放立牌。
 * 立牌模型元素 x[2,14] y[0,16] z[5,11]（像素，牌面=north）；
 * ItemRenderer.render 对 NONE context 在外部 pose 之后还会 translate(-0.5,-0.5,-0.5)。
 *
 * <p>26.4：BER 改为两段式（提取渲染状态 + 提交），物品渲染走 ItemStackRenderState.submit。
 */
public class MahjongTileBlockRenderer
		implements BlockEntityRenderer<MahjongTileBlockEntity, MahjongTileBlockRenderer.TileRenderState> {

	private final ItemModelResolver itemModelResolver;

	public MahjongTileBlockRenderer(BlockEntityRendererProvider.Context context) {
		this.itemModelResolver = context.itemModelResolver();
	}

	/** 每帧渲染状态：物品模型解析结果 + 方块姿态 */
	public static class TileRenderState extends BlockEntityRenderState {
		public final ItemStackRenderState item = new ItemStackRenderState();
		public boolean standing;
		public float yaw;
	}

	@Override
	public TileRenderState createRenderState() {
		return new TileRenderState();
	}

	@Override
	public void extractRenderState(MahjongTileBlockEntity tile, TileRenderState state, float partialTick,
			Vec3 cameraPos, ModelFeatureRenderer.CrumblingOverlay crumbling) {
		BlockEntityRenderState.extractBase(tile, state, crumbling);
		BlockState bs = tile.getBlockState();
		state.standing = bs.getValue(MahjongTileBlock.STANDING);
		state.yaw = facingYaw(bs.getValue(MahjongTileBlock.FACING));
		ItemStack stack = MahjongTileItem.create(tile.getCode());
		itemModelResolver.updateForTopItem(state.item, stack, ItemDisplayContext.NONE, tile.getLevel(), null, 0);
	}

	@Override
	public void submit(TileRenderState state, PoseStack pose, SubmitNodeCollector collector,
			CameraRenderState camera) {
		pose.pushPose();
		if (state.standing) {
			// 竖放立牌：模型原样竖直（内部 -0.5 后 x/z 已中心对称），上移半格落地，按朝向绕中心 yaw
			pose.translate(0.0D, 0.5D, 0.0D);
			pose.rotateDegrees(Axis.YP, state.yaw);
		} else {
			// 平放：绕模型中心倒 90°（牌面朝上）后下移 5/16 贴地；
			// 与内部 T(-0.5) 合并化简 = T(0.5,3/16,0.5)·Rx(90°)，牌体占 y[0,6]
			pose.translate(0.5D, 3.0D / 16.0D, 0.5D);
			pose.rotateDegrees(Axis.XP, 90.0F);
		}
		state.item.submit(pose, collector, state.lightCoords, 0, 0);
		pose.popPose();
	}

	/** FACING（牌面朝外方向）→ YP 旋转角：模型牌面默认朝 -z（north=0） */
	private static float facingYaw(Direction facing) {
		return switch (facing) {
			case SOUTH -> 180.0F;
			case WEST -> 90.0F;
			case EAST -> -90.0F;
			default -> 0.0F; // NORTH
		};
	}
}
