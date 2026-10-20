#!/usr/bin/env python3
"""One explicitly owned sharded-worker SIGKILL. No shell, service launch, or broad PID kill.

Must be started by the same supervised phase shell that launches Maven. This observer
only proves a single targeted injection and observed worker exit, NOT case cleanup.
No fallback from pidfd and no retry of an uncertain signal operation are permitted.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import select
import signal
import stat
import sys
import time
import uuid

TIMEOUT_SECONDS = 120
MAX_SIGNAL_LATENESS_MS = 250
MAX_JSON_BYTES = 1_048_576


class Refuse(RuntimeError):
    pass


class Cancelled(RuntimeError):
    pass


def monotonic_ms():
    return time.monotonic_ns() / 1_000_000


def read_process(pid):
    """Read only non-secret identity metadata; never inspect process environments."""
    proc = Path('/proc') / str(pid)
    raw = (proc / 'stat').read_text()
    tail = raw[raw.rfind(')') + 2:].split()
    if len(tail) < 20:
        raise Refuse(f'Incomplete /proc identity for PID {pid}')
    uid_line = next(line for line in (proc / 'status').read_text().splitlines() if line.startswith('Uid:'))
    uids = [int(value) for value in uid_line.split()[1:]]
    argv_bytes = (proc / 'cmdline').read_bytes()
    if len(argv_bytes) > 262_144:
        raise Refuse('Unexpectedly large process command line')
    argv = [value.decode('utf-8', errors='strict') for value in argv_bytes.split(b'\0') if value]
    return {'pid': pid, 'ppid': int(tail[1]), 'startTicks': int(tail[19]), 'state': tail[0],
            'realUid': uids[0], 'effectiveUid': uids[1], 'argv': argv,
            'cwd': os.readlink(proc / 'cwd'), 'executable': str((proc / 'exe').resolve(strict=True))}


def same_identity(actual, expected):
    return actual['pid'] == expected['pid'] and actual['startTicks'] == expected['startTicks']


def owned(snapshot):
    return snapshot['realUid'] == os.getuid() and snapshot['effectiveUid'] == os.geteuid()


def under_owner(snapshot, owner):
    current = snapshot
    for _ in range(64):
        if current['pid'] == owner['pid']:
            return same_identity(current, owner)
        if current['ppid'] <= 1 or current['ppid'] == current['pid']:
            return False
        try:
            current = read_process(current['ppid'])
        except (OSError, ValueError, StopIteration):
            return False
    return False


def argument_path(value, cwd):
    if value.startswith('-'):
        return None
    try:
        return str((Path(cwd) / value).resolve(strict=True))
    except OSError:
        return None


def matches_node(snapshot, node, script, config=None):
    argv = snapshot['argv']
    suffix = 2 if config is not None else 1
    if not owned(snapshot) or snapshot['state'] in ('Z', 'X') or len(argv) < suffix + 1:
        return False
    if snapshot['executable'] != str(node):
        return False
    flags = argv[1:-suffix]
    expected = [['--max-old-space-size=256']] if config is not None else [
        ['--max-old-space-size=256', '--v8-pool-size=1'],
        ['--max-old-space-size=384', '--v8-pool-size=1']]
    if flags not in expected:
        return False
    if argument_path(argv[-suffix], snapshot['cwd']) != str(script):
        return False
    return config is None or argument_path(argv[-1], snapshot['cwd']) == str(config)


def file_snapshot(file, max_bytes=MAX_JSON_BYTES):
    st = file.lstat()
    if not stat.S_ISREG(st.st_mode) or st.st_uid != os.geteuid() or st.st_size > max_bytes:
        raise Refuse(f'Non-regular, wrong-owner, or oversized evidence file: {file}')
    with file.open('rb') as stream:
        payload = stream.read(max_bytes + 1)
    if len(payload) > max_bytes:
        raise Refuse(f'Oversized evidence read: {file}')
    after = file.lstat()
    before_id = (st.st_dev, st.st_ino, st.st_mtime_ns, st.st_size)
    after_id = (after.st_dev, after.st_ino, after.st_mtime_ns, after.st_size)
    if before_id != after_id or len(payload) != st.st_size:
        raise Refuse(f'File changed while reading: {file}')
    return {'path': str(file), 'device': st.st_dev, 'inode': st.st_ino, 'mtimeNs': st.st_mtime_ns,
            'size': st.st_size, 'sha256': hashlib.sha256(payload).hexdigest()}, payload


def unchanged(file, expected):
    actual, payload = file_snapshot(file)
    if actual != expected:
        raise Refuse(f'Bound file identity/content changed: {file}')
    return payload


def fresh_configs(root, marker_mtime_ns):
    candidates = []
    for entry in root.iterdir():
        if entry.is_symlink() or not entry.is_dir() or not re.fullmatch(r'it-[a-z0-9-]{1,29}', entry.name):
            continue
        candidate = entry / 'config.json'
        try:
            st = candidate.lstat()
        except FileNotFoundError:
            continue
        if st.st_mtime_ns >= marker_mtime_ns:
            candidates.append(candidate)
    return sorted(candidates)


def unique_bound_config(root, marker_mtime_ns, expected):
    candidates = fresh_configs(root, marker_mtime_ns)
    if candidates != [expected]:
        raise Refuse(f'Fresh config is no longer unique/bound: {[str(p) for p in candidates]}')


def alive(fd):
    poll = select.poll()
    poll.register(fd, select.POLLIN | select.POLLHUP | select.POLLERR)
    return not poll.poll(0)


def bind_pidfd(snapshot):
    fd = os.pidfd_open(snapshot['pid'], 0)
    try:
        current = read_process(snapshot['pid'])
        if not same_identity(current, snapshot) or not alive(fd):
            raise Refuse('PID changed or exited during pidfd binding')
        return fd
    except BaseException:
        os.close(fd)
        raise


def atomic_evidence(file, evidence):
    evidence['updatedAtUtc'] = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())
    temporary = file.with_name(file.name + '.' + str(os.getpid()) + '.' + uuid.uuid4().hex + '.tmp')
    payload = json.dumps(evidence, indent=2, ensure_ascii=False, allow_nan=False) + '\n'
    with temporary.open('x', encoding='utf-8') as stream:
        stream.write(payload)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temporary, file)


def hard_timeout(_signum, _frame):
    raise Refuse('120-second hard observer deadline exceeded; no signal retry')


def cancelled(signum, _frame):
    raise Cancelled(f'Observer cancelled by signal {signum}; no additional injection attempted')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runs-root', required=True, type=Path)
    parser.add_argument('--marker', required=True, type=Path)
    parser.add_argument('--coordinator-script', required=True, type=Path)
    parser.add_argument('--worker-script', required=True, type=Path)
    parser.add_argument('--node-executable', required=True, type=Path)
    parser.add_argument('--owner-pid', required=True, type=int, help='PID of the exact supervising phase shell ($$)')
    parser.add_argument('--seconds', required=True, type=int, choices=(5, 20))
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    started = monotonic_ms()
    deadline = started + TIMEOUT_SECONDS * 1000
    evidence_file = args.evidence.absolute()
    evidence = {'schema': 'bounded-sharded-worker-crash-v1', 'status': 'STARTING',
                'observerPid': os.getpid(), 'startedMonotonicMs': started, 'timeoutSeconds': TIMEOUT_SECONDS,
                'signalAttempted': False, 'signalAccepted': False, 'workerExitObserved': False,
                'signalNumber': int(signal.SIGKILL), 'signalCalls': 0, 'caseCleanupValidated': False,
                'limitations': ['Injection/worker-exit evidence only. Parent must separately verify whole-case failure and all cleanup.',
                                'No coordinator SIGKILL or host-loss coverage. No signal retry or PID fallback.']}
    fds = []
    reserved = False
    alarm_armed = False
    try:
        # Exclusive reservation prevents two observer invocations reusing this evidence target.
        fd = os.open(evidence_file, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        os.close(fd)
        reserved = True
        atomic_evidence(evidence_file, evidence)
        if sys.platform != 'linux' or not hasattr(os, 'pidfd_open') or not hasattr(signal, 'pidfd_send_signal'):
            raise Refuse('Linux Python pidfd_open + pidfd_send_signal are required; no PID-kill fallback')
        for sig in (signal.SIGTERM, signal.SIGINT):
            signal.signal(sig, cancelled)
        signal.signal(signal.SIGALRM, hard_timeout)
        signal.setitimer(signal.ITIMER_REAL, max(.001, (deadline - monotonic_ms()) / 1000))
        alarm_armed = True
        root = args.runs_root.resolve(strict=True)
        marker = args.marker.resolve(strict=True)
        coordinator_script = args.coordinator_script.resolve(strict=True)
        worker_script = args.worker_script.resolve(strict=True)
        node = args.node_executable.resolve(strict=True)
        if coordinator_script.name != 'cluster-load-sharded.mjs' or worker_script.name != 'worker.mjs' or worker_script.parent != coordinator_script.parent:
            raise Refuse('Expected sibling sharded coordinator/worker scripts')
        for file in (coordinator_script, worker_script, node):
            if not file.is_file():
                raise Refuse(f'Not a regular script/executable: {file}')
        coordinator_source, _ = file_snapshot(coordinator_script)
        worker_source, _ = file_snapshot(worker_script)
        marker_info, _ = file_snapshot(marker, 1024)
        marker_age_ms = (time.time_ns() - marker_info['mtimeNs']) / 1_000_000
        if marker_age_ms < -1000 or marker_age_ms > 10000:
            raise Refuse('Marker must have been freshly created by this phase within the last 10 seconds')
        owner = read_process(args.owner_pid)
        self_identity = read_process(os.getpid())
        if not owned(owner) or not under_owner(self_identity, owner) or owner['pid'] == self_identity['pid']:
            raise Refuse('Observer is not a descendant of the explicitly bound same-user phase owner')
        owner_fd = bind_pidfd(owner)
        fds.append(owner_fd)
        evidence.update({'owner': owner, 'runsRoot': str(root), 'marker': marker_info,
                         'coordinatorScript': str(coordinator_script), 'workerScript': str(worker_script),
                         'nodeExecutable': str(node), 'coordinatorSource': coordinator_source, 'workerSource': worker_source,
                         'status': 'WAITING_FOR_UNIQUE_CONFIG'})
        atomic_evidence(evidence_file, evidence)
        config_file = None
        config_info = None
        config = None
        while monotonic_ms() < deadline:
            if not alive(owner_fd):
                raise Refuse('Owning phase exited before injection')
            unchanged(marker, marker_info)
            candidates = fresh_configs(root, marker_info['mtimeNs'])
            if len(candidates) > 1:
                raise Refuse(f'Ambiguous fresh configs after marker: {[str(p) for p in candidates]}')
            if not candidates:
                time.sleep(.1)
                continue
            try:
                config_info, payload = file_snapshot(candidates[0])
                config = json.loads(payload)
            except (json.JSONDecodeError, UnicodeDecodeError):
                time.sleep(.05)
                continue
            config_file = candidates[0].resolve(strict=True)
            if config.get('scope') != config_file.parent.name or Path(config.get('output', '')).resolve() != config_file.parent:
                raise Refuse('Fresh scope/output does not match its exact config directory')
            cases = config.get('cases')
            if not isinstance(cases, list) or len(cases) != 1:
                raise Refuse('Crash observer accepts exactly one fresh case')
            plan = cases[0]
            required = {'name': 'hot100-100', 'clients': 100, 'documents': 1, 'rate': 100,
                        'seconds': args.seconds, 'warmupSeconds': 5}
            if any(plan.get(key) != value for key, value in required.items()):
                raise Refuse(f'Only the explicit 100/100/{args.seconds} + 5 s warmup crash fixture is allowed')
            shards = config.get('sharding', {}).get('workers')
            worker_heap = config.get('sharding', {}).get('workerHeapMiB')
            if shards not in (2, 4) or worker_heap not in (256, 384):
                raise Refuse('Missing/invalid explicit bounded sharding config')
            if config.get('routing') not in ('affinity', 'spread') or config.get('router', {}).get('routing') != config['routing']:
                raise Refuse('Crash fixture requires explicit matching affinity/spread router evidence')
            break
        if config_file is None:
            raise Refuse('120-second observer timeout before a unique fresh config appeared')
        evidence.update({'config': config_info, 'scope': config['scope'], 'plan': plan,
                         'expectedWorkers': shards, 'status': 'WAITING_FOR_EXACT_COORDINATOR'})
        atomic_evidence(evidence_file, evidence)
        coordinator = None
        worker = None
        clock_file = config_file.parent / ('0-' + plan['name'] + '-sharded') / 'common-clock.json'
        while monotonic_ms() < deadline:
            unchanged(marker, marker_info)
            unchanged(config_file, config_info)
            unique_bound_config(root, marker_info['mtimeNs'], config_file)
            if not alive(owner_fd):
                raise Refuse('Owning phase exited before worker binding')
            matches = []
            snapshots = []
            for entry in Path('/proc').iterdir():
                if not entry.name.isdigit():
                    continue
                try:
                    snap = read_process(int(entry.name))
                except (OSError, ValueError, UnicodeDecodeError, StopIteration):
                    continue
                snapshots.append(snap)
                if matches_node(snap, node, coordinator_script, config_file) and under_owner(snap, owner):
                    matches.append(snap)
            if len(matches) > 1:
                raise Refuse('More than one exact coordinator under the bound phase owner')
            if not matches:
                time.sleep(.1)
                continue
            current = matches[0]
            if '--max-old-space-size=256' not in current['argv']:
                raise Refuse('Coordinator heap does not match the bounded Java integration')
            workers = [snap for snap in snapshots if snap['ppid'] == current['pid'] and matches_node(snap, node, worker_script)]
            if len(workers) > shards:
                raise Refuse('Unexpected extra exact workers under the coordinator')
            if len(workers) != shards or not clock_file.exists():
                time.sleep(.05)
                continue
            for child in workers:
                if f'--max-old-space-size={worker_heap}' not in child['argv'] or '--v8-pool-size=1' not in child['argv']:
                    raise Refuse('Worker heap/thread flags differ from bound config')
            coordinator = current
            worker = min(workers, key=lambda item: (item['startTicks'], item['pid']))
            coordinator_fd = bind_pidfd(coordinator)
            fds.append(coordinator_fd)
            worker_fd = bind_pidfd(worker)
            fds.append(worker_fd)
            clock_info, clock_payload = file_snapshot(clock_file)
            clock = json.loads(clock_payload)
            times = [clock.get(key) for key in ('startMs', 'measurementStartMs', 'measurementEndMs')]
            if any(not isinstance(value, (int, float)) or isinstance(value, bool) or not math.isfinite(value) or value <= 0 for value in times):
                raise Refuse('Invalid common monotonic clock evidence')
            if abs(times[1] - times[0] - 5000) > .01 or abs(times[2] - times[1] - args.seconds * 1000) > .01:
                raise Refuse('Common clock phases do not match the bound plan')
            if clock_info['mtimeNs'] < marker_info['mtimeNs']:
                raise Refuse('Common-clock evidence predates this marker')
            target_ms = times[1] + 2000
            if target_ms > deadline or monotonic_ms() > target_ms + MAX_SIGNAL_LATENESS_MS:
                raise Refuse('Injection time already missed or outside the 120-second observer budget')
            evidence.update({'coordinator': coordinator, 'candidateWorkers': workers, 'targetWorker': worker,
                             'workerSelection': 'earliest startTicks, then lowest PID among exact direct worker children; no inferred worker index',
                             'commonClock': clock, 'commonClockFile': clock_info, 'targetMonotonicMs': target_ms,
                             'maximumLatenessMs': MAX_SIGNAL_LATENESS_MS, 'minimumRemainingMeasurementMs': 1000,
                             'status': 'ARMED'})
            atomic_evidence(evidence_file, evidence)
            break
        if coordinator is None or worker is None:
            raise Refuse('120-second observer timeout before exact worker binding')
        while monotonic_ms() < target_ms:
            if not all(alive(fd) for fd in fds):
                raise Refuse('A bound owner/coordinator/worker exited before the injection point')
            time.sleep(min(.05, max(0, (target_ms - monotonic_ms()) / 1000)))
        unchanged(marker, marker_info)
        unchanged(config_file, config_info)
        unchanged(clock_file, clock_info)
        unchanged(coordinator_script, coordinator_source)
        unchanged(worker_script, worker_source)
        unique_bound_config(root, marker_info['mtimeNs'], config_file)
        current_owner = read_process(owner['pid'])
        current_coordinator = read_process(coordinator['pid'])
        current_worker = read_process(worker['pid'])
        if not all(alive(fd) for fd in fds) or not same_identity(current_owner, owner) or not same_identity(current_coordinator, coordinator) or not same_identity(current_worker, worker):
            raise Refuse('PID/start-ticks/pidfd identity changed before signal')
        if not under_owner(current_coordinator, owner) or current_worker['ppid'] != coordinator['pid']:
            raise Refuse('Bound process ancestry changed before signal')
        if (not matches_node(current_coordinator, node, coordinator_script, config_file) or not matches_node(current_worker, node, worker_script)
                or current_coordinator['argv'] != coordinator['argv'] or current_worker['argv'] != worker['argv']
                or current_coordinator['cwd'] != coordinator['cwd'] or current_worker['cwd'] != worker['cwd']):
            raise Refuse('Bound process script/config/executable identity changed before signal')
        evidence['lastIdentityCheck'] = {'coordinator': current_coordinator, 'worker': current_worker,
                                         'checkedMonotonicMs': monotonic_ms(), 'allPidfdsAlive': True}
        evidence['status'] = 'READY_TO_SIGNAL_ONCE'
        evidence['signalIntent'] = {'pid': worker['pid'], 'startTicks': worker['startTicks'], 'signal': int(signal.SIGKILL),
                                    'retryForbidden': True, 'nonterminalEvidenceMeaning': 'UNKNOWN: observer may die between syscall and evidence write; never infer no injection from this record'}
        evidence['injectionOutcome'] = 'UNKNOWN_UNTIL_TERMINAL_EVIDENCE_NO_RETRY'
        atomic_evidence(evidence_file, evidence)
        # No await/sleep/IO between the final time check and the one pidfd signal syscall.
        actual_ms = monotonic_ms()
        if actual_ms < target_ms or actual_ms - target_ms > MAX_SIGNAL_LATENESS_MS or times[2] - actual_ms < 1000 or actual_ms >= deadline:
            raise Refuse('Final injection timing gate failed; no signal sent')
        evidence['signalAttempted'] = True
        evidence['signalCalls'] = 1
        evidence['signalAttemptMonotonicMs'] = actual_ms
        signal.pidfd_send_signal(worker_fd, signal.SIGKILL, None, 0)
        evidence['signalAccepted'] = True
        evidence['signalAcceptedMonotonicMs'] = monotonic_ms()
        evidence['status'] = 'SIGNAL_ACCEPTED'
        evidence['injectionOutcome'] = 'SIGNAL_ACCEPTED_WORKER_EXIT_PENDING'
        atomic_evidence(evidence_file, evidence)
        exit_deadline = min(deadline, monotonic_ms() + 5000)
        while alive(worker_fd) and monotonic_ms() < exit_deadline:
            time.sleep(.02)
        evidence['workerExitObserved'] = not alive(worker_fd)
        evidence['finishedMonotonicMs'] = monotonic_ms()
        if not evidence['workerExitObserved']:
            raise Refuse('SIGKILL accepted but worker exit not observed in bounded wait; do not retry')
        evidence['status'] = 'INJECTED_WORKER_EXIT_OBSERVED'
        evidence['injectionOutcome'] = 'SIGNAL_ACCEPTED_WORKER_EXIT_OBSERVED'
        atomic_evidence(evidence_file, evidence)
        print(json.dumps({'status': evidence['status'], 'evidence': str(evidence_file), 'scope': config['scope'], 'workerPid': worker['pid']}))
        return 0
    except BaseException as error:
        evidence['status'] = 'CANCELLED' if isinstance(error, Cancelled) else 'FAILED'
        evidence['error'] = type(error).__name__ + ': ' + str(error)
        evidence['finishedMonotonicMs'] = monotonic_ms()
        if evidence['signalAttempted'] and not evidence['signalAccepted']:
            evidence['injectionOutcome'] = 'UNCERTAIN_OR_REJECTED_NO_RETRY'
        elif not evidence['signalAttempted']:
            evidence['injectionOutcome'] = 'NOT_ATTEMPTED_TERMINAL'
        if reserved:
            try:
                atomic_evidence(evidence_file, evidence)
            except BaseException as writing_error:
                print('Could not finish injection evidence: ' + repr(writing_error), file=sys.stderr)
        print(json.dumps({'status': evidence['status'], 'evidence': str(evidence_file), 'error': evidence['error']}), file=sys.stderr)
        return 2
    finally:
        if alarm_armed:
            signal.setitimer(signal.ITIMER_REAL, 0)
        for fd in reversed(fds):
            os.close(fd)


if __name__ == '__main__':
    raise SystemExit(main())
