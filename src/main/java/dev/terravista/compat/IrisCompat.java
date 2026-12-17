package dev.terravista.compat;

import dev.terravista.bootstrap.ModLog;
import dev.terravista.bootstrap.RuntimeEnvironment;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 隔离 Iris 可选依赖并提供无类加载风险的光影、阴影状态与诊断查询。 */
public final class IrisCompat {
    public enum Status {
        /** 未检测到 Iris 模组，使用原版路径。 */
        ABSENT,
        /** Iris 可用且当前未开启光影，使用原版路径。 */
        INACTIVE,
        /** Iris 可用且当前开启光影，让出远景绘制与宿主通道控制。 */
        ACTIVE,
        /** 已检测到 Iris 模组，但初始化或核心状态查询失效，保守让出宿主通道。 */
        UNAVAILABLE
    }

    private static final String IRIS_MOD_ID = "iris";
    private static final String IRIS_API_CLASS = "net.irisshaders.iris.api.v0.IrisApi";

    private static BooleanSupplier modLoadedProbe = () -> RuntimeEnvironment.modLoaded(IRIS_MOD_ID);
    private static Supplier<Object> apiInstanceProvider = IrisCompat::loadDefaultApiInstance;

    private static volatile boolean modPresent;
    private static volatile boolean coreAvailable;
    private static volatile String unavailableReason;
    private static volatile String lastLoggedSummary;
    private static volatile String lastLoggedOptionalSummary;

    private static MethodHandle shaderPackInUse;
    private static MethodHandle renderingShadowPass;
    private static MethodHandle reverseZDuringShaders;
    private static boolean shadowPassWarned;
    private static boolean reverseZWarned;
    private static int minorApiRevision = -1;

    static {
        init();
    }

    private static Object loadDefaultApiInstance() {
        try {
            Class<?> apiClass = Class.forName(IRIS_API_CLASS);
            return MethodHandles.publicLookup()
                    .findStatic(apiClass, "getInstance", MethodType.methodType(apiClass))
                    .invoke();
        } catch (Throwable failure) {
            throw new IllegalStateException("Failed to resolve IrisApi.getInstance()", failure);
        }
    }

    private static void init() {
        modPresent = false;
        coreAvailable = false;
        unavailableReason = null;
        shaderPackInUse = null;
        renderingShadowPass = null;
        reverseZDuringShaders = null;
        shadowPassWarned = false;
        reverseZWarned = false;
        minorApiRevision = -1;

        boolean loaded;
        try {
            loaded = modLoadedProbe.getAsBoolean();
        } catch (Throwable failure) {
            modPresent = true;
            markUnavailable("mod presence probe failed: " + failure.getMessage(), failure);
            return;
        }
        if (!loaded) {
            lastLoggedSummary = "absent";
            lastLoggedOptionalSummary = null;
            return;
        }

        modPresent = true;
        Object apiInstance;
        try {
            apiInstance = apiInstanceProvider.get();
        } catch (Throwable failure) {
            markUnavailable("IrisApi.getInstance() failed", failure);
            return;
        }
        if (apiInstance == null) {
            markUnavailable("IrisApi.getInstance() returned null", null);
            return;
        }

        Class<?> apiClass = apiInstance.getClass();
        if (!apiClass.isInterface()) {
            try {
                Class<?> declared = Class.forName(IRIS_API_CLASS);
                if (declared.isInstance(apiInstance)) apiClass = declared;
            } catch (Throwable ignored) {
                // 测试替身或精简环境中可能不存在完整的 API 接口类，直接回退到实例类。
            }
        }

        var lookup = MethodHandles.publicLookup();
        var boolType = MethodType.methodType(boolean.class);
        var intType = MethodType.methodType(int.class);

        try {
            shaderPackInUse = lookup.findVirtual(apiClass, "isShaderPackInUse", boolType)
                    .bindTo(apiInstance).asType(boolType);
        } catch (Throwable failure) {
            markUnavailable("missing or invalid isShaderPackInUse()", failure);
            return;
        }

        List<String> missingOptional = new ArrayList<>();
        try {
            renderingShadowPass = lookup.findVirtual(apiClass, "isRenderingShadowPass", boolType)
                    .bindTo(apiInstance).asType(boolType);
        } catch (Throwable failure) {
            renderingShadowPass = null;
            missingOptional.add("isRenderingShadowPass");
        }

        try {
            reverseZDuringShaders = lookup.findVirtual(apiClass, "isReverseZDuringShaders", boolType)
                    .bindTo(apiInstance).asType(boolType);
        } catch (Throwable failure) {
            reverseZDuringShaders = null;
            missingOptional.add("isReverseZDuringShaders");
        }

        try {
            var revisionHandle = lookup.findVirtual(apiClass, "getMinorApiRevision", intType)
                    .bindTo(apiInstance).asType(intType);
            minorApiRevision = (int) revisionHandle.invokeExact();
        } catch (Throwable failure) {
            minorApiRevision = -1;
            missingOptional.add("getMinorApiRevision");
        }

        String optionalSummary = String.join(",", missingOptional);
        if (!optionalSummary.equals(lastLoggedOptionalSummary)) {
            lastLoggedOptionalSummary = optionalSummary;
            if (!missingOptional.isEmpty()) {
                ModLog.warn("Compat: Optional Iris probes unavailable (" + optionalSummary
                        + "); using conservative defaults.");
            }
        }

        coreAvailable = true;
        String summary = "available:" + minorApiRevision;
        if (!summary.equals(lastLoggedSummary)) {
            lastLoggedSummary = summary;
            ModLog.info("Compat: Iris detected (IrisApi v0."
                    + (minorApiRevision >= 0 ? minorApiRevision : "?")
                    + "); Phase 1 coexistence bridge enabled.");
        }
    }

    private static void markUnavailable(String reason, Throwable failure) {
        coreAvailable = false;
        unavailableReason = reason;
        shaderPackInUse = null;
        renderingShadowPass = null;
        reverseZDuringShaders = null;
        String summary = "unavailable:" + reason;
        if (!summary.equals(lastLoggedSummary)) {
            lastLoggedSummary = summary;
            if (failure != null) {
                ModLog.warn("Compat: Iris detected but unavailable (" + reason + "); yielding LOD.", failure);
            } else {
                ModLog.warn("Compat: Iris detected but unavailable (" + reason + "); yielding LOD.");
            }
        }
    }

    /** 在世界切换或管线重载后重新探测一次 Iris API 状态。 */
    public static void refresh() {
        init();
    }

    /** 仅用于离线测试注入探测替身并重新初始化。 */
    static void reinitializeForTest(BooleanSupplier modLoaded, Supplier<Object> apiProvider) {
        modLoadedProbe = modLoaded;
        apiInstanceProvider = apiProvider;
        init();
    }

    static void resetForDefaultEnvironment() {
        modLoadedProbe = () -> RuntimeEnvironment.modLoaded(IRIS_MOD_ID);
        apiInstanceProvider = IrisCompat::loadDefaultApiInstance;
        init();
    }

    public static Status status() {
        if (!modPresent) return Status.ABSENT;
        if (!coreAvailable || shaderPackInUse == null) return Status.UNAVAILABLE;
        try {
            return (boolean) shaderPackInUse.invokeExact() ? Status.ACTIVE : Status.INACTIVE;
        } catch (Throwable failure) {
            markUnavailable("isShaderPackInUse() threw " + failure.getClass().getSimpleName(), failure);
            return Status.UNAVAILABLE;
        }
    }

    /** 光影开启或 Iris 核心状态不可用时，均让出远景提交与宿主通道干预。 */
    public static boolean shouldYieldLod() {
        var current = status();
        return current == Status.ACTIVE || current == Status.UNAVAILABLE;
    }

    public static boolean isLoaded() {
        return modPresent;
    }

    public static boolean isShaderPackInUse() {
        return status() == Status.ACTIVE;
    }

    public static boolean isRenderingShadowPass() {
        if (!modPresent || renderingShadowPass == null) return false;
        try {
            return (boolean) renderingShadowPass.invokeExact();
        } catch (Throwable failure) {
            renderingShadowPass = null;
            if (!shadowPassWarned) {
                shadowPassWarned = true;
                ModLog.warn("Compat: IrisApi.isRenderingShadowPass() failed; disabling shadow-pass probe.", failure);
            }
            return false;
        }
    }

    public static boolean isReverseZDuringShaders() {
        if (!modPresent || reverseZDuringShaders == null || status() != Status.ACTIVE) return false;
        try {
            return (boolean) reverseZDuringShaders.invokeExact();
        } catch (Throwable failure) {
            reverseZDuringShaders = null;
            if (!reverseZWarned) {
                reverseZWarned = true;
                ModLog.warn("Compat: IrisApi.isReverseZDuringShaders() failed; disabling reverse-Z probe.", failure);
            }
            return false;
        }
    }

    public static int minorApiRevision() {
        return minorApiRevision;
    }

    public static String debugStatus() {
        String rev = minorApiRevision >= 0 ? Integer.toString(minorApiRevision) : "?";
        return switch (status()) {
            case ABSENT -> "not loaded";
            case INACTIVE -> "loaded (v0." + rev + ", shaders OFF)";
            case ACTIVE -> "loaded (v0." + rev + ", shaders ON, LOD yielded)";
            case UNAVAILABLE -> "unavailable ("
                    + (unavailableReason == null ? "unknown error" : unavailableReason)
                    + ", LOD yielded)";
        };
    }

    private IrisCompat() {}
}
