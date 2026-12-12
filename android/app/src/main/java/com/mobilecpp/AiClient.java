package com.mobilecpp;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

public class AiClient {
    private static final String PREFS = "mobilecpp_ai_prefs";
    private static final String KEY_BASE_URL = "base_url";
    private static final String KEY_API_KEY = "api_key";
    private static final String KEY_MODEL = "model";
    private static final String KEY_AUTO_TRIGGER = "auto_trigger";
    private static final String KEY_DELAY_MS = "delay_ms";
    private static final String KEY_MAX_TOKENS = "max_tokens";

    private static final String KEY_VISION_BASE_URL = "vision_base_url";
    private static final String KEY_VISION_API_KEY = "vision_api_key";
    private static final String KEY_VISION_MODEL = "vision_model";

    private static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    private static final String DEFAULT_MODEL = "deepseek-chat";

    private final SharedPreferences prefs;
    private final AtomicInteger latestReqId = new AtomicInteger(0);
    private volatile HttpURLConnection activeCompleteConn;

    public AiClient(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public JSONObject getConfig() {
        JSONObject o = new JSONObject();
        try {
            String baseUrl = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL);
            String apiKey = prefs.getString(KEY_API_KEY, "");
            String model = prefs.getString(KEY_MODEL, DEFAULT_MODEL);
            String vBaseUrl = prefs.getString(KEY_VISION_BASE_URL, "");
            String vApiKey = prefs.getString(KEY_VISION_API_KEY, "");
            String vModel = prefs.getString(KEY_VISION_MODEL, "");

            o.put("baseUrl", baseUrl);
            o.put("apiKey", apiKey);
            o.put("model", model);
            o.put("autoTrigger", prefs.getBoolean(KEY_AUTO_TRIGGER, true));
            o.put("delayMs", prefs.getInt(KEY_DELAY_MS, 750));
            o.put("maxTokens", prefs.getInt(KEY_MAX_TOKENS, 128));
            o.put("configured", apiKey != null && !apiKey.trim().isEmpty());

            o.put("visionBaseUrl", vBaseUrl);
            o.put("visionApiKey", vApiKey);
            o.put("visionModel", vModel);
            boolean visionConfigured = (vApiKey != null && !vApiKey.trim().isEmpty())
                    || (apiKey != null && !apiKey.trim().isEmpty());
            o.put("visionConfigured", visionConfigured);
        } catch (Exception ignored) {}
        return o;
    }

    public JSONObject saveConfig(String json) {
        JSONObject res = new JSONObject();
        try {
            JSONObject in = new JSONObject(json);
            String baseUrl = normalizeBaseUrl(in.optString("baseUrl", DEFAULT_BASE_URL));
            String apiKey = in.optString("apiKey", "").trim();
            String model = in.optString("model", DEFAULT_MODEL).trim();
            if (model.isEmpty()) model = DEFAULT_MODEL;
            boolean autoTrigger = in.optBoolean("autoTrigger", true);
            int delayMs = Math.max(350, Math.min(3000, in.optInt("delayMs", 750)));
            int maxTokens = Math.max(32, Math.min(512, in.optInt("maxTokens", 128)));

            String vBaseUrl = in.optString("visionBaseUrl", "").trim();
            if (!vBaseUrl.isEmpty()) vBaseUrl = normalizeBaseUrl(vBaseUrl);
            String vApiKey = in.optString("visionApiKey", "").trim();
            String vModel = in.optString("visionModel", "").trim();

            prefs.edit()
                    .putString(KEY_BASE_URL, baseUrl)
                    .putString(KEY_API_KEY, apiKey)
                    .putString(KEY_MODEL, model)
                    .putBoolean(KEY_AUTO_TRIGGER, autoTrigger)
                    .putInt(KEY_DELAY_MS, delayMs)
                    .putInt(KEY_MAX_TOKENS, maxTokens)
                    .putString(KEY_VISION_BASE_URL, vBaseUrl)
                    .putString(KEY_VISION_API_KEY, vApiKey)
                    .putString(KEY_VISION_MODEL, vModel)
                    .apply();
            res.put("ok", true);
            res.put("config", getConfig());
        } catch (Exception e) {
            try { res.put("error", "保存配置失败: " + e.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    private EndpointConfig resolveEndpoint(boolean preferVision) {
        JSONObject cfg = getConfig();
        String mainUrl = normalizeBaseUrl(cfg.optString("baseUrl", DEFAULT_BASE_URL));
        String mainKey = cfg.optString("apiKey", "").trim();
        String mainModel = cfg.optString("model", DEFAULT_MODEL).trim();
        if (mainModel.isEmpty()) mainModel = DEFAULT_MODEL;

        if (!preferVision) {
            return new EndpointConfig(mainUrl, mainKey, mainModel);
        }
        String vUrl = cfg.optString("visionBaseUrl", "").trim();
        String vKey = cfg.optString("visionApiKey", "").trim();
        String vModel = cfg.optString("visionModel", "").trim();
        return new EndpointConfig(
                vUrl.isEmpty() ? mainUrl : normalizeBaseUrl(vUrl),
                vKey.isEmpty() ? mainKey : vKey,
                vModel.isEmpty() ? mainModel : vModel
        );
    }

    public void cancelActiveCompletion() {
        latestReqId.incrementAndGet();
        HttpURLConnection conn = activeCompleteConn;
        activeCompleteConn = null;
        if (conn != null) {
            try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    public JSONObject testConnection(String overrideJson) {
        return testEndpoint(overrideJson, false);
    }

    public JSONObject testVisionConnection(String overrideJson) {
        return testEndpoint(overrideJson, true);
    }

    private JSONObject testEndpoint(String overrideJson, boolean isVision) {
        JSONObject res = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            EndpointConfig ep = resolveEndpoint(isVision);
            String baseUrl = ep.baseUrl;
            String apiKey = ep.apiKey;
            String model = ep.model;

            if (overrideJson != null && !overrideJson.trim().isEmpty()) {
                JSONObject ov = new JSONObject(overrideJson);
                if (isVision) {
                    String u = ov.optString("visionBaseUrl", "").trim();
                    String k = ov.optString("visionApiKey", "").trim();
                    String m = ov.optString("visionModel", "").trim();
                    if (!u.isEmpty()) baseUrl = normalizeBaseUrl(u);
                    else if (ov.has("baseUrl") && !ov.optString("baseUrl", "").trim().isEmpty()) baseUrl = normalizeBaseUrl(ov.optString("baseUrl"));
                    if (!k.isEmpty()) apiKey = k;
                    else if (ov.has("apiKey") && !ov.optString("apiKey", "").trim().isEmpty()) apiKey = ov.optString("apiKey").trim();
                    if (!m.isEmpty()) model = m;
                    else if (ov.has("model") && !ov.optString("model", "").trim().isEmpty()) model = ov.optString("model").trim();
                } else {
                    if (ov.has("baseUrl")) baseUrl = normalizeBaseUrl(ov.optString("baseUrl", DEFAULT_BASE_URL));
                    if (ov.has("apiKey")) apiKey = ov.optString("apiKey", "").trim();
                    if (ov.has("model")) model = ov.optString("model", DEFAULT_MODEL).trim();
                }
            }

            if (apiKey.isEmpty()) {
                res.put("ok", false);
                res.put("error", isVision ? "请先填写图像识别 API Key（或主 API Key）" : "请先填写 API Key");
                return res;
            }
            if (model.isEmpty()) {
                res.put("ok", false);
                res.put("error", "请先填写模型名称");
                return res;
            }

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "user").put("content", "Reply with only OK."));

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", messages);
            body.put("max_tokens", 12);
            body.put("temperature", 0);

            HttpResult hr = postChatCompletions(baseUrl, apiKey, body, 10000, 18000, false);
            long ms = System.currentTimeMillis() - t0;
            res.put("latencyMs", ms);
            res.put("model", model);
            if (hr.ok) {
                res.put("ok", true);
                res.put("reply", hr.content.trim());
            } else {
                res.put("ok", false);
                res.put("httpCode", hr.httpCode);
                res.put("error", hr.error);
            }
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", "连接异常: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject completeCode(int reqId, String prefix, String suffix, String fileName) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            EndpointConfig ep = resolveEndpoint(false);
            if (ep.apiKey.isEmpty()) {
                res.put("error", "未配置 API Key");
                return res;
            }
            int maxTokens = getConfig().optInt("maxTokens", 128);

            HttpURLConnection old = activeCompleteConn;
            if (old != null) {
                try { old.disconnect(); } catch (Exception ignored) {}
            }
            latestReqId.set(reqId);

            String lang = (fileName != null && fileName.toLowerCase().endsWith(".c")) ? "C/C++" : "C++";
            String sysPrompt = "You are an ultra-fast inline " + lang + " code completion engine (like GitHub Copilot). " +
                    "Predict ONLY the exact code to insert at <CURSOR> based on <PREFIX> and <SUFFIX>. " +
                    "Rules: Output ONLY raw code. No markdown fences (```), no explanations, no repeating <PREFIX>. " +
                    "Pay close attention to <SUFFIX> right after <CURSOR>: do NOT duplicate closing brackets, quotes, or semicolons already present immediately in <SUFFIX>. " +
                    "Keep completions concise (1 to 6 lines max) and syntactically valid.";

            String userPrompt = "File: " + (fileName == null ? "main.cpp" : fileName) + "\n" +
                    "<PREFIX>\n" + (prefix == null ? "" : prefix) + "\n</PREFIX>\n" +
                    "<CURSOR>\n" +
                    "<SUFFIX>\n" + (suffix == null ? "" : suffix) + "\n</SUFFIX>\n" +
                    "Output only the code to insert at <CURSOR>:";

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", sysPrompt));
            messages.put(new JSONObject().put("role", "user").put("content", userPrompt));

            JSONObject body = new JSONObject();
            body.put("model", ep.model);
            body.put("messages", messages);
            body.put("max_tokens", maxTokens);
            body.put("temperature", 0.1);

            long t0 = System.currentTimeMillis();
            HttpResult hr = postChatCompletions(ep.baseUrl, ep.apiKey, body, 8000, 14000, true);
            if (latestReqId.get() != reqId) {
                res.put("cancelled", true);
                return res;
            }
            if (!hr.ok) {
                res.put("error", hr.error);
                return res;
            }
            res.put("suggestion", cleanSuggestion(hr.content, prefix));
            res.put("latencyMs", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    /**
     * AI Assistant drawer chat: supports Q&A, reading current code, modifying code,
     * and analyzing problem images against the user's program.
     */
    public JSONObject chatWithAssistant(int reqId, String messagesJson, String currentCode,
                                        String fileName, String lastRunLog, boolean hasImage,
                                        String personaPrompt, String customSendPrompt, boolean preferPatch) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            EndpointConfig ep = resolveEndpoint(hasImage);
            if (ep.apiKey.isEmpty()) {
                res.put("ok", false);
                res.put("error", hasImage
                        ? "请先在「设置 → 图像识别 API」或主 API 中填写 API Key"
                        : "请先在「设置 → AI 补全与助手」中填写 API Key");
                return res;
            }

            StringBuilder sys = new StringBuilder();
            if (personaPrompt != null && !personaPrompt.trim().isEmpty()) {
                sys.append("【用户自定义人设】\n").append(personaPrompt.trim()).append("\n\n");
            } else {
                sys.append("你是嵌入在移动端 C/C++ 编辑器「C酱酱 喵次元」中的 AI 编程助手。\n");
            }
            sys.append("职责：解答 C/C++ 问题、阅读用户当前代码、根据题目文字或题目图片检查当前程序的逻辑/边界/输入输出格式错误，并可给出修改后的代码。\n");
            sys.append("规则：\n");
            sys.append("1. 用清晰简洁的中文回答，指出问题时尽量标明行号和原因。\n");
            if (preferPatch) {
                sys.append("2. 当只需要修改或新增指定区域的局部代码时，请优先使用局部替换块（保留未修改的其他代码，不要重写整份文件）：\n");
                sys.append("```cpp-patch\n<<<<<<< SEARCH\n原文件中需要被替换或定位的连续几行代码（逐字匹配）\n=======\n修改或新增后的代码\n>>>>>>> REPLACE\n```\n");
                sys.append("   只有当用户明确要求重写整份文件或当前文件为空时，才输出包含完整程序的 ```cpp ... ``` 代码块。\n");
            } else {
                sys.append("2. 需要给出代码时，请放在 ```cpp ... ```（或 ```c ... ```）代码块中。\n");
            }
            sys.append("3. 若用户发来了题目图片，先简要概括题意与输入输出约束，再逐条对照用户当前代码指出问题与改进方案。\n");
            if (customSendPrompt != null && !customSendPrompt.trim().isEmpty()) {
                sys.append("\n【用户附加发送要求】\n").append(customSendPrompt.trim()).append("\n");
            }

            if (currentCode != null && !currentCode.isEmpty()) {
                String trimmed = currentCode.length() > 8000 ? currentCode.substring(0, 8000) : currentCode;
                sys.append("\n当前打开文件: ").append(fileName == null ? "main.cpp" : fileName).append("\n");
                sys.append("当前代码（带行号）：\n");
                String[] lines = trimmed.split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    sys.append(i + 1).append(": ").append(lines[i]).append('\n');
                }
            }
            if (lastRunLog != null && !lastRunLog.trim().isEmpty()) {
                String trimmedLog = lastRunLog.length() > 2000 ? lastRunLog.substring(0, 2000) : lastRunLog;
                sys.append("\n最近一次编译/运行输出：\n").append(trimmedLog).append('\n');
            }

            JSONArray finalMsgs = new JSONArray();
            finalMsgs.put(new JSONObject().put("role", "system").put("content", sys.toString()));

            JSONArray hist = new JSONArray(messagesJson == null ? "[]" : messagesJson);
            int startIdx = Math.max(0, hist.length() - 12);
            for (int i = startIdx; i < hist.length(); i++) {
                JSONObject m = hist.getJSONObject(i);
                String role = m.optString("role", "user");
                String text = m.optString("text", "");
                String img = m.optString("image", "");
                if (img != null && !img.isEmpty() && "user".equals(role)) {
                    JSONArray parts = new JSONArray();
                    parts.put(new JSONObject().put("type", "text").put("text", text.isEmpty() ? "请阅读这张题目图片，并对照我的当前程序指出问题。" : text));
                    parts.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", img)));
                    finalMsgs.put(new JSONObject().put("role", "user").put("content", parts));
                } else {
                    finalMsgs.put(new JSONObject().put("role", role).put("content", text));
                }
            }

            // GLM-4V-Flash 等视觉模型限制 max_tokens 在 [1, 1024]；视觉路由时固定不超过 1024，并在 400 max_tokens 报错时自动降级重试
            int chatMaxTokens = (hasImage || ep.model.toLowerCase().contains("glm-4v")) ? 1024 : 1536;
            JSONObject body = new JSONObject();
            body.put("model", ep.model);
            body.put("messages", finalMsgs);
            body.put("max_tokens", chatMaxTokens);
            body.put("temperature", 0.3);

            long t0 = System.currentTimeMillis();
            HttpResult hr = postChatCompletions(ep.baseUrl, ep.apiKey, body, 12000, 45000, false);
            if (!hr.ok && hr.httpCode == 400 && hr.error != null && hr.error.toLowerCase().contains("max_tokens") && chatMaxTokens > 1024) {
                body.put("max_tokens", 1024);
                hr = postChatCompletions(ep.baseUrl, ep.apiKey, body, 12000, 45000, false);
            }
            res.put("latencyMs", System.currentTimeMillis() - t0);
            res.put("model", ep.model);
            if (hr.ok) {
                res.put("ok", true);
                res.put("reply", hr.content.trim());
            } else {
                res.put("ok", false);
                res.put("error", hr.error);
            }
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("ok", false);
                res.put("error", "助手请求异常: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    /**
     * Two-stage accurate test-case generator:
     * Stage 1 (if image provided): Vision API transcribes the problem image accurately into text.
     * Stage 2: Main (stronger reasoning) API generates concrete valid test inputs (no '...')
     *          AND a standard C++ reference solution (stdCode) so local clang++ computes exact expected outputs!
     */
    public JSONObject generateTestCases(int reqId, String problemText, String imageDataUrl,
                                        String currentCode, String fileName) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            boolean hasImg = imageDataUrl != null && !imageDataUrl.trim().isEmpty();
            String finalProblem = problemText == null ? "" : problemText.trim();

            // Stage 1: If image is attached and separate main API exists (or always transcribe first for accuracy),
            // use Vision API purely for accurate OCR/transcription.
            if (hasImg) {
                EndpointConfig vEp = resolveEndpoint(true);
                if (vEp.apiKey.isEmpty()) {
                    res.put("ok", false);
                    res.put("error", "请先在「设置 → 图像识别 API」或主 API 中填写 API Key");
                    return res;
                }
                String ocrPrompt = "请将图片中的编程题目完整、准确地转录为纯文本（包括题目描述、输入格式、输出格式、数据范围、样例输入和样例输出）。\n" +
                        "特别注意：仔细核对样例输入中每个数字之间的空格！例如若 N=4，第二行必须有 4 个用空格分隔的数字（如 1 2 5 10，绝不能粘连成 12 5 10）。只输出转录后的题目文本。";
                JSONArray ocrParts = new JSONArray();
                ocrParts.put(new JSONObject().put("type", "text").put("text", ocrPrompt));
                ocrParts.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", imageDataUrl)));
                JSONArray ocrMsgs = new JSONArray();
                ocrMsgs.put(new JSONObject().put("role", "user").put("content", ocrParts));

                JSONObject ocrBody = new JSONObject();
                ocrBody.put("model", vEp.model);
                ocrBody.put("messages", ocrMsgs);
                ocrBody.put("max_tokens", 1024);
                ocrBody.put("temperature", 0.1);

                HttpResult ocrHr = postChatCompletions(vEp.baseUrl, vEp.apiKey, ocrBody, 12000, 35000, false);
                if (!ocrHr.ok) {
                    res.put("ok", false);
                    res.put("error", "识图转录失败: " + ocrHr.error);
                    return res;
                }
                String transcribed = ocrHr.content.trim();
                finalProblem = finalProblem.isEmpty() ? transcribed : (finalProblem + "\n\n【图片题目转录】\n" + transcribed);
                res.put("transcribedProblem", transcribed);
            }

            // Stage 2: Use Main API (stronger reasoning/coding model, fallback to Vision API if Main Key empty)
            EndpointConfig mEp = resolveEndpoint(false);
            if (mEp.apiKey.isEmpty()) mEp = resolveEndpoint(true);
            if (mEp.apiKey.isEmpty()) {
                res.put("ok", false);
                res.put("error", "请先在「设置 → AI 补全与助手」中填写 API Key");
                return res;
            }

            String sysPrompt = "你是严谨的算法竞赛命题与评测专家。根据题目要求，输出一个 JSON 对象，包含：\n" +
                    "1. \"stdCode\": 一份严格正确、可独立用 C++17 编译运行的标准参考解答代码（不要读文件，只用标准输入输出）。\n" +
                    "2. \"cases\": 4 组完全具体合法的测试数据数组，每项含 name, input, expected, isSample(布尔值)。\n" +
                    "硬性规则（必须严格遵守）：\n" +
                    "- 严禁在 input 中出现省略号（如 \"...\" 或 \"…\"）或任何占位符！每组 input 必须是程序可直接读取的完整数据。\n" +
                    "- 保持测试规模紧凑（例如 N <= 10），确保输入数据完整且可读；不要编造 N=0 等违反题目范围（如 0<N）的无效用例，除非题目允许。\n" +
                    "- 第 1 组优先使用题目原文自带的样例输入与样例输出（标记 \"isSample\": true），并核对数字个数与 N 一致。\n" +
                    "- 只输出纯 JSON 对象，不要输出任何 markdown 标记或额外解释。\n" +
                    "JSON 格式示例：\n" +
                    "{\"stdCode\":\"#include <iostream>\\n...\",\"cases\":[{\"name\":\"题目样例\",\"input\":\"4\\n1 2 5 10\\n\",\"expected\":\"17\",\"isSample\":true}]}";

            StringBuilder userText = new StringBuilder();
            userText.append("题目内容：\n").append(finalProblem).append("\n");
            if (currentCode != null && !currentCode.trim().isEmpty()) {
                String trimmed = currentCode.length() > 3000 ? currentCode.substring(0, 3000) : currentCode;
                userText.append("\n（附：用户当前代码，仅用于核对输入格式，切勿照抄其中可能存在的错误逻辑）\n").append(trimmed).append("\n");
            }

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", sysPrompt));
            messages.put(new JSONObject().put("role", "user").put("content", userText.toString()));

            JSONObject body = new JSONObject();
            body.put("model", mEp.model);
            body.put("messages", messages);
            body.put("max_tokens", 2048);
            body.put("temperature", 0.1);

            HttpResult hr = postChatCompletions(mEp.baseUrl, mEp.apiKey, body, 12000, 45000, false);
            if (!hr.ok) {
                res.put("ok", false);
                res.put("error", hr.error);
                return res;
            }

            String stdCode = "";
            JSONArray rawCases = null;
            JSONObject parsedObj = extractJsonObject(hr.content);
            if (parsedObj != null && parsedObj.has("cases")) {
                stdCode = parsedObj.optString("stdCode", "").trim();
                rawCases = parsedObj.optJSONArray("cases");
            } else {
                rawCases = extractJsonArray(hr.content);
            }

            if (rawCases == null || rawCases.length() == 0) {
                res.put("ok", false);
                res.put("error", "AI 未返回有效测试数据 JSON，原始内容：" + hr.content.substring(0, Math.min(200, hr.content.length())));
                return res;
            }

            // Filter out any malformed test case containing '...' or '…' ellipsis
            JSONArray cleanCases = new JSONArray();
            for (int i = 0; i < rawCases.length(); i++) {
                JSONObject tc = rawCases.optJSONObject(i);
                if (tc == null) continue;
                String inp = tc.optString("input", "");
                if (inp.contains("...") || inp.contains("…")) continue;
                cleanCases.put(tc);
            }
            if (cleanCases.length() == 0) {
                res.put("ok", false);
                res.put("error", "生成的测试数据包含非法省略号，请重试");
                return res;
            }

            res.put("ok", true);
            res.put("cases", cleanCases);
            res.put("stdCode", stdCode);
            res.put("model", mEp.model);
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("ok", false);
                res.put("error", "生成测试数据异常: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONObject extractJsonObject(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                return new JSONObject(s.substring(start, end + 1));
            } catch (Exception ignored) {}
        }
        return null;
    }

    public JSONObject explainError(String code, String fileName, String compilerLog) {
        JSONObject res = new JSONObject();
        try {
            EndpointConfig ep = resolveEndpoint(false);
            if (ep.apiKey.isEmpty()) {
                res.put("ok", false);
                res.put("error", "请先在「设置 → AI 补全」中配置 API Key");
                return res;
            }

            String trimmedCode = code == null ? "" : (code.length() > 6000 ? code.substring(0, 6000) : code);
            String trimmedLog = compilerLog == null ? "" : (compilerLog.length() > 3000 ? compilerLog.substring(0, 3000) : compilerLog);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content",
                    "你是一位耐心的 C/C++ 编译排错助手。请用简洁中文指出报错原因（标注行号）并给出直接可改的修复代码片段。"));
            messages.put(new JSONObject().put("role", "user").put("content",
                    "文件名: " + fileName + "\n\n代码:\n```cpp\n" + trimmedCode + "\n```\n\n编译输出:\n" + trimmedLog));

            JSONObject body = new JSONObject();
            body.put("model", ep.model);
            body.put("messages", messages);
            body.put("max_tokens", 512);
            body.put("temperature", 0.2);

            HttpResult hr = postChatCompletions(ep.baseUrl, ep.apiKey, body, 10000, 25000, false);
            if (hr.ok) {
                res.put("ok", true);
                res.put("answer", hr.content.trim());
            } else {
                res.put("ok", false);
                res.put("error", hr.error);
            }
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", "请求异常: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONArray extractJsonArray(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int start = s.indexOf('[');
        int end = s.lastIndexOf(']');
        if (start >= 0 && end > start) {
            try {
                return new JSONArray(s.substring(start, end + 1));
            } catch (Exception ignored) {}
        }
        return null;
    }

    private HttpResult postChatCompletions(String baseUrl, String apiKey, JSONObject body,
                                           int connectTimeoutMs, int readTimeoutMs, boolean trackAsActive) {
        HttpURLConnection conn = null;
        try {
            String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : (baseUrl + "/chat/completions");
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            if (trackAsActive) activeCompleteConn = conn;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Accept", "application/json");

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String respText = readAll(stream);
            if (code >= 200 && code < 300) {
                JSONObject json = new JSONObject(respText);
                JSONArray choices = json.optJSONArray("choices");
                if (choices != null && choices.length() > 0) {
                    JSONObject first = choices.getJSONObject(0);
                    JSONObject msg = first.optJSONObject("message");
                    String content = msg != null ? msg.optString("content", "") : first.optString("text", "");
                    return HttpResult.success(code, content);
                }
                return HttpResult.fail(code, "接口返回缺少 choices 字段");
            } else {
                return HttpResult.fail(code, extractApiError(respText, code));
            }
        } catch (Exception e) {
            return HttpResult.fail(0, e.getMessage() == null ? "网络请求失败" : e.getMessage());
        } finally {
            if (trackAsActive && activeCompleteConn == conn) {
                activeCompleteConn = null;
            }
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private String cleanSuggestion(String raw, String prefix) {
        if (raw == null) return "";
        String s = raw.replace("\r\n", "\n");
        String trimmed = s.trim();
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl >= 0) trimmed = trimmed.substring(firstNl + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3);
            s = trimmed;
        }
        while (s.endsWith("\n")) s = s.substring(0, s.length() - 1);
        if (prefix != null && !prefix.isEmpty()) {
            int lastNl = prefix.lastIndexOf('\n');
            String curLine = prefix.substring(lastNl + 1);
            if (!curLine.trim().isEmpty() && s.startsWith(curLine)) {
                s = s.substring(curLine.length());
            }
        }
        return s;
    }

    private String extractApiError(String respText, int code) {
        try {
            JSONObject obj = new JSONObject(respText);
            JSONObject err = obj.optJSONObject("error");
            if (err != null && err.has("message")) {
                return "HTTP " + code + ": " + err.optString("message");
            }
            if (obj.has("message")) {
                return "HTTP " + code + ": " + obj.optString("message");
            }
        } catch (Exception ignored) {}
        if (code == 401) return "HTTP 401: API Key 无效或未授权";
        if (code == 403) return "HTTP 403: 无权限访问该模型";
        if (code == 404) return "HTTP 404: 接口地址或模型名称不存在";
        if (code == 429) return "HTTP 429: 请求过于频繁或额度不足";
        return "HTTP " + code + (respText.isEmpty() ? "" : ": " + respText.substring(0, Math.min(180, respText.length())));
    }

    private String normalizeBaseUrl(String raw) {
        if (raw == null) return DEFAULT_BASE_URL;
        String u = raw.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u.isEmpty() ? DEFAULT_BASE_URL : u;
    }

    private String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static class EndpointConfig {
        final String baseUrl;
        final String apiKey;
        final String model;

        EndpointConfig(String baseUrl, String apiKey, String model) {
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
        }
    }

    private static class HttpResult {
        final boolean ok;
        final int httpCode;
        final String content;
        final String error;

        private HttpResult(boolean ok, int httpCode, String content, String error) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.content = content;
            this.error = error;
        }

        static HttpResult success(int code, String content) {
            return new HttpResult(true, code, content == null ? "" : content, null);
        }

        static HttpResult fail(int code, String error) {
            return new HttpResult(false, code, "", error);
        }
    }
}
