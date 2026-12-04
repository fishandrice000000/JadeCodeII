#!/usr/bin/env python3
"""运行 file_backup 的两场自然对照和两场随机进程中断试次。"""

import argparse
import json
import os
import secrets
import signal
import subprocess
import sys
from functools import partial
from pathlib import Path

import benchmark as bench
from benchmark_compaction import install_capture
from benchmark_observation import local_environment
from random_restart import RandomRestart


TRIALS = {"A1": None, "A2": None, "B1": (25 * 60, 35 * 60), "B2": (8 * 60, 12 * 60)}
INPUT = 348_651
OUTPUT = 32_768


def preflight(case_path, batch, offline):
    if not hasattr(os, "pidfd_open") or not hasattr(signal, "pidfd_send_signal"):
        raise RuntimeError("随机中断需要 Linux PID 文件描述符支持")
    os.close(os.pidfd_open(os.getpid()))
    case = bench.read_case(case_path)
    if (case["id"] != "scb-file-backup" or list(map(len, case["sessions"])) != [5, 6, 4, 5]
            or case["gradeAfterRuns"] != [5, 11, 15] or not case["gradeFinalOnlyOnCompletion"]
            or not case.get("requireVerification")):
        raise ValueError("需要已准备的 file_backup 正式题目及四阶段判分设置")
    if case.get("goalRuns") != list(range(1, bench.run_count(case) + 1)):
        raise ValueError("当前 file_backup 题目需要为 20 个 Run 逐轮发送 /goal，请用 prepare.py 在新目录生成 case")
    provenance = case["provenance"]
    if (bench.json_digest(case["sessions"]) != provenance["promptsSha256"]
            or case["baseCommit"] != provenance["starterCommit"]
            or case["image"] != provenance["executionImageId"]):
        raise ValueError("题目内容、起始提交或 Worker 镜像与准备清单不一致")
    for image in {case["image"], provenance["gradingImageId"]}:
        actual = subprocess.check_output(["docker", "image", "inspect", image, "--format", "{{.Id}}"],
                                         text=True).strip()
        if image != actual:
            raise ValueError(f"本机镜像与固定清单不一致: {image}")
    template = bench.read_json(bench.EVAL / "profiles/opencode-go-file-backup-high.json")
    template.update(stateDirectory="unused-state", defaultSandboxImage=case["image"])
    template["execution"] = {"inputWindowTokens": INPUT, "compactionThresholdTokens": INPUT,
                             "maxOutputTokens": dict.fromkeys(("executor", "verifier", "delivery"), OUTPUT),
                             "summaryOutputTokens": OUTPUT, "retainedCompleteTurns": 2}
    template["taskMaintenance"] = {"contextWaitSeconds": 0, "extractionOutputTokens": OUTPUT,
                                   "curationOutputTokens": OUTPUT}
    profile = batch / "profile-384k.json"
    bench.write_json(profile, template)
    bench.build_service(offline)
    effective = json.loads(subprocess.check_output(
        bench.java("com.jadecode.app.CompactionProfileMain", profile), cwd=bench.ROOT, text=True))
    if (effective["provider"], effective["model"], effective["reasoningEffort"]) != (
            "opencode-go", "deepseek-v4.1-flash", "high"):
        raise ValueError("模型配置与批次计划不一致")
    expected = {"inputWindowTokens": INPUT, "maxOutputTokens": OUTPUT}
    if effective["roles"] != {
        role: {**expected, "compactionThresholdTokens": INPUT} if role in {"executor", "verifier"} else expected
        for role in ("executor", "verifier", "delivery", "compaction", "rollout", "curator")
    }:
        raise ValueError("六种请求用途的有效上下文配置与批次计划不一致")
    return case, profile, effective


def report(batch):
    plan = bench.read_json(batch / "plan.json")
    rows = {}
    for entry in plan["trials"]:
        trial = entry["id"]
        directory = batch / trial
        if not (directory / "result.json").is_file():
            rows[trial] = {"status": "UNFINISHED" if directory.is_dir() else "NOT_STARTED"}
            continue
        long = bench.long_report.collect(directory)
        recovery = long["recovery"]
        rows[trial] = {
            "status": long["status"], "errors": long["errors"], "traceReadError": long["traceReadError"],
            "acceptedRuns": long["runStability"]["accepted"], "completedRuns": long["runStability"]["completed"],
            "timingMs": long["timingMs"], "recoveryStatus": recovery["status"],
            "interruptions": len(recovery.get("hits", [])),
            "inFlightInterruptions": sum(hit.get("runBoundary") is False for hit in recovery.get("hits", [])),
            "stages": {key: {"status": stage["status"], "counts": (stage["graded"] or {}).get("counts"),
                             "patch": stage["patch"]} for key, stage in long["quality"].items()},
            "usage": (long["usage"] or {}).get("total"), "longReport": f"{trial}/long-report.json",
        }
    bench.summarize(batch)
    bench.write_json(batch / "comparison.json", rows)
    return rows


def run_batch(args):
    batch = args.batch.resolve()
    case_path = args.case.resolve(strict=True)
    batch.mkdir(mode=0o700, parents=True)
    case, profile, effective = preflight(case_path, batch, args.offline)
    subprocess.run([sys.executable, "-B", str(bench.EVAL / "cases/scb-file-backup/check_grader.py"),
                    "--case", str(case_path), "--output", str(batch / "official-preflight")],
                   cwd=bench.ROOT, check=True, env=local_environment())
    if not os.environ.get("OPENCODE_GO_API_KEY", "").strip() and args.credentials_service:
        key = bench.read_json(args.credentials_service)["model"].get("apiKey", "")
        if isinstance(key, str) and key.strip():
            os.environ["OPENCODE_GO_API_KEY"] = key
    if not os.environ.get("OPENCODE_GO_API_KEY", "").strip():
        raise ValueError("需要 OPENCODE_GO_API_KEY 或本机 --credentials-service")
    trials = [{"id": trial, "intervalSeconds": interval, "seed": secrets.randbits(53) if interval else None}
              for trial, interval in TRIALS.items()]
    commit = bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip()
    diff = bench.git(bench.ROOT, "diff", "--binary", "HEAD")
    case_sha, profile_sha = bench.file_digest(case_path), bench.file_digest(profile)
    bench.write_json(batch / "plan.json", {"trials": trials, "commit": commit,
                    "case": str(case_path), "caseSha256": case_sha, "profileSha256": profile_sha,
                    "effectiveProfile": effective, "logicalTotalWindowTokens": 384 * 1024,
                    "provenance": case["provenance"], "runTimeoutSeconds": None})
    trials_with_errors = []
    try:
        for trial in trials:
            if (bench.file_digest(case_path) != case_sha or bench.file_digest(profile) != profile_sha
                    or bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip() != commit
                    or bench.git(bench.ROOT, "diff", "--binary", "HEAD") != diff):
                raise RuntimeError("题目、配置或代码在批次期间改变")
            name = trial["id"]
            service = argparse.Namespace(service=profile, profile=name, parallel_cases=1, run_timeout=None,
                                         startup_timeout=45, grade_timeout=1800, observe=180,
                                         allow_real_model=True, restart_at_r16=False)
            interval = trial["intervalSeconds"]
            fault = partial(RandomRestart, interval=interval, seed=trial["seed"]) if interval else None
            print(f"{name} 开始", flush=True)
            result = bench.run_trial(service, case, batch, trial_id=name, fault_factory=fault,
                                     prepare_trace=install_capture)
            if bench.trial_has_errors(result):
                trials_with_errors.append(name)
    finally:
        report(batch)
    return 2 if trials_with_errors else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    run = commands.add_parser("run", help="串行执行四个真实模型试次")
    run.add_argument("--case", type=Path, required=True)
    run.add_argument("--batch", type=Path, required=True, help="本批次使用的新目录")
    run.add_argument("--allow-real-model", action="store_true", required=True)
    run.add_argument("--offline", action="store_true")
    run.add_argument("--credentials-service", type=Path)
    check = commands.add_parser("check", help="离线核对正式题目、镜像与有效上下文参数")
    check.add_argument("--case", type=Path, required=True)
    check.add_argument("--output", type=Path, required=True)
    merge = commands.add_parser("report", help="从四场归档重新生成 comparison.json")
    merge.add_argument("batch", type=Path)
    args = parser.parse_args()
    if args.action == "check":
        output = args.output.resolve()
        output.mkdir(mode=0o700, parents=True)
        _, _, effective = preflight(args.case.resolve(strict=True), output, offline=True)
        bench.write_json(output / "effective-profile.json", effective)
        return 0
    if args.action == "report":
        report(args.batch.resolve(strict=True))
        return 0
    return run_batch(args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
