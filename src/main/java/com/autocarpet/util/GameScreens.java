package com.autocarpet.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/** Calls the screen API for the version this variant is built against. */
public final class GameScreens {
    private GameScreens() {
    }

    public static Screen current(Minecraft client) {
        return client.gui.screen();
    }

    public static void set(Minecraft client, Screen screen) {
        client.gui.setScreen(screen);
    }
}
