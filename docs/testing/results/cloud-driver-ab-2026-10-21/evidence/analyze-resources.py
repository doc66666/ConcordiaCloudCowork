"""Offline completed-archive analysis; never starts services or changes evidence."""
import collections
import datetime
import hashlib
import json
import pathlib
import re
import sys

BASE = pathlib.Path(__file__).resolve().parent.parent
MIB = 1024 ** 2


def analyze(round_id):
    root = BASE / 'archive' / round_id
    sources = {}

    def read(relative, lines=False, plain=False):
        path = root / relative
        data = path.read_bytes()
        sources[relative] = hashlib.sha256(data).hexdigest()
        if plain:
            return data.decode()
        if lines:
            return [json.loads(line) for line in data.decode().splitlines() if line]
        return json.loads(data)

    # These final artifacts must exist before any substantive analysis.
    outer = read('supervision/outer-result.json')
    inner = read('supervision/inner-result.json')
    lifecycle = read('supervision/lifecycle-result.json')
    protection = read('protection.json')
    acceptance = read('acceptance.json')
    round_meta = read('round.json')
    reports = list(root.glob('raw/*/report.json'))
    if len(reports) != 1:
        raise ValueError('Exactly one archived report required')
    report_rel = reports[0].relative_to(root).as_posix()
    report = read(report_rel)
    if not report.get('finishedAt') or len(report.get('cases', [])) != 1:
        raise ValueError('Report is incomplete or has an ambiguous case inventory')
    case = report['cases'][0]
    samples = read('supervision/outer-resources.jsonl', lines=True)
    inner_samples = read('supervision/inner-resources.jsonl', lines=True)
    events = read('supervision/lifecycle-events.jsonl', lines=True)
    hzs = {sample['clock_ticks_per_second'] for sample in samples}
    if len(hzs) != 1 or not samples:
        raise ValueError('Missing/inconsistent process clock rate')
    hz = next(iter(hzs))
    identities = {}
    for sample in samples:
        for process in sample['processes']:
            key = (process['pid'], process['start_ticks'])
            identities.setdefault(key, []).append((sample['elapsed_seconds'], process))
    by_pid = collections.defaultdict(list)
    for key in identities:
        by_pid[key[0]].append(key)

    roles = {}

    def role_for_pid(pid, role, confidence, evidence):
        keys = by_pid.get(pid, [])
        if len(keys) == 1:
            roles[keys[0]] = (role, confidence, evidence)

    for row in lifecycle.get('children', []):
        role_for_pid(row['pid'], row['name'], 'explicit', 'supervision/lifecycle-result.json children')
    for index, node in enumerate(report.get('nodes', [])):
        role_for_pid(node['pid'], 'java-node-' + str(index), 'explicit', report_rel + ' nodes')
    if report.get('router', {}).get('pid'):
        role_for_pid(report['router']['pid'], 'router', 'explicit', report_rel + ' router.pid')
    for worker in case.get('workerLifecycle', []):
        role_for_pid(worker['pid'], 'driver-worker-' + str(worker['worker']), 'explicit', report_rel + ' workerLifecycle')
    role_for_pid(samples[0]['supervisor_pid'], 'outer-supervisor', 'explicit', 'supervision/outer-resources.jsonl supervisor_pid')
    role_for_pid(inner_samples[0]['supervisor_pid'], 'inner-supervisor', 'explicit', 'supervision/inner-resources.jsonl supervisor_pid')

    def parent_key(key):
        records = identities[key]
        candidates = [p for p in by_pid.get(records[0][1]['ppid'], []) if p[1] <= key[1]]
        return max(candidates, key=lambda k: k[1]) if candidates else None

    def ancestor_roles(key):
        seen = set()
        out = []
        while key is not None and key not in seen:
            seen.add(key)
            key = parent_key(key)
            if key in roles:
                out.append(roles[key][0])
        return out

    # Readiness PIDs are exact. Roles inferred from process topology are labeled.
    node_parent_keys = {parent_key(key) for key in roles if roles[key][0].startswith('java-node-')}
    for key in node_parent_keys:
        if key is not None:
            roles.setdefault(key, ('surefire-jvm', 'inferred', 'Common Java parent of explicit application-node PIDs; fixture process topology'))
    for key, records in identities.items():
        if key in roles:
            continue
        comm = records[0][1]['comm']
        parent = parent_key(key)
        ancestors = ancestor_roles(key)
        if comm == 'node' and parent in node_parent_keys:
            roles[key] = ('driver-coordinator' if report.get('sharding') else 'original-driver', 'inferred', 'Remaining Node child of Surefire after excluding explicit router PID')
        elif comm == 'java' and 'phase' in ancestors:
            roles[key] = ('maven-jvm', 'inferred', 'Non-application/non-Surefire Java descendant of phase')
        elif 'postgres' in ancestors:
            roles[key] = ('postgres-child', 'inferred', 'Descendant of explicit PostgreSQL foreground leader')
        elif 'initdb' in ancestors:
            roles[key] = ('postgres-initialization', 'inferred', 'Descendant of explicit initdb process')
        elif 'codec' in ancestors:
            roles[key] = ('codec-helper', 'inferred', 'Descendant of explicit codec process')
        elif comm == 'python3' and 'inner-supervisor' in ancestors:
            roles[key] = ('dependency-lifecycle', 'inferred', 'Python descendant immediately below inner supervisor')
        else:
            roles[key] = ('other-' + comm, 'unresolved', 'Only comm/parent topology available; raw cmdline was not collected')

    process_rows = []
    for key, records in sorted(identities.items()):
        first_t, first = records[0]
        last_t, last = records[-1]
        delta = last['cpu_ticks'] - first['cpu_ticks']
        role, confidence, evidence = roles[key]
        process_rows.append({
            'identity': {'round': round_id, 'pid': key[0], 'startTicks': key[1]},
            'role': role, 'roleConfidence': confidence, 'roleEvidence': evidence,
            'comm': sorted({p['comm'] for _, p in records}),
            'parentPidsObserved': sorted({p['ppid'] for _, p in records}),
            'sampleCount': len(records), 'firstObservedElapsedSeconds': first_t,
            'lastObservedElapsedSeconds': last_t,
            'rssMiB': {'firstObserved': first['rss'] / MIB, 'lastObserved': last['rss'] / MIB,
                       'peakObserved': max(p['rss'] for _, p in records) / MIB},
            'cpuSeconds': {'firstObservedCumulative': first['cpu_ticks'] / hz,
                          'lastObservedCumulativeLowerBound': last['cpu_ticks'] / hz,
                          'firstToLastObservedDelta': delta / hz if delta >= 0 else None},
            'meanCoresOverObservedInterval': delta / hz / (last_t - first_t) if last_t > first_t and delta >= 0 else None,
        })

    def category(role):
        if role.startswith('java-node-'): return 'application-java'
        if role.startswith('driver-worker-'): return 'driver-workers'
        if role.startswith('postgres') and role != 'postgres-initialization': return 'postgres'
        if role.startswith('codec'): return 'codec'
        if role.endswith('supervisor'): return 'supervisors'
        return role

    groups = {}
    for name in sorted({category(r['role']) for r in process_rows}):
        rows = [r for r in process_rows if category(r['role']) == name]
        keys = {(r['identity']['pid'], r['identity']['startTicks']) for r in rows}
        simultaneous = [sum(p['rss'] for p in s['processes'] if (p['pid'], p['start_ticks']) in keys) for s in samples]
        groups[name] = {'identities': [r['identity'] for r in rows],
                        'peakSimultaneousObservedRssMiB': max(simultaneous) / MIB,
                        'summedLastObservedCpuSecondsLowerBound': sum(r['cpuSeconds']['lastObservedCumulativeLowerBound'] for r in rows),
                        'summedFirstToLastObservedCpuSeconds': sum(r['cpuSeconds']['firstToLastObservedDelta'] or 0 for r in rows)}
    for name, include_router in [('all-driver-processes', False), ('all-driver-plus-router', True)]:
        rows = [r for r in process_rows if r['role'] in ('original-driver', 'driver-coordinator')
                or r['role'].startswith('driver-worker-') or (include_router and r['role'] == 'router')]
        keys = {(r['identity']['pid'], r['identity']['startTicks']) for r in rows}
        simultaneous = [sum(p['rss'] for p in s['processes'] if (p['pid'], p['start_ticks']) in keys) for s in samples]
        groups[name] = {'identities': [r['identity'] for r in rows],
                        'peakSimultaneousObservedRssMiB': max(simultaneous) / MIB,
                        'summedLastObservedCpuSecondsLowerBound': sum(r['cpuSeconds']['lastObservedCumulativeLowerBound'] for r in rows),
                        'summedFirstToLastObservedCpuSeconds': sum(r['cpuSeconds']['firstToLastObservedDelta'] or 0 for r in rows),
                        'overlapWarning': 'Composite group overlaps component groups; do not add their totals together.',
                        'includesCoordinatorAndWorkers': True, 'includesRouter': include_router}

    metric_files = sorted(reports[0].parent.glob('*-metrics.json'))
    metric_result = {'status': 'MISSING', 'reason': 'No metrics artifact'}
    if len(metric_files) == 1:
        metric_rel = metric_files[0].relative_to(root).as_posix()
        metric_samples = read(metric_rel)
        metric_result = {'status': 'OBSERVED', 'source': metric_rel, 'samples': len(metric_samples),
                         'firstElapsedMs': metric_samples[0]['elapsedMs'], 'lastElapsedMs': metric_samples[-1]['elapsedMs'],
                         'windowMeaning': 'Scrape window includes initialization/warmup/measurement/drain; not an exact measured-only window.', 'nodes': []}
        for index, node in enumerate(report.get('nodes', [])):
            gauges = [sample['nodes'][index] for sample in metric_samples]
            keys = set().union(*(g.keys() for g in gauges))
            stages = []
            # Prometheus suffix is before labels, not at the end of the key.
            count_keys = sorted(k for k in keys if k.startswith('ccw_document_stage_seconds_count{'))
            for ck in count_keys:
                labels = dict(re.findall(r'(\w+)="([^"]*)"', ck))
                sk = ck.replace('_seconds_count{', '_seconds_sum{', 1)
                mk = ck.replace('_seconds_count{', '_seconds_max{', 1)
                fc, lc = gauges[0].get(ck), gauges[-1].get(ck)
                fs, ls = gauges[0].get(sk), gauges[-1].get(sk)
                dc = lc - fc if fc is not None and lc is not None and lc >= fc else None
                ds = ls - fs if fs is not None and ls is not None and ls >= fs else None
                maxima = [g[mk] for g in gauges if mk in g]
                stages.append({'stage': labels.get('stage'), 'outcome': labels.get('outcome'),
                               'firstCumulativeCount': fc, 'lastCumulativeCount': lc, 'observedDeltaCount': dc,
                               'firstCumulativeSeconds': fs, 'lastCumulativeSeconds': ls, 'observedDeltaSeconds': ds,
                               'deltaMeanMs': ds / dc * 1000 if ds is not None and dc else None,
                               'largestScrapedMaxMs': max(maxima) * 1000 if maxima else None})
            gc = []
            for ck in sorted(k for k in keys if k.startswith('jvm_gc_pause_seconds_count{')):
                sk = ck.replace('_seconds_count{', '_seconds_sum{', 1)
                fc, lc = gauges[0].get(ck), gauges[-1].get(ck)
                fs, ls = gauges[0].get(sk), gauges[-1].get(sk)
                gc.append({'labels': dict(re.findall(r'(\w+)="([^"]*)"', ck)),
                           'firstCumulativeCount': fc, 'lastCumulativeCount': lc,
                           'firstCumulativeSeconds': fs, 'lastCumulativeSeconds': ls,
                           'strictDeltaCount': lc - fc if fc is not None and lc is not None and lc >= fc else None,
                           'strictDeltaSeconds': ls - fs if fs is not None and ls is not None and ls >= fs else None,
                           'missingInitialSeries': fc is None or fs is None})
            cpu = {}
            for prefix in ['process_cpu_usage', 'system_cpu_usage']:
                series = [[v for k, v in g.items() if k.startswith(prefix + '{')] for g in gauges]
                vals = [x[0] for x in series if len(x) == 1]
                cpu[prefix] = {'first': series[0][0] if len(series[0]) == 1 else None,
                               'last': series[-1][0] if len(series[-1]) == 1 else None,
                               'maximumScraped': max(vals) if vals else None,
                               'meaning': 'Sampled utilization gauge, not CPU seconds and not converted to cores.'}
            heap_series = []
            for g in gauges:
                vals = [v for k, v in g.items() if k.startswith('jvm_memory_used_bytes{') and 'area="heap"' in k]
                heap_series.append(sum(vals) if vals else None)
            metric_result['nodes'].append({'nodeIndex': index, 'pid': node['pid'], 'stages': stages,
                'gcSeries': gc, 'gcLastExposedCumulativeCount': sum(x['lastCumulativeCount'] for x in gc if x['lastCumulativeCount'] is not None),
                'gcLastExposedCumulativeSeconds': sum(x['lastCumulativeSeconds'] for x in gc if x['lastCumulativeSeconds'] is not None),
                'gcCaveat': 'Absent first-scrape labels remain null; no zero baseline is fabricated. Final counts include pre-load startup.',
                'cpuUsageGauges': cpu, 'heapUsedMiB': {'first': heap_series[0] / MIB if heap_series[0] is not None else None,
                    'last': heap_series[-1] / MIB if heap_series[-1] is not None else None,
                    'peakScraped': max(x for x in heap_series if x is not None) / MIB if any(x is not None for x in heap_series) else None}})

    host = {'status': 'MISSING', 'reason': 'One or both host-stat counter snapshots are absent; no delta invented.'}
    if (root / 'logs/host-stat-before.txt').is_file() and (root / 'logs/host-stat-after.txt').is_file():
        before = read('logs/host-stat-before.txt', plain=True)
        after = read('logs/host-stat-after.txt', plain=True)
        b = list(map(int, before.splitlines()[0].split()[1:])); a = list(map(int, after.splitlines()[0].split()[1:]))
        names = ['user', 'nice', 'system', 'idle', 'iowait', 'irq', 'softirq', 'steal', 'guest', 'guest_nice']
        delta = dict(zip(names, [x - y for x, y in zip(a, b)]))
        total = sum(delta[k] for k in names[:8])
        host = {'status': 'OBSERVED', 'aggregateCpuTickDeltas': delta, 'totalTicksExcludingDoubleCountedGuest': total,
                'stealFraction': delta['steal'] / total if total > 0 and delta['steal'] >= 0 else None,
                'cpuCountInStat': sum(bool(re.match(r'cpu\d+ ', line)) for line in before.splitlines()),
                'meaning': 'Whole-host interval before phase to after phase, not task-attributable or exact measured window. Guest ticks excluded from total to avoid double counting.'}
    peak = max(samples, key=lambda x: x['tree_rss_bytes'])
    consistency = all(s['tree_rss_bytes'] == sum(p['rss'] for p in s['processes'])
                      and set(s['pids']) == set(s['owned_pids']) | {s['supervisor_pid']}
                      and s['supervisor_pid'] not in s['owned_pids'] for s in samples)
    selected_fields = ['status', 'clients', 'documents', 'rate', 'seconds', 'warmupSeconds', 'placement', 'generator', 'workers', 'controller',
        'driverValidity', 'metricSampleErrors', 'clientApply', 'generatorWholeCaseCpuCores', 'receiptLatencyMs', 'remoteApplyLatencyMs',
        'scheduleDelayMs', 'durableNotificationLatencyMs', 'drainSeconds', 'verifiedClientDocuments', 'verifiedDeliveries',
        'offeredUpdates', 'sentUpdates', 'receipts', 'totalSentIncludingWarmup', 'totalAcceptedIncludingWarmup', 'notSent', 'unacknowledged', 'unexpectedCloses']
    result = {'round': round_id, 'sourceSha': round_meta.get('sourceSha'), 'plan': round_meta.get('plan'),
        'acceptanceStatus': acceptance.get('status'), 'failedChecks': acceptance.get('failedChecks'),
        'protection': protection, 'rawStatuses': {'outer': outer['status'], 'inner': inner['status'], 'lifecycle': lifecycle['status']},
        'resourceSummary': {'sampleCount': len(samples), 'samplingSeconds': 1, 'clockTicksPerSecond': hz,
            'peakTreeRssMiB': peak['tree_rss_bytes'] / MIB, 'peakAtElapsedSeconds': peak['elapsed_seconds'],
            'minimumHostAvailableMiB': min(s['mem_available_bytes'] for s in samples) / MIB,
            'minimumDiskFreeGiB': min(s['disk_free_bytes'] for s in samples) / 1024 ** 3,
            'selfIncludedAndSumVerified': consistency, 'matchesOuterRecordedPeak': peak['tree_rss_bytes'] == outer['peak_tree_rss_bytes']},
        'processes': process_rows, 'roleGroups': groups, 'reportObservations': {k: case[k] for k in selected_fields if k in case},
        'stageGcAndJvmMetrics': metric_result, 'hostCpu': host,
        'limitations': ['Per-process identity is round + PID + start_ticks. No inner/outer resource totals are added together.',
            'One-second sampling misses brief peaks and short-lived processes. CPU cumulative values stop at the last observation, not verified process exit.',
            'First/last RSS are first/last observed alive samples, not a memory plateau or retained memory after shutdown.',
            'CPU since process start includes bootstrap/setup/measurement/drain; it is not measurement-only CPU.',
            'RSS sums count resident pages per process and can count shared mappings more than once; this matches the protective sampled budget.',
            'Stage counts/durations use first-to-last scrape counter deltas. Maxima are the largest scraped timer-max gauges, not exact end-to-end percentiles.',
            'GC counters are available only for the two application JVMs. Maven/Surefire GC, Node/V8 codec/driver/worker GC and Java per-pause traces were not recorded; RSS is not a substitute.',
            'Role inferences use readiness/lifecycle evidence plus parent topology; missing command lines are not invented.'],
        'sourceSha256': sources}
    for relative, digest in sources.items():
        if hashlib.sha256((root / relative).read_bytes()).hexdigest() != digest:
            raise RuntimeError('Evidence changed while reading: ' + relative)
    return result


if __name__ == '__main__':
    rounds = sys.argv[1:] or ['smoke-a']
    allowed = {'smoke-a', 'smoke-b', 'a1', 'b1', 'b2', 'a2'}
    if not set(rounds) <= allowed:
        raise SystemExit('Only fixed-plan round IDs accepted')
    output = BASE / 'tools/resource-analysis.json'
    document = json.loads(output.read_text()) if output.is_file() else {'schemaVersion': 1, 'rounds': {}}
    for round_id in rounds:
        document['rounds'][round_id] = analyze(round_id)
    document['generatedAtUtc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
    document['analysisScope'] = 'Offline analysis of explicitly selected completed archives; no workload executed.'
    document['analysisGenerator'] = {'relativePath': 'tools/analyze-resources.py', 'sha256': hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest()}
    temporary = output.with_suffix('.json.tmp')
    temporary.write_text(json.dumps(document, indent=2, ensure_ascii=False, allow_nan=False) + '\n')
    temporary.replace(output)
    print(json.dumps({'output': str(output), 'analyzed': rounds, 'roundsRetained': list(document['rounds'])}))
