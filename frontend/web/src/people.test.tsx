// @vitest-environment jsdom
import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { usePeople } from "./people";
import { api } from "./api";
vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  api: { request: vi.fn() },
}));
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.mocked(api.request).mockReset();
});
it("loads all 150 people within the API batch limit", async () => {
  vi.mocked(api.request).mockImplementation(async (path) =>
    path
      .split("ids=")[1]
      .split(",")
      .map((id) => ({
        id,
        displayName: `Member ${id}`,
        email: `${id}@example.test`,
      })),
  );
  const { result } = renderHook(() =>
    usePeople(
      7,
      Array.from({ length: 150 }, (_, i) => i + 1),
    ),
  );
  await waitFor(() => expect(Object.keys(result.current)).toHaveLength(150));
  expect(api.request).toHaveBeenCalledTimes(2);
  expect(
    vi
      .mocked(api.request)
      .mock.calls.every(
        ([path]) => path.split("ids=")[1].split(",").length <= 100,
      ),
  ).toBe(true);
});
it("retains names on transient refresh errors but hides them immediately when the space changes", async () => {
  vi.useFakeTimers();
  vi.mocked(api.request).mockResolvedValue([
    { id: "1", displayName: "Alice", email: "alice@example.test" },
  ]);
  const { result, rerender } = renderHook(
    ({ space }) => usePeople(space, [1]),
    { initialProps: { space: 7 } },
  );
  await act(async () => {});
  expect(result.current["1"].displayName).toBe("Alice");
  vi.mocked(api.request).mockRejectedValue(new Error("offline"));
  await act(async () => {
    await vi.advanceTimersByTimeAsync(30000);
  });
  expect(result.current["1"].displayName).toBe("Alice");
  rerender({ space: 8 });
  expect(result.current).toEqual({});
});
