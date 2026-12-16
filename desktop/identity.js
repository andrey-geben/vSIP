import { computeDeviceId } from "./protocol.js";

const DB_NAME = "vsip-desktop";
const STORE_NAME = "identity";
const RECORD_KEY = "device";
const NAME_KEY = "vsip.desktop.displayName";
const DEFAULT_NAME = "Windows vSIP";

function openDatabase() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 1);
    request.onupgradeneeded = () => {
      if (!request.result.objectStoreNames.contains(STORE_NAME)) {
        request.result.createObjectStore(STORE_NAME);
      }
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function loadKeyPair() {
  const db = await openDatabase();
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readonly");
      const request = tx.objectStore(STORE_NAME).get(RECORD_KEY);
      request.onsuccess = () => resolve(request.result ?? null);
      request.onerror = () => reject(request.error);
    });
  } finally {
    db.close();
  }
}

async function saveKeyPair(keyPair) {
  const db = await openDatabase();
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_NAME, "readwrite");
      tx.objectStore(STORE_NAME).put(keyPair, RECORD_KEY);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error ?? new Error("IndexedDB transaction aborted"));
    });
  } finally {
    db.close();
  }
}

export function storedDisplayName() {
  try {
    return localStorage.getItem(NAME_KEY) || DEFAULT_NAME;
  } catch {
    return DEFAULT_NAME;
  }
}

export function saveDisplayName(name) {
  try {
    localStorage.setItem(NAME_KEY, name);
  } catch {
    // Private windows can have storage disabled; the name still works for this session.
  }
}

async function describeKeyPair(keyPair) {
  const publicKeyBytes = new Uint8Array(
    await crypto.subtle.exportKey("spki", keyPair.publicKey),
  );
  return {
    privateKey: keyPair.privateKey,
    publicKey: keyPair.publicKey,
    publicKeyBytes,
    deviceId: await computeDeviceId(publicKeyBytes),
    displayName: storedDisplayName(),
  };
}

/**
 * Browser identity: ECDSA P-256, same SPKI and signatures as the Android app.
 * For the desktop preview the private key is stored in this origin's IndexedDB,
 * not in AndroidKeyStore. It is generated once and reused for subsequent runs.
 */
export async function getOrCreateIdentity() {
  let persisted = true;
  let keyPair = null;
  try {
    keyPair = await loadKeyPair();
  } catch (error) {
    console.warn("Не удалось прочитать ключ из IndexedDB", error);
    persisted = false;
  }

  if (!keyPair) {
    keyPair = await crypto.subtle.generateKey(
      { name: "ECDSA", namedCurve: "P-256" },
      true,
      ["sign", "verify"],
    );
    if (persisted) {
      try {
        await saveKeyPair(keyPair);
      } catch (error) {
        // A browser may refuse to structured-clone a CryptoKey. Keep an
        // ephemeral key for this page instead of exposing it in localStorage.
        console.warn("Не удалось сохранить ключ в IndexedDB", error);
        persisted = false;
      }
    }
  }

  const identity = await describeKeyPair(keyPair);
  identity.persisted = persisted;
  return identity;
}

export function updateDisplayName(identity, rawName) {
  const name = rawName.trim().slice(0, 64) || DEFAULT_NAME;
  identity.displayName = name;
  saveDisplayName(name);
  return identity;
}
