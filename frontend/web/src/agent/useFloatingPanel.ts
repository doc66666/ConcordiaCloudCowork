import { useEffect, useState, type PointerEvent } from "react";

export function useFloatingPanel() {
  const initial = () => {
    const width = Math.min(780, window.innerWidth - 24), height = Math.min(900, window.innerHeight - 88);
    return { x: Math.max(12, window.innerWidth - width - 20), y: Math.min(72, Math.max(8, window.innerHeight - height - 12)), width, height };
  };
  const [box, setBox] = useState(initial);
  const clamp = (value: typeof box) => {
    const width = Math.max(280, Math.min(value.width, window.innerWidth - 16));
    const height = Math.max(320, Math.min(value.height, window.innerHeight - 16));
    return { width, height, x: Math.max(8, Math.min(value.x, window.innerWidth - width - 8)),
      y: Math.max(8, Math.min(value.y, window.innerHeight - height - 8)) };
  };
  useEffect(() => {
    const resize = () => setBox(value => clamp(value));
    window.addEventListener("resize", resize); return () => window.removeEventListener("resize", resize);
  }, []);
  const start = (event: PointerEvent<HTMLElement>, mode: "move" | "resize") => {
    if (event.button !== 0 || (mode === "move" && (event.target as Element).closest("button, input, select"))) return;
    event.preventDefault(); const element = event.currentTarget, origin = box, x = event.clientX, y = event.clientY;
    element.setPointerCapture(event.pointerId);
    const move = (e: globalThis.PointerEvent) => setBox(clamp(mode === "move"
      ? { ...origin, x: origin.x + e.clientX - x, y: origin.y + e.clientY - y }
      : { ...origin, width: origin.width + e.clientX - x, height: origin.height + e.clientY - y }));
    const stop = () => { element.removeEventListener("pointermove", move); element.removeEventListener("lostpointercapture", stop); };
    element.addEventListener("pointermove", move); element.addEventListener("lostpointercapture", stop);
  };
  return { style: { left: box.x, top: box.y, width: box.width, height: box.height, right: "auto", bottom: "auto" },
    move: (event: PointerEvent<HTMLElement>) => start(event, "move"), resize: (event: PointerEvent<HTMLElement>) => start(event, "resize"),
    reset: () => setBox(initial()) };
}
