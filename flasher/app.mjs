// ChaOS web installer. Flashes a signed ChaOS factory image over WebUSB.
// Served from localhost by `./chaos flasher` (WebUSB needs a secure context; localhost counts).
import { FastbootDevice, configureZip, USER_ACTION_MAP } from "./vendor/fastboot.mjs";

configureZip({ useWebWorkers: false });

const DEVICE_NAMES = { komodo: "Pixel 9 Pro XL", comet: "Pixel 9 Pro Fold", caiman: "Pixel 9 Pro", shiba: "Pixel 8" };
const $ = (id) => document.getElementById(id);
const STEPS = ["prepare", "connect", "unlock", "install", "lock", "done"];

let releases = null;   // { devices: { codename: {build, url, size, fingerprint, steps} } }
let device = new FastbootDevice();
let product = null;
let busy = false;

// ---------------------------------------------------------------- wordmark
// Particles that settle into the wordmark in proportion to progress, echoing the boot animation.
const mark = (() => {
  const canvas = $("mark");
  const ctx = canvas.getContext("2d");
  const reduce = matchMedia("(prefers-reduced-motion: reduce)").matches;
  const palette = ["#00F0A8", "#FF2D8A", "#7850FF", "#ECE8FF"];
  let parts = [], target = 0, shown = 0, W = 0, H = 0;

  function layout() {
    const dpr = devicePixelRatio || 1;
    W = Math.round(canvas.clientWidth * dpr); H = Math.round(canvas.clientHeight * dpr);
    canvas.width = W; canvas.height = H;
    const off = document.createElement("canvas");
    off.width = W; off.height = H;
    const o = off.getContext("2d");
    let size = H * 0.62;
    o.font = `bold ${size}px Menlo, monospace`;
    while (o.measureText("ChaOS").width > W * 0.92) { size *= 0.95; o.font = `bold ${size}px Menlo, monospace`; }
    o.fillStyle = "#fff"; o.textAlign = "center"; o.textBaseline = "middle";
    o.fillText("ChaOS", W / 2, H / 2);
    const data = o.getImageData(0, 0, W, H).data;
    const step = Math.max(3, Math.round(W / 210));
    const pts = [];
    for (let y = 0; y < H; y += step)
      for (let x = 0; x < W; x += step)
        if (data[(y * W + x) * 4 + 3] > 128) pts.push([x, y]);
    // deterministic shuffle so the fill order is stable across resizes
    let seed = 0xC4A05;
    const rnd = () => ((seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff);
    for (let i = pts.length - 1; i > 0; i--) { const j = Math.floor(rnd() * (i + 1)); [pts[i], pts[j]] = [pts[j], pts[i]]; }
    parts = pts.map(([tx, ty]) => ({
      tx, ty, x: rnd() * W, y: rnd() * H,
      vx: (rnd() - 0.5) * 0.6, vy: (rnd() - 0.5) * 0.6,
      c: palette[Math.floor(rnd() * palette.length)], s: step - 1,
    }));
  }

  function frame() {
    shown += (target - shown) * 0.08;
    const settled = Math.floor(shown * parts.length);
    ctx.clearRect(0, 0, W, H);
    for (let i = 0; i < parts.length; i++) {
      const p = parts[i];
      if (i < settled) {
        p.x += (p.tx - p.x) * 0.12; p.y += (p.ty - p.y) * 0.12;
        ctx.fillStyle = "#ECE8FF";
        ctx.globalAlpha = 1;
      } else {
        if (!reduce) {
          p.x += p.vx; p.y += p.vy;
          if (p.x < 0 || p.x > W) p.vx *= -1;
          if (p.y < 0 || p.y > H) p.vy *= -1;
        }
        ctx.fillStyle = p.c;
        ctx.globalAlpha = 0.35;
      }
      ctx.fillRect(p.x, p.y, p.s, p.s);
    }
    ctx.globalAlpha = 1;
    requestAnimationFrame(frame);
  }

  addEventListener("resize", layout);
  layout();
  requestAnimationFrame(frame);
  return { set(p) { target = Math.max(0, Math.min(1, p)); } };
})();

// ---------------------------------------------------------------- ui helpers
function status(html, progress) {
  $("status").innerHTML = html;
  if (progress !== undefined) {
    $("bar").style.width = `${Math.round(progress * 100)}%`;
    mark.set(progress);
  }
}
function showError(msg) { const e = $("error"); e.innerHTML = msg; e.classList.add("show"); }
function clearError() { $("error").classList.remove("show"); }
function goTo(name) {
  const at = STEPS.indexOf(name);
  STEPS.forEach((s, i) => {
    const el = $(`s-${s}`);
    el.classList.toggle("done", i < at);
    el.classList.toggle("active", i === at);
  });
  const btn = $(`s-${name}`).querySelector("button");
  if (btn) btn.focus({ preventScroll: true });
  $(`s-${name}`).scrollIntoView({ behavior: "smooth", block: "nearest" });
}
function setBusy(b) {
  busy = b;
  document.querySelectorAll("main button").forEach((x) => { if (x.id !== "b-reconnect") x.disabled = b; });
}
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
const gb = (n) => `${(n / 1e9).toFixed(2)} GB`;

function explain(e) {
  const m = String(e?.message || e);
  if (e?.name === "NotFoundError") return "No phone was picked. Press <b>Connect phone</b> and select the Pixel.";
  if (/claimInterface|Unable to claim|in use/i.test(m))
    return "Another program is using the phone. Quit Android Studio, <code>adb</code> and <code>fastboot</code> (try <code>adb kill-server</code>), unplug the phone, plug it back in, then try again.";
  if (/flashing unlock is not allowed|unlock.*not allowed/i.test(m))
    return "The phone refused to unlock. Boot it normally, turn on <b>OEM unlocking</b> in Developer options, return to the bootloader, and try again.";
  if (/disconnected|transfer|NetworkError/i.test(m))
    return `The USB connection dropped (${esc(m)}). Use a different cable or port, preferably directly on the computer, then reconnect.`;
  return `Something failed: <code>${esc(m)}</code>. Reconnect the phone in the bootloader and retry this step.`;
}

async function guard(fn) {
  if (busy) return;
  clearError(); setBusy(true);
  try { await fn(); } catch (e) { console.error(e); showError(explain(e)); }
  finally { setBusy(false); }
}

// After a reboot, desktop Chrome reconnects to the paired phone by itself. The library
// calls this only where it can't (Android browsers): a click is needed to pick it again.
function onReconnect() {
  const box = $("reconnect");
  box.classList.add("show");
  status("<strong>Phone restarted.</strong> Reconnect it to continue.");
  $("b-reconnect").onclick = async () => {
    try { await device.connect(); box.classList.remove("show"); }
    catch (e) { showError(explain(e)); }
  };
}

async function refreshDevice() {
  product = await device.getVariable("product");
  const unlocked = await device.getVariable("unlocked");
  const rel = releases.devices[product];
  const dl = $("device");
  dl.hidden = false;
  dl.innerHTML =
    `<dt>Phone</dt><dd>${esc(DEVICE_NAMES[product] || "unknown")} (${esc(product)})</dd>` +
    `<dt>Bootloader</dt><dd>${unlocked === "yes" ? "unlocked" : "locked"}</dd>` +
    `<dt>ChaOS build</dt><dd${rel ? "" : ' class="warn"'}>${rel ? esc(rel.build) : "none available for this phone"}</dd>`;
  return { unlocked: unlocked === "yes", rel };
}

// ---------------------------------------------------------------- steps
$("b-ready").onclick = () => goTo("connect");

$("b-connect").onclick = () => guard(async () => {
  await device.connect();
  const { unlocked, rel } = await refreshDevice();
  if (!rel) {
    const have = Object.keys(releases.devices).map((d) => DEVICE_NAMES[d] || d).join(", ") || "none";
    throw new Error(`no ChaOS build for '${product}'. Builds available for: ${have}`);
  }
  $("install-what").innerHTML =
    `Installs ChaOS build <b>${esc(rel.build)}</b> for the ${esc(DEVICE_NAMES[product] || product)} (${gb(rel.size)} download from this computer).`;
  $("fingerprint").textContent = rel.fingerprint || "unknown";
  status(`<strong>${esc(DEVICE_NAMES[product] || product)} connected.</strong>`, 0.04);
  goTo(unlocked ? "install" : "unlock");
});

$("b-unlock").onclick = () => guard(async () => {
  status("<strong>Confirm on the phone.</strong> Use the volume keys to choose Unlock, then press Power.");
  try {
    await device.runCommand("flashing unlock");
  } catch (e) {
    // Some bootloaders drop the connection while wiping after the user confirms.
    if (!device.isConnected) await device.waitForConnect(onReconnect); else throw e;
  }
  const { unlocked } = await refreshDevice();
  if (!unlocked) throw new Error("the bootloader is still locked (was Unlock chosen on the phone?)");
  status("<strong>Bootloader unlocked.</strong>", 0.08);
  goTo("install");
});

$("b-install").onclick = () => guard(async () => {
  const rel = releases.devices[product];
  let lock = null;
  try { lock = await navigator.wakeLock?.request("screen"); } catch { /* optional */ }
  const leaving = (e) => { e.preventDefault(); e.returnValue = ""; };
  addEventListener("beforeunload", leaving);
  try {
    // 1. Load the factory image from the local server (0-25%).
    status("<strong>Loading</strong> the ChaOS image…", 0.1);
    const res = await fetch(rel.url);
    if (!res.ok) throw new Error(`could not load ${rel.url} (HTTP ${res.status})`);
    const total = Number(res.headers.get("content-length")) || rel.size;
    const reader = res.body.getReader();
    const chunks = []; let got = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      chunks.push(value); got += value.length;
      status(`<strong>Loading</strong> the ChaOS image: ${gb(got)} of ${gb(total)}`, 0.1 + 0.15 * (got / total));
    }
    const blob = new Blob(chunks, { type: "application/zip" });

    // 2. Flash (25-100%), progress by distinct flash actions seen.
    const seen = new Set();
    await device.flashFactoryZip(blob, true, onReconnect, (action, item, progress) => {
      seen.add(`${action}:${item}`);
      const frac = Math.min(1, (seen.size - 1 + progress) / Math.max(rel.steps, seen.size));
      status(`<strong>${esc(USER_ACTION_MAP[action] || action)}</strong> ${esc(item)} (${Math.round(progress * 100)}%)`,
             0.25 + 0.73 * frac);
    });
    status("<strong>ChaOS installed.</strong> Lock the bootloader to finish.", 0.98);
    goTo("lock");
  } finally {
    removeEventListener("beforeunload", leaving);
    lock?.release?.();
  }
});

async function lockOrSkip(doLock) {
  if (doLock) {
    status("<strong>Confirm on the phone.</strong> Use the volume keys to choose Lock, then press Power.");
    try {
      await device.runCommand("flashing lock");
    } catch (e) {
      if (!device.isConnected) await device.waitForConnect(onReconnect); else throw e;
    }
    const unlocked = await device.getVariable("unlocked");
    if (unlocked === "yes") throw new Error("the bootloader is still unlocked (was Lock chosen on the phone?)");
  }
  status(doLock ? "<strong>Done.</strong> Verified boot is on." : "<strong>Done.</strong> The bootloader is still unlocked.", 1);
  goTo("done");
}
$("b-lock").onclick = () => guard(() => lockOrSkip(true));
$("b-skip-lock").onclick = () => guard(() => lockOrSkip(false));

$("b-reboot").onclick = () => guard(async () => {
  try { await device.reboot(); } catch { /* the phone drops USB as it restarts */ }
  status("<strong>ChaOS is starting.</strong> The first start takes a few minutes. You can unplug the phone.", 1);
});

// ---------------------------------------------------------------- boot
(async () => {
  if (!("usb" in navigator)) {
    showError("This browser can't talk to USB devices. Open this page in <b>Chrome</b> or <b>Edge</b> on a computer.");
    setBusy(true);
    return;
  }
  try {
    releases = await (await fetch("releases.json", { cache: "no-store" })).json();
  } catch {
    showError("No ChaOS builds found. Run <code>./chaos fetch</code> or finish a build, then restart <code>./chaos flasher</code>.");
    setBusy(true);
    return;
  }
  const names = Object.entries(releases.devices).map(([d, r]) => `${DEVICE_NAMES[d] || d} (${r.build})`);
  if (!names.length) {
    showError("No ChaOS builds found in <code>releases/</code>. Finish a build first.");
    setBusy(true);
    return;
  }
  $("lede").textContent = `Installs ChaOS on a ${names.join(" or ")} over USB. The phone is wiped.`;
  // Design preview only: ?preview=0.6 shows the page at 60% progress.
  const pv = Number(new URLSearchParams(location.search).get("preview"));
  if (pv > 0) status("<strong>Writing</strong> system (62%)", pv);
})();
