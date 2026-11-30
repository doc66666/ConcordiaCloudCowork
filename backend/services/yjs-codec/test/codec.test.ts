import { test } from "node:test";
import assert from "node:assert/strict";
import * as Y from "yjs";
import { CodecPool } from "../src/pool.js";

test("two snapshots merge through a separate bounded endpoint without relaxing client update size",async()=>{
  const pool=new CodecPool(),base=new Y.Doc(),tail=new Y.Doc();
  try {
    base.getText("content").insert(0,"base");
    const snapshot=Buffer.from(Y.encodeStateAsUpdate(base)).toString("base64");
    tail.getText("content").insert(0,"x".repeat(2*1024*1024));
    const delta=Buffer.from(Y.encodeStateAsUpdate(tail)).toString("base64");
    const result=await pool.run({path:"/merge-snapshots",body:{snapshot,delta}});
    assert.equal(result.error,undefined);
    const view=await pool.run({path:"/materialize",body:{snapshot:result.snapshot,updates:[]}});
    assert.equal(String(view.text).length,2*1024*1024+4);
    assert.ok(String(view.text).includes("base"));
    assert.ok((await pool.run({path:"/validate",body:{update:delta}})).error);
    assert.ok((await pool.run({path:"/merge-snapshots",body:{snapshot,delta:"AQ=="}})).error);
  } finally {base.destroy();tail.destroy();pool.close();}
});

test("legal 4 MiB snapshots survive strict base64 validation without regexp stack exhaustion", async () => {
  const pool=new CodecPool(),doc=new Y.Doc();
  try {
    const text="x".repeat(4*1024*1024);
    doc.getText("content").insert(0,text);
    const snapshot=Buffer.from(Y.encodeStateAsUpdate(doc)).toString("base64");
    const merged=await pool.run({path:"/merge",body:{snapshot,updates:[]}});
    assert.equal(merged.error,undefined);
    const view=await pool.run({path:"/materialize",body:{snapshot:merged.snapshot,updates:[]}});
    assert.equal(view.text,text);
    // A valid large snapshot is still too large as one client update (1 MiB limit).
    assert.ok((await pool.run({path:"/validate",body:{update:snapshot}})).error);
  } finally {doc.destroy();pool.close();}
});

test("base64 shape and the 8 MiB snapshot budget remain enforced", async () => {
  const pool=new CodecPool();
  try {
    for(const invalid of ["", "AAA", "AAA=\n", "=AAA", "A===", "AA=A", "AA-_", "AAAA====", "ＡAA="])
      assert.ok((await pool.run({path:"/validate",body:{update:invalid}})).error,invalid);
    assert.ok((await pool.run({path:"/merge",body:{snapshot:"A".repeat(Math.ceil(8*1024*1024/3)*4+4),updates:[]}})).error);
    assert.equal((await pool.run({path:"/validate",body:{update:"AAA="}})).ok,true);
  } finally {pool.close();}
});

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
