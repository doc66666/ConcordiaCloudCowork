import type ExcelJS from "exceljs";
import { exportDocx, exportWorkbook, importDocx, loadWorkbook } from "../file-editing/formats";

export interface OfficeFile {
  format: "docx-html" | "xlsx-cells";
  text: string;
  instructions: string;
  rewrite: (content: string) => Promise<{ text: string; blob: Blob }>;
}

// File conversion only: no editor instance, DOM clicks or server-side Agent process.
export async function openOffice(bytes: ArrayBuffer, name: string): Promise<OfficeFile> {
  if (/\.docx$/i.test(name)) {
    const text = await importDocx(bytes);
    return { format: "docx-html", text,
      instructions: "write_file传完整基础HTML正文，支持段落、标题、加粗、列表、简单表格。然后save_file。按基础文档重建，不保留图片、页眉页脚、批注和复杂排版；原文件可在面板下载备份。",
      async rewrite(content) {
        const [{ default: DOMPurify }, { generateJSON }, { default: StarterKit }, { TableKit }] = await Promise.all([
          import("dompurify"), import("@tiptap/react"), import("@tiptap/starter-kit"), import("@tiptap/extension-table"),
        ]);
        const html = DOMPurify.sanitize(content, { ALLOWED_TAGS: ["p", "h1", "h2", "h3", "h4", "h5", "h6", "strong", "b", "em", "i", "u", "s", "br", "ul", "ol", "li", "table", "tbody", "thead", "tr", "td", "th", "blockquote"], ALLOWED_ATTR: [] });
        const json = generateJSON(html, [StarterKit.configure({ link: false, horizontalRule: false, codeBlock: false }), TableKit.configure({ table: { resizable: false } })]);
        return { text: html, blob: await exportDocx(json) };
      },
    };
  }
  let book = await loadWorkbook(bytes, false);
  const snapshot = (value: ExcelJS.Workbook) => JSON.stringify({ sheets: value.worksheets.map(sheet => {
    const cells: { address: string; value: unknown; readOnly: boolean }[] = [];
    sheet.eachRow(row => row.eachCell(cell => cells.push({ address: cell.address, value: cell.formula ? { formula: cell.formula, displayed: cell.text } : cell.value,
      readOnly: Boolean(cell.formula) || cell.isMerged || (cell.value !== null && !["string", "number", "boolean"].includes(typeof cell.value)) })));
    return { name: sheet.name, cells };
  }) });
  return { format: "xlsx-cells", text: snapshot(book),
    instructions: 'write_file的content传JSON字符串：{"changes":[{"sheet":"实际表名","cell":"A1","value":"内容"}]}。value限字符串/数值/布尔/null；省略的单元格原样保留。不写公式、日期、合并或其他复杂单元格，公式不重算。然后save_file。',
    async rewrite(content) {
      const { z } = await import("zod");
      const parsed = z.object({ changes: z.array(z.object({ sheet: z.string().min(1), cell: z.string().regex(/^[A-Z]{1,2}[1-9][0-9]{0,2}$/),
        value: z.union([z.string().max(32000), z.number().finite(), z.boolean(), z.null()]) }).strict()).min(1).max(500) }).strict().parse(JSON.parse(content));
      // Validate the whole batch before changing any cell; serialize a copy before publishing it locally.
      for (const change of parsed.changes) {
        const sheet = book.getWorksheet(change.sheet);
        if (!sheet) throw new Error("工作表不存在");
        const col = change.cell.match(/^[A-Z]+/)![0].split("").reduce((n, c) => n * 26 + c.charCodeAt(0) - 64, 0);
        if (col > 50 || Number(change.cell.match(/[0-9]+/)![0]) > 500) throw new Error("单元格超出500行50列范围");
        const cell = sheet.getCell(change.cell);
        if (cell.formula || cell.isMerged || (cell.value !== null && !["string", "number", "boolean"].includes(typeof cell.value))) throw new Error("不能改写公式、日期、合并或复杂单元格");
      }
      const copy = await loadWorkbook(await (await exportWorkbook(book, false)).arrayBuffer(), false);
      for (const change of parsed.changes) copy.getWorksheet(change.sheet)!.getCell(change.cell).value = change.value;
      const text = snapshot(copy), blob = await exportWorkbook(copy, false);
      if (text.length > 32000 || new TextEncoder().encode(text).length > 65536) throw new Error("表格内容超过Agent读取范围，不截断保存");
      if (blob.size > 5 * 1024 * 1024) throw new Error("生成表格超过5MiB，未应用修改");
      book = copy;
      return { text, blob };
    },
  };
}
