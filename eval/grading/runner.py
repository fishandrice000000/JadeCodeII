"""Execute a command or SWE-bench judge against a sealed patch."""
import hashlib
import json
import os
import signal
import subprocess
import sys
from pathlib import Path

from eval.engine.case import swebench_instance
from eval.engine.files import file_digest, local_environment, read_json, write_json
from eval.engine.workspace import git, prepare_checkout


def run_grade(case, archive, scratch, seconds, stage, patch):
    grader = case["grader"]
    log = archive / "grader.log"
    log.parent.mkdir(parents=True, exist_ok=True)
    env = local_environment()
    if grader["kind"] == "swebench":
        if patch.stat().st_size == 0:
            log.write_text("SWE-bench 收到空补丁。\n", encoding="utf-8")
            return "FAILED"
        dataset = Path(grader["datasetFile"]).read_bytes()
        if hashlib.sha256(dataset).hexdigest() != grader["datasetSha256"]:
            raise ValueError("SWE-bench 数据在试次开始后发生变化")
        instance = swebench_instance(dataset, grader["instanceId"])
        pinned_dataset = archive / "swebench-instance.json"
        write_json(pinned_dataset, [instance])
        predictions = archive / "predictions.jsonl"
        prediction = {"instance_id": grader["instanceId"], "model_name_or_path": "jadecodeii",
                      "model_patch": patch.read_text(encoding="utf-8")}
        predictions.write_text(json.dumps(prediction) + "\n", encoding="utf-8")
        command = [
            grader.get("python", sys.executable), "-m", "swebench.harness.run_evaluation",
            "--dataset_name", str(pinned_dataset), "--instance_ids", grader["instanceId"],
            "--predictions_path", str(predictions), "--max_workers", "1", "--run_id", archive.name,
            "--timeout", str(max(1, int(seconds))),
        ]
        completed = run_grader(command, archive, log, env, seconds + 120)
        report = archive / "logs/run_evaluation" / archive.name / "jadecodeii" / grader["instanceId"] / "report.json"
        if completed != 0 or not report.is_file():
            return "ERROR"
        detail = read_json(report)[grader["instanceId"]]
        if detail.get("infra_failure"):
            return "ERROR"
        return "PASSED" if detail["resolved"] else "FAILED"
    clean_tree = scratch / "grader-workspace"
    prepare_checkout(case["repository"], case["baseCommit"], clean_tree)
    if patch.stat().st_size:
        try:
            git(clean_tree, "apply", "--binary", str(patch), env=env)
        except subprocess.CalledProcessError:
            log.write_text("最终补丁无法应用到干净的起始代码。\n", encoding="utf-8")
            return "FAILED"
    env["JADECODEII_BENCHMARK_CASE"] = case["id"]
    env["JADECODEII_BENCHMARK_CHECKPOINT"] = stage
    env["JADECODEII_BENCHMARK_GRADE_ARTIFACTS"] = str(archive / "details")
    env["JADECODEII_BENCHMARK_PATCH_SHA256"] = file_digest(patch)
    completed = run_grader(grader["command"], clean_tree, log, env, seconds)
    return {0: "PASSED", 1: "FAILED"}.get(completed, "ERROR")


def run_grader(command, directory, log, env, seconds):
    with log.open("wb") as output:
        with subprocess.Popen(command, cwd=directory, env=env, stdout=output, stderr=subprocess.STDOUT,
                              start_new_session=True) as process:
            try:
                return process.wait(timeout=seconds)
            except (subprocess.TimeoutExpired, KeyboardInterrupt):
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                raise
