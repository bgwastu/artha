import { test } from "node:test";
import assert from "node:assert/strict";
import { addMonths, monthRange, periodLabel, presets, snippet, totals } from "../public/filter.js";

test("dates are cut as the app cuts them", () => {
  assert.deepEqual(monthRange("2028-02"), ["2028-02-01", "2028-02-29"]);
  assert.equal(addMonths("2026-01", -1), "2025-12");
  assert.deepEqual(presets("2026-03-05")["Last month"], ["2026-02-01", "2026-02-28"]);
  assert.deepEqual(presets("2026-03-05")["Last 30 days"], ["2026-02-04", "2026-03-05"]);
  assert.equal(periodLabel("2026-03-01", "2026-03-05", "2026-03-05"), "This month");
  assert.equal(periodLabel("2026-03-02", "2026-03-02", "2026-03-05"), "2 Mar 2026");
});

test("totals count what counts, and only add rupiah", () => {
  const sum = totals([
    { expense: true, currency: "IDR", minor: 500 },
    { income: true, currency: "IDR", minor: 200 },
    { expense: true, currency: "USD", minor: 900 },
    { currency: "IDR", minor: 700 },
  ]);
  assert.deepEqual(sum, { income: 200, expense: 500, count: 3 });
});

test("a search result shows why it matched", () => {
  const record = { title: "Kopi Tuku", category: "Dining Out", note: null, search: "Kopi Tuku\nDining Out\nRp25.000\nJalan Cipete" };
  assert.equal(snippet(record, "cipete"), "Jalan Cipete");
  assert.equal(snippet(record, "kopi"), undefined);
});
