#!/usr/bin/env python3
"""Run or report the six natural file_backup trials across JadeCode II and Pi."""

import argparse
import json
import os
import shutil
import signal
import sqlite3
import statistics
import subprocess
import sys
import tempfile
import threading
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
from functools import partial
from pathlib import Path

import benchmark as bench
import benchmark_pi as pi
from benchmark_observation import local_environment
from pi_model_broker import upstream_request


WAVES = (("A3", "P1"), ("P2", "P3"))
STAGES = {"5": 32, "11": 18, "15": 18, "final": 21}
CHECKPOINTS = {"5": (5, "checkpoint_1"), "11": (11, "checkpoint_2"),
               "15": (15, "checkpoint_3"), "final": (20, "checkpoint_4")}
CASE_OUTCOMES = {"passed", "failed", "skipped", "errors", "notRun"}
USAGE_FIELDS = ("attempts", "retries", "input_tokens", "cache_read_tokens", "cache_write_tokens",
                "output_tokens", "missingEndRecords", "missingFinalUsage")
DRIVER_FILES = ("benchmark_pi_comparison.py", "benchmark_pi.py", "pi_model_broker.py", "images/pi-rpc.mjs",
                "benchmark.py", "benchmark_long_report.py", "test_benchmark_pi.py")
PINNED_JADE = "006245d7e36d995bfb4d9f1821cb5c4e43323969"
DEFAULT_PI = Path.home() / ".pi/agent/install/releases" / pi.VERSION
A3_SOURCE = """
import argparse, sys
sys.path.insert(0, 'eval')
import benchmark as bench
from benchmark_compaction import install_capture
from pathlib import Path
case, profile, output = map(Path, sys.argv[1:])
settings = argparse.Namespace(service=profile, profile='A3', parallel_cases=2,
    run_timeout=None, startup_timeout=45, grade_timeout=1800, observe=180,
    allow_real_model=True, restart_at_r16=False)
result = bench.run_trial(settings, bench.read_case(case), output, trial_id='A3',
                         prepare_trace=install_capture)
sys.exit(2 if bench.trial_has_errors(result) else 0)
"""


def inputs(case_path, historical):
    plan = bench.read_json(historical / "plan.json")
    profile = historical / "profile-384k.json"
    case = bench.read_case(case_path)
    starter_tree = bench.git(case["repository"], "rev-parse", f"{case['baseCommit']}^{{tree}}").decode().strip()
    if (plan["commit"] != PINNED_JADE or plan["caseSha256"] != bench.file_digest(case_path)
            or plan["profileSha256"] != bench.file_digest(profile) or case["provenance"] != plan["provenance"]
            or case["id"] != "scb-file-backup" or list(map(len, case["sessions"])) != [5, 6, 4, 5]
            or case["gradeAfterRuns"] != [5, 11, 15] or not case["gradeFinalOnlyOnCompletion"]
            or bench.json_digest(case["sessions"]) != case["provenance"]["promptsSha256"]):
        raise ValueError("case、版本或配置与历史自然场不符")
    for trial in ("A1", "A2"):
        directory = historical / trial
        manifest = bench.read_json(directory / "manifest.json")
        result = bench.read_json(directory / "result.json")
        trace = bench.read_json(directory / "long-report.json")
        if (manifest["jadecodeCommit"] != PINNED_JADE or manifest["jadecodeWorktreeDirty"]
                or manifest["case"]["provenance"] != case["provenance"]
                or result["recovery"]["status"] != "NOT_INJECTED"
                or trace["runStability"]["completed"] != sum(map(len, case["sessions"]))):
            raise ValueError(f"{trial} is not the archived natural run")
        for stage, card in jade_stages(directory, result).items():
            if not card["counts"]:
                raise ValueError(card.get("evidenceError") or f"{trial} {stage} 缺少有效判分")
    return case, profile, plan, starter_tree


@contextmanager
def historical_checkout():
    with tempfile.TemporaryDirectory(prefix="jadecodeii-a3-") as directory:
        checkout = Path(directory) / "source"
        subprocess.run(["git", "-c", "core.hooksPath=/dev/null", "clone", "--quiet", "--shared",
                        "--no-checkout", str(bench.ROOT), str(checkout)], check=True, env=local_environment())
        bench.git(checkout, "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--detach", PINNED_JADE)
        yield checkout


def compile_historical(checkout, profile, effective):
    probe = """
import json, subprocess, sys
sys.path.insert(0, 'eval')
import benchmark as bench
bench.build_service(offline=True)
print(json.dumps(json.loads(subprocess.check_output(
    bench.java('com.jadecode.app.CompactionProfileMain', sys.argv[1]), text=True))))
"""
    actual = subprocess.check_output([sys.executable, "-B", "-c", probe, str(profile)],
                                     cwd=checkout, env=local_environment(), text=True)
    if json.loads(actual.splitlines()[-1]) != effective:
        raise ValueError("A3 profile no longer resolves to the archived settings")


def grade_summary(directory, stage, status, patch):
    folder = directory / ("grader" if stage == "final" else f"checkpoints/{stage}")
    path = folder / "summary.json"
    card = {"status": status, "counts": None, "patch": patch, "failingCases": [], "junit": None}
    scored = status in {"PASSED", "FAILED"}
    if not scored and not path.is_file():
        return card
    number, checkpoint = CHECKPOINTS[stage]
    patch_path = "patch.diff" if stage == "final" else f"checkpoints/{stage}.diff"
    try:
        if not patch or not patch.get("complete") or patch.get("path") != patch_path or patch.get("runNumber") != number:
            raise ValueError("交付记录与阶段不符")
        graded = bench.read_json(path)
        if not isinstance(graded, dict):
            raise ValueError("判分回执格式无效")
        digest = bench.file_digest(directory / patch_path)
        if digest != patch.get("sha256") or digest != graded.get("patchSha256"):
            raise ValueError("实际补丁、交付记录和判分回执的 SHA256 不一致")
        if (graded.get("checkpoint"), graded.get("expected"), graded.get("status")) != (checkpoint, STAGES[stage], status):
            raise ValueError("判分回执的阶段、用例数或状态与交付记录不一致")
        if scored:
            counts, cases = graded.get("counts"), graded.get("cases")
            if (not isinstance(counts, dict) or counts.keys() != CASE_OUTCOMES
                    or any(type(value) is not int for value in counts.values()) or not isinstance(cases, dict)
                    or len(cases) != STAGES[stage]
                    or any(not isinstance(value, str) or value not in CASE_OUTCOMES for value in cases.values())):
                raise ValueError("判分回执缺少有效用例和成绩")
            actual = Counter(cases.values())
            if (any(counts[name] != actual[name] for name in CASE_OUTCOMES)
                    or actual["errors"] or actual["notRun"]
                    or (status == "PASSED") != (actual["passed"] == STAGES[stage])):
                raise ValueError("判分回执的计数或通过结论与逐例结果不一致")
            card.update(counts=counts, failingCases=[name for name, value in cases.items() if value == "failed"],
                        junit=str(folder / "junit.xml") if (folder / "junit.xml").is_file() else None)
    except (OSError, ValueError) as error:
        card.update(status="INVALID_EVIDENCE", evidenceError=f"{directory.name} R{number} {path}: {error}")
    return card


def jade_stages(directory, result):
    patches = {**result.get("checkpointPatches", {}), "final": result.get("finalPatch")}
    grades = {**result["checkpointGrades"], "final": result["graderStatus"]}
    return {stage: grade_summary(directory, stage, grades.get(stage, "NOT_REACHED"), patches.get(stage))
            for stage in STAGES}


def jade_usage(directory, totals):
    trace = directory / "trace.sqlite"
    if not trace.is_file() or totals is None:
        return totals
    try:
        with closing(bench.metrics.open_trace(trace)) as db:
            missing_end, missing_usage = db.execute("""
                SELECT count(*) FILTER (WHERE u.attempt_id IS NULL),
                       count(*) FILTER (WHERE u.attempt_id IS NULL OR u.input_tokens IS NULL OR u.output_tokens IS NULL)
                FROM model_attempts a LEFT JOIN model_attempt_usage u USING (attempt_id)
            """).fetchone()
    except sqlite3.Error:
        return totals
    return {**totals, "missingEndRecords": missing_end, "missingFinalUsage": missing_usage}


def read_row(directory, harness):
    if not (directory / "result.json").is_file():
        return {"status": "UNFINISHED" if directory.is_dir() else "NOT_STARTED"}
    result = bench.read_json(directory / "result.json")
    if harness == "JadeCode II":
        path = directory / "long-report.json"
        long = bench.read_json(path) if path.is_file() else {}
        completed = sum(r.get("status") == "COMPLETED" for r in result["runs"])
        timing = long.get("timingMs", {})
        window = timing.get("runWindow")
        return {"status": result["status"], "errors": result["errors"], "runsCompleted": completed,
                "runWindowMs": window if completed == 20 else None,
                "observedRunWindowMs": (timing.get("runWindowObservedUntilShutdown") or window)
                if completed != 20 else None,
                "usage": jade_usage(directory, (long.get("usage") or {}).get("total")),
                "stages": jade_stages(directory, result),
                "continuityEvidence": str(directory / "long-report.json")}
    runs = result["runs"]
    completed = sum(r["status"] == "COMPLETED" for r in runs)
    started = runs[0].get("acceptedAtMs", runs[0]["sentAtMs"]) if runs else None
    end = runs[-1].get("finishedAtMs") if runs else None
    return {"status": result["status"], "errors": result["errors"],
            "terminalReason": (runs[-1].get("error") or runs[-1].get("stopReason")) if runs else None,
            "runsCompleted": completed,
            "runWindowMs": bench.metrics.duration(started, end) if completed == 20 else None,
            "observedRunWindowMs": bench.metrics.duration(started, result.get("executionEndedAtMs", end))
            if completed != 20 else None,
            "usage": {**pi.usage(directory), "retries": result["nativeRetries"]},
            "stages": {k: grade_summary(directory, k, result["patches"].get(k, {}).get("status", "NOT_REACHED"),
                                        result["patches"].get(k)) for k in STAGES},
            "continuityEvidence": str(directory / "result.json"),
            "sessionBoundaries": pi.session_boundaries(directory, result)}


def distribution(values):
    return {"samples": len(values), "median": statistics.median(values) if values else None,
            "min": min(values, default=None), "max": max(values, default=None)}


def report(batch):
    plan = bench.read_json(batch / "plan.json")
    error_file = batch / "batch-input-error.json"
    input_error = bench.read_json(error_file) if error_file.is_file() else None
    rows = {}
    for trial in ("A1", "A2", "A3", "P1", "P2", "P3"):
        historical = trial in {"A1", "A2"}
        harness = "JadeCode II" if trial.startswith("A") else "Pi"
        folder = (Path(plan["historical"]) if historical else batch) / trial
        row = {"harness": harness, "historical": historical, **read_row(folder, harness)}
        if input_error and trial in input_error["affectedTrials"]:
            for stage, card in row.get("stages", {}).items():
                if card["status"] in {"PASSED", "FAILED"}:
                    note = f"{trial} R{CHECKPOINTS[stage][0]} {input_error['message']}"
                    card.update(status="INVALID_EVIDENCE", counts=None, failingCases=[], evidenceError=note)
        rows[trial] = row
    groups = {}
    for harness in ("JadeCode II", "Pi"):
        group = [row for row in rows.values() if row["harness"] == harness]
        grades = {k: [card["counts"]["passed"] for row in group
                      if (card := row.get("stages", {}).get(k, {})).get("counts")
                      and card["status"] in {"PASSED", "FAILED"}] for k in STAGES}
        common = {}
        for k in STAGES:
            sets = [set(card["failingCases"]) for row in group
                    if (card := row.get("stages", {}).get(k, {})).get("counts")
                    and card["status"] in {"PASSED", "FAILED"}]
            common[k] = sorted(set.intersection(*sets)) if sets else []
        groups[harness] = {"stages": {k: distribution(v) for k, v in grades.items()},
                           "finalAllPassed": sum(v == STAGES["final"] for v in grades["final"]),
                           "runWindowMs": distribution([row["runWindowMs"] for row in group
                                                       if row.get("runWindowMs") is not None]),
                           "observedRunWindowMs": distribution([row["observedRunWindowMs"] for row in group
                                                               if row.get("observedRunWindowMs") is not None]),
                           "usage": {key: distribution([usage[key] for row in group
                                                        if (usage := row.get("usage")) and usage.get(key) is not None])
                                     for key in USAGE_FIELDS},
                           "commonFailingCases": common}
    errors = [card["evidenceError"] for row in rows.values() for card in row.get("stages", {}).values()
              if "evidenceError" in card]
    comparison = {"trials": rows, "groups": groups, "gradeEvidenceErrors": errors, "batchInputError": input_error}
    bench.write_json(batch / "comparison.json", comparison)
    lines = ["| 试次 | 状态 | 完成 Run | 完整执行秒数 | 提前结束观察秒数 | R5 | R11 | R15 | R20 |",
             "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for trial, row in rows.items():
        stage_cells = []
        for stage, count in STAGES.items():
            cell = row.get("stages", {}).get(stage, {})
            if cell.get("status") == "INVALID_EVIDENCE":
                stage_cells.append("证据无效")
            else:
                stage_cells.append(f"{cell['counts']['passed']}/{count}" if cell.get("counts") else "—")
        durations = ["—" if row.get(key) is None else f"{row[key] / 1000:.3f}"
                     for key in ("runWindowMs", "observedRunWindowMs")]
        lines.append(f"| {trial} | {row['status']} | {row.get('runsCompleted', '—')} | " + " | ".join(durations) + " | "
                     + " | ".join(stage_cells) + " |")
    lines.extend(["", "| 试次 | 模型尝试 | 重试 | 已知普通输入 | 已知缓存读取 | 已知缓存写入 | 已知输出 | 缺结束记录 | 缺最终用量 |",
                  "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"])
    for trial, row in rows.items():
        usage = row.get("usage") or {}
        cells = [f"{usage[field]:,}" if usage.get(field) is not None else "—" for field in USAGE_FIELDS]
        lines.append(f"| {trial} | " + " | ".join(cells) + " |")
    if errors:
        lines += ["", "判分证据错误", "", *(f"- {error}" for error in errors)]
        for error in errors:
            print(error, file=sys.stderr)
    if input_error:
        lines.extend(["", input_error["message"]])
        print(input_error["message"], file=sys.stderr)
    (batch / "comparison.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return comparison


def a3(checkout, case_path, profile, batch, key, cancel):
    with (batch / "A3-driver.log").open("w", encoding="utf-8") as output:
        with subprocess.Popen([sys.executable, "-B", "-c", A3_SOURCE, str(case_path), str(profile), str(batch)],
                              cwd=checkout, env={**local_environment(), "OPENCODE_GO_API_KEY": key},
                              stdout=output, stderr=subprocess.STDOUT, start_new_session=True) as process:
            while process.poll() is None:
                if cancel.wait(0.25):
                    os.killpg(process.pid, signal.SIGINT)
                    try:
                        process.wait(timeout=45)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                    break
            return process.wait()


def driver_digests():
    return {name: bench.file_digest(bench.EVAL / name) for name in DRIVER_FILES}


def grader_digests(case):
    script = Path(case["grader"]["command"][1]).resolve(strict=True)
    return {str(path): bench.file_digest(path) for path in (script, script.with_name("prepare.py"))}


def batch_inputs_match(case_path, case, checked, batch, wave, phase):
    mismatches = []
    for label, actual, expected in (
            ("case", lambda: bench.file_digest(case_path), checked["caseSha256"]),
            ("评测驱动", driver_digests, checked["driverDigests"]),
            ("判分脚本", lambda: grader_digests(case), checked["graderDigests"])):
        try:
            if actual() != expected:
                mismatches.append(label)
        except OSError as error:
            mismatches.append(f"{label}（{error}）")
    if not mismatches:
        return True
    message = f"批次输入核对失败（{phase} {' / '.join(wave)}）：{'、'.join(mismatches)}"
    bench.write_json(batch / "batch-input-error.json", {"phase": phase, "wave": wave, "changes": mismatches,
                     "affectedTrials": wave if phase == "afterWave" else [], "message": message})
    return False


def check(args):
    case, profile, original, tree = inputs(args.case, args.historical)
    grader = grader_digests(case)
    args.output.mkdir(mode=0o700, parents=True)
    image = pi.prepare_image(case["image"], args.output, args.pi_release.resolve(strict=True),
                             args.node.resolve(strict=True))
    with historical_checkout() as checkout:
        compile_historical(checkout, profile, original["effectiveProfile"])
    subprocess.run([sys.executable, "-B", str(bench.EVAL / "cases/scb-file-backup/check_grader.py"),
                    "--case", str(args.case), "--output", str(args.output / "official")],
                   cwd=bench.ROOT, check=True, env=local_environment())
    from test_benchmark_pi import exercise
    exercise(case, args.output / "pi-smoke", image)
    report_fixture = args.output / "history-report"
    report_fixture.mkdir()
    bench.write_json(report_fixture / "plan.json", {"historical": str(args.historical)})
    if report(report_fixture)["gradeEvidenceErrors"]:
        raise ValueError("历史试次判分证据未通过核对")
    if grader_digests(case) != grader:
        raise ValueError("预检期间判分脚本已变化")
    bench.write_json(args.output / "receipt.json", {"caseSha256": original["caseSha256"],
                     "profileSha256": original["profileSha256"], "piVersion": pi.VERSION, "piImage": image,
                     "starterTree": tree, "jadeServiceCommit": PINNED_JADE, "driverDigests": driver_digests(),
                     "graderDigests": grader,
                     "driverCommit": bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip()})


def run(args):
    case, profile, original, tree = inputs(args.case, args.historical)
    checked = bench.read_json(args.preflight / "receipt.json")
    if ((checked["caseSha256"], checked["profileSha256"], checked["starterTree"], checked["piVersion"])
            != (original["caseSha256"], original["profileSha256"], tree, pi.VERSION)
            or checked["driverDigests"] != driver_digests()):
        raise ValueError("预检不对应本批输入")
    if grader_digests(case) != checked.get("graderDigests"):
        raise ValueError("实际判分脚本与预检不一致")
    image = checked["piImage"]
    found = pi.docker("image", "inspect", image, "--format", "{{.Id}}", capture_output=True, text=True)
    if found.stdout.strip() != image:
        raise ValueError("Pi image is not the exact image that passed preflight")
    key = os.environ.get("OPENCODE_GO_API_KEY", "").strip()
    if not key and args.credentials_service:
        key = bench.read_json(args.credentials_service)["model"].get("apiKey", "").strip()
    if not key:
        raise ValueError("需要 OPENCODE_GO_API_KEY 或 --credentials-service")
    args.batch.mkdir(mode=0o700, parents=True)
    profile = Path(shutil.copyfile(profile, args.batch / profile.name))
    bench.write_json(args.batch / "plan.json", {**checked, "waves": WAVES, "historical": str(args.historical),
                     "case": str(args.case), "provenance": case["provenance"],
                     "driverCommit": bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip()})
    cancel = threading.Event()

    def execute(name):
        print(f"{name} starting", flush=True)
        if name == "A3":
            return a3(checkout, args.case, profile, args.batch, key, cancel)
        result = pi.run_trial(case, args.batch / name, image, partial(upstream_request, key=key), cancel)
        return 2 if result["status"] == "INCOMPLETE" else 0

    errors = []
    wave_in_progress = None
    try:
        with historical_checkout() as checkout:
            compile_historical(checkout, profile, original["effectiveProfile"])
            with ThreadPoolExecutor(max_workers=2) as pool:
                try:
                    for wave in WAVES:
                        if not batch_inputs_match(args.case, case, checked, args.batch, wave, "beforeWave"):
                            break
                        wave_in_progress = wave
                        futures = {name: pool.submit(execute, name) for name in wave}
                        for name, future in futures.items():
                            try:
                                if future.result():
                                    errors.append(name)
                            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
                                errors.append(name)
                                bench.write_json(args.batch / f"{name}-driver-error.json", {"error": str(error)})
                        matches = batch_inputs_match(args.case, case, checked, args.batch, wave, "afterWave")
                        wave_in_progress = None
                        if not matches:
                            break
                except KeyboardInterrupt:
                    cancel.set()
                    raise
    finally:
        if wave_in_progress is not None:
            batch_inputs_match(args.case, case, checked, args.batch, wave_in_progress, "afterWave")
        comparison = report(args.batch)
        if comparison["gradeEvidenceErrors"] or comparison["batchInputError"]:
            errors.append("grading")
    return 2 if errors else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    inspect = commands.add_parser("check")
    launch = commands.add_parser("run")
    read = commands.add_parser("report")
    for command in (inspect, launch):
        command.add_argument("--case", type=Path, required=True)
        command.add_argument("--historical", type=Path, required=True)
    inspect.add_argument("--output", type=Path, required=True)
    inspect.add_argument("--pi-release", type=Path, default=DEFAULT_PI)
    inspect.add_argument("--node", type=Path, default=shutil.which("node"))
    launch.add_argument("--batch", type=Path, required=True)
    launch.add_argument("--preflight", type=Path, required=True)
    launch.add_argument("--allow-real-model", action="store_true", required=True)
    launch.add_argument("--credentials-service", type=Path)
    read.add_argument("batch", type=Path)
    args = parser.parse_args()
    for name, value in vars(args).items():
        if isinstance(value, Path):
            setattr(args, name, value.resolve())
    if args.action == "check":
        if args.node is None:
            parser.error("check requires --node or a local Node executable")
        check(args)
        return 0
    if args.action == "report":
        comparison = report(args.batch)
        return 2 if comparison["gradeEvidenceErrors"] or comparison["batchInputError"] else 0
    return run(args)


if __name__ == "__main__":
    sys.exit(main())
