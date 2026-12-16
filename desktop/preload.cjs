// Минимальный безопасный мост из изолированного renderer-процесса к Electron.
const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("vsipNative", {
  openSipClient: () => ipcRenderer.send("open-sip"),
});
