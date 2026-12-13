import { test } from "node:test";
import assert from "node:assert/strict";
import { answer } from "../src/mcp.js";

const record = (key, day, category, minor) => ({
  key, day, time: "10:00", provider: "JAGO", title: key, minor, currency: "IDR", direction: "DEBIT",
  type: "EXPENSE", category, manual: true, note: null, tags: [], methods: ["QRIS"], search: key,
});
const load = () => ({ records: [record("kopi", "2026-12-02", "Dining Out", 2_500_000), record("kereta", "2026-11-30", "Transport", 800_000)] });
const modern = (method, params = {}) => [
  { jsonrpc: "2.0", id: 1, method, params: { ...params, _meta: { "io.modelcontextprotocol/protocolVersion": "2026-07-28", "io.modelcontextprotocol/clientCapabilities": {} } } },
  { version: "2026-07-28", method, name: params.name ?? null },
];
const tool = (args) => answer(...modern("tools/call", { name: "search_transactions", arguments: args }), load)[1].result;

test("searches with the list's filters", () => {
  const found = JSON.parse(tool({ month: "2026-12", category: "dining out", minAmount: 1000 }).content[0].text);
  assert.deepEqual(found.transactions.map((t) => [t.key, t.amount]), [["kopi", 25000]]);
  assert.equal(JSON.parse(tool({ sort: "amount_asc", limit: 1 }).content[0].text).hasMore, true);
  assert.equal(tool({ month: "December" }).isError, true);
  assert.equal(tool({ nope: 1 }).isError, true);
});

test("serves both protocol eras and refuses what they don't allow", () => {
  assert.equal(answer(...modern("server/discover"), load)[1].result.resultType, "complete");
  const [message, headers] = modern("tools/list");
  assert.equal(answer(message, { ...headers, method: "tools/call" }, load)[1].error.code, -32020);
  const old = answer({ jsonrpc: "2.0", id: 1, method: "initialize", params: { protocolVersion: "2025-06-18" } }, {}, load);
  assert.equal(old[1].result.protocolVersion, "2025-06-18");
  assert.deepEqual(answer({ jsonrpc: "2.0", method: "notifications/initialized" }, {}, load), [202, null]);
  assert.equal(answer(null, {}, load)[0], 400);
});

test("writes only what passes for every payment", () => {
  const saved = [];
  const data = () => ({
    ...load(),
    categories: { expense: ["Dining Out", "Transport"], income: ["Salary"], icons: { Salary: "atm" } },
    save(edits) {
      saved.push(...edits);
      return load().records;
    },
  });
  const run = (name, args) => answer(...modern("tools/call", { name, arguments: args }), data)[1].result;

  assert.equal(run("update_transactions", { keys: ["kopi", "kereta"], category: "transport", note: "" }).isError, false);
  assert.deepEqual(saved.splice(0), [["cat", "kopi", "Transport"], ["note", "kopi", ""], ["cat", "kereta", "Transport"], ["note", "kereta", ""]]);

  for (const args of [
    { keys: ["kopi", "nope"], note: "x" },
    { keys: ["kopi"], category: "Salary" },
    { keys: ["kopi"], type: "TRANSFER", category: "Transport" },
    { keys: ["kopi"] },
    { keys: [], note: "x" },
    { keys: "kopi", note: "x" },
  ]) assert.equal(run("update_transactions", args).isError, true, JSON.stringify(args));
  assert.equal(run("add_category", { name: " dining out ", type: "EXPENSE" }).isError, true);
  assert.equal(run("remove_category", { name: "Pets", type: "EXPENSE" }).isError, true);
  assert.deepEqual(saved, []);

  run("add_category", { name: " Pets ", type: "EXPENSE" });
  run("remove_category", { name: "salary", type: "INCOME" });
  assert.deepEqual(saved, [["expense", "Pets", "Pets"], ["income", "Salary", undefined], ["icon", "Salary", undefined]]);
});
