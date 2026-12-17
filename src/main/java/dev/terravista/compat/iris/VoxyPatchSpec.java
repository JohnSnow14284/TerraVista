package dev.terravista.compat.iris;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 解析并校验光影包中的 Voxy 协议清单（voxy.json 及外部 GLSL 补丁）。 */
public final class VoxyPatchSpec {
    public static final int SUPPORTED_VERSION = 1;
    public static final int MAX_COLOR_BUFFERS = 32;
    public static final int MAX_SSBO_BINDING = 15;

    private static final Set<String> KNOWN_KEYS = Set.of(
            "version",
            "opaqueDrawBuffers",
            "translucentDrawBuffers",
            "excludeLodsFromVanillaDepth",
            "useViewportDims",
            "useDynamicFarPlane",
            "renderScale",
            "taaOffset",
            "blending",
            "ssbos",
            "samplers",
            "uniforms",
            "unusedString"
    );

    private static final Set<String> BLEND_FACTORS = Set.of(
            "ZERO", "ONE",
            "SRC_COLOR", "ONE_MINUS_SRC_COLOR",
            "DST_COLOR", "ONE_MINUS_DST_COLOR",
            "SRC_ALPHA", "ONE_MINUS_SRC_ALPHA",
            "DST_ALPHA", "ONE_MINUS_DST_ALPHA",
            "CONSTANT_COLOR", "ONE_MINUS_CONSTANT_COLOR",
            "CONSTANT_ALPHA", "ONE_MINUS_CONSTANT_ALPHA",
            "SRC_ALPHA_SATURATE"
    );

    public record BlendRule(boolean disabled, String srcRgb, String dstRgb, String srcAlpha, String dstAlpha) {}

    public record Spec(
            int version,
            List<Integer> opaqueDrawBuffers,
            List<Integer> translucentDrawBuffers,
            boolean excludeLodsFromVanillaDepth,
            boolean useViewportDims,
            boolean useDynamicFarPlane,
            float renderScaleX,
            float renderScaleY,
            boolean hasRenderScale,
            boolean hasTaaOffset,
            String taaOffsetExpression,
            Map<Integer, BlendRule> blending,
            Map<Integer, String> ssbos,
            List<String> samplers,
            List<String> uniforms,
            boolean hasOpaqueGlsl,
            boolean hasTranslucentGlsl,
            String opaqueGlslSource,
            String translucentGlslSource,
            int opaqueGlslLines,
            int translucentGlslLines,
            boolean opaqueStageReady,
            boolean translucentStageReady,
            List<String> unknownKeys
    ) {}

    public record ParseResult(
            String directory,
            boolean present,
            boolean valid,
            Spec spec,
            String error
    ) {
        public static ParseResult absent(String directory) {
            return new ParseResult(directory, false, false, null, null);
        }

        public static ParseResult invalid(String directory, String error) {
            return new ParseResult(directory, true, false, null, error);
        }

        public static ParseResult ok(String directory, Spec spec) {
            return new ParseResult(directory, true, true, spec, null);
        }

        public String manifestSummary() {
            if (!present) return "dir=" + directory + ", voxy.json=absent";
            if (!valid) return "dir=" + directory + ", voxy.json=INVALID (" + error + ")";
            return "dir=" + directory
                    + ", version=" + spec.version()
                    + ", opaque=" + spec.opaqueDrawBuffers()
                    + ", translucent=" + spec.translucentDrawBuffers()
                    + ", excludeVanillaDepth=" + spec.excludeLodsFromVanillaDepth()
                    + ", viewportDims=" + spec.useViewportDims()
                    + ", dynamicFar=" + spec.useDynamicFarPlane()
                    + ", renderScale=" + (spec.hasRenderScale() ? "[" + spec.renderScaleX() + "," + spec.renderScaleY() + "]" : "1.0")
                    + ", taaOffset=" + spec.hasTaaOffset()
                    + ", blendSlots=" + spec.blending().keySet()
                    + ", ssbos=" + spec.ssbos().keySet()
                    + ", samplers=" + spec.samplers().size()
                    + ", uniforms=" + spec.uniforms().size()
                    + ", glsl={opaque=" + (spec.hasOpaqueGlsl() ? spec.opaqueGlslLines() + "L" : "absent")
                    + ", translucent=" + (spec.hasTranslucentGlsl() ? spec.translucentGlslLines() + "L" : "absent") + "}"
                    + ", stageReady={opaque=" + spec.opaqueStageReady()
                    + ", translucent=" + spec.translucentStageReady() + "}"
                    + (spec.unknownKeys().isEmpty() ? "" : ", unknownKeys=" + spec.unknownKeys());
        }
    }

    public static ParseResult parse(String directory, String rawJson, String opaqueGlsl, String translucentGlsl) {
        String dir = directory == null ? "/" : directory;
        if (rawJson == null || rawJson.isBlank()) {
            return ParseResult.absent(dir);
        }
        try {
            String normalized = preprocessLenientJson(rawJson);
            JsonReader reader = new JsonReader(new StringReader(normalized));
            reader.setStrictness(Strictness.LENIENT);
            JsonElement rootElement = JsonParser.parseReader(reader);
            if (!rootElement.isJsonObject()) {
                return ParseResult.invalid(dir, "root element is not a JSON object");
            }
            JsonObject root = rootElement.getAsJsonObject();

            if (!root.has("version") || !root.get("version").isJsonPrimitive()
                    || !root.get("version").getAsJsonPrimitive().isNumber()) {
                return ParseResult.invalid(dir, "missing or invalid 'version'");
            }
            int version;
            try {
                version = root.get("version").getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException failure) {
                return ParseResult.invalid(dir, "version must be an exact integer: " + root.get("version"));
            }
            if (version != SUPPORTED_VERSION) {
                return ParseResult.invalid(dir, "unsupported voxy.json version: " + version + " (expected " + SUPPORTED_VERSION + ")");
            }

            List<Integer> opaque = parseDrawBuffers(root, "opaqueDrawBuffers");
            List<Integer> translucent = parseDrawBuffers(root, "translucentDrawBuffers");
            boolean excludeDepth = optionalBoolean(root, "excludeLodsFromVanillaDepth", false);
            boolean viewportDims = optionalBoolean(root, "useViewportDims", false);
            boolean dynamicFar = optionalBoolean(root, "useDynamicFarPlane", false);

            float scaleX = 1.0f;
            float scaleY = 1.0f;
            boolean hasScale = false;
            if (root.has("renderScale")) {
                JsonElement scaleEl = root.get("renderScale");
                if (!scaleEl.isJsonArray() || scaleEl.getAsJsonArray().size() != 2) {
                    return ParseResult.invalid(dir, "renderScale must be a 2-element float array");
                }
                JsonArray arr = scaleEl.getAsJsonArray();
                scaleX = parseFiniteScale(arr.get(0), "renderScale[0]");
                scaleY = parseFiniteScale(arr.get(1), "renderScale[1]");
                hasScale = true;
            }

            String taaOffsetExpr = null;
            if (root.has("taaOffset") && root.get("taaOffset").isJsonPrimitive()) {
                String expr = root.get("taaOffset").getAsString();
                if (!expr.isBlank()) {
                    taaOffsetExpr = expr;
                }
            }
            boolean hasTaa = taaOffsetExpr != null;

            Map<Integer, BlendRule> blending = parseBlending(root);
            Map<Integer, String> ssbos = parseSsbos(root);
            List<String> samplers = parseStringList(root, "samplers");
            List<String> uniforms = parseStringList(root, "uniforms");

            List<String> unknownKeys = new ArrayList<>();
            for (String key : root.keySet()) {
                if (!KNOWN_KEYS.contains(key)) {
                    unknownKeys.add(key);
                }
            }

            boolean hasOpaque = opaqueGlsl != null && !opaqueGlsl.isBlank();
            boolean hasTranslucent = translucentGlsl != null && !translucentGlsl.isBlank();
            int opaqueLines = hasOpaque ? countLines(opaqueGlsl) : 0;
            int translucentLines = hasTranslucent ? countLines(translucentGlsl) : 0;
            boolean opaqueStageReady = !opaque.isEmpty() && hasOpaque;
            boolean translucentStageReady = !translucent.isEmpty() && hasTranslucent;

            return ParseResult.ok(dir, new Spec(
                    version,
                    Collections.unmodifiableList(opaque),
                    Collections.unmodifiableList(translucent),
                    excludeDepth,
                    viewportDims,
                    dynamicFar,
                    scaleX,
                    scaleY,
                    hasScale,
                    hasTaa,
                    taaOffsetExpr,
                    Collections.unmodifiableMap(blending),
                    Collections.unmodifiableMap(ssbos),
                    Collections.unmodifiableList(samplers),
                    Collections.unmodifiableList(uniforms),
                    hasOpaque,
                    hasTranslucent,
                    hasOpaque ? opaqueGlsl : null,
                    hasTranslucent ? translucentGlsl : null,
                    opaqueLines,
                    translucentLines,
                    opaqueStageReady,
                    translucentStageReady,
                    Collections.unmodifiableList(unknownKeys)
            ));
        } catch (Exception failure) {
            return ParseResult.invalid(dir, failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
    }

    private static String preprocessLenientJson(String raw) {
        String escaped = raw.replace("\\", "\\\\");
        StringBuilder commentEscaped = new StringBuilder(escaped.length());
        for (String line : escaped.split("\n", -1)) {
            int comment = line.indexOf("//");
            if (comment >= 0) {
                commentEscaped.append(line, 0, comment);
                commentEscaped.append(line.substring(comment).replace("\"", "\\\""));
            } else {
                commentEscaped.append(line);
            }
            commentEscaped.append('\n');
        }
        String cleaned = commentEscaped.toString().replaceAll("void _cfi_ignoreMarker\\(\\) \\{\\}", "");
        StringBuilder result = new StringBuilder(cleaned.length());
        boolean inString = false;
        boolean escaping = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (escaping) {
                result.append(c);
                escaping = false;
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    result.append(c);
                    escaping = true;
                } else if (c == '"') {
                    result.append(c);
                    inString = false;
                } else if (c == '\r') {
                    // 忽略回车符，仅把换行转为 JSON 转义。
                } else if (c == '\n') {
                    result.append("\\n");
                } else {
                    result.append(c);
                }
            } else {
                if (c == '"') {
                    inString = true;
                }
                result.append(c);
            }
        }
        return result.toString();
    }

    private static float parseFiniteScale(JsonElement element, String name) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        float value = element.getAsFloat();
        if (!Float.isFinite(value) || value <= 0f || value > 4.0f) {
            throw new IllegalArgumentException(name + " must be finite in (0, 4.0]: " + element);
        }
        return value;
    }

    private static List<Integer> parseDrawBuffers(JsonObject root, String key) {
        if (!root.has(key)) return List.of();
        JsonElement el = root.get(key);
        if (!el.isJsonArray()) {
            throw new IllegalArgumentException(key + " must be an array");
        }
        List<Integer> list = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException(key + " element must be a number: " + item);
            }
            int idx;
            try {
                idx = item.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException failure) {
                throw new IllegalArgumentException(key + " index must be an exact integer: " + item, failure);
            }
            if (idx < 0 || idx >= MAX_COLOR_BUFFERS) {
                throw new IllegalArgumentException(key + " index out of range [0," + (MAX_COLOR_BUFFERS - 1) + "]: " + idx);
            }
            list.add(idx);
        }
        return list;
    }

    private static boolean optionalBoolean(JsonObject root, String key, boolean fallback) {
        if (!root.has(key) || root.get(key).isJsonNull()) return fallback;
        JsonElement el = root.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(key + " must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static Map<Integer, BlendRule> parseBlending(JsonObject root) {
        if (!root.has("blending")) return Map.of();
        JsonElement el = root.get("blending");
        if (!el.isJsonObject()) {
            throw new IllegalArgumentException("blending must be an object");
        }
        Map<Integer, BlendRule> map = new LinkedHashMap<>();
        for (var entry : el.getAsJsonObject().entrySet()) {
            int slot = Integer.parseInt(entry.getKey());
            if (slot < -1 || slot >= MAX_COLOR_BUFFERS) {
                throw new IllegalArgumentException("blending slot out of range [-1," + (MAX_COLOR_BUFFERS - 1) + "]: " + slot);
            }
            String value = entry.getValue().getAsString().trim();
            if (value.equalsIgnoreCase("off")) {
                map.put(slot, new BlendRule(true, null, null, null, null));
            } else {
                String[] parts = value.split("\\s+");
                if (parts.length != 4) {
                    throw new IllegalArgumentException("blending rule for slot " + slot + " must be 'off' or 4 factors: " + value);
                }
                for (String factor : parts) {
                    if (!BLEND_FACTORS.contains(factor)) {
                        throw new IllegalArgumentException("invalid blend factor '" + factor + "' in slot " + slot);
                    }
                }
                map.put(slot, new BlendRule(false, parts[0], parts[1], parts[2], parts[3]));
            }
        }
        return map;
    }

    private static Map<Integer, String> parseSsbos(JsonObject root) {
        if (!root.has("ssbos")) return Map.of();
        JsonElement el = root.get("ssbos");
        if (!el.isJsonObject()) {
            throw new IllegalArgumentException("ssbos must be an object");
        }
        Map<Integer, String> map = new LinkedHashMap<>();
        for (var entry : el.getAsJsonObject().entrySet()) {
            int binding = Integer.parseInt(entry.getKey());
            if (binding < 0 || binding > MAX_SSBO_BINDING) {
                throw new IllegalArgumentException("ssbos binding out of range [0," + MAX_SSBO_BINDING + "]: " + binding);
            }
            map.put(binding, entry.getValue().getAsString());
        }
        return map;
    }

    private static List<String> parseStringList(JsonObject root, String key) {
        if (!root.has(key)) return List.of();
        JsonElement el = root.get(key);
        if (!el.isJsonArray()) {
            throw new IllegalArgumentException(key + " must be an array");
        }
        List<String> list = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            list.add(item.getAsString());
        }
        return list;
    }

    private static int countLines(String text) {
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    private VoxyPatchSpec() {}
}
