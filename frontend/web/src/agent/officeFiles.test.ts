import { expect, it } from "vitest";
import ExcelJS from "exceljs";
import { openOffice } from "./officeFiles";

async function fixture() {
  const book = new ExcelJS.Workbook(), sheet = book.addWorksheet("数据");
  sheet.getCell("A1").value = "原文"; sheet.getCell("A1").font = { bold: true };
  sheet.getCell("B1").value = { formula: "1+1", result: 2 };
  book.addWorksheet("保留").getCell("A1").value = "其他表";
  return openOffice(new Uint8Array(await book.xlsx.writeBuffer()).buffer, "demo.xlsx");
}
it("changes requested cells on the client, retains other sheets/style/formula and returns a real XLSX blob", async () => {
  const file = await fixture();
  expect(file.format).toBe("xlsx-cells");
  const next = await file.rewrite(JSON.stringify({ changes: [{ sheet: "数据", cell: "A1", value: "已修改" }, { sheet: "数据", cell: "C1", value: 42 }] }));
  const reopened = new ExcelJS.Workbook(); await reopened.xlsx.load(await next.blob.arrayBuffer());
  expect(reopened.getWorksheet("数据")!.getCell("A1").value).toBe("已修改");
  expect(reopened.getWorksheet("数据")!.getCell("A1").font.bold).toBe(true);
  expect(reopened.getWorksheet("数据")!.getCell("C1").value).toBe(42);
  expect(reopened.getWorksheet("数据")!.getCell("B1").formula).toBe("1+1");
  expect(reopened.getWorksheet("保留")!.getCell("A1").value).toBe("其他表");
});
it("validates the entire changes batch before mutating and rejects formulas and out-of-range targets", async () => {
  const file = await fixture();
  await expect(file.rewrite(JSON.stringify({ changes: [{ sheet: "数据", cell: "A1", value: "must not apply" }, { sheet: "数据", cell: "B1", value: "overwrite formula" }] }))).rejects.toThrow();
  await expect(file.rewrite(JSON.stringify({ changes: [{ sheet: "数据", cell: "ZZ1", value: 1 }] }))).rejects.toThrow();
  const next = await file.rewrite(JSON.stringify({ changes: [{ sheet: "数据", cell: "C1", value: 3 }] }));
  const reopened = new ExcelJS.Workbook(); await reopened.xlsx.load(await next.blob.arrayBuffer());
  expect(reopened.worksheets[0].getCell("A1").value).toBe("原文");
});
