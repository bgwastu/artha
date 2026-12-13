// One payment's sheet, and editing its category, type and note.
import { state, save } from "./store.js";
import { el, icon, button, iconButton, providerIcon, tags, categoryIcon, sheet } from "./dom.js";

const TYPES = [["EXPENSE", "Expense"], ["INCOME", "Income"], ["TRANSFER", "Transfer"]];
let open = null;

export function openDetail(key) {
  const { body, close } = sheet("Payment", () => (open = null));
  open = { key, body, close, showSource: false };
  updateDetail();
}

export const closeDetail = () => open?.close();

export function updateDetail() {
  if (!open) return;
  const record = find(open.key);
  if (!record) return open.close();
  const problem = el("p", { class: "error", role: "alert" });
  open.body.replaceChildren(
    ...[
      el("div", { class: "source" }, providerIcon(record.provider, record.providerName, 40), el("div", {}, el("p", { class: "strong" }, record.providerName), el("p", { class: "label" }, record.date))),
      el("p", { class: `hero ${record.tone}` }, record.amount),
      record.accounting && el("p", { class: "label" }, record.accounting),
      record.originalCharge && fact("Original charge", record.originalCharge),
      el("h2", {}, record.title),
      record.tags.length > 0 && el("p", { class: "tags" }, tags(record)),
      recordsSection(record),
      problem,
      record.type !== "TRANSFER" && categoryRow(record),
      record.records.length === 0 && typeChips(record, problem),
      editRow(icon("edit_note", "primary"), "Note", record.note ?? "Add note", () => editNote(record)),
      record.trip && tripCard(record.trip),
      record.items.length > 0 && itemsCard(record),
      record.details.length > 0 && card("Payment details", record.details.map((detail) => fact(detail.label, detail.value))),
      ...record.facts.map(([label, value]) => fact(label, value)),
      sourceDetails(record),
    ].filter(Boolean),
  );
}

const find = (key) => state.records.find((record) => record.key === key);

/** Saves one change with the sheet's controls off, and says so in `problem` if it fails. */
async function commit(container, problem, field, key, value) {
  const controls = [...container.querySelectorAll("button, input, textarea")].filter((control) => !control.disabled);
  for (const control of controls) control.disabled = true;
  problem.textContent = "";
  try {
    await save(field, key, value);
    return true;
  } catch (error) {
    problem.textContent = `Couldn’t save. ${error.message}`;
    return false;
  } finally {
    for (const control of controls) control.disabled = false;
  }
}

const fact = (label, value) => el("div", { class: "fact" }, label && el("p", { class: "label" }, label), el("p", {}, value));
const card = (title, ...content) => el("section", { class: "block" }, el("h3", {}, title), el("div", { class: "card" }, ...content));

function editRow(glyph, label, value, onclick, caption) {
  return el(
    "button",
    { type: "button", class: "edit-row", onclick },
    glyph,
    el("span", {}, el("span", { class: "label" }, label), el("span", {}, value), caption && el("span", { class: "label" }, caption)),
    icon("chevron_right", "chevron"),
  );
}

function categoryRow(record) {
  const name = record.category ?? "Uncategorized";
  const glyph = categoryIcon(name, state.categories.icons);
  glyph.style.color = "var(--primary)";
  return el(
    "div",
    {},
    editRow(glyph, "Category", name, () => pickCategory(record), record.caption),
    record.reason && el("p", { class: "reason" }, record.reason),
  );
}

function typeChips(record, problem) {
  const set = (value) => commit(open.body, problem, "type", record.key, value);
  return el(
    "div",
    { class: "types", role: "group", "aria-label": "Type" },
    TYPES.map(([type, label]) =>
      el("button", { type: "button", class: "chip", "aria-pressed": String(record.type === type), onclick: () => record.type !== type && set(type) }, label),
    ),
    record.typeOverridden && button("text", null, () => set(undefined), "Reset"),
  );
}

function recordsSection(record) {
  if (!record.records.length) return null;
  const line = (entry) =>
    el(
      "li",
      {},
      providerIcon(entry.provider, entry.providerName, 36),
      el("div", {}, el("p", { class: "label" }, entry.role), el("p", {}, entry.title), el("p", { class: "label" }, entry.when)),
      el("p", { class: entry.credit ? "amount income" : "amount" }, entry.amount),
    );
  return el(
    "section",
    { class: "block" },
    el("h3", {}, "Records"),
    record.explanation && el("p", { class: "label" }, record.explanation),
    el(
      "div",
      { class: "card" },
      el("ul", { class: "records" }, record.records.map(line)),
      record.net && el("div", { class: "net" }, el("p", {}, "Net"), el("p", { class: record.net.credit ? "amount income" : "amount" }, record.net.amount)),
    ),
  );
}

function tripCard({ tier, pickup, dropoff }) {
  const stop = (glyph, tone, label, place) => el("div", { class: "stop" }, icon(glyph, tone), el("div", {}, el("p", { class: "label" }, label), el("p", {}, place)));
  return card("Trip", tier && el("p", { class: "strong primary" }, tier), stop("my_location", "income", "Pick-up", pickup), stop("location_on", "expense", "Drop-off", dropoff));
}

function itemsCard(record) {
  return card(
    "Items",
    record.shop && el("p", { class: "strong" }, record.shop),
    record.items.map((item) =>
      el("div", { class: "item" }, el("div", {}, el("p", {}, item.name), item.qty && el("p", { class: "label" }, `Qty ${item.qty}`)), item.price && el("p", {}, item.price)),
    ),
    record.orderNote && el("div", { class: "stop" }, icon("shopping_bag"), el("div", {}, el("p", { class: "label" }, "Order Note"), el("p", {}, record.orderNote))),
  );
}

function sourceDetails(record) {
  if (!record.reference && !record.card) return null;
  const content = el("div", { hidden: !open.showSource }, record.reference && fact("Reference", record.reference), record.card && fact("Card", `•••• ${record.card}`));
  const toggle = button("text", null, () => {
    open.showSource = !open.showSource;
    content.hidden = !open.showSource;
    toggle.textContent = open.showSource ? "Hide source details" : "Source details";
    toggle.setAttribute("aria-expanded", String(open.showSource));
  }, open.showSource ? "Hide source details" : "Source details");
  toggle.setAttribute("aria-expanded", String(open.showSource));
  return el("div", {}, toggle, content);
}

function pickCategory(record) {
  const { dialog, body, close } = sheet("Category");
  const names = record.type === "INCOME" ? state.categories.income : state.categories.expense;
  const problem = el("p", { class: "error", role: "alert" });
  const list = el("ul", { class: "picker" });
  const choose = async (name) => (await commit(dialog, problem, "cat", record.key, name)) && close();
  const option = (name, label, glyph, selected) =>
    el("li", {}, el("button", { type: "button", class: "option", "aria-pressed": String(selected), onclick: () => choose(name) }, glyph, el("span", {}, label), selected && icon("check")));
  const search = el("input", { type: "text", placeholder: "Search categories", "aria-label": "Search categories", autocomplete: "off", oninput: () => draw() });
  const draw = () => {
    const query = search.value.trim();
    const lower = query.toLowerCase();
    list.replaceChildren(
      ...[
        query && !names.some((name) => name.toLowerCase() === lower) && option(query, `Use "${query}"`, icon("add"), false),
        ...names.filter((name) => name.toLowerCase().includes(lower)).map((name) => option(name, name, categoryIcon(name, state.categories.icons), name === record.category)),
      ].filter(Boolean),
    );
  };
  draw();
  body.append(el("div", { class: "sheet-head" }, iconButton("arrow_back", "Back", close), el("h2", {}, "Category")), search, problem, list);
}

function editNote(record) {
  const { dialog, body, close } = sheet("Note");
  const text = el("textarea", { rows: 4, value: record.note ?? "", "aria-label": "Personal note", placeholder: "Personal note" });
  const problem = el("p", { class: "error", role: "alert" });
  body.append(
    el("h2", {}, "Note"),
    text,
    el("p", { class: "label" }, "Notes add context. Your chosen category stays."),
    problem,
    el(
      "div",
      { class: "actions" },
      button("text start", null, () => ((text.value = ""), text.focus()), "Clear"),
      button("text", null, close, "Cancel"),
      button("filled", null, async () => (await commit(dialog, problem, "note", record.key, text.value)) && close(), "Save"),
    ),
  );
  text.focus();
}
