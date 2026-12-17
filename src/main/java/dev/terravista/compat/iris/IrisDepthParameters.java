package dev.terravista.compat.iris;

import dev.terravista.render.CameraProjection;
import dev.terravista.render.DepthConvention;

/** 统一记录 TV 硬件深度约定、导出深度约定与扩展投影的远近裁剪面。 */
public record IrisDepthParameters(
        boolean deviceZeroToOne,
        boolean deviceReverseZ,
        boolean exportedReverseZ,
        float nearPlane,
        float farPlane) {

    public static IrisDepthParameters current() {
        var convention = DepthConvention.snapshot();
        return new IrisDepthParameters(
                convention.zeroToOne(),
                convention.reverseZ(),
                convention.reverseZ(),
                CameraProjection.nearPlane(),
                CameraProjection.farPlane());
    }

    public float clearDepth() {
        return exportedReverseZ ? 0.0f : 1.0f;
    }

    public DepthConvention deviceConvention() {
        return new DepthConvention(deviceZeroToOne, deviceReverseZ, false);
    }

    public DepthConvention irisProjectionConvention() {
        return new DepthConvention(false, false, false);
    }
}
