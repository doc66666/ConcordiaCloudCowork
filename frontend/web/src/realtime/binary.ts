const HEADER = 64;
const MAX_UPDATE = 1024 * 1024;
export function crc32c(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (const byte of bytes) {
    crc ^= byte;
    for (let i = 0; i < 8; i++) crc = (crc >>> 1) ^ ((crc & 1) ? 0x82f63b78 : 0);
  }
  return (crc ^ 0xffffffff) >>> 0;
}
export function encodeUpdate(documentId: bigint, clientId: string, clientSeq: bigint, payload: Uint8Array): Uint8Array {
  if (!payload.length || payload.length > MAX_UPDATE) throw new Error("更新超过 1 MiB 上限");
  const packet = new Uint8Array(HEADER + payload.length), view = new DataView(packet.buffer);
  view.setUint16(0, 0x4358); packet[3] = 1; packet[4] = 1; view.setUint16(6, HEADER);
  view.setBigInt64(8, documentId); view.setBigInt64(48, clientSeq);
  const hex = clientId.replaceAll("-", "");
  for (let i = 0; i < 16; i++) packet[32 + i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  view.setUint32(56, payload.length); view.setUint32(60, crc32c(payload));
  packet.set(payload, HEADER); return packet;
}
export function decodeUpdate(buffer: ArrayBuffer, documentId: bigint) {
  if (buffer.byteLength < HEADER || buffer.byteLength > MAX_UPDATE + HEADER) throw new Error("无效更新长度");
  const v = new DataView(buffer);
  if (v.getUint16(0) !== 0x4358 || v.getUint8(2) !== 0 || v.getUint8(3) !== 1 ||
      v.getUint8(4) !== 2 || v.getUint8(5) !== 0 || v.getUint16(6) !== HEADER ||
      v.getBigInt64(8) !== documentId || v.getBigInt64(16) !== 0n ||
      v.getUint32(56) !== buffer.byteLength - HEADER) throw new Error("无效服务端更新");
  const sequence = v.getBigInt64(24);
  const payload = new Uint8Array(buffer, HEADER);
  if (sequence <= 0n || crc32c(payload) !== v.getUint32(60)) throw new Error("更新校验失败");
  return { sequence, payload };
}
