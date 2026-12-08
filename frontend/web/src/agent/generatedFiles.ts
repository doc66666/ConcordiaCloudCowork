import { ApiError } from "../api";
/** Produces actual bytes in browser memory; never executes model-generated code. */
export async function generateFile(name: string, content: string, format: "utf8" | "base64" | "docx" | "xlsx") {
  let blob: Blob;
  if (format === "base64") {
    const encoded = content.replace(/\s/g, "");
    if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(encoded))
      throw new ApiError("INVALID_GENERATED_FILE", 400, "INVALID_BASE64: 请提供实际文件字节的标准base64，不要提供描述或data URL。");
    const raw = atob(encoded); blob = new Blob([Uint8Array.from(raw, c => c.charCodeAt(0))]);
  } else if (format === "docx") {
    if (!/\.docx$/i.test(name)) throw new ApiError("INVALID_GENERATED_FILE", 400, "DOCX需要.docx文件名");
    const { exportDocx } = await import("../file-editing/formats");
    blob = await exportDocx({ type: "doc", content: content.split(/\r?\n/).map(text => ({ type: "paragraph",
      ...(text ? { content: [{ type: "text", text }] } : {}) })) });
  } else if (format === "xlsx") {
    if (!/\.xlsx$/i.test(name)) throw new ApiError("INVALID_GENERATED_FILE", 400, "XLSX需要.xlsx文件名");
    const { z } = await import("zod");
    const input = z.object({ sheets: z.array(z.object({ name: z.string().min(1).max(31), rows: z.array(z.array(
      z.union([z.string().max(32000), z.number().finite(), z.boolean(), z.null()])).max(50)).max(500) }).strict()).min(1).max(10) }).strict().parse(JSON.parse(content));
    const { default: Excel } = await import("exceljs"); const book = new Excel.Workbook();
    for (const sheet of input.sheets) book.addWorksheet(sheet.name).addRows(sheet.rows);
    const { exportWorkbook } = await import("../file-editing/formats"); blob = await exportWorkbook(book, false);
  } else {
    if (/\.(docx?|xlsx?|pptx?|pdf|png|jpe?g|gif|webp|zip|exe)$/i.test(name))
      throw new ApiError("INVALID_GENERATED_FILE", 400, "FORMAT_MISMATCH: 此格式需要真实二进制；使用docx/xlsx生成器或base64字节上传，不能直接保存为纯文本。");
    blob = new Blob([content], { type: "text/plain;charset=utf-8" });
  }
  if (blob.size > 10 * 1024 * 1024) throw new ApiError("INVALID_GENERATED_FILE", 400, "FILE_TOO_LARGE: 文件上传限10MiB。");
  return blob;
}
