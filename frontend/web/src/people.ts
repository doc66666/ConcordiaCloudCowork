import { useEffect, useState } from "react";
import { api, ApiError } from "./api";
export interface Person {
  id: string;
  displayName: string;
  email: string;
}
export function personLabel(person?: Partial<Person> | null) {
  return person?.email
    ? `${person.displayName || "协作成员"}（${person.email}）`
    : "成员资料暂不可用";
}
export function usePeople(
  workspaceId: number | undefined,
  ids: (string | number)[],
) {
  const [state, setState] = useState<{
    workspaceId?: number;
    people: Record<string, Person>;
  }>({ people: {} });
  const key = [...new Set(ids.map(String))]
    .filter((id) => /^[1-9]\d*$/.test(id))
    .sort()
    .join(",");
  useEffect(() => {
    if (!workspaceId || !key) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    const keys = key.split(",");
    async function load() {
      try {
        const rows: Person[] = [];
        // The API caps each batch at 100; sequential batches bound request concurrency.
        for (let i = 0; i < keys.length; i += 100) {
          rows.push(
            ...(await api.request<Person[]>(
              `/workspaces/${workspaceId}/people?ids=${keys.slice(i, i + 100).join(",")}`,
              { signal: controller.signal },
            )),
          );
          if (controller.signal.aborted) return;
        }
        setState({
          workspaceId,
          people: Object.fromEntries(rows.map((p) => [p.id, p])),
        });
      } catch (e) {
        if (
          !controller.signal.aborted &&
          e instanceof ApiError &&
          [401, 403, 404].includes(e.status)
        )
          setState({ workspaceId, people: {} });
        // Keep displayed names on transient network failures; never reuse another space's profiles.
      }
      if (!controller.signal.aborted)
        timer = setTimeout(() => void load(), 30000);
    }
    void load();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [workspaceId, key]);
  return state.workspaceId === workspaceId && key ? state.people : {};
}
