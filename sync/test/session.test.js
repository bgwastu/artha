import { test } from "node:test";
import assert from "node:assert/strict";
import { apply, back, current, skip, start, undo } from "../public/session.js";

test("the review moves as the app's does", () => {
  let session = apply(start(["a", "b", "c", "d"]), "Groceries", ["c", "c", "a", "x"]);
  assert.deepEqual(session.decisions, { a: "Groceries", c: "Groceries" });
  assert.equal(current(session), "b");

  const skipped = skip(session);
  assert.equal(current(skipped), "d", "a payment already decided is passed over");
  assert.equal(current(back(skipped)), "b");
  assert.equal(current(skip(skipped)), undefined);

  const { session: undone, reverted } = undo(session);
  assert.deepEqual(reverted, ["a", "c"]);
  assert.deepEqual(undone.decisions, {});
  assert.equal(current(undone), "a");
  assert.deepEqual(undo(skip(start(["a", "b"]))).reverted, [], "undoing a skip changes no label");
});
