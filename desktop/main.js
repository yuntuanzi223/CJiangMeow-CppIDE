const { app, BrowserWindow, ipcMain, dialog, Menu, webContents, safeStorage } = require('electron');
const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');
const iconv = require('iconv-lite');

const ConfigStore = require('./src/configStore');
const FileStore = require('./src/fileStore');
const CompilerEngine = require('./src/compilerEngine');
const DynamicTracer = require('./src/dynamicTracer');
const AiClient = require('./src/aiClient');
const WallpaperStore = require('./src/wallpaperStore');
const WallpaperBridge = require('./src/wallpaperBridge');
const CompanionServer = require('./src/companionServer');

let mainWin = null;
let configStore = null;
let fileStore = null;
let compiler = null;
let tracer = null;
let aiClient = null;
let wallpaperStore = null;
let wallpaperBridge = null;
let companionServer = null;

function sendToJs(fnName, payload) {
  if (mainWin && !mainWin.isDestroyed()) {
    mainWin.webContents.send('native:callback', fnName, payload);
  }
}

function createWindow() {
  const iconPath = path.join(__dirname, 'renderer', 'icon.png');
  mainWin = new BrowserWindow({
    width: 1360,
    height: 860,
    minWidth: 960,
    minHeight: 620,
    title: 'C酱酱 喵次元',
    backgroundColor: '#0e131a',
    icon: fs.existsSync(iconPath) ? iconPath : undefined,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      webviewTag: true,
      webSecurity: false // 允许加载本地 file:// 壁纸、视频和网页壁纸
    }
  });

  Menu.setApplicationMenu(null);
  mainWin.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  mainWin.webContents.on('did-finish-load', () => {
    try { mainWin.webContents.setVisualZoomLevelLimits(1, 1); } catch (_) {}
  });

  mainWin.on('closed', () => {
    try { if (tracer) tracer.stopLiveTrace(null); } catch (_) {}
    mainWin = null;
  });
}

async function initServices() {
  const userDataDir = app.getPath('userData');
  const defaultWorkspace = path.join(app.getPath('documents'), 'CJiangCppWorkspace');
  configStore = new ConfigStore(userDataDir);
  fileStore = new FileStore(defaultWorkspace, configStore);
  compiler = new CompilerEngine(__dirname, fileStore, sendToJs);
  tracer = new DynamicTracer(fileStore, compiler);
  aiClient = new AiClient(configStore);
  wallpaperBridge = new WallpaperBridge(__dirname);
  await wallpaperBridge.start();
  wallpaperStore = new WallpaperStore(configStore, wallpaperBridge);
  companionServer = new CompanionServer(configStore, sendToJs);
  try { await companionServer.start(); } catch (_) {}
}

ipcMain.on('native:sync', (event, method, args = []) => {
  try {
    let result = { ok: true };
    switch (method) {
      case 'listFiles': result = fileStore.listFiles(); break;
      case 'readFile': result = fileStore.readFile(args[0]); break;
      case 'saveFile': result = fileStore.saveFile(args[0], args[1]); break;
      case 'deleteFile': result = fileStore.deleteFile(args[0]); break;
      case 'renameFile': result = fileStore.renameFile(args[0], args[1]); break;
      case 'createFolder': result = fileStore.createFolder(args[0]); break;
      case 'getSettings': result = fileStore.getSettings(); break;
      case 'setEncoding': result = fileStore.setEncoding(args[0]); break;
      case 'resetSaveLocation': result = fileStore.resetSaveLocation(); break;
      case 'start': result = compiler.start(args[0], args[1]); break;
      case 'startWithOptions': result = compiler.startWithOptions(args[0], args[1], args[2]); break;
      case 'status': result = compiler.status(args[0], args[1]); break;
      case 'write': result = compiler.write(args[0], args[1]); break;
      case 'eof': result = compiler.eof(args[0]); break;
      case 'stop': result = compiler.stop(args[0]); break;
      case 'selfTest': result = compiler.selfTest(); break;
      case 'installStatus': result = compiler.installStatus(); break;
      case 'getAiConfig': result = aiClient.getConfig(); break;
      case 'saveAiConfig': result = aiClient.saveConfig(args[0]); break;
      case 'sendTraceInput': result = { ok: tracer.sendTraceInput(args[0], args[1]) }; break;
      case 'getBookmarks': result = { ok: true, bookmarks: configStore.getBookmarks() }; break;
      case 'saveBookmarks': {
        const list = typeof args[0] === 'string' ? JSON.parse(args[0] || '[]') : (args[0] || []);
        result = { ok: true, bookmarks: configStore.saveBookmarks(list) };
        break;
      }
      case 'getSavedCred': {
        const origin = String(args[0] || '').trim();
        const rec = configStore.getCred(origin);
        if (!rec) {
          result = { ok: true, hasCred: false };
        } else {
          let pass = '';
          try {
            if (rec.enc && safeStorage.isEncryptionAvailable()) {
              pass = safeStorage.decryptString(Buffer.from(rec.enc, 'base64'));
            } else if (rec.plain) {
              pass = Buffer.from(rec.plain, 'base64').toString('utf8');
            }
          } catch (_) {}
          result = { ok: true, hasCred: !!pass, user: rec.user || '', pass, siteName: rec.siteName || '' };
        }
        break;
      }
      case 'saveSavedCred': {
        const [origin, user, pass, siteName] = args;
        const o = String(origin || '').trim();
        if (!o || !pass) {
          result = { ok: false, error: '无效凭据' };
        } else {
          const entry = { user: String(user || ''), siteName: String(siteName || ''), updatedAt: Date.now() };
          if (safeStorage.isEncryptionAvailable()) {
            entry.enc = safeStorage.encryptString(String(pass)).toString('base64');
          } else {
            entry.plain = Buffer.from(String(pass), 'utf8').toString('base64');
          }
          configStore.saveCred(o, entry);
          result = { ok: true };
        }
        break;
      }
      case 'deleteSavedCred': {
        configStore.deleteCred(String(args[0] || '').trim());
        result = { ok: true };
        break;
      }
      case 'getCompanionStatus': {
        result = companionServer ? companionServer.getStatus() : { ok: false, running: false, port: 19777, clients: [] };
        break;
      }
      case 'pushCompanionState': {
        if (companionServer) {
          try {
            const st = typeof args[0] === 'string' ? JSON.parse(args[0] || '{}') : (args[0] || {});
            companionServer.updateState(st);
          } catch (_) {}
        }
        result = { ok: true };
        break;
      }
      default: result = { error: '未知同步方法: ' + method };
    }
    event.returnValue = JSON.stringify(result);
  } catch (e) {
    event.returnValue = JSON.stringify({ error: e.message || String(e) });
  }
});

ipcMain.on('native:async', async (_event, method, args = []) => {
  try {
    switch (method) {
      case 'pickSaveDirectory': {
        const res = await dialog.showOpenDialog(mainWin, {
          title: '选择代码保存目录',
          properties: ['openDirectory', 'createDirectory']
        });
        if (!res.canceled && res.filePaths[0]) {
          sendToJs('__onSaveDirPicked', fileStore.setSaveDirectory(res.filePaths[0]));
        }
        break;
      }
      case 'saveAs': {
        const [suggestedName, content] = args;
        const res = await dialog.showSaveDialog(mainWin, {
          title: '另存为',
          defaultPath: path.join(fileStore.getWorkspaceDir(), suggestedName || 'main.cpp'),
          filters: [
            { name: 'C/C++ 源文件', extensions: ['cpp', 'c', 'cc', 'h', 'hpp'] },
            { name: '所有文件', extensions: ['*'] }
          ]
        });
        if (!res.canceled && res.filePath) {
          const enc = fileStore.getEncoding();
          const buf = enc === 'GBK' ? iconv.encode(content || '', 'gbk') : Buffer.from(content || '', 'utf8');
          fs.writeFileSync(res.filePath, buf);
          sendToJs('__onSaveAsDone', { ok: true, path: res.filePath, name: path.basename(res.filePath) });
        }
        break;
      }
      case 'exportAsC': {
        const [currentName, content] = args;
        const base = path.basename(currentName || 'main.cpp');
        const cName = base.replace(/\.[^.]+$/, '') + '.c';
        const res = await dialog.showSaveDialog(mainWin, {
          title: '导出为 C 语言文件',
          defaultPath: path.join(fileStore.getWorkspaceDir(), cName),
          filters: [{ name: 'C 源文件 (*.c)', extensions: ['c'] }]
        });
        if (!res.canceled && res.filePath) {
          const enc = fileStore.getEncoding();
          const buf = enc === 'GBK' ? iconv.encode(content || '', 'gbk') : Buffer.from(content || '', 'utf8');
          fs.writeFileSync(res.filePath, buf);
          sendToJs('__onSaveAsDone', { ok: true, path: res.filePath, name: path.basename(res.filePath), isExportC: true });
        }
        break;
      }
      case 'pickCppFile': {
        const res = await dialog.showOpenDialog(mainWin, {
          title: '打开 C / C++ 文件',
          properties: ['openFile'],
          filters: [
            { name: 'C/C++ 文件', extensions: ['cpp', 'c', 'cc', 'cxx', 'h', 'hpp', 'txt'] },
            { name: '所有文件', extensions: ['*'] }
          ]
        });
        if (!res.canceled && res.filePaths[0]) {
          const fp = res.filePaths[0];
          const buf = fs.readFileSync(fp);
          const enc = fileStore.getEncoding();
          let content = enc === 'GBK' ? iconv.decode(buf, 'gbk') : buf.toString('utf8');
          if (content.charCodeAt(0) === 0xFEFF) content = content.slice(1);
          const name = path.basename(fp);
          fileStore.saveFile(name, content);
          sendToJs('__onCppImported', { ok: true, name, content, encoding: enc, sourcePath: fp });
        }
        break;
      }
      case 'pickAiImage': {
        const res = await dialog.showOpenDialog(mainWin, {
          title: '选择题目图片',
          properties: ['openFile'],
          filters: [{ name: '图片文件', extensions: ['png', 'jpg', 'jpeg', 'webp', 'bmp'] }]
        });
        if (!res.canceled && res.filePaths[0]) {
          const fp = res.filePaths[0];
          const ext = path.extname(fp).slice(1).toLowerCase() || 'png';
          const mime = ext === 'jpg' ? 'image/jpeg' : `image/${ext}`;
          const b64 = fs.readFileSync(fp).toString('base64');
          sendToJs('__onAiImagePicked', { ok: true, name: path.basename(fp), dataUrl: `data:${mime};base64,${b64}` });
        }
        break;
      }
      case 'pickBackground': {
        const kind = args[0] === 'video' ? 'video' : 'image';
        const res = await dialog.showOpenDialog(mainWin, {
          title: kind === 'video' ? '选择视频背景' : '选择图片背景',
          properties: ['openFile'],
          filters: kind === 'video'
            ? [{ name: '视频文件', extensions: ['mp4', 'webm', 'mkv', 'mov'] }]
            : [{ name: '图片文件', extensions: ['jpg', 'jpeg', 'png', 'webp', 'gif'] }]
        });
        if (!res.canceled && res.filePaths[0]) {
          const fp = res.filePaths[0];
          const bn = path.basename(fp);
          sendToJs('__onBackground', { ok: true, kind, url: pathToFileURL(fp).href, name: bn, title: bn });
        }
        break;
      }
      case 'pickWallpaperLibrary': {
        const res = await dialog.showOpenDialog(mainWin, {
          title: '选择 Wallpaper Engine 壁纸库目录（例如 steamapps\\workshop\\content\\431960）',
          properties: ['openDirectory']
        });
        if (!res.canceled && res.filePaths[0]) {
          wallpaperStore.setLibraryDir(res.filePaths[0]);
          sendToJs('__onWallpaperLibraryReady', wallpaperStore.scanLibrary());
        }
        break;
      }
      case 'scanWallpaperLibrary': {
        sendToJs('__onWallpaperLibraryReady', wallpaperStore.scanLibrary());
        break;
      }
      case 'applyWallpaperItem': {
        sendToJs('__onBackground', wallpaperStore.applyLibraryWallpaper(args[0]));
        break;
      }
      case 'pickWebWallpaperDir': {
        const res = await dialog.showOpenDialog(mainWin, {
          title: '选择网页壁纸目录（含 index.html）',
          properties: ['openDirectory']
        });
        if (!res.canceled && res.filePaths[0]) {
          const idx = path.join(res.filePaths[0], 'index.html');
          if (fs.existsSync(idx)) {
            const bn = path.basename(res.filePaths[0]);
            sendToJs('__onBackground', { ok: true, kind: 'web', url: pathToFileURL(idx).href, name: bn, title: bn });
          } else {
            sendToJs('__onBackground', { error: '所选目录未找到 index.html' });
          }
        }
        break;
      }
      case 'testAiConnection': {
        const res = await aiClient.testConnection(args[0], false);
        sendToJs('__onAiTestResult', res);
        break;
      }
      case 'testVisionConnection': {
        const res = await aiClient.testConnection(args[0], true);
        sendToJs('__onVisionTestResult', res);
        break;
      }
      case 'aiComplete': {
        const res = await aiClient.complete(args[0], args[1], args[2], args[3]);
        sendToJs('__onAiComplete', res);
        break;
      }
      case 'aiCancel': {
        aiClient.cancel();
        break;
      }
      case 'aiExplainError': {
        const res = await aiClient.explainError(args[0], args[1], args[2]);
        sendToJs('__onAiExplain', res);
        break;
      }
      case 'aiChat': {
        const res = await aiClient.chat(args[0], args[1], args[2], args[3], args[4], args[5], args[6], args[7], args[8]);
        sendToJs('__onAiChatResult', res);
        break;
      }
      case 'aiGenerateTests': {
        const res = await aiClient.generateTests(args[0], args[1], args[2], args[3], args[4]);
        sendToJs('__onAiTestsGenerated', res);
        break;
      }
      case 'runBatchTests': {
        const res = await compiler.runBatchTests(args[0], args[1], args[2], args[3], args[4], args[5]);
        sendToJs('__onBatchTestsDone', res);
        break;
      }
      case 'checkCCompat': {
        const res = await compiler.checkCCompat(args[0], args[1], args[2]);
        sendToJs('__onCCompat', res);
        break;
      }
      case 'startDynamicTrace': {
        tracer.startTraceLive(args[0], args[1], args[2], args[3], (chunk) => sendToJs('__onTraceChunk', chunk));
        break;
      }
      case 'stopDynamicTrace': {
        tracer.stopLiveTrace(args[0]);
        break;
      }
      case 'expandTrace': {
        const res = await tracer.expandTrace(args[0], args[1], args[2], args[3]);
        sendToJs('__onTraceExpanded', res);
        break;
      }
      case 'captureWebview': {
        const [reqId, wcId] = args;
        try {
          const wc = webContents.fromId(Number(wcId));
          if (!wc || wc.isDestroyed()) {
            sendToJs('__onWebviewCaptured', { reqId, ok: false, error: '浏览器页面未就绪' });
          } else {
            const img = await wc.capturePage();
            sendToJs('__onWebviewCaptured', { reqId, ok: true, dataUrl: img.toDataURL() });
          }
        } catch (e) {
          sendToJs('__onWebviewCaptured', { reqId, ok: false, error: e.message });
        }
        break;
      }
      case 'startCompanionServer': {
        if (companionServer) {
          const st = await companionServer.start(args[0]);
          sendToJs('__onCompanionStatus', st);
        }
        break;
      }
      case 'stopCompanionServer': {
        if (companionServer) {
          await companionServer.stop();
          sendToJs('__onCompanionStatus', companionServer.getStatus());
        }
        break;
      }
      case 'detectTailscale': {
        if (companionServer) {
          const ts = await companionServer.detectTailscale();
          sendToJs('__onTailscaleStatus', ts);
        }
        break;
      }
      case 'pingTailscalePeer': {
        const [reqId, target] = args;
        if (companionServer) {
          const res = await companionServer.pingPeer(target);
          sendToJs('__onTailscalePing', { reqId, ...res });
        }
        break;
      }
      case 'exitApp': {
        app.quit();
        break;
      }
    }
  } catch (e) {
    console.error('[native:async]', method, e);
  }
});

app.on('web-contents-created', (_event, contents) => {
  if (contents.getType() === 'webview') {
    contents.setWindowOpenHandler(({ url }) => {
      if (url && /^https?:\/\//i.test(url)) {
        contents.loadURL(url).catch(() => {});
      }
      return { action: 'deny' };
    });
  }
});

app.whenReady().then(async () => {
  await initServices();
  createWindow();
  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on('window-all-closed', () => {
  try { if (tracer) tracer.stopLiveTrace(null); } catch (_) {}
  try { if (wallpaperBridge) wallpaperBridge.stop(); } catch (_) {}
  try { if (companionServer) companionServer.stop(); } catch (_) {}
  app.quit();
});
