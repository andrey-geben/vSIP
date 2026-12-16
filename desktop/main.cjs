// Electron-оболочка Windows-клиента vSIP.
//
// Страница и ассеты отдаются через закрытую схему vsip://app/, без
// локального HTTP-сервера и Python. Origin стабилен между запусками,
// поэтому IndexedDB с ECDSA-ключом сохраняется в профиле приложения.

const {
  app,
  BrowserWindow,
  protocol,
  session,
  shell,
  Menu,
  dialog,
  ipcMain,
} = require("electron");
const fs = require("node:fs/promises");
const fsSync = require("node:fs");
const path = require("node:path");

const SCHEME = "vsip";
const ORIGIN = `${SCHEME}://app`;
const ROOT = __dirname;
const ALLOWED = new Set([
  "index.html",
  "app.js",
  "style.css",
  "identity.js",
  "protocol.js",
  "vendor/qrcode.mjs",
]);
const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
};

// Без этого Chromium прячет локальные IP за .local-именами, которые
// Android-клиент не может разрешить при прямом ICE-соединении.
app.commandLine.appendSwitch(
  "disable-features",
  "WebRtcHideLocalIpsWithMdns",
);
app.commandLine.appendSwitch("autoplay-policy", "no-user-gesture-required");

protocol.registerSchemesAsPrivileged([
  {
    scheme: SCHEME,
    privileges: {
      standard: true,
      secure: true,
      supportFetchAPI: true,
      corsEnabled: true,
      stream: true,
    },
  },
]);

let mainWindow = null;

function installProtocol() {
  protocol.handle(SCHEME, async (request) => {
    try {
      const url = new URL(request.url);
      if (url.hostname !== "app" || url.protocol !== `${SCHEME}:`) {
        return new Response("Not found", { status: 404 });
      }
      const raw = decodeURIComponent(url.pathname);
      const name = raw === "/" || raw === "" ? "index.html" : raw.replace(/^\/+/, "");
      if (!ALLOWED.has(name) || name.includes("\\") || name.includes("..")) {
        return new Response("Not found", { status: 404 });
      }
      const body = await fs.readFile(path.join(ROOT, name));
      const ext = path.extname(name);
      return new Response(body, {
        status: 200,
        headers: {
          "content-type": MIME[ext] ?? "application/octet-stream",
          "cache-control": "no-store",
          "access-control-allow-origin": ORIGIN,
          "cross-origin-resource-policy": "same-origin",
        },
      });
    } catch (error) {
      console.error("vSIP protocol error", error);
      return new Response("Internal error", { status: 500 });
    }
  });
}

function isAppOrigin(value) {
  return typeof value === "string" && value.startsWith(`${ORIGIN}/`);
}

function installPermissions() {
  const allowed = new Set([
    "media",
    "clipboard-sanitized-write",
    "speaker-selection",
  ]);
  const ses = session.defaultSession;
  ses.setPermissionCheckHandler((webContents, permission, requestingOrigin) => {
    return allowed.has(permission) && isAppOrigin(requestingOrigin);
  });
  ses.setPermissionRequestHandler((webContents, permission, callback) => {
    const origin = webContents?.getURL?.() ?? "";
    callback(allowed.has(permission) && isAppOrigin(origin));
  });
}

function resolveSipClient() {
  const candidates = [];
  if (app.isPackaged) {
    candidates.push(path.join(process.resourcesPath, "sip", "VSipClient.exe"));
  }
  candidates.push(path.join(ROOT, "..", "dist", "VSipClient.exe"));
  candidates.push(path.join(ROOT, "sip", "VSipClient.exe"));
  return candidates.find((candidate) => {
    try {
      return fsSync.statSync(candidate).isFile();
    } catch {
      return false;
    }
  });
}

function openSipClient() {
  const sipPath = resolveSipClient();
  if (!sipPath) {
    dialog.showErrorBox(
      "vSIP SIP",
      "В эту сборку не включён SIP-клиент VSipClient.exe. " +
        "Соберите legacy-клиент по docs/WINDOWS_CLIENT.md и повторите сборку.",
    );
    return;
  }
  void shell.openPath(sipPath).then((error) => {
    if (error) dialog.showErrorBox("vSIP SIP", error);
  });
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1100,
    height: 920,
    minWidth: 760,
    minHeight: 640,
    backgroundColor: "#10131a",
    title: "vSIP Desktop",
    icon: path.join(ROOT, "..", "app.ico"),
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(ROOT, "preload.cjs"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webSecurity: true,
    },
  });
  mainWindow.loadURL(`${ORIGIN}/index.html`);
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (url.startsWith("https://") || url.startsWith("http://")) {
      void shell.openExternal(url);
    }
    return { action: "deny" };
  });
  mainWindow.webContents.on("will-navigate", (event, url) => {
    if (!isAppOrigin(url)) event.preventDefault();
  });
  mainWindow.on("closed", () => {
    mainWindow = null;
  });
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on("second-instance", () => {
    if (!mainWindow) return;
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.show();
    mainWindow.focus();
  });
  app.whenReady().then(() => {
    installProtocol();
    installPermissions();
    ipcMain.on("open-sip", (event) => {
      if (!event.senderFrame?.url?.startsWith(`${ORIGIN}/`)) return;
      openSipClient();
    });
    Menu.setApplicationMenu(null);
    createWindow();
  }).catch((error) => {
    dialog.showErrorBox("vSIP Desktop", String(error));
    app.quit();
  });
  app.on("activate", () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
  app.on("window-all-closed", () => {
    if (process.platform !== "darwin") app.quit();
  });
}
