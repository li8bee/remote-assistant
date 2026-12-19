const { app, BrowserWindow, desktopCapturer, dialog, ipcMain, Menu, nativeImage, session, Tray } = require('electron');
const path = require('node:path');

const target = new URL(process.argv[2] || process.env.SCREEN_SERVICE_URL || 'http://localhost:5173');
if (target.protocol !== 'https:' && !(target.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(target.hostname))) {
  throw new Error('Use an HTTPS service URL (HTTP is allowed only on localhost).');
}
target.pathname = '/desktop'; target.search = ''; target.hash = '';
let window;
let tray;
let quitting = false;
let sharing = false;

if (!app.requestSingleInstanceLock()) app.quit();
else {
  app.on('second-instance', () => { window?.show(); window?.focus(); });
  app.whenReady().then(() => {
    window = new BrowserWindow({ width: 1100, height: 800, minWidth: 700, minHeight: 650,
      title: 'Screen — демонстрация экрана', backgroundColor: '#0b1220',
      webPreferences: { preload: path.join(__dirname, 'preload.cjs'), nodeIntegration: false,
        contextIsolation: true, sandbox: true, backgroundThrottling: false },
    });
    window.setMenuBarVisibility(false);
    window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    window.webContents.on('will-navigate', (event, url) => {
      if (new URL(url).origin !== target.origin) event.preventDefault();
    });
    session.defaultSession.setPermissionRequestHandler((contents, permission, callback, details) => {
      let sameOrigin = false;
      try { sameOrigin = new URL(details.requestingUrl).origin === target.origin; } catch {}
      callback(contents === window.webContents && sameOrigin && permission === 'display-capture');
    });
    session.defaultSession.setPermissionCheckHandler((contents, permission, origin, details) => {
      let sameOrigin = false;
      try { sameOrigin = new URL(origin).origin === target.origin; } catch {}
      return contents === window.webContents && details.isMainFrame && sameOrigin && permission === 'display-capture';
    });
    session.defaultSession.setDisplayMediaRequestHandler(async (request, callback) => {
      let sameOrigin = false;
      try { sameOrigin = new URL(request.securityOrigin).origin === target.origin; } catch {}
      if (!request.userGesture || request.frame !== window.webContents.mainFrame || !sameOrigin) {
        callback({}); return;
      }
      try {
        const sources = await desktopCapturer.getSources({ types: ['screen'], thumbnailSize: { width: 0, height: 0 } });
        if (!sources.length) { callback({}); return; }
        const result = await dialog.showMessageBox(window, {
          type: 'question', title: 'Демонстрация экрана',
          message: 'Выберите экран для передачи администратору',
          detail: 'Будет виден весь выбранный экран, включая другие программы. Запись видео не ведётся.',
          buttons: [...sources.map((source) => source.name), 'Отмена'],
          defaultId: sources.length, cancelId: sources.length, noLink: true,
        });
        const selected = sources[result.response];
        callback(selected ? { video: selected } : {});
      } catch { callback({}); }
    });
    const icon = nativeImage.createFromBuffer(Buffer.from('iVBORw0KGgoAAAANSUhEUgAAABQAAAAUCAYAAACNiR0NAAAAL0lEQVR4nGNgGLmgae3//5RgrAZS4phRA0cNHLQGUjWnEHIBJT4YIgZSNcwGFQAA8/rLQd3QH+EAAAAASUVORK5CYII=', 'base64'));
    tray = new Tray(icon);
    const updateMenu = () => {
      tray.setToolTip(sharing ? 'Screen: экран транслируется' : 'Screen: демонстрация остановлена');
      tray.setContextMenu(Menu.buildFromTemplate([
        { label: sharing ? '● Экран транслируется' : 'Демонстрация остановлена', enabled: false },
        { label: 'Открыть', click: () => { window.show(); window.focus(); } },
        { label: 'Остановить демонстрацию', enabled: sharing,
          click: () => window.webContents.send('stop-sharing') },
        { type: 'separator' }, { label: 'Выйти', click: () => { quitting = true; app.quit(); } },
      ]));
    };
    ipcMain.on('sharing-state', (event, value) => {
      if (event.senderFrame === window.webContents.mainFrame) { sharing = Boolean(value); updateMenu(); }
    });
    updateMenu();
    tray.on('double-click', () => { window.show(); window.focus(); });
    window.on('close', (event) => {
      if (!quitting) {
        event.preventDefault();
        if (sharing) window.hide();
        else { quitting = true; app.quit(); }
      }
    });
    void window.loadURL(target.toString());
  });
  app.on('before-quit', () => { quitting = true; });
  app.on('activate', () => window?.show());
}
