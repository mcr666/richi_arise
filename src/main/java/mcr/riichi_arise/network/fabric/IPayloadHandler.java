package mcr.riichi_arise.network.fabric;

/** 与 NeoForge IPayloadHandler 对齐的函数式接口，payload 的 handleData 方法原样复用。 */
@FunctionalInterface
public interface IPayloadHandler<T> {
	void handle(T payload, IPayloadContext context);
}
