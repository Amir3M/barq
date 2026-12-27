'use strict';
/* Exposes window.BarqNative with the exact surface the shared web UI
   expects from the Android app, backed by Electron IPC. */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('BarqNative', {
  /* Primary + fallback API routes both go through the main process
     (no CORS; TLS handling mirrors Android). Result is delivered via
     window.__barqNativeCallback(id, ok, status, text), same as Android. */
  post(url, json, callbackId) {
    ipcRenderer.send('offsoo:post', { url, json, callbackId });
  },
  postNative(url, json, callbackId) {
    ipcRenderer.send('offsoo:post', { url, json, callbackId });
  },
  saveLocations(json) { ipcRenderer.send('offsoo:save', { key: 'locations', json }); },
  saveSettings(json) { ipcRenderer.send('offsoo:save', { key: 'settings', json }); },
  saveSchedule(json) { ipcRenderer.send('offsoo:save', { key: 'schedule', json }); },
  getNativeCache() { return ipcRenderer.sendSync('offsoo:get-native-cache') || ''; },
  notify(title, body) { ipcRenderer.send('offsoo:notify', { title, body }); },
  notificationGranted() { return ipcRenderer.sendSync('offsoo:notification-granted'); },
  requestNotificationPermission() { ipcRenderer.send('offsoo:request-notification'); },
  exactAlarmGranted() { return true; },
  requestExactAlarm() { /* desktop timers are exact while the app runs */ }
});

/* Main -> renderer API results. */
ipcRenderer.on('offsoo:result', (_event, { callbackId, ok, status, text }) => {
  if (typeof window.__barqNativeCallback === 'function') {
    window.__barqNativeCallback(callbackId, ok, status, text);
  }
});
