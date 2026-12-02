"""Run one natural trial per harness and compare Jade token usage against the historical median."""
import argparse
import os
import shutil
import sqlite3
import statistics
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from functools import partial
from pathlib import Path

from prepare_case import GRADER_DIR, bench, contents_digest
from candidates import observe
import benchmark_pi as pi
from benchmark_compaction import install_capture
from benchmark_pi_comparison import jade_usage
from pi_model_broker import upstream_request


STAGES = (("4", 39), ("8", 23), ("12", 25), ("16", 30), ("final", 20))
TOKENS = ("input_tokens", "cache_read_tokens", "cache_write_tokens", "output_tokens")
SPEC12 = "ad0506d6b765a33414088414c4cdd73566bebd3f"
J2_FILES = {
    "trace.sqlite": "9c252dea0623e7737a74d8c87714970cda32fedda6b971c4366142206fffa561",
    "result.json": "5b8f35a5b188eee808263e6c5ef25cc27e4e1dec303bc4cb2767cb3354a72279",
    "manifest.json": "7964acf7037c09024e482b22c8865975a8e0c67daf1e55717d8bb3aea245d570",
    "task-maintenance.json": "e53262d8182ed350036281d6b7601aab763672d3c2fa41392e26a72cda58794c",
}


def verify_j2_baseline(directory):
    if bench.file_digest(directory.parent / "plan.json") != "c631d282b9f424d50929ca2cb1e281cd53bfde2184a03b5897000bcf3df99af3":
        raise ValueError("J2 plan differs from the frozen inputs")
    for filename, digest in J2_FILES.items():
        if bench.file_digest(directory / filename) != digest:
            raise ValueError(f"Historical J2 {filename} differs from the frozen v8 trial")
    grades = {}
    for stage, _ in STAGES:
        folder = "grader" if stage == "final" else f"checkpoints/{stage}"
        grades[stage] = bench.file_digest(directory / folder / "summary.json")
    if bench.json_digest(grades) != "725bd9b50318870448b7f0c5d8f0f89c5a285bd5acc7ca2a26c51de0ab66b0b1":
        raise ValueError("Historical J2 official grades differ from the frozen v8 trial")


def check_spec12_service(commit):
    # Infra commits may follow the product revision; pin the actual Maven and service sources.
    for path in ("src/main", "pom.xml"):
        if bench.git(bench.ROOT, "rev-parse", f"{commit}:{path}") != bench.git(bench.ROOT, "rev-parse", f"{SPEC12}:{path}"):
            raise ValueError(f"J3 requires Spec 12 service sources: {path}")


def known_tokens(usage):
    return sum(usage.get(field) or 0 for field in TOKENS)


def jade(case_file, profile, batch, *, trial_id="J1", scripted=False, drain=None):
    case = bench.read_case(case_file)
    stop = threading.Event()
    settings = argparse.Namespace(service=profile, profile="Jade-pilot", parallel_cases=2 if drain is None else 1,
                                  run_timeout=None, startup_timeout=90, grade_timeout=1800, observe=180,
                                  allow_real_model=not scripted, restart_at_r16=False)
    with ThreadPoolExecutor(max_workers=1) as pool:
        tasks = []

        def prepare(database):
            install_capture(database)
            if drain:
                from task_maintenance import install_terminal_capture
                install_terminal_capture(database)
            tasks.append(pool.submit(observe, database, batch / trial_id, case, stop))

        try:
            result = bench.run_trial(settings, case, batch, trial_id=trial_id, prepare_trace=prepare,
                                     finish_runs=drain.finish if drain else None,
                                     on_terminal=drain.terminal if drain else None,
                                     service_main="com.jadecode.app.TaskMemorySmokeMain" if scripted else None)
        finally:
            stop.set()
        for task in tasks:
            task.result()
    return 2 if bench.trial_has_errors(result) else 0


def check_memory_inputs(case_file, preflight, historical, baseline_name="J1"):
    case = bench.read_case(case_file)
    old = bench.read_json(historical / "plan.json")
    profile = historical / "profile-384k.json"
    receipt = bench.read_json(preflight / "receipt.json")
    grades = [(r["stage"], r["reference"], r["passed"], r["total"]) for r in receipt["grades"]]
    expected = [(s, i, n, n) for i, (s, n) in enumerate(STAGES, 1)] + [("final", 4, 0, 20)]
    expected_trials = ["J2"] if baseline_name == "J2" else ["J1", "P1"]
    if (old["trials"] != expected_trials or case["id"] != "scb-database-migration"
            or list(map(len, case["sessions"])) != [4] * 5 or case["goalRuns"] != list(range(1, 21))
            or case["gradeAfterRuns"] != [4, 8, 12, 16] or not case["gradeFinalOnlyOnCompletion"]
            or grades != expected or case["image"] != old["workerImage"]
            or not (bench.file_digest(case_file) == bench.file_digest(historical / "case.json")
                    == receipt["caseSha256"] == old["caseSha256"])
            or bench.file_digest(profile) != old["profileSha256"]
            or bench.json_digest(case["sessions"]) != receipt["promptsSha256"]
            or bench.file_digest(GRADER_DIR / "grade.py") != receipt["graderSha256"]
            or bench.file_digest(GRADER_DIR / "prepare.py") != receipt["graderInputsCodeSha256"]
            or contents_digest(case_file.parent / "upstream/database_migration", ("tests",))
            != case["provenance"]["testsAndAssetsSha256"]):
        raise ValueError("Frozen database_migration case/profile/grader/preflight mismatch")
    baseline = historical / baseline_name
    result = bench.read_json(baseline / "result.json")
    if (len(result["runs"]) != 20 or any(r["status"] != "COMPLETED" for r in result["runs"])
            or any(stage_result(baseline, result, s, n)["status"] not in {"PASSED", "FAILED"} for s, n in STAGES)):
        raise ValueError(f"Historical {baseline_name} lacks all 20 completed Runs and five valid grades")
    return case, old, profile


def fixed_profile(template, batch):
    from test_benchmark import delivery_script, reply, tool, verify
    complete = reply({"type": "text", "text": "阶段需求已完成。"})
    requests = delivery_script("print('fixture')")
    requests["mr-run-1-t1"] = complete
    requests["mr-run-1-t2"] = tool("write_file", path="migration_tool.py", content="print('fixture')\n")
    for number in range(2, 21):
        requests[f"mr-run-{number}-t1"] = complete
        requests[f"vr-verification-reply-run-{number}-t1-t1"] = verify(True)
    for number in range(1, 101):
        requests[f"task-rollout-{number}"] = tool("record_task_memory", items=[])
    script = batch / "fixed-replies.json"
    bench.write_json(script, {"requests": requests})
    settings = bench.read_json(template)
    settings["model"] = {"type": "scripted", "scriptFile": str(script)}
    profile = batch / "profile-scripted.json"
    bench.write_json(profile, settings)
    return profile


def jade_only(args):
    from memory_report import write_comparison
    from task_maintenance import TaskDrain
    case_file = args.case.resolve(strict=True)
    preflight = args.preflight.resolve(strict=True)
    if args.drain_seconds < 0:
        raise ValueError("--drain-seconds must be nonnegative")
    service_commit = bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip()
    if args.baseline_j2:
        baseline = args.baseline_j2.resolve(strict=True)
        historical = baseline.parent
        trial_id = "J3"
        if baseline.name != "J2":
            raise ValueError("--baseline-j2 must point to the archived J2 trial directory")
        verify_j2_baseline(baseline)
        check_spec12_service(service_commit)
        if bench.git(bench.ROOT, "status", "--porcelain", "--", "src/main", "pom.xml"):
            raise ValueError("J3 requires the pinned service and Maven sources on disk")
        if args.drain_seconds < 300:
            raise ValueError("J3 needs the 300 second comparison window")
    else:
        historical = args.historical.resolve(strict=True)
        baseline = historical / "J1"
        trial_id = "J2"
    case, old, profile = check_memory_inputs(case_file, preflight, historical, baseline.name)
    if not args.scripted and not os.environ.get("OPENCODE_GO_API_KEY", "").strip():
        raise ValueError("Set OPENCODE_GO_API_KEY for the real Jade trial")
    bench.build_service(True)
    batch = args.batch.resolve()
    batch.mkdir(mode=0o700, parents=True)
    shutil.copyfile(case_file, batch / "case.json")
    shutil.copyfile(profile, batch / "profile-384k.json")
    plan = {"trials": [trial_id], "mode": "scripted" if args.scripted else "real",
            "case": str(case_file), "caseSha256": old["caseSha256"], "workerImage": case["image"],
            "profileSha256": old["profileSha256"], "sessions": [4] * 5, "preflight": str(preflight),
            "preflightSha256": bench.file_digest(preflight / "receipt.json"),
            "historical": str(historical), "baseline": str(baseline),
            "baselineTraceSha256": bench.file_digest(baseline / "trace.sqlite"),
            "baselineResultSha256": bench.file_digest(baseline / "result.json"),
            "drainSeconds": args.drain_seconds}
    if trial_id == "J3":
        plan.update(serviceCommit=service_commit, serviceSourceRevision=SPEC12, comparisonSeconds=300)
    bench.write_json(batch / "plan.json", plan)
    effective = fixed_profile(profile, batch) if args.scripted else batch / "profile-384k.json"
    drain = TaskDrain(batch / trial_id, args.drain_seconds, plan.get("comparisonSeconds"))
    code = jade(case_file, effective, batch, trial_id=trial_id, scripted=args.scripted, drain=drain)
    if not drain.path.exists():
        bench.write_json(drain.path, drain.record)
    if not (batch / trial_id / "trace.sqlite").is_file():
        bench.write_json(batch / "memory-comparison.json", {"mode": plan["mode"], "status": "MISSING_TRACE",
                        "errors": bench.read_json(batch / trial_id / "result.json")["errors"]})
        return 2
    try:
        comparison = write_comparison(batch / trial_id, baseline, batch / "memory-comparison.json")
    except (ValueError, KeyError, OSError, sqlite3.Error) as failure:
        result = bench.read_json(batch / trial_id / "result.json")
        bench.write_json(batch / "memory-comparison.json", {
            "mode": plan["mode"], "status": "INVALID_EVIDENCE", "reason": str(failure),
            "runsObserved": len(result["runs"]), "runErrors": result["errors"],
            "taskMaintenanceStatus": drain.record["status"],
        })
        return 2
    return 0 if (not code and comparison["trial"]["completed"] and comparison["allStagesComparable"]
                 and drain.record["status"] == "DRAINED") else 2


def stage_result(directory, result, stage, expected):
    final = stage == "final"
    if directory.name == "P1":
        patch = result["patches"].get(stage)
    else:
        patch = result.get("finalPatch") if final else result.get("checkpointPatches", {}).get(stage)
    if not patch or not patch.get("complete"):
        return {"status": "NOT_REACHED"}
    target = directory / ("grader" if final else f"checkpoints/{stage}") / "summary.json"
    if not target.is_file():
        return {"status": "MISSING_GRADE"}
    data = bench.read_json(target)
    passed = sum(s == "passed" for s in data["cases"].values())
    accepted = "PASSED" if passed == expected else "FAILED"
    number = 5 if final else int(stage) // 4
    patch_path = directory / patch["path"]
    if (data["checkpoint"] != f"checkpoint_{number}" or data["status"] != accepted or data["expected"] != expected
            or set(data["cases"].values()) - {"passed", "failed"} or len(data["cases"]) != expected
            or data["counts"]["passed"] != passed or patch["runNumber"] != number * 4
            or data["patchSha256"] != patch["sha256"] or not patch_path.is_file() or bench.file_digest(patch_path) != patch["sha256"]):
        return {"status": "INVALID_EVIDENCE"}
    return {"status": accepted, "passed": passed, "total": expected, "patchSha256": patch["sha256"]}


def candidate_receipts(directory):
    candidates = []
    trace = directory / "trace.sqlite"
    if trace.is_file():
        with sqlite3.connect(trace.resolve().as_uri() + "?mode=ro", uri=True) as db:
            for vid, rid, reply, digest, passed, summary in db.execute("""
                SELECT v.id, v.executor_run_id, v.executor_final_reply_id, v.content_digest,
                       p.passed, p.summary FROM verifier_runs v
                LEFT JOIN verifier_reports p ON p.verifier_run_id = v.id ORDER BY v.created_order
            """):
                receipt = directory / "candidates" / f"{vid}.json"
                captured = bench.read_json(receipt) if receipt.is_file() else {}
                patch = receipt.parent / captured.get("patch", "")
                evidence = (captured.get("contentDigest") == digest and captured.get("replyId") == reply
                            and captured.get("runId") == rid
                            and patch.is_file() and bench.file_digest(patch) == captured.get("patchSha256"))
                candidates.append({"id": vid, "runId": rid, "replyId": reply, "passed": passed,
                                   "summary": summary, "verifiedPatch": evidence})
    return candidates


def report(batch):
    plan = bench.read_json(batch / "plan.json")
    output = {"historical": plan["historical"], "trials": {}}
    for name in ("J1", "P1"):
        directory = batch / name
        if not (directory / "result.json").is_file():
            output["trials"][name] = {"status": "UNFINISHED"}
            continue
        result = bench.read_json(directory / "result.json")
        if name == "J1":
            usage = jade_usage(directory, ((result.get("trace") or {}).get("tokenUsage") or {}).get("total")) or {}
        else:
            usage = pi.usage(directory)
        row = {"status": result["status"], "runsCompleted": sum(r.get("status") == "COMPLETED" for r in result["runs"]),
               "sessionsReached": len(set(r["sessionNumber"] for r in result["runs"])), "usage": usage,
               "knownTokens": known_tokens(usage), "errors": result["errors"],
               "stages": {s: stage_result(directory, result, s, n) for s, n in STAGES}}
        output["trials"][name] = row
        if name == "J1":
            row["candidates"] = candidate_receipts(directory)
            lower, upper = plan["historical"]["interval"]
            usable = row["runsCompleted"] == 20 and all(usage.get(k) is not None for k in TOKENS)
            row["differencePercent"] = (row["knownTokens"] / plan["historical"]["median"] - 1) * 100 if usable else None
            row["knownTokensWithin20Percent"] = lower <= row["knownTokens"] <= upper if usable else None
    bench.write_json(batch / "comparison.json", output)
    return output


def run(args):
    case_file = args.case.resolve(strict=True)
    case = bench.read_case(case_file)
    checked = bench.read_json(args.preflight / "receipt.json")
    historical = args.historical.resolve(strict=True)
    old = bench.read_json(historical / "plan.json")
    token_rows = bench.read_json(historical / "comparison.json")["trials"]
    totals = {k: known_tokens(token_rows[k]["usage"]) for k in ("A1", "A2", "A3")}
    median = statistics.median(totals.values())
    image = old["piImage"]
    profile = historical / "profile-384k.json"
    expected_grades = [(s, i, n, n) for i, (s, n) in enumerate(STAGES, 1)] + [("final", 4, 0, 20)]
    observed_grades = [(x["stage"], x["reference"], x["passed"], x["total"]) for x in checked["grades"]]
    if (observed_grades != expected_grades or list(map(len, case["sessions"])) != [4] * 5 or case["goalRuns"] != list(range(1, 21))
            or case["gradeAfterRuns"] != [4, 8, 12, 16] or case["image"] != old["provenance"]["executionImageId"]
            or bench.file_digest(profile) != old["profileSha256"] or old["piVersion"] != pi.VERSION
            or bench.file_digest(case_file) != checked["caseSha256"] or bench.json_digest(case["sessions"]) != checked["promptsSha256"]
            or checked["graderSha256"] != bench.file_digest(GRADER_DIR / "grade.py")
            or checked["graderInputsCodeSha256"] != bench.file_digest(GRADER_DIR / "prepare.py")):
        raise ValueError("The frozen inputs differ from their checked receipts")
    if args.not_before.tzinfo is None:
        raise ValueError("--not-before requires an explicit time zone")
    if pi.docker("run", "--rm", "--network", "none", "--entrypoint", "node", image, pi.CLI, "--version",
                 capture_output=True, text=True).stdout.strip() != pi.VERSION:
        raise ValueError("Pi version mismatch")
    key = os.environ.get("OPENCODE_GO_API_KEY") or bench.read_json(args.credentials_service)["model"]["apiKey"]
    if not key.strip():
        raise ValueError("No provider credential")
    bench.build_service(True)
    batch = args.batch.resolve()
    batch.mkdir(mode=0o700, parents=True)
    shutil.copyfile(case_file, batch / "case.json")
    shutil.copyfile(profile, batch / "profile-384k.json")
    missing = {k: token_rows[k]["usage"]["missingFinalUsage"] for k in totals}
    bench.write_json(batch / "plan.json", {
        "case": str(case_file), "caseSha256": checked["caseSha256"], "preflight": str(args.preflight.resolve()),
        "jadeCommit": bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip(), "piVersion": pi.VERSION,
        "piImage": image, "workerImage": case["image"], "profileSha256": old["profileSha256"],
        "notBefore": args.not_before.isoformat(), "trials": ["J1", "P1"], "sessions": [4] * 5,
        "historical": {"knownTotalTokens": totals, "missingFinalUsage": missing, "median": median,
                       "interval": [int(median * 0.8), int(median * 1.2)], "source": str(historical / "comparison.json")}})
    while (remaining := args.not_before.timestamp() - time.time()) > 0:
        time.sleep(min(remaining, 15))
    cancel = threading.Event()
    try:
        with (batch / "J1-driver.log").open("w") as log:
            cmd = [sys.executable, "-B", str(Path(__file__).resolve()), "jade", "--allow-real-model",
                   str(case_file), str(profile), str(batch)]
            with subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT,
                                  env={**bench.observation.local_environment(), "OPENCODE_GO_API_KEY": key}) as process:
                try:
                    pi.run_trial(case, batch / "P1", image, partial(upstream_request, key=key), cancel)
                finally:
                    cancel.set()
                    jade_exit = process.wait()
    finally:
        rows = report(batch)["trials"]
    return 0 if jade_exit == 0 and all(row.get("runsCompleted") == 20 and all(
        v["status"] in {"PASSED", "FAILED"} for v in row["stages"].values()) for row in rows.values()) else 2


if __name__ == "__main__":
    if sys.argv[1:3] == ["jade", "--allow-real-model"]:
        case_file, profile, batch = map(Path, sys.argv[3:])
        plan = bench.read_json(batch / "plan.json")
        if (time.time() < datetime.fromisoformat(plan["notBefore"]).timestamp()
                or bench.file_digest(case_file) != plan["caseSha256"] or bench.file_digest(profile) != plan["profileSha256"]):
            raise ValueError("The Jade trial is outside the recorded start conditions")
        sys.exit(jade(case_file, profile, batch))
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    launch = commands.add_parser("run")
    launch.add_argument("--case", type=Path, required=True)
    launch.add_argument("--preflight", type=Path, required=True)
    launch.add_argument("--historical", type=Path, required=True)
    launch.add_argument("--credentials-service", type=Path, required=True)
    launch.add_argument("--not-before", type=datetime.fromisoformat, required=True)
    launch.add_argument("--batch", type=Path, required=True)
    launch.add_argument("--allow-real-model", action="store_true", required=True)
    memory = commands.add_parser("jade-only", help="运行单场数据库迁移长程试次并对照指定基线")
    for option in ("case", "preflight", "batch"):
        memory.add_argument("--" + option, type=Path, required=True)
    baseline = memory.add_mutually_exclusive_group(required=True)
    baseline.add_argument("--historical", type=Path, help="J1 所在批次目录，用于原 J1→J2 对照")
    baseline.add_argument("--baseline-j2", type=Path, help="使用已归档的 J2 试次目录作为 Spec 12 J3 的直接对照")
    memory.add_argument("--drain-seconds", type=int, default=300, help="R20 后自然排空观察窗口")
    mode = memory.add_mutually_exclusive_group(required=True)
    mode.add_argument("--scripted", action="store_true")
    mode.add_argument("--allow-real-model", action="store_true")
    replay = commands.add_parser("report")
    replay.add_argument("batch", type=Path)
    args = parser.parse_args()
    if args.command == "run":
        sys.exit(run(args))
    if args.command == "jade-only":
        sys.exit(jade_only(args))
    report(args.batch.resolve())
