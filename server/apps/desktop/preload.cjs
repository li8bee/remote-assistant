const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('screenDesktop', {
  setSharing(sharing) { ipcRenderer.send('sharing-state', Boolean(sharing)); },
  onStop(callback) {
    const handler = () => callback();
    ipcRenderer.on('stop-sharing', handler);
    return () => ipcRenderer.removeListener('stop-sharing', handler);
  },
});
