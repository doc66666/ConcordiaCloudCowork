import { forwardRef, useEffect, useImperativeHandle, useRef } from "react";
import { basicSetup } from "codemirror";
import {
  Annotation,
  Compartment,
  EditorState,
  StateEffect,
  StateField,
  Transaction,
} from "@codemirror/state";
import {
  Decoration,
  EditorView,
  keymap,
  WidgetType,
  type DecorationSet,
} from "@codemirror/view";
import { indentWithTab } from "@codemirror/commands";
import { javascript } from "@codemirror/lang-javascript";
import { json } from "@codemirror/lang-json";
import { markdown } from "@codemirror/lang-markdown";
import { python } from "@codemirror/lang-python";
import { java } from "@codemirror/lang-java";
import type { OnlineParticipant } from "./realtime/presence";
import { personLabel, type Person } from "./people";

export type Edit = { from: number; to: number; insert: string };
export type CodeEditorHandle = { setText: (text: string) => void };
const remote = Annotation.define<boolean>();
const cursors = StateEffect.define<DecorationSet>();
const cursorField = StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update: (value, tr) => {
    value = value.map(tr.changes);
    for (const e of tr.effects) if (e.is(cursors)) value = e.value;
    return value;
  },
  provide: (f) => EditorView.decorations.from(f),
});
class Cursor extends WidgetType {
  constructor(
    readonly label: string,
    readonly color: string,
  ) {
    super();
  }
  eq(other: Cursor) {
    return other.label === this.label && other.color === this.color;
  }
  toDOM() {
    const mark = document.createElement("span");
    mark.className = "remote-caret";
    mark.style.borderColor = this.color;
    const tag = document.createElement("span");
    tag.className = "remote-label";
    tag.textContent = this.label + " · 正在编辑";
    tag.style.backgroundColor = this.color;
    tag.title = this.label;
    mark.append(tag);
    return mark;
  }
}
function language(name: string) {
  const ext = name.split(".").at(-1)?.toLowerCase();
  return ext === "json"
    ? json()
    : ["js", "jsx", "ts", "tsx"].includes(ext ?? "")
      ? javascript({
          typescript: ext?.startsWith("ts"),
          jsx: ext?.endsWith("x"),
        })
      : ext === "py"
        ? python()
        : ext === "java"
          ? java()
          : ["md", "markdown"].includes(ext ?? "")
            ? markdown()
            : [];
}

const CodeEditor = forwardRef<
  CodeEditorHandle,
  {
    text: string;
    readOnly: boolean;
    name?: string;
    participants?: OnlineParticipant[];
    people?: Record<string, Person>;
    onEdit?: (text: string, edits: Edit[]) => void;
    onSelection?: (start: number | null, end: number | null) => void;
    onPosition?: (line: number, column: number) => void;
  }
>(function CodeEditor(props, ref) {
  const mount = useRef<HTMLDivElement>(null),
    view = useRef<EditorView | null>(null),
    latest = useRef(props);
  latest.current = props;
  const mode = useRef(new Compartment()),
    lang = useRef(new Compartment());
  function setText(text: string) {
    const v = view.current;
    if (!v) return;
    const before = v.state.doc.toString();
    if (before === text) return;
    let a = 0,
      b = 0;
    while (a < before.length && a < text.length && before[a] === text[a]) a++;
    while (
      b < before.length - a &&
      b < text.length - a &&
      before[before.length - b - 1] === text[text.length - b - 1]
    )
      b++;
    v.dispatch({
      changes: {
        from: a,
        to: before.length - b,
        insert: text.slice(a, text.length - b),
      },
      annotations: [remote.of(true), Transaction.addToHistory.of(false)],
    });
  }
  useImperativeHandle(ref, () => ({ setText }), []);
  useEffect(() => {
    const editor = new EditorView({
      parent: mount.current!,
      state: EditorState.create({
        doc: latest.current.text,
        extensions: [
          basicSetup,
          keymap.of([indentWithTab]),
          mode.current.of([EditorState.readOnly.of(latest.current.readOnly), EditorView.editable.of(!latest.current.readOnly)]),
          lang.current.of(language(latest.current.name ?? "")),
          cursorField,
          EditorView.contentAttributes.of({ "aria-label": "协作正文", tabindex: "0" }),
          EditorView.theme({
            "&": { height: "100%", fontSize: "14px" },
            ".cm-scroller": {
              overflow: "auto",
              fontFamily: "Consolas, 'Microsoft YaHei', monospace",
            },
            ".cm-content": { padding: "16px 0" },
            ".cm-line": { padding: "0 20px", lineHeight: "26px" },
            ".cm-gutters": {
              backgroundColor: "var(--canvas)",
              borderRight: "1px solid var(--line)",
              color: "var(--muted)",
            },
            ".cm-activeLine": { backgroundColor: "var(--canvas)" },
            ".cm-activeLineGutter": {
              backgroundColor: "var(--line)",
              color: "var(--muted)",
            },
            "&.cm-focused": { outline: "none" },
          }),
          EditorView.updateListener.of((update) => {
            if (
              update.docChanged &&
              !update.transactions.every((t) => t.annotation(remote))
            ) {
              const edits: Edit[] = [];
              update.changes.iterChanges((from, to, _a, _b, insert) =>
                edits.push({ from, to, insert: insert.toString() }),
              );
              latest.current.onEdit?.(update.state.doc.toString(), edits);
            }
            if (update.selectionSet || update.docChanged) {
              const s = update.state.selection.main,
                line = update.state.doc.lineAt(s.head);
              latest.current.onPosition?.(line.number, s.head - line.from + 1);
              if (update.view.hasFocus)
                latest.current.onSelection?.(s.anchor, s.head);
            }
          }),
          EditorView.domEventHandlers({
            blur: () => {
              latest.current.onSelection?.(null, null);
            },
          }),
        ],
      }),
    });
    view.current = editor;
    return () => {
      view.current = null;
      editor.destroy();
    };
  }, []);
  useEffect(() => setText(props.text), [props.text]);
  useEffect(() => {
    view.current?.dispatch({
      effects: [
        mode.current.reconfigure([EditorState.readOnly.of(props.readOnly), EditorView.editable.of(!props.readOnly)]),
        lang.current.reconfigure(language(props.name ?? "")),
      ],
    });
  }, [props.readOnly, props.name]);
  useEffect(() => {
    const v = view.current;
    if (!v) return;
    const ranges = (props.participants ?? [])
      .filter((p) => !p.self && p.start !== null && p.end !== null)
      .flatMap((p) => {
        const from = Math.min(p.start!, p.end!),
          to = Math.max(p.start!, p.end!);
        if (from < 0 || to > v.state.doc.length) return [];
        const values = [
          Decoration.widget({
            widget: new Cursor(personLabel(props.people?.[p.userId]), p.color),
            side: 1,
          }).range(p.end!),
        ];
        if (to > from)
          values.push(
            Decoration.mark({
              attributes: { style: `background-color:${p.color}26` },
            }).range(from, to),
          );
        return values;
      });
    v.dispatch({ effects: cursors.of(Decoration.set(ranges, true)) });
  }, [props.participants, props.people, props.text]);
  return <div ref={mount} className="code-editor" />;
});
export default CodeEditor;
