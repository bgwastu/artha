// Categories, as the app manages them: add, remove, reset and change the icon.
import { state, save, saveAll, resetCategories } from "./store.js";
import { el, icon, iconButton, button, categoryIcon, sheet, ICON_KEYS, DEFAULT_ICON_KEYS } from "./dom.js";

const view = {};
let root;

export const reset = () => Object.assign(view, { kind: "expense", busy: false, problem: "", focus: null });

export function render(into) {
  root = into;
  view.problem = "";
  update();
}

export function update() {
  // A save can finish after the user has left.
  if (location.hash !== "#categories") return;
  const focused = document.activeElement?.dataset.focus ?? view.focus;
  root.replaceChildren(...[header(), kinds(), view.problem && el("p", { class: "review error", role: "alert" }, view.problem), list()].filter(Boolean));
  // Drawing again drops the keyboard focus; put it back.
  if (!view.busy && focused && document.activeElement === document.body) {
    root.querySelector(`[data-focus="${CSS.escape(focused)}"]`)?.focus({ preventScroll: true });
    view.focus = null;
  } else view.focus = focused;
}

/** A button that keeps its keyboard focus across redraws and is off while saving. */
function control(node, focus) {
  node.dataset.focus = focus;
  if (view.busy || !state.loaded) node.disabled = true;
  return node;
}

function header() {
  return el(
    "header",
    { class: "title" },
    el("a", { class: "icon-button", href: "#settings", "aria-label": "Back to Settings" }, icon("arrow_back")),
    el("h1", {}, "Categories"),
    el(
      "span",
      { class: "title-actions" },
      control(iconButton("add", "Add category", add), "add"),
      control(iconButton("more_vert", "More options", () => menu("Categories", [["undo", "Reset categories", confirmReset]])), "more"),
    ),
  );
}

const kinds = () =>
  el(
    "div",
    { class: "segmented", role: "group", "aria-label": "Show" },
    [["expense", "Expenses"], ["income", "Income"]].map(([kind, label]) => {
      const choose = () => {
        view.kind = kind;
        update();
      };
      const node = el("button", { type: "button", "aria-pressed": String(view.kind === kind), onclick: choose }, label);
      node.dataset.focus = kind;
      return node;
    }),
  );

function list() {
  if (!state.loaded) return el("div", { class: "feedback", role: "status" }, icon("sync", "big spinning"), el("h2", {}, "Loading categories"));
  const { kind } = view;
  const options = (name) => () =>
    menu(name, [
      ["category", "Change icon", () => pickIcon(name)],
      ["close", "Remove", () => confirmRemove(kind, name)],
    ]);
  return el(
    "ul",
    { class: "names" },
    state.categories[kind].map((name) => el("li", {}, categoryIcon(name, state.categories.icons), el("span", {}, name), control(iconButton("more_vert", `Options for ${name}`, options(name)), `options:${name}`))),
  );
}

function menu(title, actions) {
  const { body, close } = sheet(title);
  body.append(
    el("h2", {}, title),
    el(
      "ul",
      { class: "picker" },
      actions.map(([glyph, label, run]) => el("li", {}, el("button", { type: "button", class: "option", onclick: () => (close(), run()) }, icon(glyph), el("span", {}, label)))),
    ),
  );
}

async function commit(change) {
  Object.assign(view, { busy: true, problem: "" });
  update();
  try {
    await change();
  } catch (error) {
    view.problem = `Couldn’t save. ${error.message}`;
  } finally {
    view.busy = false;
    update();
  }
}

function confirmRemove(kind, name) {
  if (!confirm(`Remove ${name}?\n\nSaved payments keep their categories and notes.`)) return;
  // Its chosen icon goes with it, as in the app.
  commit(() => saveAll(() => [[kind, name], ...(state.categories.icons[name] ? [["icon", name]] : [])]));
}

function confirmReset() {
  if (!confirm("Reset categories?\n\nRestores the default expense and income categories and icons. Saved payments keep their categories and notes.")) return;
  commit(resetCategories);
}

function add() {
  const { kind } = view;
  const { body, close } = sheet("Add category");
  const problem = el("p", { id: "add-problem", class: "error", role: "alert" });
  const confirmed = el("button", { type: "submit", class: "filled", disabled: true }, "Add");
  const check = () => {
    const wanted = field.value.trim().toLowerCase();
    const duplicate = state.categories[kind].some((name) => name.toLowerCase() === wanted);
    problem.textContent = duplicate ? "Already exists" : "";
    field.setAttribute("aria-invalid", String(duplicate));
    confirmed.disabled = !wanted || duplicate;
  };
  const field = el("input", { type: "text", "aria-describedby": "add-problem", oninput: check });
  const submit = async (event) => {
    event.preventDefault();
    if (confirmed.disabled) return;
    const name = field.value.trim();
    confirmed.disabled = field.disabled = true;
    try {
      await save(kind, name, name);
      close();
    } catch (error) {
      confirmed.disabled = field.disabled = false;
      problem.textContent = `Couldn’t add category. ${error.message}`;
    }
  };
  body.append(
    el("h2", {}, "Add category"),
    el("form", { onsubmit: submit }, el("label", { class: "field" }, "Category name", field), problem, el("div", { class: "actions" }, button("text", null, close, "Cancel"), confirmed)),
  );
  field.focus();
}

function pickIcon(category) {
  const { body, close } = sheet("Category icon");
  const current = state.categories.icons[category] ?? DEFAULT_ICON_KEYS[category] ?? "default";
  // "default" stands for no choice of one's own.
  const choose = (key) => () => (close(), commit(() => save("icon", category, key === "default" ? undefined : key)));
  const tile = ([key, glyph]) => {
    const label = key.replaceAll("_", " ").replace(/^./, (first) => first.toUpperCase());
    return el("button", { type: "button", class: "icon-button", title: label, "aria-label": label, "aria-pressed": String(key === current), onclick: choose(key) }, icon(glyph));
  };
  body.append(
    el("h2", {}, "Category icon"),
    el("div", { class: "icons", role: "group", "aria-label": "Icons" }, Object.entries(ICON_KEYS).map(tile)),
    el("div", { class: "actions" }, button("text", null, close, "Cancel"), button("text", null, choose("default"), "Use default")),
  );
}
