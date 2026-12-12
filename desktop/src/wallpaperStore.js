const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');

class WallpaperStore {
  constructor(configStore, wallpaperBridge) {
    this.config = configStore;
    this.bridge = wallpaperBridge;
    this.items = new Map();
  }

  detectSteamWorkshopDir() {
    const candidates = [
      'C:\\Program Files (x86)\\Steam\\steamapps\\workshop\\content\\431960',
      'D:\\SteamLibrary\\steamapps\\workshop\\content\\431960',
      'E:\\SteamLibrary\\steamapps\\workshop\\content\\431960',
      'D:\\Steam\\steamapps\\workshop\\content\\431960',
      'E:\\Steam\\steamapps\\workshop\\content\\431960'
    ];
    for (const c of candidates) {
      if (fs.existsSync(c)) return c;
    }
    return '';
  }

  getLibraryDir() {
    const saved = (this.config.get('wallpaperLibDir') || '').trim();
    if (saved && fs.existsSync(saved)) return saved;
    const auto = this.detectSteamWorkshopDir();
    if (auto) return auto;
    return '';
  }

  setLibraryDir(dir) {
    this.config.set('wallpaperLibDir', dir || '');
  }

  _httpFileUrl(id, relFile) {
    if (!this.bridge || !this.bridge.getBaseUrl()) return '';
    const enc = String(relFile || '').replace(/\\/g, '/').split('/').map(encodeURIComponent).join('/');
    return `${this.bridge.getWallpaperBaseUrl(id)}${enc}`;
  }

  scanLibrary() {
    const root = this.getLibraryDir();
    if (!root) {
      return {
        ok: true,
        hasLibrary: false,
        libraryPath: '',
        items: []
      };
    }
    this.items.clear();
    const list = [];
    try {
      const entries = fs.readdirSync(root, { withFileTypes: true });
      for (const ent of entries) {
        const full = path.join(root, ent.name);
        if (ent.isDirectory()) {
          const pj = path.join(full, 'project.json');
          if (fs.existsSync(pj)) {
            try {
              const meta = JSON.parse(fs.readFileSync(pj, 'utf8'));
              const fileRel = meta.file || '';
              const fileFull = fileRel ? path.join(full, fileRel) : '';
              const type = String(meta.type || '').toLowerCase();
              const prev = meta.preview ? path.join(full, meta.preview) : '';
              const hasPrev = !!(prev && fs.existsSync(prev));
              const id = 'wp_' + ent.name;

              if (this.bridge) this.bridge.registerDir(id, full);
              const prevHttp = hasPrev ? this._httpFileUrl(id, meta.preview) : '';
              const prevUrl = prevHttp || (hasPrev ? pathToFileURL(prev).href : '');

              const hasScenePkg = fs.existsSync(path.join(full, 'scene.pkg')) || fs.existsSync(path.join(full, 'scene.json'));
              if (type === 'scene' || /\.pkg$/i.test(fileRel) || (/scene\.json$/i.test(fileRel) && hasScenePkg)) {
                const liveUrl = (this.bridge && hasScenePkg)
                  ? this.bridge.getSceneLiveUrl(id, prevUrl)
                  : prevUrl;
                if (!liveUrl) continue;
                const item = {
                  id,
                  title: meta.title || ent.name,
                  kind: 'scene',
                  applyKind: hasScenePkg && this.bridge ? 'scene' : 'image',
                  thumbUrl: prevUrl,
                  url: liveUrl
                };
                this.items.set(id, item);
                list.push(item);
                continue;
              }

              if (!fileFull || !fs.existsSync(fileFull)) {
                if (hasPrev) {
                  const item = {
                    id,
                    title: meta.title || ent.name,
                    kind: 'image',
                    applyKind: 'image',
                    thumbUrl: prevUrl,
                    url: prevUrl
                  };
                  this.items.set(id, item);
                  list.push(item);
                }
                continue;
              }

              let kind = 'image';
              if (type === 'video' || /\.(mp4|webm|mkv|mov)$/i.test(fileRel)) kind = 'video';
              else if (type === 'web' || /\.html?$/i.test(fileRel)) kind = 'web';

              const mediaUrl = this._httpFileUrl(id, fileRel) || pathToFileURL(fileFull).href;
              const thumbUrl = prevUrl || (kind === 'image' ? mediaUrl : '');
              const item = {
                id,
                title: meta.title || ent.name,
                kind,
                applyKind: kind,
                thumbUrl,
                url: mediaUrl
              };
              this.items.set(id, item);
              list.push(item);
            } catch (_) {}
          } else {
            const idxHtml = path.join(full, 'index.html');
            if (fs.existsSync(idxHtml)) {
              const id = 'web_' + ent.name;
              if (this.bridge) this.bridge.registerDir(id, full);
              const url = this._httpFileUrl(id, 'index.html') || pathToFileURL(idxHtml).href;
              const item = { id, title: ent.name, kind: 'web', applyKind: 'web', thumbUrl: '', url };
              this.items.set(id, item);
              list.push(item);
            } else {
              try {
                for (const sub of fs.readdirSync(full, { withFileTypes: true })) {
                  if (!sub.isFile()) continue;
                  if (!/\.(jpg|jpeg|png|webp|gif|mp4|webm|mkv|mov)$/i.test(sub.name)) continue;
                  const subFull = path.join(full, sub.name);
                  const kind = /\.(mp4|webm|mkv|mov)$/i.test(sub.name) ? 'video' : 'image';
                  const id = 'sub_' + ent.name + '_' + sub.name;
                  const url = pathToFileURL(subFull).href;
                  const item = { id, title: sub.name, kind, applyKind: kind, thumbUrl: kind === 'image' ? url : '', url };
                  this.items.set(id, item);
                  list.push(item);
                }
              } catch (_) {}
            }
          }
        } else if (ent.isFile() && /\.(jpg|jpeg|png|webp|gif|mp4|webm|mkv|mov)$/i.test(ent.name)) {
          const kind = /\.(mp4|webm|mkv|mov)$/i.test(ent.name) ? 'video' : 'image';
          const id = 'file_' + ent.name;
          const url = pathToFileURL(full).href;
          const item = { id, title: ent.name, kind, applyKind: kind, thumbUrl: kind === 'image' ? url : '', url };
          this.items.set(id, item);
          list.push(item);
        }
      }
      return { ok: true, hasLibrary: true, libraryPath: root, items: list };
    } catch (e) {
      return { ok: false, hasLibrary: false, libraryPath: root, error: '扫描壁纸库失败: ' + e.message, items: [] };
    }
  }

  applyLibraryWallpaper(id) {
    if (!this.items.size) this.scanLibrary();
    const item = this.items.get(id);
    if (!item) return { error: '未找到该壁纸，请先刷新壁纸库' };
    return {
      ok: true,
      id: item.id,
      kind: item.applyKind || item.kind,
      url: item.url,
      title: item.title,
      note: item.applyKind === 'scene' ? ('✨ 已通过 WebWallGL 实时渲染场景壁纸：' + item.title) : undefined
    };
  }
}

module.exports = WallpaperStore;
