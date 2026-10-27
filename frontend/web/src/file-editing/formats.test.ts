import { describe, expect, it } from "vitest";
import ExcelJS from "exceljs";
import { decodeText, exportWorkbook, loadWorkbook } from "./formats";

const bytes = (value: string) => new TextEncoder().encode(value).buffer;
describe("editable file round trips", () => {
  it("rejects invalid UTF-8 instead of silently corrupting a text file", () => {
    expect(() => decodeText(new Uint8Array([0xff, 0xfe]).buffer)).toThrow();
  });
  it("CSV preserves quotes, commas, newlines and leading zeros after editing", async () => {
    const book = await loadWorkbook(bytes('编号,备注\r\n001,"第一行\n第二行"\r\n002,"a,b"\r\n'), true);
    book.worksheets[0].getCell("B3").value = '改成"引号",内容';
    const result = await exportWorkbook(book, true);
    const reopened = await loadWorkbook(await result.arrayBuffer(), true);
    expect(reopened.worksheets[0].getCell("A2").value).toBe("001");
    expect(reopened.worksheets[0].getCell("B2").value).toBe("第一行\n第二行");
    expect(reopened.worksheets[0].getCell("B3").value).toBe('改成"引号",内容');
    expect(reopened.worksheets[0].rowCount).toBe(3);
  });
  it("XLSX changes one cell while retaining another sheet, formula, numeric type and basic style", async () => {
    const original = new ExcelJS.Workbook();
    const first = original.addWorksheet("数据"), other = original.addWorksheet("保留");
    first.getCell("A1").value = 7; first.getCell("A1").font = { bold: true };
    first.getCell("B1").value = { formula: "A1*2", result: 14 }; other.getCell("C3").value = "不变";
    const loaded = await loadWorkbook(new Uint8Array(await original.xlsx.writeBuffer()).buffer, false);
    loaded.worksheets[0].getCell("A1").value = 9;
    const reopened = await loadWorkbook(await (await exportWorkbook(loaded, false)).arrayBuffer(), false);
    expect(reopened.worksheets[0].getCell("A1").value).toBe(9);
    expect(reopened.worksheets[0].getCell("A1").font.bold).toBe(true);
    expect(reopened.worksheets[0].getCell("B1").formula).toBe("A1*2");
    expect(reopened.worksheets[1].getCell("C3").value).toBe("不变");
  });
  it("never silently truncates oversized CSV to the preview limits", async () => {
    await expect(loadWorkbook(bytes(Array.from({ length: 501 }, () => "x").join("\n")), true)).rejects.toThrow("不会截断保存");
    await expect(loadWorkbook(bytes('"unterminated'), true)).rejects.toThrow("CSV 格式有误");
  });
  it("preserves a quoted empty final record instead of treating it as a trailing newline", async () => {
    const book = await loadWorkbook(bytes('first\n""'), true);
    expect(book.worksheets[0].rowCount).toBe(2);
    expect(book.worksheets[0].getCell("A2").value).toBe("");
  });
});
