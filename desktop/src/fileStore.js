const fs = require('fs');
const path = require('path');
const iconv = require('iconv-lite');

const STARTER_CPP = `#include <iostream>
using namespace std;

int main() {
    int a, b;
    cout << "请输入两个整数: ";
    cin >> a >> b;
    cout << "a + b = " << (a + b) << endl;
    return 0;
}
`;

class FileStore {
  constructor(defaultWorkspaceDir, configStore) {
    this.defaultWorkspaceDir = defaultWorkspaceDir;
    this.config = configStore;
    this.ensureWorkspace();
  }

  getWorkspaceDir() {
    const custom = (this.config.get('saveDir') || '').trim();
    if (custom && fs.existsSync(custom)) return custom;
    return this.defaultWorkspaceDir;
  }

  ensureWorkspace() {
    const dir = this.getWorkspaceDir();
    fs.mkdirSync(dir, { recursive: true });
    if (dir === this.defaultWorkspaceDir) {
      const entries = fs.readdirSync(dir);
      if (entries.length === 0) {
        fs.writeFileSync(path.join(dir, 'hello.cpp'), STARTER_CPP, 'utf8');
      }
    }
  }

  getEncoding() {
    const enc = (this.config.get('encoding') || 'UTF-8').toUpperCase();
    return enc === 'GBK' ? 'GBK' : 'UTF-8';
  }

  setEncoding(enc) {
    const norm = String(enc || '').toUpperCase() === 'GBK' ? 'GBK' : 'UTF-8';
    this.config.set('encoding', norm);
    return { ok: true, encoding: norm };
  }

  setSaveDirectory(dirPath) {
    if (!dirPath || !fs.existsSync(dirPath)) return { error: '目录不存在' };
    this.config.set('saveDir', dirPath);
    return { ok: true, saveLocation: dirPath, isCustom: true };
  }

  resetSaveLocation() {
    this.config.set('saveDir', '');
    this.ensureWorkspace();
    return { ok: true, saveLocation: this.defaultWorkspaceDir, isCustom: false };
  }

  getSettings() {
    const dir = this.getWorkspaceDir();
    const isCustom = !!(this.config.get('saveDir') && dir !== this.defaultWorkspaceDir);
    return {
      encoding: this.getEncoding(),
      saveLocation: dir,
      isCustomSave: isCustom
    };
  }

  sanitizeRelPath(rel) {
    if (!rel) return 'main.cpp';
    const cleaned = String(rel).replace(/\\/g, '/').replace(/^\/+/, '');
    const parts = cleaned.split('/').filter(p => p && p !== '.' && p !== '..');
    return parts.length ? parts.join('/') : 'main.cpp';
  }

  sanitizeFileName(name) {
    const rel = this.sanitizeRelPath(name);
    const idx = rel.lastIndexOf('/');
    return idx >= 0 ? rel.slice(idx + 1) : rel;
  }

  resolvePath(rel) {
    const base = path.resolve(this.getWorkspaceDir());
    const safe = this.sanitizeRelPath(rel);
    const full = path.resolve(base, safe);
    if (!full.startsWith(base)) throw new Error('非法路径');
    return full;
  }

  listFiles() {
    try {
      this.ensureWorkspace();
      const root = this.getWorkspaceDir();
      const files = [];
      const folders = [];

      const walk = (dir, prefix) => {
        const items = fs.readdirSync(dir, { withFileTypes: true });
        for (const it of items) {
          if (it.name.startsWith('.')) continue;
          const rel = prefix ? `${prefix}/${it.name}` : it.name;
          const full = path.join(dir, it.name);
          if (it.isDirectory()) {
            const st = fs.statSync(full);
            folders.push(rel);
            files.push({ name: rel, isDir: true, size: 0, mtime: st.mtimeMs });
            walk(full, rel);
          } else if (!/\.(exe|o|obj|dll|pdb|ilk|pch|suo|user|lnk|tmp)$/i.test(it.name)) {
            const st = fs.statSync(full);
            files.push({ name: rel, isDir: false, size: st.size, mtime: st.mtimeMs });
          }
        }
      };
      walk(root, '');
      files.sort((a, b) => a.name.localeCompare(b.name));
      folders.sort((a, b) => a.localeCompare(b));
      return { files, folders, saveLocation: root };
    } catch (e) {
      return { error: '读取文件列表失败: ' + e.message };
    }
  }

  readFile(name) {
    try {
      const full = this.resolvePath(name);
      if (!fs.existsSync(full)) return { error: '文件不存在: ' + name };
      const buf = fs.readFileSync(full);
      const enc = this.getEncoding();
      let content;
      if (enc === 'GBK') {
        content = iconv.decode(buf, 'gbk');
      } else {
        content = buf.toString('utf8');
        if (content.charCodeAt(0) === 0xFEFF) content = content.slice(1);
      }
      content = content.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
      return { name: this.sanitizeRelPath(name), content, encoding: enc, path: full };
    } catch (e) {
      return { error: '读取失败: ' + e.message };
    }
  }

  saveFile(name, content) {
    try {
      const full = this.resolvePath(name);
      fs.mkdirSync(path.dirname(full), { recursive: true });
      const enc = this.getEncoding();
      const text = content == null ? '' : String(content);
      if (enc === 'GBK') {
        fs.writeFileSync(full, iconv.encode(text, 'gbk'));
      } else {
        fs.writeFileSync(full, text, 'utf8');
      }
      return { ok: true, name: this.sanitizeRelPath(name), path: full, savedPath: full, encoding: enc };
    } catch (e) {
      return { error: '保存失败: ' + e.message };
    }
  }

  deleteFile(name) {
    try {
      const full = this.resolvePath(name);
      if (fs.existsSync(full)) {
        fs.rmSync(full, { recursive: true, force: true });
      }
      return { ok: true };
    } catch (e) {
      return { error: '删除失败: ' + e.message };
    }
  }

  renameFile(oldName, newName) {
    try {
      const src = this.resolvePath(oldName);
      const dst = this.resolvePath(newName);
      if (!fs.existsSync(src)) return { error: '源文件不存在' };
      fs.mkdirSync(path.dirname(dst), { recursive: true });
      fs.renameSync(src, dst);
      const cleanNew = this.sanitizeRelPath(newName);
      return { ok: true, name: cleanNew, newName: cleanNew };
    } catch (e) {
      return { error: '重命名失败: ' + e.message };
    }
  }

  createFolder(folderPath) {
    try {
      const full = this.resolvePath(folderPath);
      fs.mkdirSync(full, { recursive: true });
      return { ok: true, folder: this.sanitizeRelPath(folderPath) };
    } catch (e) {
      return { error: '创建目录失败: ' + e.message };
    }
  }

  getSourceDir(fileName) {
    try {
      const rel = this.sanitizeRelPath(fileName);
      const dir = path.dirname(this.resolvePath(rel));
      fs.mkdirSync(dir, { recursive: true });
      return dir;
    } catch (_) {
      const ws = this.getWorkspaceDir();
      fs.mkdirSync(ws, { recursive: true });
      return ws;
    }
  }

  stageDirectoryForCompile(fileName, targetDir) {
    try {
      const rel = this.sanitizeRelPath(fileName);
      const srcDir = path.dirname(this.resolvePath(rel));
      if (!fs.existsSync(srcDir)) return;
      for (const it of fs.readdirSync(srcDir, { withFileTypes: true })) {
        if (it.isFile() && /\.(h|hpp|hh|c|cpp|cc|cxx)$/i.test(it.name)) {
          fs.copyFileSync(path.join(srcDir, it.name), path.join(targetDir, it.name));
        }
      }
    } catch (_) {}
  }
}

module.exports = FileStore;
