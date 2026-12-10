package com.orion.emu.core;

/** The display settings (surface format, texture filter, software display), stored as one "key=value,key=value" string. */
public abstract class DisplayConfig {
    public static final String DEFAULT = "surfaceFormat=bgra8,textureFilter=linear,softwareDisplay=0";

    /** Saved settings laid over the defaults, so a missing key (an older save) always has a value. */
    public static KeyValueSet parse(String config) {
        KeyValueSet result = new KeyValueSet(DEFAULT);
        if (config != null && !config.isEmpty()) {
            for (String[] pair : new KeyValueSet(config)) result.put(pair[0], pair[1]);
        }
        return result;
    }

    public static String build(String surfaceFormat, String textureFilter, boolean softwareDisplay) {
        KeyValueSet config = new KeyValueSet();
        config.put("surfaceFormat", surfaceFormat);
        config.put("textureFilter", textureFilter);
        config.put("softwareDisplay", softwareDisplay ? "1" : "0");
        return config.toString();
    }
}