package mcr.riichi_arise.event.client;

/** 兼容 NeoForge FMLClientSetupEvent：Fabric 客户端初始化已运行在主线程，直接执行任务。 */
public final class FMLClientSetupEvent {
	public void enqueueWork(Runnable task) {
		task.run();
	}
}
