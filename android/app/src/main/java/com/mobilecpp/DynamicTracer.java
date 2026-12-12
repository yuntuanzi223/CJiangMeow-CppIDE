package com.mobilecpp;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dynamic line-by-line execution tracer with:
 * - O(1) loop summarization & zero-recompile on-demand loop expansion
 * - O(1) recursion / multi-call function folding & zero-recompile on-demand call expansion
 * - Full compiler log reporting for the trace compile panel
 */
public class DynamicTracer {
    private static final String RUNTIME_HEADER =
            "#include <cstdio>\n" +
            "#include <cstdlib>\n" +
            "#include <cstring>\n" +
            "#include <sstream>\n" +
            "#include <string>\n" +
            "#include <vector>\n" +
            "#include <unordered_map>\n" +
            "#include <type_traits>\n" +
            "namespace __mcp_tr {\n" +
            "  static int total_emitted = 0;\n" +
            "  static const int MAX_EMIT = 4500;\n" +
            "  struct Frame {\n" +
            "    bool is_fn;\n" +
            "    int id;\n" +
            "    std::string label;\n" +
            "    int iter = 0;\n" +
            "    int exp_l = -1, exp_r = -1;\n" +
            "    std::vector<std::string> last_buf;\n" +
            "    bool capturing_last = false;\n" +
            "    bool suppressed = false;\n" +
            "  };\n" +
            "  static std::vector<Frame*> stack;\n" +
            "  struct FnStats {\n" +
            "    int total_calls = 0;\n" +
            "    int active_depth = 0;\n" +
            "    int max_depth = 0;\n" +
            "    int line = 0;\n" +
            "    int exp_l = -1, exp_r = -1;\n" +
            "    bool exp_parsed = false;\n" +
            "    std::string name;\n" +
            "    std::vector<std::string> last_buf;\n" +
            "    bool has_skipped = false;\n" +
            "    int first_skipped = 2;\n" +
            "    int last_skipped = 0;\n" +
            "  };\n" +
            "  static std::unordered_map<int, FnStats> fn_stats;\n" +
            "  static void parse_expand(const char* env_name, int target_id, int &l, int &r) {\n" +
            "    const char* env = std::getenv(env_name);\n" +
            "    if (!env || !*env) return;\n" +
            "    std::string s(env);\n" +
            "    size_t pos = 0;\n" +
            "    while (pos < s.size()) {\n" +
            "      size_t semi = s.find(';', pos);\n" +
            "      std::string tok = (semi == std::string::npos) ? s.substr(pos) : s.substr(pos, semi - pos);\n" +
            "      pos = (semi == std::string::npos) ? s.size() : semi + 1;\n" +
            "      int id = 0, a = 0, b = 0;\n" +
            "      if (std::sscanf(tok.c_str(), \"%d:%d-%d\", &id, &a, &b) == 3 && id == target_id) { l = a; r = b; return; }\n" +
            "    }\n" +
            "  }\n" +
            "  static void emit_raw(const std::string& line) {\n" +
            "    if (total_emitted >= MAX_EMIT) return;\n" +
            "    total_emitted++;\n" +
            "    std::fflush(stdout);\n" +
            "    std::fwrite(line.data(), 1, line.size(), stderr);\n" +
            "    std::fflush(stderr);\n" +
            "  }\n" +
            "  static void record(const std::string& line) {\n" +
            "    for (int i = (int)stack.size() - 1; i >= 0; --i) {\n" +
            "      if (stack[i]->suppressed) return;\n" +
            "      if (stack[i]->capturing_last) {\n" +
            "        if (stack[i]->last_buf.size() < 80) stack[i]->last_buf.push_back(line);\n" +
            "        return;\n" +
            "      }\n" +
            "    }\n" +
            "    emit_raw(line);\n" +
            "  }\n" +
            "  struct Guard {\n" +
            "    Frame ctx;\n" +
            "    Guard(int id, const char* lbl) {\n" +
            "      ctx.is_fn = false; ctx.id = id; ctx.label = lbl;\n" +
            "      parse_expand(\"MCP_LOOP_EXPAND\", id, ctx.exp_l, ctx.exp_r);\n" +
            "      stack.push_back(&ctx);\n" +
            "    }\n" +
            "    void next() {\n" +
            "      ctx.iter++;\n" +
            "      bool in_exp = (ctx.exp_l > 0 && ctx.iter >= ctx.exp_l && ctx.iter <= ctx.exp_r);\n" +
            "      if (ctx.iter == 1 || in_exp) {\n" +
            "        ctx.capturing_last = false;\n" +
            "        ctx.last_buf.clear();\n" +
            "        std::ostringstream os;\n" +
            "        os << \"__MCP_EV__|loop_iter|\" << ctx.id << \"|\" << ctx.iter << \"|\" << ctx.label << \"\\n\";\n" +
            "        record(os.str());\n" +
            "      } else {\n" +
            "        ctx.capturing_last = true;\n" +
            "        ctx.last_buf.clear();\n" +
            "        std::ostringstream os;\n" +
            "        os << \"__MCP_EV__|loop_iter|\" << ctx.id << \"|\" << ctx.iter << \"|\" << ctx.label << \"\\n\";\n" +
            "        ctx.last_buf.push_back(os.str());\n" +
            "      }\n" +
            "    }\n" +
            "    ~Guard() {\n" +
            "      if (!stack.empty() && stack.back() == &ctx) stack.pop_back();\n" +
            "      if (ctx.iter > 1 && ctx.capturing_last) {\n" +
            "        int first_skipped = (ctx.exp_r >= 2 && ctx.exp_r < ctx.iter - 1) ? (ctx.exp_r + 1) : 2;\n" +
            "        int last_skipped = ctx.iter - 1;\n" +
            "        if (last_skipped >= first_skipped) {\n" +
            "          std::ostringstream os;\n" +
            "          os << \"__MCP_EV__|loop_skip|\" << ctx.id << \"|\" << first_skipped << \"|\" << last_skipped << \"|\" << ctx.iter << \"|\" << ctx.label << \"\\n\";\n" +
            "          record(os.str());\n" +
            "        }\n" +
            "        for (const auto& s : ctx.last_buf) record(s);\n" +
            "      }\n" +
            "    }\n" +
            "  };\n" +
            "  struct FnGuard {\n" +
            "    Frame ctx;\n" +
            "    int call_no = 0;\n" +
            "    int depth = 0;\n" +
            "    FnGuard(int fn_id, const char* name, const std::string& args) {\n" +
            "      ctx.is_fn = true; ctx.id = fn_id; ctx.label = name;\n" +
            "      auto &st = fn_stats[fn_id];\n" +
            "      st.line = fn_id; st.name = name;\n" +
            "      if (!st.exp_parsed) { parse_expand(\"MCP_FN_EXPAND\", fn_id, st.exp_l, st.exp_r); st.exp_parsed = true; }\n" +
            "      st.total_calls++;\n" +
            "      st.active_depth++;\n" +
            "      if (st.active_depth > st.max_depth) st.max_depth = st.active_depth;\n" +
            "      call_no = st.total_calls;\n" +
            "      depth = st.active_depth;\n" +
            "      bool in_exp = (st.exp_l > 0 && call_no >= st.exp_l && call_no <= st.exp_r);\n" +
            "      // Record 1st call or explicitly expanded calls; fold intermediate calls (call_no >= 2) into O(1) last_buf!\n" +
            "      if (call_no == 1 || in_exp) {\n" +
            "        ctx.capturing_last = false;\n" +
            "        std::ostringstream os;\n" +
            "        os << \"__MCP_EV__|fn_enter|\" << fn_id << \"|\" << call_no << \"|\" << depth << \"|\" << name << \"|\" << args << \"\\n\";\n" +
            "        record(os.str());\n" +
            "      } else {\n" +
            "        ctx.capturing_last = true;\n" +
            "        ctx.last_buf.clear();\n" +
            "        std::ostringstream os;\n" +
            "        os << \"__MCP_EV__|fn_enter|\" << fn_id << \"|\" << call_no << \"|\" << depth << \"|\" << name << \"|\" << args << \"\\n\";\n" +
            "        ctx.last_buf.push_back(os.str());\n" +
            "        if (!st.has_skipped) { st.has_skipped = true; st.first_skipped = call_no; }\n" +
            "        st.last_skipped = call_no;\n" +
            "      }\n" +
            "      stack.push_back(&ctx);\n" +
            "    }\n" +
            "    ~FnGuard() {\n" +
            "      if (!stack.empty() && stack.back() == &ctx) stack.pop_back();\n" +
            "      auto &st = fn_stats[ctx.id];\n" +
            "      if (ctx.capturing_last) {\n" +
            "        st.last_buf = ctx.last_buf;\n" +
            "      }\n" +
            "      st.active_depth--;\n" +
            "      // When top-level invocation of a recursive/repeated function finishes, emit fn_skip + last call!\n" +
            "      if (st.active_depth == 0 && st.has_skipped && st.total_calls >= 2) {\n" +
            "        int sk_from = st.first_skipped;\n" +
            "        int sk_to = st.total_calls - 1;\n" +
            "        if (sk_to >= sk_from) {\n" +
            "          std::ostringstream os;\n" +
            "          os << \"__MCP_EV__|fn_skip|\" << ctx.id << \"|\" << sk_from << \"|\" << sk_to << \"|\" << st.total_calls << \"|\" << st.max_depth << \"|\" << st.name << \"\\n\";\n" +
            "          record(os.str());\n" +
            "        }\n" +
            "        for (const auto& s : st.last_buf) record(s);\n" +
            "        st.has_skipped = false;\n" +
            "        st.last_buf.clear();\n" +
            "      }\n" +
            "    }\n" +
            "  };\n" +
            "  template<typename T, typename = void> struct can_stream : std::false_type {};\n" +
            "  template<typename T> struct can_stream<T, std::void_t<decltype(std::declval<std::ostringstream&>() << std::declval<const T&>())>> : std::true_type {};\n" +
            "  template<typename T> void add_var(std::ostringstream& os, bool& first, const char* name, const T& val) {\n" +
            "    if constexpr (can_stream<T>::value && !std::is_pointer<typename std::decay<T>::type>::value) {\n" +
            "      if (!first) os << \"\\t\";\n" +
            "      first = false;\n" +
            "      os << name << \"=\" << val;\n" +
            "    }\n" +
            "  }\n" +
            "  static void step(int line, const char* kind, const std::string& vars) {\n" +
            "    std::ostringstream os;\n" +
            "    os << \"__MCP_EV__|step|\" << line << \"|\" << kind << \"|\" << vars << \"\\n\";\n" +
            "    record(os.str());\n" +
            "  }\n" +
            "  static void wait_input(int line) {\n" +
            "    std::fflush(stdout);\n" +
            "    std::ostringstream os;\n" +
            "    os << \"__MCP_EV__|wait_input|\" << line << \"\\n\";\n" +
            "    emit_raw(os.str());\n" +
            "  }\n" +
            "}\n#line 1\n";

    private static final Set<String> SCALAR_TYPES = new HashSet<>();
    private static final Set<String> SKIP_NAMES = new HashSet<>();
    static {
        for (String t : new String[]{"int", "long", "short", "char", "float", "double", "bool", "size_t", "unsigned", "signed", "auto", "string"}) {
            SCALAR_TYPES.add(t);
        }
        for (String k : new String[]{"if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "return", "main", "std", "cin", "cout", "endl", "true", "false"}) {
            SKIP_NAMES.add(k);
        }
    }

    private final Context ctx;
    private final FileStore store;
    private final CompilerEngine engine;
    private final ConcurrentHashMap<String, TraceSession> sessions = new ConcurrentHashMap<>();

    public DynamicTracer(Context ctx, FileStore store, CompilerEngine engine) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.engine = engine;
    }

    public interface TraceChunkListener {
        void onChunk(JSONObject chunk);
    }

    public void startTraceLive(int reqId, String code, String fileName, String optionsJson, TraceChunkListener listener) {
        JSONObject errRes = new JSONObject();
        try {
            errRes.put("reqId", reqId);
            File tcRoot = engine.getToolchainRoot();
            if (tcRoot == null) {
                errRes.put("ok", false);
                errRes.put("error", "工具链正在初始化中，请稍候再试");
                listener.onChunk(errRes);
                return;
            }

            String std = "c++17";
            String presetStdin = "";
            try {
                if (optionsJson != null && !optionsJson.isEmpty()) {
                    JSONObject opts = new JSONObject(optionsJson);
                    String s = opts.optString("std", "c++17");
                    if (s.matches("c\\+\\+(11|14|17|20|23)")) std = s;
                    presetStdin = opts.optString("stdin", "");
                }
            } catch (Exception ignored) {}

            // Stop any previously running live processes and clean old sessions
            for (TraceSession old : sessions.values()) {
                stopSessionProcess(old);
            }
            if (sessions.size() >= 2) {
                for (String k : new ArrayList<>(sessions.keySet())) {
                    TraceSession old = sessions.remove(k);
                    if (old != null) deleteRecursive(old.runDir);
                }
            }

            String sid = UUID.randomUUID().toString().substring(0, 8);
            File runDir = new File(ctx.getCacheDir(), "trace_" + sid);
            runDir.mkdirs();

            String fName = (fileName == null || fileName.isEmpty()) ? "main.cpp" : fileName;
            store.stageDirectoryForCompile(fName, runDir);
            String baseName = store.sanitizeFileName(fName);
            boolean isCFile = baseName.toLowerCase().endsWith(".c");

            String instrumented = instrumentCode(code == null ? "" : code);
            File srcFile = new File(runDir, baseName);
            try (FileOutputStream fos = new FileOutputStream(srcFile)) {
                fos.write(instrumented.getBytes(StandardCharsets.UTF_8));
            }
            File exeFile = new File(runDir, "trace.out");

            List<String> cmd = new ArrayList<>();
            cmd.add(new File(tcRoot, "usr/bin/clang++").getAbsolutePath());
            cmd.add("--sysroot=" + tcRoot.getAbsolutePath());
            cmd.add("--target=aarch64-linux-android24");
            cmd.add("-B" + new File(tcRoot, "usr/bin").getAbsolutePath());
            cmd.add("-L" + new File(tcRoot, "usr/lib").getAbsolutePath());
            cmd.add("-Wl,-rpath," + new File(tcRoot, "usr/lib").getAbsolutePath());
            cmd.add("-fuse-ld=lld");
            cmd.add("-stdlib=libc++");
            cmd.add("-std=" + std);
            cmd.add("-O0");
            cmd.add("-I" + runDir.getAbsolutePath());
            if (isCFile) { cmd.add("-x"); cmd.add("c++"); }
            cmd.add(srcFile.getAbsolutePath());
            cmd.add("-o");
            cmd.add(exeFile.getAbsolutePath());

            long ct0 = System.currentTimeMillis();
            String compileBanner = "── 开始编译 (" + std + " -O0" + (isCFile ? " · C按C++编译" : "") + " · 动态追踪) ──\n";
            ProcessBuilder cpb = new ProcessBuilder(cmd);
            cpb.directory(runDir);
            cpb.redirectErrorStream(true);
            setupEnv(cpb, tcRoot, runDir, null, null);
            Process cp = cpb.start();
            StringBuilder cLog = new StringBuilder();
            Thread ct = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(cp.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) cLog.append(ln).append('\n');
                } catch (Exception ignored) {}
            });
            ct.start();
            boolean cDone = cp.waitFor(90, TimeUnit.SECONDS);
            long compileMs = System.currentTimeMillis() - ct0;
            if (!cDone || cp.exitValue() != 0 || !exeFile.isFile()) {
                if (!cDone) cp.destroyForcibly();
                ct.join(600);
                deleteRecursive(runDir);
                errRes.put("ok", false);
                errRes.put("compileFailed", true);
                errRes.put("compileMs", compileMs);
                errRes.put("compileLog", compileBanner + (cLog.toString().trim().isEmpty() ? "追踪插桩编译失败" : cLog.toString().trim()));
                errRes.put("error", cLog.toString().trim().isEmpty() ? "追踪插桩编译失败" : cLog.toString().trim());
                listener.onChunk(errRes);
                return;
            }
            ct.join(600);
            exeFile.setExecutable(true, false);

            String fullCompileLog = compileBanner + (cLog.length() > 0 ? (cLog.toString().trim() + "\n") : "")
                    + "✅ 编译通过（" + compileMs + " ms）";

            TraceSession sess = new TraceSession(sid, runDir, exeFile, presetStdin);
            sessions.put(sid, sess);

            // Run live interactive trace binary
            long t0 = System.currentTimeMillis();
            ProcessBuilder pb = new ProcessBuilder(sess.exeFile.getAbsolutePath());
            pb.directory(sess.runDir);
            pb.redirectErrorStream(true);
            setupEnv(pb, tcRoot, sess.runDir, "", "");
            Process p = pb.start();
            sess.liveProcess = p;
            sess.liveStdin = p.getOutputStream();
            sess.lastEventMs = System.currentTimeMillis();

            if (!presetStdin.isEmpty()) {
                try {
                    String feed = presetStdin.endsWith("\n") ? presetStdin : (presetStdin + "\n");
                    sess.liveStdin.write(feed.getBytes(StandardCharsets.UTF_8));
                    sess.liveStdin.flush();
                } catch (Exception ignored) {}
            }

            final Object lock = new Object();
            final List<JSONObject> pendingEvents = new ArrayList<>();
            final StringBuilder fullOutput = new StringBuilder();

            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        synchronized (lock) {
                            sess.lastEventMs = System.currentTimeMillis();
                            int evPos = ln.indexOf("__MCP_EV__|");
                            if (evPos >= 0) {
                                if (evPos > 0 && fullOutput.length() < 65536) {
                                    fullOutput.append(ln, 0, evPos);
                                }
                                String evStr = ln.substring(evPos);
                                JSONObject ev = parseEventLine(evStr, fullOutput.length());
                                if (ev != null) {
                                    if ("wait_input".equals(ev.optString("type"))) {
                                        sess.waitingLine = ev.optInt("line", 0);
                                        sess.promptedWait = false;
                                    } else {
                                        sess.waitingLine = 0;
                                        sess.promptedWait = false;
                                        pendingEvents.add(ev);
                                    }
                                }
                            } else {
                                if (fullOutput.length() < 65536) {
                                    fullOutput.append(ln).append('\n');
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            });
            reader.start();

            long activeRunMs = 0;
            boolean timedOut = false;
            boolean sentCompileLog = false;
            while (p.isAlive() && !sess.liveStopped) {
                Thread.sleep(40);
                JSONObject waitChunk = null;
                synchronized (lock) {
                    if (sess.waitingLine > 0 && !sess.promptedWait
                            && (System.currentTimeMillis() - sess.lastEventMs >= 120)) {
                        sess.promptedWait = true;
                        JSONArray batch = new JSONArray();
                        for (JSONObject ev : pendingEvents) batch.put(ev);
                        pendingEvents.clear();
                        JSONObject waitEv = new JSONObject();
                        waitEv.put("type", "wait_input");
                        waitEv.put("line", sess.waitingLine);
                        waitEv.put("outLen", fullOutput.length());
                        batch.put(waitEv);

                        waitChunk = new JSONObject();
                        waitChunk.put("reqId", reqId);
                        waitChunk.put("ok", true);
                        waitChunk.put("sessionId", sid);
                        if (!sentCompileLog) {
                            waitChunk.put("compileLog", fullCompileLog);
                            waitChunk.put("compileMs", compileMs);
                            sentCompileLog = true;
                        }
                        waitChunk.put("events", batch);
                        waitChunk.put("output", fullOutput.toString());
                        waitChunk.put("waitingInput", true);
                        waitChunk.put("waitLine", sess.waitingLine);
                        waitChunk.put("finished", false);
                        waitChunk.put("runTimeMs", System.currentTimeMillis() - t0);
                    } else if (!sess.promptedWait) {
                        activeRunMs += 40;
                        if (activeRunMs >= 8000) {
                            timedOut = true;
                            p.destroyForcibly();
                            break;
                        }
                    }
                }
                if (waitChunk != null) {
                    listener.onChunk(waitChunk);
                }
            }

            reader.join(800);
            int exitCode = -1;
            try { if (!p.isAlive()) exitCode = p.exitValue(); } catch (Exception ignored) {}
            boolean wasStopped = sess.liveStopped;
            stopSessionProcess(sess);

            if (wasStopped) return;

            JSONObject finalChunk = new JSONObject();
            synchronized (lock) {
                JSONArray batch = new JSONArray();
                for (JSONObject ev : pendingEvents) batch.put(ev);
                pendingEvents.clear();
                finalChunk.put("reqId", reqId);
                finalChunk.put("ok", true);
                finalChunk.put("sessionId", sid);
                if (!sentCompileLog) {
                    finalChunk.put("compileLog", fullCompileLog);
                    finalChunk.put("compileMs", compileMs);
                }
                finalChunk.put("events", batch);
                finalChunk.put("output", fullOutput.toString());
                finalChunk.put("waitingInput", false);
                finalChunk.put("finished", true);
                finalChunk.put("timedOut", timedOut);
                finalChunk.put("exitCode", exitCode);
                finalChunk.put("runTimeMs", System.currentTimeMillis() - t0);
            }
            listener.onChunk(finalChunk);
        } catch (Exception e) {
            try {
                errRes.put("reqId", reqId);
                errRes.put("ok", false);
                errRes.put("error", "动态追踪异常: " + e.getMessage());
            } catch (Exception ignored) {}
            listener.onChunk(errRes);
        }
    }

    public boolean sendTraceInput(String sessionId, String text) {
        if (sessionId == null) return false;
        TraceSession sess = sessions.get(sessionId);
        if (sess == null || sess.liveStdin == null || sess.liveProcess == null || !sess.liveProcess.isAlive()) {
            return false;
        }
        try {
            String data = text == null ? "\n" : (text.endsWith("\n") ? text : (text + "\n"));
            sess.stdinAccum.append(data);
            // 保持 sess.waitingLine 不清空，直到程序真正读完并发出下一条 step；
            // 这样若用户只输入了部分数据（如先输 2 再输 3），120ms 后会自动再次提示继续输入！
            sess.promptedWait = false;
            sess.lastEventMs = System.currentTimeMillis();
            sess.liveStdin.write(data.getBytes(StandardCharsets.UTF_8));
            sess.liveStdin.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public void stopLiveTrace(String sessionId) {
        if (sessionId == null) {
            for (TraceSession s : sessions.values()) stopSessionProcess(s);
            return;
        }
        TraceSession sess = sessions.get(sessionId);
        if (sess != null) stopSessionProcess(sess);
    }

    private void stopSessionProcess(TraceSession sess) {
        if (sess == null) return;
        sess.liveStopped = true;
        try { if (sess.liveStdin != null) sess.liveStdin.close(); } catch (Exception ignored) {}
        sess.liveStdin = null;
        try { if (sess.liveProcess != null && sess.liveProcess.isAlive()) sess.liveProcess.destroyForcibly(); } catch (Exception ignored) {}
        sess.liveProcess = null;
    }

    /**
     * Zero-recompile loop or recursion expansion!
     * expandKind: "loop" or "fn"
     */
    public JSONObject expandTraceSync(int reqId, String sessionId, String expandKind, String expandSpec) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            TraceSession sess = sessions.get(sessionId);
            if (sess == null || !sess.exeFile.isFile()) {
                res.put("ok", false);
                res.put("error", "追踪会话已过期，请重新点击「🎬 追踪」");
                return res;
            }
            String loopSpec = "fn".equals(expandKind) ? "" : (expandSpec == null ? "" : expandSpec);
            String fnSpec = "fn".equals(expandKind) ? (expandSpec == null ? "" : expandSpec) : "";
            JSONObject runRes = executeTraceBinary(sess, loopSpec, fnSpec);
            runRes.put("reqId", reqId);
            runRes.put("sessionId", sessionId);
            return runRes;
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("ok", false);
                res.put("error", "展开异常: " + e.getMessage());
            } catch (Exception ignored) {}
            return res;
        }
    }

    private JSONObject executeTraceBinary(TraceSession sess, String loopSpec, String fnSpec) throws Exception {
        JSONObject res = new JSONObject();
        File tcRoot = engine.getToolchainRoot();
        long t0 = System.currentTimeMillis();
        ProcessBuilder pb = new ProcessBuilder(sess.exeFile.getAbsolutePath());
        pb.directory(sess.runDir);
        pb.redirectErrorStream(true);
        setupEnv(pb, tcRoot, sess.runDir, loopSpec, fnSpec);
        Process p = pb.start();

        try (OutputStream os = p.getOutputStream()) {
            String allStdin = sess.stdinAccum.toString();
            if (!allStdin.isEmpty()) {
                String feed = allStdin.endsWith("\n") ? allStdin : (allStdin + "\n");
                os.write(feed.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (Exception ignored) {}

        JSONArray events = new JSONArray();
        StringBuilder fullOutput = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int evPos = ln.indexOf("__MCP_EV__|");
                    if (evPos >= 0) {
                        if (evPos > 0 && fullOutput.length() < 65536) {
                            fullOutput.append(ln, 0, evPos);
                        }
                        JSONObject ev = parseEventLine(ln.substring(evPos), fullOutput.length());
                        if (ev != null && !"wait_input".equals(ev.optString("type"))) {
                            events.put(ev);
                        }
                    } else {
                        if (fullOutput.length() < 65536) {
                            fullOutput.append(ln).append('\n');
                        }
                    }
                }
            } catch (Exception ignored) {}
        });
        reader.start();

        boolean done = p.waitFor(8, TimeUnit.SECONDS);
        boolean timedOut = !done;
        int exitCode = -1;
        if (timedOut) p.destroyForcibly();
        else exitCode = p.exitValue();
        reader.join(800);

        res.put("ok", true);
        res.put("events", events);
        res.put("output", fullOutput.toString());
        res.put("timedOut", timedOut);
        res.put("exitCode", exitCode);
        res.put("runTimeMs", System.currentTimeMillis() - t0);
        return res;
    }

    private JSONObject parseEventLine(String ln, int outputOffset) {
        try {
            String[] p = ln.split("\\|", -1);
            if (p.length < 3) return null;
            String type = p[1];
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            ev.put("outLen", outputOffset);
            if ("wait_input".equals(type) && p.length >= 3) {
                ev.put("line", Integer.parseInt(p[2]));
                return ev;
            } else if ("step".equals(type) && p.length >= 5) {
                ev.put("line", Integer.parseInt(p[2]));
                ev.put("kind", p[3]);
                ev.put("vars", p[4]);
                return ev;
            } else if ("loop_iter".equals(type) && p.length >= 5) {
                ev.put("loopId", Integer.parseInt(p[2]));
                ev.put("line", Integer.parseInt(p[2]));
                ev.put("iter", Integer.parseInt(p[3]));
                ev.put("label", p[4]);
                return ev;
            } else if ("loop_skip".equals(type) && p.length >= 7) {
                ev.put("loopId", Integer.parseInt(p[2]));
                ev.put("line", Integer.parseInt(p[2]));
                ev.put("from", Integer.parseInt(p[3]));
                ev.put("to", Integer.parseInt(p[4]));
                ev.put("total", Integer.parseInt(p[5]));
                ev.put("label", p[6]);
                return ev;
            } else if ("fn_enter".equals(type) && p.length >= 7) {
                ev.put("fnId", Integer.parseInt(p[2]));
                ev.put("line", Integer.parseInt(p[2]));
                ev.put("callNo", Integer.parseInt(p[3]));
                ev.put("depth", Integer.parseInt(p[4]));
                ev.put("name", p[5]);
                ev.put("vars", p[6]);
                return ev;
            } else if ("fn_skip".equals(type) && p.length >= 8) {
                ev.put("fnId", Integer.parseInt(p[2]));
                ev.put("line", Integer.parseInt(p[2]));
                ev.put("from", Integer.parseInt(p[3]));
                ev.put("to", Integer.parseInt(p[4]));
                ev.put("total", Integer.parseInt(p[5]));
                ev.put("maxDepth", Integer.parseInt(p[6]));
                ev.put("name", p[7]);
                return ev;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String instrumentCode(String code) {
        String[] lines = code.replace("\r\n", "\n").split("\n", -1);
        StringBuilder out = new StringBuilder(RUNTIME_HEADER);

        int braceDepth = 0;
        boolean inBlockComment = false;
        boolean inStructOrClass = false;
        int structDepth = -1;
        List<Set<String>> scopeVars = new ArrayList<>();
        scopeVars.add(new LinkedHashSet<>());
        List<Integer> pendingLoopGuards = new ArrayList<>();
        Map<Integer, Integer> loopGuardCloseDepth = new HashMap<>();

        for (int i = 0; i < lines.length; i++) {
            int ln = i + 1;
            String raw = lines[i];
            String trimmed = raw.trim();

            if (inBlockComment) {
                out.append(raw).append('\n');
                if (trimmed.contains("*/")) inBlockComment = false;
                continue;
            }
            if (trimmed.startsWith("/*") && !trimmed.contains("*/")) {
                inBlockComment = true;
                out.append(raw).append('\n');
                continue;
            }

            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//") || trimmed.startsWith("using ")) {
                out.append(raw).append('\n');
                continue;
            }

            if (!inStructOrClass && trimmed.matches("^(struct|class|enum|union)\\b.*") && !trimmed.endsWith(";")) {
                inStructOrClass = true;
                structDepth = braceDepth;
            }

            // Detect non-main function opening brace at braceDepth == 0 to inject FnGuard (recursion/repeat folding!)
            if (!inStructOrClass && braceDepth == 0 && trimmed.contains("{") && !trimmed.startsWith("namespace")) {
                String fnName = extractFunctionName(lines, i);
                Set<String> params = extractFuncParams(lines, i);
                int openIdx = raw.indexOf('{');
                if (fnName != null && !"main".equals(fnName)) {
                    String argsExpr = buildVarsExpr(new ArrayList<>(params));
                    out.append(raw.substring(0, openIdx + 1))
                            .append(" __mcp_tr::FnGuard __fg_").append(ln).append("(").append(ln)
                            .append(", \"").append(fnName).append("\", ").append(argsExpr).append("); ")
                            .append(raw.substring(openIdx + 1)).append('\n');
                } else {
                    out.append(raw).append('\n');
                }
                int delta = countBraces(trimmed);
                for (int d = 0; d < delta; d++) {
                    braceDepth++;
                    Set<String> s = new LinkedHashSet<>();
                    if (d == 0) s.addAll(params);
                    scopeVars.add(s);
                }
                continue;
            }

            boolean isLoopHeader = !inStructOrClass && braceDepth >= 1
                    && (trimmed.startsWith("for ") || trimmed.startsWith("for(")
                    || trimmed.startsWith("while ") || trimmed.startsWith("while("));
            boolean loopHasBraceHere = isLoopHeader && trimmed.contains("{");
            boolean loopHasBraceNext = isLoopHeader && !loopHasBraceHere && nextNonEmptyStartsWithBrace(lines, i + 1);

            if (loopHasBraceHere || loopHasBraceNext) {
                String escLbl = trimmed.replace("\\", "\\\\").replace("\"", "\\\"").replace("|", "/");
                if (escLbl.length() > 48) escLbl = escLbl.substring(0, 48) + "…";
                out.append("{ __mcp_tr::Guard __lg_").append(ln).append("(").append(ln).append(", \"").append(escLbl).append("\");\n#line ").append(ln).append('\n');
                loopGuardCloseDepth.put(braceDepth, loopGuardCloseDepth.getOrDefault(braceDepth, 0) + 1);
                if (loopHasBraceHere) {
                    int openIdx = raw.indexOf('{');
                    out.append(raw.substring(0, openIdx + 1)).append(" __lg_").append(ln).append(".next(); ").append(raw.substring(openIdx + 1)).append('\n');
                } else {
                    out.append(raw).append('\n');
                    pendingLoopGuards.add(ln);
                }
                Set<String> loopVars = extractSimpleVars(trimmed);
                int delta = countBraces(trimmed);
                if (delta > 0) {
                    for (int d = 0; d < delta; d++) {
                        braceDepth++;
                        Set<String> s = new LinkedHashSet<>();
                        if (d == 0) s.addAll(loopVars);
                        scopeVars.add(s);
                    }
                } else if (loopHasBraceNext) {
                    scopeVars.get(scopeVars.size() - 1).addAll(loopVars);
                }
                continue;
            }

            if (!pendingLoopGuards.isEmpty() && trimmed.startsWith("{")) {
                int loopLn = pendingLoopGuards.remove(pendingLoopGuards.size() - 1);
                int openIdx = raw.indexOf('{');
                out.append(raw.substring(0, openIdx + 1)).append(" __lg_").append(loopLn).append(".next(); ").append(raw.substring(openIdx + 1)).append('\n');
                braceDepth++;
                scopeVars.add(new LinkedHashSet<>());
                continue;
            }

            boolean canProbe = !inStructOrClass && braceDepth >= 1
                    && !trimmed.equals("{") && !trimmed.equals("}") && !trimmed.equals("};")
                    && !trimmed.startsWith("else") && !trimmed.startsWith("case ") && !trimmed.startsWith("default:")
                    && !trimmed.startsWith("public:") && !trimmed.startsWith("private:") && !trimmed.startsWith("protected:")
                    && trimmed.endsWith(";")
                    && !trimmed.startsWith("if ") && !trimmed.startsWith("if(")
                    && !trimmed.startsWith("for ") && !trimmed.startsWith("for(")
                    && !trimmed.startsWith("while ") && !trimmed.startsWith("while(")
                    && !trimmed.startsWith("switch ") && !trimmed.startsWith("switch(")
                    && !trimmed.startsWith("do ") && !trimmed.startsWith("do{");

            String kind = classifyStmtKind(trimmed);
            boolean probeBefore = canProbe && ("ret".equals(kind) || trimmed.startsWith("break") || trimmed.startsWith("continue"));

            if (probeBefore) {
                out.append(buildStepCall(ln, kind, collectVisibleVars(scopeVars))).append("\n#line ").append(ln).append('\n');
                out.append(raw).append('\n');
            } else {
                if (canProbe && "input".equals(kind)) {
                    out.append("__mcp_tr::wait_input(").append(ln).append(");\n#line ").append(ln).append('\n');
                }
                out.append(raw).append('\n');
                if (!inStructOrClass && braceDepth >= 1) {
                    scopeVars.get(scopeVars.size() - 1).addAll(extractSimpleVars(trimmed));
                }
                if (canProbe) {
                    out.append(buildStepCall(ln, kind, collectVisibleVars(scopeVars))).append("\n#line ").append(ln + 1).append('\n');
                }
            }

            int delta = countBraces(trimmed);
            if (delta > 0) {
                for (int d = 0; d < delta; d++) {
                    braceDepth++;
                    scopeVars.add(new LinkedHashSet<>());
                }
            } else if (delta < 0) {
                for (int d = 0; d < -delta; d++) {
                    if (braceDepth > 0) {
                        braceDepth--;
                        if (scopeVars.size() > 1) scopeVars.remove(scopeVars.size() - 1);
                    }
                    if (inStructOrClass && braceDepth <= structDepth) {
                        inStructOrClass = false;
                        structDepth = -1;
                    }
                    int cnt = loopGuardCloseDepth.getOrDefault(braceDepth, 0);
                    if (cnt > 0) {
                        for (int c = 0; c < cnt; c++) out.append("}\n");
                        loopGuardCloseDepth.remove(braceDepth);
                        out.append("#line ").append(ln + 1).append('\n');
                    }
                }
            }
        }
        return out.toString();
    }

    private String extractFunctionName(String[] lines, int braceLineIdx) {
        StringBuilder hdr = new StringBuilder();
        for (int i = Math.max(0, braceLineIdx - 1); i <= braceLineIdx; i++) hdr.append(' ').append(lines[i]);
        Matcher m = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*\\([^()]*\\)\\s*(?:const\\s*)?\\{").matcher(hdr.toString());
        if (m.find()) {
            String n = m.group(1);
            if (!SKIP_NAMES.contains(n)) return n;
            if ("main".equals(n)) return "main";
        }
        return null;
    }

    private String buildVarsExpr(List<String> vars) {
        if (vars.isEmpty()) return "std::string()";
        StringBuilder sb = new StringBuilder("[&](){ std::ostringstream __os; bool __f = true; ");
        int maxVars = Math.min(vars.size(), 8);
        for (int i = 0; i < maxVars; i++) {
            String v = vars.get(i);
            sb.append("__mcp_tr::add_var(__os, __f, \"").append(v).append("\", ").append(v).append("); ");
        }
        sb.append("return __os.str(); }()");
        return sb.toString();
    }

    private String buildStepCall(int ln, String kind, List<String> vars) {
        StringBuilder sb = new StringBuilder();
        sb.append("{ std::ostringstream __os; bool __f = true; ");
        int maxVars = Math.min(vars.size(), 10);
        for (int i = 0; i < maxVars; i++) {
            String v = vars.get(i);
            sb.append("__mcp_tr::add_var(__os, __f, \"").append(v).append("\", ").append(v).append("); ");
        }
        sb.append("__mcp_tr::step(").append(ln).append(", \"").append(kind).append("\", __os.str()); }");
        return sb.toString();
    }

    private List<String> collectVisibleVars(List<Set<String>> scopes) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        for (int i = scopes.size() - 1; i >= 1; i--) {
            all.addAll(scopes.get(i));
        }
        return new ArrayList<>(all);
    }

    private String classifyStmtKind(String trimmed) {
        if (trimmed.startsWith("return ") || trimmed.equals("return;")) return "ret";
        if (trimmed.contains("cin") || trimmed.contains("scanf") || trimmed.contains("getline") || trimmed.contains("getchar")) return "input";
        if (trimmed.contains("cout") || trimmed.contains("printf") || trimmed.contains("puts")) return "output";
        if (trimmed.matches("^(const\\s+|static\\s+|unsigned\\s+|signed\\s+|long\\s+|short\\s+)*(int|long|short|char|float|double|bool|auto|size_t|string|std::string)\\b.*")) {
            return "decl";
        }
        return "stmt";
    }

    private boolean nextNonEmptyStartsWithBrace(String[] lines, int startIdx) {
        for (int i = startIdx; i < lines.length && i < startIdx + 3; i++) {
            String t = lines[i].trim();
            if (t.isEmpty() || t.startsWith("//")) continue;
            return t.startsWith("{");
        }
        return false;
    }

    private int countBraces(String line) {
        int d = 0;
        boolean inStr = false;
        char q = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (!inStr && c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') break;
            if (inStr) {
                if (c == '\\') { i++; continue; }
                if (c == q) inStr = false;
                continue;
            }
            if (c == '"' || c == '\'') { inStr = true; q = c; continue; }
            if (c == '{') d++;
            else if (c == '}') d--;
        }
        return d;
    }

    private Set<String> extractSimpleVars(String stmt) {
        Set<String> out = new LinkedHashSet<>();
        String s = stmt.replaceFirst("^for\\s*\\(", "").trim();
        Matcher m = Pattern.compile("^(?:const\\s+|static\\s+|unsigned\\s+|signed\\s+|long\\s+|short\\s+)*([A-Za-z_][A-Za-z0-9_:]*)\\s+(.+)$").matcher(s);
        if (!m.find()) return out;
        String type = m.group(1);
        if (type.startsWith("std::")) type = type.substring(5);
        if (!SCALAR_TYPES.contains(type)) return out;
        String rest = m.group(2);
        int semi = rest.indexOf(';');
        if (semi >= 0) rest = rest.substring(0, semi);
        for (String part : rest.split(",")) {
            String p = part.split("=")[0].trim();
            if (p.contains("[") || p.contains("(") || p.startsWith("*")) continue;
            p = p.replaceFirst("^[&\\s]+", "");
            if (p.matches("^[A-Za-z_][A-Za-z0-9_]*$") && !SKIP_NAMES.contains(p) && !SCALAR_TYPES.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private Set<String> extractFuncParams(String[] lines, int braceLineIdx) {
        Set<String> out = new LinkedHashSet<>();
        StringBuilder hdr = new StringBuilder();
        for (int i = Math.max(0, braceLineIdx - 1); i <= braceLineIdx; i++) hdr.append(' ').append(lines[i]);
        Matcher m = Pattern.compile("\\(([^()]*)\\)").matcher(hdr.toString());
        if (!m.find()) return out;
        String params = m.group(1).trim();
        if (params.isEmpty() || "void".equals(params)) return out;
        for (String p : params.split(",")) {
            out.addAll(extractSimpleVars(p.trim() + ";"));
        }
        return out;
    }

    private void setupEnv(ProcessBuilder pb, File tcRoot, File tmpDir, String loopSpec, String fnSpec) {
        Map<String, String> env = pb.environment();
        env.put("LD_LIBRARY_PATH", new File(tcRoot, "usr/lib").getAbsolutePath() + ":/system/lib64");
        env.put("PATH", new File(tcRoot, "usr/bin").getAbsolutePath() + ":" + (env.get("PATH") == null ? "/system/bin" : env.get("PATH")));
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("TMP", tmpDir.getAbsolutePath());
        env.put("TEMP", tmpDir.getAbsolutePath());
        if (loopSpec != null && !loopSpec.isEmpty()) env.put("MCP_LOOP_EXPAND", loopSpec);
        else env.remove("MCP_LOOP_EXPAND");
        if (fnSpec != null && !fnSpec.isEmpty()) env.put("MCP_FN_EXPAND", fnSpec);
        else env.remove("MCP_FN_EXPAND");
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

    private static class TraceSession {
        final String id;
        final File runDir;
        final File exeFile;
        final StringBuilder stdinAccum;
        volatile Process liveProcess;
        volatile OutputStream liveStdin;
        volatile boolean liveStopped = false;
        volatile int waitingLine = 0;
        volatile boolean promptedWait = false;
        volatile long lastEventMs = 0;

        TraceSession(String id, File runDir, File exeFile, String presetStdin) {
            this.id = id;
            this.runDir = runDir;
            this.exeFile = exeFile;
            this.stdinAccum = new StringBuilder(presetStdin == null ? "" : presetStdin);
        }
    }
}
