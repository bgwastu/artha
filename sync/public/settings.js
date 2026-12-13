// The Settings screen: categories, personal context, linked devices, MCP and logging this browser out.
import { token } from "./store.js";
import { unreachableMessage } from "./pkg/artha_wasm.js";
import { el, icon, button } from "./dom.js";

let context;

/** `into` is the screen; `app` has the sync `secret`, and `logOut` and `loggedOut` for this browser. */
export function render(into, app) {
  context = app;
  const devices = el("div", { class: "card" }, el("p", { class: "label" }, "Loading…"));
  const mcp = el("div", { class: "card" }, el("p", { class: "label" }, "Loading…"));
  into.replaceChildren(
    el("header", { class: "title" }, el("h1", {}, "Settings")),
    el(
      "section",
      { class: "block" },
      el(
        "div",
        { class: "card" },
        page("#categories", "category", "Categories", "Expense and income categories"),
        page("#knowledge", "edit_note", "Personal context", "Shapes how the AI categorizes your payments"),
      ),
    ),
    el("section", { class: "block" }, el("h3", {}, "Linked devices"), devices, el("p", { class: "label" }, "Link another from your phone in Settings › Sync.")),
    el("section", { class: "block" }, el("h3", {}, "MCP"), mcp),
    el("section", { class: "block" }, button("outlined danger", null, app.logOut, "Log out this browser")),
  );
  load(devices, async () => drawDevices(devices, await api("/devices")));
  load(mcp, async () => drawMcp(mcp, await api("/mcp")));
}

const page = (href, glyph, title, summary) =>
  el("a", { class: "edit-row", href }, icon(glyph), el("span", {}, el("span", { class: "strong" }, title), el("span", { class: "label" }, summary)), icon("chevron_right", "chevron"));

// The screen is built from the Worker's answers, not from synced records.
export function update() {}

async function api(path, method = "GET") {
  let response;
  try {
    response = await fetch(path, { method, headers: { authorization: `Bearer ${token()}` }, cache: "no-store" });
  } catch {
    throw new Error(unreachableMessage());
  }
  if (response.status === 401) {
    context.loggedOut();
    throw new Error("This browser was logged out");
  }
  if (!response.ok) throw new Error(await response.text());
  return response.json();
}

async function load(card, task) {
  try {
    await task();
  } catch (error) {
    card.replaceChildren(el("p", { class: "error", role: "alert" }, error.message));
  }
}

function drawDevices(card, { devices }) {
  const when = (millis) => new Date(millis).toLocaleString("en-GB", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
  card.replaceChildren(
    el(
      "ul",
      { class: "devices" },
      devices.map((device) =>
        el(
          "li",
          {},
          icon(device.name.includes(" on ") ? "computer" : "smartphone"),
          el("div", {}, el("p", {}, device.name), el("p", { class: "label" }, device.you ? "This browser" : device.seen ? `Last seen ${when(device.seen)}` : "Not synced yet")),
          !device.you &&
            button("text", `Log out ${device.name}`, () => {
              if (confirm(`Log out ${device.name}?`)) load(card, async () => drawDevices(card, await api(`/devices/${device.id}`, "DELETE")));
            }, "Log out"),
        ),
      ),
    ),
  );
}

function drawMcp(card, { enabled, token: mcpToken }) {
  const toggle = el("input", {
    type: "checkbox",
    role: "switch",
    checked: enabled,
    onchange: () => {
      toggle.disabled = true;
      load(card, async () => drawMcp(card, await api("/mcp", toggle.checked ? "PUT" : "DELETE")));
    },
  });
  const note = el("p", { class: "label", role: "status" });
  const link = `${location.origin}/mcp/${mcpToken}.${context.secret}`;
  const copy = (text, done) => async () => {
    try {
      await navigator.clipboard.writeText(text);
      note.textContent = done;
    } catch {
      note.replaceChildren(el("input", { type: "text", readOnly: true, value: text, "aria-label": "Copy this", onfocus: (event) => event.target.select() }));
    }
  };
  card.replaceChildren(
    ...[
      el("label", { class: "switch" }, el("span", {}, el("span", { class: "strong" }, "Let an AI assistant read and edit your payments")), toggle),
      enabled && el("p", { class: "label" }, "Add the link to your assistant as a remote MCP server, or run the command for Claude Code."),
      enabled &&
        el(
          "div",
          { class: "split" },
          button("tonal", null, copy(link, "Link copied"), icon("content_copy"), "Copy link"),
          button("tonal", null, copy(`claude mcp add --transport http artha ${link}`, "Command copied"), icon("content_copy"), "Copy command"),
        ),
      enabled && note,
      enabled && el("p", { class: "label" }, "Anyone with the link can read and edit your payments. Turn MCP off to end it."),
    ].filter(Boolean),
  );
}
