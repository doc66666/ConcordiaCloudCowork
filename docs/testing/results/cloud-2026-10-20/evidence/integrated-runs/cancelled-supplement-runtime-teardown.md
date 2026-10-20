# Canceled snapshot supplement: runtime teardown evidence

## Conclusion

The supplemental 120-second run was canceled, not completed. Its own supervisor and lifecycle cleanup remain **unverified**: neither final `monitor/result.json` nor `lifecycle-result.json` was produced. Do not backfill a successful cleanup result or use this run as snapshot-convergence evidence.

Separately, the default isolated execution mode, terminal session completion, version-matched sandbox implementation, Linux PID-namespace semantics, and the same-operation cancellation probe support the inference that sandbox/kernel teardown left **no residual owned processes**. This conclusion does **not** use the absence of old PIDs in a fresh exec's process list. It is runtime teardown evidence, not graceful application shutdown or a per-descendant `wait()` attestation.

## Exact retained invocation and tool outcomes

BASE was `/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z`.

The parent reported this exact workload-launch tail of the original `exec_command` shell command. Earlier patch/edit/commit shell steps are intentionally not reconstructed:

```sh
REPO="$BASE/repo"; RUN="$BASE/integrated-runs/load-spread-hot16-50-120-snapshot"; INTEGRATED_SNAPSHOT_CONVERGENCE_SECONDS=60 python "$REPO/backend/services/yjs-codec/scripts/run-integrated-check.py" --output "$RUN/monitor" --cwd "$REPO" --timeout 360 -- python "$REPO/backend/services/yjs-codec/scripts/run-integrated-lifecycle.py" "$BASE" "$RUN" load-spread-hot16-50-120
```

The tool call specified `yield_time_ms: 1000` and `max_output_tokens: 1000`; `sandbox_permissions` and `tty` were omitted, using defaults. The tool returned `Process running with session ID 84281`.

Cancellation, reported at 16:03:14 in the task conversation:

```json
{"session_id":84281,"chars":"\u0003","yield_time_ms":1000,"max_output_tokens":1000}
```

The tool returned `Process exited with code 130`, with wall time `0.0184` seconds. A subsequent exact poll:

```json
{"session_id":84281,"chars":"","yield_time_ms":1000,"max_output_tokens":1000}
```

returned `write_stdin failed: Unknown process id 84281`.

Source of these exact tool-call details: parent task message supplied during this review. The retained `load-spread-hot16-50-120-snapshot/monitor/command.json` independently records the exact Python workload argv and its 360-second timeout, 2-GiB RSS stop, 3-GiB available-memory reserve and 10-GiB disk reserve. The last monitor sample is at 33.078 seconds, with 33 live tracked PIDs and 1,874,964,480 bytes tree RSS. No later monitor completion record exists.

## Runtime implementation evidence

Read-only inspection found `/proc/1/exe` resolving to `/opt/codex/bin/codex` in a default exec, with the sandbox acting as namespace PID 1. `/opt/codex/version` and `/opt/codex/codex-package.json` both identify version **0.163.0**, target `x86_64-unknown-linux-musl`.

The matching official source tag establishes the relevant execution behavior:

- [Codex 0.163.0 sandbox launch](https://github.com/openai/codex/blob/rust-v0.163.0/codex-rs/linux-sandbox/src/linux_run_main.rs#L228-L249): the inner sandbox forks the requested command, waits for that command's exit, then exits with the child's wait status.
- [Exit-status propagation](https://github.com/openai/codex/blob/rust-v0.163.0/codex-rs/linux-sandbox/src/linux_run_main.rs#L1302-L1315): exit and signal statuses terminate the sandbox helper.
- [PID-isolation arguments](https://github.com/openai/codex/blob/rust-v0.163.0/codex-rs/linux-sandbox/src/bwrap.rs#L340-L372): the default launcher uses `--die-with-parent`, `--unshare-pid`, and a corresponding `/proc` view. PID inheritance requires a distinct trusted startup option.
- [Linux PID-namespace semantics](https://man7.org/linux/man-pages/man7/pid_namespaces.7.html): when a namespace's init process terminates, the kernel kills the namespace's remaining processes. Starting a new session with `setsid()` does not move a process into another PID namespace.

The original tool call used default sandbox options, not an inherited-PID or escalated launch. Version-matched source plus observed execution mode supports the teardown inference; it is not a retrospective inspection of the original namespace. Numeric namespace inode/PID values must not be treated as durable cross-execution identities.

## Same-operation cancellation probe

Read-only review also inspected the parent's bounded probe implementation at `../tools/cancellation-namespace-fixture.py` and these retained artifacts:

- `cancel-namespace-probe/runtime.json`: namespace `pid:[4026532380]`, PID-1 executable `/opt/codex/bin/codex`, PID-1 comm `codex`, probe PID 7.
- `cancel-namespace-probe/verification.json`: the same Ctrl-C operation returned exit 130 immediately, and the separately sessioned descendant's heartbeat stopped before its 20-second deadline.
- The verification records `heartbeat_before == heartbeat_after == 1792512467.1967788`, unchanged for a two-second observation; `checked_at_unix` is `1792512475.9378653`.

The probe starts its heartbeat child with `start_new_session=True`; the child otherwise writes every 0.1 seconds for 20 seconds. Thus it specifically corroborates termination beyond the foreground process group. The heartbeat observation is corroborating runtime evidence, not an individual child exit-status record. Raw timestamps above are preserved as recorded, without reconciling them to the conversation clock.

## Continuation and accounting

Preserve the canceled run's artifacts and classify it as interrupted with supervisor cleanup unverified. A new guarded run may use the sandbox-teardown evidence above, followed by a fresh in-invocation memory/disk baseline; never claim that a new namespace's empty process listing proved cleanup. Do not send signals using old numeric PIDs from another exec. Future planned stops should request supervisor-controlled shutdown so its own final cleanup evidence can be written.

This review launched no workloads, sent no signals, and changed no checkout files. It only wrote this evidence note and reviewed retained artifacts, installed runtime metadata, and official source.
