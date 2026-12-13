// The Analysis screen: a month's expenses or income by category, as a donut and a list.
import { state, month, review } from "./store.js";
import { jakartaToday, addMonths } from "./filter.js";
import { el, svg, icon, button, iconButton, categoryIcon, categoryColor } from "./dom.js";
import { openCategory } from "./list.js";
import { openReview } from "./review.js";

const HEIGHT = 300;
const view = { month: null, type: "EXPENSE", selected: null };
let root, data, watcher;

export function reset() {
  Object.assign(view, { month: null, type: "EXPENSE", selected: null });
}

export function render(into) {
  root = into;
  update();
}

export function update() {
  const current = jakartaToday().slice(0, 7);
  view.month ??= current;
  const header = el("header", { class: "title" }, el("h1", {}, "Analysis"));
  if (!state.loaded) return root.replaceChildren(header, el("div", { class: "feedback", role: "status" }, icon("sync", "big spinning"), el("h2", {}, "Loading transactions")));
  data = month(view.month, view.type);
  if (!data.slices.some((slice) => slice.name === view.selected)) view.selected = null;

  const go = (months) => () => {
    view.month = addMonths(view.month, months);
    view.selected = null;
    update();
  };
  const previous = iconButton("chevron_left", "Previous month", go(-1));
  const next = iconButton("chevron_right", "Next month", go(1));
  next.disabled = view.month >= current;
  const type = (kind, label) =>
    el("button", { type: "button", "aria-pressed": String(view.type === kind), onclick: () => ((view.type = kind), (view.selected = null), update()) }, label);
  const chart = el("div", { class: "chart" });

  root.replaceChildren(
    header,
    el("div", { class: "month" }, previous, el("h2", { role: "status" }, data.title), next),
    el("div", { class: "segmented", role: "group", "aria-label": "Show" }, type("EXPENSE", "Expenses"), type("INCOME", "Income")),
    chart,
    reviewSection(),
    categories(current),
  );
  // Labels are placed in pixels, so the chart is drawn again when its width changes.
  watcher?.disconnect();
  let width = 0;
  watcher = new ResizeObserver(() => {
    if (chart.clientWidth === width) return;
    width = chart.clientWidth;
    draw(chart, width, current);
  });
  watcher.observe(chart);
}

function reviewSection() {
  const waiting = review(view.month).length;
  const go = (mode) => () => {
    openReview(view.month, mode);
    location.hash = "#review";
  };
  return el(
    "section",
    { class: "ai" },
    el("h3", {}, "AI categorization"),
    waiting > 0 && el("p", { class: "label" }, `${waiting} to review`),
    el("div", { class: "ai-actions" }, waiting > 0 && button("filled", null, go("one"), "Review"), button("outlined", null, go("month"), "Review month")),
  );
}

function categories(current) {
  if (!data.slices.length) {
    return el("p", { class: "feedback" }, view.type === "INCOME" ? "No income to break down" : "Nothing to break down yet");
  }
  return el(
    "section",
    { class: "categories" },
    el("h3", {}, "Categories"),
    el(
      "ul",
      {},
      data.slices.map((slice) => {
        const glyph = categoryIcon(slice.name, state.categories.icons);
        return el(
          "li",
          {},
          el(
            "button",
            {
              type: "button",
              class: "option",
              "aria-pressed": String(slice.name === view.selected),
              title: slice.name === view.selected ? "Show these payments" : "Select",
              onclick: () => {
                if (view.selected !== slice.name) return select(slice.name);
                openCategory(slice.name, slice.categories, view.type, view.month);
                location.hash = "#transactions";
              },
            },
            glyph,
            el("span", {}, slice.name),
            el("span", { class: "label" }, `${slice.percent}%`),
            el("span", { class: "strong" }, slice.amount),
          ),
        );
      }),
    ),
  );
}

function select(name) {
  view.selected = view.selected === name ? null : name;
  const scroll = scrollY;
  update();
  scrollTo(0, scroll);
}

/** The month's total in the middle, or the selected category. */
function hole(current, radius) {
  const slice = data.slices.find((entry) => entry.name === view.selected);
  const fit = (text, size) => {
    const node = el("strong", {}, text);
    node.style.fontSize = `${Math.min(size, (radius * 1.8) / (text.length * 0.6))}px`;
    return node;
  };
  if (slice) {
    return [categoryIcon(slice.name, state.categories.icons), el("span", { class: "clamp" }, slice.name), el("span", {}, `${slice.percent}%`), fit(slice.amount, 14)];
  }
  const what = view.type === "INCOME" ? "Income" : "Spending";
  const caption = !data.slices.length
    ? view.type === "INCOME" ? "No income this month" : "No confirmed spending this month"
    : data.delta !== null && `${Math.trunc(Math.abs(data.delta))}% ${data.delta < 0 ? "less" : "more"}`;
  return [el("span", {}, view.month === current ? `${what} to date` : what), fit(data.total, 18), caption && el("span", {}, caption)].filter(Boolean);
}

function draw(chart, width, current) {
  const [cx, cy] = [width / 2, HEIGHT / 2];
  const outer = Math.max(64, Math.min(95, width * 0.25));
  const inner = outer * 0.62;
  const point = (radius, angle) => [cx + radius * Math.sin(angle), cy - radius * Math.cos(angle)];
  const total = data.slices.reduce((sum, slice) => sum + slice.minor, 0);
  const gap = data.slices.length > 1 ? 0.04 : 0;
  const paths = [];
  const labels = [];
  let from = 0;
  for (const slice of data.slices) {
    const sweep = (slice.minor / total) * 2 * Math.PI;
    const start = from + gap / 2;
    const end = start + Math.min(Math.max(sweep - gap, 0.01), 2 * Math.PI - 0.001);
    const large = end - start > Math.PI ? 1 : 0;
    const color = slice.other ? categoryColor("Others") : categoryColor(slice.name);
    const path = svg(
      "path",
      {
        d: `M${point(outer, start)} A${outer} ${outer} 0 ${large} 1 ${point(outer, end)} L${point(inner, end)} A${inner} ${inner} 0 ${large} 0 ${point(inner, start)}Z`,
        fill: color,
        class: view.selected && view.selected !== slice.name ? "dim" : "",
      },
      svg("title", {}, `${slice.name}, ${slice.percent}%, ${slice.amount}`),
    );
    path.addEventListener("click", () => select(slice.name));
    paths.push(path);
    if (slice.percent >= 4 || slice.name === view.selected) labels.push({ slice, color, angle: from + sweep / 2 });
    from += sweep;
  }

  // Each label sits outward on its slice's side; those that would overlap are pushed down the ring.
  const reach = outer + 18;
  for (const label of labels) {
    label.side = Math.sin(label.angle) >= 0 ? 1 : -1;
    label.y = point(reach, label.angle)[1];
  }
  for (const side of [1, -1]) {
    const column = labels.filter((label) => label.side === side).sort((a, b) => a.y - b.y);
    column.forEach((label, i) => (label.y = Math.max(label.y, i ? column[i - 1].y + 30 : 18)));
    for (let i = column.length - 1, limit = HEIGHT - 18; i >= 0; i--, limit -= 30) column[i].y = Math.min(column[i].y, limit);
  }
  const marks = labels.flatMap(({ slice, color, angle, side, y }) => {
    const x = cx + side * Math.max(18, Math.sqrt(Math.max(0, reach ** 2 - (y - cy) ** 2)));
    const anchor = side > 0 ? "start" : "end";
    const letters = Math.max(4, Math.floor((side > 0 ? width - x : x) / 6));
    const name = slice.name.length > letters ? `${slice.name.slice(0, letters - 1).trim()}…` : slice.name;
    return [
      svg("polyline", { points: `${point(outer + 2, angle)} ${x - side * 3},${y}`, stroke: color, fill: "none" }),
      svg("text", { x, y: y - 1, "text-anchor": anchor }, name),
      svg("text", { x, y: y + 12, "text-anchor": anchor, class: "percent" }, `${slice.percent}%`),
    ];
  });

  const empty = !data.slices.length && svg("circle", { cx, cy, r: (outer + inner) / 2, class: "track", "stroke-width": outer - inner });
  const center = el("div", { class: "hole" }, hole(current, inner));
  center.style.setProperty("--hole", `${inner * 1.9}px`);
  chart.replaceChildren(
    svg("svg", { viewBox: `0 0 ${width} ${HEIGHT}`, width, height: HEIGHT, role: "img", "aria-label": `${data.title} by category, listed below` }, ...[empty, ...paths, ...marks].filter(Boolean)),
    center,
  );
}
