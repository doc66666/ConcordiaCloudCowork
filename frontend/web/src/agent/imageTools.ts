import { tool } from "@langchain/core/tools";
import { z } from "zod";
import type { DocumentNode } from "../types";
import type { AgentContext, AgentEvent, BusinessClient } from "./runtime";
import type { FileToolExecutor } from "./fileTools";
import { MAX_IMAGE_BYTES, nativeImage, type CaptureImage } from "./images";

export function workspaceImageTools(context: AgentContext, signal: AbortSignal, client: BusinessClient,
  execute: FileToolExecutor, capture: CaptureImage, vision: boolean, emit: (e: AgentEvent) => void) {
  return [tool(async ({ nodeId, expectedRevision }) => {
    let original: Blob | undefined;
    const result = await execute("read_image", async () => {
      if (!vision) return { error: "VISION_DISABLED", message: "请在设置启用模型图片输入；本次未取图，不要猜测内容。" };
      const workspaceId = context.workspace!.id;
      const nodes = await client.request<DocumentNode[]>(`/workspaces/${workspaceId}/read/nodes`, {
        method: "POST", body: JSON.stringify([nodeId]), signal,
      });
      const node = nodes.find(n => n.id === nodeId && n.workspaceId === workspaceId);
      if (!node || node.type !== "FILE") return { error: "DOCUMENT_NOT_FOUND", message: "当前空间没有此图片文件，请先查询目录。" };
      if (!/\.(png|jpe?g|webp|gif)$/i.test(node.name)) return { error: "UNSUPPORTED_IMAGE_FORMAT", message: "支持PNG/JPEG/WebP/GIF原图，不支持SVG、PDF或Office转换识图。" };
      const revision = `file:${node.rowVersion}`;
      if (expectedRevision && revision !== expectedRevision) return { error: "READ_VERSION_CHANGED", revision };
      const blob = await client.request<Blob>(`/workspaces/${workspaceId}/files/${nodeId}/content?rowVersion=${node.rowVersion}&maxBytes=${MAX_IMAGE_BYTES}`, { signal }, true);
      signal.throwIfAborted();
      if (blob.size > MAX_IMAGE_BYTES) return { error: "IMAGE_TOO_LARGE", message: "图片超过5MiB，没有截断或压缩替代原图。" };
      const image = await capture(blob, node.name);
      original = blob.slice(0, blob.size, image.mimeType);
      emit({ type: "attachment", name: node.name, mimeType: image.mimeType, blob: original, imageId: image.id });
      return { workspaceId, nodeId, name: node.name, revision, images: [image],
        note: "已按当前用户权限读取原图；随后image_url为真实像素，不是OCR。已保存本机历史，压缩后用read_history_image按ID恢复；没有取得编辑锁。" };
    });
    if (!original || JSON.parse(result).error) return result;
    const image = await nativeImage(original); signal.throwIfAborted();
    return [{ type: "text" as const, text: result }, image];
  }, { name: "read_image", description: "直接查看当前空间一张PNG/JPEG/WebP/GIF图片：先list_tree找nodeId，再按需读取。原像素直接发送给已启用图片输入的模型，不走OCR、不拿编辑锁。每张最多5MiB、2000万像素；保存本机原图及索引，压缩后可按需恢复。每次重新校验权限与版本。",
    schema: z.object({ nodeId: z.number().int().positive().safe(), expectedRevision: z.string().max(160).nullable().default(null) }).strict() })];
}
