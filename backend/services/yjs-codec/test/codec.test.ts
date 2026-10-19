import { test } from "node:test";
import assert from "node:assert/strict";
import * as Y from "yjs";
import { CodecPool } from "../src/pool.js";

test("archive merge accepts 64 updates but rejects a 65th", async () => {
  const pool = new CodecPool(), doc = new Y.Doc(), updates: string[] = [];
  doc.on("update", u => updates.push(Buffer.from(u).toString("base64")));
  try {
    for (let i=0;i<64;i++) doc.getText("content").insert(i,"x");
    const merged = await pool.run({path:"/merge",body:{snapshot:"AAA=",updates}});
    assert.equal(merged.error, undefined);
    const view = await pool.run({path:"/materialize",body:{snapshot:merged.snapshot,updates:[]}});
    assert.equal(view.text, "x".repeat(64));
    const rejected = await pool.run({path:"/merge",body:{snapshot:"AAA=",updates:[...updates,updates[0]]}});
    assert.ok(rejected.error);
  } finally { doc.destroy(); pool.close(); }
});

test("codec merges concurrent edits and preserves unresolved dependencies", async () => {
  const pool = new CodecPool();
  const encode = (value: Uint8Array) => Buffer.from(value).toString("base64");
  try {
    const a = new Y.Doc(), b = new Y.Doc(), updates: Uint8Array[] = [];
    a.on("update", u => updates.push(u)); a.getText("content").insert(0, "Alpha"); a.getText("content").insert(5, "!");
    b.getText("content").insert(0, "Beta");
    // 先收到依赖于 Alpha 的 !，再合并 Alpha，验证快照没有丢掉 pending structures。
    const early = await pool.run({ path: "/merge", body: { snapshot: "AAA=", updates: [encode(updates[1])] } });
    const merged = await pool.run({ path: "/merge", body: { snapshot: early.snapshot, updates: [encode(updates[0]), encode(Y.encodeStateAsUpdate(b))] } });
    assert.equal(merged.error, undefined);
    const result = new Y.Doc(); Y.applyUpdate(result, Buffer.from(String(merged.snapshot), "base64"));
    assert.match(result.getText("content").toString(), /Alpha!/); assert.match(result.getText("content").toString(), /Beta/);
    const invalid = await pool.run({ path: "/validate", body: { update: "AQ==" } });
    assert.ok(invalid.error);
    const good = await pool.run({ path: "/validate", body: { update: encode(updates[0]) } });
    assert.equal(good.ok, true);
    a.destroy(); b.destroy(); result.destroy();
  } finally { pool.close(); }
});
