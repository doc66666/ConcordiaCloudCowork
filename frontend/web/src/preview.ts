export type SheetPreview = { name: string; rows: string[][] };
export function parseCsv(text: string): string[][] {
  const rows: string[][] = [];
  let row: string[] = [],
    cell = "",
    quoted = false;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === '"') {
      if (quoted && text[i + 1] === '"') {
        cell += '"';
        i++;
      } else quoted = !quoted;
    } else if (!quoted && (c === "," || c === "\n")) {
      if (row.length < 50) row.push(cell);
      cell = "";
      if (c === "\n") {
        rows.push(row);
        row = [];
        if (rows.length >= 500) return rows;
      }
    } else if (c !== "\r" || quoted) cell += c;
  }
  if (cell || row.length) {
    if (row.length < 50) row.push(cell);
    rows.push(row);
  }
  return rows;
}

/** Reject oversized ZIP expansion before an XLSX parser allocates decompressed XML. */
export function checkXlsxSize(bytes: ArrayBuffer) {
  const v = new DataView(bytes);
  let end = -1;
  for (let i = v.byteLength - 22; i >= Math.max(0, v.byteLength - 65557); i--)
    if (v.getUint32(i, true) === 0x06054b50) {
      end = i;
      break;
    }
    if (end < 0) throw new Error("不是有效的 Office OOXML 文件。");
  const count = v.getUint16(end + 10, true),
    offset = v.getUint32(end + 16, true);
  if (count > 3000 || count === 65535)
      throw new Error("Office 文件结构过大，请下载查看。");
  let cursor = offset,
    total = 0;
  for (let i = 0; i < count; i++) {
    if (cursor + 46 > v.byteLength || v.getUint32(cursor, true) !== 0x02014b50)
        throw new Error("Office 文件压缩目录损坏。");
    total += v.getUint32(cursor + 24, true);
    if (total > 32 * 1024 * 1024)
        throw new Error("Office 文件解压后超过 32 MiB，请下载查看。");
    cursor +=
      46 +
      v.getUint16(cursor + 28, true) +
      v.getUint16(cursor + 30, true) +
      v.getUint16(cursor + 32, true);
  }
}
