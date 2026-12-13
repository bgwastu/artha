// Category review, as the app has it: one unsure payment at a time, or a whole month by merchant.
import { state, save, review, merchants } from "./store.js";
import * as moves from "./session.js";
import { jakartaToday, addMonths } from "./filter.js";
import { el, icon, iconButton, button, categoryIcon, sheet } from "./dom.js";
import { openDetail } from "./detail.js";

const view = {};
let root;

export const reset = () => openReview(jakartaToday().slice(0, 7), "one");

/** Starts a fresh review of a "yyyy-MM" month, "one" payment at a time or the whole "month". */
export function openReview(month, mode) {
  Object.assign(view, { month, mode, type: "EXPENSE", expanded: null, items: null, session: null, busy: false, problem: "", undo: null, focus: null });
  freshChoice();
}

/** What is picked on the card starts over whenever the review moves. */
const freshChoice = () => Object.assign(view, { choice: null, together: true });

export function render(into) {
  root = into;
  update();
}

export function update() {
  // A save can finish after the user has left.
  if (location.hash !== "#review") return;
  const focused = document.activeElement?.dataset.focus ?? view.focus;
  root.replaceChildren(...[header(), modes(), view.problem && el("p", { class: "review error", role: "alert" }, view.problem), body(), view.undo && snackbar()].filter(Boolean));
  // Drawing again, or switching a button off while saving, drops the keyboard focus; put it back.
  if (!view.busy && focused && document.activeElement === document.body) {
    root.querySelector(`[data-focus="${CSS.escape(focused)}"]`)?.focus({ preventScroll: true });
    view.focus = null;
  } else view.focus = focused;
}

/** A button that keeps its keyboard focus across redraws and is off while saving. */
function control(node, focus) {
  node.dataset.focus = focus;
  if (view.busy) node.disabled = true;
  return node;
}

function header() {
  const go = (months) => () => {
    view.month = addMonths(view.month, months);
    view.expanded = null;
    update();
  };
  const next = control(iconButton("chevron_right", "Next month", go(1)), "next-month");
  next.disabled ||= view.month >= jakartaToday().slice(0, 7);
  const title = new Date(`${view.month}-01T00:00:00Z`).toLocaleDateString("en-US", { month: "long", year: "numeric", timeZone: "UTC" });
  return el(
    "header",
    { class: "title" },
    el("a", { class: "icon-button", href: "#analysis", "aria-label": "Back to Analysis" }, icon("arrow_back")),
    el("h1", {}, title),
    view.mode === "month" && el("span", { class: "title-actions" }, control(iconButton("chevron_left", "Previous month", go(-1)), "previous-month"), next),
  );
}

function segmented(label, options, selected, choose) {
  return el(
    "div",
    { class: "segmented", role: "group", "aria-label": label },
    options.map(([value, name]) => control(el("button", { type: "button", "aria-pressed": String(value === selected), onclick: () => value !== selected && choose(value) }, name), `${label}:${value}`)),
  );
}

const modes = () =>
  segmented("Review", [["one", "Needs review"], ["month", "Whole month"]], view.mode, (mode) => {
    // The queue is read again on the way back, as in the app.
    Object.assign(view, { mode, items: null, session: null, undo: null, problem: "" });
    freshChoice();
    update();
  });

function body() {
  if (!state.loaded) return el("div", { class: "feedback", role: "status" }, icon("sync", "big spinning"), el("h2", {}, "Loading transactions"));
  return view.mode === "one" ? oneByOne() : wholeMonth();
}

/** Saves one change per payment, with the buttons off. Returns false and says why if one fails. */
// shortcut: one request per payment; batch them in the core if a merchant with many payments feels slow.
async function commit(changes) {
  Object.assign(view, { busy: true, problem: "" });
  update();
  try {
    for (const [field, key, value] of changes) await save(field, key, value);
    return true;
  } catch (error) {
    view.problem = `Couldn’t save. ${error.message}`;
    return false;
  } finally {
    view.busy = false;
    update();
  }
}

/** "Today, 14:05", "Yesterday, 09:12", else the full date. */
const when = (record) => (["Today", "Yesterday"].includes(record.dayLabel) ? `${record.dayLabel}, ${record.time}` : record.date);

/** The whole category list, for a choice that is not among the offered ones. */
function pickCategory(names, selected, choose) {
  const { body, close } = sheet("Select category");
  body.append(
    el("div", { class: "sheet-head" }, iconButton("arrow_back", "Back", close), el("h2", {}, "Select category")),
    el(
      "ul",
      { class: "picker" },
      names.map((name) =>
        el("li", {}, el("button", { type: "button", class: "option", "aria-pressed": String(name === selected), onclick: () => (close(), choose(name)) }, categoryIcon(name, state.categories.icons), el("span", {}, name), name === selected && icon("check"))),
      ),
    ),
  );
}

function oneByOne() {
  if (!view.session) {
    const queue = review(view.month);
    view.items = Object.fromEntries(queue.map((item) => [item.key, item]));
    view.session = moves.start(queue.map((item) => item.key));
  }
  const { session, items } = view;
  const item = items[moves.current(session)];
  if (!item) return finished();

  const record = state.records.find((entry) => entry.key === item.key);
  const similar = item.similar.filter((key) => !Object.hasOwn(session.decisions, key) && items[key]);
  const selected = view.choice ?? session.decisions[item.key] ?? item.category;
  const move = (change) => () => {
    view.session = change(view.session);
    Object.assign(view, { undo: null, problem: "" });
    freshChoice();
    update();
  };
  const confirm = async () => {
    const category = view.choice ?? session.decisions[item.key] ?? item.category;
    const together = view.together ? similar : [];
    const keys = [item.key, ...together];
    view.undo = null;
    // A review opened again meanwhile has a queue of its own.
    if (!(await commit(keys.map((key) => ["cat", key, category]))) || view.session !== session) return;
    view.session = moves.apply(session, category, together);
    freshChoice();
    if (together.length) offerUndo(`${category} applied to ${keys.length} payments`);
    update();
  };
  const next = control(button("filled", null, confirm, session.cursor >= session.keys.length - 1 ? "Confirm" : "Next"), "next");
  next.disabled ||= !selected;
  const option = (name) => {
    const radio = el("input", { type: "radio", name: "category", checked: name === selected, onchange: () => ((view.choice = name), (next.disabled = false)) });
    const suggested = name === item.category && (item.confidence === null ? "AI suggestion" : `AI suggestion, ${item.confidence}% sure`);
    return el("label", { class: "pick" }, control(radio, `pick:${name}`), el("span", {}, el("span", {}, name), suggested && el("span", { class: "label" }, suggested)), categoryIcon(name, state.categories.icons));
  };
  const back = control(button("text", null, move(moves.back), "Back"), "back");
  back.disabled ||= !session.history.length;

  return el(
    "div",
    { class: "review" },
    el("progress", { max: session.keys.length, value: session.cursor, "aria-label": "Reviewed" }),
    el("p", { class: "label", role: "status" }, `${session.cursor + 1} of ${session.keys.length}`),
    control(
      el(
        "button",
        { type: "button", class: "row", title: "View transaction", onclick: () => openDetail(item.key) },
        el("span", { class: "body" }, el("h2", {}, item.merchant), record && el("span", { class: "label" }, `${record.amount}\u00a0\u00a0 ${when(record)}`)),
        icon("chevron_right", "chevron"),
      ),
      "payment",
    ),
    item.reason && el("p", { class: "label" }, item.reason),
    el(
      "div",
      { role: "radiogroup", "aria-label": "Category" },
      [...new Set([item.category, ...item.alternatives, selected])].filter(Boolean).map(option),
      control(el("button", { type: "button", class: "pick primary", onclick: () => pickCategory(state.categories.expense, selected, (name) => ((view.choice = name), update())) }, el("span", {}, "Other category"), icon("chevron_right", "chevron")), "other"),
    ),
    similar.length > 0 &&
      el(
        "label",
        { class: "pick" },
        control(el("input", { type: "checkbox", checked: view.together, onchange: (event) => (view.together = event.target.checked) }), "together"),
        el("span", {}, el("span", {}, `Apply to ${similar.length} similar`), el("span", { class: "label" }, item.merchant)),
      ),
    el("div", { class: "actions" }, el("span", { class: "start" }, back), control(button("outlined", null, move(moves.skip), "Skip"), "skip"), next),
  );
}

function finished() {
  const goBack = () => {
    view.session = moves.back(view.session);
    view.undo = null;
    freshChoice();
    update();
  };
  return el(
    "div",
    { class: "feedback" },
    icon("check", "big"),
    el("h2", { role: "status" }, view.session.keys.length ? "All reviewed" : "Nothing to review"),
    el(
      "div",
      { class: "ai-actions" },
      view.session.history.length > 0 && control(button("outlined", null, goBack, "Back"), "back"),
      control(button("filled", null, () => (location.hash = "#analysis"), "Done"), "next"),
    ),
  );
}

function offerUndo(text) {
  const offer = (view.undo = { text });
  // As long as the app's snackbar stays.
  setTimeout(() => view.undo === offer && ((view.undo = null), update()), 10_000);
}

async function undoLast() {
  const { session, items } = view;
  const { session: earlier, reverted } = moves.undo(session);
  view.undo = null;
  if (!(await commit(reverted.map((key) => ["restore", key, items[key].previous]))) || view.session !== session) return;
  view.session = earlier;
  freshChoice();
  update();
}

const snackbar = () => el("div", { class: "snackbar", role: "status" }, el("p", {}, view.undo.text), control(button("text", null, undoLast, "Undo"), "undo"));

function wholeMonth() {
  const { chips, groups } = merchants(view.month, view.type);
  const records = new Map(state.records.map((record) => [record.key, record]));
  const assign = (group, category) => commit(group.keys.map((key) => ["cat", key, category]));
  const group = (entry) => {
    const open = view.expanded === entry.id;
    const count = `${entry.keys.length} ${entry.keys.length === 1 ? "payment" : "payments"}`;
    const own = !entry.mixed && entry.category && !chips.includes(entry.category) ? [entry.category] : [];
    const toggle = () => {
      view.expanded = open ? null : entry.id;
      update();
    };
    const chip = (name) =>
      control(el("button", { type: "button", class: "chip", "aria-pressed": String(!entry.mixed && entry.category === name), onclick: () => assign(entry, name) }, name), `${entry.id}:${name}`);
    const payment = (key) => {
      const record = records.get(key);
      return (
        record &&
        el(
          "li",
          {},
          control(
            el(
              "button",
              { type: "button", class: "row", onclick: () => openDetail(key) },
              el("span", { class: "body" }, el("span", {}, when(record)), el("span", { class: "label" }, record.category ?? "Uncategorized")),
              el("span", { class: "amount" }, record.amount),
            ),
            key,
          ),
        )
      );
    };
    return el(
      "li",
      {},
      control(
        el(
          "button",
          { type: "button", class: "row", "aria-expanded": String(open), onclick: toggle },
          el("span", { class: "body" }, el("span", { class: "name" }, entry.merchant), el("span", { class: "label" }, `${count}, ${entry.mixed ? "Mixed categories" : (entry.category ?? "Uncategorized")}`)),
          el("span", { class: "amount" }, entry.total),
        ),
        entry.id,
      ),
      el(
        "div",
        { class: "types", role: "group", "aria-label": `Category for ${entry.merchant}` },
        [...own, ...chips].map(chip),
        control(el("button", { type: "button", class: "chip", onclick: () => pickCategory(state.categories[view.type.toLowerCase()], entry.mixed ? null : entry.category, (name) => assign(entry, name)) }, "Other"), `${entry.id}:other`),
      ),
      open && el("ul", { class: "payments" }, entry.keys.map(payment)),
    );
  };
  return el(
    "div",
    {},
    segmented("Show", [["EXPENSE", "Expenses"], ["INCOME", "Income"]], view.type, (type) => {
      Object.assign(view, { type, expanded: null });
      update();
    }),
    groups.length ? el("ul", { class: "merchants" }, groups.map(group)) : el("p", { class: "feedback" }, "Nothing in this month"),
  );
}
