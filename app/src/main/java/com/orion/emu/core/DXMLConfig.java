package com.orion.emu.core;

import android.content.Context;
import com.orion.emu.xenvironment.ImageFs;

/** DXML's own settings: the HUD and its theme, and the frame limit. */
public abstract class DXMLConfig {
    public static final String HUD_THEME_GLASS = "glass";
    public static final String HUD_THEME_DARK = "dark";
    // the frame limit is kept as one value: "off", "auto" or a number of frames per second (DXMALI_FRAME_LIMIT)
    public static final String FRAME_LIMIT_OFF = "off";
    public static final String FRAME_LIMIT_AUTO = "auto";
    public static final int FRAME_LIMIT_MIN = 10, FRAME_LIMIT_MAX = 240;

    /** "off", "auto" or a rate from FRAME_LIMIT_MIN to FRAME_LIMIT_MAX; anything else (empty, text, out of range) is a number clamped into the range, or off when there is none. */
    public static String normalizeFrameLimit(String value) {
        if (value == null) return FRAME_LIMIT_OFF;
        value = value.trim().toLowerCase();
        if (value.isEmpty() || value.equals(FRAME_LIMIT_OFF) || value.equals("0")) return FRAME_LIMIT_OFF;
        if (value.equals(FRAME_LIMIT_AUTO)) return FRAME_LIMIT_AUTO;

        try {
            return String.valueOf(Math.max(FRAME_LIMIT_MIN, Math.min(FRAME_LIMIT_MAX, Integer.parseInt(value))));
        } catch (NumberFormatException e) {
            return FRAME_LIMIT_OFF;
        }
    }

    /** What the game's environment gets for DXML: the HUD (DXMALI_HUD, with its theme), the frame limit and the cache folder. */
    public static void setEnvVars(Context context, KeyValueSet config, EnvVars envVars) {
        if (config.getBoolean("dxmlHud", false)) {
            envVars.put("DXMALI_HUD", "1");
            envVars.put("DXMALI_HUD_THEME", config.get("dxmlHudTheme", HUD_THEME_GLASS).equals(HUD_THEME_DARK) ? HUD_THEME_DARK : HUD_THEME_GLASS);
        }

        // the frame limit: DXMALI_FRAME_LIMIT is "auto" or a rate; off sets nothing (the game's own pace)
        String limit = normalizeFrameLimit(config.get("dxmlFrameLimit"));
        if (!FRAME_LIMIT_OFF.equals(limit)) envVars.put("DXMALI_FRAME_LIMIT", limit);

        envVars.put("DXMALI_CACHE_DIR", context.getFilesDir() + "/imagefs/" + ImageFs.CACHE_PATH);
    }
}
