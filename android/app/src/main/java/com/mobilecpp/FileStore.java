package com.mobilecpp;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class FileStore {
    private static final String PREFS = "mobilecpp_prefs";
    private static final String KEY_SAVE_TREE_URI = "save_tree_uri";
    private static final String KEY_ENCODING = "file_encoding";
    private static final String ALLOWED_EXT_REGEX = ".*\\.(cpp|cc|cxx|c|hpp|h|hh)$";

    private static final String DEFAULT_HELLO =
            "#include <iostream>\n\nint main() {\n    std::cout << \"hello, mobilecpp\" << std::endl;\n    return 0;\n}\n";

    private final Context ctx;
    private final File internalWorkDir;
    private final SharedPreferences prefs;

    public FileStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.internalWorkDir = new File(this.ctx.getFilesDir(), "work");
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!internalWorkDir.exists()) {
            internalWorkDir.mkdirs();
        }
        seed();
    }

    private void seed() {
        File[] list = internalWorkDir.listFiles();
        if (list == null || list.length == 0) {
            try {
                writeBytes(new File(internalWorkDir, "hello.cpp"), DEFAULT_HELLO.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
    }

    public File getInternalWorkDir() {
        return internalWorkDir;
    }

    public String getEncoding() {
        String enc = prefs.getString(KEY_ENCODING, "UTF-8");
        if (!"GBK".equalsIgnoreCase(enc) && !"UTF-8".equalsIgnoreCase(enc)) {
            return "UTF-8";
        }
        return enc.toUpperCase();
    }

    public Charset getCharset() {
        try {
            return Charset.forName(getEncoding());
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    public void setEncoding(String enc) {
        if ("GBK".equalsIgnoreCase(enc)) {
            prefs.edit().putString(KEY_ENCODING, "GBK").apply();
        } else {
            prefs.edit().putString(KEY_ENCODING, "UTF-8").apply();
        }
    }

    public Uri getCustomTreeUri() {
        String raw = prefs.getString(KEY_SAVE_TREE_URI, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            Uri uri = Uri.parse(raw);
            // Verify we can still query the tree root
            String docId = DocumentsContract.getTreeDocumentId(uri);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId);
            try (Cursor c = ctx.getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    return uri;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public void setCustomTreeUri(Uri treeUri) {
        if (treeUri == null) {
            prefs.edit().remove(KEY_SAVE_TREE_URI).apply();
        } else {
            prefs.edit().putString(KEY_SAVE_TREE_URI, treeUri.toString()).apply();
        }
    }

    public void resetSaveLocation() {
        prefs.edit().remove(KEY_SAVE_TREE_URI).apply();
    }

    public String getSaveLocationDisplay() {
        Uri tree = getCustomTreeUri();
        if (tree == null) {
            return "应用默认目录 (" + internalWorkDir.getAbsolutePath() + ")";
        }
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            if (docId != null) {
                int colon = docId.indexOf(':');
                if (colon >= 0) {
                    String vol = docId.substring(0, colon);
                    String rel = docId.substring(colon + 1);
                    if ("primary".equalsIgnoreCase(vol)) {
                        return "/storage/emulated/0/" + rel;
                    }
                    return vol + ":/" + rel;
                }
                return docId;
            }
        } catch (Exception ignored) {}
        return tree.toString();
    }

    public boolean isValidRelativePath(String relPath) {
        if (relPath == null) return false;
        String p = normalizePath(relPath);
        if (p.isEmpty() || p.startsWith("/") || p.contains("..")) return false;
        String[] parts = p.split("/");
        for (String seg : parts) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.contains("\\")) {
                return false;
            }
        }
        return true;
    }

    public boolean isAllowedSourceFile(String name) {
        if (name == null) return false;
        return name.toLowerCase().matches(ALLOWED_EXT_REGEX);
    }

    public String normalizePath(String relPath) {
        if (relPath == null) return "";
        String p = relPath.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public String sanitizeFileName(String name) {
        if (name == null) return "main.cpp";
        String clean = name.trim().replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        if (slash >= 0) clean = clean.substring(slash + 1);
        clean = clean.replaceAll("[\\r\\n\\t:*?\"<>|]", "_");
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) return "main.cpp";
        return clean;
    }

    public JSONObject listFiles() {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        Uri tree = getCustomTreeUri();
        try {
            List<FileEntry> entries = new ArrayList<>();
            if (tree != null) {
                String rootDocId = DocumentsContract.getTreeDocumentId(tree);
                collectSafEntries(tree, rootDocId, "", entries, 0);
            } else {
                collectLocalEntries(internalWorkDir, "", entries, 0);
            }
            entries.sort(Comparator
                    .comparing((FileEntry e) -> !e.isDir)
                    .thenComparing(e -> e.path.toLowerCase()));
            for (FileEntry e : entries) {
                JSONObject item = new JSONObject();
                item.put("name", e.path);
                item.put("displayName", e.name);
                item.put("size", e.size);
                item.put("isDir", e.isDir);
                arr.put(item);
            }
            res.put("files", arr);
            res.put("saveLocation", getSaveLocationDisplay());
            res.put("isCustomDir", tree != null);
            res.put("encoding", getEncoding());
        } catch (Exception e) {
            putError(res, "列出文件失败: " + e.getMessage());
        }
        return res;
    }

    private void collectLocalEntries(File dir, String prefix, List<FileEntry> out, int depth) {
        if (depth > 4 || dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String n = f.getName();
            if (n.startsWith(".")) continue;
            String rel = prefix.isEmpty() ? n : (prefix + "/" + n);
            if (f.isDirectory()) {
                out.add(new FileEntry(n, rel, 0, true));
                collectLocalEntries(f, rel, out, depth + 1);
            } else if (f.isFile() && isAllowedSourceFile(n)) {
                out.add(new FileEntry(n, rel, f.length(), false));
            }
        }
    }

    private void collectSafEntries(Uri tree, String parentDocId, String prefix, List<FileEntry> out, int depth) {
        if (depth > 4) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };
        try (Cursor c = ctx.getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                if (name == null || name.startsWith(".")) continue;
                String rel = prefix.isEmpty() ? name : (prefix + "/" + name);
                boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                if (isDir) {
                    out.add(new FileEntry(name, rel, 0, true));
                    collectSafEntries(tree, docId, rel, out, depth + 1);
                } else if (isAllowedSourceFile(name)) {
                    out.add(new FileEntry(name, rel, size, false));
                }
            }
        } catch (Exception ignored) {}
    }

    public JSONObject readFile(String relPath) {
        JSONObject res = new JSONObject();
        String norm = normalizePath(relPath);
        if (!isValidRelativePath(norm)) {
            return putError(res, "文件名非法");
        }
        Uri tree = getCustomTreeUri();
        try {
            byte[] bytes;
            if (tree != null) {
                Uri fileUri = findSafDocument(tree, norm);
                if (fileUri == null) return putError(res, "文件不存在: " + norm);
                bytes = readUriBytes(fileUri);
            } else {
                File f = new File(internalWorkDir, norm);
                if (!f.isFile()) return putError(res, "文件不存在: " + norm);
                bytes = readFileBytes(f);
            }
            String content = decodeBytes(bytes);
            res.put("ok", true);
            res.put("name", norm);
            res.put("content", content);
            res.put("encoding", getEncoding());
        } catch (Exception e) {
            putError(res, "读取失败: " + e.getMessage());
        }
        return res;
    }

    public JSONObject saveFile(String relPath, String content) {
        JSONObject res = new JSONObject();
        String norm = normalizePath(relPath);
        if (!isValidRelativePath(norm) || !isAllowedSourceFile(norm)) {
            return putError(res, "文件名非法或扩展名不支持");
        }
        byte[] data = (content == null ? "" : content).getBytes(getCharset());
        Uri tree = getCustomTreeUri();
        try {
            if (tree != null) {
                Uri fileUri = ensureSafDocument(tree, norm);
                if (fileUri == null) return putError(res, "无法在所选目录创建文件: " + norm);
                writeUriBytes(fileUri, data);
                res.put("ok", true);
                res.put("savedPath", getSaveLocationDisplay() + "/" + norm);
                res.put("encoding", getEncoding());
            } else {
                File f = new File(internalWorkDir, norm);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                writeBytes(f, data);
                res.put("ok", true);
                res.put("savedPath", f.getAbsolutePath());
                res.put("encoding", getEncoding());
            }
        } catch (Exception e) {
            putError(res, "保存失败: " + e.getMessage());
        }
        return res;
    }

    public JSONObject deleteFile(String relPath) {
        JSONObject res = new JSONObject();
        String norm = normalizePath(relPath);
        if (!isValidRelativePath(norm)) {
            return putError(res, "文件名非法");
        }
        Uri tree = getCustomTreeUri();
        try {
            boolean deleted;
            if (tree != null) {
                Uri docUri = findSafDocument(tree, norm);
                if (docUri == null) return putError(res, "文件不存在");
                deleted = DocumentsContract.deleteDocument(ctx.getContentResolver(), docUri);
            } else {
                File f = new File(internalWorkDir, norm);
                if (!f.exists()) return putError(res, "文件不存在");
                deleted = deleteRecursive(f);
            }
            if (!deleted) return putError(res, "删除失败");
            res.put("ok", true);
        } catch (Exception e) {
            putError(res, "删除失败: " + e.getMessage());
        }
        return res;
    }

    public JSONObject renameFile(String oldRelPath, String newNameRaw) {
        JSONObject res = new JSONObject();
        String oldNorm = normalizePath(oldRelPath);
        if (!isValidRelativePath(oldNorm)) return putError(res, "原文件名非法");
        String newName = sanitizeFileName(newNameRaw);
        if (!isAllowedSourceFile(newName)) return putError(res, "请使用 .cpp / .c / .h 等后缀");

        String parentDir = "";
        int slash = oldNorm.lastIndexOf('/');
        if (slash >= 0) parentDir = oldNorm.substring(0, slash);
        String newNorm = parentDir.isEmpty() ? newName : (parentDir + "/" + newName);

        Uri tree = getCustomTreeUri();
        try {
            if (tree != null) {
                Uri oldUri = findSafDocument(tree, oldNorm);
                if (oldUri == null) return putError(res, "原文件不存在");
                Uri renamed = DocumentsContract.renameDocument(ctx.getContentResolver(), oldUri, newName);
                if (renamed == null) return putError(res, "重命名失败");
            } else {
                File oldFile = new File(internalWorkDir, oldNorm);
                File newFile = new File(internalWorkDir, newNorm);
                if (!oldFile.exists()) return putError(res, "原文件不存在");
                if (newFile.exists()) return putError(res, "目标文件名已存在");
                if (!oldFile.renameTo(newFile)) return putError(res, "重命名失败");
            }
            res.put("ok", true);
            res.put("newName", newNorm);
        } catch (Exception e) {
            putError(res, "重命名失败: " + e.getMessage());
        }
        return res;
    }

    public JSONObject createFolder(String relPath) {
        JSONObject res = new JSONObject();
        String norm = normalizePath(relPath);
        if (!isValidRelativePath(norm)) return putError(res, "文件夹名称非法");
        Uri tree = getCustomTreeUri();
        try {
            if (tree != null) {
                String docId = ensureSafFolder(tree, norm);
                if (docId == null) return putError(res, "创建文件夹失败");
            } else {
                File d = new File(internalWorkDir, norm);
                if (!d.exists() && !d.mkdirs()) return putError(res, "创建文件夹失败");
            }
            res.put("ok", true);
            res.put("path", norm);
        } catch (Exception e) {
            putError(res, "创建文件夹失败: " + e.getMessage());
        }
        return res;
    }

    /**
     * Sync sibling headers and source files from the same directory as activeFilePath
     * into stagingDir so clang++ can resolve local #include "foo.h" and multi-file builds.
     */
    public List<File> stageDirectoryForCompile(String activeFilePath, File stagingDir) {
        List<File> extraSources = new ArrayList<>();
        if (!stagingDir.exists()) stagingDir.mkdirs();
        String norm = normalizePath(activeFilePath);
        String dirPrefix = "";
        String activeBase = norm;
        int slash = norm.lastIndexOf('/');
        if (slash >= 0) {
            dirPrefix = norm.substring(0, slash);
            activeBase = norm.substring(slash + 1);
        }

        Uri tree = getCustomTreeUri();
        try {
            if (tree != null) {
                String parentDocId = dirPrefix.isEmpty()
                        ? DocumentsContract.getTreeDocumentId(tree)
                        : findSafFolderDocId(tree, dirPrefix);
                if (parentDocId == null) return extraSources;
                Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
                String[] proj = {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                };
                try (Cursor c = ctx.getContentResolver().query(childrenUri, proj, null, null, null)) {
                    if (c == null) return extraSources;
                    while (c.moveToNext()) {
                        String docId = c.getString(0);
                        String name = c.getString(1);
                        String mime = c.getString(2);
                        if (name == null || DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) continue;
                        if (!isAllowedSourceFile(name) || name.equals(activeBase)) continue;
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                        String text = decodeBytes(readUriBytes(docUri));
                        File dst = new File(stagingDir, name);
                        writeBytes(dst, text.getBytes(StandardCharsets.UTF_8));
                        if (isCompilableSource(name)) extraSources.add(dst);
                    }
                }
            } else {
                File dir = dirPrefix.isEmpty() ? internalWorkDir : new File(internalWorkDir, dirPrefix);
                File[] children = dir.listFiles();
                if (children == null) return extraSources;
                for (File f : children) {
                    String name = f.getName();
                    if (!f.isFile() || !isAllowedSourceFile(name) || name.equals(activeBase)) continue;
                    String text = decodeBytes(readFileBytes(f));
                    File dst = new File(stagingDir, name);
                    writeBytes(dst, text.getBytes(StandardCharsets.UTF_8));
                    if (isCompilableSource(name)) extraSources.add(dst);
                }
            }
        } catch (Exception ignored) {}
        return extraSources;
    }

    private boolean isCompilableSource(String name) {
        String low = name.toLowerCase();
        return low.endsWith(".cpp") || low.endsWith(".cc") || low.endsWith(".cxx");
    }

    public String decodeBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        // Strip UTF-8 BOM if present
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        return new String(bytes, getCharset());
    }

    public byte[] readUriBytes(Uri uri) throws IOException {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开输入流");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    public void writeUriBytes(Uri uri, byte[] data) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        try (OutputStream out = cr.openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("无法打开输出流");
            out.write(data);
            out.flush();
        } catch (Exception e) {
            // Fallback to "w" mode for providers that do not support "wt"
            try (OutputStream out = cr.openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("无法打开输出流");
                out.write(data);
                out.flush();
            }
        }
    }

    private Uri findSafDocument(Uri tree, String relPath) {
        String[] parts = relPath.split("/");
        String curDocId = DocumentsContract.getTreeDocumentId(tree);
        for (int i = 0; i < parts.length; i++) {
            String target = parts[i];
            String found = findChildDocId(tree, curDocId, target, i < parts.length - 1);
            if (found == null) return null;
            curDocId = found;
        }
        return DocumentsContract.buildDocumentUriUsingTree(tree, curDocId);
    }

    private String findSafFolderDocId(Uri tree, String relDir) {
        String[] parts = relDir.split("/");
        String curDocId = DocumentsContract.getTreeDocumentId(tree);
        for (String target : parts) {
            String found = findChildDocId(tree, curDocId, target, true);
            if (found == null) return null;
            curDocId = found;
        }
        return curDocId;
    }

    private String ensureSafFolder(Uri tree, String relDir) throws IOException {
        String[] parts = relDir.split("/");
        String curDocId = DocumentsContract.getTreeDocumentId(tree);
        for (String target : parts) {
            String found = findChildDocId(tree, curDocId, target, true);
            if (found == null) {
                Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, curDocId);
                Uri created = DocumentsContract.createDocument(
                        ctx.getContentResolver(), parentUri, DocumentsContract.Document.MIME_TYPE_DIR, target);
                if (created == null) throw new IOException("无法创建子目录: " + target);
                found = DocumentsContract.getDocumentId(created);
            }
            curDocId = found;
        }
        return curDocId;
    }

    private Uri ensureSafDocument(Uri tree, String relPath) throws IOException {
        Uri existing = findSafDocument(tree, relPath);
        if (existing != null) return existing;

        String[] parts = relPath.split("/");
        String curDocId = DocumentsContract.getTreeDocumentId(tree);
        for (int i = 0; i < parts.length - 1; i++) {
            String dirName = parts[i];
            String found = findChildDocId(tree, curDocId, dirName, true);
            if (found == null) {
                Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, curDocId);
                Uri createdDir = DocumentsContract.createDocument(
                        ctx.getContentResolver(), parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName);
                if (createdDir == null) throw new IOException("无法创建目录: " + dirName);
                found = DocumentsContract.getDocumentId(createdDir);
            }
            curDocId = found;
        }
        String fileName = parts[parts.length - 1];
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, curDocId);
        // Use application/octet-stream so Android SAF preserves the exact .cpp/.c/.h extension without appending .txt
        return DocumentsContract.createDocument(ctx.getContentResolver(), parentUri, "application/octet-stream", fileName);
    }

    private String findChildDocId(Uri tree, String parentDocId, String name, boolean mustBeDir) {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor c = ctx.getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (c == null) return null;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String disp = c.getString(1);
                String mime = c.getString(2);
                if (name.equals(disp)) {
                    boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                    if (!mustBeDir || isDir) return docId;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = fis.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    private void writeBytes(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
            fos.flush();
        }
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        return f.delete();
    }

    private JSONObject putError(JSONObject obj, String msg) {
        try { obj.put("error", msg); } catch (Exception ignored) {}
        return obj;
    }

    private static class FileEntry {
        final String name;
        final String path;
        final long size;
        final boolean isDir;

        FileEntry(String name, String path, long size, boolean isDir) {
            this.name = name;
            this.path = path;
            this.size = size;
            this.isDir = isDir;
        }
    }
}
