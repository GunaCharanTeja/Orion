package com.orion.emu.core;

import android.content.Context;

import com.orion.emu.R;

import java.util.HashMap;

/**
 * DXML (DirectX 9, 10 and 11 for Mali) is a DirectX wrapper of its own ("dxml", next to "dxvk+vkd3d" and "wined3d"). It only runs on the system Vulkan driver with the
 * wrapper in passthrough mode: while DXML is the selected wrapper the graphics driver is fixed to "System" and passthrough is always on. The settings show both as fixed and the
 * launch enforces them; with any other wrapper passthrough is off.
 */
public abstract class DXMLPolicy {
    public static final String WRAPPER = "dxml";
    public static final String DRIVER_VERSION = DefaultVersion.WRAPPER; // "System"

    public static boolean isDxml(String dxwrapper) {
        return WRAPPER.equals(dxwrapper);
    }

    /**
     * The DXML build that fits the container's Wine. The bundled DXML comes as "<version>" for an x86-64 Wine and "<version>-arm64ec" for an ARM64EC one, and a new
     * container or an older setting may name the other one. A DXML installed from a .wcp keeps the name that was chosen.
     */
    public static String versionFor(Context context, String version, boolean arm64ec) {
        String suffix = "-arm64ec";
        String base = version.endsWith(suffix) ? version.substring(0, version.length() - suffix.length()) : version;
        String fitting = arm64ec ? base + suffix : base;
        for (String bundled : context.getResources().getStringArray(R.array.dxml_version_entries))
            if (bundled.equals(fitting)) return fitting;
        return version;
    }

    /** Containers and shortcuts saved before DXML was a wrapper of its own chose "DXVK" with the version "0.3.37-dxml": that is DXML now. */
    public static String wrapperOf(String dxwrapper, Object dxwrapperConfig) {
        if (dxwrapper != null && dxwrapper.contains("dxvk") && dxwrapperConfig != null && !dxwrapperConfig.toString().isEmpty()
                && DXVKConfig.parseConfig(dxwrapperConfig).get("version").toLowerCase().contains("dxml"))      // (the old entry's version: "0.3.37-dxml"; not the dxmlVersion key)
            return WRAPPER;
        return dxwrapper;
    }

    /** The wrapper config of a legacy DXML choice: the DXVK version goes back to the default one and the DXML keys are filled in. */
    public static String configOf(String dxwrapper, Object dxwrapperConfig) {
        String config = dxwrapperConfig == null ? "" : dxwrapperConfig.toString();
        if (config.isEmpty()) return config;
        KeyValueSet set = DXVKConfig.parseConfig(config);
        boolean legacy = set.get("version").toLowerCase().contains("dxml");
        if (legacy) set.put("version", DefaultVersion.DXVK);
        if (set.get("dxmlVersion").isEmpty()) set.put("dxmlVersion", DefaultVersion.DXML);
        if (set.get("dxmlHud").isEmpty()) set.put("dxmlHud", "0");
        if (set.get("dxmlHudTheme").isEmpty()) set.put("dxmlHudTheme", DefaultVersion.DXML_HUD_THEME);
        return set.toString();
    }

    /** DXML: System driver + passthrough on. Anything else (DXVK, VKD3D, WineD3D): passthrough off. */
    public static String apply(String dxwrapper, String graphicsDriverConfig) {
        return isDxml(dxwrapper) ? enforce(graphicsDriverConfig) : passthroughOff(graphicsDriverConfig);
    }

    public static String passthroughOff(String graphicsDriverConfig) {
        if (graphicsDriverConfig == null || graphicsDriverConfig.isEmpty()) return graphicsDriverConfig;
        HashMap<String, String> config = GraphicsDriverConfig.parseGraphicsDriverConfig(graphicsDriverConfig);
        config.put("passthrough", "0");
        return GraphicsDriverConfig.toGraphicsDriverConfig(config);
    }

    /** Returns the graphics driver config with the System driver, Orion's own wrapper and passthrough forced on. */
    public static String enforce(String graphicsDriverConfig) {
        if (graphicsDriverConfig == null || graphicsDriverConfig.isEmpty()) return graphicsDriverConfig;
        HashMap<String, String> config = GraphicsDriverConfig.parseGraphicsDriverConfig(graphicsDriverConfig);
        config.put("version", DRIVER_VERSION);
        config.put("passthrough", "1");
        // the other wrappers know nothing of passthrough: DXML only runs on Orion's own
        config.put(com.orion.emu.library.VulkanWrappers.KEY, com.orion.emu.library.VulkanWrappers.ORION);
        return GraphicsDriverConfig.toGraphicsDriverConfig(config);
    }
}
