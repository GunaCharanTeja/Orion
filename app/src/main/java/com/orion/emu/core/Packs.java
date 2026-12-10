package com.orion.emu.core;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Where the system packs come from: a pack that was downloaded and checked is in files/packs, and is read from
 * there; otherwise it is read from the app, which is where a build that carries its packs has them. Everything
 * that unpacks a pack asks here, so that it does not matter which of the two it is.
 *
 * Most packs stay in files/packs, because they are unpacked again whenever a container starts or is made (the
 * DirectX wrappers, the Vulkan wrapper, the container patterns, the emulators). Only the large ones that are
 * unpacked once for the whole system (the Linux files, a Wine) are [discard]ed afterwards, and fetched again if
 * the system is reinstalled.
 */
public abstract class Packs {
    public static File folder(Context context) {
        return new File(context.getFilesDir(), "packs");
    }

    /** Where the downloaded pack called [name] is, or would be. */
    public static File file(Context context, String name) {
        File folder = folder(context);
        File file = new File(folder, name);
        try {
            // a name is a path inside the folder and nothing else
            if (!file.getCanonicalPath().startsWith(folder.getCanonicalPath() + File.separator)) throw new IOException("Not a pack name");
        }
        catch (IOException e) {
            throw new IllegalArgumentException("Not a pack name: " + name);
        }
        return file;
    }

    /** Whether the app itself brings the pack: a build that carries its packs, not one that downloads them. */
    public static boolean inApp(Context context, String name) {
        try (InputStream in = context.getAssets().open(name)) {
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    public static boolean exists(Context context, String name) {
        if (file(context, name).isFile()) return true;
        try (InputStream in = context.getAssets().open(name)) {
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    public static InputStream open(Context context, String name) throws IOException {
        File file = file(context, name);
        if (file.isFile()) return new BufferedInputStream(new FileInputStream(file), StreamUtils.BUFFER_SIZE);
        return context.getAssets().open(name);
    }

    /** The size of the pack as it is stored, 0 when it is nowhere. */
    public static long size(Context context, String name) {
        File file = file(context, name);
        if (file.isFile()) return file.length();
        try (InputStream in = context.getAssets().open(name)) {
            return in.available();
        }
        catch (IOException e) {
            return 0;
        }
    }

    /** Takes a downloaded pack away: for those that are unpacked once and not needed again. */
    public static void discard(Context context, String name) {
        file(context, name).delete();
    }
}
