package com.orion.emu.contents;

import android.content.res.AssetManager;
import android.net.Uri;

import android.content.Context;
import android.util.Log;

import com.orion.emu.container.Container;
import com.orion.emu.container.Shortcut;
import com.orion.emu.container.ContainerManager;
import com.orion.emu.core.EnvVars;
import com.orion.emu.core.FileUtils;
import com.orion.emu.core.GraphicsDriverConfig;
import com.orion.emu.core.OnExtractFileListener;
import com.orion.emu.core.TarCompressorUtils;
import com.orion.emu.xenvironment.ImageFs;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONException;
import org.json.JSONObject;

public class AdrenotoolsManager {
    
    private File adrenotoolsContentDir;
    private Context mContext;
    
    public AdrenotoolsManager(Context context) {
        this.mContext = context;
        this.adrenotoolsContentDir = new File(mContext.getFilesDir(), "contents/adrenotools");
        if (!adrenotoolsContentDir.exists())
            adrenotoolsContentDir.mkdirs();
    }
    
    public String getAssetPath(String adrenotoolsDriverId) {
        return "graphics_driver/adrenotools-" + adrenotoolsDriverId + ".tzst";
    }
        
    public String getLibraryName(String adrenoToolsDriverId) {
        String libraryName = "";
        File driverPath = new File(adrenotoolsContentDir, adrenoToolsDriverId);
        try {
            File metaProfile = new File(driverPath, "meta.json");
            JSONObject jsonObject = new JSONObject(FileUtils.readString(metaProfile));
            libraryName = jsonObject.getString("libraryName");
        }
        catch (JSONException e) {
        }
        return libraryName;
    }
    
    public String getDriverName(String adrenoToolsDriverId) {
        String driverName = "";
        File driverPath = new File(adrenotoolsContentDir, adrenoToolsDriverId);
        try {
            File metaProfile = new File(driverPath, "meta.json");
            JSONObject jsonObject = new JSONObject(FileUtils.readString(metaProfile));
            driverName = jsonObject.getString("name");
        }
        catch (JSONException e) {
        }
        return driverName;
    }

    public String getDriverVersion(String adrenoToolsDriverId) {
        String driverVersion = "";
        File driverPath = new File(adrenotoolsContentDir, adrenoToolsDriverId);
        try {
            File metaProfile = new File(driverPath, "meta.json");
            JSONObject jsonObject = new JSONObject(FileUtils.readString(metaProfile));
            driverVersion = jsonObject.getString("driverVersion");
        }
        catch (JSONException e) {
        }
        return driverVersion;
    }

    public String getDriverPath(String adrenotoolsDriverId) {
        return adrenotoolsContentDir.getAbsolutePath() + "/" + adrenotoolsDriverId + "/";
    }

    private void reloadContainers(String adrenoToolsDriverId) {
        String name = getDriverName(adrenoToolsDriverId);
        if (name.isEmpty()) return;
        ContainerManager containerManager = new ContainerManager(mContext);
        for (Container container : containerManager.getContainers()) {
            HashMap<String, String> config = GraphicsDriverConfig.parseGraphicsDriverConfig(container.getGraphicsDriverConfig());
            Log.d("AdrenotoolsManager", "Checking if container driver version " + config.get("version") + " matches " + getDriverName(adrenoToolsDriverId));
            if (config.getOrDefault("version", "").equals(adrenoToolsDriverId)) {
                Log.d("AdrenotoolsManager", "Found a match for container " + container.getName());
                config.put("version", BundledTurnip.defaultDriver(mContext));
                container.setGraphicsDriverConfig(GraphicsDriverConfig.toGraphicsDriverConfig(config));
                container.saveData();
            }     
        }
        for (Shortcut shortcut : containerManager.loadShortcuts()) {
            HashMap<String, String> config = GraphicsDriverConfig.parseGraphicsDriverConfig(shortcut.getExtra("graphicsDriverConfig", shortcut.container.getGraphicsDriverConfig()));
            Log.d("AdrenotoolsManager", "Checking if shortcut driver version " + config.get("version") + " matches " + getDriverName(adrenoToolsDriverId));
            if (config.getOrDefault("version", "").equals(adrenoToolsDriverId)) {
                Log.d("AdrenotoolsManager", "Found a match for shortcut " + shortcut.name);
                config.put("version", BundledTurnip.defaultDriver(mContext));
                shortcut.putExtra("graphicsDriverConfig", GraphicsDriverConfig.toGraphicsDriverConfig(config));
                shortcut.saveData();
            }
        }
    }
    
    public void removeDriver(String adrenoToolsDriverId) {
        Log.d("AdrenotoolsManager", "Removing driver " + adrenoToolsDriverId);
        File driverPath = new File(adrenotoolsContentDir, adrenoToolsDriverId);
        reloadContainers(adrenoToolsDriverId);
        FileUtils.delete(driverPath);
    }

    public ArrayList<String> enumarateInstalledDrivers() {
        ArrayList<String> driversList = new ArrayList<>();
        
        for (File f : adrenotoolsContentDir.listFiles()) {
            boolean fromResources = isFromResources(f.getName());
            if (!fromResources && new File(f, "meta.json").exists())
                driversList.add(f.getName());
        }
        return driversList;
    }
    
    public boolean isFromResources(String adrenotoolsDriverId) {
        return com.orion.emu.core.Packs.exists(mContext, "graphics_driver/adrenotools-" + adrenotoolsDriverId + ".tzst");
    }
        
    public boolean extractDriverFromResources(String adrenotoolsDriverId) {
        return extractDriverFromResources(adrenotoolsDriverId, null);
    }

    /** Unpacks a driver Orion brings, unless it is unpacked already. */
    public boolean extractDriverFromResources(String adrenotoolsDriverId, OnExtractFileListener listener) {
        synchronized (AdrenotoolsManager.class) {
            File dst = new File(adrenotoolsContentDir, adrenotoolsDriverId);
            if (new File(dst, "meta.json").exists())
                return true;

            // unpacked beside the drivers and moved in whole, so a driver is never left half there
            File half = new File(adrenotoolsContentDir.getParentFile(), ".adrenotools-" + adrenotoolsDriverId);
            FileUtils.delete(half);
            half.mkdirs();
            String src = getAssetPath(adrenotoolsDriverId);
            Log.d("AdrenotoolsManager", "Extracting " + src + " to " + dst.getAbsolutePath());
            boolean done = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, mContext, src, half, listener);
            if (done) {
                FileUtils.delete(dst);
                done = half.renameTo(dst);
            }
            if (!done) FileUtils.delete(half);
            return done;
        }
    }

    /** Unpacks the drivers Orion brings for this phone and clears away those it no longer brings. */
    public void bringBundled() {
        for (String retired : BundledTurnip.retired())
            FileUtils.delete(new File(adrenotoolsContentDir, retired));
        for (String driver : BundledTurnip.fitting(mContext))
            extractDriverFromResources(driver);
    }
    
    /** Installs a driver from a zip; returns its name, or "" when the zip is no driver or the driver is there already. */
    public String installDriver(Uri driverUri) {
        File tmpDir = new File(adrenotoolsContentDir, "tmp");
        FileUtils.delete(tmpDir);
        tmpDir.mkdirs();
        String name = "";

        try (ZipInputStream zis = new ZipInputStream(mContext.getContentResolver().openInputStream(driverUri))) {
            String root = tmpDir.getCanonicalPath() + File.separator;
            for (ZipEntry entry = zis.getNextEntry(); entry != null; entry = zis.getNextEntry()) {
                if (entry.isDirectory()) continue;
                File dstFile = new File(tmpDir, entry.getName());
                // a zip may name files outside of the folder it is unpacked in
                if (!dstFile.getCanonicalPath().startsWith(root)) throw new IOException("Entry outside of the package");
                dstFile.getParentFile().mkdirs();
                Files.copy(zis, dstFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            String wanted = getDriverName(tmpDir.getName());
            if (!wanted.isEmpty() && !wanted.equals("tmp") && !wanted.contains("/") && !wanted.contains("..")) {
                // the name is kept in settings that are written as "key=value;..."
                String id = freeName(wanted.replace(';', '-').replace('=', '-').trim(), tmpDir);
                if (id != null && tmpDir.renameTo(new File(adrenotoolsContentDir, id))) name = id;
            }
        }
        catch (IOException | RuntimeException e) {
            Log.d("AdrenotoolsManager", "Failed to install driver, a valid driver has not been selected", e);
        }
        if (tmpDir.exists()) FileUtils.delete(tmpDir);

        return name;
    }

    /**
     * The folder for the driver unpacked in [added]: its name, or its name and version when another build has that already, as builds of one driver
     * often all carry one name. Null when this very build is there.
     */
    private String freeName(String wanted, File added) throws IOException {
        if (wanted.isEmpty()) return null;
        if (!new File(adrenotoolsContentDir, wanted).exists()) return wanted;
        String version = "";
        try {
            version = new JSONObject(FileUtils.readString(new File(added, "meta.json"))).optString("packageVersion", "");
        } catch (JSONException e) {
        }
        String base = version.length() < 3 ? wanted : wanted + " " + version.replace('/', '-').replace(';', '-').replace('=', '-');
        String name = base;
        for (int number = 2; ; number++) {
            File there = new File(adrenotoolsContentDir, name);
            if (!there.exists()) return name;
            if (sameBuild(there, added)) return null;
            name = base + " " + number;
        }
    }

    private boolean sameBuild(File installed, File added) throws IOException {
        File[] files = added.listFiles();
        if (files == null) return false;
        byte[] a = new byte[8192];
        byte[] b = new byte[8192];
        for (File file : files) {
            if (!file.getName().endsWith(".so")) continue;
            File other = new File(installed, file.getName());
            if (!other.isFile() || other.length() != file.length()) return false;
            try (InputStream inA = new java.io.FileInputStream(other); InputStream inB = new java.io.FileInputStream(file)) {
                while (true) {
                    int readA = readFully(inA, a);
                    int readB = readFully(inB, b);
                    if (readA != readB) return false;
                    if (readA == 0) break;
                    for (int i = 0; i < readA; i++) {
                        if (a[i] != b[i]) return false;
                    }
                }
            }
        }
        return true;
    }

    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    public void setDriverById(EnvVars envVars, ImageFs imagefs, String adrenotoolsDriverId) {
        boolean isFromResources = isFromResources(adrenotoolsDriverId);
        // an update of Orion brings new drivers without unpacking the system files again
        if (isFromResources) extractDriverFromResources(adrenotoolsDriverId);

        if (isFromResources || enumarateInstalledDrivers().contains(adrenotoolsDriverId)) {
            String driverPath = getDriverPath(adrenotoolsDriverId);

            if (!getLibraryName(adrenotoolsDriverId).equals("")) {
                envVars.put("ADRENOTOOLS_DRIVER_PATH", driverPath);
                envVars.put("ADRENOTOOLS_HOOKS_PATH", imagefs.getLibDir());
                envVars.put("ADRENOTOOLS_DRIVER_NAME", getLibraryName(adrenotoolsDriverId));

                File orionDir = new File(com.orion.emu.core.OrionPaths.DEFAULT_ORION_PATH);
                File qglConfig = new File(orionDir, "qgl_config.txt");
                if (qglConfig.exists())
                    envVars.put("ADRENOTOOLS_REDIRECT_DIR", orionDir.getAbsolutePath() + "/");
            }
        }
    }
 }
