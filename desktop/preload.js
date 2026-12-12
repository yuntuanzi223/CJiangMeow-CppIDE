const { contextBridge, ipcRenderer } = require('electron');

const SYNC_METHODS = [
  'listFiles',
  'readFile',
  'saveFile',
  'deleteFile',
  'renameFile',
  'createFolder',
  'getSettings',
  'setEncoding',
  'resetSaveLocation',
  'start',
  'startWithOptions',
  'status',
  'write',
  'eof',
  'stop',
  'selfTest',
  'installStatus',
  'getAiConfig',
  'saveAiConfig',
  'sendTraceInput',
  'getBookmarks',
  'saveBookmarks',
  'getSavedCred',
  'saveSavedCred',
  'deleteSavedCred',
  'getCompanionStatus',
  'pushCompanionState'
];

const ASYNC_METHODS = [
  'pickSaveDirectory',
  'saveAs',
  'exportAsC',
  'testAiConnection',
  'testVisionConnection',
  'pickAiImage',
  'aiChat',
  'aiGenerateTests',
  'runBatchTests',
  'aiComplete',
  'aiCancel',
  'aiExplainError',
  'checkCCompat',
  'pickBackground',
  'pickCppFile',
  'pickWallpaperLibrary',
  'scanWallpaperLibrary',
  'applyWallpaperItem',
  'pickWebWallpaperDir',
  'startDynamicTrace',
  'stopDynamicTrace',
  'expandTrace',
  'captureWebview',
  'startCompanionServer',
  'stopCompanionServer',
  'detectTailscale',
  'pingTailscalePeer',
  'exitApp'
];

const bridge = {};
for (const name of SYNC_METHODS) {
  bridge[name] = (...args) => ipcRenderer.sendSync('native:sync', name, args);
}
for (const name of ASYNC_METHODS) {
  bridge[name] = (...args) => ipcRenderer.send('native:async', name, args);
}

const callbackListeners = [];
bridge.__onCallback = (fn) => {
  if (typeof fn === 'function') callbackListeners.push(fn);
};

contextBridge.exposeInMainWorld('nativeApp', bridge);

ipcRenderer.on('native:callback', (_event, fnName, payload) => {
  for (const fn of callbackListeners) {
    try { fn(fnName, payload); } catch (e) { console.error('[native:callback]', fnName, e); }
  }
});
