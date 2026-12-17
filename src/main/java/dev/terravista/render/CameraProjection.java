package dev.terravista.render;

import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import dev.terravista.config.ClientOptions;

/** 保留宿主附加视角变换并扩展远景投影范围。 */
public final class CameraProjection {
    public static float hostDistance() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance() * 16;
    }

    public static float nearPlane() {
        return hostDistance() <= 32.0f ? 8f : 16f;
    }

    public static float farPlane() {
        float requested = ClientOptions.CONFIG.renderDistanceChunks(
                Minecraft.getInstance().options.getEffectiveRenderDistance()) * 16f;
        return Math.max(16 * 3000, (requested + 1024) * 2);
    }

    public static Matrix4fc currentDeviceProjection() {
        var cam = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        return (cam != null && cam.initialized) ? cam.projectionMatrix : null;
    }

    public static Matrix4f extend(DepthConvention convention, Matrix4fc source) {
        return extend(convention, source, farPlane());
    }

    public static Matrix4f extendRaw(
            DepthConvention convention,
            Matrix4fc rawDevice,
            Matrix4fc sourceDevice,
            float nearPlane,
            float farPlane) {
        Matrix4fc raw = rawDevice != null ? rawDevice : sourceDevice;
        var extra = raw.invert(new Matrix4f()).mul(sourceDevice);
        float near = nearPlane;
        float far = farPlane;
        if (convention.reverseZ()) {
            float previousNear = near;
            near = far;
            far = previousNear;
        }
        return extra.mulLocal(new Matrix4f(raw)
                .m22((convention.zeroToOne() ? far : far + near) / (near - far))
                .m32((convention.zeroToOne() ? far : far + far) * near / (near - far)));
    }

    public static Matrix4f toIrisProjection(DepthConvention deviceConvention, Matrix4fc deviceProjection) {
        Matrix4f m = new Matrix4f(deviceProjection);
        if (deviceConvention.reverseZ()) {
            if (deviceConvention.zeroToOne()) {
                m.m02(m.m03() - 2.0f * m.m02());
                m.m12(m.m13() - 2.0f * m.m12());
                m.m22(m.m23() - 2.0f * m.m22());
                m.m32(m.m33() - 2.0f * m.m32());
            } else {
                m.m02(-m.m02());
                m.m12(-m.m12());
                m.m22(-m.m22());
                m.m32(-m.m32());
            }
        } else if (deviceConvention.zeroToOne()) {
            m.m02(2.0f * m.m02() - m.m03());
            m.m12(2.0f * m.m12() - m.m13());
            m.m22(2.0f * m.m22() - m.m23());
            m.m32(2.0f * m.m32() - m.m33());
        }
        return m;
    }

    private static Matrix4f extend(DepthConvention convention, Matrix4fc source, float farPlane) {
        return extendRaw(convention, currentDeviceProjection(), source, nearPlane(), farPlane);
    }

    private CameraProjection() {}
}
