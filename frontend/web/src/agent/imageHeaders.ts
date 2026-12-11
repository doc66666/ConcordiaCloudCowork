/** Read dimensions before allocating decoded pixels. The browser still validates
 * the complete image afterwards; this is a bounded header reader, not a codec.
 * PNG: https://www.w3.org/TR/png-3/#11IHDR
 * WebP: https://developers.google.com/speed/webp/docs/riff_container
 */
export function imageDimensions(bytes: Uint8Array, mime: string): [number, number] | null {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const tag = (i: number) => String.fromCharCode(...bytes.subarray(i, i + 4));
  const uint24 = (i: number) => bytes[i] | bytes[i + 1] << 8 | bytes[i + 2] << 16;
  if (mime === "image/png") return bytes.length >= 33 && tag(12) === "IHDR" && view.getUint32(8) === 13
    ? [view.getUint32(16), view.getUint32(20)] : null;
  if (mime === "image/gif") return bytes.length >= 13 ? [view.getUint16(6, true), view.getUint16(8, true)] : null;
  if (mime === "image/jpeg") {
    // SOF dimensions occur before SOS. Skip APP/EXIF and other length-prefixed segments.
    for (let i = 2; i + 3 < bytes.length;) {
      if (bytes[i++] !== 0xff) return null;
      while (bytes[i] === 0xff) i++;
      const marker = bytes[i++];
      if (marker === 0xda || marker === 0xd9) return null;
      if (marker === 1 || (marker >= 0xd0 && marker <= 0xd8)) continue;
      if (i + 2 > bytes.length) return null;
      const length = view.getUint16(i);
      if (length < 2 || i + length > bytes.length) return null;
      if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker))
        return length >= 8 ? [view.getUint16(i + 5), view.getUint16(i + 3)] : null;
      i += length;
    }
  }
  if (mime === "image/webp") {
    if (bytes.length < 20 || view.getUint32(4, true) + 8 !== bytes.length) return null;
    for (let i = 12; i + 8 <= bytes.length;) {
      const chunk = tag(i), length = view.getUint32(i + 4, true), data = i + 8;
      if (data + length > bytes.length) return null;
      if (chunk === "VP8X") return length === 10 ? [uint24(data + 4) + 1, uint24(data + 7) + 1] : null;
      if (chunk === "VP8L") {
        if (length < 5 || bytes[data] !== 0x2f) return null;
        const bits = view.getUint32(data + 1, true);
        return [(bits & 0x3fff) + 1, ((bits >>> 14) & 0x3fff) + 1];
      }
      if (chunk === "VP8 ") return length >= 10 && bytes[data + 3] === 0x9d && bytes[data + 4] === 1 && bytes[data + 5] === 0x2a
        ? [view.getUint16(data + 6, true) & 0x3fff, view.getUint16(data + 8, true) & 0x3fff] : null;
      i = data + length + (length & 1);
    }
  }
  return null;
}
