const { contextBridge, ipcRenderer, webUtils } = require('electron');
const call = (name) => (...args) => ipcRenderer.invoke(name, ...args);
const names = ['app:info', 'app:close-ok', 'app:set-title', 'settings:get', 'settings:set', 'store:get', 'store:set',
  'lib:list', 'lib:allFolders', 'fs:read', 'fs:write', 'fs:exists', 'fs:stat', 'fs:unique', 'fs:mkdir', 'fs:rename', 'fs:move',
  'fs:copyInto', 'fs:trash', 'fs:tmp', 'path:info', 'dialog:folder', 'dialog:open', 'dialog:save', 'dialog:message',
  'clip:read', 'clip:writeText', 'clip:writeImage', 'clip:writeItems', 'clip:readItems', 'shell:show', 'shell:open', 'shell:external',
  'thumb:get', 'thumb:put', 'ai:load', 'ai:save', 'ai:has', 'ai:putImage', 'ai:imageUrl', 'ai:chat', 'ai:render',
  'nutrient:ocr', 'nutrient:convert', 'tts:speak', 'voice:list', 'voice:install', 'voice:remove'];
const api = {};
for (const n of names) api[n.replace(/[:\-](\w)/g, (_m, c) => c.toUpperCase())] = call(n);
api.on = (channel, fn) => { const f = (_e, ...a) => fn(...a); ipcRenderer.on(channel, f); return () => ipcRenderer.removeListener(channel, f); };
api.pathForFile = (file) => { try { return webUtils.getPathForFile(file); } catch { return file.path || ''; } };
contextBridge.exposeInMainWorld('folio', api);
