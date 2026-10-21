#!/usr/bin/env python3
"""Bounded supervisor-only smoke tests. Does not start Redis, PG, Java or load.

Usage: python tools/guard-smoke/run.py --output NEW_FRESH_DIRECTORY
Stops at the first failure. All injected signals use identity-bound pidfds.
"""
import argparse
import ctypes
import importlib.util
import json
import os
import pathlib
import signal
import subprocess
import sys
import time

HERE = pathlib.Path(__file__).resolve().parent
BASE = pathlib.Path(os.environ["CONCORDIA_TEST_ROOT"]).resolve()
GUARD = BASE / "repo/backend/services/yjs-codec/scripts/run-integrated-check.py"
spec = importlib.util.spec_from_file_location("reviewed_guard", GUARD)
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


def read_json(path):
    return json.loads(path.read_text()) if path.is_file() else None


def run_case(root, mode):
    directory = root / mode
    directory.mkdir()
    outer_dir, inner_dir = directory / "outer", directory / "inner"
    payload_info = directory / "payload.json"
    common = [sys.executable, str(GUARD), "--cwd", str(BASE),
              "--rss-limit-mib", "4096", "--available-floor-mib", "3072"]
    inner = common + ["--output", str(inner_dir), "--timeout", "25",
                      "--peer-heartbeat", str(outer_dir / "resources.jsonl"), "--",
                      sys.executable, str(HERE / "payload.py"), str(payload_info), mode]
    command = common + ["--output", str(outer_dir), "--timeout", "30",
                        "--peer-heartbeat", str(inner_dir / "resources.jsonl"), "--", *inner]
    tracked, injected, fallback_used = {}, False, False
    proc = None
    started = time.monotonic()
    result = {"case": mode, "status": "FAILED"}
    try:
        with (directory / "console.log").open("wb") as log:
            proc = subprocess.Popen(command, cwd=BASE, stdout=log, stderr=subprocess.STDOUT,
                                    start_new_session=True)
            tracked[proc.pid] = {"start_ticks": None, "fd": os.pidfd_open(proc.pid)}
            deadline = time.monotonic() + 40
            while True:
                if time.monotonic() >= deadline:
                    raise RuntimeError("Smoke deadline exceeded; bounded emergency cleanup follows")
                table = guard.processes()
                alive = guard.members(table, proc.pid, tracked)
                guard.remember(table, alive, tracked)
                ready = payload_info.is_file() and all(
                    (d / "resources.jsonl").is_file() and (d / "resources.jsonl").stat().st_size > 0
                    for d in (outer_dir, inner_dir))
                if ready and not injected:
                    payload = read_json(payload_info)
                    if not all(pid in tracked for pid in payload.values()):
                        time.sleep(0.1)
                        continue
                    inner_pids = [pid for pid in alive if table[pid]["ppid"] == proc.pid]
                    if len(inner_pids) != 1:
                        raise RuntimeError("Cannot uniquely identify owned inner supervisor")
                    target = proc.pid if mode == "outer-killed" else inner_pids[0]
                    if mode != "success":
                        sig = signal.SIGSTOP if mode == "stalled-heartbeat" else signal.SIGKILL
                        signal.pidfd_send_signal(tracked[target]["fd"], sig)
                        result.update(injected_pid=target, injected_signal=sig.name)
                    injected = True
                if not alive:
                    break
                time.sleep(0.1)
        if not injected:
            raise RuntimeError("Fixture did not become ready; inspect console and precheck results")
        outer_result = read_json(outer_dir / "result.json")
        inner_result = read_json(inner_dir / "result.json")
        result.update(outer=outer_result, inner=inner_result)
        if mode == "success":
            assert all(r and r["status"] == "PASS" and r["cleanup_verified"]
                       for r in (outer_result, inner_result)), "Ordinary success failed"
        elif mode == "lost-inner":
            assert outer_result and outer_result["status"] == "COMMAND_FAILED", "Inner death not reported"
            assert outer_result["command_return_code"] == -signal.SIGKILL
            assert outer_result["cleanup_verified"], "Outer did not clean lost inner's descendants"
        elif mode == "stalled-heartbeat":
            assert outer_result and outer_result["reason"] == "PEER_HEARTBEAT_STALE"
            assert outer_result["cleanup_verified"], "Outer did not clean stalled inner's descendants"
        elif mode == "outer-killed":
            assert inner_result and inner_result["reason"] == "PEER_HEARTBEAT_STALE"
            assert inner_result["cleanup_verified"], "Inner did not clean after outer death"
        result.update(status="PASS", all_owned_live_processes_exited=True)
    except Exception as error:
        result["error"] = repr(error)
    finally:
        if proc is not None:
            try:
                table = guard.processes()
                remaining = guard.members(table, proc.pid, tracked)
                if remaining:
                    fallback_used = True
                    result["emergency_cleanup_verified"] = guard.terminate(proc, tracked)
                if guard.command_finished(proc):
                    proc.wait()
            except Exception as error:
                result["cleanup_error"] = repr(error)
                guard.signal_tracked(tracked, signal.SIGKILL)
                fallback_used = True
        while True:
            try:
                if os.waitpid(-1, os.WNOHANG)[0] == 0:
                    break
            except ChildProcessError:
                break
        for record in tracked.values():
            os.close(record["fd"])
        result["harness_emergency_cleanup_used"] = fallback_used
        if fallback_used:
            result["status"] = "FAILED"
        result["elapsed_seconds"] = round(time.monotonic() - started, 3)
        (directory / "smoke-result.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--output", required=True)
    args = ap.parse_args()
    output = pathlib.Path(args.output).resolve()
    output.relative_to(BASE)
    output.mkdir(parents=True, exist_ok=False)
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(36, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), "Smoke harness needs orphan adoption for verification")
    results = []
    for mode in ("success", "lost-inner", "stalled-heartbeat", "outer-killed"):
        result = run_case(output, mode)
        results.append(result)
        print(json.dumps(result), flush=True)
        (output / "summary.json").write_text(json.dumps(results, indent=2) + "\n")
        if result["status"] != "PASS":
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
