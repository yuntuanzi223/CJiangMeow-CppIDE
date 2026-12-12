const http = require('http');
const os = require('os');
const { execFile } = require('child_process');

function isTailscaleIpv4(ip) {
  const parts = String(ip || '').split('.').map(Number);
  return parts.length === 4 && parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127;
}

class CompanionServer {
  constructor(configStore, sendToJs) {
    this.config = configStore;
    this.sendToJs = sendToJs;
    this.server = null;
    this.running = false;
    this.port = Number(this.config.get('companionPort')) || 19777;
    this.lastError = '';
    this.clients = new Map(); // id -> { id, ip, device, connectedAt, res }
    this.nextClientId = 1;
    this.heartbeatTimer = null;
    this.state = {
      version: '1.8.0',
      fileName: 'hello.cpp',
      code: '',
      cursorLine: 1,
      run: { status: 'idle', output: '', exitCode: 0, runTimeMs: 0, compileFailed: false },
      trace: { active: false, playing: false, line: 0, stepIndex: -1, total: 0, vars: {}, events: [], output: '', waitingInput: false },
      ai: { loading: false, messages: [] },
      updatedAt: Date.now()
    };
  }

  getLocalNetInfo() {
    const ifs = os.networkInterfaces();
    let tailscaleIp = '';
    const lanIps = [];
    for (const [name, list] of Object.entries(ifs)) {
      for (const item of (list || [])) {
        if (item.family !== 'IPv4' || item.internal) continue;
        if (isTailscaleIpv4(item.address) || /tailscale/i.test(name)) {
          if (!tailscaleIp) tailscaleIp = item.address;
        } else if (!item.address.startsWith('169.254.')) {
          lanIps.push(item.address);
        }
      }
    }
    return {
      hostName: os.hostname(),
      tailscaleIp,
      lanIps
    };
  }

  getClientList() {
    const list = [];
    for (const c of this.clients.values()) {
      list.push({ id: c.id, ip: c.ip, device: c.device, connectedAt: c.connectedAt });
    }
    return list;
  }

  getStatus() {
    const net = this.getLocalNetInfo();
    return {
      ok: true,
      running: this.running,
      port: this.port,
      error: this.lastError,
      hostName: net.hostName,
      tailscaleIp: net.tailscaleIp,
      lanIps: net.lanIps,
      clients: this.getClientList()
    };
  }

  _notifyClientsChanged() {
    if (this.sendToJs) {
      this.sendToJs('__onCompanionStatus', this.getStatus());
    }
  }

  start(customPort) {
    return new Promise((resolve) => {
      const targetPort = Number(customPort) || this.port || 19777;
      if (targetPort < 1024 || targetPort > 65535) {
        this.lastError = '端口范围必须在 1024 ~ 65535 之间';
        resolve({ ok: false, error: this.lastError, ...this.getStatus() });
        return;
      }

      this.stop().then(() => {
        this.port = targetPort;
        this.config.set('companionPort', targetPort);
        this.lastError = '';

        const srv = http.createServer((req, res) => this._handleReq(req, res));
        srv.on('error', (err) => {
          this.running = false;
          this.lastError = err.code === 'EADDRINUSE'
            ? `端口 ${targetPort} 已被占用，请更换端口`
            : (err.message || String(err));
          this._notifyClientsChanged();
          resolve({ ok: false, error: this.lastError, ...this.getStatus() });
        });

        srv.listen(targetPort, '0.0.0.0', () => {
          this.server = srv;
          this.running = true;
          this.lastError = '';
          this.heartbeatTimer = setInterval(() => {
            for (const [id, c] of this.clients.entries()) {
              try {
                c.res.write(': hb\n\n');
              } catch (_) {
                this.clients.delete(id);
                this._notifyClientsChanged();
              }
            }
          }, 10000);
          this._notifyClientsChanged();
          resolve(this.getStatus());
        });
      });
    });
  }

  stop() {
    return new Promise((resolve) => {
      if (this.heartbeatTimer) {
        clearInterval(this.heartbeatTimer);
        this.heartbeatTimer = null;
      }
      for (const c of this.clients.values()) {
        try { c.res.end(); } catch (_) {}
      }
      this.clients.clear();
      this.running = false;
      if (this.server) {
        const s = this.server;
        this.server = null;
        try {
          s.close(() => resolve());
        } catch (_) {
          resolve();
        }
      } else {
        resolve();
      }
    });
  }

  updateState(partial) {
    if (!partial || typeof partial !== 'object') return;
    this.state = {
      ...this.state,
      ...partial,
      updatedAt: Date.now()
    };
    this._broadcast('state', this.state);
  }

  _broadcast(eventName, dataObj) {
    if (this.clients.size === 0) return;
    const payload = `event: ${eventName}\ndata: ${JSON.stringify(dataObj)}\n\n`;
    let changed = false;
    for (const [id, c] of this.clients.entries()) {
      try {
        c.res.write(payload);
      } catch (_) {
        this.clients.delete(id);
        changed = true;
      }
    }
    if (changed) this._notifyClientsChanged();
  }

  _setCors(res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
    res.setHeader('Cache-Control', 'no-store');
  }

  _handleReq(req, res) {
    this._setCors(res);
    if (req.method === 'OPTIONS') {
      res.writeHead(204);
      res.end();
      return;
    }

    const urlObj = new URL(req.url || '/', 'http://127.0.0.1');
    const pathname = urlObj.pathname;

    if (req.method === 'GET' && pathname === '/api/ping') {
      const net = this.getLocalNetInfo();
      const body = JSON.stringify({
        ok: true,
        app: 'CJiangCppIDE',
        version: '1.8.0',
        hostName: net.hostName,
        port: this.port,
        tailscaleIp: net.tailscaleIp,
        lanIps: net.lanIps,
        clients: this.clients.size,
        serverTs: Date.now()
      });
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(body);
      return;
    }

    if (req.method === 'GET' && pathname === '/api/state') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: true, state: this.state }));
      return;
    }

    if (req.method === 'GET' && pathname === '/api/stream') {
      const id = this.nextClientId++;
      const rawIp = (req.socket && req.socket.remoteAddress) || '';
      const ip = rawIp.replace(/^::ffff:/, '');
      const device = (urlObj.searchParams.get('device') || 'Android 副屏').slice(0, 40);

      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'Access-Control-Allow-Origin': '*'
      });
      res.write(`event: hello\ndata: ${JSON.stringify({ clientId: id, hostName: os.hostname(), port: this.port })}\n\n`);
      res.write(`event: state\ndata: ${JSON.stringify(this.state)}\n\n`);

      this.clients.set(id, { id, ip, device, connectedAt: Date.now(), res });
      this._notifyClientsChanged();

      req.on('close', () => {
        if (this.clients.delete(id)) {
          this._notifyClientsChanged();
        }
      });
      return;
    }

    if (req.method === 'POST' && pathname === '/api/cmd') {
      let raw = '';
      req.on('data', (chunk) => {
        if (raw.length < 262144) raw += chunk.toString('utf8');
      });
      req.on('end', () => {
        try {
          const cmd = JSON.parse(raw || '{}');
          if (this.sendToJs) {
            this.sendToJs('__onCompanionCmd', cmd);
          }
          res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
          res.end(JSON.stringify({ ok: true }));
        } catch (e) {
          res.writeHead(400, { 'Content-Type': 'application/json; charset=utf-8' });
          res.end(JSON.stringify({ ok: false, error: '无效命令 JSON' }));
        }
      });
      return;
    }

    res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({ ok: false, error: 'Not Found' }));
  }

  detectTailscale() {
    return new Promise((resolve) => {
      const net = this.getLocalNetInfo();
      execFile('tailscale', ['status', '--json'], { timeout: 4500, windowsHide: true }, (err, stdout) => {
        if (err) {
          resolve({
            ok: true,
            installed: false,
            connected: !!net.tailscaleIp,
            backendState: net.tailscaleIp ? 'Running(NIC)' : 'NotFound',
            selfIp: net.tailscaleIp,
            selfHost: net.hostName,
            lanIps: net.lanIps,
            peers: [],
            note: net.tailscaleIp ? '通过网卡检测到 Tailscale IP（CLI 不可用）' : '未检测到 Tailscale CLI 或服务'
          });
          return;
        }
        try {
          const j = JSON.parse(stdout || '{}');
          const self = j.Self || {};
          const selfIps = Array.isArray(self.TailscaleIPs) ? self.TailscaleIPs : [];
          const selfIpv4 = selfIps.find(isTailscaleIpv4) || net.tailscaleIp || '';
          const peers = [];
          const peerMap = j.Peer || {};
          for (const p of Object.values(peerMap)) {
            const ips = Array.isArray(p.TailscaleIPs) ? p.TailscaleIPs : [];
            const ipv4 = ips.find(isTailscaleIpv4) || ips[0] || '';
            if (!ipv4) continue;
            peers.push({
              hostName: p.HostName || p.DNSName || ipv4,
              ip: ipv4,
              os: p.OS || '',
              online: !!p.Online,
              active: !!p.Active,
              curAddr: p.CurAddr || ''
            });
          }
          peers.sort((a, b) => (b.online - a.online) || a.hostName.localeCompare(b.hostName));
          resolve({
            ok: true,
            installed: true,
            connected: j.BackendState === 'Running',
            backendState: j.BackendState || 'Unknown',
            selfIp: selfIpv4,
            selfHost: self.HostName || net.hostName,
            lanIps: net.lanIps,
            peers
          });
        } catch (e) {
          resolve({
            ok: false,
            installed: true,
            connected: !!net.tailscaleIp,
            selfIp: net.tailscaleIp,
            selfHost: net.hostName,
            lanIps: net.lanIps,
            peers: [],
            error: '解析 tailscale status 失败'
          });
        }
      });
    });
  }

  pingPeer(target) {
    return new Promise((resolve) => {
      const t = String(target || '').trim();
      if (!t || !/^[a-zA-Z0-9._-]+$/.test(t)) {
        resolve({ ok: false, error: '目标地址无效' });
        return;
      }
      execFile('tailscale', ['ping', '--until-direct=false', '-c', '3', t], { timeout: 8000, windowsHide: true }, (err, stdout, stderr) => {
        const raw = ((stdout || '') + '\n' + (stderr || '')).trim();
        const samples = [];
        let route = '';
        let direct = false;
        for (const line of raw.split(/\r?\n/)) {
          const m = line.match(/via\s+(.+?)\s+in\s+([0-9.]+)(ms|µs|us|s)\b/i);
          if (m) {
            route = m[1];
            if (!/DERP/i.test(route)) direct = true;
            let val = parseFloat(m[2]);
            const unit = m[3].toLowerCase();
            if (unit === 's') val *= 1000;
            else if (unit === 'us' || unit === 'µs') val /= 1000;
            samples.push(Math.round(val * 10) / 10);
          }
        }
        if (samples.length === 0) {
          resolve({ ok: false, target: t, error: err ? (raw || err.message) : (raw || '未收到回复'), raw });
          return;
        }
        const minMs = Math.min(...samples);
        const maxMs = Math.max(...samples);
        const avgMs = Math.round((samples.reduce((a, b) => a + b, 0) / samples.length) * 10) / 10;
        resolve({ ok: true, target: t, samples, minMs, maxMs, avgMs, direct, route, raw });
      });
    });
  }
}

module.exports = CompanionServer;
