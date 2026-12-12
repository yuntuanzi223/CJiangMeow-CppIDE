const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { spawn } = require('child_process');

const RUNTIME_HEADER = `#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <string>
#include <vector>
#include <unordered_map>
#include <type_traits>
namespace __mcp_tr {
  static int total_emitted = 0;
  static const int MAX_EMIT = 4500;
  struct Frame {
    bool is_fn;
    int id;
    std::string label;
    int iter = 0;
    int exp_l = -1, exp_r = -1;
    std::vector<std::string> last_buf;
    bool capturing_last = false;
    bool suppressed = false;
  };
  static std::vector<Frame*> stack;
  struct FnStats {
    int total_calls = 0;
    int active_depth = 0;
    int max_depth = 0;
    int line = 0;
    int exp_l = -1, exp_r = -1;
    bool exp_parsed = false;
    std::string name;
    std::vector<std::string> last_buf;
    bool has_skipped = false;
    int first_skipped = 2;
    int last_skipped = 0;
  };
  static std::unordered_map<int, FnStats> fn_stats;
  static void parse_expand(const char* env_name, int target_id, int &l, int &r) {
    const char* env = std::getenv(env_name);
    if (!env || !*env) return;
    std::string s(env);
    size_t pos = 0;
    while (pos < s.size()) {
      size_t semi = s.find(';', pos);
      std::string tok = (semi == std::string::npos) ? s.substr(pos) : s.substr(pos, semi - pos);
      pos = (semi == std::string::npos) ? s.size() : semi + 1;
      int id = 0, a = 0, b = 0;
      if (std::sscanf(tok.c_str(), "%d:%d-%d", &id, &a, &b) == 3 && id == target_id) { l = a; r = b; return; }
    }
  }
  static void emit_raw(const std::string& line) {
    if (total_emitted >= MAX_EMIT) return;
    total_emitted++;
    std::fflush(stdout);
    std::fwrite(line.data(), 1, line.size(), stderr);
    std::fflush(stderr);
  }
  static void record(const std::string& line) {
    for (int i = (int)stack.size() - 1; i >= 0; --i) {
      if (stack[i]->suppressed) return;
      if (stack[i]->capturing_last) {
        if (stack[i]->last_buf.size() < 80) stack[i]->last_buf.push_back(line);
        return;
      }
    }
    emit_raw(line);
  }
  struct Guard {
    Frame ctx;
    Guard(int id, const char* lbl) {
      ctx.is_fn = false; ctx.id = id; ctx.label = lbl;
      parse_expand("MCP_LOOP_EXPAND", id, ctx.exp_l, ctx.exp_r);
      stack.push_back(&ctx);
    }
    void next() {
      ctx.iter++;
      bool in_exp = (ctx.exp_l > 0 && ctx.iter >= ctx.exp_l && ctx.iter <= ctx.exp_r);
      if (ctx.iter == 1 || in_exp) {
        ctx.capturing_last = false;
        ctx.last_buf.clear();
        std::ostringstream os;
        os << "__MCP_EV__|loop_iter|" << ctx.id << "|" << ctx.iter << "|" << ctx.label << "\\n";
        record(os.str());
      } else {
        ctx.capturing_last = true;
        ctx.last_buf.clear();
        std::ostringstream os;
        os << "__MCP_EV__|loop_iter|" << ctx.id << "|" << ctx.iter << "|" << ctx.label << "\\n";
        ctx.last_buf.push_back(os.str());
      }
    }
    ~Guard() {
      if (!stack.empty() && stack.back() == &ctx) stack.pop_back();
      if (ctx.iter > 1 && ctx.capturing_last) {
        int first_skipped = (ctx.exp_r >= 2 && ctx.exp_r < ctx.iter - 1) ? (ctx.exp_r + 1) : 2;
        int last_skipped = ctx.iter - 1;
        if (last_skipped >= first_skipped) {
          std::ostringstream os;
          os << "__MCP_EV__|loop_skip|" << ctx.id << "|" << first_skipped << "|" << last_skipped << "|" << ctx.iter << "|" << ctx.label << "\\n";
          record(os.str());
        }
        for (const auto& s : ctx.last_buf) record(s);
      }
    }
  };
  struct FnGuard {
    Frame ctx;
    int call_no = 0;
    int depth = 0;
    FnGuard(int fn_id, const char* name, const std::string& args) {
      ctx.is_fn = true; ctx.id = fn_id; ctx.label = name;
      auto &st = fn_stats[fn_id];
      st.line = fn_id; st.name = name;
      if (!st.exp_parsed) { parse_expand("MCP_FN_EXPAND", fn_id, st.exp_l, st.exp_r); st.exp_parsed = true; }
      st.total_calls++;
      st.active_depth++;
      if (st.active_depth > st.max_depth) st.max_depth = st.active_depth;
      call_no = st.total_calls;
      depth = st.active_depth;
      bool in_exp = (st.exp_l > 0 && call_no >= st.exp_l && call_no <= st.exp_r);
      if (call_no == 1 || in_exp) {
        ctx.capturing_last = false;
        std::ostringstream os;
        os << "__MCP_EV__|fn_enter|" << fn_id << "|" << call_no << "|" << depth << "|" << name << "|" << args << "\\n";
        record(os.str());
      } else {
        ctx.capturing_last = true;
        ctx.last_buf.clear();
        std::ostringstream os;
        os << "__MCP_EV__|fn_enter|" << fn_id << "|" << call_no << "|" << depth << "|" << name << "|" << args << "\\n";
        ctx.last_buf.push_back(os.str());
        if (!st.has_skipped) { st.has_skipped = true; st.first_skipped = call_no; }
        st.last_skipped = call_no;
      }
      stack.push_back(&ctx);
    }
    ~FnGuard() {
      if (!stack.empty() && stack.back() == &ctx) stack.pop_back();
      auto &st = fn_stats[ctx.id];
      if (ctx.capturing_last) st.last_buf = ctx.last_buf;
      st.active_depth--;
      if (st.active_depth == 0 && st.has_skipped && st.total_calls >= 2) {
        int sk_from = st.first_skipped;
        int sk_to = st.total_calls - 1;
        if (sk_to >= sk_from) {
          std::ostringstream os;
          os << "__MCP_EV__|fn_skip|" << ctx.id << "|" << sk_from << "|" << sk_to << "|" << st.total_calls << "|" << st.max_depth << "|" << st.name << "\\n";
          record(os.str());
        }
        for (const auto& s : st.last_buf) record(s);
        st.has_skipped = false;
        st.last_buf.clear();
      }
    }
  };
  template<typename T, typename = void> struct can_stream : std::false_type {};
  template<typename T> struct can_stream<T, std::void_t<decltype(std::declval<std::ostringstream&>() << std::declval<const T&>())>> : std::true_type {};
  template<typename T> void add_var(std::ostringstream& os, bool& first, const char* name, const T& val) {
    if constexpr (can_stream<T>::value && !std::is_pointer<typename std::decay<T>::type>::value) {
      if (!first) os << "\\t";
      first = false;
      os << name << "=" << val;
    }
  }
  static void step(int line, const char* kind, const std::string& vars) {
    std::ostringstream os;
    os << "__MCP_EV__|step|" << line << "|" << kind << "|" << vars << "\\n";
    record(os.str());
  }
  static void wait_input(int line) {
    std::fflush(stdout);
    std::ostringstream os;
    os << "__MCP_EV__|wait_input|" << line << "\\n";
    emit_raw(os.str());
  }
}
#line 1
`;

const SCALAR_TYPES = new Set(['int', 'long', 'short', 'char', 'float', 'double', 'bool', 'size_t', 'unsigned', 'signed', 'auto', 'string']);
const SKIP_NAMES = new Set(['if', 'else', 'for', 'while', 'do', 'switch', 'case', 'default', 'break', 'continue', 'return', 'main', 'std', 'cin', 'cout', 'endl', 'true', 'false']);

class DynamicTracer {
  constructor(fileStore, compilerEngine) {
    this.fileStore = fileStore;
    this.engine = compilerEngine;
    this.sessions = new Map();
    this.cacheBase = path.join(os.tmpdir(), 'cjiang-cpp-ide');
    fs.mkdirSync(this.cacheBase, { recursive: true });
  }

  startTraceLive(reqId, code, fileName, optionsJson, onChunk) {
    const binDir = this.engine.getToolchainBinDir();
    if (!binDir) {
      onChunk({ reqId, ok: false, error: '内置编译器未就绪' });
      return;
    }

    let opts = {};
    try { opts = JSON.parse(optionsJson || '{}'); } catch (_) {}
    const std = /^c\+\+(11|14|17|20|23)$/.test(opts.std || '') ? opts.std : 'c++17';
    const presetStdin = opts.stdin || '';

    for (const old of this.sessions.values()) this._stopSessionProcess(old);
    if (this.sessions.size >= 2) {
      for (const [k, old] of this.sessions.entries()) {
        this.sessions.delete(k);
        try { fs.rmSync(old.runDir, { recursive: true, force: true }); } catch (_) {}
      }
    }

    const sid = crypto.randomBytes(4).toString('hex');
    const runDir = path.join(this.cacheBase, 'trace_' + sid);
    fs.mkdirSync(runDir, { recursive: true });

    const fName = fileName || 'main.cpp';
    const workDir = this.fileStore.getSourceDir(fName);
    this.fileStore.stageDirectoryForCompile(fName, runDir);
    const baseName = this.fileStore.sanitizeFileName(fName);
    const isCFile = /\.c$/i.test(baseName);
    const srcPath = path.join(runDir, baseName);
    const exePath = path.join(runDir, 'trace.exe');
    fs.writeFileSync(srcPath, this.instrumentCode(code == null ? '' : String(code)), 'utf8');

    const args = [`-std=${std}`, '-O0', '-I', runDir, '-I', workDir];
    if (isCFile) args.push('-x', 'c++');
    args.push(srcPath, '-o', exePath, '-static-libgcc', '-static-libstdc++');

    const ct0 = Date.now();
    const compileBanner = `── 开始编译 (${std} -O0${isCFile ? ' · C按C++编译' : ''} · 动态追踪) ──\n`;
    const cp = spawn(path.join(binDir, 'g++.exe'), args, {
      cwd: runDir,
      env: this.engine.getToolEnv(binDir),
      windowsHide: true
    });
    let cLog = '';
    cp.stdout.on('data', d => { cLog += d.toString('utf8'); });
    cp.stderr.on('data', d => { cLog += d.toString('utf8'); });
    cp.on('error', (err) => {
      try { fs.rmSync(runDir, { recursive: true, force: true }); } catch (_) {}
      onChunk({
        reqId,
        ok: false,
        compileFailed: true,
        compileMs: Date.now() - ct0,
        compileLog: compileBanner + '启动内置 g++ 失败: ' + err.message,
        error: '启动内置 g++ 失败: ' + err.message
      });
    });

    cp.on('close', (cCode) => {
      const compileMs = Date.now() - ct0;
      if (cCode !== 0 || !fs.existsSync(exePath)) {
        try { fs.rmSync(runDir, { recursive: true, force: true }); } catch (_) {}
        const msg = cLog.trim() || '追踪插桩编译失败';
        onChunk({
          reqId,
          ok: false,
          compileFailed: true,
          compileMs,
          compileLog: compileBanner + msg,
          error: msg
        });
        return;
      }

      const fullCompileLog = compileBanner + (cLog.trim() ? (cLog.trim() + '\n') : '') + `✅ 编译通过（${compileMs} ms）`;
      const sess = {
        id: sid,
        runDir,
        workDir,
        exePath,
        stdinAccum: presetStdin,
        liveProc: null,
        liveStopped: false,
        waitingLine: 0,
        promptedWait: false,
        lastEventMs: Date.now()
      };
      this.sessions.set(sid, sess);

      const t0 = Date.now();
      const p = spawn(exePath, [], {
        cwd: workDir,
        env: this.engine.getToolEnv(binDir),
        windowsHide: true
      });
      sess.liveProc = p;
      sess.lastEventMs = Date.now();

      if (presetStdin) {
        try {
          p.stdin.write(presetStdin.endsWith('\n') ? presetStdin : presetStdin + '\n');
        } catch (_) {}
      }

      const pendingEvents = [];
      let fullOutput = '';
      let carry = '';
      let sentCompileLog = false;
      let activeRunMs = 0;
      let timedOut = false;

      const handleLine = (ln) => {
        sess.lastEventMs = Date.now();
        const evPos = ln.indexOf('__MCP_EV__|');
        if (evPos >= 0) {
          if (evPos > 0 && fullOutput.length < 65536) {
            fullOutput += ln.slice(0, evPos);
          }
          const ev = this.parseEventLine(ln.slice(evPos), fullOutput.length);
          if (ev) {
            if (ev.type === 'wait_input') {
              sess.waitingLine = ev.line || 0;
              sess.promptedWait = false;
            } else {
              sess.waitingLine = 0;
              sess.promptedWait = false;
              pendingEvents.push(ev);
            }
          }
        } else {
          if (fullOutput.length < 65536) {
            fullOutput += ln + '\n';
          }
        }
      };

      const onData = (chunk) => {
        carry += chunk.toString('utf8');
        let nl;
        while ((nl = carry.indexOf('\n')) >= 0) {
          const line = carry.slice(0, nl).replace(/\r$/, '');
          carry = carry.slice(nl + 1);
          handleLine(line);
        }
      };
      p.stdout.on('data', onData);
      p.stderr.on('data', onData);

      const monitor = setInterval(() => {
        if (sess.liveStopped) {
          clearInterval(monitor);
          return;
        }
        if (sess.waitingLine > 0 && !sess.promptedWait && (Date.now() - sess.lastEventMs >= 120)) {
          sess.promptedWait = true;
          const batch = pendingEvents.splice(0, pendingEvents.length);
          batch.push({ type: 'wait_input', line: sess.waitingLine, outLen: fullOutput.length });
          const payload = {
            reqId,
            ok: true,
            sessionId: sid,
            events: batch,
            output: fullOutput,
            waitingInput: true,
            waitLine: sess.waitingLine,
            finished: false,
            runTimeMs: Date.now() - t0
          };
          if (!sentCompileLog) {
            payload.compileLog = fullCompileLog;
            payload.compileMs = compileMs;
            sentCompileLog = true;
          }
          onChunk(payload);
        } else if (!sess.promptedWait) {
          activeRunMs += 40;
          if (activeRunMs >= 8000) {
            timedOut = true;
            try { p.kill('SIGKILL'); } catch (_) {}
          }
        }
      }, 40);

      p.on('close', (exitCode) => {
        clearInterval(monitor);
        if (carry.length > 0) {
          handleLine(carry.replace(/\r$/, ''));
          carry = '';
        }
        const wasStopped = sess.liveStopped;
        this._stopSessionProcess(sess);
        if (wasStopped) return;

        const batch = pendingEvents.splice(0, pendingEvents.length);
        const finalPayload = {
          reqId,
          ok: true,
          sessionId: sid,
          events: batch,
          output: fullOutput,
          waitingInput: false,
          finished: true,
          timedOut,
          exitCode: exitCode == null ? 0 : exitCode,
          runTimeMs: Date.now() - t0
        };
        if (!sentCompileLog) {
          finalPayload.compileLog = fullCompileLog;
          finalPayload.compileMs = compileMs;
        }
        onChunk(finalPayload);
      });
    });
  }

  sendTraceInput(sessionId, text) {
    const sess = this.sessions.get(sessionId);
    if (!sess || !sess.liveProc || !sess.liveProc.stdin || sess.liveProc.killed) return false;
    try {
      const data = text == null ? '\n' : (String(text).endsWith('\n') ? String(text) : String(text) + '\n');
      sess.stdinAccum += data;
      sess.promptedWait = false;
      sess.lastEventMs = Date.now();
      sess.liveProc.stdin.write(data);
      return true;
    } catch (_) {
      return false;
    }
  }

  stopLiveTrace(sessionId) {
    if (!sessionId) {
      for (const s of this.sessions.values()) this._stopSessionProcess(s);
      return;
    }
    const sess = this.sessions.get(sessionId);
    if (sess) this._stopSessionProcess(sess);
  }

  _stopSessionProcess(sess) {
    if (!sess) return;
    sess.liveStopped = true;
    if (sess.liveProc) {
      try { if (sess.liveProc.stdin) sess.liveProc.stdin.end(); } catch (_) {}
      try { if (!sess.liveProc.killed) sess.liveProc.kill('SIGKILL'); } catch (_) {}
    }
    sess.liveProc = null;
  }

  expandTrace(reqId, sessionId, expandKind, expandSpec) {
    return new Promise((resolve) => {
      const sess = this.sessions.get(sessionId);
      const binDir = this.engine.getToolchainBinDir();
      if (!sess || !fs.existsSync(sess.exePath) || !binDir) {
        resolve({ reqId, ok: false, error: '追踪会话已过期，请重新点击「🎬 追踪」' });
        return;
      }
      const env = this.engine.getToolEnv(binDir);
      if (expandKind === 'fn') env.MCP_FN_EXPAND = expandSpec || '';
      else env.MCP_LOOP_EXPAND = expandSpec || '';

      const t0 = Date.now();
      const p = spawn(sess.exePath, [], { cwd: sess.workDir || sess.runDir, env, windowsHide: true });
      try {
        if (sess.stdinAccum) {
          p.stdin.write(sess.stdinAccum.endsWith('\n') ? sess.stdinAccum : sess.stdinAccum + '\n');
        }
        p.stdin.end();
      } catch (_) {}

      const events = [];
      let fullOutput = '';
      let carry = '';
      let timedOut = false;
      const timer = setTimeout(() => {
        timedOut = true;
        try { p.kill('SIGKILL'); } catch (_) {}
      }, 8000);

      const handleLine = (ln) => {
        const evPos = ln.indexOf('__MCP_EV__|');
        if (evPos >= 0) {
          if (evPos > 0 && fullOutput.length < 65536) fullOutput += ln.slice(0, evPos);
          const ev = this.parseEventLine(ln.slice(evPos), fullOutput.length);
          if (ev && ev.type !== 'wait_input') events.push(ev);
        } else if (fullOutput.length < 65536) {
          fullOutput += ln + '\n';
        }
      };

      const onData = (chunk) => {
        carry += chunk.toString('utf8');
        let nl;
        while ((nl = carry.indexOf('\n')) >= 0) {
          handleLine(carry.slice(0, nl).replace(/\r$/, ''));
          carry = carry.slice(nl + 1);
        }
      };
      p.stdout.on('data', onData);
      p.stderr.on('data', onData);

      p.on('close', (exitCode) => {
        clearTimeout(timer);
        if (carry.length > 0) handleLine(carry.replace(/\r$/, ''));
        resolve({
          reqId,
          ok: true,
          sessionId,
          events,
          output: fullOutput,
          timedOut,
          exitCode: exitCode == null ? 0 : exitCode,
          runTimeMs: Date.now() - t0
        });
      });
    });
  }

  parseEventLine(ln, outputOffset) {
    const p = ln.split('|');
    if (p.length < 3) return null;
    const type = p[1];
    const ev = { type, outLen: outputOffset };
    if (type === 'wait_input') {
      ev.line = parseInt(p[2], 10);
      return ev;
    }
    if (type === 'step' && p.length >= 5) {
      ev.line = parseInt(p[2], 10);
      ev.kind = p[3];
      ev.vars = p[4];
      return ev;
    }
    if (type === 'loop_iter' && p.length >= 5) {
      ev.loopId = parseInt(p[2], 10);
      ev.line = ev.loopId;
      ev.iter = parseInt(p[3], 10);
      ev.label = p[4];
      return ev;
    }
    if (type === 'loop_skip' && p.length >= 7) {
      ev.loopId = parseInt(p[2], 10);
      ev.line = ev.loopId;
      ev.from = parseInt(p[3], 10);
      ev.to = parseInt(p[4], 10);
      ev.total = parseInt(p[5], 10);
      ev.label = p[6];
      return ev;
    }
    if (type === 'fn_enter' && p.length >= 7) {
      ev.fnId = parseInt(p[2], 10);
      ev.line = ev.fnId;
      ev.callNo = parseInt(p[3], 10);
      ev.depth = parseInt(p[4], 10);
      ev.name = p[5];
      ev.vars = p[6];
      return ev;
    }
    if (type === 'fn_skip' && p.length >= 8) {
      ev.fnId = parseInt(p[2], 10);
      ev.line = ev.fnId;
      ev.from = parseInt(p[3], 10);
      ev.to = parseInt(p[4], 10);
      ev.total = parseInt(p[5], 10);
      ev.maxDepth = parseInt(p[6], 10);
      ev.name = p[7];
      return ev;
    }
    return null;
  }

  instrumentCode(source) {
    const lines = source.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
    let out = RUNTIME_HEADER;
    let braceDepth = 0;
    let inBlockComment = false;
    let inStructOrClass = false;
    let structDepth = -1;
    let pendingLoopId = -1;
    const loopGuardCloseDepth = new Map();
    const scopeVars = [new Set()];

    for (let i = 0; i < lines.length; i++) {
      const ln = i + 1;
      const raw = lines[i];
      const trimmed = raw.trim();

      if (inBlockComment) {
        out += raw + '\n';
        if (trimmed.includes('*/')) inBlockComment = false;
        continue;
      }
      if (trimmed.startsWith('/*')) {
        out += raw + '\n';
        if (!trimmed.includes('*/')) inBlockComment = true;
        continue;
      }
      if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('//')) {
        out += raw + '\n';
        continue;
      }

      if (/^(struct|class|enum|union)\s+\w+/.test(trimmed) && !trimmed.endsWith(';')) {
        inStructOrClass = true;
        structDepth = braceDepth;
      }

      // Function entry at top-level
      if (!inStructOrClass && braceDepth === 0 && trimmed.includes('{') && !trimmed.endsWith(';')) {
        const fnName = this._extractFunctionName(lines, i);
        const params = this._extractFuncParams(lines, i);
        out += raw + '\n';
        const delta = this._countBraces(trimmed);
        for (let d = 0; d < delta; d++) {
          braceDepth++;
          scopeVars.push(new Set());
        }
        if (scopeVars.length > 1) {
          for (const pv of params) scopeVars[scopeVars.length - 1].add(pv);
        }
        if (fnName && fnName !== 'main' && braceDepth === 1) {
          out += `__mcp_tr::FnGuard __mcp_fn_${ln}(${ln}, "${fnName}", ${this._buildVarsExpr([...params])});\n#line ${ln + 1}\n`;
        }
        continue;
      }

      const isLoopHdr = !inStructOrClass && braceDepth >= 1 && /^(for|while)\s*\(/.test(trimmed) && !trimmed.endsWith(';');
      if (isLoopHdr) {
        const hasOpenBrace = trimmed.includes('{');
        const nextIsBrace = !hasOpenBrace && this._nextNonEmptyStartsWithBrace(lines, i + 1);
        if (hasOpenBrace || nextIsBrace) {
          const safeLbl = trimmed.replace(/\\/g, '\\\\').replace(/"/g, "'").replace(/\|/g, ' ');
          const shortLbl = safeLbl.length > 36 ? safeLbl.slice(0, 36) + '…' : safeLbl;
          out += `{ __mcp_tr::Guard __mcp_lg_${ln}(${ln}, "${shortLbl}");\n#line ${ln}\n`;
          loopGuardCloseDepth.set(braceDepth, (loopGuardCloseDepth.get(braceDepth) || 0) + 1);
          out += raw + '\n';
          if (hasOpenBrace) {
            out += `__mcp_lg_${ln}.next();\n#line ${ln + 1}\n`;
          } else {
            pendingLoopId = ln;
          }
          const delta = this._countBraces(trimmed);
          for (let d = 0; d < delta; d++) {
            braceDepth++;
            const nv = new Set();
            if (trimmed.startsWith('for')) {
              for (const v of this._extractSimpleVars(trimmed)) nv.add(v);
            }
            scopeVars.push(nv);
          }
          continue;
        }
      }

      if (pendingLoopId > 0 && trimmed === '{') {
        out += raw + '\n';
        out += `__mcp_lg_${pendingLoopId}.next();\n#line ${ln + 1}\n`;
        pendingLoopId = -1;
        braceDepth++;
        scopeVars.push(new Set());
        continue;
      }

      const isRet = trimmed.startsWith('return ') || trimmed === 'return;';
      const canProbe = !inStructOrClass && braceDepth >= 1 && trimmed.endsWith(';')
        && !trimmed.startsWith('using ') && !trimmed.startsWith('typedef ')
        && !trimmed.startsWith('case ') && !trimmed.startsWith('default:')
        && !trimmed.startsWith('break;') && !trimmed.startsWith('continue;')
        && !trimmed.startsWith('else') && !trimmed.startsWith('do ')
        && !/^(if|for|while|switch)\s*\(/.test(trimmed)
        && !trimmed.includes('{') && !trimmed.includes('}');

      const kind = this._classifyStmtKind(trimmed);
      if (canProbe && isRet) {
        out += this._buildStepCall(ln, 'ret', this._collectVisibleVars(scopeVars)) + `\n#line ${ln}\n`;
        out += raw + '\n';
      } else {
        const isSingleLineInputLoop = !canProbe && !inStructOrClass && braceDepth >= 1
          && /^(for|while)\s*\(/.test(trimmed) && trimmed.endsWith(';') && kind === 'input';
        if ((canProbe && kind === 'input') || isSingleLineInputLoop) {
          out += `__mcp_tr::wait_input(${ln});\n#line ${ln}\n`;
        }
        out += raw + '\n';
        if (!inStructOrClass && braceDepth >= 1 && !/^(for|while|if|else|switch|catch)\b/.test(trimmed)) {
          for (const v of this._extractSimpleVars(trimmed)) scopeVars[scopeVars.length - 1].add(v);
        }
        if (canProbe) {
          out += this._buildStepCall(ln, kind, this._collectVisibleVars(scopeVars)) + `\n#line ${ln + 1}\n`;
        }
      }

      const delta = this._countBraces(trimmed);
      if (delta > 0) {
        for (let d = 0; d < delta; d++) {
          braceDepth++;
          scopeVars.push(new Set());
        }
      } else if (delta < 0) {
        for (let d = 0; d < -delta; d++) {
          if (braceDepth > 0) {
            braceDepth--;
            if (scopeVars.length > 1) scopeVars.pop();
          }
          if (inStructOrClass && braceDepth <= structDepth) {
            inStructOrClass = false;
            structDepth = -1;
          }
          const cnt = loopGuardCloseDepth.get(braceDepth) || 0;
          if (cnt > 0) {
            for (let c = 0; c < cnt; c++) out += '}\n';
            loopGuardCloseDepth.delete(braceDepth);
            out += `#line ${ln + 1}\n`;
          }
        }
      }
    }
    return out;
  }

  _extractFunctionName(lines, braceIdx) {
    let hdr = '';
    for (let i = Math.max(0, braceIdx - 1); i <= braceIdx; i++) hdr += ' ' + lines[i];
    const m = hdr.match(/([A-Za-z_][A-Za-z0-9_]*)\s*\([^()]*\)\s*(?:const\s*)?\{/);
    if (m) {
      const n = m[1];
      if (!SKIP_NAMES.has(n) || n === 'main') return n;
    }
    return null;
  }

  _extractFuncParams(lines, braceIdx) {
    const out = new Set();
    let hdr = '';
    for (let i = Math.max(0, braceIdx - 1); i <= braceIdx; i++) hdr += ' ' + lines[i];
    const m = hdr.match(/\(([^()]*)\)/);
    if (!m) return out;
    const params = m[1].trim();
    if (!params || params === 'void') return out;
    for (const p of params.split(',')) {
      for (const v of this._extractSimpleVars(p.trim() + ';')) out.add(v);
    }
    return out;
  }

  _buildVarsExpr(vars) {
    if (!vars.length) return 'std::string()';
    let sb = '[&](){ std::ostringstream __os; bool __f = true; ';
    for (const v of vars.slice(0, 8)) {
      sb += `__mcp_tr::add_var(__os, __f, "${v}", ${v}); `;
    }
    sb += 'return __os.str(); }()';
    return sb;
  }

  _buildStepCall(ln, kind, vars) {
    let sb = '{ std::ostringstream __os; bool __f = true; ';
    for (const v of vars.slice(0, 10)) {
      sb += `__mcp_tr::add_var(__os, __f, "${v}", ${v}); `;
    }
    sb += `__mcp_tr::step(${ln}, "${kind}", __os.str()); }`;
    return sb;
  }

  _collectVisibleVars(scopes) {
    const all = new Set();
    for (let i = scopes.length - 1; i >= 1; i--) {
      for (const v of scopes[i]) all.add(v);
    }
    return [...all];
  }

  _classifyStmtKind(trimmed) {
    if (trimmed.startsWith('return ') || trimmed === 'return;') return 'ret';
    if (/\b(cin|scanf|getline|getchar|gets)\b/.test(trimmed)) return 'input';
    if (/\b(cout|printf|puts)\b/.test(trimmed)) return 'output';
    if (/^(const\s+|static\s+|unsigned\s+|signed\s+|long\s+|short\s+)*(int|long|short|char|float|double|bool|auto|size_t|string|std::string)\b/.test(trimmed)) return 'decl';
    return 'stmt';
  }

  _nextNonEmptyStartsWithBrace(lines, startIdx) {
    for (let i = startIdx; i < lines.length && i < startIdx + 3; i++) {
      const t = lines[i].trim();
      if (!t || t.startsWith('//')) continue;
      return t.startsWith('{');
    }
    return false;
  }

  _countBraces(line) {
    let d = 0, inStr = false, q = '';
    for (let i = 0; i < line.length; i++) {
      const c = line[i];
      if (!inStr && c === '/' && line[i + 1] === '/') break;
      if (inStr) {
        if (c === '\\') { i++; continue; }
        if (c === q) inStr = false;
        continue;
      }
      if (c === '"' || c === '\'') { inStr = true; q = c; continue; }
      if (c === '{') d++;
      else if (c === '}') d--;
    }
    return d;
  }

  _extractSimpleVars(stmt) {
    const out = new Set();
    const s = stmt.replace(/^for\s*\(/, '').trim();
    const m = s.match(/^(?:const\s+|static\s+|unsigned\s+|signed\s+|long\s+|short\s+)*([A-Za-z_][A-Za-z0-9_:]*)\s+(.+)$/);
    if (!m) return out;
    let type = m[1];
    if (type.startsWith('std::')) type = type.slice(5);
    if (!SCALAR_TYPES.has(type)) return out;
    let rest = m[2];
    const semi = rest.indexOf(';');
    if (semi >= 0) rest = rest.slice(0, semi);
    for (const part of rest.split(',')) {
      let p = part.split('=')[0].trim();
      if (p.includes('[') || p.includes('(') || p.startsWith('*')) continue;
      p = p.replace(/^[&\s]+/, '');
      if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(p) && !SKIP_NAMES.has(p) && !SCALAR_TYPES.has(p)) {
        out.add(p);
      }
    }
    return out;
  }
}

module.exports = DynamicTracer;
