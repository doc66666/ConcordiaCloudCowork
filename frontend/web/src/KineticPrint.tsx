import { useEffect, useRef } from "react";

const TAU = Math.PI * 2;
type Pen = CanvasRenderingContext2D;
type Print = (pen: Pen, t: number, ink: string, red: string) => void;

function disk(p: Pen, x: number, y: number, r: number, color: string) {
  p.fillStyle = color;
  p.beginPath();
  p.arc(x, y, r, 0, TAU);
  p.fill();
}

const resonance: Print = (p, t, ink, red) => {
  disk(p, 475 + 8 * Math.sin(t), 124 + 10 * Math.cos(t), 104, red);
  p.translate(291, 274);
  p.scale(0.94, 0.94);
  p.rotate(-0.55 + 0.08 * Math.sin(t * 0.6));
  p.strokeStyle = ink;
  p.lineWidth = 2.65;
  for (let i = 0; i < 72; i++) {
    const a = (TAU * i) / 72;
    const turn = Math.sin(2 * a + t) * 0.75;
    p.beginPath();
    p.ellipse(
      182 * Math.cos(a),
      143 * Math.sin(a),
      95 + 16 * Math.cos(2 * a + t),
      37 + 6 * Math.sin(a - t),
      a + turn,
      0,
      TAU,
    );
    p.stroke();
  }
};

const current: Print = (p, t, ink, red) => {
  disk(p, 377 + 104 * Math.sin(t * 0.5), 145 + 25 * Math.cos(t), 94, red);
  p.strokeStyle = ink;
  p.lineWidth = 3.4;
  for (let i = 0; i < 38; i++) {
    const v = i / 37;
    p.beginPath();
    for (let j = 0; j <= 180; j++) {
      const x = j / 180;
      const phase = TAU * (x * 0.98 + v * 0.32) + 0.6 * Math.sin(t);
      const y =
        180 +
        v * 194 +
        Math.sin(phase) * (70 + 27 * Math.cos(t + v * 3)) +
        Math.sin(phase * 2 + v * 4) * 27;
      p.lineTo(44 + x * 552, y);
    }
    p.stroke();
  }
};

const phase: Print = (p, t, ink, red) => {
  p.translate(320, 270);
  for (let i = 0; i < 34; i++) {
    const n = i / 33 - 0.5;
    p.save();
    p.translate(n * 232, -n * 184);
    p.rotate(n * (1.75 + 0.9 * Math.sin(t)) + 0.35 * Math.cos(t));
    p.strokeStyle = ink;
    p.lineWidth = 2.65;
    if (i === 20) {
      p.fillStyle = red;
      p.fillRect(-122, -122, 244, 244);
    } else p.strokeRect(-122, -122, 244, 244);
    p.restore();
  }
};

export const prints = [
  { title: "共振", name: "Resonance", draw: resonance },
  { title: "流动", name: "Flow", draw: current },
  { title: "相位", name: "Phase", draw: phase },
];

// Paint in poster coordinates. Keep motion and pointer tracking off React's render path.
export function KineticPrint({
  index,
  paused,
}: {
  index: number;
  paused: boolean;
}) {
  const ref = useRef<HTMLCanvasElement>(null);
  const time = useRef(0);
  const offset = useRef(0);
  useEffect(() => {
    const canvas = ref.current;
    if (typeof ResizeObserver === "undefined") return;
    const p = canvas?.getContext("2d");
    if (!canvas || !p) return;
    const style = getComputedStyle(canvas);
    const ink = style.getPropertyValue("--graphite");
    const red = style.getPropertyValue("--signal");
    const motion = window.matchMedia("(prefers-reduced-motion: reduce)");
    let frame = 0,
      last = 0,
      target = 0;
    const paint = () => {
      p.setTransform(canvas.width / 640, 0, 0, canvas.height / 540, 0, 0);
      p.clearRect(0, 0, 640, 540);
      p.save();
      prints[index].draw(p, time.current + offset.current, ink, red);
      p.restore();
    };
    const resize = () => {
      const scale = Math.min(window.devicePixelRatio || 1, 2);
      canvas.width = Math.round(canvas.clientWidth * scale);
      canvas.height = Math.round(canvas.clientHeight * scale);
      paint();
    };
    function tick(now: number) {
      if (now - last >= 1000 / 40) {
        time.current += Math.min(now - last, 60) * 0.00048;
        last = now;
        offset.current += (target - offset.current) * 0.07;
        paint();
      }
      frame = requestAnimationFrame(tick);
    }
    function play() {
      cancelAnimationFrame(frame);
      if (!paused && !motion.matches && !document.hidden) {
        last = performance.now();
        frame = requestAnimationFrame(tick);
      }
    }
    const move = (e: PointerEvent) => {
      target = (e.offsetX / canvas.clientWidth - 0.5) * 1.4;
    };
    const reset = () => {
      target = 0;
    };
    const observer = new ResizeObserver(resize);
    observer.observe(canvas);
    canvas.addEventListener("pointermove", move);
    canvas.addEventListener("pointerleave", reset);
    document.addEventListener("visibilitychange", play);
    motion.addEventListener("change", play);
    resize();
    play();
    return () => {
      observer.disconnect();
      cancelAnimationFrame(frame);
      canvas.removeEventListener("pointermove", move);
      canvas.removeEventListener("pointerleave", reset);
      document.removeEventListener("visibilitychange", play);
      motion.removeEventListener("change", play);
    };
  }, [index, paused]);
  return <canvas ref={ref} width="640" height="540" aria-hidden="true" />;
}
