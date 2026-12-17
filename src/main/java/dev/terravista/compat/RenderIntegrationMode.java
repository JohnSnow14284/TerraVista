package dev.terravista.compat;

/** 区分原版渲染、Iris 协议桥接与完全让出三种集成模式。 */
public enum RenderIntegrationMode {
    /** 未启用光影或未加载 Iris，走 TV 原版 Vulkan 路径。 */
    VANILLA,
    /** 已启用光影且由 Iris 桥接驱动 TV 分阶段绘制。 */
    IRIS_BRIDGE,
    /** 光影启用但未桥接（或 Iris 不可用 / DH 接管），完全让出远景绘制。 */
    YIELDED
}
