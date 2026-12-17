package dev.terravista.render.gpu;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.render.DepthConvention;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import static dev.terravista.render.gpu.VulkanCalls.check;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;

/** 管理 Iris Voxy 不透明/半透明 MRT 管线与深度导出管线的按需编译、缓存和释放。 */
public final class IrisOpaqueRenderer {
    private static final Set<String> DEPTH_SAMPLERS = Set.of(
            "depthtex0", "depthtex1", "depthtex2", "vxDepthTexOpaque", "vxDepthTexTrans");

    public record UniformField(String name, String glslType, int offset) {}

    public record SsboBinding(int irisIndex, String glslBody, long vkBuffer, long offset, long size) {}

    public record SamplerBinding(String name, long imageView, boolean linear, boolean repeat) {}

    public record TranslucentFrame(
            long pipelineGeneration,
            int layoutHash,
            GpuTextureView[] colorTargets,
            GraphicsPipeline.BlendAttachment[] blends,
            String glslSource,
            Set<String> requestedUniforms,
            List<UniformField> frameUniformFields,
            long frameUniformBuffer,
            long frameUniformOffset,
            long frameUniformSize,
            List<SsboBinding> ssbos,
            List<SamplerBinding> samplers) {}

    private final FrameCommands commands;
    private final DepthConvention convention;
    private final long depthSampler;
    private final long linearClampSampler;
    private final long linearRepeatSampler;
    private final GpuBuffer extraUniforms;

    private DevicePipeline opaquePipeline;
    private long cachedOpaqueGeneration = -1L;
    private int[] cachedColorFormats;
    private int cachedDepthFormat = -1;

    private DevicePipeline translucentPipeline;
    private long cachedTranslucentGeneration = -1L;
    private int cachedTranslucentLayoutHash;
    private int[] cachedTranslucentColorFormats;
    private GraphicsPipeline.BlendAttachment[] cachedTranslucentBlends;
    private int cachedTranslucentDepthFormat = -1;
    private int[] cachedTranslucentSamplerIndices;
    private int[] cachedTranslucentSamplerBindings;

    private DevicePipeline depthCopyPipeline;
    private int cachedExportDepthFormat = -1;

    public IrisOpaqueRenderer(FrameCommands commands, DepthConvention convention) {
        this.commands = commands;
        this.convention = convention;
        long nearest = 0L, linearClamp = 0L, linearRepeat = 0L;
        try {
            nearest = createSampler(commands, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            linearClamp = createSampler(commands, VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            linearRepeat = createSampler(commands, VK_FILTER_LINEAR, VK_SAMPLER_MIPMAP_MODE_LINEAR, VK_SAMPLER_ADDRESS_MODE_REPEAT);
            depthSampler = nearest;
            linearClampSampler = linearClamp;
            linearRepeatSampler = linearRepeat;
            extraUniforms = new GpuBuffer(commands, 4096);
            extraUniforms.zero();
        } catch (RuntimeException | Error failure) {
            if (linearRepeat != 0L) vkDestroySampler(commands.device().device, linearRepeat, null);
            if (linearClamp != 0L) vkDestroySampler(commands.device().device, linearClamp, null);
            if (nearest != 0L) vkDestroySampler(commands.device().device, nearest, null);
            throw failure;
        }
    }

    private static long createSampler(FrameCommands commands, int filter, int mipmapMode, int addressMode) {
        try (var stack = stackPush()) {
            var create = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(filter)
                    .minFilter(filter)
                    .mipmapMode(mipmapMode)
                    .addressModeU(addressMode)
                    .addressModeV(addressMode)
                    .addressModeW(addressMode);
            var handle = stack.mallocLong(1);
            check(vkCreateSampler(commands.device().device, create, null, handle), "vkCreateSampler(irisVoxy)");
            return handle.get(0);
        }
    }

    public GpuBuffer extraUniforms() {
        return extraUniforms;
    }

    public static String buildOpaqueVertexSource(DepthConvention convention, float up, float down, float north, float east) {
        return ShaderVariants.load(ShaderProgram.IRIS_OPAQUE_VERTEX, ShaderVariants.defines().depth(convention)
                .define("NO_SHADE_FACE_TINT", up).define("UP_FACE_TINT", up)
                .define("DOWN_FACE_TINT", down).define("Z_AXIS_FACE_TINT", north)
                .define("X_AXIS_FACE_TINT", east).build());
    }

    public static String buildOpaqueFragmentSource(
            DepthConvention convention, boolean sampleMaskDiscard, String opaqueGlslSource) {
        return buildOpaqueFragmentSource(convention, sampleMaskDiscard, opaqueGlslSource, null);
    }

    private static String buildOpaqueFragmentSource(
            DepthConvention convention, boolean sampleMaskDiscard, String opaqueGlslSource, Set<String> fallbackNames) {
        String base = ShaderVariants.load(ShaderProgram.IRIS_OPAQUE_FRAGMENT, ShaderVariants.defines().depth(convention)
                .when("TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD", sampleMaskDiscard).build());
        String sanitized = wrapStandaloneUniforms(
                stripVersionDirective(opaqueGlslSource), Set.of(), Set.of(), 2, fallbackNames);
        return base.replace("// __VOXY_OPAQUE_PATCH__", sanitized);
    }

    public static String buildTranslucentFragmentSource(
            DepthConvention convention,
            boolean sampleMaskDiscard,
            String translucentGlslSource,
            Set<String> requestedUniforms,
            List<UniformField> frameUniformFields,
            List<SsboBinding> ssbos,
            List<SamplerBinding> samplers) {
        return buildTranslucentFragmentSource(
                convention, sampleMaskDiscard, translucentGlslSource, requestedUniforms,
                frameUniformFields, ssbos, samplers, null);
    }

    private static String buildTranslucentFragmentSource(
            DepthConvention convention,
            boolean sampleMaskDiscard,
            String translucentGlslSource,
            Set<String> requestedUniforms,
            List<UniformField> frameUniformFields,
            List<SsboBinding> ssbos,
            List<SamplerBinding> samplers,
            Set<String> fallbackNames) {
        String base = ShaderVariants.load(ShaderProgram.IRIS_OPAQUE_FRAGMENT, ShaderVariants.defines().depth(convention)
                .when("TERRAVISTA_VULKAN_SAMPLE_MASK_DISCARD", sampleMaskDiscard)
                .when("TRANSLUCENT", true).build());

        String stripped = stripVersionDirective(translucentGlslSource);
        Set<String> neededUniforms = new HashSet<>();
        if (requestedUniforms != null) {
            neededUniforms.addAll(requestedUniforms);
        }
        collectDeclaredUniformNames(stripped, neededUniforms);

        Set<String> frameUniformNames = new HashSet<>();
        StringBuilder header = new StringBuilder();
        if (frameUniformFields != null && !frameUniformFields.isEmpty()) {
            StringBuilder fieldsBody = new StringBuilder();
            for (UniformField f : frameUniformFields) {
                if (!neededUniforms.contains(f.name())) continue;
                frameUniformNames.add(f.name());
                fieldsBody.append("    layout(offset = ").append(f.offset()).append(") ")
                        .append(f.glslType()).append(' ').append(f.name()).append(";\n");
            }
            if (!fieldsBody.isEmpty()) {
                header.append("layout(std140, binding = 2) uniform IrisFrameUniforms {\n")
                        .append(fieldsBody)
                        .append("};\n");
            }
        }

        int nextBinding = 7;
        if (ssbos != null) {
            for (SsboBinding ssbo : ssbos) {
                nextBinding = nextFreeBinding(nextBinding);
                header.append("layout(std430, binding = ").append(nextBinding++)
                        .append(") buffer IrisVoxySsbo_").append(ssbo.irisIndex()).append(' ')
                        .append(normalizeSsboBody(ssbo.glslBody())).append(";\n");
            }
        }

        Set<String> declaredSamplers = new HashSet<>();
        if (samplers != null) {
            for (SamplerBinding sampler : samplers) {
                if (declaredSamplers.add(sampler.name())) {
                    nextBinding = nextFreeBinding(nextBinding);
                    header.append("layout(binding = ").append(nextBinding++)
                            .append(") uniform sampler2D ").append(sampler.name()).append(";\n");
                }
            }
        }

        String sanitized = wrapStandaloneUniforms(stripped, frameUniformNames, declaredSamplers, 6, fallbackNames);
        if (convention.reverseZ()) {
            sanitized = invertDepthReads(sanitized);
        }
        sanitized = renameVulkanReservedIdentifiers(sanitized);
        return base.replace("// __VOXY_OPAQUE_PATCH__", header + sanitized);
    }

    private static int nextFreeBinding(int candidate) {
        while (candidate == 8 || candidate == 9 || candidate == 10) {
            candidate++;
        }
        return candidate;
    }

    private static String normalizeSsboBody(String rawBody) {
        String trimmed = rawBody == null ? "" : rawBody.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (!trimmed.startsWith("{")) {
            trimmed = "{\n" + trimmed + "\n}";
        }
        return trimmed;
    }

    private static String stripVersionDirective(String source) {
        if (source == null || source.isEmpty()) return "";
        StringBuilder out = new StringBuilder(source.length());
        for (String line : source.split("\n", -1)) {
            if (line.trim().startsWith("#version ")) continue;
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static String wrapStandaloneUniforms(
            String source,
            Set<String> skipUniformNames,
            Set<String> skipSamplerNames,
            int extraUniformBinding,
            Set<String> fallbackNamesOut) {
        if (source == null || source.isEmpty()) return "";
        StringBuilder body = new StringBuilder(source.length());
        StringBuilder uboMembers = new StringBuilder();
        Set<String> declared = new LinkedHashSet<>();

        int n = source.length();
        int braceDepth = 0;
        int stmtStart = 0;
        boolean sawBraceInStmt = false;
        boolean atLineStart = true;

        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i + 2);
                i = end < 0 ? n : end;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                atLineStart = false;
                continue;
            }
            if (atLineStart && c == '#' && braceDepth == 0) {
                body.append(source, stmtStart, i);
                int lineEnd = skipPreprocessorDirective(source, i);
                body.append(source, i, lineEnd);
                stmtStart = lineEnd;
                sawBraceInStmt = false;
                i = lineEnd;
                atLineStart = true;
                continue;
            }
            if (c == '\n') {
                atLineStart = true;
                i++;
                continue;
            }
            if (c != ' ' && c != '\t' && c != '\r') {
                atLineStart = false;
            }
            if (c == '{') {
                if (braceDepth == 0) sawBraceInStmt = true;
                braceDepth++;
            } else if (c == '}') {
                if (braceDepth > 0) braceDepth--;
                if (braceDepth == 0) {
                    body.append(source, stmtStart, i + 1);
                    stmtStart = i + 1;
                    sawBraceInStmt = false;
                }
            } else if (c == ';' && braceDepth == 0) {
                String stmt = source.substring(stmtStart, i + 1);
                if (!sawBraceInStmt && tryExtractUniform(stmt, skipUniformNames, skipSamplerNames, declared, uboMembers)) {
                    for (int k = 0; k < stmt.length(); k++) {
                        if (stmt.charAt(k) == '\n') body.append('\n');
                    }
                } else {
                    body.append(stmt);
                }
                stmtStart = i + 1;
                sawBraceInStmt = false;
            }
            i++;
        }
        if (stmtStart < n) {
            body.append(source, stmtStart, n);
        }
        if (uboMembers.isEmpty()) {
            return body.toString();
        }
        if (fallbackNamesOut != null) {
            fallbackNamesOut.addAll(declared);
        }
        return "layout(std140, binding = " + extraUniformBinding + ") uniform IrisVoxyExtraUniforms {\n"
                + uboMembers
                + "};\n"
                + body;
    }

    private static void collectDeclaredUniformNames(String source, Set<String> out) {
        if (source == null || source.isEmpty()) return;
        int n = source.length();
        int braceDepth = 0;
        int stmtStart = 0;
        boolean sawBraceInStmt = false;
        boolean atLineStart = true;

        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i + 2);
                i = end < 0 ? n : end;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                atLineStart = false;
                continue;
            }
            if (atLineStart && c == '#' && braceDepth == 0) {
                int lineEnd = skipPreprocessorDirective(source, i);
                stmtStart = lineEnd;
                sawBraceInStmt = false;
                i = lineEnd;
                atLineStart = true;
                continue;
            }
            if (c == '\n') {
                atLineStart = true;
                i++;
                continue;
            }
            if (c != ' ' && c != '\t' && c != '\r') {
                atLineStart = false;
            }
            if (c == '{') {
                if (braceDepth == 0) sawBraceInStmt = true;
                braceDepth++;
            } else if (c == '}') {
                if (braceDepth > 0) braceDepth--;
                if (braceDepth == 0) {
                    stmtStart = i + 1;
                    sawBraceInStmt = false;
                }
            } else if (c == ';' && braceDepth == 0) {
                if (!sawBraceInStmt) {
                    String stmt = source.substring(stmtStart, i + 1);
                    tryExtractUniform(stmt, Set.of(), Set.of(), out, new StringBuilder());
                }
                stmtStart = i + 1;
                sawBraceInStmt = false;
            }
            i++;
        }
    }

    private static String renameVulkanReservedIdentifiers(String source) {
        if (source == null || source.isEmpty()) return "";
        StringBuilder out = new StringBuilder(source.length() + 32);
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i + 2);
                int stop = end < 0 ? n : end;
                out.append(source, i, stop);
                i = stop;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                out.append(source, i, stop);
                i = stop;
                continue;
            }
            if ((i == 0 || !isIdentChar(source.charAt(i - 1)))
                    && source.startsWith("sampler", i)
                    && (i + 7 >= n || !isIdentChar(source.charAt(i + 7)))) {
                out.append("tv_voxy_sampler");
                i += 7;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int skipPreprocessorDirective(String source, int start) {
        int n = source.length();
        int i = start;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '\n') {
                int prev = i - 1;
                while (prev >= start && source.charAt(prev) == '\r') prev--;
                if (prev >= start && source.charAt(prev) == '\\') {
                    i++;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return n;
    }

    private static boolean tryExtractUniform(
            String stmt,
            Set<String> skipUniformNames,
            Set<String> skipSamplerNames,
            Set<String> declared,
            StringBuilder uboMembers) {
        String cleaned = stripCommentsAndCollapseWhitespace(stmt);
        if (cleaned.isEmpty()) return false;

        int uniformIdx = findKeyword(cleaned, "uniform");
        if (uniformIdx < 0) return false;

        String prefix = cleaned.substring(0, uniformIdx).trim();
        if (!prefix.isEmpty() && !prefix.startsWith("layout")) return false;

        int semiIdx = cleaned.lastIndexOf(';');
        if (semiIdx <= uniformIdx + 7) return false;

        String rest = cleaned.substring(uniformIdx + 7, semiIdx).trim();
        if (rest.startsWith("lowp ")) rest = rest.substring(5).trim();
        else if (rest.startsWith("mediump ")) rest = rest.substring(8).trim();
        else if (rest.startsWith("highp ")) rest = rest.substring(6).trim();

        int spaceIdx = rest.indexOf(' ');
        if (spaceIdx <= 0) return false;
        String type = rest.substring(0, spaceIdx).trim();
        String declList = rest.substring(spaceIdx + 1).trim();
        if (declList.isEmpty()) return false;

        if (isOpaqueUniformType(type)) {
            if (skipSamplerNames.isEmpty()) return false;
            for (String rawDecl : splitTopLevelCommas(declList)) {
                String decl = stripInitializer(rawDecl).trim();
                int bracketIdx = decl.indexOf('[');
                String varName = (bracketIdx >= 0 ? decl.substring(0, bracketIdx) : decl).trim();
                if (skipSamplerNames.contains(varName)) {
                    return true;
                }
            }
            return false;
        }

        for (String rawDecl : splitTopLevelCommas(declList)) {
            String decl = stripInitializer(rawDecl).trim();
            if (decl.isEmpty()) continue;
            int bracketIdx = decl.indexOf('[');
            String varName = (bracketIdx >= 0 ? decl.substring(0, bracketIdx) : decl).trim();
            if (varName.isEmpty() || skipUniformNames.contains(varName)) continue;
            if (declared.add(varName)) {
                uboMembers.append("    ").append(type).append(' ').append(decl).append(";\n");
            }
        }
        return true;
    }

    private static String invertDepthReads(String source) {
        if (source == null || source.isEmpty()) return "";
        StringBuilder out = new StringBuilder(source.length() + 64);
        int n = source.length();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i + 2);
                int stop = end < 0 ? n : end;
                out.append(source, i, stop);
                i = stop;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                out.append(source, i, stop);
                i = stop;
                continue;
            }
            String fn = null;
            if ((i == 0 || !isIdentChar(source.charAt(i - 1)))) {
                if (source.startsWith("texelFetch", i) && i + 10 < n && !isIdentChar(source.charAt(i + 10))) {
                    fn = "texelFetch";
                } else if (source.startsWith("texture", i) && i + 7 < n && !isIdentChar(source.charAt(i + 7))) {
                    fn = "texture";
                }
            }
            if (fn != null) {
                int j = i + fn.length();
                while (j < n && Character.isWhitespace(source.charAt(j))) j++;
                if (j < n && source.charAt(j) == '(') {
                    int argStart = j + 1;
                    while (argStart < n && Character.isWhitespace(source.charAt(argStart))) argStart++;
                    int argEnd = argStart;
                    while (argEnd < n && isIdentChar(source.charAt(argEnd))) argEnd++;
                    String firstArg = source.substring(argStart, argEnd);
                    if (DEPTH_SAMPLERS.contains(firstArg)) {
                        int depth = 1;
                        int k = j + 1;
                        while (k < n && depth > 0) {
                            char ch = source.charAt(k);
                            if (ch == '(') depth++;
                            else if (ch == ')') depth--;
                            k++;
                        }
                        if (depth == 0) {
                            out.append("(vec4(1.0) - ").append(source, i, k).append(')');
                            i = k;
                            continue;
                        }
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String stripCommentsAndCollapseWhitespace(String input) {
        StringBuilder out = new StringBuilder(input.length());
        int n = input.length();
        boolean lastSpace = true;
        int i = 0;
        while (i < n) {
            char c = input.charAt(i);
            if (c == '/' && i + 1 < n && input.charAt(i + 1) == '/') {
                int end = input.indexOf('\n', i + 2);
                i = end < 0 ? n : end + 1;
                if (!lastSpace) {
                    out.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && input.charAt(i + 1) == '*') {
                int end = input.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                if (!lastSpace) {
                    out.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (!lastSpace) {
                    out.append(' ');
                    lastSpace = true;
                }
            } else {
                out.append(c);
                lastSpace = false;
            }
            i++;
        }
        return out.toString().trim();
    }

    private static int findKeyword(String text, String keyword) {
        int from = 0;
        int len = keyword.length();
        while (true) {
            int idx = text.indexOf(keyword, from);
            if (idx < 0) return -1;
            boolean leftOk = idx == 0 || !isIdentChar(text.charAt(idx - 1));
            int after = idx + len;
            boolean rightOk = after == text.length() || !isIdentChar(text.charAt(after));
            if (leftOk && rightOk) return idx;
            from = idx + len;
        }
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean isOpaqueUniformType(String type) {
        return type.startsWith("sampler")
                || type.startsWith("isampler")
                || type.startsWith("usampler")
                || type.startsWith("image")
                || type.startsWith("iimage")
                || type.startsWith("uimage")
                || type.startsWith("texture")
                || type.startsWith("itexture")
                || type.startsWith("utexture")
                || type.startsWith("subpassInput")
                || type.equals("atomic_uint");
    }

    private static List<String> splitTopLevelCommas(String text) {
        var parts = new java.util.ArrayList<String>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(' || c == '[') depth++;
            else if ((c == ')' || c == ']') && depth > 0) depth--;
            else if (c == ',' && depth == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    private static String stripInitializer(String decl) {
        int depth = 0;
        for (int i = 0; i < decl.length(); i++) {
            char c = decl.charAt(i);
            if (c == '(' || c == '[' || c == '{') depth++;
            else if ((c == ')' || c == ']' || c == '}') && depth > 0) depth--;
            else if (c == '=' && depth == 0) {
                return decl.substring(0, i);
            }
        }
        return decl;
    }

    private static boolean formatsMatch(int[] cached, GpuTextureView[] targets) {
        if (cached == null || cached.length != targets.length) return false;
        for (int i = 0; i < targets.length; i++) {
            if (cached[i] != MinecraftFrameAccess.format(targets[i])) return false;
        }
        return true;
    }

    public DevicePipeline ensureOpaquePipeline(
            long pipelineGeneration, VulkanViewTargets view, GpuTextureView[] colorTargets, String opaqueGlslSource) {
        int depthFormat = view.attachments.depthStencil.format;
        if (opaquePipeline != null
                && cachedOpaqueGeneration == pipelineGeneration
                && formatsMatch(cachedColorFormats, colorTargets)
                && cachedDepthFormat == depthFormat) {
            return opaquePipeline;
        }
        int[] formats = new int[colorTargets.length];
        for (int i = 0; i < colorTargets.length; i++) {
            formats[i] = MinecraftFrameAccess.format(colorTargets[i]);
        }
        var lighting = Minecraft.getInstance().level.cardinalLighting();
        String vertex = buildOpaqueVertexSource(
                convention, lighting.up(), lighting.down(), lighting.north(), lighting.east());
        Set<String> fallbackNames = new LinkedHashSet<>();
        String fragment = buildOpaqueFragmentSource(
                convention, commands.device().sampleMaskDiscard, opaqueGlslSource, fallbackNames);
        if (!fallbackNames.isEmpty()) {
            ModLog.info("Compat: Iris Voxy [opaque] fallback zero-UBO uniforms: " + fallbackNames);
        }

        var description = new GraphicsPipeline.Description();
        description.name = "iris-voxy-opaque";
        description.vertexSource = vertex;
        description.fragmentSource = fragment;
        description.colorFormats = formats;
        description.depthFormat = depthFormat;
        description.stencilFormat = depthFormat;
        description.depthTest = true;
        description.depthWrite = true;
        description.depthCompare = convention.reverseZ() ? VK_COMPARE_OP_GREATER_OR_EQUAL : VK_COMPARE_OP_LESS_OR_EQUAL;
        description.blend = false;
        description.stencilTestEqual1 = true;
        description.bindings = List.of(
                PipelineBindings.uniform(0),
                PipelineBindings.storage(1),
                PipelineBindings.uniform(2),
                PipelineBindings.storage(3),
                PipelineBindings.storage(4),
                PipelineBindings.storage(5),
                PipelineBindings.sampler(8),
                PipelineBindings.sampler(9),
                PipelineBindings.sampler(10));
        var next = GraphicsPipeline.create(commands, description);
        if (opaquePipeline != null) opaquePipeline.free();
        opaquePipeline = next;
        cachedOpaqueGeneration = pipelineGeneration;
        cachedColorFormats = formats;
        cachedDepthFormat = depthFormat;
        return opaquePipeline;
    }

    public DevicePipeline ensureTranslucentPipeline(VulkanViewTargets view, TranslucentFrame frame) {
        int depthFormat = view.attachments.depthStencil.format;
        if (translucentPipeline != null
                && cachedTranslucentGeneration == frame.pipelineGeneration()
                && cachedTranslucentLayoutHash == frame.layoutHash()
                && formatsMatch(cachedTranslucentColorFormats, frame.colorTargets())
                && Arrays.equals(cachedTranslucentBlends, frame.blends())
                && cachedTranslucentDepthFormat == depthFormat) {
            return translucentPipeline;
        }
        int[] formats = new int[frame.colorTargets().length];
        for (int i = 0; i < frame.colorTargets().length; i++) {
            formats[i] = MinecraftFrameAccess.format(frame.colorTargets()[i]);
        }
        var lighting = Minecraft.getInstance().level.cardinalLighting();
        String vertex = buildOpaqueVertexSource(
                convention, lighting.up(), lighting.down(), lighting.north(), lighting.east());
        Set<String> fallbackNames = new LinkedHashSet<>();
        String fragment = buildTranslucentFragmentSource(
                convention,
                commands.device().sampleMaskDiscard,
                frame.glslSource(),
                frame.requestedUniforms(),
                frame.frameUniformFields(),
                frame.ssbos(),
                frame.samplers(),
                fallbackNames);
        if (!fallbackNames.isEmpty()) {
            ModLog.info("Compat: Iris Voxy [translucent] fallback zero-UBO uniforms: " + fallbackNames);
        }

        List<PipelineBindings.Entry> bindings = new ArrayList<>();
        bindings.add(PipelineBindings.uniform(0));
        bindings.add(PipelineBindings.storage(1));
        if (!frame.frameUniformFields().isEmpty()) {
            bindings.add(PipelineBindings.uniform(2));
        }
        bindings.add(PipelineBindings.storage(3));
        bindings.add(PipelineBindings.storage(4));
        bindings.add(PipelineBindings.storage(5));
        bindings.add(PipelineBindings.uniform(6));
        int nextBinding = 7;
        for (int i = 0; i < frame.ssbos().size(); i++) {
            nextBinding = nextFreeBinding(nextBinding);
            bindings.add(PipelineBindings.storage(nextBinding++));
        }
        bindings.add(PipelineBindings.sampler(8));
        bindings.add(PipelineBindings.sampler(9));
        bindings.add(PipelineBindings.sampler(10));
        Set<String> seenSamplers = new HashSet<>();
        int[] rawIndices = new int[frame.samplers().size()];
        int[] rawBindings = new int[frame.samplers().size()];
        int uniqueSamplerCount = 0;
        for (int i = 0; i < frame.samplers().size(); i++) {
            SamplerBinding sampler = frame.samplers().get(i);
            if (seenSamplers.add(sampler.name())) {
                nextBinding = nextFreeBinding(nextBinding);
                rawIndices[uniqueSamplerCount] = i;
                rawBindings[uniqueSamplerCount] = nextBinding;
                uniqueSamplerCount++;
                bindings.add(PipelineBindings.sampler(nextBinding++));
            }
        }

        var description = new GraphicsPipeline.Description();
        description.name = "iris-voxy-translucent";
        description.vertexSource = vertex;
        description.fragmentSource = fragment;
        description.colorFormats = formats;
        description.colorBlends = frame.blends();
        description.depthFormat = depthFormat;
        description.stencilFormat = depthFormat;
        description.depthTest = true;
        description.depthWrite = true;
        description.depthCompare = convention.reverseZ() ? VK_COMPARE_OP_GREATER_OR_EQUAL : VK_COMPARE_OP_LESS_OR_EQUAL;
        description.blend = false;
        description.stencilTestEqual1 = true;
        description.bindings = bindings;
        var next = GraphicsPipeline.create(commands, description);
        if (translucentPipeline != null) translucentPipeline.free();
        translucentPipeline = next;
        cachedTranslucentGeneration = frame.pipelineGeneration();
        cachedTranslucentLayoutHash = frame.layoutHash();
        cachedTranslucentColorFormats = formats;
        cachedTranslucentBlends = frame.blends() != null ? frame.blends().clone() : null;
        cachedTranslucentDepthFormat = depthFormat;
        cachedTranslucentSamplerIndices = Arrays.copyOf(rawIndices, uniqueSamplerCount);
        cachedTranslucentSamplerBindings = Arrays.copyOf(rawBindings, uniqueSamplerCount);
        return translucentPipeline;
    }

    public void bindTranslucentDescriptors(DescriptorWrites bindings, TranslucentFrame frame) {
        if (!frame.frameUniformFields().isEmpty() && frame.frameUniformBuffer() != 0L) {
            bindings.buffer(2, PipelineBindings.UNIFORM_BUFFER,
                    frame.frameUniformBuffer(), frame.frameUniformOffset(), frame.frameUniformSize());
        }
        bindings.uniform(6, extraUniforms);
        int nextBinding = 7;
        for (SsboBinding ssbo : frame.ssbos()) {
            nextBinding = nextFreeBinding(nextBinding);
            bindings.storage(nextBinding++, ssbo.vkBuffer(), ssbo.offset(), ssbo.size());
        }
        if (cachedTranslucentSamplerIndices != null && cachedTranslucentSamplerBindings != null) {
            List<SamplerBinding> frameSamplers = frame.samplers();
            for (int i = 0; i < cachedTranslucentSamplerIndices.length; i++) {
                int idx = cachedTranslucentSamplerIndices[i];
                if (idx >= frameSamplers.size()) continue;
                SamplerBinding sampler = frameSamplers.get(idx);
                long vkSampler = sampler.linear()
                        ? (sampler.repeat() ? linearRepeatSampler : linearClampSampler)
                        : depthSampler;
                bindings.sampler(cachedTranslucentSamplerBindings[i], sampler.imageView(), vkSampler, VK_IMAGE_LAYOUT_GENERAL);
            }
            return;
        }
        Set<String> seenSamplers = new HashSet<>();
        for (SamplerBinding sampler : frame.samplers()) {
            if (seenSamplers.add(sampler.name())) {
                nextBinding = nextFreeBinding(nextBinding);
                long vkSampler = sampler.linear()
                        ? (sampler.repeat() ? linearRepeatSampler : linearClampSampler)
                        : depthSampler;
                bindings.sampler(nextBinding++, sampler.imageView(), vkSampler, VK_IMAGE_LAYOUT_GENERAL);
            }
        }
    }

    public void exportDepth(VulkanViewTargets view, GpuTextureView dstDepth) {
        if (dstDepth == null || view.attachments.depthSampleView == 0L) return;
        int format = MinecraftFrameAccess.format(dstDepth);
        if (depthCopyPipeline == null || cachedExportDepthFormat != format) {
            var description = new GraphicsPipeline.Description();
            description.name = "iris-depth-export";
            description.vertexSource = ShaderVariants.load(
                    ShaderProgram.COMPOSITE_VERTEX, ShaderVariants.defines().depth(convention).build());
            description.fragmentSource = ShaderVariants.load(
                    ShaderProgram.DEPTH_COPY_FRAGMENT, ShaderVariants.defines().depth(convention).build());
            description.colorFormat = VK_FORMAT_UNDEFINED;
            description.depthFormat = format;
            description.stencilFormat = VK_FORMAT_UNDEFINED;
            description.depthTest = true;
            description.depthWrite = true;
            description.depthCompare = VK_COMPARE_OP_ALWAYS;
            description.blend = false;
            description.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            description.bindings = List.of(PipelineBindings.sampler(0));
            var next = GraphicsPipeline.create(commands, description);
            if (depthCopyPipeline != null) depthCopyPipeline.free();
            depthCopyPipeline = next;
            cachedExportDepthFormat = format;
        }
        var command = commands.command();
        try (var stack = stackPush()) {
            var depth = VkRenderingAttachmentInfoKHR.calloc(stack).sType$Default()
                    .imageView(MinecraftFrameAccess.view(dstDepth))
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default()
                    .renderArea(VkRect2D.calloc(stack).extent(e -> e.width(view.state.width).height(view.state.height)))
                    .layerCount(1)
                    .pDepthAttachment(depth);
            vkCmdBeginRenderingKHR(command, info);
        }
        depthCopyPipeline.bind(command);
        RenderCommands.viewport(command, view.state.width, view.state.height);
        try (var bindings = depthCopyPipeline.descriptors()) {
            bindings.sampler(0, view.attachments.depthSampleView, depthSampler,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL).push(command);
        }
        vkCmdDraw(command, 4, 1, 0, 0);
        vkCmdEndRenderingKHR(command);
    }

    public void close() {
        if (opaquePipeline != null) { opaquePipeline.free(); opaquePipeline = null; }
        if (translucentPipeline != null) { translucentPipeline.free(); translucentPipeline = null; }
        if (depthCopyPipeline != null) { depthCopyPipeline.free(); depthCopyPipeline = null; }
        cachedTranslucentSamplerIndices = null;
        cachedTranslucentSamplerBindings = null;
        extraUniforms.free();
        vkDestroySampler(commands.device().device, linearRepeatSampler, null);
        vkDestroySampler(commands.device().device, linearClampSampler, null);
        vkDestroySampler(commands.device().device, depthSampler, null);
    }
}
