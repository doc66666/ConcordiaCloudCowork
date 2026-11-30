export type Role = "OWNER" | "ADMIN" | "EDITOR" | "VIEWER";
export interface Session {
  id: number;
  email: string;
  displayName: string;
  accessToken: string;
  expiresIn: number;
  sessionId?: string;
}
export interface Workspace {
  id: number;
  name: string;
  description: string | null;
  currentUserRole: Role;
  rowVersion: number;
}
export interface DocumentNode {
  id: number;
  workspaceId: number;
  parentId: number | null;
  name: string;
  type: "FOLDER" | "DOCUMENT" | "FILE";
  path: string;
  rowVersion: number;
  createdAt: string;
  updatedAt: string;
  createdBy: number;
}
export interface Envelope<T> {
  code: string;
  message: string;
  data: T;
}
export const canEdit = (role: Role) =>
  ["OWNER", "ADMIN", "EDITOR"].includes(role);
export const invalidMoveTarget = (source: DocumentNode, target: DocumentNode) =>
  target.type !== "FOLDER" ||
  target.path === source.path ||
  target.path.startsWith(source.path + ".");
