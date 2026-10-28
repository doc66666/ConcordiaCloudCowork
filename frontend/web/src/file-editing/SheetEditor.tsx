import { useState } from "react";
import type ExcelJS from "exceljs";
import { MAX_COLS, MAX_ROWS } from "./formats";

export default function SheetEditor({ book, disabled, onChange }: { book: ExcelJS.Workbook; disabled: boolean; onChange: () => void }) {
  const [index, setIndex] = useState(0), [revision, setRevision] = useState(0);
  const sheet = book.worksheets[index];
  const rows = Math.max(1, sheet.rowCount), cols = Math.max(1, sheet.columnCount);
  const changed = () => { setRevision(v => v + 1); onChange(); };
  const hasFormula = book.worksheets.some(s => { let found = false; s.eachRow(r => r.eachCell(c => { if (c.formula) found = true; })); return found; });
  return <div className="sheet-editor">
    <div className="sheet-tabs">{book.worksheets.map((s, i) => <button key={s.id} className={i === index ? "active" : ""} onClick={() => setIndex(i)}>{s.name}</button>)}</div>
    <div className="edit-tools" onMouseDown={event => { if (event.target instanceof HTMLButtonElement && !event.target.disabled) event.preventDefault(); }}>
      <button disabled={disabled || rows >= MAX_ROWS} onClick={() => { sheet.getCell(rows + 1, 1).value = ""; changed(); }}>添加末行</button>
      <button disabled={disabled || cols >= MAX_COLS} onClick={() => { sheet.getCell(1, cols + 1).value = ""; changed(); }}>添加末列</button>
      <button disabled={disabled || rows <= 1 || hasFormula} onClick={() => { sheet.spliceRows(rows, 1); changed(); }}>删除末行</button>
      <button disabled={disabled || cols <= 1 || hasFormula} onClick={() => { sheet.spliceColumns(cols, 1); changed(); }}>删除末列</button>
      <small>文本按原样保存；数字单元格保持数字类型。公式只读、不实时重算。</small>
    </div>
    <div className="spreadsheet-preview editable-grid"><table><thead><tr><th>#</th>{Array.from({ length: cols }, (_, c) => <th key={c}>{sheet.getColumn(c + 1).letter}</th>)}</tr></thead>
      <tbody>{Array.from({ length: rows }, (_, r) => <tr key={r}><th>{r + 1}</th>{Array.from({ length: cols }, (_, c) => {
        const cell = sheet.getCell(r + 1, c + 1), formula = Boolean(cell.formula), merged = cell.isMerged && cell.master.address !== cell.address;
        return <td key={c}><input key={`${index}:${revision}:${cell.address}`} aria-label={`${sheet.name} ${cell.address}`} defaultValue={formula ? "=" + cell.formula : cell.text}
          readOnly={disabled} disabled={formula || merged || cell.type === 4}
          style={{ fontWeight: cell.font?.bold ? "bold" : "normal", fontStyle: cell.font?.italic ? "italic" : "normal" }}
          onChange={e => {
            if (disabled) return;
            const text = e.target.value, wasNumber = typeof cell.value === "number";
            cell.value = wasNumber && text.trim() !== "" && Number.isFinite(Number(text)) ? Number(text) : text;
            onChange();
          }}
          onPaste={e => {
            if (disabled) { e.preventDefault(); return; }
            const text = e.clipboardData.getData("text/plain");
            if (!/[\t\n]/.test(text)) return;
            e.preventDefault();
            const values = text.replace(/\r\n/g, "\n").replace(/\n$/, "").split("\n").map(s => s.split("\t"));
            if (r + values.length > MAX_ROWS || values.some(v => c + v.length > MAX_COLS)) { window.alert("粘贴范围超过 500 行 × 50 列，未修改。"); return; }
            if (values.some((row, dr) => row.some((_, dc) => { const target = sheet.getCell(r + dr + 1, c + dc + 1); return Boolean(target.formula) || target.isMerged || target.type === 4; }))) { window.alert("粘贴范围含公式、日期或合并单元格，未修改。"); return; }
            values.forEach((row, dr) => row.forEach((value, dc) => { sheet.getCell(r + dr + 1, c + dc + 1).value = value; })); changed();
          }} /></td>;
      })}</tr>)}</tbody></table></div>
  </div>;
}
