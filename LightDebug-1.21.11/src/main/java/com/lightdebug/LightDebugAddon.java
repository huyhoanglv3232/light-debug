package com.lightdebug;

import com.lightdebug.modules.HiddenPlayer;
import com.lightdebug.modules.LightDebug;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class LightDebugAddon extends MeteorAddon {
    public static final Category CATEGORY = new Category("Light Debug");

    @Override
    public void onInitialize() {
        Modules.get().add(new LightDebug());
        Modules.get().add(new HiddenPlayer());
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.lightdebug";
    }
}
