const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { spawn } = require('child_process');

class CompilerEngine {
  constructor(appRoot, fileStore, sendCallback) {
    this.appRoot = appRoot;
    this.fileStore = fileStore;
    this.sendCallback = sendCallback;
    this.runs = new Map();
    this.cacheBase = path.join(os.tmpdir(), 'cjiang-cpp-ide');
    fs.mkdirSync(this.cacheBase, { recursive: true });
  }

  getToolchainBinDir() {
    const candidates = [
      path.join(this.appRoot, 'toolchain', 'w64devkit', 'bin'),
      path.join(process.resourcesPath || '', 'toolchain', 'w64devkit', 'bin'),
      path.join(path.dirname(process.execPath), 'resources', 'toolchain', 'w64devkit', 'bin'),
      path.join(path.dirname(process.execPath), 'toolchain', 'w64devkit', 'bin')
    ];
    for (const dir of candidates) {
      if (dir && fs.existsSync(path.join(dir, 'g++.exe'))) return dir;
    }
    return null;
  }

  getToolEnv(binDir) {
    const env = { ...process.env };
    if (binDir) {
      env.PATH = `${binDir};${env.PATH || ''}`;
    }
    return env;
  }

  installStatus() {
    const bin = this.getToolchainBinDir();
    if (bin) {
      return { ready: true, state: 'ready', progress: 100, message: '内置编译器 (w64devkit g++) 已就绪' };
    }
    return { ready: false, state: 'error', progress: 0, message: '未找到内置 w64devkit 工具链' };
  }

  _notifyRun(run) {
    if (this.sendCallback) {
      this.sendCallback('__onRunEvent', { runId: run.id, status: run.status });
    }
  }

  _parseDiagnostics(compileLog, baseName) {
    const list = [];
    const seen = new Set();
    for (const ln of String(compileLog || '').split(/\r?\n/)) {
      const m = ln.match(/([^:\\/\r\n]+):(\d+):(\d+):\s*(fatal error|error|warning):\s*(.+)$/);
      if (m) {
        const line = parseInt(m[2], 10);
        const col = parseInt(m[3], 10);
        const severity = m[4].includes('warning') ? 'warning' : 'error';
        const message = m[5].trim();
        const key = `${line}:${col}:${message}`;
        if (!seen.has(key)) {
          seen.add(key);
          list.push({ file: m[1], line, col, severity, message });
        }
      }
    }
    return list;
  }

  start(code, fileName) {
    return this.startWithOptions(code, fileName, '{}');
  }

  startWithOptions(code, fileName, optionsJson) {
    const binDir = this.getToolchainBinDir();
    if (!binDir) {
      return { error: '内置编译器未就绪，请检查 toolchain/w64devkit/bin/g++.exe' };
    }

    let opts = {};
    try { opts = JSON.parse(optionsJson || '{}'); } catch (_) {}
    const std = /^c\+\+(11|14|17|20|23)$/.test(opts.std || '') ? opts.std : 'c++17';
    const opt = /^O[0123s]$/.test(opts.opt || '') ? opts.opt : 'O0';
    const warnings = opts.warnings !== false;
    const presetStdin = opts.stdin || '';

    const runId = crypto.randomBytes(4).toString('hex');
    const runDir = path.join(this.cacheBase, 'run_' + runId);
    fs.mkdirSync(runDir, { recursive: true });

    const fName = fileName || 'main.cpp';
    const workDir = this.fileStore.getSourceDir(fName);
    this.fileStore.stageDirectoryForCompile(fName, runDir);
    const baseName = this.fileStore.sanitizeFileName(fName);
    const isCFile = /\.c$/i.test(baseName);
    const srcPath = path.join(runDir, baseName);
    const exePath = path.join(runDir, 'prog.exe');
    fs.writeFileSync(srcPath, code == null ? '' : String(code), 'utf8');

    const run = {
      id: runId,
      runDir,
      exePath,
      proc: null,
      status: 'compiling',
      output: `── 开始编译 (${std} -${opt}${isCFile ? ' · C按C++编译' : ''}) ──\n`,
      exitCode: 0,
      compileFailed: false,
      timedOut: false,
      runTimeMs: 0,
      diagnostics: [],
      stopped: false,
      timer: null
    };
    this.runs.set(runId, run);

    if (this.runs.size > 6) {
      const oldestKey = this.runs.keys().next().value;
      if (oldestKey && oldestKey !== runId) {
        this.stop(oldestKey);
        this.runs.delete(oldestKey);
      }
    }

    const args = [`-std=${std}`, `-${opt}`, '-I', runDir, '-I', workDir];
    if (warnings) args.push('-Wall', '-Wextra');
    if (isCFile) args.push('-x', 'c++');
    args.push(srcPath, '-o', exePath, '-static-libgcc', '-static-libstdc++');

    const gpp = path.join(binDir, 'g++.exe');
    const ct0 = Date.now();
    const cp = spawn(gpp, args, { cwd: runDir, env: this.getToolEnv(binDir), windowsHide: true });
    run.proc = cp;

    let compileLog = '';
    const onCompData = (chunk) => {
      const s = chunk.toString('utf8');
      compileLog += s;
      run.output += s;
      this._notifyRun(run);
    };
    cp.stdout.on('data', onCompData);
    cp.stderr.on('data', onCompData);

    cp.on('error', (err) => {
      if (run.stopped) return;
      run.compileFailed = true;
      run.exitCode = -1;
      run.status = 'exited';
      run.proc = null;
      run.output += `\n编译器启动失败: ${err.message}\n`;
      this._notifyRun(run);
    });

    cp.on('close', (exitCode) => {
      if (run.stopped) return;
      const compileMs = Date.now() - ct0;
      run.diagnostics = this._parseDiagnostics(compileLog, baseName);
      if (exitCode !== 0 || !fs.existsSync(exePath)) {
        run.compileFailed = true;
        run.exitCode = exitCode == null ? -1 : exitCode;
        run.status = 'exited';
        run.proc = null;
        this._notifyRun(run);
        return;
      }

      run.output += `✅ 编译通过 (${compileMs} ms)\n── 开始运行 ──\n`;
      run.status = 'running';
      this._notifyRun(run);

      const rt0 = Date.now();
      const rp = spawn(exePath, [], { cwd: workDir, env: this.getToolEnv(binDir), windowsHide: true });
      run.proc = rp;

      if (presetStdin) {
        try {
          rp.stdin.write(presetStdin.endsWith('\n') ? presetStdin : presetStdin + '\n');
        } catch (_) {}
      }

      rp.stdout.on('data', (chunk) => {
        if (run.output.length < 262144) run.output += chunk.toString('utf8');
        this._notifyRun(run);
      });
      rp.stderr.on('data', (chunk) => {
        if (run.output.length < 262144) run.output += chunk.toString('utf8');
        this._notifyRun(run);
      });
      rp.on('close', (codeExit) => {
        if (run.timer) { clearTimeout(run.timer); run.timer = null; }
        run.status = 'exited';
        run.exitCode = codeExit == null ? 0 : codeExit;
        run.runTimeMs = Date.now() - rt0;
        run.proc = null;
        this._notifyRun(run);
      });
      rp.on('error', (err) => {
        if (run.timer) { clearTimeout(run.timer); run.timer = null; }
        run.status = 'exited';
        run.exitCode = -1;
        run.output += `\n运行异常: ${err.message}\n`;
        run.proc = null;
        this._notifyRun(run);
      });
    });

    return { ok: true, runId };
  }

  status(runId, since) {
    const run = this.runs.get(runId);
    if (!run) return { status: 'gone', output: '', total: 0 };
    const off = Math.max(0, Math.min(Number(since) || 0, run.output.length));
    return {
      status: run.status,
      output: run.output.slice(off),
      total: run.output.length,
      exitCode: run.exitCode,
      compileFailed: run.compileFailed,
      timedOut: run.timedOut,
      runTimeMs: run.runTimeMs,
      diagnostics: run.diagnostics
    };
  }

  write(runId, text) {
    const run = this.runs.get(runId);
    if (!run || !run.proc || !run.proc.stdin || run.proc.killed) {
      return { ok: false, error: '进程未在运行' };
    }
    try {
      run.proc.stdin.write(String(text == null ? '' : text));
      return { ok: true };
    } catch (e) {
      return { ok: false, error: e.message };
    }
  }

  eof(runId) {
    const run = this.runs.get(runId);
    if (run && run.proc && run.proc.stdin) {
      try { run.proc.stdin.end(); } catch (_) {}
    }
    return { ok: true };
  }

  stop(runId) {
    const run = this.runs.get(runId);
    if (run) {
      run.stopped = true;
      if (run.timer) { clearTimeout(run.timer); run.timer = null; }
      if (run.proc && !run.proc.killed) {
        try { run.proc.kill('SIGKILL'); } catch (_) {}
      }
      run.proc = null;
      run.status = 'exited';
      run.exitCode = -1;
      this._notifyRun(run);
    }
    return { ok: true };
  }

  selfTest() {
    const binDir = this.getToolchainBinDir();
    if (!binDir) return { ok: false, error: '未找到内置 g++.exe' };
    return { ok: true, compiler: path.join(binDir, 'g++.exe') };
  }

  checkCCompat(reqId, code, fileName) {
    const binDir = this.getToolchainBinDir();
    if (!binDir) {
      return Promise.resolve({ reqId, ok: false, warnings: [] });
    }
    return new Promise((resolve) => {
      const tmpDir = path.join(this.cacheBase, 'ccompat_' + crypto.randomBytes(4).toString('hex'));
      fs.mkdirSync(tmpDir, { recursive: true });
      const srcPath = path.join(tmpDir, 'check.c');
      fs.writeFileSync(srcPath, code == null ? '' : String(code), 'utf8');

      const gcc = path.join(binDir, 'gcc.exe');
      const cp = spawn(gcc, ['-fsyntax-only', '-std=c11', '-x', 'c', srcPath], {
        cwd: tmpDir,
        env: this.getToolEnv(binDir),
        windowsHide: true
      });
      let out = '';
      cp.stderr.on('data', d => { out += d.toString('utf8'); });
      cp.stdout.on('data', d => { out += d.toString('utf8'); });
      cp.on('close', () => {
        try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch (_) {}
        const warnings = [];
        const seen = new Set();
        for (const line of out.split(/\r?\n/)) {
          const m = line.match(/check\.c:(\d+):\d+:\s*(?:fatal\s+)?error:\s*(.+)$/);
          if (m) {
            const ln = parseInt(m[1], 10);
            if (!seen.has(ln)) {
              seen.add(ln);
              warnings.push({ line: ln, message: m[2].trim() });
            }
          }
        }
        resolve({ reqId, ok: true, items: warnings, warnings });
      });
    });
  }

  _compileSync(binDir, srcPath, exePath, runDir, std, isCFile) {
    return new Promise((resolve) => {
      const args = [`-std=${std}`, '-O0', '-I', runDir];
      if (isCFile) args.push('-x', 'c++');
      args.push(srcPath, '-o', exePath, '-static-libgcc', '-static-libstdc++');
      const t0 = Date.now();
      const cp = spawn(path.join(binDir, 'g++.exe'), args, {
        cwd: runDir,
        env: this.getToolEnv(binDir),
        windowsHide: true
      });
      let log = '';
      cp.stdout.on('data', d => { log += d.toString('utf8'); });
      cp.stderr.on('data', d => { log += d.toString('utf8'); });
      cp.on('close', (code) => {
        resolve({ ok: code === 0 && fs.existsSync(exePath), log: log.trim(), ms: Date.now() - t0 });
      });
    });
  }

  _runOneCase(binDir, exePath, runDir, inputStr, timeoutMs = 4000) {
    return new Promise((resolve) => {
      const t0 = Date.now();
      const p = spawn(exePath, [], { cwd: runDir, env: this.getToolEnv(binDir), windowsHide: true });
      let stdout = '';
      let stderr = '';
      let timedOut = false;
      const timer = setTimeout(() => {
        timedOut = true;
        try { p.kill('SIGKILL'); } catch (_) {}
      }, timeoutMs);

      p.stdout.on('data', d => { if (stdout.length < 65536) stdout += d.toString('utf8'); });
      p.stderr.on('data', d => { if (stderr.length < 16384) stderr += d.toString('utf8'); });
      try {
        if (inputStr) p.stdin.write(inputStr.endsWith('\n') ? inputStr : inputStr + '\n');
        p.stdin.end();
      } catch (_) {}

      p.on('close', (code) => {
        clearTimeout(timer);
        resolve({ stdout, stderr, exitCode: code == null ? -1 : code, timedOut, ms: Date.now() - t0 });
      });
    });
  }

  async runBatchTests(reqId, code, fileName, optionsJson, casesJson, stdCode) {
    const binDir = this.getToolchainBinDir();
    if (!binDir) return { reqId, ok: false, error: '内置编译器未就绪' };

    let opts = {};
    let cases = [];
    try { opts = JSON.parse(optionsJson || '{}'); } catch (_) {}
    try { cases = JSON.parse(casesJson || '[]'); } catch (_) {}
    const std = /^c\+\+(11|14|17|20|23)$/.test(opts.std || '') ? opts.std : 'c++17';

    const runDir = path.join(this.cacheBase, 'batch_' + crypto.randomBytes(4).toString('hex'));
    fs.mkdirSync(runDir, { recursive: true });
    const fName = fileName || 'main.cpp';
    this.fileStore.stageDirectoryForCompile(fName, runDir);
    const baseName = this.fileStore.sanitizeFileName(fName);
    const isCFile = /\.c$/i.test(baseName);
    const srcPath = path.join(runDir, baseName);
    const exePath = path.join(runDir, 'user.exe');
    fs.writeFileSync(srcPath, code == null ? '' : String(code), 'utf8');

    const comp = await this._compileSync(binDir, srcPath, exePath, runDir, std, isCFile);
    if (!comp.ok) {
      const diagnostics = this._parseDiagnostics(comp.log, baseName);
      try { fs.rmSync(runDir, { recursive: true, force: true }); } catch (_) {}
      return { reqId, ok: false, compileFailed: true, compileLog: comp.log || '编译失败', diagnostics, results: [] };
    }

    // Optional standard reference solution compilation
    let stdExe = null;
    if (stdCode && String(stdCode).trim()) {
      const stdSrc = path.join(runDir, 'std_ref.cpp');
      const stdOut = path.join(runDir, 'std_ref.exe');
      fs.writeFileSync(stdSrc, String(stdCode), 'utf8');
      const sc = await this._compileSync(binDir, stdSrc, stdOut, runDir, std, false);
      if (sc.ok) stdExe = stdOut;
    }

    const norm = (s) => String(s || '').replace(/\r\n/g, '\n').split('\n').map(l => l.trimEnd()).join('\n').trim();
    const results = [];
    const tAll = Date.now();

    for (const tc of cases) {
      const inp = tc.input || '';
      let expected = tc.expected || '';
      if (stdExe) {
        const sr = await this._runOneCase(binDir, stdExe, runDir, inp, 4000);
        if (!sr.timedOut && sr.exitCode === 0) expected = sr.stdout;
      }
      const ur = await this._runOneCase(binDir, exePath, runDir, inp, 4000);
      const actual = ur.stdout;
      const pass = !ur.timedOut && ur.exitCode === 0 && (expected === '' || norm(actual) === norm(expected));
      results.push({
        name: tc.name || '测试',
        input: inp,
        expected: expected.trim(),
        actual: actual.trim(),
        stderr: ur.stderr.trim(),
        passed: pass,
        pass,
        timedOut: ur.timedOut,
        exitCode: ur.exitCode,
        timeMs: ur.ms,
        ms: ur.ms
      });
    }

    try { fs.rmSync(runDir, { recursive: true, force: true }); } catch (_) {}
    return { reqId, ok: true, compileFailed: false, compileMs: comp.ms, stdVerified: !!stdExe, results, totalMs: Date.now() - tAll };
  }
}

module.exports = CompilerEngine;
