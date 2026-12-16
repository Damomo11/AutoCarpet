package com.autocarpet;

import com.autocarpet.util.GameScreens;
import com.autocarpet.carto.CartographerModule;
import com.autocarpet.carto.SchematicQueue;
import com.autocarpet.debug.CartoDebugCommands;
import com.autocarpet.gui.ConfigScreen;
import com.autocarpet.module.Module;
import com.autocarpet.util.BlockActions;
import com.autocarpet.util.Rotations;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.List;

public class AutoCarpet implements ClientModInitializer {
    private static AutoCarpet instance;
    public final List<Module> modules = new ArrayList<>();
    public ConfigManager config;
    private KeyMapping toggleCartographer;
    private KeyMapping openConfig;
    private CartographerModule cartographer;

    public static AutoCarpet get() {
        return instance;
    }

    @Override
    public void onInitializeClient() {
        instance = this;
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> SchematicQueue.installPlatform());
        this.cartographer = new CartographerModule();
        this.modules.add(this.cartographer);
        this.config = new ConfigManager();
        this.toggleCartographer = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocarpet.toggle", InputConstants.KEY_RCONTROL, KeyMapping.Category.MISC));
        this.openConfig = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autocarpet.config", InputConstants.UNKNOWN.getValue(), KeyMapping.Category.MISC));
        this.cartographer.toggleKey.onChanged = this::refreshKeys;
        this.cartographer.configKey.onChanged = this::refreshKeys;
        this.config.load(this.modules);
        this.refreshKeys();
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        CartoDebugCommands.register();
    }

    private void refreshKeys() {
        this.toggleCartographer.setKey(keyBinding(this.cartographer.toggleKey.get()));
        this.openConfig.setKey(keyBinding(this.cartographer.configKey.get()));
        KeyMapping.resetMapping();
    }

    /** 0 (无) 映射为未绑定按键, 其余按 KEYSYM 解析 */
    static InputConstants.Key keyBinding(int code) {
        return code == 0 ? InputConstants.UNKNOWN : InputConstants.Type.KEYSYM.getOrCreate(code);
    }

    private void onTick(Minecraft mc) {
        this.cartographer.checkWorld();
        while (this.openConfig.consumeClick()) {
            if (GameScreens.current(mc) == null) GameScreens.set(mc, new ConfigScreen(null));
        }
        while (this.toggleCartographer.consumeClick()) {
            for (Module module : this.modules) {
                if (module instanceof CartographerModule) {
                    module.toggle();
                    break;
                }
            }
        }
        for (Module module : this.modules) {
            if (module instanceof CartographerModule cartographer && module.enabled) {
                // 真实视角只在 baritone 寻路行走 (WALKING) 时跟随行走方向;
                // 打印相关状态 (READY/NEXT/OPEN_PRINTER/BREAK/放置/破坏) 完全不改真实视角 (静默包旋转)
                // 界面打开时完全停手 (26.3 服务器上界面交互期间的额外动作会与移动包冲突)
                if (cartographer.isWalkingState() && GameScreens.current(mc) == null) Rotations.tick();
                break;
            }
        }
        if (mc.player == null || mc.level == null) {
            for (Module module : this.modules) {
                if (module.enabled) module.toggle();
            }
            return;
        }
        if (GameScreens.current(mc) == null) BlockActions.tickBreaking();
        for (Module module : this.modules) {
            if (module.enabled) module.onTick();
        }
    }
}
