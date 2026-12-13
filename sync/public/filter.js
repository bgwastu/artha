// The list's filters, dates and totals. `matches` is shared by the web page and MCP.
// Days are "yyyy-MM-dd" in Jakarta.
export function matches(record, { provider, direction, method, type, from, to, categories, search }) {
  return (
    (!provider || record.provider === provider) &&
    (!direction || record.direction === direction) &&
    (!method || record.methods.includes(method)) &&
    (!type || record.type === type) &&
    (!from || record.day >= from) &&
    (!to || record.day <= to) &&
    (!categories || categories.includes(record.category ?? "Uncategorized")) &&
    (!search || record.search.toLowerCase().includes(search.trim().toLowerCase()))
  );
}

/** Income and expense of the listed payments, as the app's summary card counts them. */
export function totals(records) {
  const sum = { income: 0, expense: 0, count: 0 };
  for (const record of records) {
    if (!record.expense && !record.income) continue;
    sum.count++;
    if (record.currency === "IDR") sum[record.expense ? "expense" : "income"] += record.minor;
  }
  return sum;
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

export const shortDate = (day) => `${Number(day.slice(8))} ${MONTHS[Number(day.slice(5, 7)) - 1]} ${day.slice(0, 4)}`;

export const jakartaToday = (now = new Date()) => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Jakarta" }).format(now);

const addDays = (day, days) => new Date(Date.parse(`${day}T00:00:00Z`) + days * 86_400_000).toISOString().slice(0, 10);

/** First and last day of a "yyyy-MM" month. */
export function monthRange(month) {
  const [year, number] = month.split("-").map(Number);
  return [`${month}-01`, new Date(Date.UTC(year, number, 0)).toISOString().slice(0, 10)];
}

export const addMonths = (month, months) => {
  const [year, number] = month.split("-").map(Number);
  return new Date(Date.UTC(year, number - 1 + months, 1)).toISOString().slice(0, 7);
};

/** The date choices of the filter sheet, as [from, to]. */
export function presets(today) {
  const first = `${today.slice(0, 8)}01`;
  const lastMonthEnd = addDays(first, -1);
  return {
    "This month": [first, today],
    "Last month": [`${lastMonthEnd.slice(0, 8)}01`, lastMonthEnd],
    "Last 30 days": [addDays(today, -29), today],
  };
}

export function periodLabel(from, to, today) {
  const preset = Object.entries(presets(today)).find(([, [first, last]]) => first === from && last === to);
  if (preset) return preset[0];
  return from && to && from !== to ? `${shortDate(from)} to ${shortDate(to)}` : shortDate(from || to);
}

/** The first searchable value holding the query that the row doesn't already show. */
export function snippet(record, query) {
  const wanted = query.toLowerCase();
  const title = record.title.toLowerCase();
  return record.search.split("\n").find((line) => {
    const lower = line.toLowerCase();
    return lower.includes(wanted) && !title.includes(lower) && !lower.includes(title) && line !== record.category && line !== record.note && !/^-?Rp/.test(line);
  });
}
