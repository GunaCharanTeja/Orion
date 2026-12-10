package com.orion.emu.contents;

import android.content.Context;

import com.orion.emu.core.DefaultVersion;
import com.orion.emu.core.GPUInformation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Turnip builds Orion brings (assets/graphics_driver/adrenotools-&lt;name&gt;.tzst), one for each family of Adreno,
 * and which of them a chip takes. They are The412Banner's builds of Mesa; NOTICE.md says which release.
 */
public final class BundledTurnip {
    /** Adreno 6xx, and 7xx up to the 8 Gen 3. */
    public static final String STANDARD = "turnip27.0.0";
    public static final String A710 = "turnip27.0.0-a710";
    /** The standard build with one switch for newer 8 Gen 2 firmware, which flickers without it and others with it. */
    public static final String ONE_UI = "turnip27.0.0-8g2-oneui";
    public static final String A8XX = "turnip27.0.0-a8xx";
    /** One build for every Adreno. */
    public static final String ALL = "turnip27.0.0-all";

    /** Brought once and gone now: settings that still name one are moved to the chip's own. */
    private static final List<String> RETIRED = Collections.singletonList("turnip25.1.0");

    private static final Pattern MODEL = Pattern.compile("adreno\\D*?(\\d{3})");

    private BundledTurnip() {}

    /** The model number in a renderer's name: 660 for "Adreno (TM) 660"; 0 when it names no Adreno. */
    public static int model(String renderer) {
        Matcher found = MODEL.matcher(renderer.toLowerCase(java.util.Locale.ROOT));
        return found.find() ? Integer.parseInt(found.group(1)) : 0;
    }

    /** The builds that fit an Adreno [model], the one to use first; none for a chip Turnip does not run on. */
    public static List<String> forModel(int model) {
        if (model >= 600 && model < 700) return Arrays.asList(STANDARD, ALL);
        if (model == 710 || model == 720 || model == 722) return Arrays.asList(A710, ALL);
        if (model == 740) return Arrays.asList(STANDARD, ONE_UI, ALL);
        if (model >= 700 && model < 800) return Arrays.asList(STANDARD, ALL);
        if (model == 810 || model == 812 || model == 825 || model == 829 || model == 830 || model == 840) return Arrays.asList(A8XX, ALL);
        // newer 8xx chips are only named by the build for every Adreno
        if (model >= 800 && model < 900) return Arrays.asList(ALL, A8XX);
        return Collections.emptyList();
    }

    /** The builds that fit this phone. Asks the phone's own driver for its name: not for the main thread's every frame. */
    public static List<String> fitting(Context context) {
        return forModel(model(GPUInformation.getRenderer(null, context)));
    }

    /** What a new container is given: this chip's Turnip, or the phone's own driver. */
    public static String defaultDriver(Context context) {
        List<String> fits = fitting(context);
        return fits.isEmpty() ? DefaultVersion.WRAPPER : fits.get(0);
    }

    public static boolean isRetired(String driver) {
        return RETIRED.contains(driver);
    }

    /** [driver] as a saved setting names it, or what has taken its place. */
    public static String current(String driver, Context context) {
        return isRetired(driver) ? defaultDriver(context) : driver;
    }

    public static List<String> retired() {
        return new ArrayList<>(RETIRED);
    }

    /** The name a bundled driver is shown by; another driver's name as it is. */
    public static String title(String driver) {
        switch (driver) {
            case STANDARD: return "Turnip 27 · 6xx and 7xx";
            case A710: return "Turnip 27 · 710 to 722";
            case ONE_UI: return "Turnip 27 · 8 Gen 2 One UI";
            case A8XX: return "Turnip 27 · 8xx";
            case ALL: return "Turnip 27 · every Adreno";
            default: return driver;
        }
    }

    /** What a bundled driver is for, in one line. */
    public static String about(String driver) {
        switch (driver) {
            case STANDARD: return "Adreno 6xx, and 7xx up to the 8 Gen 3";
            case A710: return "Experimental, for Adreno 710, 720 and 722";
            case ONE_UI: return "Only if the other one makes the phone's screen flicker";
            case A8XX: return "Experimental, for the 8 Elite family";
            case ALL: return "One build for all of them";
            default: return "";
        }
    }
}
