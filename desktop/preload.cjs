// Минимальный безопасный мост из изолированного renderer-процесса к Electron.
const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("vsipNative", {
  openSipClient: () => ipcRenderer.send("open-sip"),
  sipStart: () => ipcRenderer.invoke("sip-start"),
  sipCommand: (command) => ipcRenderer.invoke("sip-command", command),
  onSipEvent: (callback) => {
    ipcRenderer.on("sip-event", (_event, payload) => callback(payload));
  },
});
