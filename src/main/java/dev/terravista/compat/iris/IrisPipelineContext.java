package dev.terravista.compat.iris;

import com.google.common.collect.ImmutableSet;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.render.gpu.GraphicsPipeline;
import dev.terravista.render.gpu.IrisOpaqueRenderer;
import dev.terravista.render.gpu.StagedFrameContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.buffer.FrameUniforms;
import static org.lwjgl.vulkan.VK10.*;

/** 绑定到单个 IrisRenderingPipeline 实例的上下文、两张独立 Voxy 深度与阶段计数。 */
public final class IrisPipelineContext {
    public enum PlaceholderDepthState { UNALLOCATED, CLEAN, DIRTY }

    private final long generation;
    private final ProgramSet programSet;
    private final VoxyPatchSpec.ParseResult patch;
    private final boolean dhActive;
    private final boolean voxyMacroActive;
    private final RenderTargets renderTargets;
    private final ImmutableSet<Integer> flippedAfterPrepare;
    private final ImmutableSet<Integer> flippedAfterTranslucent;
    private final StagedFrameContext stagedFrame = new StagedFrameContext();

    private GpuTexture opaqueDepthTex;
    private GpuTextureView opaqueDepthView;
    private GpuTexture transDepthTex;
    private GpuTextureView transDepthView;
    private GpuFormat depthFormat;
    private int depthWidth;
    private int depthHeight;
    private double lastClearDepth = Double.NaN;
    private PlaceholderDepthState depthState = PlaceholderDepthState.UNALLOCATED;

    private long frameCounter;
    private long beforeDeferredHits;
    private long opaqueRecordedHits;
    private long afterDeferredHits;
    private long translucentRecordedHits;
    private long beforeCompositeHits;
    private long placeholderClearHits;
    private long placeholderAllocCount;
    private long depthExportCount;
    private String lastTelemetryDim = "";
    private int lastTelemetryWidth = -1;
    private int lastTelemetryHeight = -1;
    private boolean lastTelemetryRecorded;
    private boolean hasTelemetryBaseline;
    private boolean opaqueBridgeFailed;
    private boolean translucentBridgeFailed;
    private boolean capabilityWarningLogged;
    private long lastBeginFrameId;
    private List<IrisOpaqueRenderer.UniformField> cachedFrameUniformFields;
    private Set<String> cachedRequestedUniforms;
    private GraphicsPipeline.BlendAttachment[] cachedTranslucentBlends;
    private GpuTextureView[] cachedOpaqueTargets;
    private GpuTextureView[] cachedTranslucentTargets;
    private final List<IrisOpaqueRenderer.SsboBinding> reusableSsbos = new ArrayList<>(4);
    private final List<IrisOpaqueRenderer.SamplerBinding> reusableSamplers = new ArrayList<>(8);
    private int cachedTranslucentLayoutHash;
    private boolean hasTranslucentLayoutHash;
    private boolean closed;

    public IrisPipelineContext(
            long generation,
            ProgramSet programSet,
            VoxyPatchSpec.ParseResult patch,
            boolean dhActive,
            boolean voxyMacroActive,
            RenderTargets renderTargets,
            ImmutableSet<Integer> flippedAfterPrepare,
            ImmutableSet<Integer> flippedAfterTranslucent) {
        this.generation = generation;
        this.programSet = programSet;
        this.patch = patch;
        this.dhActive = dhActive;
        this.voxyMacroActive = voxyMacroActive;
        this.renderTargets = renderTargets;
        this.flippedAfterPrepare = flippedAfterPrepare;
        this.flippedAfterTranslucent = flippedAfterTranslucent;
    }

    public long generation() { return generation; }
    public ProgramSet programSet() { return programSet; }
    public VoxyPatchSpec.ParseResult patch() { return patch; }
    public boolean dhActive() { return dhActive; }
    public boolean voxyMacroActive() { return voxyMacroActive; }
    public boolean needsPlaceholderDepth() { return voxyMacroActive && !dhActive; }
    public RenderTargets renderTargets() { return renderTargets; }
    public ImmutableSet<Integer> flippedAfterPrepare() { return flippedAfterPrepare; }
    public ImmutableSet<Integer> flippedAfterTranslucent() { return flippedAfterTranslucent; }
    public StagedFrameContext stagedFrame() { return stagedFrame; }
    public long nextFrameIndex() { return ++frameCounter; }
    public long beforeDeferredHits() { return beforeDeferredHits; }
    public long opaqueRecordedHits() { return opaqueRecordedHits; }
    public long afterDeferredHits() { return afterDeferredHits; }
    public long translucentRecordedHits() { return translucentRecordedHits; }
    public long beforeCompositeHits() { return beforeCompositeHits; }
    public void recordBeforeDeferredHit() { beforeDeferredHits++; }
    public void recordOpaqueRecordedHit() { opaqueRecordedHits++; }
    public void recordAfterDeferredHit() { afterDeferredHits++; }
    public void recordTranslucentRecordedHit() { translucentRecordedHits++; }
    public void recordBeforeCompositeHit() { beforeCompositeHits++; }
    public void recordDepthExport() { depthExportCount++; }
    public long depthExportCount() { return depthExportCount; }
    public long placeholderClearHits() { return placeholderClearHits; }
    public long placeholderAllocCount() { return placeholderAllocCount; }
    public boolean opaqueBridgeFailed() { return opaqueBridgeFailed; }
    public void markOpaqueBridgeFailed() { opaqueBridgeFailed = true; }
    public boolean translucentBridgeFailed() { return translucentBridgeFailed; }
    public void markTranslucentBridgeFailed() { translucentBridgeFailed = true; }
    public boolean capabilityWarningLogged() { return capabilityWarningLogged; }
    public void markCapabilityWarningLogged() { capabilityWarningLogged = true; }
    public long lastBeginFrameId() { return lastBeginFrameId; }
    public long nextBeginFrameId() { return ++lastBeginFrameId; }

    public GpuTextureView[] opaqueColorTargets(int count) {
        if (cachedOpaqueTargets == null || cachedOpaqueTargets.length != count) {
            cachedOpaqueTargets = new GpuTextureView[count];
        }
        return cachedOpaqueTargets;
    }

    public GpuTextureView[] translucentColorTargets(int count) {
        if (cachedTranslucentTargets == null || cachedTranslucentTargets.length != count) {
            cachedTranslucentTargets = new GpuTextureView[count];
        }
        return cachedTranslucentTargets;
    }

    public List<IrisOpaqueRenderer.SsboBinding> reusableSsbos() { return reusableSsbos; }
    public List<IrisOpaqueRenderer.SamplerBinding> reusableSamplers() { return reusableSamplers; }

    public Set<String> requestedUniforms() {
        if (cachedRequestedUniforms != null) return cachedRequestedUniforms;
        if (patch == null || !patch.valid()) {
            cachedRequestedUniforms = Set.of();
        } else {
            cachedRequestedUniforms = Set.copyOf(patch.spec().uniforms());
        }
        return cachedRequestedUniforms;
    }

    public GraphicsPipeline.BlendAttachment[] translucentBlends() {
        if (cachedTranslucentBlends != null) return cachedTranslucentBlends;
        if (patch == null || !patch.valid()) return new GraphicsPipeline.BlendAttachment[0];
        var buffers = patch.spec().translucentDrawBuffers();
        var rules = patch.spec().blending();
        var defaultRule = rules.get(-1);
        var blends = new GraphicsPipeline.BlendAttachment[buffers.size()];
        for (int i = 0; i < buffers.size(); i++) {
            blends[i] = toBlendAttachment(rules.getOrDefault(i, defaultRule));
        }
        cachedTranslucentBlends = blends;
        return cachedTranslucentBlends;
    }

    public int translucentLayoutHash(List<IrisOpaqueRenderer.UniformField> fields) {
        if (hasTranslucentLayoutHash) return cachedTranslucentLayoutHash;
        int h = Objects.hash(
                patch != null && patch.valid() ? patch.spec().ssbos() : null,
                patch != null && patch.valid() ? patch.spec().samplers() : null,
                requestedUniforms(),
                fields);
        cachedTranslucentLayoutHash = h;
        hasTranslucentLayoutHash = true;
        return h;
    }

    private static GraphicsPipeline.BlendAttachment toBlendAttachment(VoxyPatchSpec.BlendRule rule) {
        if (rule == null) {
            return new GraphicsPipeline.BlendAttachment(
                    true, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
        }
        if (rule.disabled()) {
            return new GraphicsPipeline.BlendAttachment(false, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO);
        }
        return new GraphicsPipeline.BlendAttachment(
                true,
                vkBlendFactor(rule.srcRgb()),
                vkBlendFactor(rule.dstRgb()),
                vkBlendFactor(rule.srcAlpha()),
                vkBlendFactor(rule.dstAlpha()));
    }

    private static int vkBlendFactor(String factor) {
        return switch (factor) {
            case "ZERO" -> VK_BLEND_FACTOR_ZERO;
            case "ONE" -> VK_BLEND_FACTOR_ONE;
            case "SRC_COLOR" -> VK_BLEND_FACTOR_SRC_COLOR;
            case "ONE_MINUS_SRC_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case "DST_COLOR" -> VK_BLEND_FACTOR_DST_COLOR;
            case "ONE_MINUS_DST_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case "SRC_ALPHA" -> VK_BLEND_FACTOR_SRC_ALPHA;
            case "ONE_MINUS_SRC_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case "DST_ALPHA" -> VK_BLEND_FACTOR_DST_ALPHA;
            case "ONE_MINUS_DST_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case "CONSTANT_COLOR" -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case "ONE_MINUS_CONSTANT_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            case "CONSTANT_ALPHA" -> VK_BLEND_FACTOR_CONSTANT_ALPHA;
            case "ONE_MINUS_CONSTANT_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
            case "SRC_ALPHA_SATURATE" -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            default -> VK_BLEND_FACTOR_ONE;
        };
    }

    public List<IrisOpaqueRenderer.UniformField> frameUniformFields(FrameUniforms frameUniforms) {
        if (cachedFrameUniformFields != null) return cachedFrameUniformFields;
        if (frameUniforms == null) return List.of();
        cachedFrameUniformFields = frameUniforms.getLayout().uniforms().entrySet().stream()
                .sorted(Comparator.comparingInt(e -> e.getValue().offset()))
                .map(e -> new IrisOpaqueRenderer.UniformField(
                        e.getKey(), e.getValue().type().glsl(), e.getValue().offset()))
                .toList();
        return cachedFrameUniformFields;
    }
    public boolean shouldLogTelemetry(String dim, int width, int height, boolean recorded, long frame) {
        boolean changed = !hasTelemetryBaseline
                || width != lastTelemetryWidth
                || height != lastTelemetryHeight
                || recorded != lastTelemetryRecorded
                || !Objects.equals(dim, lastTelemetryDim);
        if (changed) {
            hasTelemetryBaseline = true;
            lastTelemetryDim = dim != null ? dim : "";
            lastTelemetryWidth = width;
            lastTelemetryHeight = height;
            lastTelemetryRecorded = recorded;
            return true;
        }
        return frame % 300L == 0L;
    }

    public boolean needsDepthRefresh(RenderTargets targets) {
        if (closed || targets == null || !needsPlaceholderDepth()) return false;
        var depth = targets.getDepthTexture();
        if (depth == null) return false;
        int w = depth.getWidth(0);
        int h = depth.getHeight(0);
        if (w <= 0 || h <= 0) return false;
        if (opaqueDepthTex == null || depthWidth != w || depthHeight != h || depthFormat != depth.getFormat()) {
            return true;
        }
        double clearDepth = IrisDepthParameters.current().clearDepth();
        return Double.compare(lastClearDepth, clearDepth) != 0;
    }

    public void ensurePlaceholderDepth(RenderTargets targets) {
        if (closed || targets == null || !needsPlaceholderDepth()) return;
        var depth = targets.getDepthTexture();
        if (depth == null) return;
        int w = depth.getWidth(0);
        int h = depth.getHeight(0);
        if (w <= 0 || h <= 0) return;
        var format = depth.getFormat();
        double clearDepth = IrisDepthParameters.current().clearDepth();
        if (opaqueDepthTex != null && depthWidth == w && depthHeight == h && depthFormat == format) {
            if (Double.compare(lastClearDepth, clearDepth) != 0) {
                depthState = PlaceholderDepthState.DIRTY;
                clearPlaceholderDepthIfDirty();
            }
            return;
        }
        releasePlaceholderDepth();
        var device = RenderSystem.getDevice();
        int usage = GpuTexture.USAGE_RENDER_ATTACHMENT
                | GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_COPY_SRC
                | GpuTexture.USAGE_COPY_DST;
        opaqueDepthTex = device.createTexture("TerraVista Voxy Depth Opaque", usage, format, w, h, 1, 1);
        opaqueDepthView = device.createTextureView(opaqueDepthTex, 0, 1);
        transDepthTex = device.createTexture("TerraVista Voxy Depth Trans", usage, format, w, h, 1, 1);
        transDepthView = device.createTextureView(transDepthTex, 0, 1);
        depthFormat = format;
        depthWidth = w;
        depthHeight = h;
        depthState = PlaceholderDepthState.DIRTY;
        placeholderAllocCount++;
        clearPlaceholderDepthIfDirty();
        var depthParams = IrisDepthParameters.current();
        ModLog.info("Compat: Allocated Voxy placeholder depth textures (gen=" + generation
                + ", size=" + w + "x" + h
                + ", deviceReverseZ=" + depthParams.deviceReverseZ()
                + ", exportedReverseZ=" + depthParams.exportedReverseZ()
                + ", near=" + depthParams.nearPlane()
                + ", far=" + depthParams.farPlane() + ")");
    }

    public void markPlaceholderDepthDirty() {
        if (depthState != PlaceholderDepthState.UNALLOCATED) {
            depthState = PlaceholderDepthState.DIRTY;
        }
    }

    public void clearPlaceholderDepthIfDirty() {
        if (closed || opaqueDepthTex == null || transDepthTex == null) return;
        double clearDepth = IrisDepthParameters.current().clearDepth();
        if (depthState == PlaceholderDepthState.CLEAN && Double.compare(lastClearDepth, clearDepth) == 0) {
            return;
        }
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.clearDepthTexture(opaqueDepthTex, clearDepth);
        encoder.clearDepthTexture(transDepthTex, clearDepth);
        lastClearDepth = clearDepth;
        depthState = PlaceholderDepthState.CLEAN;
        placeholderClearHits++;
    }

    public void clearPlaceholderDepth() {
        markPlaceholderDepthDirty();
        clearPlaceholderDepthIfDirty();
    }

    public GpuTextureView opaqueDepthView(RenderTargets fallback) {
        if (!closed && opaqueDepthView != null) return opaqueDepthView;
        return fallback != null ? fallback.getDepthTextureView(1) : null;
    }

    public GpuTextureView transDepthView(RenderTargets fallback) {
        if (!closed && transDepthView != null) return transDepthView;
        return fallback != null ? fallback.getDepthTextureView(1) : null;
    }

    public void releasePlaceholderDepth() {
        if (opaqueDepthView != null) { opaqueDepthView.close(); opaqueDepthView = null; }
        if (opaqueDepthTex != null) { opaqueDepthTex.close(); opaqueDepthTex = null; }
        if (transDepthView != null) { transDepthView.close(); transDepthView = null; }
        if (transDepthTex != null) { transDepthTex.close(); transDepthTex = null; }
        depthFormat = null;
        depthWidth = 0;
        depthHeight = 0;
        lastClearDepth = Double.NaN;
        depthState = PlaceholderDepthState.UNALLOCATED;
    }

    public void close() {
        if (closed) return;
        closed = true;
        if (stagedFrame.isOpen()) {
            stagedFrame.cancel();
        }
        releasePlaceholderDepth();
        ModLog.info("Compat: Iris pipeline context closed (gen=" + generation
                + ", hits={beforeDeferred=" + beforeDeferredHits
                + ", opaqueRecorded=" + opaqueRecordedHits
                + ", afterDeferred=" + afterDeferredHits
                + ", translucentRecorded=" + translucentRecordedHits
                + ", beforeComposite=" + beforeCompositeHits
                + ", depthExports=" + depthExportCount
                + ", placeholderClears=" + placeholderClearHits
                + ", placeholderAllocs=" + placeholderAllocCount + "})");
    }
}
