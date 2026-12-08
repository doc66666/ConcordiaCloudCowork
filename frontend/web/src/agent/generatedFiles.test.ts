import { expect, it } from "vitest";
import { generateFile } from "./generatedFiles";
import { unzipSync } from "fflate";
it("creates code and arbitrary binary bytes without suffix restrictions or executing code", async () => {
  expect(await (await generateFile("hello.cpp", "int main() {}", "utf8")).text()).toBe("int main() {}");
  expect([...new Uint8Array(await (await generateFile("blob.custom", "AP8B", "base64")).arrayBuffer())]).toEqual([0,255,1]);
  await expect(generateFile("fake.docx", "not office", "utf8")).rejects.toThrow("FORMAT_MISMATCH");
  await expect(generateFile("bad.bin", "invalid!", "base64")).rejects.toThrow("INVALID_BASE64");
});
it("generates real Office packages locally", async () => {
  const docx = await generateFile("example.docx", "hello\nworld", "docx");
  const parts = unzipSync(new Uint8Array(await docx.arrayBuffer()));
  expect(new TextDecoder().decode(parts["word/document.xml"])).toContain("world");
  const xlsx = await generateFile("table.xlsx", JSON.stringify({ sheets: [{ name: "Data", rows: [["name", "value"], ["hello", 42]] }] }), "xlsx");
  expect(unzipSync(new Uint8Array(await xlsx.arrayBuffer()))["xl/workbook.xml"]).toBeTruthy();
});
