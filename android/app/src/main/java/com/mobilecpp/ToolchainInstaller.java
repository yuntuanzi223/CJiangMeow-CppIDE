package com.mobilecpp;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ToolchainInstaller {
    private static final String TAG = "ToolchainInstaller";
    private static final String ASSET_ZIP = "toolchain.zip";
    private static final String MARKER = ".installed_v4";
    private static final int ESTIMATED_ENTRIES = 8830;

    private static volatile String state = "idle"; // idle, installing, ready, error
    private static volatile int progressDone = 0;
    private static volatile int progressTotal = ESTIMATED_ENTRIES;
    private static volatile String progressMessage = "准备初始化编译环境…";
    private static final Object LOCK = new Object();

    public static JSONObject getInstallStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state);
            o.put("done", progressDone);
            o.put("total", Math.max(1, progressTotal));
            int pct = "ready".equals(state) ? 100
                    : Math.min(99, (int) Math.round(progressDone * 100.0 / Math.max(1, progressTotal)));
            o.put("percent", pct);
            o.put("message", progressMessage);
        } catch (Exception ignored) {}
        return o;
    }

    public static File ensureInstalled(Context ctx) {
        synchronized (LOCK) {
            File root = new File(ctx.getFilesDir(), "toolchain");
            File marker = new File(root, MARKER);
            if (marker.isFile()) {
                ensureLibcxxSymlinks(root);
                chmodExecutable(new File(root, "usr/bin"));
                chmodExecutable(new File(root, "usr/libexec"));
                state = "ready";
                progressDone = progressTotal;
                progressMessage = "工具链就绪";
                return root;
            }

            state = "installing";
            progressDone = 0;
            progressTotal = ESTIMATED_ENTRIES;
            progressMessage = "首次启动，正在解压 C++ 工具链…";
            try {
                if (root.exists()) {
                    deleteRecursive(root);
                }
                if (!root.mkdirs() && !root.isDirectory()) {
                    throw new IOException("无法创建工具链目录: " + root.getAbsolutePath());
                }
                extract(ctx, root);
                progressMessage = "正在配置编译权限与标准库…";
                ensureLibcxxSymlinks(root);
                chmodExecutable(new File(root, "usr/bin"));
                chmodExecutable(new File(root, "usr/libexec"));
                if (!marker.createNewFile() && !marker.isFile()) {
                    throw new IOException("无法写入安装标记");
                }
                state = "ready";
                progressDone = progressTotal;
                progressMessage = "工具链就绪";
                Log.i(TAG, "工具链就绪: " + root.getAbsolutePath());
                return root;
            } catch (Exception e) {
                state = "error";
                progressMessage = "工具链安装失败: " + e.getMessage();
                Log.e(TAG, "工具链安装失败", e);
                return null;
            }
        }
    }

    private static void extract(Context ctx, File root) throws IOException {
        String rootCanonical = root.getCanonicalPath() + File.separator;
        byte[] buf = new byte[32768];
        int count = 0;
        try (InputStream raw = ctx.getAssets().open(ASSET_ZIP);
             ZipInputStream zin = new ZipInputStream(new BufferedInputStream(raw, 65536))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                File out = new File(root, name);
                String outCanonical = out.getCanonicalPath();
                if (!outCanonical.startsWith(rootCanonical) && !outCanonical.equals(root.getCanonicalPath())) {
                    zin.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int r;
                        while ((r = zin.read(buf)) != -1) {
                            fos.write(buf, 0, r);
                        }
                    }
                }
                zin.closeEntry();
                count++;
                if (count % 50 == 0) {
                    progressDone = count;
                    if (count > progressTotal) progressTotal = count + 100;
                    progressMessage = "正在解压编译工具链 (" + count + " / " + progressTotal + ")…";
                }
            }
        }
        progressDone = count;
        progressTotal = Math.max(count, 1);
    }

    private static void ensureLibcxxSymlinks(File root) {
        File libDir = new File(root, "usr/lib");
        File target = new File(libDir, "libc++.so");
        File shared = new File(libDir, "libc++_shared.so");
        if (!target.exists() && shared.isFile()) {
            try {
                copyFile(shared, target);
                target.setReadable(true, false);
                Log.i(TAG, "已创建 libc++.so（复制自 libc++_shared.so）");
            } catch (Exception e) {
                Log.w(TAG, "补齐 libc++.so 失败", e);
            }
        }
    }

    private static void chmodExecutable(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) {
                chmodExecutable(f);
            } else {
                try {
                    f.setReadable(true, false);
                    f.setExecutable(true, false);
                } catch (Exception e) {
                    Log.w(TAG, "设置权限失败: " + f.getName(), e);
                }
            }
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            int r;
            while ((r = fis.read(buf)) != -1) {
                fos.write(buf, 0, r);
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
