package mcr.riichi_arise.client;

import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * 面板绘制器抽象：把结算/点数面板的绘制原语（fill/text/centeredText/blit/局部变换）与
 * 具体后端解耦。GUI 后端直通 {@link GuiGraphicsExtractor}；世界后端
 * （{@code WorldPanelSubmit.World}）把原语翻译成 26.4 submit-node（submitTextBackground /
 * submitText / submitCustomGeometry），使同一套面板布局代码既能画在屏幕上，
 * 也能画在「牌桌上空固定世界位置的立牌」上（恢复 1.21.1 的世界悬浮结算观感）。
 */
public interface PanelPainter {
	void fill(int x0, int y0, int x1, int y1, int argb);

	void text(Font font, String s, int x, int y, int argb, boolean shadow);

	void centeredText(Font font, String s, int cx, int y, int argb);

	/** 等比/子区域贴图：语义与 GuiGraphicsExtractor.blit 一致（regionW/H = 本次采样子区域大小） */
	void blit(Identifier tex, int x, int y, float u, float v, int w, int h, int regionW, int regionH, int texW, int texH);

	/** 局部变换：平移 (tx,ty) 像素后缩放 (sx,sy)，与 GUI 矩阵栈 pushMatrix/translate/scale 等价 */
	void pushTransform(float tx, float ty, float sx, float sy);

	void popTransform();

	/** GUI 后端：直通两段式 GUI 提取器 */
	static PanelPainter gui(GuiGraphicsExtractor g) {
		return new GuiImpl(g);
	}

	final class GuiImpl implements PanelPainter {
		private final GuiGraphicsExtractor g;

		GuiImpl(GuiGraphicsExtractor g) {
			this.g = g;
		}

		@Override
		public void fill(int x0, int y0, int x1, int y1, int argb) {
			g.fill(x0, y0, x1, y1, argb);
		}

		@Override
		public void text(Font font, String s, int x, int y, int argb, boolean shadow) {
			g.text(font, s, x, y, argb, shadow);
		}

		@Override
		public void centeredText(Font font, String s, int cx, int y, int argb) {
			g.centeredText(font, s, cx, y, argb);
		}

		@Override
		public void blit(Identifier tex, int x, int y, float u, float v, int w, int h, int regionW, int regionH,
				int texW, int texH) {
			g.blit(GuiPipeline.TEXTURED, tex, x, y, u, v, w, h, regionW, regionH, texW, texH);
		}

		@Override
		public void pushTransform(float tx, float ty, float sx, float sy) {
			var pose = g.pose();
			pose.pushMatrix();
			pose.translate(tx, ty);
			pose.scale(sx, sy);
		}

		@Override
		public void popTransform() {
			g.pose().popMatrix();
		}
	}
}
