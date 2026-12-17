package dev.terravista.compat.iris;

import dev.terravista.config.ClientOptions;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/** 维护供 Iris Voxy 着色器与表达式消费的 vx 系列矩阵、平面与视距（单位：区块）。 */
public final class IrisVoxyUniforms {
    public static final float DEFAULT_NEAR_PLANE = 16.0f;
    public static final float DEFAULT_FAR_PLANE = 48000.0f;

    private static final Matrix4f MODEL_VIEW = new Matrix4f();
    private static final Matrix4f MODEL_VIEW_INV = new Matrix4f();
    private static final Matrix4f MODEL_VIEW_PREV = new Matrix4f();
    private static final Matrix4f PROJECTION = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16f / 9f, DEFAULT_NEAR_PLANE, DEFAULT_FAR_PLANE);
    private static final Matrix4f PROJECTION_INV = new Matrix4f(PROJECTION).invert();
    private static final Matrix4f PROJECTION_PREV = new Matrix4f(PROJECTION);

    private static volatile float nearPlane = DEFAULT_NEAR_PLANE;
    private static volatile float farPlane = DEFAULT_FAR_PLANE;
    private static volatile int renderDistanceChunks = ClientOptions.CONFIG.viewDistanceChunks;
    private static boolean hasPrevious;
    private static long lastFrameToken = Long.MIN_VALUE;

    public static void updateFrame(
            Matrix4fc modelView,
            Matrix4fc projection,
            int distanceChunks,
            float near,
            float far) {
        updateFrameForStep(Long.MIN_VALUE, modelView, projection, distanceChunks, near, far);
    }

    public static void updateFrameForStep(
            long frameToken,
            Matrix4fc modelView,
            Matrix4fc projection,
            int distanceChunks,
            float near,
            float far) {
        boolean advanceHistory = !hasPrevious || frameToken == Long.MIN_VALUE || frameToken != lastFrameToken;
        if (hasPrevious && advanceHistory) {
            MODEL_VIEW_PREV.set(MODEL_VIEW);
            PROJECTION_PREV.set(PROJECTION);
        }
        if (modelView != null) {
            MODEL_VIEW.set(modelView);
            MODEL_VIEW_INV.set(modelView).invert();
        }
        if (projection != null) {
            PROJECTION.set(projection);
            PROJECTION_INV.set(projection).invert();
        }
        if (!hasPrevious) {
            MODEL_VIEW_PREV.set(MODEL_VIEW);
            PROJECTION_PREV.set(PROJECTION);
            hasPrevious = true;
        }
        if (frameToken != Long.MIN_VALUE) {
            lastFrameToken = frameToken;
        }
        if (Float.isFinite(near) && near > 0f) nearPlane = near;
        if (Float.isFinite(far) && far > nearPlane) farPlane = far;
        renderDistanceChunks = Math.max(distanceChunks, 1);
    }

    public static void reset() {
        MODEL_VIEW.identity();
        MODEL_VIEW_INV.identity();
        MODEL_VIEW_PREV.identity();
        PROJECTION.setPerspective((float) Math.toRadians(70.0), 16f / 9f, DEFAULT_NEAR_PLANE, DEFAULT_FAR_PLANE);
        PROJECTION_INV.set(PROJECTION).invert();
        PROJECTION_PREV.set(PROJECTION);
        nearPlane = DEFAULT_NEAR_PLANE;
        farPlane = DEFAULT_FAR_PLANE;
        renderDistanceChunks = ClientOptions.CONFIG.viewDistanceChunks;
        hasPrevious = false;
        lastFrameToken = Long.MIN_VALUE;
    }

    public static float nearPlane() { return nearPlane; }
    public static float farPlane() { return farPlane; }
    /** 返回区块数；Eclipse 表达式 dhVoxyRenderDistance = vxRenderDistance * 16。 */
    public static int renderDistanceChunks() { return renderDistanceChunks; }
    public static Matrix4fc modelView() { return MODEL_VIEW; }
    public static Matrix4fc modelViewInverse() { return MODEL_VIEW_INV; }
    public static Matrix4fc modelViewPrevious() { return MODEL_VIEW_PREV; }
    public static Matrix4fc projection() { return PROJECTION; }
    public static Matrix4fc projectionInverse() { return PROJECTION_INV; }
    public static Matrix4fc projectionPrevious() { return PROJECTION_PREV; }

    private IrisVoxyUniforms() {}
}
