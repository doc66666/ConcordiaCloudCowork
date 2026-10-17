import { Worker } from "node:worker_threads";

type Job = { data: unknown; resolve: (data: Record<string, unknown>) => void; reject: (error: Error) => void };
// 固定两条隔离线程，有界排队。解码不阻塞 HTTP 线程，也不为每个字符创建线程。
export class CodecPool {
  private queue: Job[] = [];
  private workers: { worker: Worker; job?: Job; timer?: NodeJS.Timeout }[] = [];
  private closed = false;
  constructor() { this.spawn(); this.spawn(); }
  run(data: unknown): Promise<Record<string, unknown>> {
    if (this.closed || this.queue.length >= 32) return Promise.reject(new Error("Codec busy"));
    return new Promise((resolve, reject) => { this.queue.push({ data, resolve, reject }); this.drain(); });
  }
  private spawn() {
    if (this.closed) return;
    const slot: { worker: Worker; job?: Job; timer?: NodeJS.Timeout } = {
      worker: new Worker(new URL("./worker.mjs", import.meta.url),
        { resourceLimits: { maxOldGenerationSizeMb: 128, maxYoungGenerationSizeMb: 16 } }),
    };
    this.workers.push(slot);
    slot.worker.on("message", result => {
      if (slot.timer) clearTimeout(slot.timer);
      slot.job?.resolve(result); slot.job = undefined; this.drain();
    });
    slot.worker.on("error", () => { /* exit 统一拒绝当前任务并替换线程 */ });
    slot.worker.on("exit", () => {
      if (slot.timer) clearTimeout(slot.timer);
      slot.job?.reject(new Error("Codec worker stopped"));
      this.workers = this.workers.filter(item => item !== slot);
      this.spawn(); this.drain();
    });
    this.drain();
  }
  private drain() {
    for (const slot of this.workers) {
      if (slot.job || !this.queue.length || this.closed) continue;
      slot.job = this.queue.shift()!;
      slot.timer = setTimeout(() => { void slot.worker.terminate(); }, 3000);
      slot.worker.postMessage(slot.job.data);
    }
  }
  close() {
    this.closed = true;
    for (const job of this.queue.splice(0)) job.reject(new Error("Codec stopped"));
    for (const slot of this.workers) void slot.worker.terminate();
  }
}
