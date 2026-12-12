const fs = require('fs');
const path = require('path');

class ConfigStore {
  constructor(userDataDir) {
    this.userDataDir = userDataDir;
    this.configPath = path.join(userDataDir, 'config.json');
    this.data = this._load();
  }

  _defaultData() {
    return {
      encoding: 'UTF-8',
      saveDir: '',
      wallpaperLibDir: '',
      bookmarks: [],
      savedCreds: {},
      ai: {
        enabled: false,
        provider: 'deepseek',
        baseUrl: 'https://api.deepseek.com/v1',
        model: 'deepseek-chat',
        apiKey: '',
        visionProvider: 'zhipu',
        visionBaseUrl: 'https://open.bigmodel.cn/api/paas/v4',
        visionModel: 'glm-4v-flash',
        visionApiKey: '',
        customPersona: '',
        customPrompt: ''
      }
    };
  }

  _load() {
    try {
      if (fs.existsSync(this.configPath)) {
        const parsed = JSON.parse(fs.readFileSync(this.configPath, 'utf8'));
        const def = this._defaultData();
        return {
          ...def,
          ...parsed,
          bookmarks: Array.isArray(parsed.bookmarks) ? parsed.bookmarks : [],
          savedCreds: (parsed.savedCreds && typeof parsed.savedCreds === 'object') ? parsed.savedCreds : {},
          ai: { ...def.ai, ...(parsed.ai || {}) }
        };
      }
    } catch (_) {}
    return this._defaultData();
  }

  save() {
    try {
      fs.mkdirSync(this.userDataDir, { recursive: true });
      fs.writeFileSync(this.configPath, JSON.stringify(this.data, null, 2), 'utf8');
    } catch (_) {}
  }

  get(key) {
    return this.data[key];
  }

  set(key, value) {
    this.data[key] = value;
    this.save();
  }

  getAiConfig() {
    return { ...this.data.ai };
  }

  saveAiConfig(partial) {
    this.data.ai = { ...this.data.ai, ...(partial || {}) };
    this.save();
    return this.getAiConfig();
  }

  getBookmarks() {
    return Array.isArray(this.data.bookmarks) ? this.data.bookmarks : [];
  }

  saveBookmarks(list) {
    this.data.bookmarks = Array.isArray(list) ? list : [];
    this.save();
    return this.getBookmarks();
  }

  getCred(origin) {
    if (!origin || !this.data.savedCreds) return null;
    return this.data.savedCreds[origin] || null;
  }

  saveCred(origin, entry) {
    if (!origin) return;
    if (!this.data.savedCreds || typeof this.data.savedCreds !== 'object') this.data.savedCreds = {};
    this.data.savedCreds[origin] = entry;
    this.save();
  }

  deleteCred(origin) {
    if (!origin || !this.data.savedCreds) return;
    delete this.data.savedCreds[origin];
    this.save();
  }
}

module.exports = ConfigStore;
