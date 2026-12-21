package com.orion.emu.core;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Root clock floor/limit control for the CPU clusters and the GPU.
 * Detection runs once per device model and kernel version and is cached in the app's private files.
 * Original values are saved before the first change and restored on exit, or at the next launch after a crash.
 */
public final class RootClocks {
    private static final String TAG = "RootClocks";
    private static final String PROFILE_FILE = "root_clocks_profile.json";
    private static final String RESTORE_FILE = "root_clocks_restore.json";
    private static final String CPUFREQ_DIR = "/sys/devices/system/cpu/cpufreq";
    private static final String DEVFREQ_DIR = "/sys/class/devfreq";

    public static final class Domain {
        public final String id;     // "cpu-policy4", "gpu-13000000.mali"
        public final String label;  // shown in the UI
        public final String unit;   // "kHz" for CPU, "Hz" for devfreq GPUs
        public final String minPath;
        public final String maxPath;
        public final long[] steps;  // ascending, in `unit`; slider positions are indices into this

        Domain(String id, String label, String unit, String minPath, String maxPath, long[] steps) {
            this.id = id;
            this.label = label;
            this.unit = unit;
            this.minPath = minPath;
            this.maxPath = maxPath;
            this.steps = steps;
        }
    }

    private RootClocks() {}

    /** The floor and limit the kernel reports right now, by file path. */
    public static synchronized Map<String, Long> values(List<Domain> domains) {
        List<String> paths = new ArrayList<>();
        for (Domain d : domains) { paths.add(d.minPath); paths.add(d.maxPath); }
        return readRootValues(paths);
    }

    private static Boolean rooted;

    /** Asks for root once per app process; later calls answer from memory, so nothing polls in the background. */
    public static synchronized boolean hasRoot() {
        if (rooted == null) {
            String id = su("id -u");
            rooted = id != null && id.trim().equals("0");
            Log.i(TAG, "root available: " + rooted);
        }
        return rooted;
    }

    /** Domains for this device. Detects on first use per model and kernel, then reads the cache. */
    public static synchronized List<Domain> domains(Context context) {
        String key = Build.MODEL + "|" + System.getProperty("os.version");
        File cache = new File(context.getFilesDir(), PROFILE_FILE);
        try {
            if (cache.exists()) {
                JSONObject o = new JSONObject(readFile(cache));
                if (key.equals(o.optString("key"))) return fromJson(o.getJSONArray("domains"));
            }
        } catch (Throwable t) {
            Log.w(TAG, "profile cache unreadable, detecting again: " + t);
        }

        List<Domain> found = detect();
        if (!found.isEmpty()) { // an empty result (no root, say) is not cached, so the next visit tries again
            try {
                JSONObject o = new JSONObject();
                o.put("key", key);
                o.put("domains", toJson(found));
                writeFile(cache, o.toString());
            } catch (Throwable t) {
                Log.w(TAG, "profile cache write failed: " + t);
            }
        }
        return found;
    }

    /** Puts back any values changed by an earlier session. Call at app start and when Orion closes. */
    public static synchronized void restore(Context context) {
        File file = new File(context.getFilesDir(), RESTORE_FILE);
        if (!file.exists()) return;
        try {
            JSONArray entries = new JSONObject(readFile(file)).getJSONArray("entries");
            List<String> paths = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.getJSONObject(i);
                paths.add(e.getString("minPath"));
                paths.add(e.getString("maxPath"));
            }
            Map<String, Long> cur = readRootValues(paths);
            StringBuilder script = new StringBuilder();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.getJSONObject(i);
                String minPath = e.getString("minPath"), maxPath = e.getString("maxPath");
                Long curMin = cur.get(minPath), curMax = cur.get(maxPath);
                if (curMin == null || curMax == null) continue;
                writeRange(script, minPath, maxPath, e.getLong("min"), e.getLong("max"), curMin, curMax);
            }
            if (su(script.toString()) != null) {
                file.delete();
                Log.d(TAG, "Restored original clocks");
            }
        } catch (Throwable t) {
            Log.w(TAG, "restore failed, will retry next launch: " + t);
        }
    }

    /**
     * Applies a floor/limit per domain. lows[i] and highs[i] are indices into domains.get(i).steps.
     * Only call this when the user has turned root clock control on.
     */
    public static synchronized boolean apply(Context context, List<Domain> domains, int[] lows, int[] highs) {
        if (domains.isEmpty()) return false;
        List<String> paths = new ArrayList<>();
        for (Domain d : domains) { paths.add(d.minPath); paths.add(d.maxPath); }
        Map<String, Long> cur = readRootValues(paths);
        if (cur.size() < paths.size()) return false;

        saveOriginalsOnce(context, domains, cur);

        StringBuilder script = new StringBuilder();
        for (int i = 0; i < domains.size(); i++) {
            Domain d = domains.get(i);
            long newMin = d.steps[clampIndex(lows[i], d.steps.length)];
            long newMax = d.steps[clampIndex(highs[i], d.steps.length)];
            if (newMin > newMax) { long t = newMin; newMin = newMax; newMax = t; }
            writeRange(script, d.minPath, d.maxPath, newMin, newMax, cur.get(d.minPath), cur.get(d.maxPath));
        }
        return su(script.toString()) != null;
    }

    /** Current floor and limit indices for each domain, so the sliders start where the phone is now. */
    public static int[][] currentIndices(List<Domain> domains, Map<String, Long> values) {
        int[] lows = new int[domains.size()], highs = new int[domains.size()];
        for (int i = 0; i < domains.size(); i++) {
            Domain d = domains.get(i);
            lows[i] = nearestIndex(d.steps, values.getOrDefault(d.minPath, d.steps[0]));
            highs[i] = nearestIndex(d.steps, values.getOrDefault(d.maxPath, d.steps[d.steps.length - 1]));
        }
        return new int[][]{lows, highs};
    }

    // --- detection ---------------------------------------------------------------------------------------------------

    private static List<Domain> detect() {
        List<Domain> out = new ArrayList<>();

        // CPU clusters: readable without root.
        File[] policies = new File(CPUFREQ_DIR).listFiles((d, n) -> n.startsWith("policy"));
        if (policies != null) {
            java.util.Arrays.sort(policies);
            for (File p : policies) {
                String base = p.getAbsolutePath() + "/";
                String text = readText(base + "scaling_available_frequencies");
                if (text == null) text = su("cat " + base + "scaling_available_frequencies");
                long[] steps = parseSteps(text);
                if (steps.length == 0) continue;
                out.add(new Domain("cpu-" + p.getName(), "CPU " + p.getName(), "kHz",
                    base + "scaling_min_freq", base + "scaling_max_freq", steps));
            }
        }

        // GPU: devfreq needs root to list and read.
        String listing = su("ls " + DEVFREQ_DIR);
        if (listing != null) {
            for (String name : listing.trim().split("\\s+")) {
                String lower = name.toLowerCase();
                if (!lower.contains("mali") && !lower.contains("gpu")) continue;
                String base = DEVFREQ_DIR + "/" + name + "/";
                long[] steps = parseSteps(su("cat " + base + "available_frequencies"));
                if (steps.length == 0) continue;
                out.add(new Domain("gpu-" + name, "GPU " + name, "Hz",
                    base + "min_freq", base + "max_freq", steps));
            }
        }

        // Keep only domains where root can actually write both limits.
        StringBuilder probe = new StringBuilder();
        for (Domain d : out) {
            probe.append("[ -w '").append(d.minPath).append("' ] && echo '").append(d.minPath).append("'\n");
            probe.append("[ -w '").append(d.maxPath).append("' ] && echo '").append(d.maxPath).append("'\n");
        }
        String writable = su(probe.toString());
        List<String> ok = new ArrayList<>();
        if (writable != null) for (String line : writable.split("\n")) ok.add(line.trim());
        out.removeIf(d -> !ok.contains(d.minPath) || !ok.contains(d.maxPath));

        Log.d(TAG, "Detected " + out.size() + " writable clock domains");
        return out;
    }

    // --- saving and writing ------------------------------------------------------------------------------------------

    private static void saveOriginalsOnce(Context context, List<Domain> domains, Map<String, Long> cur) {
        File file = new File(context.getFilesDir(), RESTORE_FILE);
        if (file.exists()) return; // keep the first originals; never overwrite them with values we changed
        try {
            JSONArray entries = new JSONArray();
            for (Domain d : domains) {
                Long min = cur.get(d.minPath), max = cur.get(d.maxPath);
                if (min == null || max == null) continue;
                JSONObject e = new JSONObject();
                e.put("minPath", d.minPath);
                e.put("maxPath", d.maxPath);
                e.put("min", min);
                e.put("max", max);
                entries.put(e);
            }
            JSONObject o = new JSONObject();
            o.put("entries", entries);
            writeFile(file, o.toString());
        } catch (Throwable t) {
            Log.w(TAG, "could not save originals: " + t);
        }
    }

    /**
     * Writes a new floor and limit in an order the kernel accepts: the kernel refuses min > max at any moment,
     * so raise the limit first when it is going up past the current floor, otherwise lower the floor first.
     */
    private static void writeRange(StringBuilder s, String minPath, String maxPath,
                                   long newMin, long newMax, long curMin, long curMax) {
        if (newMax >= curMin) {
            s.append("echo ").append(newMax).append(" > ").append(maxPath).append('\n');
            s.append("echo ").append(newMin).append(" > ").append(minPath).append('\n');
        } else {
            s.append("echo ").append(newMin).append(" > ").append(minPath).append('\n');
            s.append("echo ").append(newMax).append(" > ").append(maxPath).append('\n');
        }
    }

    private static Map<String, Long> readRootValues(List<String> paths) {
        StringBuilder s = new StringBuilder();
        for (String p : paths) {
            s.append("echo \"").append(p).append(" $(cat ").append(p).append(")\"\n");
        }
        Map<String, Long> m = new HashMap<>();
        String out = su(s.toString());
        if (out == null) return m;
        for (String line : out.split("\n")) {
            int sp = line.lastIndexOf(' ');
            if (sp < 0) continue;
            try {
                m.put(line.substring(0, sp).trim(), Long.parseLong(line.substring(sp + 1).trim()));
            } catch (NumberFormatException ignored) {}
        }
        return m;
    }

    // --- helpers -----------------------------------------------------------------------------------------------------

    /** Runs commands in one root shell. Returns stdout, or null if root was refused or failed. */
    private static String su(String script) {
        try {
            Process p = new ProcessBuilder("su")
                .redirectError(new java.io.File("/dev/null"))
                .start();
            try (OutputStream out = p.getOutputStream()) {
                out.write((script + "\nexit\n").getBytes("UTF-8"));
            }
            String output = readAll(p.getInputStream());
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroy();
                return null;
            }
            return p.exitValue() == 0 ? output : null;
        } catch (Throwable t) {
            Log.w(TAG, "root shell failed: " + t);
            return null;
        }
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int n;
        while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        return buf.toString("UTF-8");
    }

    private static long[] parseSteps(String text) {
        if (text == null) return new long[0];
        TreeSet<Long> set = new TreeSet<>();
        for (String p : text.trim().split("\\s+")) {
            try { set.add(Long.parseLong(p)); } catch (NumberFormatException ignored) {}
        }
        long[] r = new long[set.size()];
        int i = 0;
        for (long v : set) r[i++] = v;
        return r;
    }

    private static int clampIndex(int i, int length) {
        return Math.max(0, Math.min(length - 1, i));
    }

    private static int nearestIndex(long[] steps, long value) {
        int best = 0;
        for (int i = 1; i < steps.length; i++) {
            if (Math.abs(steps[i] - value) < Math.abs(steps[best] - value)) best = i;
        }
        return best;
    }

    private static String readText(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            return readAll(in);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readFile(File f) throws java.io.IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static void writeFile(File f, String text) throws java.io.IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    private static JSONArray toJson(List<Domain> domains) throws Exception {
        JSONArray arr = new JSONArray();
        for (Domain d : domains) {
            JSONObject o = new JSONObject();
            o.put("id", d.id);
            o.put("label", d.label);
            o.put("unit", d.unit);
            o.put("minPath", d.minPath);
            o.put("maxPath", d.maxPath);
            JSONArray steps = new JSONArray();
            for (long s : d.steps) steps.put(s);
            o.put("steps", steps);
            arr.put(o);
        }
        return arr;
    }

    private static List<Domain> fromJson(JSONArray arr) throws Exception {
        List<Domain> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            JSONArray s = o.getJSONArray("steps");
            long[] steps = new long[s.length()];
            for (int j = 0; j < steps.length; j++) steps[j] = s.getLong(j);
            out.add(new Domain(o.getString("id"), o.getString("label"), o.getString("unit"),
                o.getString("minPath"), o.getString("maxPath"), steps));
        }
        return out;
    }
}
