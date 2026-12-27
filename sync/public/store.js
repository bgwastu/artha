// The synced data in this browser: the Rust core pulls, decrypts and merges; this file does the HTTP.
import { unreachableMessage } from "./pkg/artha_wasm.js";

export const state = { records: [], categories: { expense: [], income: [], icons: {} }, knowledge: "", loaded: false, busy: 0, error: "" };

let client = null;
let queue = Promise.resolve();
let shown = "";
let listeners = { data() {}, status() {}, loggedOut() {} };

/** Thrown to drop work whose client was logged out or replaced. */
class Stale extends Error {}

export const listen = (to) => (listeners = to);

export function start(next) {
  client?.free();
  client = next;
  // Work for the old client only drops itself now; the new one does not wait for it.
  queue = Promise.resolve();
  shown = "";
  Object.assign(state, { records: [], categories: { expense: [], income: [], icons: {} }, knowledge: "", loaded: false, error: "" });
}

export const token = () => client.token();

/** One month ("yyyy-MM") by category, for "EXPENSE" or "INCOME". */
export const month = (name, kind) => JSON.parse(client.month(name, kind));
/** One month's payments the AI was unsure about. */
export const review = (name) => JSON.parse(client.review(name));
/** One month by merchant, for "EXPENSE" or "INCOME". */
export const merchants = (name, kind) => JSON.parse(client.merchants(name, kind));

/** The client whose pull is queued or running: one is enough, however often it is asked for. */
let pulling = null;

export async function pull() {
  const current = client;
  if (!current || pulling === current) return;
  pulling = current;
  try {
    await exclusively(pullAll);
  } catch (error) {
    state.error = error.message;
    listeners.status();
  } finally {
    if (pulling === current) pulling = null;
  }
}

/** Saves one change (see the core's `analysis::edit` for the fields). Without a value, the thing is removed. */
export const save = (field, key, value) => saveAll(() => [[field, key, value]]);

/** Puts the default categories and icons back. */
export const resetCategories = () => saveAll((current) => JSON.parse(current.resetEdits()));

/** Saves changes in turn. `plan` lists them as `[field, key, value]`, after whatever was queued before. */
export function saveAll(plan) {
  return exclusively(async (current) => {
    try {
      for (const [field, key, value] of plan(current)) await send(current, field, key, value);
    } catch (error) {
      publish(current); // what was saved before the failure still shows
      throw error;
    }
  });
}

async function send(current, field, key, value) {
  for (let tries = 0; tries < 3; tries++) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const step = await exchange(current, current.editRequest(field, key, value, Date.now(), iv));
    if (step !== "done") await pullAll(current);
    // After a reset the Worker did not keep the change, so it is made again on the fresh copy.
    if (step !== "reset") return;
  }
  throw new Error(unreachableMessage());
}

/** One exchange at a time, so a pull never lands in the middle of a save. */
async function exclusively(task) {
  const current = client;
  const run = queue.then(async () => {
    if (!current || current !== client) return;
    await task(current);
    publish(current);
  });
  queue = run.catch(() => {});
  state.busy++;
  state.error = "";
  listeners.status();
  try {
    await run;
  } catch (error) {
    if (!(error instanceof Stale)) throw error;
  } finally {
    state.busy--;
    listeners.status();
  }
}

async function pullAll(current) {
  for (let resets = 0, step = "more"; step !== "done"; ) {
    step = await exchange(current, current.pullRequest());
    if (step === "reset" && ++resets > 2) throw new Error(unreachableMessage());
  }
}

async function exchange(current, body) {
  let status, text;
  try {
    const response = await fetch("/sync", {
      method: "POST",
      headers: { authorization: `Bearer ${current.token()}`, "content-type": "application/json" },
      body,
    });
    status = response.status;
    text = await response.text();
  } catch {
    if (current !== client) throw new Stale();
    throw new Error(unreachableMessage());
  }
  if (current !== client) throw new Stale();
  if (status === 401) {
    listeners.loggedOut();
    throw new Stale();
  }
  return current.receive(status, text);
}

function publish(current) {
  if (current !== client) return;
  const json = current.records(Date.now());
  const first = !state.loaded;
  state.loaded = true;
  if (json === shown && !first) return;
  shown = json;
  const { records, categories, knowledge } = JSON.parse(json);
  Object.assign(state, { records, categories, knowledge });
  listeners.data();
}
