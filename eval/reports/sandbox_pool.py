"""Summarize complete matched arms from a sandbox pool experiment manifest."""
import statistics

from eval.engine.files import file_digest, read_json, write_json
from eval.experiments.sandbox_pool.workload import TOOLS


def summarize(directory):
    manifest = read_json(directory / "plan.json")
    groups = {}
    pending = []
    for trial in manifest["trials"]:
        path = directory / trial["path"] / "result.json"
        row = read_json(path) if path.exists() else {}
        if row.get("status") != "PASSED":
            pending.append(trial["path"])
            continue
        if any(row[k] != trial[k] for k in ("scenario", "pair", "strategy")) or row["smoke"] != manifest["smoke"]:
            raise ValueError(f"Receipt does not match manifest: {path}")
        for name in ("trace.sqlite", "calls.json", "events.json", "workload.json", "model.json"):
            if file_digest(path.parent / name) != row["evidenceSha256"][name]:
                raise ValueError(f"Evidence digest mismatch: {path.parent / name}")
        groups.setdefault(trial["scenario"], {}).setdefault(row["pair"], {})[row["strategy"]] = row
    comparisons = {}
    for scenario, pairs in groups.items():
        controls = ("per-call", "session") if scenario == "sdk" else ("per-call",)
        comparisons[scenario] = {}
        for control in controls:
            complete = [arms for arms in pairs.values() if "task" in arms and control in arms]
            if not complete:
                continue
            if any(a[control]["evidenceSha256"]["workload.json"] != a["task"]["evidenceSha256"]["workload.json"]
                   for a in complete):
                raise ValueError(f"Different workloads in paired {scenario} arms")
            values = {}
            keys = ["elapsedMs", "creates", "hitRate", "retainedBytes", "gcMs", "stoppedPeak"]
            if scenario in TOOLS:
                keys.extend(["dispatchMs", "workerToReceiptMs", "submitToParkMs"])
            for key in keys:
                before = [a[control][key] for a in complete]
                after = [a["task"][key] for a in complete]
                deltas = [x - y for x, y in zip(before, after)]
                baseline = statistics.median(before)
                reuse = statistics.median(after)
                values[key] = {"baselineMedian": baseline, "taskMedian": reuse,
                               "medianPairedSaving": statistics.median(deltas),
                               "lowerInTaskPairs": sum(d > 0 for d in deltas),
                               "medianReductionPct": 100 * (1 - reuse / baseline) if baseline else None}
            comparisons[scenario][control] = {"pairs": len(complete), "metrics": values}
    report = {"status": "INCOMPLETE" if pending else "PASSED", "smoke": manifest["smoke"],
              "pendingOrFailed": pending, "comparisons": comparisons}
    write_json(directory / "summary.json", report)
    return report
