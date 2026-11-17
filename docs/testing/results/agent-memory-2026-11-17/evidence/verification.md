# Agent memory functional verification — 2026-11-17

- Agent tests: 8 files, 102 tests passed (`npm test -- --maxWorkers=2 src/agent`). Final run: 11:04 local time.
- TypeScript and Vite production build passed. Existing large-chunk warnings remain.
- Browser: real Chromium, React panel, LangGraph, native IndexedDB and Web Locks. 5 scenarios passed; see `report.json` and `session-reference.png`.
- Source history persisted; second session read and selected exact original messages through the two actual tools.
- Reload restored history/provenance without restoring provider key or persisting the fixture business token.
- Compaction removed a reference from the next request while retaining the original snapshot.
- A second tab could not execute a concurrently locked session.
- Model endpoint used a deterministic OpenAI-compatible SSE fixture. No real model-provider call or business backend journey was performed in this round. No load testing.
- Test-only findings fixed: asynchronous checkbox feedback, repeated reads accidentally matching previously-pruned output, and fixture ordering when two sessions share a millisecond.
- No server infrastructure was started. The temporary Vite process and browser were closed by the script.

Source, assumptions and reproduction commands: `docs/agent-memory.md`.
