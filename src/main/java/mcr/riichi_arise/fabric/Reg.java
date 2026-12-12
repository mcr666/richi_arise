package mcr.riichi_arise.fabric;

/**
 * Fabric 注册对象的轻量持有者。保留源项目 {@code DeferredHolder#get()} 的调用形式，
 * 让纯业务代码无需感知注册系统从 NeoForge DeferredRegister 改为 Fabric Registry.register。
 */
public record Reg<T>(T value) {
	public T get() {
		return value;
	}
}
