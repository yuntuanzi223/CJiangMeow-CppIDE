const http = require('http');
const fs = require('fs');
const path = require('path');

const MIME_MAP = {
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.svg': 'image/svg+xml',
  '.mp4': 'video/mp4',
  '.webm': 'video/webm',
  '.mkv': 'video/x-matroska',
  '.mov': 'video/quicktime',
  '.mp3': 'audio/mpeg',
  '.ogg': 'audio/ogg',
  '.wav': 'audio/wav',
  '.wasm': 'application/wasm',
  '.pkg': 'application/octet-stream',
  '.tex': 'application/octet-stream'
};

class WallpaperBridge {
  constructor(appRoot) {
    this.appRoot = appRoot;
    this.dirMap = new Map(); // id -> absDir
    this.server = null;
    this.port = 0;
  }

  _findEngineFile() {
    const candidates = [
      path.join(this.appRoot, 'node_modules', 'webwallgl', 'webwallgl.global.min.js'),
      path.join(process.resourcesPath || '', 'app.asar.unpacked', 'node_modules', 'webwallgl', 'webwallgl.global.min.js'),
      path.join(process.resourcesPath || '', 'app', 'node_modules', 'webwallgl', 'webwallgl.global.min.js')
    ];
    for (const c of candidates) {
      if (c && fs.existsSync(c)) return c;
    }
    try {
      return require.resolve('webwallgl/webwallgl.global.min.js');
    } catch (_) {}
    return null;
  }

  _findHostHtml() {
    const candidates = [
      path.join(this.appRoot, 'renderer', 'scene-live.html'),
      path.join(process.resourcesPath || '', 'app', 'renderer', 'scene-live.html')
    ];
    for (const c of candidates) {
      if (c && fs.existsSync(c)) return c;
    }
    return null;
  }

  registerDir(id, absDir) {
    this.dirMap.set(String(id), path.resolve(absDir));
  }

  getBaseUrl() {
    return this.port ? `http://127.0.0.1:${this.port}` : '';
  }

  getWallpaperBaseUrl(id) {
    return `${this.getBaseUrl()}/wp/${encodeURIComponent(id)}/`;
  }

  getSceneLiveUrl(id, fallbackUrl) {
    const src = this.getWallpaperBaseUrl(id);
    const q = new URLSearchParams({ src });
    if (fallbackUrl) q.set('fallback', fallbackUrl);
    return `${this.getBaseUrl()}/scene-live/index.html?${q.toString()}`;
  }

  _serveFile(req, res, absPath) {
    if (!absPath || !fs.existsSync(absPath)) {
      res.statusCode = 404;
      res.end('Not Found');
      return;
    }
    const stat = fs.statSync(absPath);
    if (!stat.isFile()) {
      res.statusCode = 404;
      res.end('Not Found');
      return;
    }
    const ext = path.extname(absPath).toLowerCase();
    const mime = MIME_MAP[ext] || 'application/octet-stream';
    res.setHeader('Content-Type', mime);
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader('Access-Control-Allow-Origin', '*');

    const range = req.headers.range;
    if (range) {
      const m = range.match(/bytes=(\d+)-(\d*)/);
      if (m) {
        const start = parseInt(m[1], 10);
        const end = m[2] ? Math.min(parseInt(m[2], 10), stat.size - 1) : stat.size - 1;
        if (start <= end && start < stat.size) {
          res.statusCode = 206;
          res.setHeader('Content-Range', `bytes ${start}-${end}/${stat.size}`);
          res.setHeader('Content-Length', end - start + 1);
          fs.createReadStream(absPath, { start, end }).pipe(res);
          return;
        }
      }
    }
    res.statusCode = 200;
    res.setHeader('Content-Length', stat.size);
    if ((req.method || 'GET').toUpperCase() === 'HEAD') {
      res.end();
      return;
    }
    fs.createReadStream(absPath).pipe(res);
  }

  start() {
    if (this.server) return Promise.resolve(this.port);
    return new Promise((resolve) => {
      this.server = http.createServer((req, res) => {
        try {
          const u = new URL(req.url || '/', 'http://127.0.0.1');
          const pathname = decodeURIComponent(u.pathname);

          if (pathname === '/engine/webwallgl.global.min.js') {
            const eng = this._findEngineFile();
            this._serveFile(req, res, eng);
            return;
          }

          if (pathname === '/scene-live/index.html') {
            const htmlPath = this._findHostHtml();
            this._serveFile(req, res, htmlPath);
            return;
          }

          if (pathname.startsWith('/wp/')) {
            const rest = pathname.slice(4);
            const slash = rest.indexOf('/');
            if (slash <= 0) {
              res.statusCode = 404;
              res.end('Bad wallpaper path');
              return;
            }
            const id = rest.slice(0, slash);
            const rel = rest.slice(slash + 1);
            const rootDir = this.dirMap.get(id);
            if (!rootDir) {
              res.statusCode = 404;
              res.end('Unknown wallpaper');
              return;
            }
            const safeRel = rel.replace(/^\/+/, '');
            const full = path.resolve(rootDir, safeRel);
            if (!full.startsWith(rootDir)) {
              res.statusCode = 403;
              res.end('Forbidden');
              return;
            }
            this._serveFile(req, res, full);
            return;
          }

          res.statusCode = 404;
          res.end('Not Found');
        } catch (e) {
          res.statusCode = 500;
          res.end('Error: ' + e.message);
        }
      });

      this.server.listen(0, '127.0.0.1', () => {
        const addr = this.server.address();
        this.port = addr && typeof addr === 'object' ? addr.port : 0;
        resolve(this.port);
      });
    });
  }

  stop() {
    if (this.server) {
      try { this.server.close(); } catch (_) {}
      this.server = null;
      this.port = 0;
    }
  }
}

module.exports = WallpaperBridge;
