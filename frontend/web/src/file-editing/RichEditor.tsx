import { useEffect } from "react";
import { useEditor, EditorContent, type JSONContent } from "@tiptap/react";
import StarterKit from "@tiptap/starter-kit";
import { TableKit } from "@tiptap/extension-table";

export default function RichEditor({ html, initialJson, disabled, onChange }: { html: string; initialJson?: JSONContent; disabled: boolean; onChange: (json: JSONContent, edited: boolean) => void }) {
  const editor = useEditor({ extensions: [StarterKit.configure({ link: false, horizontalRule: false, codeBlock: false }), TableKit.configure({ table: { resizable: false } })], content: initialJson ?? html, editable: !disabled,
    editorProps: { attributes: { "aria-label": "文档正文", class: "rich-document", tabindex: "0" } }, onUpdate: ({ editor }) => onChange(editor.getJSON(), true), onCreate: ({ editor }) => onChange(editor.getJSON(), false) });
  // Changing permission/save state is not a content edit; do not emit onUpdate.
  useEffect(() => { editor?.setEditable(!disabled, false); }, [editor, disabled]);
  if (!editor) return null;
  return <div className="rich-editor"><div className="edit-tools" onMouseDown={event => { if (event.target instanceof HTMLButtonElement && !event.target.disabled) event.preventDefault(); }}>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleBold().run()}>粗体</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleItalic().run()}>斜体</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleUnderline().run()}>下划线</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleHeading({ level: 1 }).run()}>标题</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().setParagraph().run()}>正文</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleBulletList().run()}>项目列表</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().toggleOrderedList().run()}>编号列表</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().insertTable({ rows: 3, cols: 3, withHeaderRow: true }).run()}>插入表格</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().addRowAfter().run()}>加一行</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().deleteRow().run()}>删当前行</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().undo().run()}>撤销</button>
    <button disabled={disabled} onClick={() => editor.chain().focus().redo().run()}>重做</button>
  </div><EditorContent editor={editor} /></div>;
}
