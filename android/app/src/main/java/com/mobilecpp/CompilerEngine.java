package com.mobilecpp;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CompilerEngine {
    public interface EventListener {
        void onRunEvent(JSONObject payload);
    }

    private static final int COMPILE_TIMEOUT_S = 120;
    private static final long RUN_TIMEOUT_MS = 60_000L;
    private static final int MAX_LOG = 512 * 1024;
    private static final Pattern DIAG_PATTERN =
            Pattern.compile("^([^:\\n]+):(\\d+):(\\d+):\\s*(fatal error|error|warning):\\s*(.+)$");

    private final Context ctx;
    private final FileStore store;
    private final EventListener listener;
    private volatile File toolchainRoot;
    private volatile String selfTestResult;
    private final ConcurrentHashMap<String, Run> runs = new ConcurrentHashMap<>();

    public CompilerEngine(Context ctx, FileStore store, EventListener listener) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.listener = listener;
        Thread init = new Thread(() -> {
            toolchainRoot = ToolchainInstaller.ensureInstalled(this.ctx);
            if (toolchainRoot != null) {
                runSelfTest();
            } else {
                JSONObject o = new JSONObject();
                try {
                    o.put("ok", false);
                    o.put("error", "工具链安装失败，root 为 null");
                } catch (Exception ignored) {}
                selfTestResult = o.toString();
            }
        }, "toolchain-init");
        init.setDaemon(true);
        init.start();
    }

    public File getToolchainRoot() {
        return toolchainRoot;
    }

    public JSONObject installStatus() {
        return ToolchainInstaller.getInstallStatus();
    }

    public JSONObject selfTest() {
        JSONObject o = new JSONObject();
        try {
            if (selfTestResult != null) o.put("result", selfTestResult);
            o.put("install", ToolchainInstaller.getInstallStatus());
        } catch (Exception ignored) {}
        return o;
    }

    private File clang() {
        return toolchainRoot == null ? null : new File(toolchainRoot, "usr/bin/clang++");
    }

    private File clangC() {
        File c = toolchainRoot == null ? null : new File(toolchainRoot, "usr/bin/clang");
        return (c != null && c.exists()) ? c : clang();
    }

    private File binDir() {
        return toolchainRoot == null ? null : new File(toolchainRoot, "usr/bin");
    }

    private File libDir() {
        return toolchainRoot == null ? null : new File(toolchainRoot, "usr/lib");
    }

    private void setupEnv(ProcessBuilder pb, File tmpDir) {
        Map<String, String> env = pb.environment();
        String ld = libDir().getAbsolutePath() + ":/system/lib64";
        env.put("LD_LIBRARY_PATH", ld);
        env.put("PATH", binDir().getAbsolutePath() + ":" + (env.get("PATH") == null ? "/system/bin" : env.get("PATH")));
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("TMP", tmpDir.getAbsolutePath());
        env.put("TEMP", tmpDir.getAbsolutePath());
    }

    private void runSelfTest() {
        JSONObject o = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            File c = clang();
            if (c == null || !c.exists()) {
                o.put("ok", false);
                o.put("error", "clang++ 不存在");
                selfTestResult = o.toString();
                return;
            }
            File tmp = new File(ctx.getCacheDir(), "selftest");
            tmp.mkdirs();
            ProcessBuilder pb = new ProcessBuilder(c.getAbsolutePath(), "--version");
            pb.redirectErrorStream(true);
            setupEnv(pb, tmp);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                } catch (Exception ignored) {}
            });
            reader.start();
            boolean finished = p.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                o.put("ok", false);
                o.put("error", "clang++ --version 超过 15s 未返回");
            } else {
                reader.join(1000);
                int code = p.exitValue();
                o.put("ok", code == 0);
                o.put("ms", System.currentTimeMillis() - t0);
                o.put("output", sb.toString().trim());
                if (code != 0) o.put("error", "clang++ 退出码 " + code);
            }
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        selfTestResult = o.toString();
    }

    public JSONObject start(String code, String fileName, String optionsJson) {
        JSONObject res = new JSONObject();
        if (toolchainRoot == null) {
            return putError(res, "工具链正在初始化中，请稍候片刻再运行");
        }
        String std = "c++17";
        String opt = "-O0";
        boolean warnings = false;
        boolean multiFile = false;
        boolean sanitize = false;
        String presetStdin = "";
        JSONArray watchpoints = null;
        try {
            if (optionsJson != null && !optionsJson.isEmpty()) {
                JSONObject opts = new JSONObject(optionsJson);
                String s = opts.optString("std", "c++17");
                if (s.matches("c\\+\\+(11|14|17|20|23)")) std = s;
                String o = opts.optString("opt", "-O0");
                if (o.equals("-O0") || o.equals("-O1") || o.equals("-O2") || o.equals("-O3")) opt = o;
                warnings = opts.optBoolean("warnings", false);
                multiFile = opts.optBoolean("multiFile", false);
                sanitize = opts.optBoolean("sanitize", false);
                presetStdin = opts.optString("stdin", "");
                watchpoints = opts.optJSONArray("watchpoints");
            }
        } catch (Exception ignored) {}

        String rid = UUID.randomUUID().toString();
        Run r = new Run(rid);
        r.sanitizeEnabled = sanitize;
        runs.put(rid, r);

        final String fStd = std;
        final String fOpt = opt;
        final boolean fWarn = warnings;
        final boolean fMulti = multiFile;
        final boolean fSan = sanitize;
        final String fStdin = presetStdin;
        final JSONArray fWatch = watchpoints;
        final String fName = (fileName == null || fileName.isEmpty()) ? "main.cpp" : fileName;

        Thread worker = new Thread(() -> doStart(r, code == null ? "" : code, fName, fStd, fOpt, fWarn, fMulti, fSan, fStdin, fWatch), "compile-run-" + rid.substring(0, 6));
        worker.setDaemon(true);
        worker.start();

        try {
            res.put("ok", true);
            res.put("runId", rid);
        } catch (Exception ignored) {}
        return res;
    }

    private void doStart(Run r, String code, String fileName, String std, String opt,
                         boolean warnings, boolean multiFile, boolean sanitize,
                         String presetStdin, JSONArray watchpoints) {
        File runDir = new File(ctx.getCacheDir(), "run_" + r.id);
        runDir.mkdirs();
        try {
            // Stage sibling headers (and optional extra .cpp files) from the same directory
            List<File> extraSources = store.stageDirectoryForCompile(fileName, runDir);
            String baseName = store.sanitizeFileName(fileName);
            boolean isCFile = baseName.toLowerCase().endsWith(".c");
            boolean hasWatch = watchpoints != null && watchpoints.length() > 0;
            String compileSource = hasWatch ? injectWatchpoints(code, watchpoints) : code;
            File srcFile = new File(runDir, baseName);
            try (FileOutputStream fos = new FileOutputStream(srcFile)) {
                fos.write(compileSource.getBytes(StandardCharsets.UTF_8));
            }
            File exeFile = new File(runDir, "a.out");

            List<String> cmd = new ArrayList<>();
            cmd.add(clang().getAbsolutePath());
            cmd.add("--sysroot=" + toolchainRoot.getAbsolutePath());
            cmd.add("--target=aarch64-linux-android24");
            cmd.add("-B" + binDir().getAbsolutePath());
            cmd.add("-L" + libDir().getAbsolutePath());
            cmd.add("-Wl,-rpath," + libDir().getAbsolutePath());
            cmd.add("-fuse-ld=lld");
            cmd.add("-stdlib=libc++");
            cmd.add("-std=" + std);
            cmd.add(opt);
            if (warnings) {
                cmd.add("-Wall");
                cmd.add("-Wextra");
            }
            if (sanitize) {
                cmd.add("-fsanitize=undefined");
                cmd.add("-fsanitize-trap=undefined");
                cmd.add("-D_LIBCPP_HARDENING_MODE=_LIBCPP_HARDENING_MODE_EXTENSIVE");
                cmd.add("-Warray-bounds");
                cmd.add("-Wuninitialized");
            }
            cmd.add("-I" + runDir.getAbsolutePath());
            // Requirement 5: .c files are compiled directly as C++ programs
            if (isCFile) {
                cmd.add("-x");
                cmd.add("c++");
            }
            cmd.add(srcFile.getAbsolutePath());
            if (multiFile && !extraSources.isEmpty()) {
                if (isCFile) {
                    cmd.add("-x");
                    cmd.add("none");
                }
                for (File ex : extraSources) {
                    cmd.add(ex.getAbsolutePath());
                }
            }
            cmd.add("-o");
            cmd.add(exeFile.getAbsolutePath());

            String flagsNote = std + " " + opt
                    + (sanitize ? " · 安全检测" : "")
                    + (hasWatch ? " · 变量追踪(" + watchpoints.length() + ")" : "")
                    + (isCFile ? " · C按C++编译" : "");
            r.appendLog("── 开始编译 (" + flagsNote + ") ──\n");
            pushEvent(r);

            long t0 = System.currentTimeMillis();
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(runDir);
            pb.redirectErrorStream(true);
            setupEnv(pb, runDir);

            Process cp = pb.start();
            r.compileProc = cp;

            StringBuilder compileLog = new StringBuilder();
            Thread pumpThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(cp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        compileLog.append(line).append('\n');
                        r.appendLog(line + "\n");
                        pushEvent(r);
                    }
                } catch (Exception ignored) {}
            });
            pumpThread.start();

            boolean done = cp.waitFor(COMPILE_TIMEOUT_S, TimeUnit.SECONDS);
            if (r.cancelled) {
                cp.destroyForcibly();
                r.status = "exited";
                r.compileFailed = true;
                pushEvent(r);
                return;
            }
            if (!done) {
                cp.destroyForcibly();
                r.appendLog("\n编译超时（" + COMPILE_TIMEOUT_S + "s，已强制终止）\n");
                r.compileFailed = true;
                r.status = "exited";
                pushEvent(r);
                return;
            }
            pumpThread.join(1000);
            r.diagnostics = parseDiagnostics(compileLog.toString(), baseName);

            int exit = cp.exitValue();
            if (exit != 0 || !exeFile.isFile()) {
                r.compileFailed = true;
                r.exitCode = exit;
                r.status = "exited";
                pushEvent(r);
                return;
            }

            long ms = System.currentTimeMillis() - t0;
            r.appendLog("✅ 编译通过（" + ms + " ms）\n────────────────────\n");
            exeFile.setExecutable(true, false);

            ProcessBuilder runPb = new ProcessBuilder(exeFile.getAbsolutePath());
            runPb.directory(runDir);
            runPb.redirectErrorStream(true);
            setupEnv(runPb, runDir);

            long runStart = System.currentTimeMillis();
            Process rp = runPb.start();
            r.proc = rp;
            r.stdin = rp.getOutputStream();
            r.status = "running";
            pushEvent(r);

            final int childPid = getProcessPid(rp);
            Thread memSampler = new Thread(() -> {
                while ("running".equals(r.status) && !r.cancelled) {
                    long kb = readProcPeakMemKb(childPid);
                    if (kb > r.peakMemKb) r.peakMemKb = kb;
                    try { Thread.sleep(25); } catch (InterruptedException e) { break; }
                }
            }, "mem-sampler");
            memSampler.setDaemon(true);
            if (childPid > 0) memSampler.start();

            if (presetStdin != null && !presetStdin.isEmpty()) {
                try {
                    String data = presetStdin.endsWith("\n") ? presetStdin : (presetStdin + "\n");
                    r.stdin.write(data.getBytes(StandardCharsets.UTF_8));
                    r.stdin.flush();
                } catch (Exception ignored) {}
            }

            Thread outPump = new Thread(() -> pump(rp.getInputStream(), r));
            outPump.start();

            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(RUN_TIMEOUT_MS);
                    if ("running".equals(r.status) && !r.cancelled) {
                        r.timedOut = true;
                        rp.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {}
            });
            watchdog.setDaemon(true);
            watchdog.start();

            int runExit = rp.waitFor();
            r.runTimeMs = System.currentTimeMillis() - runStart;
            long finalKb = readProcPeakMemKb(childPid);
            if (finalKb > r.peakMemKb) r.peakMemKb = finalKb;
            watchdog.interrupt();
            memSampler.interrupt();
            outPump.join(1500);
            r.exitCode = runExit;
            r.status = "exited";
            pushEvent(r);
        } catch (Exception e) {
            r.appendLog("\n出错：" + e.getMessage() + "\n");
            r.compileFailed = true;
            r.status = "exited";
            pushEvent(r);
        } finally {
            scheduleCleanup(r.id, runDir);
        }
    }

    private void pump(InputStream in, Run r) {
        byte[] buf = new byte[4096];
        StringBuilder pending = new StringBuilder();
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                pending.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                int nl;
                while ((nl = pending.indexOf("\n")) >= 0) {
                    String line = pending.substring(0, nl);
                    pending.delete(0, nl + 1);
                    if (line.startsWith("__MCP_TRACE__|")) {
                        r.addTraceLine(line);
                    } else {
                        r.appendLog(line + "\n");
                    }
                }
                // Flush partial interactive prompt (e.g. printf("Input: ")) if it doesn't look like a trace prefix
                if (pending.length() > 0 && !"__MCP_TRACE__|".startsWith(pending.toString())
                        && !pending.toString().startsWith("__MCP_TRACE__|")) {
                    r.appendLog(pending.toString());
                    pending.setLength(0);
                }
                pushEvent(r);
            }
            if (pending.length() > 0) {
                String rem = pending.toString();
                if (rem.startsWith("__MCP_TRACE__|")) r.addTraceLine(rem);
                else r.appendLog(rem);
                pushEvent(r);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Inject non-invasive C++ watchpoint trace probes into a temporary compile copy.
     * Uses #line directives so compiler diagnostics still report the user's exact line numbers!
     */
    private String injectWatchpoints(String code, JSONArray watchpoints) {
        Map<Integer, List<String>> map = new java.util.HashMap<>();
        for (int i = 0; i < watchpoints.length(); i++) {
            JSONObject wp = watchpoints.optJSONObject(i);
            if (wp == null) continue;
            int ln = wp.optInt("line", 0);
            JSONArray vars = wp.optJSONArray("vars");
            if (ln <= 0 || vars == null || vars.length() == 0) continue;
            List<String> list = new ArrayList<>();
            for (int j = 0; j < vars.length(); j++) {
                String v = vars.optString(j, "").trim();
                if (!v.isEmpty() && v.length() <= 64 && !v.contains("\n") && !v.contains(";")) {
                    list.add(v);
                }
            }
            if (!list.isEmpty()) map.put(ln, list);
        }
        if (map.isEmpty()) return code;

        StringBuilder sb = new StringBuilder();
        sb.append("#include <sstream>\n#include <cstdio>\nstatic int __mcp_tr_cnt = 0;\n#line 1\n");
        String[] lines = code.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int ln = i + 1;
            sb.append(lines[i]).append('\n');
            List<String> vars = map.get(ln);
            if (vars != null) {
                sb.append("{ if (__mcp_tr_cnt < 300) { __mcp_tr_cnt++; std::ostringstream __os; __os << \"__MCP_TRACE__|").append(ln).append("|\"; ");
                for (int k = 0; k < vars.size(); k++) {
                    String expr = vars.get(k);
                    String escName = expr.replace("\\", "\\\\").replace("\"", "\\\"");
                    if (k > 0) sb.append("__os << \"\\t\"; ");
                    sb.append("__os << \"").append(escName).append("=\" << (").append(expr).append("); ");
                }
                sb.append("__os << \"\\n\"; std::string __s = __os.str(); std::fwrite(__s.data(), 1, __s.size(), stderr); std::fflush(stderr); } }\n");
                sb.append("#line ").append(ln + 1).append('\n');
            }
        }
        return sb.toString();
    }

    private int getProcessPid(Process p) {
        if (p == null) return -1;
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Exception ignored) {}
        try {
            Matcher m = Pattern.compile("pid=(\\d+)").matcher(p.toString());
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (Exception ignored) {}
        return -1;
    }

    private long readProcPeakMemKb(int pid) {
        if (pid <= 0) return 0;
        File f = new File("/proc/" + pid + "/status");
        if (!f.isFile()) return 0;
        long hwm = 0, rss = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("VmHWM:")) hwm = parseKb(line);
                else if (line.startsWith("VmRSS:")) rss = parseKb(line);
            }
        } catch (Exception ignored) {}
        return hwm > 0 ? hwm : rss;
    }

    private long parseKb(String line) {
        Matcher m = Pattern.compile("(\\d+)").matcher(line);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }

    private void pushEvent(Run r) {
        if (listener == null) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("runId", r.id);
            ev.put("status", r.status);
            ev.put("compileFailed", r.compileFailed);
            ev.put("timedOut", r.timedOut);
            ev.put("exitCode", r.exitCode);
            synchronized (r.lock) {
                ev.put("total", r.log.length());
            }
            if (r.diagnostics != null) {
                ev.put("diagnostics", r.diagnostics);
            }
            listener.onRunEvent(ev);
        } catch (Exception ignored) {}
    }

    public JSONObject status(String rid, int since) {
        JSONObject res = new JSONObject();
        Run r = runs.get(rid);
        if (r == null) {
            try { res.put("status", "gone"); } catch (Exception ignored) {}
            return res;
        }
        try {
            String chunk;
            int total;
            synchronized (r.lock) {
                total = r.log.length();
                int start = Math.max(0, Math.min(since, total));
                chunk = r.log.substring(start);
            }
            res.put("status", r.status);
            res.put("output", chunk);
            res.put("total", total);
            res.put("compileFailed", r.compileFailed);
            res.put("timedOut", r.timedOut);
            res.put("exitCode", r.exitCode);
            res.put("runTimeMs", r.runTimeMs);
            res.put("peakMemKb", r.peakMemKb);
            res.put("sanitizeEnabled", r.sanitizeEnabled);
            synchronized (r.lock) {
                if (r.traces.length() > 0) res.put("traces", r.traces);
            }
            if (r.diagnostics != null) {
                res.put("diagnostics", r.diagnostics);
            }
        } catch (Exception e) {
            putError(res, e.getMessage());
        }
        return res;
    }

    public JSONObject write(String rid, String text) {
        JSONObject res = new JSONObject();
        Run r = runs.get(rid);
        if (r == null || r.stdin == null || r.stdinClosed) {
            return putError(res, "运行不存在或输入已关闭");
        }
        try {
            r.stdin.write(text.getBytes(StandardCharsets.UTF_8));
            r.stdin.flush();
            res.put("ok", true);
        } catch (Exception e) {
            putError(res, "写入失败: " + e.getMessage());
        }
        return res;
    }

    public JSONObject eof(String rid) {
        JSONObject res = new JSONObject();
        Run r = runs.get(rid);
        if (r != null && r.stdin != null && !r.stdinClosed) {
            r.stdinClosed = true;
            try { r.stdin.close(); } catch (Exception ignored) {}
        }
        try { res.put("ok", true); } catch (Exception ignored) {}
        return res;
    }

    public JSONObject stop(String rid) {
        JSONObject res = new JSONObject();
        Run r = runs.get(rid);
        if (r != null) {
            r.cancelled = true;
            if (r.compileProc != null) r.compileProc.destroyForcibly();
            if (r.proc != null) r.proc.destroyForcibly();
            r.status = "exited";
        }
        try { res.put("ok", true); } catch (Exception ignored) {}
        return res;
    }

    /**
     * Compile current code once and run it against multiple generated test cases.
     * If stdCode (reference C++ solution) is provided, compiles and runs stdCode locally first
     * to compute mathematically exact expected outputs instead of relying on LLM mental math!
     */
    public JSONObject runBatchTestsSync(int reqId, String code, String fileName, String optionsJson,
                                        String casesJson, String stdCode) {
        JSONObject res = new JSONObject();
        File runDir = new File(ctx.getCacheDir(), "batch_" + UUID.randomUUID().toString().substring(0, 8));
        try {
            res.put("reqId", reqId);
            if (toolchainRoot == null) {
                res.put("ok", false);
                res.put("error", "工具链正在初始化中，请稍候再试");
                return res;
            }
            JSONArray cases = new JSONArray(casesJson == null ? "[]" : casesJson);
            if (cases.length() == 0) {
                res.put("ok", false);
                res.put("error", "没有可运行的测试数据");
                return res;
            }

            String std = "c++17";
            String opt = "-O0";
            boolean warnings = false;
            boolean multiFile = false;
            try {
                if (optionsJson != null && !optionsJson.isEmpty()) {
                    JSONObject opts = new JSONObject(optionsJson);
                    String s = opts.optString("std", "c++17");
                    if (s.matches("c\\+\\+(11|14|17|20|23)")) std = s;
                    String o = opts.optString("opt", "-O0");
                    if (o.equals("-O0") || o.equals("-O1") || o.equals("-O2") || o.equals("-O3")) opt = o;
                    warnings = opts.optBoolean("warnings", false);
                    multiFile = opts.optBoolean("multiFile", false);
                }
            } catch (Exception ignored) {}

            runDir.mkdirs();

            // Optional Stage: compile & run reference stdCode to get exact expected outputs
            boolean stdVerified = false;
            String[] stdOutputs = new String[cases.length()];
            if (stdCode != null && !stdCode.trim().isEmpty()) {
                File stdSrc = new File(runDir, "__std_ref.cpp");
                File stdExe = new File(runDir, "__std_ref.out");
                try (FileOutputStream fos = new FileOutputStream(stdSrc)) {
                    fos.write(stdCode.getBytes(StandardCharsets.UTF_8));
                }
                List<String> stdCmd = new ArrayList<>();
                stdCmd.add(clang().getAbsolutePath());
                stdCmd.add("--sysroot=" + toolchainRoot.getAbsolutePath());
                stdCmd.add("--target=aarch64-linux-android24");
                stdCmd.add("-B" + binDir().getAbsolutePath());
                stdCmd.add("-L" + libDir().getAbsolutePath());
                stdCmd.add("-Wl,-rpath," + libDir().getAbsolutePath());
                stdCmd.add("-fuse-ld=lld");
                stdCmd.add("-stdlib=libc++");
                stdCmd.add("-std=c++17");
                stdCmd.add("-O2");
                stdCmd.add(stdSrc.getAbsolutePath());
                stdCmd.add("-o");
                stdCmd.add(stdExe.getAbsolutePath());

                ProcessBuilder spb = new ProcessBuilder(stdCmd);
                spb.directory(runDir);
                spb.redirectErrorStream(true);
                setupEnv(spb, runDir);
                Process sp = spb.start();
                boolean sDone = sp.waitFor(30, TimeUnit.SECONDS);
                if (sDone && sp.exitValue() == 0 && stdExe.isFile()) {
                    stdExe.setExecutable(true, false);
                    boolean allOk = true;
                    for (int i = 0; i < cases.length(); i++) {
                        JSONObject tc = cases.getJSONObject(i);
                        ExecResult er = execBinaryWithInput(stdExe, runDir, tc.optString("input", ""), 4);
                        if (er.timedOut || er.exitCode != 0) {
                            allOk = false;
                            break;
                        }
                        // Cross-check against problem's own sample if marked isSample
                        if (tc.optBoolean("isSample", false) && !tc.optString("expected", "").trim().isEmpty()) {
                            if (!normalizeOutput(er.output).equals(normalizeOutput(tc.optString("expected", "")))) {
                                allOk = false;
                                break;
                            }
                        }
                        stdOutputs[i] = er.output.trim();
                    }
                    stdVerified = allOk;
                }
            }
            res.put("stdVerified", stdVerified);

            String fName = (fileName == null || fileName.isEmpty()) ? "main.cpp" : fileName;
            List<File> extraSources = store.stageDirectoryForCompile(fName, runDir);
            String baseName = store.sanitizeFileName(fName);
            boolean isCFile = baseName.toLowerCase().endsWith(".c");
            File srcFile = new File(runDir, baseName);
            try (FileOutputStream fos = new FileOutputStream(srcFile)) {
                fos.write((code == null ? "" : code).getBytes(StandardCharsets.UTF_8));
            }
            File exeFile = new File(runDir, "a.out");

            List<String> cmd = new ArrayList<>();
            cmd.add(clang().getAbsolutePath());
            cmd.add("--sysroot=" + toolchainRoot.getAbsolutePath());
            cmd.add("--target=aarch64-linux-android24");
            cmd.add("-B" + binDir().getAbsolutePath());
            cmd.add("-L" + libDir().getAbsolutePath());
            cmd.add("-Wl,-rpath," + libDir().getAbsolutePath());
            cmd.add("-fuse-ld=lld");
            cmd.add("-stdlib=libc++");
            cmd.add("-std=" + std);
            cmd.add(opt);
            if (warnings) { cmd.add("-Wall"); cmd.add("-Wextra"); }
            cmd.add("-I" + runDir.getAbsolutePath());
            if (isCFile) { cmd.add("-x"); cmd.add("c++"); }
            cmd.add(srcFile.getAbsolutePath());
            if (multiFile && !extraSources.isEmpty()) {
                if (isCFile) { cmd.add("-x"); cmd.add("none"); }
                for (File ex : extraSources) cmd.add(ex.getAbsolutePath());
            }
            cmd.add("-o");
            cmd.add(exeFile.getAbsolutePath());

            long ct0 = System.currentTimeMillis();
            ProcessBuilder cpb = new ProcessBuilder(cmd);
            cpb.directory(runDir);
            cpb.redirectErrorStream(true);
            setupEnv(cpb, runDir);
            Process cp = cpb.start();
            StringBuilder cLog = new StringBuilder();
            Thread ct = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(cp.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) cLog.append(ln).append('\n');
                } catch (Exception ignored) {}
            });
            ct.start();
            boolean cDone = cp.waitFor(COMPILE_TIMEOUT_S, TimeUnit.SECONDS);
            if (!cDone) {
                cp.destroyForcibly();
                res.put("ok", false);
                res.put("compileFailed", true);
                res.put("compileLog", "编译超时");
                return res;
            }
            ct.join(1000);
            if (cp.exitValue() != 0 || !exeFile.isFile()) {
                res.put("ok", false);
                res.put("compileFailed", true);
                res.put("compileLog", cLog.toString().trim());
                res.put("diagnostics", parseDiagnostics(cLog.toString(), baseName));
                return res;
            }
            exeFile.setExecutable(true, false);
            res.put("compileMs", System.currentTimeMillis() - ct0);

            JSONArray results = new JSONArray();
            for (int i = 0; i < cases.length(); i++) {
                JSONObject tc = cases.getJSONObject(i);
                String name = tc.optString("name", "用例 " + (i + 1));
                String input = tc.optString("input", "");
                String expected = (stdVerified && stdOutputs[i] != null) ? stdOutputs[i] : tc.optString("expected", "");

                JSONObject item = new JSONObject();
                item.put("name", name);
                item.put("input", input);
                item.put("expected", expected);
                item.put("stdVerified", stdVerified && stdOutputs[i] != null);

                ExecResult er = execBinaryWithInput(exeFile, runDir, input, 5);
                item.put("actual", er.output);
                item.put("exitCode", er.exitCode);
                item.put("timedOut", er.timedOut);
                item.put("timeMs", er.timeMs);
                item.put("peakMemKb", er.peakMemKb);
                if (!expected.trim().isEmpty()) {
                    boolean pass = !er.timedOut && er.exitCode == 0 && normalizeOutput(er.output).equals(normalizeOutput(expected));
                    item.put("passed", pass);
                }
                results.put(item);
            }
            res.put("ok", true);
            res.put("results", results);
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("ok", false);
                res.put("error", "批量测试异常: " + e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            deleteRecursive(runDir);
        }
        return res;
    }

    private ExecResult execBinaryWithInput(File exeFile, File runDir, String input, int timeoutSec) throws Exception {
        long rt0 = System.currentTimeMillis();
        ProcessBuilder rpb = new ProcessBuilder(exeFile.getAbsolutePath());
        rpb.directory(runDir);
        rpb.redirectErrorStream(true);
        setupEnv(rpb, runDir);
        Process rp = rpb.start();
        final int childPid = getProcessPid(rp);
        final long[] peakKb = {0};
        final boolean[] running = {true};
        Thread memT = new Thread(() -> {
            while (running[0]) {
                long kb = readProcPeakMemKb(childPid);
                if (kb > peakKb[0]) peakKb[0] = kb;
                try { Thread.sleep(15); } catch (InterruptedException e) { break; }
            }
        });
        memT.setDaemon(true);
        if (childPid > 0) memT.start();
        try (OutputStream os = rp.getOutputStream()) {
            if (input != null && !input.isEmpty()) {
                String feed = input.endsWith("\n") ? input : (input + "\n");
                os.write(feed.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (Exception ignored) {}

        StringBuilder outSb = new StringBuilder();
        Thread rt = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(rp.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[2048];
                int r;
                while ((r = br.read(buf)) != -1) {
                    if (outSb.length() < 32768) outSb.append(buf, 0, r);
                }
            } catch (Exception ignored) {}
        });
        rt.start();

        boolean finished = rp.waitFor(timeoutSec, TimeUnit.SECONDS);
        running[0] = false;
        long finalKb = readProcPeakMemKb(childPid);
        if (finalKb > peakKb[0]) peakKb[0] = finalKb;
        memT.interrupt();
        boolean timedOut = !finished;
        int exitCode = -1;
        if (timedOut) rp.destroyForcibly();
        else exitCode = rp.exitValue();
        rt.join(600);
        return new ExecResult(outSb.toString(), exitCode, timedOut, System.currentTimeMillis() - rt0, peakKb[0]);
    }

    private static class ExecResult {
        final String output;
        final int exitCode;
        final boolean timedOut;
        final long timeMs;
        final long peakMemKb;

        ExecResult(String output, int exitCode, boolean timedOut, long timeMs, long peakMemKb) {
            this.output = output;
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.timeMs = timeMs;
            this.peakMemKb = peakMemKb;
        }
    }

    private String normalizeOutput(String s) {
        if (s == null) return "";
        String[] lines = s.replace("\r\n", "\n").trim().split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines[i].replaceAll("[ \t]+$", ""));
        }
        return sb.toString();
    }

    /**
     * Requirement 5: Check C-language compatibility for a .c file using clang -x c -fsyntax-only.
     * Returns lines where C++ constructs cannot be compiled as standard C.
     */
    public JSONObject checkCCompatSync(int reqId, String code, String fileName) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            if (toolchainRoot == null) {
                res.put("items", new JSONArray());
                return res;
            }
            File dir = new File(ctx.getCacheDir(), "ccompat");
            dir.mkdirs();
            String baseName = store.sanitizeFileName(fileName);
            if (!baseName.toLowerCase().endsWith(".c")) baseName = "check.c";
            File src = new File(dir, baseName);
            try (FileOutputStream fos = new FileOutputStream(src)) {
                fos.write((code == null ? "" : code).getBytes(StandardCharsets.UTF_8));
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(clangC().getAbsolutePath());
            cmd.add("--sysroot=" + toolchainRoot.getAbsolutePath());
            cmd.add("--target=aarch64-linux-android24");
            cmd.add("-x");
            cmd.add("c");
            cmd.add("-std=c11");
            cmd.add("-fsyntax-only");
            cmd.add("-fno-color-diagnostics");
            cmd.add(src.getAbsolutePath());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(dir);
            pb.redirectErrorStream(true);
            setupEnv(pb, dir);
            Process p = pb.start();

            StringBuilder out = new StringBuilder();
            Thread t = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) out.append(ln).append('\n');
                } catch (Exception ignored) {}
            });
            t.start();
            boolean finished = p.waitFor(6, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                res.put("items", new JSONArray());
                return res;
            }
            t.join(500);
            JSONArray diags = parseDiagnostics(out.toString(), baseName);
            JSONArray errorsOnly = new JSONArray();
            for (int i = 0; i < diags.length(); i++) {
                JSONObject d = diags.getJSONObject(i);
                String sev = d.optString("severity", "");
                if ("error".equals(sev) || "fatal error".equals(sev)) {
                    errorsOnly.put(d);
                }
            }
            res.put("items", errorsOnly);
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject completeSync(int reqId, String code, String fileName, int line, int col) {
        JSONObject res = new JSONObject();
        try {
            res.put("reqId", reqId);
            if (toolchainRoot == null) {
                res.put("error", "工具链未就绪");
                return res;
            }
            File dir = new File(ctx.getCacheDir(), "completion");
            dir.mkdirs();
            String baseName = store.sanitizeFileName(fileName);
            boolean isC = baseName.toLowerCase().endsWith(".c");
            File src = new File(dir, baseName);
            try (FileOutputStream fos = new FileOutputStream(src)) {
                fos.write((code == null ? "" : code).getBytes(StandardCharsets.UTF_8));
            }
            int bCol = byteCol(code == null ? "" : code, line, col);
            List<String> cmd = new ArrayList<>();
            cmd.add(clang().getAbsolutePath());
            cmd.add("--sysroot=" + toolchainRoot.getAbsolutePath());
            cmd.add("--target=aarch64-linux-android24");
            cmd.add("-stdlib=libc++");
            cmd.add("-std=c++17");
            cmd.add("-fsyntax-only");
            cmd.add("-Xclang");
            cmd.add("-code-completion-at=" + src.getAbsolutePath() + ":" + line + ":" + bCol);
            if (isC) {
                cmd.add("-x");
                cmd.add("c++");
            }
            cmd.add(src.getAbsolutePath());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(dir);
            pb.redirectErrorStream(true);
            setupEnv(pb, dir);
            Process p = pb.start();

            List<String> lines = new ArrayList<>();
            Thread t = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        if (ln.startsWith("COMPLETION: ")) lines.add(ln);
                    }
                } catch (Exception ignored) {}
            });
            t.start();
            boolean finished = p.waitFor(8, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                res.put("error", "补全超时（8s）");
                return res;
            }
            t.join(500);

            JSONArray items = new JSONArray();
            Set<String> seen = new HashSet<>();
            for (String ln : lines) {
                String body = ln.substring("COMPLETION: ".length());
                String label;
                String detail = "";
                int sep = body.indexOf(" : ");
                if (sep >= 0) {
                    label = body.substring(0, sep).trim();
                    detail = cleanChunks(body.substring(sep + 3).trim());
                } else {
                    label = body.trim();
                }
                if (label.isEmpty() || label.startsWith("Pattern") || label.startsWith("operator")) continue;
                if (seen.add(label)) {
                    JSONObject it = new JSONObject();
                    it.put("label", label);
                    it.put("detail", detail);
                    items.put(it);
                }
            }
            res.put("items", items);
        } catch (Exception e) {
            try {
                res.put("reqId", reqId);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private JSONArray parseDiagnostics(String output, String targetBaseName) {
        JSONArray arr = new JSONArray();
        if (output == null || output.isEmpty()) return arr;
        String[] lines = output.split("\n");
        for (String line : lines) {
            Matcher m = DIAG_PATTERN.matcher(line.trim());
            if (m.find()) {
                String file = m.group(1);
                // Only keep diagnostics for the user's file or local headers
                if (file.contains("/usr/include/")) continue;
                try {
                    JSONObject d = new JSONObject();
                    d.put("file", new File(file).getName());
                    d.put("isCurrent", file.endsWith(targetBaseName));
                    d.put("line", Integer.parseInt(m.group(2)));
                    d.put("col", Integer.parseInt(m.group(3)));
                    d.put("severity", m.group(4));
                    d.put("message", m.group(5));
                    arr.put(d);
                } catch (Exception ignored) {}
            }
        }
        return arr;
    }

    private int byteCol(String code, int line, int charCol) {
        String[] lines = code.split("\n", -1);
        if (line < 1 || line > lines.length) return Math.max(1, charCol);
        String ln = lines[line - 1];
        int end = Math.max(0, Math.min(charCol - 1, ln.length()));
        return ln.substring(0, end).getBytes(StandardCharsets.UTF_8).length + 1;
    }

    private String cleanChunks(String s) {
        return s.replaceAll("\\[#([^#]*)#\\]", "$1 ")
                .replaceAll("<#([^#]*)#>", "$1")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void scheduleCleanup(String rid, File runDir) {
        Thread t = new Thread(() -> {
            try { Thread.sleep(60_000L); } catch (InterruptedException ignored) {}
            runs.remove(rid);
            deleteRecursive(runDir);
        }, "cleanup-" + rid.substring(0, 6));
        t.setDaemon(true);
        t.start();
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

    private JSONObject putError(JSONObject o, String msg) {
        try { o.put("error", msg); } catch (Exception ignored) {}
        return o;
    }

    private static class Run {
        final String id;
        final Object lock = new Object();
        final StringBuilder log = new StringBuilder();
        volatile String status = "compiling";
        volatile boolean compileFailed = false;
        volatile boolean timedOut = false;
        volatile boolean cancelled = false;
        volatile boolean stdinClosed = false;
        volatile int exitCode = 0;
        volatile long runTimeMs = 0;
        volatile long peakMemKb = 0;
        volatile boolean sanitizeEnabled = false;
        final JSONArray traces = new JSONArray();
        volatile Process compileProc;
        volatile Process proc;
        volatile OutputStream stdin;
        volatile JSONArray diagnostics;

        Run(String id) {
            this.id = id;
        }

        void addTraceLine(String raw) {
            try {
                // Format: __MCP_TRACE__|<line>|<k1=v1>\t<k2=v2>
                String[] parts = raw.split("\\|", 3);
                if (parts.length < 3) return;
                int ln = Integer.parseInt(parts[1]);
                JSONObject row = new JSONObject();
                synchronized (lock) {
                    if (traces.length() >= 300) return;
                    row.put("step", traces.length() + 1);
                    row.put("line", ln);
                    row.put("values", parts[2]);
                    traces.put(row);
                }
            } catch (Exception ignored) {}
        }

        void appendLog(String s) {
            if (s == null || s.isEmpty()) return;
            synchronized (lock) {
                if (log.length() < MAX_LOG) {
                    int remain = MAX_LOG - log.length();
                    log.append(s.length() <= remain ? s : s.substring(0, remain));
                }
            }
        }
    }
}
