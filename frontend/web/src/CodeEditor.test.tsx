// @vitest-environment jsdom
import { it, expect, vi, afterEach } from "vitest";
import { render, screen, act, cleanup } from "@testing-library/react";
import { EditorView } from "@codemirror/view";
import CodeEditor from "./CodeEditor";
afterEach(cleanup);
it("makes read-only content non-editable in the DOM and restores editing when allowed", () => {
  const ui = render(<CodeEditor text="只读" readOnly />);
  expect(screen.getByLabelText("协作正文").getAttribute("contenteditable")).toBe("false");
  ui.rerender(<CodeEditor text="只读" readOnly={false} />);
  expect(screen.getByLabelText("协作正文").getAttribute("contenteditable")).toBe("true");
});
it("maps the caret through remote insertions without sending the remote change back", () => {
  const edit = vi.fn();
  const ui = render(<CodeEditor text="hello" readOnly={false} onEdit={edit} />);
  const view = EditorView.findFromDOM(screen.getByLabelText("协作正文"))!;
  act(() => view.dispatch({ selection: { anchor: 3 } }));
  ui.rerender(<CodeEditor text="Xhello" readOnly={false} onEdit={edit} />);
  expect(view.state.selection.main.head).toBe(4);
  expect(edit).not.toHaveBeenCalled();
  act(() => view.dispatch({ changes: { from: 6, insert: "!" } }));
  expect(edit).toHaveBeenCalledWith("Xhello!", [
    { from: 6, to: 6, insert: "!" },
  ]);
});
it("renders other collaborators at the caret with names and does not execute profile markup", () => {
  render(
    <CodeEditor
      text="hello"
      readOnly={false}
      people={{
        "2": { id: "2", displayName: "<b>小林</b>", email: "lin@example.test" },
      }}
      participants={[
        {
          connectionId: "other",
          userId: "2",
          color: "#4285ff",
          self: false,
          start: 1,
          end: 3,
        },
      ]}
    />,
  );
  expect(
    screen.getByText("<b>小林</b>（lin@example.test） · 正在编辑"),
  ).toBeTruthy();
  expect(document.querySelector(".remote-label b")).toBeNull();
  expect(document.querySelectorAll(".remote-caret")).toHaveLength(1);
});
