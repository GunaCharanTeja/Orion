package com.orion.emu.core;

import android.os.Environment;

/** Where Orion puts what it hands to the user, unless another folder was chosen. */
public final class OrionPaths {
    public static final String DEFAULT_ORION_PATH = Environment.getExternalStorageDirectory().getPath() + "/Orion";
    public static final String DEFAULT_SHORTCUT_EXPORT_PATH = DEFAULT_ORION_PATH + "/Shortcuts";
    public static final String DEFAULT_WINE_DEBUG_CHANNELS = "warn,err,fixme";

    private OrionPaths() {}
}
