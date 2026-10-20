#!/usr/bin/env python3
"""Read-only minute summaries for a finished supervised integration load.

Usage: python3 analyze-load-minutes.py RUN_DIR [--report PATH_TO_REPORT_JSON]
Prints JSON to stdout; never starts services, modifies evidence, or claims a PASS.
If --report is omitted, resolves this run's load-validity.json, not a latest report.
"""
import argparse
import collections
import json
import math
import pathlib
import sys

GAUGES = {
    "ccw_document_archive_lag",
    "ccw_document_delivery_lag",
    "ccw_document_store_snapshot_lag",
    "ccw_document_worker_queued",
    "ccw_document_write_pending_bytes",
    "ccw_document_store_notifications_pending",
    "ccw_document_store_cleanup_pending",
    "ccw_document_store_recovery_tasks",
    "ccw_document_store_sample_age_seconds",
    "ccw_document_store_sample_success",
    "ccw_document_watermark_age_seconds",
    "jvm_memory_used_bytes",
}
GC_COUNTERS = {"jvm_gc_pause_seconds_count", "jvm_gc_pause_seconds_sum"}


def family(series):
    return series.split("{", 1)[0]


def finite(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def distribution(values):
    clean = [float(value) for value in values if finite(value)]
    if not clean:
        return {"samples": 0, "min": None, "p95": None, "max": None, "last": None}
    ordered = sorted(clean)
    return {
        "samples": len(clean), "min": ordered[0],
        "p95": ordered[math.ceil(len(ordered) * 0.95) - 1],
        "max": ordered[-1], "last": clean[-1],
    }


def read_json(path):
    with path.open() as handle:
        return json.load(handle)


def read_resource_budget(path):
    command = read_json(path)
    if not isinstance(command, dict):
        raise ValueError(f"Invalid supervisor command object: {path}")
    expected = {
        "rss_limit_bytes": {2048 * 2 ** 20, 4096 * 2 ** 20},
        "minimum_available_bytes": {3 * 2 ** 30},
        "minimum_disk_bytes": {10 * 2 ** 30},
    }
    for name, allowed in expected.items():
        value = command.get(name)
        if type(value) is not int or value not in allowed:
            raise ValueError(f"Missing or unsupported explicit {name} in {path}: {value!r}")
    return {
        "source": str(path),
        "rss_limit_bytes": command["rss_limit_bytes"],
        "rss_limit_mib": command["rss_limit_bytes"] // 2 ** 20,
        "minimum_available_bytes": command["minimum_available_bytes"],
        "minimum_disk_bytes": command["minimum_disk_bytes"],
    }


def read_jsonl(path):
    with path.open() as handle:
        for number, line in enumerate(handle, 1):
            if line.strip():
                try:
                    yield json.loads(line)
                except json.JSONDecodeError as error:
                    raise ValueError(f"Incomplete/invalid finished evidence: {path}:{number}") from error


def locate_report(run, explicit):
    if explicit:
        path = explicit.resolve()
        if not path.is_file():
            raise FileNotFoundError(path)
        return path
    gate = read_json(run / "load-validity.json")
    recorded = pathlib.Path(gate["report"])
    if recorded.is_absolute() and recorded.is_file():
        return recorded
    candidates = []
    for ancestor in (run, *run.parents):
        module = ancestor / "repo/backend/services/collaboration-service"
        candidate = module / recorded
        if candidate.is_file():
            candidates.append(candidate.resolve())
    candidates = list(dict.fromkeys(candidates))
    if len(candidates) != 1:
        raise ValueError("Cannot uniquely resolve the recorded report; supply --report")
    return candidates[0]


def bucket(second, duration):
    if 0 <= second < duration:
        return int(second // 60)
    return "drain" if second >= duration else "warmup"


def minute_slo_checks(case):
    windows = case.get("minuteWindows", [])
    checks = []
    for number in range(math.ceil(case["seconds"] / 60)):
        start, end = number * 60, min((number + 1) * 60, case["seconds"])
        matching = [window for window in windows
                    if window.get("fromSecond") == start and window.get("toSecond") == end]
        window = matching[0] if len(matching) == 1 else {}
        remote = window.get("remoteApplyMs", {})
        durable = window.get("durableMs", {})
        p95, p99, durable_p95 = remote.get("p95"), remote.get("p99"), durable.get("p95")
        expected = (end - start) * case["rate"]
        counts_pass = window.get("sent") == expected and window.get("accepted") == expected
        evidence_complete = all(finite(value) for value in (p95, p99, durable_p95)) \
            and remote.get("samples", 0) > 0 and durable.get("samples", 0) > 0
        slo_pass = evidence_complete and p95 <= 100 and p99 <= 250 and durable_p95 <= 2000
        checks.append({
            "from_second": start, "to_second": end,
            "expected_arrivals": expected, "sent": window.get("sent"),
            "eventually_accepted": window.get("accepted"),
            "remote_apply_p95_ms": p95, "remote_apply_p99_ms": p99,
            "durable_notification_p95_ms": durable_p95,
            "evidence_complete": evidence_complete,
            "send_and_eventual_accept_counts_pass": counts_pass,
            "slo_thresholds_pass": bool(slo_pass),
        })
    drain = case.get("drainSeconds")
    numeric_pass = bool(checks) and all(
        check["slo_thresholds_pass"] and check["send_and_eventual_accept_counts_pass"]
        for check in checks)
    drain_pass = finite(drain) and 0 <= drain <= 60
    return {
        "thresholds": {"remote_apply_p95_ms": 100, "remote_apply_p99_ms": 250,
                       "durable_notification_p95_ms": 2000, "final_drain_seconds": 60},
        "minutes": checks, "all_minute_numeric_checks_pass": numeric_pass,
        "final_drain_seconds": drain, "final_drain_le_60_seconds": bool(drain_pass),
        "backlog_trend_review_still_required": True,
        "interpretation": "Necessary numeric checks only. Review backlog growth, freshness, driver validity, correctness and cleanup before progressing.",
    }


def summarize_case(report, case, index, report_path):
    duration = case["seconds"]
    warmup = case.get("warmupSeconds", 0)
    metrics_path = report_path.parent / f"{index}-{case['name']}-metrics.json"
    metrics = read_json(metrics_path)
    # Series stay separate by node. The optional cross-node envelope uses max,
    # never sum, because shared-scope watermarks may be duplicated on every node.
    gauge_values = collections.defaultdict(lambda: collections.defaultdict(list))
    worst_values = collections.defaultdict(lambda: collections.defaultdict(list))
    gc_increments = collections.defaultdict(lambda: collections.defaultdict(list))
    gc_resets = collections.Counter()
    sample_times = collections.defaultdict(list)
    previous_gc = {}
    for sample in metrics:
        second = sample["elapsedMs"] / 1000 - warmup
        period = bucket(second, duration)
        if period != "warmup":
            sample_times[period].append(second)
        envelope = collections.defaultdict(list)
        for node_index, values in enumerate(sample["nodes"]):
            for series, value in values.items():
                if not finite(value):
                    continue
                name = family(series)
                identity = (node_index, series)
                if name in GAUGES and period != "warmup":
                    gauge_values[(period, node_index)][series].append(value)
                    envelope[series].append(value)
                if name in GC_COUNTERS:
                    previous = previous_gc.get(identity)
                    if previous is not None and period != "warmup":
                        difference = value - previous
                        if difference < 0:
                            gc_resets[(period, node_index, series)] += 1
                        else:
                            gc_increments[(period, node_index)][series].append(difference)
                    previous_gc[identity] = value
        if period != "warmup":
            for series, values in envelope.items():
                value = min(values) if family(series) == "ccw_document_store_sample_success" \
                    else max(values)
                worst_values[period][series].append(value)

    nodes = report.get("nodes", [])
    periods = list(range(math.ceil(duration / 60))) + ["drain"]
    summaries = []
    for period in periods:
        times = sample_times[period]
        if period == "drain" and not times:
            continue
        node_summaries = []
        for node_index in range(len(nodes)):
            counters = {}
            counter_names = set(gc_increments[(period, node_index)]) | {
                series for p, n, series in gc_resets if p == period and n == node_index}
            for series in sorted(counter_names):
                values = gc_increments[(period, node_index)][series]
                summary = distribution(values)
                counters[series] = {
                    "total_observed_increment": sum(values),
                    "scrape_increment_distribution": summary,
                    "counter_resets": gc_resets[(period, node_index, series)],
                }
            node_summaries.append({
                "node_index": node_index, "node_pid": nodes[node_index].get("pid"),
                "gauges": {key: distribution(values)
                           for key, values in gauge_values[(period, node_index)].items()},
                "gc_counters": counters,
            })
        summaries.append({
            "period": period,
            "from_second": duration if period == "drain" else period * 60,
            "to_second": max(times, default=duration) if period == "drain"
                else min((period + 1) * 60, duration),
            "scrapes": len(times), "first_scrape_second": min(times, default=None),
            "last_scrape_second": max(times, default=None),
            "maximum_scrape_gap_seconds": max(
                (right - left for left, right in zip(times, times[1:])), default=None),
            "nodes": node_summaries,
            "worst_node_per_scrape": {key: distribution(values)
                                      for key, values in worst_values[period].items()},
        })
    return {
        "name": case["name"], "status": case.get("status"), "seconds": duration,
        "warmup_seconds": warmup, "metrics_file": str(metrics_path),
        "metrics_file_bytes": metrics_path.stat().st_size,
        "metric_sample_errors": case.get("metricSampleErrors"),
        "drain_seconds": case.get("drainSeconds"),
        "reported_errors": case.get("errors"),
        "offered_updates": case.get("offeredUpdates"),
        "accepted_within_entire_measured_window": case.get("acceptedWithinWindow"),
        "eventual_receipts": case.get("receipts"),
        "not_sent": case.get("notSent"), "unacknowledged": case.get("unacknowledged"),
        "minute_slo_review": minute_slo_checks(case),
        "reported_minute_windows_unchanged": case.get("minuteWindows", []),
        "metric_minute_summaries": summaries,
    }


def summarize_outer(path):
    groups = collections.defaultdict(list)
    for row in read_jsonl(path):
        groups[int(row["elapsed_seconds"] // 60)].append(row)
    output = []
    for minute, rows in sorted(groups.items()):
        output.append({
            "from_supervisor_second": minute * 60,
            "to_supervisor_second": (minute + 1) * 60,
            "sample_first_second": rows[0]["elapsed_seconds"],
            "sample_last_second": rows[-1]["elapsed_seconds"],
            "samples": len(rows),
            "tree_rss_mib": distribution([row["tree_rss_bytes"] / 2 ** 20 for row in rows]),
            "minimum_host_available_gib": min(row["mem_available_bytes"] for row in rows) / 2 ** 30,
            "minimum_disk_free_gib": min(row["disk_free_bytes"] for row in rows) / 2 ** 30,
            "maximum_tracked_processes": max(len(row["pids"]) for row in rows),
        })
    return output


def summarize_lifecycle(path):
    groups = collections.defaultdict(list)
    for row in read_jsonl(path):
        groups[int(row["elapsed_seconds"] // 60)].append(row)
    result = []
    for minute, rows in sorted(groups.items()):
        largest_log = max(
            (size for row in rows for size in row["log_bytes"].values()), default=0)
        result.append({
            "from_lifecycle_second": minute * 60, "to_lifecycle_second": (minute + 1) * 60,
            "samples": len(rows),
            "maximum_data_and_temp_mib": max(row["data_and_temp_bytes"] for row in rows) / 2 ** 20,
            "largest_monitored_log_mib": largest_log / 2 ** 20,
        })
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=pathlib.Path)
    parser.add_argument("--report", type=pathlib.Path)
    args = parser.parse_args()
    run = args.run_dir.resolve()
    report_path = locate_report(run, args.report)
    report = read_json(report_path)
    if not report.get("finishedAt"):
        raise ValueError("Report is not finished; do not analyze a running workload")
    outer_result_path = run / "monitor/result.json"
    lifecycle_result_path = run / "lifecycle-result.json"
    if not outer_result_path.is_file() or not lifecycle_result_path.is_file():
        raise ValueError("Run has no final supervisor/lifecycle results; wait for completion")
    outer_result = read_json(outer_result_path)
    lifecycle_result = read_json(lifecycle_result_path)
    resource_budget = read_resource_budget(run / "monitor/command.json")
    resources_ok = (
        outer_result.get("status") == "PASS"
        and outer_result.get("peak_tree_rss_bytes", math.inf) <= resource_budget["rss_limit_bytes"]
        and outer_result.get("minimum_mem_available_bytes", -1) >= resource_budget["minimum_available_bytes"]
        and outer_result.get("minimum_disk_free_bytes", -1) >= resource_budget["minimum_disk_bytes"]
    )
    cleanup_ok = (
        outer_result.get("cleanup_verified") is True
        and lifecycle_result.get("status") == "PASS"
        and lifecycle_result.get("owned_leaders_reaped") is True
        and lifecycle_result.get("owned_ports_released") is True
        and lifecycle_result.get("cleanup_errors") == []
    )
    result = {
        "run_directory": str(run), "report": str(report_path),
        "outer_result": outer_result,
        "resource_budget": resource_budget,
        "lifecycle_status": lifecycle_result.get("status"),
        "resource_stop_lines_respected": resources_ok,
        "outer_and_lifecycle_cleanup_verified": cleanup_ok,
        "caveats": [
            "This is a read-only descriptive summary, not a new correctness/capacity/SLO gate.",
            "Metric minutes start after generator warmup; report.minuteWindows is copied unchanged.",
            "minuteWindows accepted counts include eventual completions, not necessarily completion within that minute.",
            "Archive/shared store gauges are duplicated across nodes: retain per-node series or use the worst-node envelope, never sum.",
            "Delivery lag is server cursor lag, not browser APPLIED lag. Durable archive lag is distinct from derived snapshot lag.",
            "Store snapshot/cleanup gauges normally refresh every 30 seconds despite 1-second scraping; inspect sample age/success.",
            "Gauge p95 is across sampled gauge values, not operation latency; repeated stale values are not independent observations.",
            "GC distributions describe counter increments between scrapes, not individual pause durations or pause p95.",
            "GC increments are assigned to the interval-ending minute; a boundary scrape may span two minutes. Counter resets are flagged.",
            "Supervisor/lifecycle resource minutes have their own startup origins and are NOT aligned to load minutes; the original evidence has no exact measured-start wall timestamp.",
            "The lifecycle log scan also includes older target-directory logs. Largest monitored log is not necessarily produced by this run.",
        ],
        "cases": [summarize_case(report, case, index, report_path)
                  for index, case in enumerate(report["cases"])],
        "resource_minutes_from_supervisor_start": summarize_outer(run / "monitor/resources.jsonl"),
        "data_minutes_from_lifecycle_start": summarize_lifecycle(run / "lifecycle-resources.jsonl"),
    }
    print(json.dumps(result, indent=2, allow_nan=False))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, TypeError) as error:
        print("Analysis failed: " + str(error), file=sys.stderr)
        sys.exit(2)
