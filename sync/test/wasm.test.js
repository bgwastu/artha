import { test } from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { Client, initSync } from "../public/pkg/artha_wasm.js";

test("the built Rust core loads and opens a sync key", async () => {
  initSync({ module: await readFile(new URL("../public/pkg/artha_wasm_bg.wasm", import.meta.url)) });
  const key = Buffer.from([...Array(32).keys()]).toString("base64url");
  assert.equal(new Client(key, "device").token(), "device");
  assert.throws(() => new Client("not a key", "device"));
});
