import type { HistoryImage } from "./history";
import { imageDimensions } from "./imageHeaders";

export const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
export const MAX_IMAGE_PIXELS = 20_000_000;
export const MAX_STORED_IMAGE_BYTES = 64 * 1024 * 1024;
export const MAX_STORED_IMAGES = 256;
export type CaptureImage = (blob: Blob, name: string) => Promise<HistoryImage>;

/** Only these locally authored messages may be exposed to the model. */
export class AgentImageError extends Error {
  constructor(public readonly code: "INVALID_IMAGE_DATA" | "UNSUPPORTED_IMAGE_FORMAT" | "IMAGE_TOO_LARGE" | "IMAGE_DIMENSIONS_TOO_LARGE" | "IMAGE_HISTORY_FULL", message: string) {
    super(message);
  }
}

/** Validate raster bytes without OCR, resizing or rewriting the original. */
export async function inspectImage(blob: Blob) {
  if (!blob.size) throw new AgentImageError("INVALID_IMAGE_DATA", "图片文件为空，未发送像素。请选择有效图片。");
  if (blob.size > MAX_IMAGE_BYTES) throw new AgentImageError("IMAGE_TOO_LARGE", "图片超过5MiB，未截断或缩放。请选择较小的图片。");
  const bytes = new Uint8Array(await blob.arrayBuffer());
  const ascii = (from: number, to: number) => String.fromCharCode(...bytes.slice(from, to));
  const mimeType = bytes.slice(0, 8).join() === "137,80,78,71,13,10,26,10" ? "image/png"
    : bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255 ? "image/jpeg"
    : ["GIF87a", "GIF89a"].includes(ascii(0, 6)) ? "image/gif"
    : ascii(0, 4) === "RIFF" && ascii(8, 12) === "WEBP" ? "image/webp" : null;
  if (!mimeType) throw new AgentImageError("UNSUPPORTED_IMAGE_FORMAT", "文件内容不是PNG/JPEG/WebP/GIF图片；修改扩展名不能改变格式。未发送像素。");
  const dimensions = imageDimensions(bytes, mimeType);
  if (!dimensions || !dimensions[0] || !dimensions[1])
    throw new AgentImageError("INVALID_IMAGE_DATA", "图片头不完整或尺寸无效，未解码、未发送像素。请重新导出有效图片。");
  if (dimensions[0] * dimensions[1] > MAX_IMAGE_PIXELS)
    throw new AgentImageError("IMAGE_DIMENSIONS_TOO_LARGE", "图片尺寸超过2000万像素，已在解码前拒绝。请选择较小的图片。");
  const original = new Blob([bytes], { type: mimeType });
  let bitmap: ImageBitmap;
  try { bitmap = await createImageBitmap(original); }
  catch { throw new AgentImageError("INVALID_IMAGE_DATA", "图片数据损坏、不完整或浏览器无法解码，未发送像素。请重新导出或上传有效图片，不要重试同一损坏文件。"); }
  const { width, height } = bitmap; bitmap.close();
  if (!width || !height || width * height > MAX_IMAGE_PIXELS) throw new AgentImageError("IMAGE_DIMENSIONS_TOO_LARGE", "图片尺寸超过2000万像素，请选择较小的图片。");
  const sha256 = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), b => b.toString(16).padStart(2, "0")).join("");
  return { blob: original, mimeType, bytes: original.size, width, height, sha256 };
}

export async function nativeImage(blob: Blob): Promise<{ type: "image_url"; image_url: { url: string } }> {
  const bytes = new Uint8Array(await blob.arrayBuffer());
  let binary = "";
  for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
  return { type: "image_url", image_url: { url: `data:${blob.type};base64,${btoa(binary)}` } };
}
