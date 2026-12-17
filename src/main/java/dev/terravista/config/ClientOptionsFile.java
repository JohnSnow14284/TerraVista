package dev.terravista.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.terravista.bootstrap.ModLog;
import dev.terravista.bootstrap.RuntimeEnvironment;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.neoforged.fml.loading.FMLPaths;

/** 读写 TerraVista 客户端配置并补齐默认配置。 */
public final class ClientOptionsFile {
    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting().excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT).create();
    private static final String[] KNOWN_INT_FIELDS = {
            "view_distance_chunks", "service_threads", "terrain_detail",
            "fog_strength", "fog_reach_chunks", "biome_blend_radius",
            "build_pressure", "world_curvature"
    };
    private static final String[] KNOWN_BOOLEAN_FIELDS = {
            "biome_blend_all_blocks"
    };
    private static final String[] KNOWN_NULLABLE_STRING_FIELDS = {
            "fog_style", "ssao_mode", "foliage_style"
    };
    public static final ClientOptionsFile DEFAULT = new ClientOptionsFile(
            () -> FMLPaths.CONFIGDIR.get().resolve("terravista-config.json"),
            () -> RuntimeEnvironment.IN_MINECRAFT && !RuntimeEnvironment.DEDICATED_SERVER);
    private final Supplier<Path> path;
    private final BooleanSupplier access;

    public ClientOptionsFile(Supplier<Path> path, BooleanSupplier access) {
        this.path = path; this.access = access;
    }

    public ClientOptions loadOrCreate() {
        if (!access.getAsBoolean()) {
            return new ClientOptions();
        }
        var file = path.get();
        boolean exists = Files.exists(file);
        if (exists) {
            try {
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                JsonElement parsed = JsonParser.parseString(raw);
                if (!parsed.isJsonObject()) {
                    ModLog.error("Config: TerraVista config is not a JSON object; preserving existing file and using defaults in memory");
                    return new ClientOptions();
                }
                JsonObject original = parsed.getAsJsonObject();
                String validationError = validateKnownFields(original);
                if (validationError != null) {
                    ModLog.error("Config: Invalid option value (" + validationError
                            + "); preserving existing file and using defaults in memory");
                    return new ClientOptions();
                }
                var config = GSON.fromJson(original, ClientOptions.class);
                if (config == null) {
                    ModLog.error("Config: Failed to load TerraVista config; preserving existing file and using defaults in memory");
                    return new ClientOptions();
                }
                config.normalize();
                JsonObject merged = mergeKnown(original, config);
                if (!merged.equals(original)) {
                    writeJson(file, GSON.toJson(merged));
                }
                return config;
            } catch (IOException exception) {
                ModLog.error("Config: Could not load config; preserving existing file and using defaults in memory", exception);
                return new ClientOptions();
            } catch (JsonParseException exception) {
                ModLog.error("Config: Could not parse config; preserving existing file and using defaults in memory", exception);
                return new ClientOptions();
            }
        } else ModLog.info("Config: Client configuration is absent; writing defaults");
        var config = new ClientOptions(); save(config); return config;
    }
    public synchronized void save(ClientOptions config) {
        Objects.requireNonNull(config);
        config.normalize();
        if (!access.getAsBoolean()) { ModLog.info("Config: Configuration save skipped: TerraVista is unavailable"); return; }
        var file = path.get().toAbsolutePath();
        JsonObject payload = null;
        if (Files.exists(file)) {
            try {
                JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
                if (parsed.isJsonObject()) {
                    payload = mergeKnown(parsed.getAsJsonObject(), config);
                }
            } catch (IOException | JsonParseException ignored) {
                // 现有文件不可读或损坏时，显式保存仅写回已知配置，不合并未知字段。
            }
        }
        writeJson(file, payload != null ? GSON.toJson(payload) : GSON.toJson(config));
    }

    private static String validateKnownFields(JsonObject object) {
        for (String name : KNOWN_INT_FIELDS) {
            if (!object.has(name)) continue;
            JsonElement element = object.get(name);
            if (element.isJsonNull()) {
                return "field '" + name + "' cannot be null";
            }
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
                return "field '" + name + "' is not a number: " + element;
            }
            try {
                element.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException exception) {
                return "field '" + name + "' is out of int range or non-integer: " + element;
            }
        }
        for (String name : KNOWN_BOOLEAN_FIELDS) {
            if (!object.has(name)) continue;
            JsonElement element = object.get(name);
            if (element.isJsonNull()) {
                return "field '" + name + "' cannot be null";
            }
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
                return "field '" + name + "' is not a boolean: " + element;
            }
        }
        for (String name : KNOWN_NULLABLE_STRING_FIELDS) {
            if (!object.has(name) || object.get(name).isJsonNull()) continue;
            JsonElement element = object.get(name);
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                return "field '" + name + "' is not a string: " + element;
            }
        }
        return null;
    }

    private static JsonObject mergeKnown(JsonObject original, ClientOptions config) {
        JsonObject merged = original.deepCopy();
        for (String nullableKey : KNOWN_NULLABLE_STRING_FIELDS) {
            merged.remove(nullableKey);
        }
        JsonObject normalized = GSON.toJsonTree(config).getAsJsonObject();
        for (var entry : normalized.entrySet()) {
            merged.add(entry.getKey(), entry.getValue());
        }
        return merged;
    }

    private void writeJson(Path target, String json) {
        Path temporary = null;
        try {
            var file = target.toAbsolutePath();
            Files.createDirectories(file.getParent());
            temporary = Files.createTempFile(file.getParent(), "terravista-", ".tmp");
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) { ModLog.error("Config: Failed to write config file", exception); }
        finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (IOException exception) { ModLog.warn("Config: Temporary configuration file could not be removed", exception); }
            }
        }
    }
}
