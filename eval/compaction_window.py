#!/usr/bin/env python3
"""检查、启动或离线汇总 Django 单 Run 的 1M 与 128K 摘要对照。"""

import argparse
import csv
import json
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

import benchmark as bench
import benchmark_compaction as compaction
import benchmark_metrics as metrics
from benchmark_observation import local_environment


CASE_ID = "django__django-16263"
CASE_PATH = bench.EVAL / "cases/swe-bench-verified" / f"{CASE_ID}.json"
BASE = "321ecb40f4da842926e1bc07e11df4aabe53ca4b"
ORDER = ("A1", "B1", "B2", "A2", "A3", "B3")
GROUPS = {
    "A": {"profile": "compaction-window-1m", "totalWindowTokens": 1_048_576,
          "inputWindowTokens": 964_689, "compactionThresholdTokens": 943_718},
    "B": {"profile": "compaction-window-128k", "totalWindowTokens": 131_072,
          "inputWindowTokens": 94_371, "compactionThresholdTokens": 94_371},
}
TEST_COUNTS = {"FAIL_TO_PASS": 3, "PASS_TO_PASS": 100}


def profile_path(group):
    return bench.EVAL / "profiles" / (GROUPS[group]["profile"] + ".json")


def validate_case():
    case = bench.read_case(CASE_PATH)
    grader = case["grader"]
    if (case["id"] != CASE_ID or grader["kind"] != "swebench" or grader["instanceId"] != CASE_ID
            or case["baseCommit"] != BASE or len(case["sessions"]) != 1 or bench.run_count(case) != 1
            or not case["requireVerification"]):
        raise ValueError("题目必须是固定基线的 Django Verified 单 Session、单 Run 题，含正式验收")
    instance = bench.swebench_instance(Path(grader["datasetFile"]).read_bytes(), CASE_ID)
    for category, expected in TEST_COUNTS.items():
        tests = instance[category]
        if isinstance(tests, str):
            tests = json.loads(tests)
        if not isinstance(tests, list) or len(tests) != expected:
            raise ValueError(f"Django 官方 {category} 测试数量应为 {expected}")
    return case


def check_profiles(case):
    checked = {}
    common = []
    for group, expected in GROUPS.items():
        path = profile_path(group)
        config = bench.read_json(path)
        execution = config["execution"]
        window = execution.pop("inputWindowTokens")
        threshold = execution.pop("compactionThresholdTokens", None)
        configured = (1_048_576, None) if group == "A" else (94_371, 94_371)
        if (window, threshold) != configured or config["defaultSandboxImage"] != case["image"]:
            raise ValueError(f"{group} 组的窗口或 Worker 镜像与实验计划不符")
        common.append(config)
        effective = json.loads(subprocess.check_output(
            bench.java("com.jadecode.app.CompactionProfileMain", path),
            cwd=bench.ROOT, env=local_environment(), text=True))
        for role, limits in effective["roles"].items():
            if (limits["inputWindowTokens"] != expected["inputWindowTokens"] or limits["maxOutputTokens"] != 32_768
                    or (role in ("executor", "verifier")
                        and limits["compactionThresholdTokens"] != expected["compactionThresholdTokens"])):
                raise ValueError(f"{group} 组 {role} 的有效请求额度与实验计划不符")
        checked[group] = {**expected, **effective}
    if common[0] != common[1] or common[0]["model"] != {
        "type": "deepseek", "provider": "opencode-go", "reasoningEffort": "high",
    }:
        raise ValueError("两组必须使用同一 OpenCode Go DeepSeek High 配置，且仅覆盖窗口和门限")
    return checked


def inspect_plan(offline):
    case = validate_case()
    bench.build_service(offline)
    return case, {"caseId": CASE_ID, "baseCommit": BASE, "promptSha256": bench.json_digest(case["sessions"]),
                  "datasetSha256": case["grader"]["datasetSha256"], "testCounts": TEST_COUNTS,
                  "configuredImage": case["image"], "runTimeoutSeconds": None,
                  "groups": check_profiles(case), "order": ORDER}


def image_identity(image):
    identity = subprocess.check_output(
        ["docker", "image", "inspect", "--format", "{{.Id}}", image], env=local_environment(), text=True).strip()
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", identity):
        raise ValueError(f"未能确认本地 Django Worker 镜像的 ID: {image}")
    return identity


def service_templates(directory, credentials_service):
    key = None
    if not os.environ.get("OPENCODE_GO_API_KEY", "").strip():
        key = bench.read_json(credentials_service).get("model", {}).get("apiKey") if credentials_service else None
        if not isinstance(key, str) or not key.strip():
            raise ValueError("缺少 OpenCode Go 凭据，请设置 OPENCODE_GO_API_KEY 或提供本机服务配置")
    templates = {}
    for group in GROUPS:
        config = bench.read_json(profile_path(group))
        if key is not None:
            config["model"]["apiKey"] = key
        templates[group] = directory / profile_path(group).name
        bench.write_json(templates[group], config)
    return templates


def official_grade(archive, result):
    report = archive / "logs/run_evaluation" / archive.name / "jadecodeii" / CASE_ID / "report.json"
    grader = {"status": result.get("graderStatus"), "resolved": None, "scores": None, "report": None,
              "completePatch": result.get("finalPatch", {}).get("complete")}
    if report.is_file():
        record = bench.read_json(report)[CASE_ID]
        grader.update(report=str(report.relative_to(archive)), resolved=record.get("resolved"), scores={})
        tests_status = record.get("tests_status") or {}
        for category, expected in TEST_COUNTS.items():
            if tests := tests_status.get(category):
                passed, failed = len(tests["success"]), len(tests["failure"])
                grader["scores"][category] = {"passed": passed, "failed": failed, "expected": expected}
    return grader


def role_rollup(scopes):
    first = min(((scope["firstRequest"]["firstAttemptAtMs"], scope["runId"], scope["firstRequest"])
                 for scope in scopes if scope["firstRequest"]), default=None)
    generations = [item for scope in scopes for item in scope["generations"]]
    publications = [item for scope in scopes for item in scope["publications"]]
    return {"peakInputTokens": max((scope["peakInputTokens"] for scope in scopes
                                   if scope["peakInputTokens"] is not None), default=None),
            "modelAttempts": sum(scope["modelAttempts"] for scope in scopes),
            "generationRequests": len(generations), "published": len(publications),
            "generationsByTrigger": {trigger: sum(item["trigger"] == trigger for item in generations)
                                     for trigger in ("AUTOMATIC", "AGENT")},
            "firstRequest": {**first[2], "runId": first[1]} if first else None,
            "continued": any(scope["continued"] for scope in scopes)}


def collect_trial(batch, job):
    archive = batch / job["archive"]
    result_path = archive / "result.json"
    progress_path = archive / "progress.json"
    result = bench.read_json(result_path) if result_path.is_file() else {}
    progress = result or (bench.read_json(progress_path) if progress_path.is_file() else {})
    accepted = next(iter(progress.get("runs", [])), {})
    row = {**job, "status": result.get("status", "UNFINISHED" if archive.exists() else "NOT_STARTED"),
           "runStatus": accepted.get("status"), "runReason": accepted.get("reason"),
           "runId": accepted.get("runId"), "runElapsedMs": None,
           "timingMs": result.get("timingMs"), "errors": result.get("errors", []),
           "executor": None, "verifier": None, "tokenUsage": None, "detail": None}
    try:
        row["official"] = official_grade(archive, result)
    except (OSError, ValueError, TypeError, KeyError) as error:
        row["collectionErrors"] = [f"官方判分: {error}"]
    trace = archive / "trace.sqlite"
    if not trace.is_file():
        return row
    try:
        detail = compaction.collect(trace)
        path = archive / "compaction.json"
        bench.write_json(path, detail)
        run = detail["run"]
        row.update(tokenUsage=detail["tokenUsage"], detail=str(path.relative_to(batch)))
        if run:
            row.update(runStatus=run["status"], runReason=run["status_reason"], runId=run["id"],
                       runElapsedMs=metrics.duration(run["accepted_at"], run["finished_at"]))
        if not detail["captureInstalled"] and run:
            raise ValueError("SQLite 未保存试次的摘要发布记录")
        if executor := detail["executor"]:
            row["executor"] = {**role_rollup([executor]), "afterFirstRequest": executor["afterFirstRequest"]}
            row["verifier"] = role_rollup(detail["verifiers"])
    except (OSError, ValueError, TypeError, KeyError, sqlite3.Error) as error:
        row.setdefault("collectionErrors", []).append(f"摘要 Trace: {error}")
    return row


def group_summary(trials):
    observed = [row for row in trials if row["executor"] is not None]
    continued = sum(row["executor"]["continued"] for row in observed)
    completed = sum(row["runStatus"] == "COMPLETED" for row in trials)
    grades = [row["official"] for row in trials if row.get("official", {}).get("report")]
    return {"planned": len(trials), "completedRuns": completed, "withExecutorEvidence": len(observed),
            "executorUsedSummary": sum(row["executor"]["firstRequest"] is not None for row in observed),
            "executorContinuedAfterSummary": continued,
            "summaryContinuation": ("COVERED" if continued else
                                    "UNCOVERED" if len(observed) == len(trials)
                                    and all(row["status"] not in {"NOT_STARTED", "UNFINISHED"} for row in trials)
                                    else "UNKNOWN"),
            "withOfficialReport": len(grades), "officialPasses": sum(grade["resolved"] is True for grade in grades),
            "officialPassesOnCompletePatches": sum(grade["resolved"] is True and grade["completePatch"] is True
                                                  for grade in grades)}


def csv_row(row):
    executor, verifier = row["executor"] or {}, row["verifier"] or {}
    official = row.get("official", {})
    scores = official.get("scores") or {}
    return {"trial": row["id"], "group": row["group"], "status": row["status"], "run_status": row["runStatus"],
            "run_id": row["runId"], "run_reason": row["runReason"], "run_elapsed_ms": row["runElapsedMs"],
            "executor_peak_input_tokens": executor.get("peakInputTokens"),
            "verifier_peak_input_tokens": verifier.get("peakInputTokens"),
            "executor_summary_attempts": executor.get("modelAttempts"),
            "verifier_summary_attempts": verifier.get("modelAttempts"),
            "executor_summary_publications": executor.get("published"),
            "verifier_summary_publications": verifier.get("published"),
            "executor_first_summary_request": (executor.get("firstRequest") or {}).get("requestId"),
            "verifier_first_summary_request": (verifier.get("firstRequest") or {}).get("requestId"),
            "executor_turns_after_first": (executor.get("afterFirstRequest") or {}).get("turns"),
            "executor_replies_after_first": (executor.get("afterFirstRequest") or {}).get("repliedTurns"),
            "executor_continued_after_summary": executor.get("continued"),
            "grader_status": official.get("status"), "official_resolved": official.get("resolved"),
            "target_passed": scores.get("FAIL_TO_PASS", {}).get("passed"),
            "regression_passed": scores.get("PASS_TO_PASS", {}).get("passed"),
            "complete_patch": official.get("completePatch"), "archive": row["archive"]}


def write_report(batch):
    plan = bench.read_json(batch / "plan.json")
    trials = [collect_trial(batch, job) for job in plan["trials"]]
    report = {"caseId": plan["caseId"], "trials": trials, "groups": {
        group: group_summary([row for row in trials if row["group"] == group]) for group in GROUPS}}
    bench.write_json(batch / "comparison.json", report)
    rows = [csv_row(row) for row in trials]
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="", dir=batch, delete=False) as out:
        temporary = Path(out.name)
        try:
            writer = csv.DictWriter(out, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
            out.close()
            temporary.replace(batch / "compaction-summary.csv")
        finally:
            temporary.unlink(missing_ok=True)
    return report


def run_batch(args):
    case, plan = inspect_plan(args.offline)
    plan["imageIdentity"] = case["image"] = image_identity(case["image"])
    batch = args.batch if args.batch.is_absolute() or len(args.batch.parts) > 1 else bench.DEFAULT_RESULTS / args.batch
    batch = batch.resolve()
    salt = uuid.uuid4().hex[:12]
    plan["trials"] = [{"id": name, "group": name[0], "archive": f"{name}-{salt}"} for name in ORDER]
    results = []
    with tempfile.TemporaryDirectory(prefix="jadecodeii-compaction-profiles-") as directory:
        templates = service_templates(Path(directory), args.credentials_service)
        batch.mkdir(mode=0o700, parents=True)
        bench.write_json(batch / "plan.json", plan)
        try:
            for job in plan["trials"]:
                group = job["group"]
                trial_args = argparse.Namespace(service=templates[group], profile=GROUPS[group]["profile"],
                                                allow_real_model=args.allow_real_model, parallel_cases=1,
                                                run_timeout=None, observe=180,
                                                grade_timeout=args.grade_timeout, startup_timeout=45, restart_at_r16=False)
                results.append(bench.run_trial(trial_args, case, batch, trial_id=job["archive"],
                                               prepare_trace=compaction.install_capture))
        finally:
            report = write_report(batch)
        return 2 if any(map(bench.trial_has_errors, results)) or any(
            trial.get("collectionErrors") for trial in report["trials"]) else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    check = commands.add_parser("check", help="离线核对题目、配置和服务采用的窗口，输出试次计划")
    check.add_argument("--offline", action="store_true", help="仅使用本机 Maven 缓存")
    run = commands.add_parser("run", help="按计划使用正式服务依次执行六次")
    run.add_argument("--batch", type=Path, required=True, help="新批次目录，单段名称默认写入 eval/results")
    run.add_argument("--allow-real-model", action="store_true", required=True)
    run.add_argument("--credentials-service", type=Path, help="可选的本机 OpenCode Go 凭据配置")
    run.add_argument("--offline", action="store_true", help="仅使用本机 Maven 缓存")
    run.add_argument("--grade-timeout", type=bench.positive_seconds, default=1800,
                     help="官方判分器单试例时限，默认 1800 秒")
    report = commands.add_parser("report", help="从已有归档重建对照报告")
    report.add_argument("batch", type=Path)
    args = parser.parse_args()
    if args.action == "check":
        _, plan = inspect_plan(args.offline)
        print(json.dumps(plan, ensure_ascii=False, indent=2))
        return 0
    if args.action == "report":
        summary = write_report(args.batch.resolve(strict=True))
        print(json.dumps(summary["groups"], ensure_ascii=False, indent=2))
        return 2 if any(row.get("collectionErrors") for row in summary["trials"]) else 0
    return run_batch(args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as failure:
        print(failure, file=sys.stderr)
        sys.exit(2)
