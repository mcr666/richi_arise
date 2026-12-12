package mcr.riichi_arise.event;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 兼容源项目 @EventBusSubscriber 标记；Fabric 版在 client/common 入口显式注册。 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface EventBusSubscriber {
	String modid() default "riichi_arise";

	Dist value() default Dist.SERVER;
}
