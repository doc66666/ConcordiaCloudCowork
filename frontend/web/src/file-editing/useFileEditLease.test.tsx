// @vitest-environment jsdom
import { act, cleanup, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { api, ApiError } from "../api";
import { acquireFileLease, releaseFileLease, renewFileLease, type FileLease } from "./fileLease";
import { useFileEditLease } from "./useFileEditLease";

vi.mock("../api", async original => ({ ...(await original<typeof import("../api")>()), api: { currentUserId: vi.fn(() => "1") } }));
vi.mock("./fileLease", async original => ({ ...(await original<typeof import("./fileLease")>()), acquireFileLease: vi.fn(), renewFileLease: vi.fn(), releaseFileLease: vi.fn() }));
let operation: (lease: FileLease, signal: AbortSignal) => Promise<void>;
function Harness({ active = true }: { active?: boolean }) {
  const permit = useFileEditLease(7, 9, true, active);
  return <section ref={permit.root}><textarea data-file-edit-content aria-label="body" readOnly={!permit.granted} />
    <button onClick={() => void permit.withLease(operation).catch(() => {})}>save</button><p>{permit.notice}</p></section>;
}
const lease = (seconds = 30): FileLease => ({ token: "test-token", mode: "HUMAN", expiresAt: new Date(Date.now() + seconds * 1000).toISOString() });
const input = () => screen.getByLabelText("body") as HTMLTextAreaElement;
async function focus() { await act(async () => { input().focus(); }); }
async function blur() { await act(async () => { input().blur(); }); }
beforeEach(() => {
  vi.mocked(api.currentUserId).mockReturnValue("1");
  vi.mocked(acquireFileLease).mockImplementation(async () => lease());
  vi.mocked(renewFileLease).mockImplementation(async () => lease());
  vi.mocked(releaseFileLease).mockResolvedValue(true);
  operation = vi.fn(async () => {});
});
afterEach(async () => { cleanup(); await act(async () => {}); vi.useRealTimers(); vi.resetAllMocks(); });

it("only acquires on content focus and releases on blur, with no lease for an open tab", async () => {
  render(<Harness />);
  expect(acquireFileLease).not.toHaveBeenCalled(); expect(input().readOnly).toBe(true);
  await focus();
  expect(acquireFileLease).toHaveBeenCalledWith(7, 9, expect.any(String), "HUMAN", undefined, "files");
  expect(input().readOnly).toBe(false);
  await blur();
  expect(releaseFileLease).toHaveBeenCalledWith(7, 9, "test-token", "files"); expect(input().readOnly).toBe(true);
});

it("a late acquire after focus has left is released and cannot enable editing", async () => {
  let resolve!: (value: FileLease) => void;
  vi.mocked(acquireFileLease).mockReturnValue(new Promise(r => { resolve = r; }));
  render(<Harness />); await focus(); expect(input().readOnly).toBe(true); await blur();
  await act(async () => { resolve(lease()); });
  expect(releaseFileLease).toHaveBeenCalledWith(7, 9, "test-token", "files"); expect(input().readOnly).toBe(true);
});

it("a late acquire after unmount is released", async () => {
  let resolve!: (value: FileLease) => void;
  vi.mocked(acquireFileLease).mockReturnValue(new Promise(r => { resolve = r; }));
  const view = render(<Harness />); await focus(); view.unmount();
  await act(async () => { resolve(lease()); });
  expect(releaseFileLease).toHaveBeenCalledWith(7, 9, "test-token", "files");
});

it("hidden tabs and window blur release activity immediately", async () => {
  const view = render(<Harness />); await focus();
  await act(async () => { window.dispatchEvent(new Event("blur")); });
  expect(input().readOnly).toBe(true); expect(releaseFileLease).toHaveBeenCalledTimes(1);
  await act(async () => { window.dispatchEvent(new Event("focus")); });
  expect(input().readOnly).toBe(false);
  view.rerender(<Harness active={false} />);
  await waitFor(() => expect(releaseFileLease).toHaveBeenCalledTimes(2));
  expect(input().readOnly).toBe(true);
});

it("Agent contention leaves the content readonly and permits an explicit focus retry", async () => {
  vi.mocked(acquireFileLease).mockRejectedValueOnce(new ApiError("FILE_EDIT_BUSY", 409, "busy"));
  render(<Harness />); await focus();
  expect(input().readOnly).toBe(true); expect(screen.getByText(/Agent 正在独占/)).toBeTruthy();
  await act(async () => { input().dispatchEvent(new Event("pointerdown", { bubbles: true })); });
  expect(input().readOnly).toBe(false); expect(acquireFileLease).toHaveBeenCalledTimes(2);
});

it("save obtains a temporary lease even without content focus and holds it until upload completes", async () => {
  let finish!: () => void;
  operation = vi.fn(() => new Promise<void>(resolve => { finish = resolve; }));
  render(<Harness />);
  await act(async () => { screen.getByRole("button", { name: "save" }).click(); });
  expect(operation).toHaveBeenCalledWith(expect.objectContaining({ token: "test-token" }), expect.any(AbortSignal));
  expect(releaseFileLease).not.toHaveBeenCalled();
  await act(async () => { window.dispatchEvent(new Event("blur")); });
  expect(releaseFileLease).not.toHaveBeenCalled();
  await act(async () => { finish(); });
  expect(releaseFileLease).toHaveBeenCalledTimes(1); expect(input().readOnly).toBe(true);
});

it("renews only an active lease and expiry during a hanging renew disables the editor", async () => {
  vi.useFakeTimers();
  vi.mocked(acquireFileLease).mockImplementation(async () => lease(3));
  let finish!: (value: FileLease) => void;
  vi.mocked(renewFileLease).mockReturnValue(new Promise(resolve => { finish = resolve; }));
  render(<Harness />); await focus();
  await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
  expect(renewFileLease).toHaveBeenCalledTimes(1);
  await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
  expect(input().readOnly).toBe(true);
  await act(async () => { finish(lease()); });
  expect(input().readOnly).toBe(true); expect(releaseFileLease).toHaveBeenCalled();
});

it("does not release an old user's token using a new login", async () => {
  const view = render(<Harness />); await focus(); vi.mocked(api.currentUserId).mockReturnValue("2");
  view.unmount(); await act(async () => {});
  expect(releaseFileLease).not.toHaveBeenCalled();
});

it("never starts the upload when a save-time lease is denied", async () => {
  vi.mocked(acquireFileLease).mockRejectedValue(new ApiError("FILE_EDIT_BUSY", 409, "busy"));
  render(<Harness />);
  await act(async () => { screen.getByRole("button", { name: "save" }).click(); });
  expect(operation).not.toHaveBeenCalled(); expect(input().readOnly).toBe(true);
});

it("discards a pending save acquisition after the logged-in identity changes", async () => {
  let resolve!: (value: FileLease) => void;
  vi.mocked(acquireFileLease).mockReturnValue(new Promise(r => { resolve = r; }));
  render(<Harness />);
  await act(async () => { screen.getByRole("button", { name: "save" }).click(); });
  vi.mocked(api.currentUserId).mockReturnValue("2");
  await act(async () => { resolve(lease()); });
  expect(operation).not.toHaveBeenCalled(); expect(releaseFileLease).not.toHaveBeenCalled();
  expect(input().readOnly).toBe(true);
});

it("releases a pending save acquisition when its tab becomes inactive", async () => {
  let resolve!: (value: FileLease) => void;
  vi.mocked(acquireFileLease).mockReturnValue(new Promise(r => { resolve = r; }));
  const view = render(<Harness />);
  await act(async () => { screen.getByRole("button", { name: "save" }).click(); });
  view.rerender(<Harness active={false} />);
  await act(async () => { resolve(lease()); });
  expect(operation).not.toHaveBeenCalled(); expect(releaseFileLease).toHaveBeenCalledWith(7, 9, "test-token", "files");
  expect(input().readOnly).toBe(true);
});
