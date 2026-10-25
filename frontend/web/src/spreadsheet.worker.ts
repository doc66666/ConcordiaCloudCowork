import ExcelJS from "exceljs";
import { checkXlsxSize, type SheetPreview } from "./preview";
self.onmessage = async (event: MessageEvent<ArrayBuffer>) => {
  try {
    checkXlsxSize(event.data);
    const book = new ExcelJS.Workbook();
    await book.xlsx.load(event.data);
    const sheets: SheetPreview[] = book.worksheets.slice(0, 10).map((sheet) => {
      const rows: string[][] = [];
      for (let r = 1; r <= Math.min(sheet.rowCount, 500); r++) {
        const row: string[] = [];
        for (let c = 1; c <= Math.min(sheet.columnCount, 50); c++)
          row.push(sheet.getCell(r, c).text.slice(0, 4000));
        rows.push(row);
      }
      return { name: sheet.name, rows };
    });
    self.postMessage({ sheets });
  } catch (error) {
    self.postMessage({
      error:
        error instanceof Error ? error.message : "表格无法预览，请下载查看。",
    });
  }
};
