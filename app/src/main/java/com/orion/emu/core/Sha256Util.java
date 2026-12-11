package com.orion.emu.core;
import android.content.Context;
import android.content.res.AssetManager;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

public abstract class Sha256Util {
    private static byte[] digest(InputStream io) throws Exception {
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int read;
        while ((read = io.read(buffer)) != -1) {
            sha256.update(buffer, 0, read);
        }
        return sha256.digest();
    }

    public static byte[] calculate(Context context, String file) {
        try (InputStream io = Packs.open(context, file)) {
            return digest(io);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static byte[] calculate(InputStream io) {
        try {
            return digest(io);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }    
    }

    public static String convert(byte[] hash) {
        StringBuilder sb = new StringBuilder();
        
        for (byte b : hash) {
            sb.append(String.format("%02x", b & 0xff));
        }
        
        return sb.toString();
    }

    public static boolean isEqual(byte[] a, byte[] b) {
        return Arrays.equals(a, b);
    }
    
    public static byte[] readFromFile(File sumFile) {
        Path path = sumFile.toPath();
        byte[] hash;
        
        try {
            hash = Files.readAllBytes(path);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
        
        return hash;
    }

    public static void writeToFile(File sumFile, byte[] hash) {
        Path path = sumFile.toPath();
        
        try {
            Files.write(path, hash);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
