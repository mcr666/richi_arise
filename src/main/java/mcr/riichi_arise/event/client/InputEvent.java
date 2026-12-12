package mcr.riichi_arise.event.client;

/** 兼容 源项目加载器 InputEvent.Key：由 Fabric 端的按键轮询填充。 */
public class InputEvent {
	public static final class Key extends InputEvent {
		private final int key;
		private final int action;

		public Key(int key, int action) {
			this.key = key;
			this.action = action;
		}

		public int getKey() {
			return key;
		}

		public int getAction() {
			return action;
		}
	}
}
