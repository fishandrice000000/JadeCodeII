#!/usr/bin/env python3
"""准备并运行 90 秒、180 秒、零等待的配对 Benchmark。"""

import argparse
import json
import os
import shutil
import statistics
import subprocess
import tempfile
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import benchmark as bench


CASES = bench.EVAL / "cases/context-wait"
PROFILE = bench.EVAL / "profiles/opencode-go-deepseek-flash-high-wide-90min.json"
TIERS = {"long": ("backup", [8] * 5), "medium": ("energy", [4] * 3), "short": ("config", [5])}
ORDERS = ((90, 180, 0), (180, 0, 90), (0, 90, 180))


def fixture_commit(directory, tier):
    shutil.copytree(CASES / tier / "fixture", directory, ignore=shutil.ignore_patterns("__pycache__"))
    bench.git(directory, "init", "-q", "--object-format=sha1")
    bench.git(directory, "-c", "core.autocrlf=false", "add", "--force", "--all")
    bench.git(directory, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
              "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", "commit", "-qm",
              f"Context wait fixture: {tier}", env={
                  **os.environ, "GIT_AUTHOR_DATE": "2026-01-01T00:00:00Z",
                  "GIT_COMMITTER_DATE": "2026-01-01T00:00:00Z",
              })
    return bench.git(directory, "rev-parse", "HEAD").decode().strip()


def prepare():
    cases = {}
    for tier, (directory, shape) in TIERS.items():
        path = CASES / directory / "case.json"
        definition = bench.read_json(path)
        repository = (path.parent / definition["repository"]).resolve()
        repository.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="context-wait-fixture-", dir=repository.parent) as scratch:
            fixture = Path(scratch) / "repository"
            base = fixture_commit(fixture, directory)
            if base != definition["baseCommit"]:
                raise ValueError(f"{tier} 的起始提交应为 {base}")
            if not repository.exists():
                fixture.rename(repository)
        case = bench.read_case(path)
        if [len(session) for session in case["sessions"]] != shape:
            raise ValueError(f"{tier} 的 Session 与 Run 数量不符")
        cases[tier] = case
    return cases


def schedule():
    blocks = []
    tiers = list(TIERS)
    for iteration in range(len(ORDERS)):
        for offset, tier in enumerate(tiers):
            repetition = (iteration + offset) % len(ORDERS) + 1
            waits = ORDERS[repetition - 1]
            blocks.append([
                {"id": f"{tier}-r{repetition}-w{seconds}", "tier": tier, "repetition": repetition,
                 "order": order, "contextWaitSeconds": seconds, "plannedRuns": sum(TIERS[tier][1])}
                for order, seconds in enumerate(waits, start=1)
            ])
    return blocks


def service_templates(directory, credentials):
    source = bench.read_json(credentials)["model"] if credentials else {}
    token = os.environ.get("OPENCODE_GO_API_KEY") or source.get("apiKey")
    if not token:
        raise ValueError("缺少本机 OpenCode Go 服务凭据")
    templates = {}
    for seconds in ORDERS[0]:
        config = bench.read_json(PROFILE)
        config["model"]["apiKey"] = token
        config["taskMaintenance"]["contextWaitSeconds"] = seconds
        path = directory / f"wait-{seconds}.json"
        bench.write_json(path, config)
        templates[seconds] = path
    return templates


def trial_progress(batch, job):
    archive = batch / job["id"]
    result_file = archive / "result.json"
    if result_file.is_file():
        result = bench.read_json(result_file)
        row = bench.summary_row(result)
        trace = (result["trace"] or {}).get("tasks", [])
        runs = [run for task in trace for run in task["runs"]]
        waits = Counter()
        previous_session = None
        over_90 = 0
        for run in runs:
            session = run["session_id"]
            relation = ("first" if previous_session is None else
                        ("sameSession" if previous_session == session else "nextSession"))
            for wait in run["task_waits"]:
                if wait["trigger"] == "INITIAL_CONTEXT_LOAD":
                    waits[relation] += wait["waitedMs"]
                    over_90 += int(wait["waitedMs"] > 90000)
            previous_session = session
        grades = {}
        logs = {"final": archive / "grader.log",
                **{pos: archive / "checkpoints" / f"{pos}.log" for pos in result["checkpointGrades"]}}
        for label, log in logs.items():
            if log.is_file():
                try:
                    grades[label] = json.loads(log.read_text(encoding="utf-8").splitlines()[-1])["checks"]
                except (IndexError, KeyError, ValueError):
                    continue
        return {**job, "status": result["status"], "graderStatus": result["graderStatus"],
                "runs": row["runs"], "completedRuns": row["completed_runs"],
                "elapsedMs": row["task_elapsed_ms"] if row["completed_runs"] == job["plannedRuns"] else None,
                "waitMs": row["task_wait_ms"], "initialWaitMs": dict(waits), "initialWaitOver90Seconds": over_90,
                "medianFirstRequestMs": median(run.get("first_request_ms") for run in runs),
                "medianHandoffGapMs": median(run.get("prior_run_gap_ms") for run in runs),
                "curatorRuns": row["curator_runs"], "verifications": row["verifications"],
                "taskMemoryReadCalls": sum(tool["tool_name"] == "read_task_memory"
                                           for run in runs for tool in run["tool_readbacks"]),
                "taskMemorySearchCalls": sum(tool["tool_name"] in {"task_memory_search", "search_task_memory"}
                                             for run in runs for tool in run["tool_readbacks"]),
                "checkpointGrades": result["checkpointGrades"], "checks": grades, "errors": result["errors"]}
    progress_file = archive / "progress.json"
    if progress_file.is_file():
        runs = bench.read_json(progress_file)["runs"]
        return {**job, "status": "RUNNING", "runs": len(runs),
                "completedRuns": sum(run.get("status") == "COMPLETED" for run in runs)}
    return {**job, "status": "STARTING" if archive.exists() else "PENDING", "runs": 0, "completedRuns": 0}


def median(values):
    observed = [value for value in values if value is not None]
    return statistics.median(observed) if observed else None


def comparison(batch):
    plan = bench.read_json(batch / "plan.json")
    trials = [trial_progress(batch, job) for block in plan["blocks"] for job in block]
    pairs = []
    for tier in TIERS:
        for repetition in range(1, 4):
            rows = {row["contextWaitSeconds"]: row for row in trials
                    if row["tier"] == tier and row["repetition"] == repetition}
            baseline = rows[90]
            for seconds in (180, 0):
                candidate = rows[seconds]
                start, end = baseline.get("elapsedMs"), candidate.get("elapsedMs")
                saving = start - end if start is not None and end is not None else None
                pairs.append({"tier": tier, "repetition": repetition, "contextWaitSeconds": seconds,
                              "baselineStatus": baseline["status"], "candidateStatus": candidate["status"],
                              "savedMs": saving, "savedPercent": saving * 100 / start if saving is not None and start else None})
    groups = []
    for tier in TIERS:
        for seconds in (90, 180, 0):
            items = [row for row in trials if row["tier"] == tier and row["contextWaitSeconds"] == seconds]
            comparisons = [pair for pair in pairs if pair["tier"] == tier and pair["contextWaitSeconds"] == seconds]
            groups.append({"tier": tier, "contextWaitSeconds": seconds,
                           "statuses": dict(Counter(row["status"] for row in items)),
                           "medianElapsedMs": median(row.get("elapsedMs") for row in items),
                           "medianWaitMs": median(row.get("waitMs") for row in items),
                           "medianSavedMs": median(pair["savedMs"] for pair in comparisons),
                           "medianSavedPercent": median(pair["savedPercent"] for pair in comparisons)})
    return {"trialCounts": dict(Counter(row["status"] for row in trials)),
            "plannedRuns": sum(row["plannedRuns"] for row in trials),
            "acceptedRuns": sum(row["runs"] for row in trials),
            "completedRuns": sum(row["completedRuns"] for row in trials),
            "trials": trials, "groups": groups, "pairs": pairs}


def execute_block(args, cases, templates, block, batch):
    results = []
    for job in block:
        seconds = job["contextWaitSeconds"]
        options = argparse.Namespace(
            profile=f"context-wait-{seconds}", service=templates[seconds], parallel_cases=args.parallel_blocks,
            allow_real_model=True, startup_timeout=60, run_timeout=5400, observe=180, grade_timeout=180)
        results.append(bench.run_trial(options, cases[job["tier"]], batch, trial_id=job["id"]))
        bench.summarize(batch)
    return results


def run(args):
    batch = args.batch.resolve()
    if batch.exists():
        raise FileExistsError(f"批次路径已存在: {batch}")
    cases = prepare()
    image = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}",
                                     next(iter(cases.values()))["image"]], text=True).strip()
    blocks = schedule()
    bench.build_service(offline=True)
    with tempfile.TemporaryDirectory(prefix="jadecodeii-context-wait-services-") as credentials:
        templates = service_templates(Path(credentials), args.credentials_service)
        batch.mkdir(mode=0o700, parents=True)
        bench.write_json(batch / "plan.json", {
            "startedAt": datetime.now(timezone.utc).isoformat(), "parallelBlocks": args.parallel_blocks,
            "jadecodeCommit": bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip(),
            "fixtureCommits": {tier: case["baseCommit"] for tier, case in cases.items()},
            "sandboxImageId": image, "runTimeoutSeconds": 5400, "blocks": blocks})
        with ThreadPoolExecutor(max_workers=args.parallel_blocks) as pool:
            pending = [pool.submit(execute_block, args, cases, templates, block, batch) for block in blocks]
            results = [result for future in pending for result in future.result()]
        bench.write_json(batch / "comparison.json", comparison(batch))
    return 2 if any(map(bench.trial_has_errors, results)) else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("prepare", help="准备并核对三个固定起始仓库")
    launch = commands.add_parser("run", help="执行 27 个真实模型试次")
    launch.add_argument("--batch", required=True, type=Path)
    launch.add_argument("--credentials-service", type=Path)
    launch.add_argument("--parallel-blocks", type=int, default=3)
    launch.add_argument("--allow-real-model", action="store_true", required=True)
    status = commands.add_parser("status", help="从已归档结果和活动试次读取比较数据")
    status.add_argument("batch", type=Path)
    args = parser.parse_args()
    if args.action == "prepare":
        print(json.dumps({tier: case["baseCommit"] for tier, case in prepare().items()}, indent=2))
        return 0
    if args.action == "status":
        print(json.dumps(comparison(args.batch.resolve()), ensure_ascii=False, indent=2))
        return 0
    if not 1 <= args.parallel_blocks <= len(schedule()):
        parser.error("--parallel-blocks 必须介于 1 和 9 之间")
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
