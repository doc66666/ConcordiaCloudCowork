import Papa from "papaparse";
import type ExcelJS from "exceljs";
import type { JSONContent } from "@tiptap/react";
import { checkXlsxSize } from "../preview";

export const extension = (name: string) => name.split(".").at(-1)?.toLowerCase() ?? "";
export const MAX_ROWS = 500, MAX_COLS = 50;
export function decodeText(bytes: ArrayBuffer) {
  if (bytes.byteLength > 2 * 1024 * 1024) throw new Error("文本编辑限 2 MiB，请下载处理。");
  return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
}
export async function loadWorkbook(bytes: ArrayBuffer, csv: boolean): Promise<ExcelJS.Workbook> {
  const { default: Excel } = await import("exceljs");
  const book = new Excel.Workbook();
  if (csv) {
    const text = decodeText(bytes);
    const parsed = Papa.parse<string[]>(text, { delimiter: ",", skipEmptyLines: false });
    if (parsed.errors.length) throw new Error("CSV 格式有误：" + parsed.errors[0].message);
    const rows = parsed.data;
    // A final line ending is not a second empty record.
    if (/[\r\n]$/.test(text) && rows.length > 1 && rows.at(-1)?.length === 1 && rows.at(-1)?.[0] === "") rows.pop();
    if (rows.length > MAX_ROWS || rows.some(r => r.length > MAX_COLS)) throw new Error("表格编辑限 500 行 × 50 列，不会截断保存。");
    book.addWorksheet("Sheet1").addRows(rows);
  } else {
    if (bytes.byteLength > 5 * 1024 * 1024) throw new Error("XLSX 编辑限 5 MiB。");
    checkXlsxSize(bytes);
    await book.xlsx.load(bytes);
    if (book.worksheets.length > 10 || book.worksheets.some(s => s.rowCount > MAX_ROWS || s.columnCount > MAX_COLS))
      throw new Error("表格编辑限 10 张表、每表 500 行 × 50 列，不会截断保存。");
  }
  if (!book.worksheets.length) book.addWorksheet("Sheet1");
  return book;
}
export async function exportWorkbook(book: ExcelJS.Workbook, csv: boolean): Promise<Blob> {
  if (csv) {
    const sheet = book.worksheets[0], rows: string[][] = [];
    for (let r = 1; r <= Math.max(1, sheet.rowCount); r++) {
      const row: string[] = [];
      for (let c = 1; c <= Math.max(1, sheet.columnCount); c++) row.push(sheet.getCell(r, c).text);
      rows.push(row);
    }
    return new Blob(["\uFEFF", Papa.unparse(rows)], { type: "text/csv;charset=utf-8" });
  }
  const buffer = await book.xlsx.writeBuffer();
  return new Blob([new Uint8Array(buffer)], { type: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" });
}
export async function importDocx(bytes: ArrayBuffer): Promise<string> {
  if (bytes.byteLength > 5 * 1024 * 1024) throw new Error("DOCX 编辑限 5 MiB。");
  checkXlsxSize(bytes); // OOXML shares the ZIP container; reject oversized expansion.
  const [{ default: mammoth }, { default: DOMPurify }] = await Promise.all([import("mammoth"), import("dompurify")]);
  const result = await mammoth.convertToHtml({ arrayBuffer: bytes });
  return DOMPurify.sanitize(result.value, {
    ALLOWED_TAGS: ["p", "h1", "h2", "h3", "h4", "h5", "h6", "strong", "b", "em", "i", "u", "s", "br", "ul", "ol", "li", "table", "tbody", "thead", "tr", "td", "th", "blockquote", "pre", "code"],
    ALLOWED_ATTR: [],
  });
}
export async function exportDocx(json: JSONContent): Promise<Blob> {
  const d = await import("docx");
  function runs(node: JSONContent): InstanceType<typeof d.TextRun>[] {
    if (node.type === "text") return [new d.TextRun({ text: node.text ?? "", bold: node.marks?.some(m => m.type === "bold"), italics: node.marks?.some(m => m.type === "italic"), strike: node.marks?.some(m => m.type === "strike"), underline: node.marks?.some(m => m.type === "underline") ? {} : undefined })];
    if (node.type === "hardBreak") return [new d.TextRun({ break: 1 })];
    return (node.content ?? []).flatMap(runs);
  }
  type Block = InstanceType<typeof d.Paragraph> | InstanceType<typeof d.Table>;
  function blocks(nodes: JSONContent[], list?: "bullet" | "ordered", level = 0): Block[] {
    return nodes.flatMap((n): Block[] => {
      if (n.type === "bulletList" || n.type === "orderedList") return blocks(n.content ?? [], n.type === "bulletList" ? "bullet" : "ordered", list ? Math.min(level + 1, 8) : level);
      if (n.type === "listItem") return (n.content ?? []).flatMap((child, i) => blocks([child], i === 0 ? list : undefined, level));
      if (n.type === "blockquote") return blocks(n.content ?? []);
      if (n.type === "table") return [new d.Table({ rows: (n.content ?? []).map(row => new d.TableRow({ children: (row.content ?? []).map(cell => new d.TableCell({ children: blocks(cell.content ?? []).length ? blocks(cell.content ?? []) : [new d.Paragraph("")] })) })) })];
      const headings = [d.HeadingLevel.HEADING_1, d.HeadingLevel.HEADING_2, d.HeadingLevel.HEADING_3, d.HeadingLevel.HEADING_4, d.HeadingLevel.HEADING_5, d.HeadingLevel.HEADING_6];
      return [new d.Paragraph({ children: runs(n), heading: n.type === "heading" ? headings[(n.attrs?.level ?? 1) - 1] : undefined,
        bullet: list === "bullet" ? { level } : undefined, numbering: list === "ordered" ? { reference: "ordered", level } : undefined })];
    });
  }
  const doc = new d.Document({ numbering: { config: [{ reference: "ordered", levels: Array.from({ length: 9 }, (_, level) => ({ level, format: d.LevelFormat.DECIMAL, text: `%${level + 1}.`, alignment: d.AlignmentType.START })) }] }, sections: [{ children: blocks(json.content ?? []) }] });
  return d.Packer.toBlob(doc);
}
