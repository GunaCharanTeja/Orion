package com.orion.emu.core;

/** The settings of the BCn texture layer. */
public abstract class BCnConfig {
    public static final String DEFAULT_CONFIG = "bcnEmulation=auto,bcnEmulationCache=0,directTranscode=1,keepRawBlocks=0,lowMem=0,lowMemAstc12=0";

    /** Saved settings laid over the defaults, so a missing key always has a value. */
    public static KeyValueSet parseConfig(Object config) {
        KeyValueSet result = new KeyValueSet(DEFAULT_CONFIG);
        if (config != null && !config.toString().isEmpty()) {
            for (String[] pair : new KeyValueSet(config.toString())) result.put(pair[0], pair[1]);
        }
        return result;
    }
}
