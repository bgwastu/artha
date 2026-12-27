// Small DOM helpers, and how a category, an amount or a payment looks everywhere.
import { PATHS } from "./icons.js";

/** `props` become listeners (`onclick`), properties, or attributes (`aria-*`, `data-*`, `role`). */
export function el(name, props = {}, ...children) {
  const node = document.createElement(name);
  for (const [key, value] of Object.entries(props)) {
    if (value === undefined || value === null || value === false) continue;
    if (key.startsWith("on")) node.addEventListener(key.slice(2), value);
    else if (key === "class") node.className = value;
    else if (key.includes("-") || key === "role" || key === "for") node.setAttribute(key, value);
    else node[key] = value;
  }
  node.append(...children.flat().filter((child) => child !== null && child !== undefined && child !== false));
  return node;
}

export function svg(name, attributes = {}, ...children) {
  const node = document.createElementNS("http://www.w3.org/2000/svg", name);
  for (const [key, value] of Object.entries(attributes)) node.setAttribute(key, value);
  node.append(...children);
  return node;
}

export const icon = (name, className = "") =>
  svg("svg", { class: `mi ${className}`.trim(), viewBox: "0 0 24 24", "aria-hidden": "true" }, svg("path", { d: PATHS[name] }));

/** A Material icon in the category's colour. CSSOM, because the page's policy forbids style attributes. */
export function categoryIcon(name, icons, className = "") {
  const node = icon(ICON_KEYS[icons[name] ?? DEFAULT_ICON_KEYS[name] ?? "default"] ?? "label", className);
  node.style.color = categoryColor(name);
  return node;
}

export function button(className, label, onclick, ...children) {
  return el("button", { type: "button", class: className, onclick, "aria-label": label }, ...children);
}

export const iconButton = (name, label, onclick, className = "") => {
  const node = button(`icon-button ${className}`.trim(), label, onclick, icon(name));
  node.title = label;
  return node;
};

export const providerIcon = (provider, name, size) =>
  el("img", { class: "provider", src: `/icons/${provider.toLowerCase()}.png`, alt: name, width: size, height: size });

/** Rupiah from minor units, as the app writes it. */
export const rupiah = (minor) => `Rp${Math.floor(Math.abs(minor) / 100).toLocaleString("id-ID")}`;
export const net = (minor) => `${minor > 0 ? "+" : minor < 0 ? "-" : ""}${rupiah(minor)}`;

/** `text` with every occurrence of `query` highlighted. */
export function marked(text, query) {
  if (!query) return [text];
  const parts = [];
  const lower = text.toLowerCase();
  const wanted = query.toLowerCase();
  let from = 0;
  for (let at; (at = lower.indexOf(wanted, from)) >= 0; from = at + wanted.length) {
    parts.push(text.slice(from, at), el("mark", {}, text.slice(at, at + wanted.length)));
  }
  parts.push(text.slice(from));
  return parts;
}

export const tags = (record) => record.tags.map(({ kind, label }) => el("span", { class: `tag ${kind.toLowerCase()}` }, label));

/** What a screen shows before the first load: a spinner, or that it failed and a way to try again. */
export function loading(what, failed, retry, detail) {
  if (failed) return el("div", { class: "feedback" }, el("h2", {}, `Couldn't load ${what}`), button("tonal", null, retry, "Retry"));
  return el("div", { class: "feedback", role: "status" }, icon("sync", "big spinning"), el("h2", {}, `Loading ${what}`), detail && el("p", {}, detail));
}

/** Draws a screen again. Redrawing, or switching a button off while saving, drops the keyboard focus; this puts it back. */
export function redraw(root, view, parts) {
  const focused = document.activeElement?.dataset.focus ?? view.focus;
  root.replaceChildren(...parts.filter(Boolean));
  if (!view.busy && focused && document.activeElement === document.body) {
    root.querySelector(`[data-focus="${CSS.escape(focused)}"]`)?.focus({ preventScroll: true });
    view.focus = null;
  } else view.focus = focused;
}

/** A control that `redraw` can give the focus back to. */
export function focusable(node, focus, disabled) {
  node.dataset.focus = focus;
  if (disabled) node.disabled = true;
  return node;
}

/** Why the last save failed, if it did. */
export const saveProblem = (message) => message && el("p", { class: "review error", role: "alert" }, message);

/** Saves with `view.busy` set. Returns false, and leaves the reason in `view.problem`, if it fails. */
export async function saving(view, update, change) {
  Object.assign(view, { busy: true, problem: "" });
  update();
  try {
    await change();
    return true;
  } catch (error) {
    view.problem = `Couldn’t save. ${error.message}`;
    return false;
  } finally {
    view.busy = false;
    update();
  }
}

/** A modal bottom sheet (a centred dialog on wide screens). Removed from the page once closed. */
export function sheet(label, onClose) {
  const body = el("div", { class: "sheet-body" });
  const dialog = el("dialog", { class: "sheet", "aria-label": label }, el("div", { class: "handle" }), body);
  dialog.addEventListener("click", (event) => event.target === dialog && dialog.close());
  dialog.addEventListener("close", () => {
    dialog.remove();
    onClose?.();
  });
  document.body.append(dialog);
  dialog.showModal();
  return { dialog, body, close: () => dialog.close() };
}

// The app's category colours (CategoryColors.kt).
const COLORS = {
  Groceries: "#2B8A64",
  "Dining Out": "#D96B27",
  "Tech & Subscriptions": "#5B5CE5",
  "Utilities & Bills": "#C98218",
  Transport: "#2575C0",
  "Medical & Health": "#D33A4E",
  "Shopping & Gear": "#0E8A8A",
  "Personal Care": "#B3527D",
  "Travel & Lodging": "#1D87A8",
  "Taxes & Admin": "#546E7A",
  "Investments & Transfers": "#1B8A5A",
  Others: "#6B7280",
  Uncategorized: "#9CA3AF",
  "Health & Fitness": "#D33A4E",
  "Shopping & Hardware": "#0E8A8A",
  "Clothing & Apparel": "#B3527D",
  "Taxes & Fees": "#546E7A",
  "Family & Social": "#D96B27",
  "Family & Gifts": "#D96B27",
  Cash: "#546E7A",
  "Cash & ATM": "#546E7A",
  Business: "#5B5CE5",
  "Food & Drink": "#D96B27",
  "Bills & Telco": "#C98218",
  "Entertainment & Games": "#5B5CE5",
};
const FALLBACK = ["#2B8A64", "#2575C0", "#D96B27", "#D33A4E", "#5B5CE5", "#B3527D", "#0E8A8A", "#C98218"];

export function categoryColor(name) {
  if (name.toLowerCase() === "others") return "#6B7280";
  if (Object.hasOwn(COLORS, name)) return COLORS[name];
  // Java's String.hashCode, so a custom category gets the same colour as on the phone.
  let hash = 0;
  for (let i = 0; i < name.length; i++) hash = (Math.imul(31, hash) + name.charCodeAt(i)) | 0;
  return FALLBACK[Math.abs(hash) % FALLBACK.length];
}

// The app's icon keys for each category, and the Material icon behind each key.
export const DEFAULT_ICON_KEYS = {
  Groceries: "shopping_cart",
  "Dining Out": "restaurant",
  "Tech & Subscriptions": "devices",
  "Utilities & Bills": "receipt",
  Transport: "car",
  "Medical & Health": "health",
  "Shopping & Gear": "shopping_bag",
  "Personal Care": "spa",
  "Travel & Lodging": "flight",
  "Taxes & Admin": "receipt",
  "Investments & Transfers": "trending_up",
  Uncategorized: "default",
  "Food & Drink": "restaurant",
  "Shopping & Hardware": "shopping_bag",
  "Clothing & Apparel": "clothing",
  "Health & Fitness": "fitness",
  "Family & Social": "gift",
  "Family & Gifts": "gift",
  "Bills & Telco": "receipt",
  Cash: "wallet",
  "Cash & ATM": "wallet",
  "Taxes & Fees": "receipt",
  "Entertainment & Games": "games",
  Salary: "payments",
  Business: "storefront",
  "Interest & Returns": "savings",
  Gifts: "redeem",
  Reimbursements: "undo",
  "Other Income": "paid",
};
export const ICON_KEYS = {
  default: "label",
  restaurant: "restaurant",
  coffee: "local_cafe",
  shopping_cart: "shopping_cart",
  shopping_bag: "shopping_bag",
  clothing: "checkroom",
  car: "directions_car",
  flight: "flight",
  home: "home",
  receipt: "receipt_long",
  devices: "devices",
  fitness: "fitness_center",
  health: "favorite",
  spa: "spa",
  gift: "card_giftcard",
  games: "sports_esports",
  movie: "movie",
  music: "music_note",
  pets: "pets",
  school: "school",
  work: "work",
  trending_up: "trending_up",
  wallet: "account_balance_wallet",
  build: "build",
  account_balance: "account_balance",
  savings: "savings",
  payments: "payments",
  atm: "local_atm",
  paid: "paid",
  percent: "percent",
  exchange: "currency_exchange",
  storefront: "storefront",
  sell: "sell",
  volunteer: "volunteer_activism",
  redeem: "redeem",
  handshake: "handshake",
  apartment: "apartment",
  undo: "undo",
  fuel: "local_gas_station",
  bus: "directions_bus",
  train: "train",
  motorbike: "two_wheeler",
  phone: "smartphone",
  wifi: "wifi",
  electricity: "bolt",
  water: "water_drop",
  hospital: "local_hospital",
  medication: "medication",
  child: "child_care",
  laundry: "local_laundry_service",
  hotel: "hotel",
  subscriptions: "subscriptions",
  cloud: "cloud",
  computer: "computer",
  haircut: "content_cut",
  art: "brush",
  book: "book",
  tools: "construction",
  furniture: "weekend",
  celebration: "celebration",
  cake: "cake",
  fastfood: "fastfood",
  bar: "local_bar",
  insurance: "security",
  legal: "gavel",
};
