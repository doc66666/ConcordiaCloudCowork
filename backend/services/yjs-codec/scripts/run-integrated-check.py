#!/usr/bin/env python3
"""Explicitly user-approved integrated lifecycle fallback (2026-10-20).

Same sampled 2 GiB process-tree / 3 GiB system reserve / 10 GiB disk stop lines.
Not a cgroup or hard memory limit. All services and tests must be descendants
of one foreground orchestrator in this execution invocation. Never start
external services outside this tree. Original run-cloud-check.sh unchanged.
"""
import argparse
import ctypes
import json
import os
import pathlib
import signal
import stat
import subprocess
import sys
import time

GIB = 1024 ** 3


class PeerHeartbeat:
    """Fail closed if another independent supervisor stops sampling.

    The peer appends one resource sample per second. Observe file changes with
    our own monotonic clock instead of comparing wall-clock timestamps. Neither
    an optional diagnostic nor peer failure extends the cleanup deadline.
    """
    def __init__(self, path, started):
        self.path = pathlib.Path(path)
        self.last_change = started
        self.identity = None
        self.signature = None

    def check(self, now):
        try:
            info = self.path.lstat()
        except FileNotFoundError:
            if self.signature is not None:
                return "PEER_HEARTBEAT_LOST"
            return "PEER_HEARTBEAT_MISSING" if now - self.last_change >= 5 else None
        if not stat.S_ISREG(info.st_mode):
            raise RuntimeError("Peer heartbeat must be a regular, non-symlink file")
        identity = (info.st_dev, info.st_ino)
        if self.identity is not None and identity != self.identity:
            return "PEER_HEARTBEAT_REPLACED"
        signature = (info.st_size, info.st_mtime_ns)
        if info.st_size > 0 and signature != self.signature:
            self.identity = identity
            self.signature = signature
            self.last_change = now
        return "PEER_HEARTBEAT_STALE" if now - self.last_change >= 5 else None


def processes():
    result = {}
    for entry in pathlib.Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        try:
            raw = (entry / "stat").read_text()
            rest = raw[raw.rfind(")") + 2:].split()
            # stat fields: state=3, ppid=4, pgrp=5, session=6, rss=24.
            result[int(entry.name)] = {
                "state": rest[0], "ppid": int(rest[1]), "pgrp": int(rest[2]),
                "session": int(rest[3]), "start_ticks": int(rest[19]),
                "rss": int(rest[21]) * os.sysconf("SC_PAGE_SIZE"),
                "cpu_ticks": int(rest[11]) + int(rest[12]),
                "comm": raw[raw.find("(") + 1:raw.rfind(")")],
            }
        except (FileNotFoundError, ProcessLookupError):
            continue  # A short-lived process exited during enumeration.
    if os.getpid() not in result:
        raise RuntimeError("Cannot inspect supervisor /proc entry")
    return result


def members(table, pgid, tracked):
    selected = {pid for pid, p in table.items()
                if p["ppid"] == os.getpid() or p["pgrp"] == pgid or p["session"] == pgid
                or tracked.get(pid, {}).get("start_ticks") == p["start_ticks"]}
    while True:
        expanded = selected | {pid for pid, p in table.items() if p["ppid"] in selected}
        if selected == expanded:
            break
        selected = expanded
    # Exited zombies hold no workload memory and cannot be signalled to progress.
    return {pid for pid in selected if table[pid]["state"] != "Z"}


def resources(directory):
    info = {}
    for line in pathlib.Path("/proc/meminfo").read_text().splitlines():
        key, value = line.split(":", 1)
        info[key] = int(value.strip().split()[0]) * 1024
    fs = os.statvfs(directory)
    return info["MemAvailable"], fs.f_bavail * fs.f_frsize


def remember(table, alive, tracked):
    for pid in alive:
        if tracked.get(pid, {}).get("start_ticks") == table[pid]["start_ticks"]:
            continue
        try:
            fd = os.pidfd_open(pid)
            # Validate identity after opening the handle; never signal a bare PID.
            current = processes().get(pid)
            if current is None or current["start_ticks"] != table[pid]["start_ticks"]:
                os.close(fd)
                continue
            old = tracked.get(pid)
            if old:
                os.close(old["fd"])
            tracked[pid] = {"start_ticks": current["start_ticks"], "fd": fd}
        except ProcessLookupError:
            continue


def signal_tracked(tracked, sig):
    errors = []
    for record in tracked.values():
        try:
            signal.pidfd_send_signal(record["fd"], sig)
        except ProcessLookupError:
            pass
        except OSError as error:
            errors.append(repr(error))
    return errors


def command_finished(proc):
    # Do not reap the leader before cleanup; retain its identity while inspecting
    # the original session. Reaping early allows eventual numeric PGID reuse.
    return os.waitid(os.P_PID, proc.pid,
                     os.WEXITED | os.WNOHANG | os.WNOWAIT) is not None


def terminate(proc, tracked):
    for sig, grace in ((signal.SIGTERM, 5), (signal.SIGKILL, 5)):
        deadline = time.monotonic() + grace
        while time.monotonic() < deadline:
            table = processes()
            alive = members(table, proc.pid, tracked)
            remember(table, alive, tracked)
            if not alive:
                return True
            errors = signal_tracked(tracked, sig)
            if errors:
                raise RuntimeError("Some pidfd signals failed: " + "; ".join(errors))
            time.sleep(0.2)
    return not members(processes(), proc.pid, tracked)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--output", required=True)
    ap.add_argument("--cwd", required=True)
    ap.add_argument("--timeout", type=float, default=1200)
    # Default remains the original conservative budget; explicit expansion to at most 4096 MiB was user-authorized.
    ap.add_argument("--rss-limit-mib", type=int, default=2048)
    ap.add_argument("--available-floor-mib", type=int, choices=(3072,), default=3072)
    ap.add_argument("--peer-heartbeat", help="Other supervisor's resources.jsonl; stop after 5 seconds without a new sample")
    ap.add_argument("command", nargs=argparse.REMAINDER)
    a = ap.parse_args()
    command = a.command[1:] if a.command[:1] == ["--"] else a.command
    if not command or not (0 < a.timeout <= 1800) or not (0 < a.rss_limit_mib <= 4096):
        ap.error("Require command, timeout <=1800s, and RSS limit <=4096 MiB")
    output = pathlib.Path(a.output)
    if a.peer_heartbeat and pathlib.Path(a.peer_heartbeat).absolute() == (output / "resources.jsonl").absolute():
        ap.error("Peer heartbeat cannot be this supervisor's own resource file")
    output.mkdir(parents=True, exist_ok=False)
    baseline_available, baseline_disk = resources(a.cwd)
    if baseline_available < 5632 * 1024 ** 2 or baseline_disk < 10 * GIB:
        (output / "result.json").write_text(json.dumps({
            "status": "PRECHECK_ABORT", "available": baseline_available,
            "disk_free": baseline_disk, "exit_code": 99
        }, indent=2))
        return 99
    # Retain orphaned, internally setsid() PostgreSQL children under this supervisor.
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(36, 1, 0, 0, 0) != 0:  # PR_SET_CHILD_SUBREAPER
        raise OSError(ctypes.get_errno(), "Cannot enable dedicated child subreaper")
    processes()  # Require monitor support before starting any workload.
    check_fd = os.pidfd_open(os.getpid())
    signal.pidfd_send_signal(check_fd, 0)
    os.close(check_fd)  # Require identity-safe signalling before starting.
    start = time.monotonic()
    peer = PeerHeartbeat(a.peer_heartbeat, start) if a.peer_heartbeat else None
    tracked = {}
    peak_rss = 0
    min_available = baseline_available
    min_disk = baseline_disk
    reason = None
    proc = None
    cleanup = False
    interrupted = False

    def interrupt(signum, _):
        nonlocal interrupted
        interrupted = True

    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGINT, interrupt)
    (output / "command.json").write_text(json.dumps({
        "command": command, "cwd": a.cwd, "timeout_seconds": a.timeout,
        "rss_limit_bytes": a.rss_limit_mib * 1024 ** 2,
        "minimum_available_bytes": a.available_floor_mib * 1024 ** 2, "minimum_disk_bytes": 10 * GIB,
        "sample_interval_seconds": 1, "hard_memory_limit": False,
        "peer_heartbeat": a.peer_heartbeat, "peer_heartbeat_timeout_seconds": 5 if peer else None,
        "startup_minimum_available_bytes": 5632 * 1024 ** 2,
        "purpose": "approved integrated lifecycle: all dependency and test descendants in one invocation"
    }, indent=2))
    try:
        with (output / "command.log").open("wb") as log, \
                (output / "resources.jsonl").open("w", buffering=1) as samples:
            proc = subprocess.Popen(command, cwd=a.cwd, stdout=log, stderr=subprocess.STDOUT,
                                    start_new_session=True, preexec_fn=lambda: os.nice(max(0, 10 - os.getpriority(os.PRIO_PROCESS, 0))))
            tracked[proc.pid] = {"start_ticks": None, "fd": os.pidfd_open(proc.pid)}
            while True:
                table = processes()
                alive = members(table, proc.pid, tracked)
                remember(table, alive, tracked)
                # Account for this supervisor without adding it to cleanup ownership.
                measured = alive | {os.getpid()}
                rss = sum(table[pid]["rss"] for pid in measured)
                available, disk = resources(a.cwd)
                elapsed = time.monotonic() - start
                peak_rss = max(peak_rss, rss)
                min_available = min(min_available, available)
                min_disk = min(min_disk, disk)
                samples.write(json.dumps({
                    "elapsed_seconds": round(elapsed, 3),
                    "tree_rss_bytes": rss, "mem_available_bytes": available,
                    "disk_free_bytes": disk, "pids": sorted(measured),
                    "owned_pids": sorted(alive), "supervisor_pid": os.getpid(),
                    "processes": [{"pid": pid, **table[pid]} for pid in sorted(measured)],
                    "clock_ticks_per_second": os.sysconf("SC_CLK_TCK")
                }) + "\n")
                if (output / "cancel.request").exists():
                    reason = "USER_CANCELLED"
                elif interrupted:
                    reason = "INTERRUPTED"
                elif available < a.available_floor_mib * 1024 ** 2:
                    reason = "MEMAVAILABLE_BELOW_FLOOR"
                elif rss > a.rss_limit_mib * 1024 ** 2:
                    reason = "TREE_RSS_LIMIT"
                elif disk < 10 * GIB:
                    reason = "DISK_LT_10GIB"
                elif (output / "command.log").stat().st_size > 32 * 1024 ** 2:
                    reason = "COMMAND_LOG_GT_32MIB"
                elif elapsed > a.timeout:
                    reason = "TIMEOUT"
                elif peer is not None:
                    reason = peer.check(time.monotonic())
                if reason or command_finished(proc):
                    break
                time.sleep(1)
    except Exception as error:
        reason = "MONITOR_OR_RUNNER_FAILURE: " + repr(error)
    finally:
        if proc is not None:
            try:
                cleanup = terminate(proc, tracked)
            except Exception as error:
                reason = "CLEANUP_UNVERIFIABLE: " + repr(error)
                signal_tracked(tracked, signal.SIGKILL)
            if command_finished(proc):
                proc.wait()
        # Reap only our adopted exited children after recording leader status.
        while True:
            try:
                if os.waitpid(-1, os.WNOHANG)[0] == 0:
                    break
            except ChildProcessError:
                break
        for record in tracked.values():
            try:
                os.close(record["fd"])
            except OSError:
                pass
    if not cleanup:
        reason = reason or "CLEANUP_UNVERIFIABLE"
    code = 99 if reason else proc.returncode
    result = {
        "status": "ABORTED" if reason else ("PASS" if code == 0 else "COMMAND_FAILED"),
        "reason": reason, "exit_code": code,
        "command_return_code": proc.returncode if proc else None,
        "elapsed_seconds": round(time.monotonic() - start, 3),
        "peak_tree_rss_bytes": peak_rss, "minimum_mem_available_bytes": min_available,
        "minimum_disk_free_bytes": min_disk, "cleanup_verified": cleanup,
        "sample_interval_seconds": 1, "hard_memory_limit": False,
        "peer_heartbeat": a.peer_heartbeat, "peer_heartbeat_timeout_seconds": 5 if peer else None,
    }
    (output / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result), flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main())
