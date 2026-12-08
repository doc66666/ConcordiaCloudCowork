import { api, json } from "../api";

export interface FileLease { token: string; expiresAt: string; mode: "HUMAN" | "AGENT" }
const path = (workspaceId: number, nodeId: number, resource = "files") => `/workspaces/${workspaceId}/${resource}/${nodeId}/edit-lease`;

export function acquireFileLease(workspaceId: number, nodeId: number, clientId: string, mode: FileLease["mode"], signal?: AbortSignal, resource = "files") {
  return api.request<FileLease>(path(workspaceId, nodeId, resource), { ...json("POST", { clientId, mode }), signal });
}
export function renewFileLease(workspaceId: number, nodeId: number, token: string, signal?: AbortSignal, resource = "files") {
  return api.request<FileLease>(path(workspaceId, nodeId, resource), { ...json("PUT", { token }), signal });
}
export function releaseFileLease(workspaceId: number, nodeId: number, token: string, resource = "files") {
  return api.request<boolean>(`${path(workspaceId, nodeId, resource)}?token=${encodeURIComponent(token)}`, { method: "DELETE", keepalive: true });
}
export function leaseRenewDelay(lease: FileLease) {
  return Math.max(100, Math.min(10000, (Date.parse(lease.expiresAt) - Date.now()) / 3));
}
