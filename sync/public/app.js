// Artha on the web. The Rust core reads the synced records; this file links the browser and switches screens.
import init, { Client, Pairing, offerRandomBytes } from "./pkg/artha_wasm.js";
import * as store from "./store.js";
import * as list from "./list.js";
import * as analysis from "./analysis.js";
import * as review from "./review.js";
import * as settings from "./settings.js";
import * as categories from "./categories.js";
import * as knowledge from "./knowledge.js";
import { updateDetail } from "./detail.js";
import { el, icon } from "./dom.js";

const STORE = "artha.link";
const CODE_MS = 3 * 60_000;
const CODES = 5;
const POLL_MS = 2_000;
const SCREENS = {
  transactions: { module: list, glyph: "list", label: "Transactions" },
  analysis: { module: analysis, glyph: "analytics", label: "Analysis" },
  settings: { module: settings, glyph: "settings", label: "Settings" },
  // Pages over a tab, so they have no tab of their own.
  review: { module: review, under: "analysis" },
  categories: { module: categories, under: "settings" },
  knowledge: { module: knowledge, under: "settings" },
};
const $ = (id) => document.getElementById(id);
const scrolled = {};
let screen = null;
let app = null;
let waiting = 0;

try {
  await init();
} catch (error) {
  document.body.textContent = "Couldn't load Artha. Check your connection and reload.";
  throw error;
}
localStorage.removeItem("artha.syncKey");
$("nav").replaceChildren(
  ...Object.entries(SCREENS)
    .filter(([, { glyph }]) => glyph)
    .map(([name, { glyph, label }]) => el("a", { href: `#${name}` }, el("span", { class: "pill" }, icon(glyph)), label)),
);
store.listen({
  data() {
    SCREENS[screen].module.update();
    updateDetail();
  },
  status() {
    $("banner").textContent = store.state.error;
    $("banner").hidden = !store.state.error;
    list.status();
    // A first load that failed says so in place of the spinner.
    if (!store.state.loaded && store.state.error) SCREENS[screen].module.update();
  },
  loggedOut: () => forget("This browser was logged out. Scan the code with your phone to link it again."),
});
addEventListener("hashchange", () => screen && show());
document.addEventListener("visibilitychange", () => screen && document.visibilityState === "visible" && store.pull());
$("new-code").addEventListener("click", () => showPairing());
open(saved());

/** The sync key and this browser's own token, from the phone that linked it. */
function saved() {
  try {
    return JSON.parse(localStorage.getItem(STORE));
  } catch {
    return null;
  }
}

function open(link) {
  if (!link) return showPairing();
  let client;
  try {
    client = new Client(link.secret, link.token);
  } catch {
    return forget();
  }
  waiting++;
  app = { secret: link.secret, logOut, loggedOut: () => forget("This browser was logged out. Scan the code with your phone to link it again.") };
  $("pair").hidden = true;
  $("app").hidden = $("nav").hidden = false;
  list.reset();
  analysis.reset();
  review.reset();
  categories.reset();
  knowledge.reset();
  store.start(client);
  show();
  store.pull();
}

function show() {
  const wanted = location.hash.slice(1);
  const name = Object.hasOwn(SCREENS, wanted) ? wanted : "transactions";
  if (name === screen) return;
  if (screen) scrolled[screen] = scrollY;
  screen = name;
  closeSheets();
  // Going back from a category opened in Analysis drops its filter.
  if (name === "analysis") list.view.drill = null;
  SCREENS[name].module.render($("screen"), app);
  for (const link of $("nav").children) link.setAttribute("aria-current", link.hash === `#${SCREENS[name].under ?? name}` ? "page" : "false");
  scrollTo(0, name === "review" || (name === "transactions" && list.view.drill) ? 0 : (scrolled[name] ?? 0));
}

function closeSheets() {
  document.querySelectorAll("dialog").forEach((dialog) => dialog.close());
}

async function logOut() {
  if (!confirm("Log out this browser? To use it again, scan a new code with Artha on your phone.")) return;
  const link = saved();
  try {
    if (link) await fetch(`/devices/${await deviceId(link.token)}`, { method: "DELETE", headers: { authorization: `Bearer ${link.token}` } });
  } catch {}
  forget();
}

function forget(message = "") {
  localStorage.removeItem(STORE);
  showPairing(message);
}

/** Shows a code for a phone to scan, like WhatsApp, and waits for the phone's sealed answer. */
async function showPairing(message = "") {
  const run = ++waiting;
  screen = null;
  app = null;
  closeSheets();
  store.start(null);
  location.hash = "";
  $("screen").replaceChildren();
  $("app").hidden = $("nav").hidden = true;
  $("pair").hidden = false;
  $("pair-error").textContent = message;
  for (let shown = 0; shown < CODES && run === waiting; shown++) {
    const offer = new Pairing(location.host, deviceName(), crypto.getRandomValues(new Uint8Array(offerRandomBytes())));
    drawCode(offer.qrSvg());
    const link = await answer(offer, run);
    offer.free();
    if (run !== waiting) return;
    if (link) {
      localStorage.setItem(STORE, JSON.stringify(link));
      return open(link);
    }
  }
  if (run === waiting) {
    $("qr").classList.add("used");
    $("new-code").hidden = false;
  }
}

async function answer(offer, run) {
  for (const end = Date.now() + CODE_MS; Date.now() < end && run === waiting; ) {
    await new Promise((done) => setTimeout(done, POLL_MS));
    let response;
    try {
      response = await fetch(`/pair/${offer.id}`, { cache: "no-store" });
    } catch {
      continue;
    }
    if (response.status !== 200) continue;
    try {
      return JSON.parse(offer.finish((await response.json()).reply));
    } catch (error) {
      $("pair-error").textContent = error.message;
      return null;
    }
  }
  return null;
}

function drawCode(svg) {
  const drawing = new DOMParser().parseFromString(svg, "image/svg+xml").documentElement;
  $("qr").replaceChildren(document.importNode(drawing, true));
  $("qr").classList.remove("used");
  $("new-code").hidden = true;
}

/** What the phone's list of linked devices calls this browser. */
function deviceName() {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  const systems = [["iPhone", "iPhone"], ["iPad", "iPad"], ["Android", "Android"], ["Mac OS X", "Mac"], ["Windows", "Windows"], ["CrOS", "ChromeOS"], ["Linux", "Linux"]];
  const system = systems.find(([mark]) => ua.includes(mark))?.[1];
  return system ? `${browser} on ${system}` : browser;
}

async function deviceId(token) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token));
  return [...new Uint8Array(digest).slice(0, 8)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
