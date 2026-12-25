// Installs the published Flock-You on a ChaOS phone over WebUSB ADB: the browser version of
// `./chaos app push`, using the files `./chaos app publish` signed for each device. Android only
// accepts them on a phone whose image has the same platform key, and keeps the app's data.
import { Adb, AdbDaemonTransport, AdbDaemonWebUsbDeviceManager, AdbWebCredentialStore, ReadableStream }
  from "./vendor/adb.mjs";

export const PACKAGE = "com.flockyou";
const DEVICE_NAMES = { komodo: "Pixel 9 Pro XL", comet: "Pixel 9 Pro Fold", caiman: "Pixel 9 Pro", shiba: "Pixel 8" };
const STEPS = ["prepare", "connect", "install", "done"];
const CHUNK = 64 * 1024;
const SELF_UPDATE_SINCE = 15899;   // 0.1.58, the first version with the App updates screen

// ---------------------------------------------------------------- install (no DOM)
/** Checks an update file before anything in it reaches the phone's shell. */
export function checkFeed(feed, device) {
  const okFile = (f) => f && typeof f.url === "string" && f.url.startsWith("https://")
    && Number.isSafeInteger(f.size) && f.size > 0 && /^[0-9a-f]{64}$/.test(f.sha256);
  if (feed?.package !== PACKAGE || feed.device !== device || !Number.isSafeInteger(feed.versionCode)
      || !okFile(feed.apk) || !okFile(feed.idsig)) throw new Error("the published update file is not usable");
  return feed;
}

export async function sh(adb, command) {
  const shell = adb.subprocess.shellProtocol;
  if (!shell) return (await adb.subprocess.noneProtocol.spawnWaitText(command)).trim();
  const r = await shell.spawnWaitText(command);
  return (r.stdout + r.stderr).trim();
}

export async function readPhone(adb) {
  const dump = await sh(adb, `dumpsys package ${PACKAGE}`);
  return {
    device: (await adb.getProp("ro.product.device")).trim(),
    chaos: (await adb.getProp("ro.chaos.name")).trim(),
    build: (await adb.getProp("ro.build.version.incremental")).trim(),
    // The first entry is the copy in use; a replaced image copy is listed later.
    versionCode: Number(dump.match(/versionCode=(\d+)/)?.[1] || 0),
    versionName: dump.match(/versionName=(\S+)/)?.[1] || "",
  };
}

async function download(file, onBytes) {
  const res = await fetch(file.url, { cache: "no-store" });
  if (!res.ok) throw new Error(`download failed (HTTP ${res.status})`);
  const data = new Uint8Array(file.size);
  const reader = res.body.getReader();
  let at = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    if (at + value.length > file.size) throw new Error("the download is larger than published");
    data.set(value, at); at += value.length; onBytes(value.length);
  }
  if (at !== file.size) throw new Error("the download stopped early");
  const hash = [...new Uint8Array(await crypto.subtle.digest("SHA-256", data))]
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  if (hash !== file.sha256) throw new Error("the download does not match its published hash");
  return data;
}

async function push(adb, filename, data, onBytes) {
  const sync = await adb.sync();
  try {
    let at = 0;
    await sync.write({
      filename, permission: 0o644,
      file: new ReadableStream({
        pull(c) {
          if (at >= data.length) return c.close();
          const part = data.subarray(at, at + CHUNK);
          at += part.length; onBytes(part.length); c.enqueue(part);
        },
      }),
    });
  } finally { await sync.dispose(); }
}

/** One install session with the APK and its v4 signature, as in cmd_app_push (./chaos). */
export async function install(adb, feed, progress) {
  const total = 2 * (feed.apk.size + feed.idsig.size);
  let n = 0;
  const step = (label) => (bytes) => { n += bytes; progress(label, n / total); };
  const apk = await download(feed.apk, step("Downloading"));
  const idsig = await download(feed.idsig, step("Downloading"));
  const base = `/data/local/tmp/chaos-web-${Date.now()}`;
  let session = null;
  try {
    await push(adb, `${base}.apk`, apk, step("Copying to the phone"));
    await push(adb, `${base}.idsig`, idsig, step("Copying to the phone"));
    progress("Installing", 1);
    const created = await sh(adb, "pm install-create -r");
    session = created.match(/\[(\d+)\]/)?.[1];
    if (!session) throw new Error(created || "could not create an install session");
    for (const [name, path, size] of [["base.apk", `${base}.apk`, apk.length], ["base.apk.idsig", `${base}.idsig`, idsig.length]]) {
      const out = await sh(adb, `pm install-write -S ${size} ${session} ${name} ${path}`);
      if (!/^Success/m.test(out)) throw new Error(out || `could not write ${name}`);
    }
    const out = await sh(adb, `pm install-commit ${session}`);
    if (!/^Success/m.test(out)) throw new Error(out || "the phone did not answer");
    session = null;
  } finally {
    // The phone may be gone; the first error is the one worth showing.
    if (session) await sh(adb, `pm install-abandon ${session}`).catch(() => {});
    await sh(adb, `rm -f ${base}.apk ${base}.idsig`).catch(() => {});
  }
}

// ---------------------------------------------------------------- page
const $ = (id) => document.getElementById(id);
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
let adb = null, feed = null, busy = false;

function status(html, progress) {
  $("status").innerHTML = html;
  if (progress !== undefined) $("bar").style.width = `${Math.round(progress * 100)}%`;
}
function goTo(name) {
  const at = STEPS.indexOf(name);
  STEPS.forEach((s, i) => {
    $(`s-${s}`).classList.toggle("done", i < at || name === "done");
    $(`s-${s}`).classList.toggle("active", i === at);
  });
}
function explain(e) {
  const m = String(e?.message || e);
  if (e?.name === "NotFoundError") return "No phone was picked. Press <b>Connect phone</b> and select the Pixel.";
  if (/claimInterface|Unable to claim|in use|busy/i.test(m))
    return "Another program is using the phone. Quit Android Studio, run <code>adb kill-server</code>, unplug the phone, plug it back in, then try again.";
  if (/UPDATE_INCOMPATIBLE|signatures do not match/i.test(m))
    return `This phone's ChaOS image was signed with other keys, so it refuses the update. <code>${esc(m)}</code>`;
  if (/VERSION_DOWNGRADE/i.test(m)) return "The phone already has a newer version.";
  if (/disconnected|transfer|NetworkError/i.test(m))
    return `The USB connection dropped (${esc(m)}). Use a different cable or port, then connect again.`;
  return `Something failed: <code>${esc(m)}</code>`;
}
async function guard(fn) {
  if (busy) return;
  busy = true; $("error").classList.remove("show");
  document.querySelectorAll("button").forEach((b) => { b.disabled = true; });
  try { await fn(); } catch (e) {
    console.error(e); $("error").innerHTML = explain(e); $("error").classList.add("show"); status("Stopped.", 0);
  } finally { busy = false; document.querySelectorAll("button").forEach((b) => { b.disabled = false; }); }
}

function finish(text, versionCode) {
  $("result").textContent = text;
  $("later").textContent = versionCode >= SELF_UPDATE_SINCE
    ? "Come back to this page for later versions. Updating inside the app starts working after the next ChaOS system update."
    : "This version can't update itself yet. Come back to this page for the next one.";
  goTo("done");
}

async function connect() {
  const usb = AdbDaemonWebUsbDeviceManager.BROWSER;
  await adb?.close().catch(() => {}); adb = null;
  const picked = await usb.requestDevice();
  if (!picked) throw Object.assign(new Error("no phone picked"), { name: "NotFoundError" });
  const connection = await picked.connect();
  status("<strong>Tap Allow on the phone.</strong> It asks whether to trust this device for USB debugging.");
  adb = new Adb(await AdbDaemonTransport.authenticate({
    serial: picked.serial, connection, credentialStore: new AdbWebCredentialStore("ChaOS updater"),
  }));
  adb.disconnected.then(() => { adb = null; if (!busy) { status("The phone was unplugged.", 0); goTo("connect"); } }, () => {});

  const phone = await readPhone(adb);
  const name = DEVICE_NAMES[phone.device] || phone.device;
  $("device").hidden = false;
  $("device").innerHTML = `<dt>Phone</dt><dd>${esc(name)} (${esc(phone.device)})</dd>`
    + `<dt>System</dt><dd>${esc(phone.chaos || "not ChaOS")} ${esc(phone.build)}</dd>`
    + `<dt>Flock-You</dt><dd>${esc(phone.versionName || "not installed")}</dd>`;
  if (!phone.chaos) throw new Error("this phone is not running ChaOS");
  if (!/^[a-z0-9]+$/.test(phone.device)) throw new Error("unknown phone model");
  const res = await fetch(`apps/${PACKAGE}/${phone.device}.json`, { cache: "no-store" });
  if (res.status === 404) throw new Error(`no update is published for the ${name}`);
  if (!res.ok) throw new Error(`could not load the update file (HTTP ${res.status})`);
  feed = checkFeed(await res.json(), phone.device);
  if (feed.versionCode <= phone.versionCode) {
    status(`<strong>${esc(name)} connected.</strong>`, 1);
    return finish(`The phone already has the newest published version, ${phone.versionName}.`, phone.versionCode);
  }
  $("what").innerHTML = `Installs <b>${esc(feed.versionName)}</b> over ${esc(phone.versionName || "nothing")}`
    + ` (${Math.round(feed.apk.size / 1e6)} MB). Scanning stops for a moment while the app restarts.`;
  status(`<strong>${esc(name)} connected.</strong>`, 0);
  goTo("install");
}

async function update() {
  if (!adb) { goTo("connect"); throw new Error("the phone is not connected"); }
  // A second phone running this page must not go to sleep half way. Not every browser has it.
  const awake = await navigator.wakeLock?.request("screen").catch(() => null);
  try {
    await install(adb, feed, (label, p) => status(`<strong>${label}</strong>… ${Math.round(p * 100)}%`, p));
  } finally { await awake?.release().catch(() => {}); }
  const now = await readPhone(adb);
  if (now.versionCode !== feed.versionCode) throw new Error(`the phone reports version ${now.versionName} after the install`);
  status("<strong>Updated.</strong>", 1);
  finish(`Flock-You ${now.versionName} is installed. Open it once to check that scanning is running.`, now.versionCode);
}

if (typeof document !== "undefined" && $("b-ready")) {
  $("b-ready").onclick = () => goTo("connect");
  $("b-connect").onclick = () => guard(connect);
  $("b-install").onclick = () => guard(update);
  if (!navigator.usb) {
    document.querySelectorAll("button").forEach((b) => { b.disabled = true; });
    $("error").innerHTML = "This browser has no WebUSB. Use Chrome or Edge on a computer, or Chrome on a second Android phone.";
    $("error").classList.add("show");
  }
}
