import { it, expect } from "vitest";
import { parseCsv, checkXlsxSize } from "./preview";
it("keeps quoted commas/newlines and does not interpret formulas or markup", () => {
  expect(
    parseCsv('name,value\r\n"a,b","line1\nline2"\r\n"<script>","=1+1"'),
  ).toEqual([
    ["name", "value"],
    ["a,b", "line1\nline2"],
    ["<script>", "=1+1"],
  ]);
});
it("caps displayed rows/columns", () => {
  const rows = parseCsv(
    Array(600).fill(Array(60).fill("x").join(",")).join("\n"),
  );
  expect(rows).toHaveLength(500);
  expect(rows[0]).toHaveLength(50);
});
it("rejects invalid archives and excessive uncompressed size before parsing", () => {
  expect(() => checkXlsxSize(new ArrayBuffer(5))).toThrow();
  const bytes = new ArrayBuffer(68),
    v = new DataView(bytes);
  v.setUint32(0, 0x02014b50, true);
  v.setUint32(24, 33 * 1024 * 1024, true);
  v.setUint32(46, 0x06054b50, true);
  v.setUint16(56, 1, true);
  expect(() => checkXlsxSize(bytes)).toThrow(/32 MiB/);
});
