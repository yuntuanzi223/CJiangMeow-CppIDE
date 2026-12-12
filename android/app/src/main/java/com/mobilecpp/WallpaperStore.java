package com.mobilecpp;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class WallpaperStore {
    private static final String PREFS = "mobilecpp_wp_prefs";
    private static final String KEY_LIB_TREE_URI = "wp_lib_tree_uri";

    private final Context ctx;
    private final SharedPreferences prefs;
    private final File webBgDir;
    private final File mediaBgDir;
    private final Map<String, Uri> thumbUriMap = new ConcurrentHashMap<>();
    private final Map<String, WallpaperItem> itemMap = new ConcurrentHashMap<>();

    public WallpaperStore(Context ctx, File mediaBgDir) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.mediaBgDir = mediaBgDir;
        this.webBgDir = new File(this.ctx.getFilesDir(), "web_wallpaper");
        if (!webBgDir.exists()) webBgDir.mkdirs();
    }

    public Uri getLibraryTreeUri() {
        String raw = prefs.getString(KEY_LIB_TREE_URI, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            Uri uri = Uri.parse(raw);
            String docId = DocumentsContract.getTreeDocumentId(uri);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId);
            try (Cursor c = ctx.getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                if (c != null && c.moveToFirst()) return uri;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public void setLibraryTreeUri(Uri treeUri) {
        if (treeUri == null) prefs.edit().remove(KEY_LIB_TREE_URI).apply();
        else prefs.edit().putString(KEY_LIB_TREE_URI, treeUri.toString()).apply();
    }

    public String getLibraryDisplayPath() {
        Uri tree = getLibraryTreeUri();
        if (tree == null) return "未选择壁纸文件夹";
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            if (docId != null) {
                int colon = docId.indexOf(':');
                if (colon >= 0) {
                    String vol = docId.substring(0, colon);
                    String rel = docId.substring(colon + 1);
                    return "primary".equalsIgnoreCase(vol) ? ("/storage/emulated/0/" + rel) : (vol + ":/" + rel);
                }
                return docId;
            }
        } catch (Exception ignored) {}
        return tree.toString();
    }

    /**
     * Scan the user-selected SAF directory for Wallpaper Engine folders (with project.json),
     * standalone web wallpaper folders (with index.html), and standalone video/image files.
     */
    public JSONObject scanLibrary() {
        JSONObject res = new JSONObject();
        JSONArray arr = new JSONArray();
        thumbUriMap.clear();
        itemMap.clear();
        Uri tree = getLibraryTreeUri();
        try {
            res.put("libraryPath", getLibraryDisplayPath());
            res.put("hasLibrary", tree != null);
            if (tree == null) {
                res.put("items", arr);
                return res;
            }
            String rootDocId = DocumentsContract.getTreeDocumentId(tree);
            List<DocNode> children = listChildren(tree, rootDocId);
            int seq = 0;

            // Check if root itself is a single wallpaper folder (has project.json or index.html)
            WallpaperItem rootWp = inspectFolderAsWallpaper(tree, rootDocId, "当前目录壁纸", children, "wp_root");
            if (rootWp != null) {
                itemMap.put(rootWp.id, rootWp);
                arr.put(rootWp.toJson());
            }

            for (DocNode child : children) {
                if (child.name == null || child.name.startsWith(".")) continue;
                if (child.isDir) {
                    List<DocNode> sub = listChildren(tree, child.docId);
                    WallpaperItem wp = inspectFolderAsWallpaper(tree, child.docId, child.name, sub, "wp_" + (++seq));
                    if (wp != null) {
                        itemMap.put(wp.id, wp);
                        arr.put(wp.toJson());
                    }
                } else {
                    String kind = classifyMediaExt(child.name);
                    if (kind != null) {
                        String id = "wp_" + (++seq);
                        Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, child.docId);
                        String thumbUrl = "";
                        if ("image".equals(kind)) {
                            thumbUriMap.put(id, fileUri);
                            thumbUrl = "mcpwpthumb://" + id;
                        }
                        WallpaperItem item = new WallpaperItem(id, stripExt(child.name), kind, fileUri, null, null, child.name, thumbUrl);
                        itemMap.put(id, item);
                        arr.put(item.toJson());
                    }
                }
            }
            res.put("items", arr);
            res.put("ok", true);
        } catch (Exception e) {
            try { res.put("error", "扫描壁纸库失败: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    private WallpaperItem inspectFolderAsWallpaper(Uri tree, String folderDocId, String folderName,
                                                   List<DocNode> files, String id) {
        DocNode projNode = null;
        DocNode indexHtmlNode = null;
        DocNode previewNode = null;
        DocNode firstVideo = null;
        DocNode firstImage = null;

        for (DocNode f : files) {
            if (f.isDir || f.name == null) continue;
            String low = f.name.toLowerCase();
            if ("project.json".equals(low)) projNode = f;
            else if ("index.html".equals(low) || "index.htm".equals(low)) indexHtmlNode = f;
            else if (low.startsWith("preview.") && isImageExt(low)) previewNode = f;
            else if (firstVideo == null && isVideoExt(low)) firstVideo = f;
            else if (firstImage == null && isImageExt(low)) firstImage = f;
        }

        String title = folderName;
        String kind = null;
        String entryFile = null;

        if (projNode != null) {
            try {
                Uri projUri = DocumentsContract.buildDocumentUriUsingTree(tree, projNode.docId);
                String jsonStr = new String(readUriBytes(projUri), StandardCharsets.UTF_8);
                JSONObject pj = new JSONObject(jsonStr);
                String t = pj.optString("title", "").trim();
                if (!t.isEmpty()) title = t;
                String rawType = pj.optString("type", "").toLowerCase();
                String file = pj.optString("file", "").trim();
                String preview = pj.optString("preview", "").trim();
                if (!preview.isEmpty() && previewNode == null) {
                    for (DocNode f : files) {
                        if (preview.equalsIgnoreCase(f.name)) { previewNode = f; break; }
                    }
                }
                if ("video".equals(rawType)) {
                    kind = "video";
                    entryFile = file;
                } else if ("web".equals(rawType)) {
                    kind = "web";
                    entryFile = file.isEmpty() ? "index.html" : file;
                } else if ("scene".equals(rawType)) {
                    kind = "scene";
                    entryFile = file;
                } else if (!file.isEmpty()) {
                    String k = classifyMediaExt(file);
                    if (k != null) { kind = k; entryFile = file; }
                    else if (file.toLowerCase().endsWith(".html") || file.toLowerCase().endsWith(".htm")) {
                        kind = "web"; entryFile = file;
                    }
                }
            } catch (Exception ignored) {}
        }

        if (kind == null) {
            if (indexHtmlNode != null) {
                kind = "web";
                entryFile = indexHtmlNode.name;
            } else if (firstVideo != null) {
                kind = "video";
                entryFile = firstVideo.name;
            } else if (firstImage != null) {
                kind = "image";
                entryFile = firstImage.name;
            } else {
                return null;
            }
        }

        String thumbUrl = "";
        Uri previewUri = null;
        if (previewNode != null) {
            previewUri = DocumentsContract.buildDocumentUriUsingTree(tree, previewNode.docId);
            thumbUriMap.put(id, previewUri);
            thumbUrl = "mcpwpthumb://" + id;
        } else if ("image".equals(kind) && firstImage != null) {
            previewUri = DocumentsContract.buildDocumentUriUsingTree(tree, firstImage.docId);
            thumbUriMap.put(id, previewUri);
            thumbUrl = "mcpwpthumb://" + id;
        }

        Uri entryUri = null;
        if ("video".equals(kind) || "image".equals(kind)) {
            DocNode target = findChildByName(files, entryFile);
            if (target == null) target = "video".equals(kind) ? firstVideo : firstImage;
            if (target != null) entryUri = DocumentsContract.buildDocumentUriUsingTree(tree, target.docId);
            else return null;
        } else if ("scene".equals(kind)) {
            // Scene (.mpkg/scene.pkg) cannot be rendered natively without WE engine; allow preview image fallback
            entryUri = previewUri;
        }

        return new WallpaperItem(id, title, kind, entryUri, tree, folderDocId, entryFile, thumbUrl);
    }

    /**
     * Apply a wallpaper from the scanned library by id.
     */
    public JSONObject applyLibraryWallpaper(String id) {
        JSONObject res = new JSONObject();
        WallpaperItem item = itemMap.get(id);
        if (item == null) {
            try { res.put("error", "未找到该壁纸项，请先刷新壁纸库"); } catch (Exception ignored) {}
            return res;
        }
        try {
            if ("web".equals(item.kind)) {
                return importWebFolder(item.treeUri, item.folderDocId, item.entryFile, item.title);
            } else if ("video".equals(item.kind) || "image".equals(item.kind)) {
                return copyMediaToBgDir(item.fileUri, item.entryFile, item.kind, item.title);
            } else if ("scene".equals(item.kind)) {
                if (item.fileUri != null) {
                    JSONObject r = copyMediaToBgDir(item.fileUri, "preview.jpg", "image", item.title);
                    r.put("note", "Scene(.pkg) 动态场景依赖 Wallpaper Engine 专有渲染器，已为您应用该壁纸的高清预览图");
                    return r;
                }
                res.put("error", "该壁纸为 Wallpaper Engine 专有 Scene 格式且无预览图，无法直接解析");
                return res;
            }
            res.put("error", "不支持的壁纸类型: " + item.kind);
        } catch (Exception e) {
            try { res.put("error", "应用壁纸失败: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    /**
     * Import a standalone HTML/JS/CSS web wallpaper directory directly from SAF tree URI.
     */
    public JSONObject importWebFolderFromTree(Uri treeUri) {
        try {
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            List<DocNode> children = listChildren(treeUri, rootDocId);
            String entry = "index.html";
            String title = "本地网页壁纸";
            for (DocNode n : children) {
                if (!n.isDir && "project.json".equalsIgnoreCase(n.name)) {
                    try {
                        JSONObject pj = new JSONObject(new String(
                                readUriBytes(DocumentsContract.buildDocumentUriUsingTree(treeUri, n.docId)), StandardCharsets.UTF_8));
                        if (!pj.optString("title", "").isEmpty()) title = pj.optString("title");
                        if (!pj.optString("file", "").isEmpty()) entry = pj.optString("file");
                    } catch (Exception ignored) {}
                }
            }
            return importWebFolder(treeUri, rootDocId, entry, title);
        } catch (Exception e) {
            JSONObject r = new JSONObject();
            try { r.put("error", "导入网页壁纸失败: " + e.getMessage()); } catch (Exception ignored) {}
            return r;
        }
    }

    private JSONObject importWebFolder(Uri treeUri, String folderDocId, String entryFile, String title) throws Exception {
        JSONObject res = new JSONObject();
        deleteRecursive(webBgDir);
        webBgDir.mkdirs();
        int[] copied = {0};
        copySafFolderRecursive(treeUri, folderDocId, webBgDir, 0, copied);
        String entry = (entryFile == null || entryFile.isEmpty()) ? "index.html" : entryFile.replace('\\', '/');
        while (entry.startsWith("/")) entry = entry.substring(1);
        File check = new File(webBgDir, entry);
        if (!check.isFile()) {
            // Fallback search for index.html
            File idx = new File(webBgDir, "index.html");
            if (idx.isFile()) entry = "index.html";
            else throw new IOException("目录中未找到入口文件: " + entry);
        }
        res.put("ok", true);
        res.put("kind", "web");
        res.put("title", title);
        res.put("url", "mcpwp://current/" + entry + "?t=" + System.currentTimeMillis());
        res.put("fileCount", copied[0]);
        return res;
    }

    private void copySafFolderRecursive(Uri tree, String parentDocId, File dstDir, int depth, int[] count) throws IOException {
        if (depth > 5 || count[0] > 400) return;
        List<DocNode> children = listChildren(tree, parentDocId);
        byte[] buf = new byte[16384];
        for (DocNode c : children) {
            if (c.name == null || c.name.startsWith(".")) continue;
            if (c.isDir) {
                File sub = new File(dstDir, c.name);
                sub.mkdirs();
                copySafFolderRecursive(tree, c.docId, sub, depth + 1, count);
            } else {
                // Skip huge >50MB files inside web folders to avoid OOM/disk exhaustion
                if (c.size > 50L * 1024 * 1024) continue;
                Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, c.docId);
                File dst = new File(dstDir, c.name);
                try (InputStream in = ctx.getContentResolver().openInputStream(fileUri);
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    if (in == null) continue;
                    int r;
                    while ((r = in.read(buf)) != -1) fos.write(buf, 0, r);
                }
                count[0]++;
            }
        }
    }

    private JSONObject copyMediaToBgDir(Uri fileUri, String nameHint, String kind, String title) throws Exception {
        JSONObject res = new JSONObject();
        if (!mediaBgDir.exists()) mediaBgDir.mkdirs();
        File[] olds = mediaBgDir.listFiles();
        if (olds != null) {
            for (File o : olds) o.delete();
        }
        String ext = ".jpg";
        if (nameHint != null) {
            int dot = nameHint.lastIndexOf('.');
            if (dot >= 0 && dot < nameHint.length() - 1) ext = nameHint.substring(dot).toLowerCase();
        } else if ("video".equals(kind)) {
            ext = ".mp4";
        }
        String fileName = "current" + ext;
        File dst = new File(mediaBgDir, fileName);
        byte[] buf = new byte[32768];
        try (InputStream in = ctx.getContentResolver().openInputStream(fileUri);
             FileOutputStream fos = new FileOutputStream(dst)) {
            if (in == null) throw new IOException("无法打开壁纸文件");
            int r;
            while ((r = in.read(buf)) != -1) fos.write(buf, 0, r);
        }
        res.put("ok", true);
        res.put("kind", kind);
        res.put("title", title);
        res.put("url", "mcpbg://" + fileName + "?t=" + System.currentTimeMillis());
        return res;
    }

    /**
     * Serve web wallpaper files for mcpwp://current/... and thumbnails for mcpwpthumb://...
     */
    public WebResourceResponse interceptRequest(Uri uri) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        if ("mcpwp".equals(scheme)) {
            String path = uri.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) path = "/index.html";
            if (path.startsWith("/")) path = path.substring(1);
            try {
                File f = new File(webBgDir, path);
                String rootCan = webBgDir.getCanonicalPath() + File.separator;
                if (f.isFile() && f.getCanonicalPath().startsWith(rootCan)) {
                    String mime = guessWebMime(f.getName());
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Access-Control-Allow-Origin", "*");
                    return new WebResourceResponse(mime, "utf-8", 200, "OK", headers, new FileInputStream(f));
                }
            } catch (Exception ignored) {}
        } else if ("mcpwpthumb".equals(scheme)) {
            String id = uri.getHost();
            if (id != null) {
                Uri fileUri = thumbUriMap.get(id);
                if (fileUri != null) {
                    try {
                        InputStream in = ctx.getContentResolver().openInputStream(fileUri);
                        if (in != null) {
                            String mime = ctx.getContentResolver().getType(fileUri);
                            if (mime == null || mime.isEmpty()) mime = "image/jpeg";
                            return new WebResourceResponse(mime, null, in);
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private List<DocNode> listChildren(Uri tree, String parentDocId) {
        List<DocNode> out = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };
        try (Cursor c = ctx.getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (c == null) return out;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                out.add(new DocNode(docId, name, isDir, size));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private DocNode findChildByName(List<DocNode> list, String name) {
        if (name == null || name.isEmpty()) return null;
        for (DocNode n : list) {
            if (!n.isDir && name.equalsIgnoreCase(n.name)) return n;
        }
        return null;
    }

    private byte[] readUriBytes(Uri uri) throws IOException {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开流");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    private String classifyMediaExt(String name) {
        String low = name.toLowerCase();
        if (isVideoExt(low)) return "video";
        if (isImageExt(low)) return "image";
        return null;
    }

    private boolean isVideoExt(String low) {
        return low.endsWith(".mp4") || low.endsWith(".webm") || low.endsWith(".mov") || low.endsWith(".mkv");
    }

    private boolean isImageExt(String low) {
        return low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png")
                || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".bmp");
    }

    private String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private String guessWebMime(String name) {
        String low = name.toLowerCase();
        if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html";
        if (low.endsWith(".js") || low.endsWith(".mjs")) return "application/javascript";
        if (low.endsWith(".css")) return "text/css";
        if (low.endsWith(".json")) return "application/json";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".mp4")) return "video/mp4";
        if (low.endsWith(".webm")) return "video/webm";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".ogg")) return "audio/ogg";
        if (low.endsWith(".woff2")) return "font/woff2";
        if (low.endsWith(".woff")) return "font/woff";
        if (low.endsWith(".ttf")) return "font/ttf";
        if (low.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static class DocNode {
        final String docId;
        final String name;
        final boolean isDir;
        final long size;

        DocNode(String docId, String name, boolean isDir, long size) {
            this.docId = docId;
            this.name = name;
            this.isDir = isDir;
            this.size = size;
        }
    }

    private static class WallpaperItem {
        final String id;
        final String title;
        final String kind; // video, image, web, scene
        final Uri fileUri;
        final Uri treeUri;
        final String folderDocId;
        final String entryFile;
        final String thumbUrl;

        WallpaperItem(String id, String title, String kind, Uri fileUri, Uri treeUri,
                      String folderDocId, String entryFile, String thumbUrl) {
            this.id = id;
            this.title = title;
            this.kind = kind;
            this.fileUri = fileUri;
            this.treeUri = treeUri;
            this.folderDocId = folderDocId;
            this.entryFile = entryFile;
            this.thumbUrl = thumbUrl;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("title", title);
                o.put("kind", kind);
                o.put("entryFile", entryFile == null ? "" : entryFile);
                o.put("thumbUrl", thumbUrl == null ? "" : thumbUrl);
            } catch (Exception ignored) {}
            return o;
        }
    }
}
