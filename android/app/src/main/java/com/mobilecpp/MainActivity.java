package com.mobilecpp;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {
    private static final int REQ_PICK_BG = 1001;
    private static final int REQ_PICK_CPP = 1002;
    private static final int REQ_PICK_SAVE_DIR = 1003;
    private static final int REQ_SAVE_AS = 1004;
    private static final int REQ_EXPORT_C = 1005;
    private static final int REQ_PICK_AI_IMAGE = 1006;
    private static final int REQ_PICK_WP_LIB = 1007;
    private static final int REQ_PICK_WEB_WP = 1008;

    private WebView web;
    private FileStore store;
    private CompilerEngine engine;
    private DynamicTracer tracer;
    private AiClient aiClient;
    private WallpaperStore wallpaperStore;
    private File bgDir;
    private final Map<String, String> bgMime = new ConcurrentHashMap<>();
    private volatile String lastBgKind = "image";
    private volatile String pendingSaveContent = "";
    private volatile String pendingSaveName = "main.cpp";

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        store = new FileStore(this);
        bgDir = new File(getFilesDir(), "background");
        if (!bgDir.exists()) bgDir.mkdirs();
        loadBackgroundRegistry();

        engine = new CompilerEngine(this, store, payload -> sendToJs("window.__onRunEvent", payload));
        tracer = new DynamicTracer(this, store, engine);
        aiClient = new AiClient(this);
        wallpaperStore = new WallpaperStore(this, bgDir);

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setDefaultTextEncodingName("utf-8");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null) {
                    WebResourceResponse wpResp = wallpaperStore.interceptRequest(uri);
                    if (wpResp != null) return wpResp;
                }
                if (uri != null && "mcpbg".equals(uri.getScheme())) {
                    String name = uri.getHost();
                    if (name == null || name.isEmpty()) {
                        String p = uri.getPath();
                        if (p != null && p.startsWith("/")) name = p.substring(1);
                    }
                    if (name != null) {
                        File f = new File(bgDir, store.sanitizeFileName(name));
                        if (f.isFile()) {
                            try {
                                String mime = bgMime.getOrDefault(f.getName(), guessMime(f.getName()));
                                return new WebResourceResponse(mime, null, new FileInputStream(f));
                            } catch (Exception ignored) {}
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("提示")
                        .setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("确认")
                        .setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                EditText et = new EditText(MainActivity.this);
                et.setInputType(InputType.TYPE_CLASS_TEXT);
                et.setText(defaultValue == null ? "" : defaultValue);
                et.setSelectAllOnFocus(true);
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("输入")
                        .setMessage(message)
                        .setView(et)
                        .setPositiveButton("确定", (d, w) -> result.confirm(et.getText().toString()))
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "nativeApp");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) {
            runOnUiThread(() -> web.evaluateJavascript("window.__onAppPause && window.__onAppPause();", null));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            runOnUiThread(() -> web.evaluateJavascript("window.__onAppResume && window.__onAppResume();", null));
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null) {
            web.evaluateJavascript("window.__onBackPressed ? window.__onBackPressed() : false;", val -> {
                if (!"true".equals(val)) {
                    super.onBackPressed();
                }
            });
        } else {
            super.onBackPressed();
        }
    }

    private void loadBackgroundRegistry() {
        File[] files = bgDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile()) {
                bgMime.put(f.getName(), guessMime(f.getName()));
            }
        }
    }

    private String guessMime(String name) {
        String low = name.toLowerCase();
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".bmp")) return "image/bmp";
        if (low.endsWith(".mp4")) return "video/mp4";
        if (low.endsWith(".webm")) return "video/webm";
        if (low.endsWith(".mov")) return "video/quicktime";
        return "application/octet-stream";
    }

    private String extOf(String name, String mime, String kind) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                return name.substring(dot).toLowerCase();
            }
        }
        if (mime != null) {
            if (mime.contains("png")) return ".png";
            if (mime.contains("jpeg") || mime.contains("jpg")) return ".jpg";
            if (mime.contains("gif")) return ".gif";
            if (mime.contains("webp")) return ".webp";
            if (mime.contains("mp4")) return ".mp4";
            if (mime.contains("webm")) return ".webm";
            if (mime.contains("quicktime")) return ".mov";
        }
        return "video".equals(kind) ? ".mp4" : ".jpg";
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            return slash >= 0 ? last.substring(slash + 1) : last;
        }
        return null;
    }

    private void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int r;
        while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        out.flush();
    }

    private void sendToJs(String fn, JSONObject payload) {
        String js = fn + " && " + fn + "(" + payload.toString() + ");";
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQ_PICK_BG) {
            handleBackground(uri);
        } else if (requestCode == REQ_PICK_CPP) {
            handleCppImport(uri);
        } else if (requestCode == REQ_PICK_SAVE_DIR) {
            handleSaveDirPicked(uri, data);
        } else if (requestCode == REQ_SAVE_AS) {
            handleSaveAs(uri, false);
        } else if (requestCode == REQ_EXPORT_C) {
            handleSaveAs(uri, true);
        } else if (requestCode == REQ_PICK_AI_IMAGE) {
            handleAiImagePicked(uri);
        } else if (requestCode == REQ_PICK_WP_LIB) {
            handleWallpaperLibPicked(uri, data);
        } else if (requestCode == REQ_PICK_WEB_WP) {
            handleWebWallpaperPicked(uri);
        }
    }

    private void handleWallpaperLibPicked(Uri treeUri, Intent data) {
        new Thread(() -> {
            try {
                int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                if (flags == 0) flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
                getContentResolver().takePersistableUriPermission(treeUri, flags);
                wallpaperStore.setLibraryTreeUri(treeUri);
                JSONObject scan = wallpaperStore.scanLibrary();
                sendToJs("window.__onWallpaperLibraryReady", scan);
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("error", "读取壁纸目录失败: " + e.getMessage()); } catch (Exception ignored) {}
                sendToJs("window.__onWallpaperLibraryReady", err);
            }
        }).start();
    }

    private void handleWebWallpaperPicked(Uri treeUri) {
        new Thread(() -> {
            JSONObject res = wallpaperStore.importWebFolderFromTree(treeUri);
            sendToJs("window.__onBackground", res);
        }).start();
    }

    private void handleAiImagePicked(Uri uri) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            try {
                byte[] raw = store.readUriBytes(uri);
                Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                if (bmp == null) throw new IOException("无法解码所选图片");
                int w = bmp.getWidth(), h = bmp.getHeight();
                int maxSide = 1280;
                if (w > maxSide || h > maxSide) {
                    float scale = Math.min((float) maxSide / w, (float) maxSide / h);
                    int nw = Math.max(1, Math.round(w * scale));
                    int nh = Math.max(1, Math.round(h * scale));
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                    if (scaled != bmp) bmp.recycle();
                    bmp = scaled;
                    w = nw;
                    h = nh;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
                bmp.recycle();
                String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                String name = queryName(uri);
                res.put("ok", true);
                res.put("dataUrl", "data:image/jpeg;base64," + b64);
                res.put("name", name != null ? name : "problem.jpg");
                res.put("width", w);
                res.put("height", h);
            } catch (Exception e) {
                try { res.put("error", "图片处理失败: " + e.getMessage()); } catch (Exception ignored) {}
            }
            sendToJs("window.__onAiImagePicked", res);
        }).start();
    }

    private void handleBackground(Uri uri) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            try {
                String kind = lastBgKind;
                String name = queryName(uri);
                String mime = getContentResolver().getType(uri);
                String ext = extOf(name, mime, kind);
                File[] olds = bgDir.listFiles();
                if (olds != null) {
                    for (File o : olds) o.delete();
                }
                String fileName = "current" + ext;
                File dst = new File(bgDir, fileName);
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    if (in == null) throw new IOException("无法读取所选媒体");
                    copyStream(in, fos);
                }
                String finalMime = (mime != null && !mime.isEmpty()) ? mime : guessMime(fileName);
                bgMime.put(fileName, finalMime);
                res.put("url", "mcpbg://" + fileName + "?t=" + System.currentTimeMillis());
                res.put("kind", kind);
            } catch (Exception e) {
                try { res.put("error", e.getMessage()); } catch (Exception ignored) {}
            }
            sendToJs("window.__onBackground", res);
        }).start();
    }

    private void handleCppImport(Uri uri) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            try {
                String name = queryName(uri);
                if (name == null || name.isEmpty()) name = "imported.cpp";
                name = store.sanitizeFileName(name);
                if (!store.isAllowedSourceFile(name)) {
                    name = name + ".cpp";
                }
                byte[] bytes = store.readUriBytes(uri);
                String content = store.decodeBytes(bytes);
                JSONObject saved = store.saveFile(name, content);
                if (saved.has("error")) {
                    res.put("error", saved.getString("error"));
                } else {
                    res.put("ok", true);
                    res.put("name", name);
                    res.put("encoding", store.getEncoding());
                }
            } catch (Exception e) {
                try { res.put("error", e.getMessage()); } catch (Exception ignored) {}
            }
            sendToJs("window.__onCppImported", res);
        }).start();
    }

    private void handleSaveDirPicked(Uri treeUri, Intent data) {
        JSONObject res = new JSONObject();
        try {
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (flags == 0) {
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            }
            getContentResolver().takePersistableUriPermission(treeUri, flags);
            store.setCustomTreeUri(treeUri);
            res.put("ok", true);
            res.put("saveLocation", store.getSaveLocationDisplay());
        } catch (Exception e) {
            try { res.put("error", "设置保存位置失败: " + e.getMessage()); } catch (Exception ignored) {}
        }
        sendToJs("window.__onSaveDirPicked", res);
    }

    private void handleSaveAs(Uri targetUri, boolean isExportC) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            try {
                byte[] bytes = (pendingSaveContent == null ? "" : pendingSaveContent).getBytes(store.getCharset());
                store.writeUriBytes(targetUri, bytes);
                String disp = queryName(targetUri);
                res.put("ok", true);
                res.put("name", disp != null ? disp : pendingSaveName);
                res.put("uri", targetUri.toString());
                res.put("isExportC", isExportC);
            } catch (Exception e) {
                try { res.put("error", e.getMessage()); } catch (Exception ignored) {}
            }
            sendToJs("window.__onSaveAsDone", res);
        }).start();
    }

    public class Bridge {
        @JavascriptInterface
        public String listFiles() {
            return store.listFiles().toString();
        }

        @JavascriptInterface
        public String readFile(String name) {
            return store.readFile(name).toString();
        }

        @JavascriptInterface
        public String saveFile(String name, String content) {
            return store.saveFile(name, content).toString();
        }

        @JavascriptInterface
        public String deleteFile(String name) {
            return store.deleteFile(name).toString();
        }

        @JavascriptInterface
        public String renameFile(String oldName, String newName) {
            return store.renameFile(oldName, newName).toString();
        }

        @JavascriptInterface
        public String createFolder(String folderPath) {
            return store.createFolder(folderPath).toString();
        }

        @JavascriptInterface
        public String getSettings() {
            JSONObject o = new JSONObject();
            try {
                o.put("saveLocation", store.getSaveLocationDisplay());
                o.put("isCustomDir", store.getCustomTreeUri() != null);
                o.put("encoding", store.getEncoding());
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public String setEncoding(String enc) {
            store.setEncoding(enc);
            return getSettings();
        }

        @JavascriptInterface
        public String resetSaveLocation() {
            store.resetSaveLocation();
            return getSettings();
        }

        @JavascriptInterface
        public void pickSaveDirectory() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_SAVE_DIR);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开目录选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onSaveDirPicked", o);
                }
            });
        }

        @JavascriptInterface
        public void saveAs(String suggestedName, String content) {
            pendingSaveName = store.sanitizeFileName(suggestedName);
            pendingSaveContent = content == null ? "" : content;
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_TITLE, pendingSaveName);
                    startActivityForResult(i, REQ_SAVE_AS);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开另存为对话框: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onSaveAsDone", o);
                }
            });
        }

        @JavascriptInterface
        public void exportAsC(String currentName, String content) {
            String base = store.sanitizeFileName(currentName);
            int dot = base.lastIndexOf('.');
            String cName = (dot > 0 ? base.substring(0, dot) : base) + ".c";
            pendingSaveName = cName;
            pendingSaveContent = content == null ? "" : content;
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_TITLE, cName);
                    startActivityForResult(i, REQ_EXPORT_C);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开导出对话框: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onSaveAsDone", o);
                }
            });
        }

        @JavascriptInterface
        public String start(String code, String fileName) {
            return engine.start(code, fileName, null).toString();
        }

        @JavascriptInterface
        public String startWithOptions(String code, String fileName, String optionsJson) {
            return engine.start(code, fileName, optionsJson).toString();
        }

        @JavascriptInterface
        public String status(String runId, int since) {
            return engine.status(runId, since).toString();
        }

        @JavascriptInterface
        public String write(String runId, String text) {
            return engine.write(runId, text).toString();
        }

        @JavascriptInterface
        public String eof(String runId) {
            return engine.eof(runId).toString();
        }

        @JavascriptInterface
        public String stop(String runId) {
            return engine.stop(runId).toString();
        }

        @JavascriptInterface
        public String selfTest() {
            return engine.selfTest().toString();
        }

        @JavascriptInterface
        public String installStatus() {
            return engine.installStatus().toString();
        }

        @JavascriptInterface
        public String getAiConfig() {
            return aiClient.getConfig().toString();
        }

        @JavascriptInterface
        public String saveAiConfig(String json) {
            return aiClient.saveConfig(json).toString();
        }

        @JavascriptInterface
        public void testAiConnection(String overrideJson) {
            new Thread(() -> {
                JSONObject res = aiClient.testConnection(overrideJson);
                sendToJs("window.__onAiTestResult", res);
            }).start();
        }

        @JavascriptInterface
        public void testVisionConnection(String overrideJson) {
            new Thread(() -> {
                JSONObject res = aiClient.testVisionConnection(overrideJson);
                sendToJs("window.__onVisionTestResult", res);
            }).start();
        }

        @JavascriptInterface
        public void pickAiImage() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    startActivityForResult(i, REQ_PICK_AI_IMAGE);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开图片选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onAiImagePicked", o);
                }
            });
        }

        @JavascriptInterface
        public void aiChat(int reqId, String messagesJson, String currentCode, String fileName, String lastRunLog, boolean hasImage,
                           String personaPrompt, String customSendPrompt, boolean preferPatch) {
            new Thread(() -> {
                JSONObject res = aiClient.chatWithAssistant(reqId, messagesJson, currentCode, fileName, lastRunLog, hasImage,
                        personaPrompt, customSendPrompt, preferPatch);
                sendToJs("window.__onAiChatResult", res);
            }).start();
        }

        @JavascriptInterface
        public void aiGenerateTests(int reqId, String problemText, String imageDataUrl, String currentCode, String fileName) {
            new Thread(() -> {
                JSONObject res = aiClient.generateTestCases(reqId, problemText, imageDataUrl, currentCode, fileName);
                sendToJs("window.__onAiTestsGenerated", res);
            }).start();
        }

        @JavascriptInterface
        public void runBatchTests(int reqId, String code, String fileName, String optionsJson, String casesJson, String stdCode) {
            new Thread(() -> {
                JSONObject res = engine.runBatchTestsSync(reqId, code, fileName, optionsJson, casesJson, stdCode);
                sendToJs("window.__onBatchTestsDone", res);
            }).start();
        }

        @JavascriptInterface
        public void aiComplete(int reqId, String prefix, String suffix, String fileName) {
            new Thread(() -> {
                JSONObject res = aiClient.completeCode(reqId, prefix, suffix, fileName);
                sendToJs("window.__onAiComplete", res);
            }).start();
        }

        @JavascriptInterface
        public void aiCancel() {
            aiClient.cancelActiveCompletion();
        }

        @JavascriptInterface
        public void aiExplainError(String code, String fileName, String compilerLog) {
            new Thread(() -> {
                JSONObject res = aiClient.explainError(code, fileName, compilerLog);
                sendToJs("window.__onAiExplain", res);
            }).start();
        }

        @JavascriptInterface
        public void checkCCompat(int reqId, String code, String fileName) {
            new Thread(() -> {
                JSONObject res = engine.checkCCompatSync(reqId, code, fileName);
                sendToJs("window.__onCCompat", res);
            }).start();
        }

        @JavascriptInterface
        public void pickBackground(String kind) {
            lastBgKind = "video".equals(kind) ? "video" : "image";
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("video".equals(lastBgKind) ? "video/*" : "image/*");
                    startActivityForResult(i, REQ_PICK_BG);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onBackground", o);
                }
            });
        }

        @JavascriptInterface
        public void pickCppFile() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_PICK_CPP);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开文件选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onCppImported", o);
                }
            });
        }

        @JavascriptInterface
        public void pickWallpaperLibrary() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_WP_LIB);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开壁纸目录选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onWallpaperLibraryReady", o);
                }
            });
        }

        @JavascriptInterface
        public void scanWallpaperLibrary() {
            new Thread(() -> {
                JSONObject res = wallpaperStore.scanLibrary();
                sendToJs("window.__onWallpaperLibraryReady", res);
            }).start();
        }

        @JavascriptInterface
        public void applyWallpaperItem(String id) {
            new Thread(() -> {
                JSONObject res = wallpaperStore.applyLibraryWallpaper(id);
                sendToJs("window.__onBackground", res);
            }).start();
        }

        @JavascriptInterface
        public void pickWebWallpaperDir() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_WEB_WP);
                } catch (Exception e) {
                    JSONObject o = new JSONObject();
                    try { o.put("error", "无法打开网页壁纸选择器: " + e.getMessage()); } catch (Exception ignored) {}
                    sendToJs("window.__onBackground", o);
                }
            });
        }

        @JavascriptInterface
        public void startDynamicTrace(int reqId, String code, String fileName, String optionsJson) {
            new Thread(() -> tracer.startTraceLive(reqId, code, fileName, optionsJson, chunk ->
                    sendToJs("window.__onTraceChunk", chunk))).start();
        }

        @JavascriptInterface
        public String sendTraceInput(String sessionId, String text) {
            boolean ok = tracer.sendTraceInput(sessionId, text);
            return "{\"ok\":" + ok + "}";
        }

        @JavascriptInterface
        public void stopDynamicTrace(String sessionId) {
            tracer.stopLiveTrace(sessionId);
        }

        @JavascriptInterface
        public void expandTrace(int reqId, String sessionId, String expandKind, String expandSpec) {
            new Thread(() -> {
                JSONObject res = tracer.expandTraceSync(reqId, sessionId, expandKind, expandSpec);
                sendToJs("window.__onTraceExpanded", res);
            }).start();
        }

        @JavascriptInterface
        public String getNetworkStatus() {
            JSONObject res = new JSONObject();
            String tailscaleIp = "";
            String lanIp = "";
            boolean hasTun = false;
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface nif = ifaces.nextElement();
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    String ifName = nif.getName() == null ? "" : nif.getName().toLowerCase();
                    if (ifName.startsWith("tun") || ifName.contains("tailscale")) hasTun = true;
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs != null && addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                        byte[] b = addr.getAddress();
                        int b0 = b[0] & 0xFF;
                        int b1 = b[1] & 0xFF;
                        String ip = addr.getHostAddress();
                        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
                            if (tailscaleIp.isEmpty()) tailscaleIp = ip;
                        } else if (ip != null && !ip.startsWith("169.254.") && lanIp.isEmpty()) {
                            lanIp = ip;
                        }
                    }
                }
                res.put("ok", true);
                res.put("tailscaleActive", !tailscaleIp.isEmpty());
                res.put("tailscaleIp", tailscaleIp);
                res.put("hasVpnTun", hasTun);
                res.put("lanIp", lanIp);
                res.put("deviceName", android.os.Build.MODEL != null ? android.os.Build.MODEL : "Android");
            } catch (Exception e) {
                try {
                    res.put("ok", false);
                    res.put("error", e.getMessage());
                } catch (Exception ignored) {}
            }
            return res.toString();
        }

        @JavascriptInterface
        public void pingCompanionHost(int reqId, String baseUrl, int count) {
            new Thread(() -> {
                JSONObject out = new JSONObject();
                try {
                    out.put("reqId", reqId);
                    int n = Math.max(1, Math.min(count <= 0 ? 3 : count, 5));
                    String clean = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
                    if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
                        clean = "http://" + clean;
                    }
                    JSONArray samples = new JSONArray();
                    long minMs = Long.MAX_VALUE, maxMs = 0, sumMs = 0;
                    String hostName = "";
                    String version = "";
                    String serverTsIp = "";
                    int okCnt = 0;
                    String lastErr = "";
                    for (int i = 0; i < n; i++) {
                        long t0 = System.nanoTime();
                        HttpURLConnection conn = null;
                        try {
                            URL u = new URL(clean + "/api/ping?t=" + System.currentTimeMillis());
                            conn = (HttpURLConnection) u.openConnection();
                            conn.setConnectTimeout(3000);
                            conn.setReadTimeout(3000);
                            conn.setRequestMethod("GET");
                            int code = conn.getResponseCode();
                            long ms = Math.max(1L, Math.round((System.nanoTime() - t0) / 1_000_000.0));
                            if (code == 200) {
                                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                                StringBuilder sb = new StringBuilder();
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line);
                                br.close();
                                JSONObject j = new JSONObject(sb.toString());
                                if (j.optBoolean("ok", false)) {
                                    okCnt++;
                                    samples.put(ms);
                                    if (ms < minMs) minMs = ms;
                                    if (ms > maxMs) maxMs = ms;
                                    sumMs += ms;
                                    hostName = j.optString("hostName", hostName);
                                    version = j.optString("version", version);
                                    serverTsIp = j.optString("tailscaleIp", serverTsIp);
                                } else {
                                    lastErr = "响应异常";
                                }
                            } else {
                                lastErr = "HTTP " + code;
                            }
                        } catch (Exception ex) {
                            lastErr = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    }
                    if (okCnt > 0) {
                        out.put("ok", true);
                        out.put("samples", samples);
                        out.put("minMs", minMs);
                        out.put("maxMs", maxMs);
                        out.put("avgMs", Math.round((double) sumMs / okCnt));
                        out.put("hostName", hostName);
                        out.put("version", version);
                        out.put("tailscaleIp", serverTsIp);
                    } else {
                        out.put("ok", false);
                        out.put("error", lastErr.isEmpty() ? "连接超时，请检查电脑端是否已开启副屏端口及 Tailscale 状态" : lastErr);
                    }
                } catch (Exception e) {
                    try {
                        out.put("ok", false);
                        out.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                sendToJs("window.__onCompanionPing", out);
            }).start();
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(MainActivity.this::finish);
        }
    }
}
