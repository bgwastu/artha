// The Transactions screen: type chips, search, filters and the days of payments.
import { state, pull } from "./store.js";
import { matches, totals, jakartaToday, presets, periodLabel, monthRange, snippet } from "./filter.js";
import { el, icon, iconButton, button, providerIcon, tags, marked, rupiah, net, sheet } from "./dom.js";
import { openDetail } from "./detail.js";

const TYPES = [[null, "All"], ["EXPENSE", "Expenses"], ["INCOME", "Income"], ["TRANSFER", "Transfers"]];
const METHODS = [["QRIS", "QRIS"], ["TRANSFER", "Transfer"], ["CARD", "Card"]];
const SOURCES = [["JAGO", "Bank Jago"], ["GOJEK", "Gojek"], ["SHOPEE", "Shopee"], ["GRAB", "Grab"]];
const blank = () => ({ method: null, provider: null, from: null, to: null });

/** `drill` is a category opened from Analysis; `search` is null unless searching. Each keeps its own filters. */
export const view = { type: null, filters: blank(), drill: null, search: null };

let root, results, refresh;

export function reset() {
  Object.assign(view, { type: null, filters: blank(), drill: null, search: null });
}

export function openCategory(label, categories, type, month) {
  const [from, to] = monthRange(month);
  view.drill = { label, categories, type, from, to };
  view.search = null;
}

export function render(into) {
  root = into;
  const searching = view.search;
  root.replaceChildren(
    ...[
      searching ? searchBar() : el("header", { class: "title" }, view.drill && el("a", { class: "icon-button", href: "#analysis", "aria-label": "Back to Analysis" }, icon("arrow_back")), el("h1", {}, "Transactions")),
      !searching && !view.drill && typeChips(),
      (results = el("div", { class: "results", onclick: openRow })),
      floating(),
    ].filter(Boolean),
  );
  update();
}

export function status() {
  if (!refresh) return;
  refresh.classList.toggle("spin", state.busy > 0);
  refresh.setAttribute("aria-label", state.busy ? "Syncing" : "Sync now");
}

/** The filters in force: the search screen's, a category drill-down's, or the list's. */
function scope() {
  if (view.search) return { ...view.search.filters, search: view.search.query.trim() };
  if (view.drill) return view.drill;
  return { ...view.filters, type: view.type };
}

export function update() {
  if (!state.loaded) return results.replaceChildren(waiting());
  const filters = scope();
  const list = state.records.filter((record) => matches(record, filters));
  const chips = activeFilters();
  results.replaceChildren(
    ...[
      chips.length > 0 && chipRow(chips),
      (chips.length > 0 || filters.search) && summaryCard(list, filters, chips),
      view.search && el("p", { class: "count", role: "status" }, `${list.length} ${list.length === 1 ? "result" : "results"}`),
      ...(list.length ? days(list, filters.search) : [empty(chips.length > 0 || view.type || filters.search)]),
    ].filter(Boolean),
  );
}

function waiting() {
  if (state.error) {
    return el("div", { class: "feedback" }, el("h2", {}, "Couldn't load transactions"), button("tonal", null, pull, "Retry"));
  }
  return el("div", { class: "feedback", role: "status" }, icon("sync", "big spinning"), el("h2", {}, "Loading transactions"), el("p", {}, "Decrypting your payments in this browser"));
}

function typeChips() {
  return el(
    "div",
    { class: "types", role: "group", "aria-label": "Type" },
    TYPES.map(([type, label]) =>
      el("button", {
        type: "button",
        class: "chip",
        "aria-pressed": String(view.type === type),
        onclick: (event) => {
          view.type = type;
          for (const chip of event.target.parentElement.children) chip.setAttribute("aria-pressed", String(chip === event.target));
          scrollTo(0, 0);
          update();
        },
      }, label),
    ),
  );
}

function searchBar() {
  const input = el("input", {
    type: "text",
    value: view.search.query,
    placeholder: "Search payments",
    "aria-label": "Search payments",
    autocomplete: "off",
    enterKeyHint: "search",
    oninput: () => {
      view.search.query = input.value;
      clear.hidden = !input.value;
      scrollTo(0, 0);
      update();
    },
  });
  const clear = iconButton("close", "Clear search", () => {
    input.value = "";
    input.dispatchEvent(new Event("input"));
    input.focus();
  });
  clear.hidden = !view.search.query;
  return el(
    "div",
    { class: "searchbar", role: "search", onkeydown: (event) => event.key === "Escape" && closeSearch() },
    iconButton("arrow_back", "Back", closeSearch),
    input,
    clear,
    iconButton("filter_list", "Filter", filterSheet, Object.values(view.search.filters).some(Boolean) ? "active" : ""),
  );
}

function openSearch() {
  view.search = { query: "", filters: blank() };
  render(root);
  scrollTo(0, 0);
  root.querySelector(".searchbar input").focus();
}

function closeSearch() {
  view.search = null;
  render(root);
  scrollTo(0, 0);
}

function floating() {
  refresh = iconButton("sync", "Sync now", pull);
  status();
  if (view.search) return null;
  const filtered = view.drill || Object.values(view.filters).some(Boolean);
  return el(
    "div",
    { class: "floating" },
    el("div", { class: "toolbar" }, refresh, iconButton("filter_list", "Filter", filterSheet, filtered ? "active" : "")),
    button("fab", "Search", openSearch, icon("search")),
  );
}

/** Each filter in force, with how to remove it. */
function activeFilters() {
  const filters = scope();
  const chips = [];
  const drop = (change) => () => {
    change();
    render(root);
  };
  if (view.drill && !view.search) {
    if (view.drill.categories) chips.push({ label: view.drill.label, remove: drop(() => Object.assign(view.drill, { categories: null, type: null })) });
  }
  const own = view.search ? view.search.filters : view.drill ?? view.filters;
  if (filters.method) chips.push({ label: METHODS.find(([key]) => key === filters.method)[1], remove: drop(() => (own.method = null)) });
  if (filters.provider) chips.push({ label: SOURCES.find(([key]) => key === filters.provider)[1], remove: drop(() => (own.provider = null)) });
  if (filters.from || filters.to) {
    chips.push({ label: periodLabel(filters.from, filters.to, jakartaToday()), remove: drop(() => Object.assign(own, { from: null, to: null })) });
  }
  return chips;
}

function clearAll() {
  if (view.search) view.search.filters = blank();
  else {
    view.drill = null;
    view.filters = blank();
  }
  render(root);
}

function chipRow(chips) {
  return el(
    "div",
    { class: "active-filters" },
    chips.map(({ label, remove }) => button("chip input", `Remove ${label} filter`, remove, label, icon("close"))),
    button("text", null, clearAll, "Clear all"),
  );
}

function totalsCard({ income, expense }, heading) {
  const difference = income - expense;
  const figure = (label, value, tone) => el("div", {}, el("p", { class: "label" }, label), el("p", { class: `figure ${tone}` }, rupiah(value)));
  return el(
    "div",
    { class: "card summary" },
    heading && el("p", { class: "heading" }, heading),
    el("div", {}, el("p", { class: "label" }, "Difference"), el("p", { class: `difference ${difference > 0 ? "income" : difference < 0 ? "expense" : ""}` }, net(difference))),
    el("div", { class: "figures" }, figure("Income", income, "income"), figure("Expenses", expense, "expense")),
  );
}

function summaryCard(list, filters, chips) {
  const sum = totals(list);
  const range = filters.from || filters.to;
  const label = range
    ? periodLabel(filters.from, filters.to, jakartaToday())
    : [filters.search && `"${filters.search}"`, ...chips.map((chip) => chip.label)].filter(Boolean).join(", ");
  return totalsCard(sum, `${label}, ${sum.count} ${sum.count === 1 ? "payment" : "payments"}`);
}

function days(list, query) {
  const groups = [];
  for (const record of list) {
    if (groups.at(-1)?.[0].day !== record.day) groups.push([]);
    groups.at(-1).push(record);
  }
  return groups.map((group) =>
    el(
      "section",
      { class: "day" },
      el("h2", {}, el("button", { type: "button", title: "Show day totals", onclick: () => daySheet(group) }, group[0].dayLabel)),
      el("ul", { class: "rows" }, group.map((record) => el("li", {}, row(record, query)))),
    ),
  );
}

function row(record, query) {
  const found = query && snippet(record, query);
  return el(
    "button",
    { type: "button", class: record.amount.length > 16 ? "row stacked" : "row", "data-key": record.key },
    providerIcon(record.provider, record.providerName, 36),
    el(
      "span",
      { class: "body" },
      el("span", { class: "line" }, el("span", { class: "name" }, marked(record.title, query)), tags(record)),
      el("span", { class: "meta" }, el("span", {}, record.time), !record.moved && record.category && el("span", {}, marked(record.category, query))),
      record.note && el("span", { class: "meta" }, marked(record.note, query)),
      found && el("span", { class: "meta snippet" }, marked(found, query)),
    ),
    el("span", { class: `amount ${record.tone}` }, marked(record.amount, query)),
  );
}

function openRow(event) {
  const key = event.target.closest("[data-key]")?.dataset.key;
  if (key) openDetail(key);
}

function empty(filtered) {
  return el(
    "div",
    { class: "feedback" },
    icon(filtered ? "filter_list" : "receipt_long", "big"),
    el("h2", {}, filtered ? "No matching transactions" : "No saved payments"),
    el("p", {}, filtered ? "Try adjusting or clearing your filters to see more results." : "Your transactions will appear here once your bank accounts and e-wallets sync."),
    filtered && button("tonal", null, () => {
      view.type = null;
      if (view.search) view.search.query = "";
      clearAll();
    }, "Clear filters"),
  );
}

/** A day's totals, with shortcuts to show only that day or its month. */
function daySheet(group) {
  const { day, dayLabel } = group[0];
  const month = monthRange(day.slice(0, 7));
  const current = scope();
  const { body, close } = sheet(dayLabel);
  const only = (from, to) => () => {
    Object.assign(view.search ? view.search.filters : view.drill ?? view.filters, { from, to });
    close();
    render(root);
    scrollTo(0, 0);
  };
  const monthName = new Date(`${month[0]}T00:00:00Z`).toLocaleDateString("en-US", { month: "long", timeZone: "UTC" });
  const sum = totals(group);
  const onlyDay = button("tonal", null, only(day, day), "Only this day");
  onlyDay.disabled = current.from === day && current.to === day;
  const onlyMonth = button("outlined", null, only(...month), monthName);
  onlyMonth.disabled = current.from === month[0] && current.to === month[1];
  body.append(el("h2", {}, dayLabel), totalsCard(sum), el("div", { class: "split" }, onlyDay, onlyMonth));
}

function filterSheet() {
  const filters = scope();
  const today = jakartaToday();
  const ranges = presets(today);
  const chosen = !filters.from && !filters.to
    ? "all"
    : Object.keys(ranges).find((name) => ranges[name][0] === filters.from && ranges[name][1] === filters.to) ?? "custom";
  const { body, close } = sheet("Filters");

  const group = (legend, name, options, selected) =>
    el(
      "fieldset",
      {},
      el("legend", {}, legend),
      options.map(([value, label]) =>
        el("label", { class: "choice" }, el("input", { type: "radio", name, value, checked: value === selected }), el("span", {}, label)),
      ),
    );
  const from = el("input", { type: "date", name: "from", value: filters.from ?? "", max: today });
  const to = el("input", { type: "date", name: "to", value: filters.to ?? "", max: today });
  const custom = el("div", { class: "split", hidden: chosen !== "custom" }, el("label", { class: "field" }, "From", from), el("label", { class: "field" }, "To", to));

  const form = el(
    "form",
    {
      method: "dialog",
      onchange: () => (custom.hidden = form.elements.dates.value !== "custom"),
      onsubmit: (event) => {
        event.preventDefault();
        const dates = form.elements.dates.value;
        let [first, last] = dates === "custom" ? [from.value || null, to.value || null] : ranges[dates] ?? [null, null];
        if (first && last && first > last) [first, last] = [last, first];
        const next = { method: form.elements.method.value || null, provider: form.elements.source.value || null, from: first, to: last };
        if (view.search) view.search.filters = next;
        else {
          view.drill = null;
          view.filters = next;
        }
        close();
        render(root);
        scrollTo(0, 0);
      },
    },
    el("div", { class: "sheet-head" }, el("h2", {}, "Filters"), button("text", null, () => {
      form.elements.method.value = "";
      form.elements.source.value = "";
      form.elements.dates.value = "all";
      custom.hidden = true;
    }, "Reset")),
    group("Method", "method", [["", "All"], ...METHODS], filters.method ?? ""),
    group("Source", "source", [["", "All"], ...SOURCES], filters.provider ?? ""),
    group("Dates", "dates", [["all", "All time"], ...Object.keys(ranges).map((name) => [name, name]), ["custom", "Custom dates"]], chosen),
    custom,
    el("div", { class: "actions" }, button("text", null, close, "Cancel"), el("button", { type: "submit", class: "filled" }, "Apply")),
  );
  body.append(form);
}
