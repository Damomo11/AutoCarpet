package com.autocarpet;

import com.autocarpet.module.Module;
import com.autocarpet.module.Setting;
import com.mojang.blaze3d.platform.InputConstants;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class ConfigManager {
    private static final Gson GSON = new Gson();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("autocarpet.json");
    public final JsonObject root = new JsonObject();

    public void load(List<Module> modules) {
        try {
            if (Files.exists(this.file)) {
                JsonObject root = GSON.fromJson(Files.readString(this.file), JsonObject.class);
                if (root == null) return;
                for (Module module : modules) {
                    JsonObject mo = root.getAsJsonObject(module.name);
                    if (mo == null) continue;
                    JsonObject so = mo.getAsJsonObject("settings");
                    if (so != null) {
                        for (Setting<?> setting : module.settings) {
                            setting.fromJson(readValue(setting, so.get(setting.name)));
                        }
                    }
                    if (mo.has("enabled")) {
                        boolean want = mo.get("enabled").getAsBoolean();
                        if (want && !module.enabled) {
                            module.enabled = true;
                            module.onActivate();
                        } else if (!want && module.enabled) {
                            module.enabled = false;
                            module.onDeactivate();
                        }
                    }
                }
            }
        }
        catch (IOException | RuntimeException exception) {
            exception.printStackTrace();
        }
    }

    // GLFW and SDL assign different numbers to the same key. Persist Minecraft's key name.
    private static JsonElement readValue(Setting<?> setting, JsonElement value) {
        if (!(setting instanceof Setting.Int key) || !key.name.endsWith("快捷键")
                || value == null || !value.isJsonPrimitive()) return value;
        if (value.getAsJsonPrimitive().isString()) {
            try {
                return new JsonPrimitive(InputConstants.getKey(value.getAsString()).getValue());
            } catch (IllegalArgumentException invalidKey) {
                return new JsonPrimitive(key.defaultValue);
            }
        }
        // Legacy profiles stored the GLFW code for the default right Ctrl binding.
        if (value.getAsInt() == 345) return new JsonPrimitive(InputConstants.KEY_RCONTROL);
        return value;
    }

    public void save() {
        try {
            JsonObject root = new JsonObject();
            for (Module module : AutoCarpet.get().modules) {
                JsonObject mo = new JsonObject();
                mo.addProperty("enabled", module.enabled);
                JsonObject so = new JsonObject();
                for (Setting<?> s : module.settings) {
                    if (s instanceof Setting.Int key && key.name.endsWith("快捷键") && key.get() > 0) {
                        so.addProperty(key.name, AutoCarpet.keyBinding(key.get()).getName());
                    } else {
                        so.add(s.name, s.toJson());
                    }
                }
                mo.add("settings", so);
                root.add(module.name, mo);
            }
            Files.writeString(this.file, GSON.toJson(root));
        }
        catch (IOException exception) {
            exception.printStackTrace();
        }
    }
}
