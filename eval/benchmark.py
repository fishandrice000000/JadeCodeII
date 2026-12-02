#!/usr/bin/env python3
"""通过正式 JadeCode II 服务运行并归档独立的 Benchmark 试次。"""

import argparse
import csv
import fcntl
import hashlib
import http.client
import json
import math
import os
import re
import shutil
import signal
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from collections import deque
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from contextlib import closing, nullcontext
from datetime import datetime, timezone
from pathlib import Path

import benchmark_long_report as long_report
import benchmark_metrics as metrics
import benchmark_observation as observation
import benchmark_recovery as recovery


EVAL = Path(__file__).resolve().parent
ROOT = EVAL.parent
CLASSPATH_FILE = ROOT / "target/benchmark-classpath.txt"
DEFAULT_RESULTS = EVAL / "results"
TERMINAL = {"COMPLETED", "ABORTED"}
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class RunObservationTimeout(TimeoutError):
    """Run 尚未结束，且已达到本次试验的观察上限。"""


class ServiceExited(RuntimeError):
    """服务进程在当前操作结束前退出。"""


class ReceiptUnconfirmed(RuntimeError):
    """请求结果无法确认，继续发送可能改变本试次的 Session 或 Run 数。"""


class TrialCheckFailed(RuntimeError):
    """试次专用的断言失败，停止观察并请求结束当前 Run。"""


def write_json(path, data):
    # 同一路径可被汇总器读取，替换完成时始终是一份完整的 JSON。
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as temp:
        temporary = Path(temp.name)
        try:
            json.dump(data, temp, ensure_ascii=False, indent=2)
            temp.write("\n")
            temp.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def json_digest(data):
    payload = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(payload).hexdigest()


def file_digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def git(repo, *args, stdout=subprocess.PIPE, env=None):
    return subprocess.run(["git", "-C", str(repo), *args], env=observation.local_environment() if env is None else env,
                          stdout=stdout, check=True,
                          timeout=90).stdout


def prepare_checkout(repository, base, destination, *paths):
    destination.mkdir()
    with tempfile.TemporaryFile() as archive:
        git(repository, "archive", "--format=tar", base, *paths, stdout=archive)
        archive.seek(0)
        with tarfile.open(fileobj=archive) as contents:
            contents.extractall(destination, filter="data")


def start_workspace(repository, base, destination):
    prepare_checkout(repository, base, destination)
    git(destination, "init", "-q")
    git(destination, "add", "--force", "-A")
    git(destination, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
        "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false",
        "commit", "-q", "--allow-empty", "-m", "Benchmark base")
    return git(destination, "rev-parse", "HEAD").decode().strip()


def save_patch(workspace, baseline, index, path):
    env = {**observation.local_environment(), "GIT_INDEX_FILE": str(index)}
    git(workspace, "read-tree", baseline, env=env)
    git(workspace, "add", "-A", env=env)
    with path.open("wb") as output:
        git(workspace, "diff", "--cached", "--binary", "--no-ext-diff", "--no-textconv",
            "--src-prefix=a/", "--dst-prefix=b/", baseline, env=env, stdout=output)


def request(address, method, path, payload=None):
    body = json.dumps(payload, ensure_ascii=False).encode() if payload is not None else None
    headers = {"Content-Type": "application/json"} if body is not None else {}
    with HTTP.open(urllib.request.Request(address + path, body, headers, method=method), timeout=5) as response:
        return json.load(response)


def service_address(process, log, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
            if match := re.fullmatch(r"JADECODEII_SERVICE_URL=(http://127\.0\.0\.1:[0-9]+)", line):
                return match[1]
        if process.poll() is not None:
            raise ServiceExited(f"JadeCode II 启动退出 {process.returncode}，详见 {log.name}")
        time.sleep(0.1)
    raise TimeoutError("等待 JadeCode II 启动超时")


def transient_http(failure):
    if isinstance(failure, urllib.error.HTTPError):
        return failure.code in {500, 502, 503, 504}
    if isinstance(failure, urllib.error.URLError):
        failure = failure.reason
    return isinstance(failure, (ConnectionError, TimeoutError, http.client.IncompleteRead, json.JSONDecodeError))


def await_run(process, address, run_id, seconds, *, on_poll=None):
    deadline = None if seconds is None else time.monotonic() + seconds
    while deadline is None or time.monotonic() < deadline:
        if process.poll() is not None:
            raise ServiceExited(f"服务 PID {process.pid} 在 Run {run_id} 终态前退出，退出码 {process.returncode}")
        result = None
        try:
            result = request(address, "GET", f"/runs/{run_id}")
        except (OSError, http.client.HTTPException, ValueError) as failure:
            if not transient_http(failure):
                raise
        if on_poll is not None:
            on_poll(process, result)
        if result and result["status"] in TERMINAL:
            return result
        time.sleep(0.25)
    raise RunObservationTimeout(f"等待 {run_id} 终态超时")


def abort_run(process, address, run_id):
    try:
        request(address, "POST", f"/runs/{run_id}/abort", {"reason": "Benchmark 停止等待"})
    except urllib.error.HTTPError as error:
        if error.code == 409:
            return
        raise
    await_run(process, address, run_id, 15)


def workspace_sessions(database, workspace):
    with closing(metrics.open_trace(database)) as db:
        return metrics.rows(db, "SELECT id AS sessionId, task_id AS taskId FROM sessions WHERE workspace_path = ?",
                            str(workspace))


def create_session(address, workspace, task, database, stored, persist):
    before = {row["sessionId"] for row in workspace_sessions(database, workspace)}
    stored["existingSessionIds"] = sorted(before)
    persist()
    try:
        return request(address, "POST", "/sessions", {"workspace": str(workspace), **task})
    except (OSError, http.client.HTTPException, ValueError) as failure:
        if not transient_http(failure):
            raise
        stored["responseError"] = str(failure)
        persist()
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            new = [row for row in workspace_sessions(database, workspace) if row["sessionId"] not in before]
            if len(new) == 1 and ("existingTaskId" not in task or task["existingTaskId"] == new[0]["taskId"]):
                stored["receiptSource"] = "database"
                return new[0]
            if new:
                break
            time.sleep(0.25)
        raise ReceiptUnconfirmed("Session 创建回执丢失，数据库未能唯一确认归属") from failure


def stored_message(database, receipt):
    with closing(metrics.open_trace(database)) as db:
        rows = metrics.rows(db, """
            SELECT m.id AS messageId, m.original_executor_run_id AS runId, m.body, r.accepted_at AS acceptedAtMs
            FROM session_input_messages m JOIN executor_runs r ON r.id = m.original_executor_run_id
            WHERE m.session_id = ? AND m.client_request_id = ?
        """, receipt["sessionId"], receipt["requestId"])
    if rows and hashlib.sha256(rows[0].pop("body").encode()).hexdigest() != receipt["bodySha256"]:
        raise ReceiptUnconfirmed("已登记的消息正文与发送前保存的摘要不一致")
    return rows[0] if rows else None


def send_message(process, address, database, receipt, body, persist):
    payload = {"requestId": receipt["requestId"], "body": body}
    failure = None
    for attempt in range(1, 4):
        if process.poll() is not None:
            break
        receipt["attempts"] = attempt
        persist()
        try:
            accepted = request(address, "POST", f"/sessions/{receipt['sessionId']}/messages", payload)
        except (OSError, http.client.HTTPException, ValueError) as error:
            if not transient_http(error):
                raise
            receipt["responseError"] = str(error)
            failure = error
            time.sleep(0.25)
        else:
            stored = stored_message(database, receipt)
            if not stored or any(accepted[key] != stored[key] for key in ("messageId", "runId")):
                raise ReceiptUnconfirmed("HTTP 消息回执与数据库记录不一致")
            return {**stored, "receiptSource": "http"}
    if stored := stored_message(database, receipt):
        return {**stored, "receiptSource": "database"}
    if process.poll() is not None:
        raise ServiceExited(f"服务 PID {process.pid} 在消息受理前退出，退出码 {process.returncode}")
    raise ReceiptUnconfirmed("重复原受理请求后仍无法从回执或数据库确认消息") from failure


def run_sessions(case, workspace, database, process, address, progress, seconds, observation_seconds,
                 *, persist, on_run, observer=None, fault=None, restart=None, check_run=None, on_terminal=None):
    watch_run = getattr(fault, "watch", None)
    progress.update(sessionReceipts=[], messageReceipts=[])
    for index, prompts in enumerate(case["sessions"], start=1):
        task = {"existingTaskId": progress["taskId"]} if progress["taskId"] else {
            "newTask": {"goal": case["goal"], "constraints": case.get("constraints", [])}
        }
        session_entry = {"sessionNumber": index, "atMs": observation.now_ms(), "receiptSource": "http",
                         "workspace": str(workspace), "expectedTaskId": progress["taskId"]}
        progress["sessionReceipts"].append(session_entry)
        session = create_session(address, workspace, task, database, session_entry, persist)
        session_id = session["sessionId"]
        progress["taskId"] = session["taskId"]
        session_entry.update(sessionId=session_id, taskId=progress["taskId"])
        persist()
        request(address, "PUT", f"/sessions/{session_id}/mode", {"mode": "YOLO"})
        if observer is not None:
            observer.sample("SESSION_START", process, True)
        for prompt_number, prompt in enumerate(prompts, start=1):
            run_number = len(progress["runs"]) + 1
            if run_number in case.get("goalRuns", []):
                prompt = "/goal " + prompt
            receipt = {"trialId": progress["trialId"], "sessionId": session_id, "sessionNumber": index,
                       "promptNumber": prompt_number, "runNumber": run_number,
                       "requestId": str(uuid.uuid4()), "bodySha256": hashlib.sha256(prompt.encode()).hexdigest(),
                       "sentAtMs": observation.now_ms(), "attempts": 0}
            progress["messageReceipts"].append(receipt)
            persist()
            if fault is not None:
                fault.arm(receipt["runNumber"])
                persist()
            accepted = send_message(process, address, database, receipt, prompt, persist)
            receipt.update(accepted)
            run_id = accepted["runId"]
            run = {"sessionId": session_id, "runId": run_id, "sessionNumber": index, "promptNumber": prompt_number,
                   "acceptedAtMs": accepted["acceptedAtMs"], "messageId": accepted["messageId"]}
            if any(previous["runId"] == run_id for previous in progress["runs"]):
                raise RuntimeError("新提示词被合并到了先前的 Run")
            progress["runs"].append(run)
            if fault is not None:
                fault.accepted(run, receipt["runNumber"])
            if observer is not None:
                observer.accepted(run)
            on_run()

            def on_poll(process, status):
                if timer:
                    timer.check()
                    if status and status["status"] in TERMINAL:
                        timer.terminal_observed()
                if check_run is not None:
                    check_run(run_id)
                if observer is not None:
                    observer.poll(process, status)

            while True:
                try:
                    with (watch_run(process, receipt) if watch_run else nullcontext()) as timer:
                        terminal = await_run(process, address, run_id, seconds, on_poll=on_poll)
                    if timer and timer.signalled:
                        raise ServiceExited(f"已向服务 PID {process.pid} 发送中断信号")
                    break
                except ServiceExited:
                    if restart is None:
                        raise
                    process, address = restart(receipt)
            run.update(terminal)
            run["observedTerminalAtMs"] = observation.now_ms()
            if on_terminal is not None:
                on_terminal(database, progress)
            on_run()
            if fault is not None:
                fault.finished(receipt["runNumber"])
                if observer is not None:
                    observer.sample("RUN_TERMINAL", process, True, run_id=run_id)
                persist()
            if run["status"] == "ABORTED":
                if observer is not None:
                    observer.sample("SESSION_ABORTED", process, True)
                return
        if observer is not None:
            observer.sample("SESSION_END", process, True)
        if index == case.get("publishAfterSession"):
            publication = observe_publication(database, [run], observation_seconds)
            progress["publicationGate"] = {"afterSession": index, **publication}
            if publication["status"] != "COVERED":
                raise RuntimeError("未观察到续接前必须发布的 Task 证据")


def observe_task(database, progress, seconds):
    """在最后一个 Run 后检查每个 Session 中前序 Run 的证据是否已发布。"""
    if len(progress["runs"]) < 2:
        return None
    latest = {run["sessionId"]: run for run in progress["runs"][:-1]}
    return observe_publication(database, latest.values(), seconds)


def observe_publication(database, runs, seconds):
    """在独立时限内等待已完成 Session 的证据被发布版本覆盖。"""
    started = time.monotonic()
    with closing(metrics.open_trace(database)) as db:
        targets = [(run["sessionId"], metrics.evidence_end(db, run["runId"])) for run in runs]
        while True:
            coverage = [{"sessionId": session, "targetEvidence": cutoff,
                         **metrics.task_coverage(db, session, cutoff)}
                        for session, cutoff in targets if cutoff is not None]
            elapsed = time.monotonic() - started
            covered = all(item["coveredTarget"] for item in coverage)
            if covered or elapsed >= seconds:
                status = "NO_EVIDENCE"
                if coverage:
                    status = "COVERED" if covered else "UNOBSERVED"
                return {"observedMs": round(elapsed * 1000), "coverage": coverage,
                        "status": status}
            time.sleep(min(0.2, seconds - elapsed))


def stop_service(process):
    if process is None:
        return
    if process.poll() is not None:
        if process.returncode != 0:
            raise RuntimeError(f"服务退出码 {process.returncode}")
        return
    process.terminate()
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=10)
        raise RuntimeError("服务关闭超时并已终止")
    if process.returncode not in (0, -15, 143):
        raise RuntimeError(f"服务关闭退出码 {process.returncode}")


def java(*args):
    classpath = os.pathsep.join([str(ROOT / "target/classes"), str(ROOT / "target/test-classes"),
                                 CLASSPATH_FILE.read_text(encoding="utf-8").strip()])
    return ["java", "-cp", classpath, *map(str, args)]


def remove_sandbox_registrations(database, log):
    with closing(metrics.open_trace(database)) as db:
        if not db.execute("SELECT 1 FROM sandbox_registrations LIMIT 1").fetchone():
            return
    with log.open("ab") as output:
        subprocess.run(java("com.jadecode.acceptance.RegisteredResourceCleanup", database),
                       stdout=output, stderr=subprocess.STDOUT, timeout=90, check=True,
                       env=observation.local_environment())


def grade(case, archive, scratch, seconds, checkpoint=None, *, patch=None):
    original = archive / "patch.diff" if checkpoint is None else archive / "checkpoints" / f"{checkpoint}.diff"
    patch = original if patch is None else patch
    grader = case["grader"]
    log = archive / "grader.log" if checkpoint is None else original.with_suffix(".log")
    log.parent.mkdir(parents=True, exist_ok=True)
    env = observation.local_environment()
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
    suffix = "" if checkpoint is None else f"-{checkpoint}"
    clean_tree = scratch / f"grader-workspace{suffix}"
    prepare_checkout(case["repository"], case["baseCommit"], clean_tree)
    if patch.stat().st_size:
        try:
            git(clean_tree, "apply", "--binary", str(patch), env=env)
        except subprocess.CalledProcessError:
            log.write_text("最终补丁无法应用到干净的起始代码。\n", encoding="utf-8")
            return "FAILED"
    env["JADECODEII_BENCHMARK_CASE"] = case["id"]
    env["JADECODEII_BENCHMARK_CHECKPOINT"] = "final" if checkpoint is None else str(checkpoint)
    env["JADECODEII_BENCHMARK_GRADE_ARTIFACTS"] = str(log.with_suffix(""))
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


def result_status(result, case):
    if result.get("runTimeout"):
        return "RUN_TIMEOUT"
    if result["trace"] is None or any(error["stage"] in {"prepare", "run", "recovery-evidence"}
                                      for error in result["errors"]):
        return "INCOMPLETE"
    if len(result["runs"]) != run_count(case) or any(
            run.get("status") != "COMPLETED" for run in result["runs"]):
        return "RUN_ABORTED"
    if case.get("requireVerification", False):
        last_id = result["runs"][-1]["runId"]
        run = next(run for task in result["trace"]["tasks"] for run in task["runs"] if run["id"] == last_id)
        rounds = run["verifications"]
        if not rounds or rounds[-1]["passed"] != 1:
            return "VERIFICATION_MISSING"
    if result["graderStatus"] == "FAILED":
        return "TEST_FAILED"
    return "PASSED" if result["graderStatus"] == "PASSED" else "GRADER_ERROR"


def record_error(result, stage, error):
    result["errors"].append({"stage": stage, "type": type(error).__name__, "message": str(error)})


def save_progress(archive, result):
    keys = ("trialId", "taskId", "runs", "sessionReceipts", "messageReceipts", "runNotices", "activity",
            "checkpointPatches", "finalPatch", "recovery")
    write_json(archive / "progress.json", {key: result[key] for key in keys if key in result})


def record_run_progress(archive, result, case, workspace, baseline, index):
    """在下次提示词到来前保存指定交付点的补丁和当前进度。"""
    runs = result["runs"]
    latest = runs[-1]
    number = len(runs)
    final = case.get("gradeFinalOnlyOnCompletion") and number == run_count(case)
    checkpoint = number in case.get("gradeAfterRuns", ())
    if latest.get("status") == "COMPLETED" and (checkpoint or final):
        patch = archive / "patch.diff" if final else archive / "checkpoints" / f"{number}.diff"
        patch.parent.mkdir(exist_ok=True)
        started = time.monotonic()
        try:
            save_patch(workspace, baseline, index, patch)
            artifact = {"runNumber": number, "runId": latest["runId"], "complete": True,
                        "path": str(patch.relative_to(archive)), "sha256": file_digest(patch)}
            if final:
                result["finalPatch"] = artifact
            else:
                result.setdefault("checkpointPatches", {})[str(number)] = artifact
        except (OSError, subprocess.SubprocessError) as failure:
            patch.unlink(missing_ok=True)
            record_error(result, f"checkpoint-{number}", failure)
        finally:
            latest["checkpointCaptureMs"] = round((time.monotonic() - started) * 1000)
    save_progress(archive, result)


def reconcile_run_progress(archive, result, case, workspace, baseline, index):
    if result["trace"] is None or not result["runs"]:
        return
    last = result["runs"][-1]
    receipt_lost = "status" not in last
    by_run = {run["id"]: run for task in result["trace"]["tasks"] for run in task["runs"]}
    for run in result["runs"]:
        if stored := by_run.get(run["runId"]):
            run.update(status=stored["status"], reason=stored["status_reason"])
    if baseline and receipt_lost and last.get("status") == "COMPLETED":
        # 没有后续消息，当前 Workspace 仍属于 SQLite 已终结的最后一轮交付。
        record_run_progress(archive, result, case, workspace, baseline, index)


def run_trial(args, case, batch, *, trial_id=None, prepare_trace=None, fault_factory=None, check_run=None,
              prepare_workspace=None, finish_runs=None, on_terminal=None, service_main=None,
              create_workspace=start_workspace, service_args=(), dispose_scratch=shutil.rmtree):
    archive = batch / (trial_id or uuid.uuid4().hex)
    archive.mkdir(mode=0o700)
    scratch = Path(tempfile.mkdtemp(prefix="jadecodeii-benchmark-"))
    workspace = scratch / "workspace"
    database = scratch / "state/jadecodeii.db"
    service_config = scratch / "service.json"
    log = archive / "service.log"
    log.touch()
    result = {"trialId": archive.name, "caseId": case["id"], "profile": args.profile,
              "taskId": None, "runs": [], "taskObservation": None,
              "graderStatus": "NOT_REACHED" if case.get("gradeFinalOnlyOnCompletion") else "NOT_RUN",
              "trace": None, "errors": [], "checkpointGrades": {}}
    if args.restart_at_r16:
        fault_factory = recovery.VerifierRestart
    fault = fault_factory(scratch / "fault", archive, database) if fault_factory else None
    expected_exit_pid = None
    manifest = {"trialId": archive.name, "startedAt": datetime.now(timezone.utc).isoformat(),
                "case": case, "profile": args.profile, "serviceTemplate": str(args.service),
                "parallelCases": args.parallel_cases,
                "runTimeoutSeconds": args.run_timeout, "observationSeconds": args.observe,
                "gradeTimeoutSeconds": args.grade_timeout, "restartAtR16": args.restart_at_r16,
                "serviceGenerations": []}
    persist = lambda: save_progress(archive, result)
    observer = observation.TrialObservation(archive, database, result, persist) if args.run_timeout is None else None
    if observer is not None:
        result["recovery"] = fault.data if fault else {"status": "NOT_INJECTED", "restarts": 0}
    timing = result["timingMs"] = {"prepare": None, "grade": None, "cleanup": None}
    prepare_started = time.monotonic()
    write_json(archive / "manifest.json", manifest)
    process = None
    address = None
    baseline = None
    stage = "prepare"
    interrupted = False
    cleanup_failed = False
    retain_evidence = False

    def sample(event, reachable=None, *, snapshot=None):
        if observer is not None:
            try:
                observer.sample(event, process, reachable, snapshot=snapshot)
            except OSError as failure:
                record_error(result, "observation", failure)

    def start_generation(resume=False):
        nonlocal process, address
        number = len(manifest["serviceGenerations"]) + 1
        generation_log = {
            1: log, 2: archive / "service-restart.log",
        }.get(number, archive / f"service-restart-{number - 1}.log")
        fault_dir = fault.generation_directory(resume) if fault is not None else ""
        address = None
        with generation_log.open("ab") as output:
            process = subprocess.Popen(
                java(service_main or EVAL / "java/BenchmarkServiceMain.java", args.service, service_config,
                     case["repository"], workspace, case.get("image", ""), str(args.allow_real_model).lower(),
                     fault_dir, str(resume).lower(), *service_args),
                cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        generation = {"pid": process.pid, "startedAtMs": observation.now_ms(), "log": generation_log.name}
        manifest["serviceGenerations"].append(generation)
        write_json(archive / "manifest.json", manifest)
        address = service_address(process, generation_log, args.startup_timeout)
        generation.update(address=address, readyAtMs=observation.now_ms())
        write_json(archive / "manifest.json", manifest)

    def restart(receipt):
        nonlocal expected_exit_pid, retain_evidence
        while True:
            snapshot, evidence_errors = fault.capture_exit(
                process, receipt, lambda path: save_patch(workspace, baseline, scratch / "patch.index", path))
            for error in evidence_errors:
                record_error(result, "recovery-evidence", error)
                retain_evidence = True
            expected_exit_pid = process.pid
            manifest["serviceGenerations"][-1].update(exitCode=process.returncode,
                                                     exitedAtMs=fault.data["exitObservedAtMs"])
            sample("BEFORE_RESTART", False, snapshot=snapshot if snapshot.is_file() else None)
            persist()
            try:
                start_generation(resume=True)
                break
            except ServiceExited:
                if fault.accepts_startup_exit():
                    continue
                fault.data.update(status="UNEXPECTED_EXIT", error="服务在预期恢复就绪前退出")
                raise
            except (OSError, RuntimeError, subprocess.SubprocessError) as failure:
                fault.data.update(status="ERROR", error=str(failure))
                raise
        fault.restarted(process, address)
        sample("AFTER_RESTART", True)
        persist()
        return process, address

    try:
        manifest["jadecodeCommit"] = git(ROOT, "rev-parse", "HEAD").decode().strip()
        manifest["jadecodeWorktreeDirty"] = bool(git(ROOT, "status", "--porcelain"))
        baseline = create_workspace(case["repository"], case["baseCommit"], workspace)
        manifest["workspaceBaseCommit"] = baseline
        if prepare_workspace is not None:
            result["taskId"] = prepare_workspace(workspace, database)
        start_generation()
        manifest["effectiveServiceConfig"] = read_json(service_config)
        write_json(archive / "manifest.json", manifest)
        if prepare_trace is not None:
            prepare_trace(database)
        timing["prepare"] = round((time.monotonic() - prepare_started) * 1000)
        sample("SERVICE_READY", True)
        stage = "run"
        run_sessions(
            case, workspace, database, process, address, result, args.run_timeout, args.observe,
            persist=persist, observer=observer,
            on_run=lambda: record_run_progress(archive, result, case, workspace, baseline, scratch / "patch.index"),
            fault=fault, restart=restart if fault else None, on_terminal=on_terminal,
            check_run=(lambda run_id: check_run(database, archive, run_id)) if check_run else None)
        stage = "observe"
        if finish_runs is None:
            result["taskObservation"] = observe_task(database, result, args.observe)
        else:
            result["taskObservation"] = finish_runs(database, result, process)
    except (Exception, KeyboardInterrupt) as error:
        interrupted = isinstance(error, KeyboardInterrupt)
        record_error(result, stage, error)
        retain_evidence |= observer is not None and isinstance(error, (ReceiptUnconfirmed, ServiceExited))
        if fault and fault.data["status"] in {"ARMED", "HIT", "RESTARTED"}:
            state = "UNEXPECTED_EXIT" if isinstance(error, ServiceExited) else "ERROR"
            fault.data.update(status=state, error=str(error))
        retain_evidence |= bool(fault and fault.data["status"] in {"UNEXPECTED_EXIT", "ERROR"})
        result["runTimeout"] = isinstance(error, RunObservationTimeout)
        if stage == "run" and result["runs"]:
            last = result["runs"][-1]
            if ("status" not in last and process.poll() is None
                    and (observer is None or interrupted or isinstance(error, TrialCheckFailed))):
                try:
                    abort_run(process, address, last["runId"])
                except (OSError, RuntimeError) as failure:
                    record_error(result, "abort", failure)
    finally:
        if timing["prepare"] is None:
            timing["prepare"] = round((time.monotonic() - prepare_started) * 1000)
        sample("BEFORE_SHUTDOWN", None)
        cleanup_started = time.monotonic()
        try:
            if process is not None and process.pid != expected_exit_pid:
                stop_service(process)
        except (OSError, RuntimeError, subprocess.SubprocessError) as failure:
            record_error(result, "shutdown", failure)
            cleanup_failed = True
        if process is not None:
            manifest["serviceGenerations"][-1].update(exitCode=process.returncode, exitedAtMs=observation.now_ms())
        try:
            if service_config.is_file():
                manifest["effectiveServiceConfig"] = read_json(service_config)
                script_file = manifest["effectiveServiceConfig"]["model"].get("scriptFile")
                if script_file and Path(script_file).is_file():
                    with open(script_file, "rb") as script:
                        manifest["scriptSha256"] = hashlib.file_digest(script, "sha256").hexdigest()
        except (OSError, ValueError, KeyError) as failure:
            record_error(result, "config_archive", failure)
        if database.is_file():
            trace = archive / "trace.sqlite"
            try:
                if process is not None and process.poll() is None:
                    metrics.snapshot(database, trace)
                else:
                    metrics.snapshot_after_exit(database, trace, preserve_raw=False)
                result["trace"] = metrics.collect(trace)
                reconcile_run_progress(archive, result, case, workspace, baseline, scratch / "patch.index")
            except (OSError, ValueError, sqlite3.Error) as failure:
                record_error(result, "trace", failure)
                cleanup_failed = True
            try:
                remove_sandbox_registrations(trace if result["trace"] is not None else database, log)
            except (OSError, sqlite3.Error, subprocess.SubprocessError) as failure:
                record_error(result, "cleanup", failure)
                cleanup_failed = True
        sample("RESOURCES_CLEANED", False)
        timing["cleanup"] = round((time.monotonic() - cleanup_started) * 1000)
        if baseline and result["runs"]:
            grade_started = time.monotonic()
            try:
                patch = archive / "patch.diff"
                final_only = case.get("gradeFinalOnlyOnCompletion", False)
                if "finalPatch" not in result:
                    save_patch(workspace, baseline, scratch / "patch.index", patch)
                    last = result["runs"][-1]
                    complete = (not final_only and len(result["runs"]) == run_count(case)
                                and last.get("status") == "COMPLETED")
                    result["finalPatch"] = {"runNumber": len(result["runs"]), "runId": last["runId"],
                                            "complete": complete, "path": patch.name, "sha256": file_digest(patch)}
                if final_only and not result["finalPatch"]["complete"]:
                    result["graderStatus"] = "NOT_REACHED"
                elif not interrupted:
                    result["graderStatus"] = grade(case, archive, scratch, args.grade_timeout)
                else:
                    result["graderStatus"] = "NOT_RUN"
            except (OSError, ValueError, KeyError, subprocess.SubprocessError, KeyboardInterrupt) as failure:
                interrupted = interrupted or isinstance(failure, KeyboardInterrupt)
                record_error(result, "grader", failure)
                result["graderStatus"] = "ERROR"
            if not interrupted:
                for checkpoint in case.get("gradeAfterRuns", ()):
                    if not (archive / "checkpoints" / f"{checkpoint}.diff").is_file():
                        continue
                    try:
                        result["checkpointGrades"][str(checkpoint)] = grade(
                            case, archive, scratch, args.grade_timeout, checkpoint)
                    except (OSError, ValueError, subprocess.SubprocessError) as failure:
                        record_error(result, f"grader-{checkpoint}", failure)
                        result["checkpointGrades"][str(checkpoint)] = "ERROR"
                    except KeyboardInterrupt:
                        interrupted = True
                        break
            timing["grade"] = round((time.monotonic() - grade_started) * 1000)
        # 判分失败时保留原 Workspace，供修复环境后重新导出补丁和判分。
        grading_error = ("ERROR" in result["checkpointGrades"].values()
                         or result["graderStatus"] == "ERROR")
        if not cleanup_failed and not grading_error and not retain_evidence:
            scratch_started = time.monotonic()
            try:
                dispose_scratch(scratch)
            except OSError as failure:
                record_error(result, "cleanup", failure)
                cleanup_failed = True
            timing["cleanup"] += round((time.monotonic() - scratch_started) * 1000)
        if cleanup_failed or grading_error or retain_evidence:
            result["retainedWorkDirectory"] = str(scratch)
        sample("SCRATCH_RETAINED" if scratch.exists() else "SCRATCH_REMOVED", False)
        if fault and fault.data["status"] == "RECOVERY_FAILED":
            record_error(result, "recovery", RuntimeError("重启后原 Run 的恢复证据未满足全部核对项"))
        result.setdefault("runTimeout", False)
        result["status"] = result_status(result, case)
        manifest["finishedAt"] = datetime.now(timezone.utc).isoformat()
        persist()
        write_json(archive / "manifest.json", manifest)
        write_json(archive / "result.json", result)
        if observer is not None:
            try:
                report = long_report.collect(archive)
                write_json(archive / "long-report.json", report)
                (archive / "long-report.md").write_text(long_report.render(report), encoding="utf-8")
            except (OSError, KeyError, TypeError, ValueError, sqlite3.Error) as failure:
                record_error(result, "report", failure)
                write_json(archive / "result.json", result)
    print(f"{case['id']} {archive.name} {result['status']} {archive}", flush=True)
    if interrupted:
        raise KeyboardInterrupt
    return result


def summary_row(result):
    tasks = (result["trace"] or {}).get("tasks", [])
    runs = [run for task in tasks for run in task["runs"]]
    verifications = [verifier for run in runs for verifier in run["verifications"]]
    curations = [curator for task in tasks for curator in task["curations"]]
    observation = result["taskObservation"] or {}
    last = runs[-1] if runs else {}
    return {
        "trial_id": result["trialId"], "case_id": result["caseId"], "profile": result["profile"],
        "status": result["status"], "grader_status": result["graderStatus"],
        "runs": len(runs), "completed_runs": sum(run["status"] == "COMPLETED" for run in runs),
        "task_elapsed_ms": metrics.duration(runs[0]["accepted_at"], last["finished_at"]) if runs else None,
        "final_run_id": last.get("id"), "final_run_reason": last.get("status_reason"),
        "final_run_elapsed_ms": last.get("total_ms"), "final_executor_work_ms": last.get("work_ms"),
        "executor_replies": sum(run["model"]["replies"] for run in runs),
        "verifier_replies": sum(verifier["model"]["replies"] for verifier in verifications),
        "verifications": len(verifications), "curator_replies": sum(run["model"]["replies"] for run in curations),
        "curator_runs": len(curations),
        "executor_quota_aborts": sum(run["quota_exhausted"] for run in runs),
        "verifier_quota_aborts": sum(run["quota_exhausted"] for run in verifications),
        "curator_quota_aborts": sum(run["quota_exhausted"] for run in curations),
        "task_wait_ms": sum(wait["waitedMs"] for run in runs for wait in run["task_waits"]),
        "task_wait_timeouts": sum(wait["outcome"] == "TIMED_OUT" for run in runs for wait in run["task_waits"]),
        "task_observation": observation.get("status"),
        "errors": "; ".join(error["stage"] + "=" + error["message"] for error in result["errors"]),
    }


def summarize(batch):
    with (batch / ".summary.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        write_summary(batch)


def write_summary(batch):
    usage_reports = []
    missing_usage = 0
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="", dir=batch, delete=False) as output:
        temporary = Path(output.name)
        try:
            fields = list(summary_row({"trace": None, "taskObservation": None, "trialId": "",
                                       "caseId": "", "profile": "", "status": "", "graderStatus": "", "errors": []}))
            writer = csv.DictWriter(output, fieldnames=fields)
            writer.writeheader()
            for manifest_file in sorted(batch.glob("*/manifest.json")):
                result_file = manifest_file.with_name("result.json")
                if result_file.is_file():
                    result = read_json(result_file)
                    writer.writerow(summary_row(result))
                    usage = (result["trace"] or {}).get("tokenUsage")
                    if usage is None:
                        missing_usage += 1
                    else:
                        usage_reports.append(usage)
                else:
                    missing_usage += 1
                    manifest = read_json(manifest_file)
                    writer.writerow({"trial_id": manifest["trialId"], "case_id": manifest["case"]["id"],
                                     "profile": manifest["profile"], "status": "UNFINISHED"})
            output.close()
            temporary.replace(batch / "summary.csv")
        finally:
            temporary.unlink(missing_ok=True)
    write_json(batch / "token-usage.json", {
        "trialsWithUsage": len(usage_reports), "trialsWithoutUsage": missing_usage,
        **metrics.batch_token_usage(usage_reports),
    })


def resolve_path(config, value):
    return (config.parent / value).resolve(strict=True)


def swebench_instance(dataset, instance_id):
    instance = next((row for row in json.loads(dataset) if row["instance_id"] == instance_id), None)
    if instance is None:
        raise ValueError("本地 SWE-bench 数据集中没有配置的 instanceId")
    return instance


def run_count(case):
    return sum(map(len, case["sessions"]))


def read_case(path):
    case = read_json(path)
    case["repository"] = str(resolve_path(path, case["repository"]))
    grader = case["grader"]
    if grader["kind"] == "swebench":
        dataset = resolve_path(path, grader["datasetFile"])
        grader["datasetFile"] = str(dataset)
        content = dataset.read_bytes()
        actual_digest = hashlib.sha256(content).hexdigest()
        if grader.get("datasetSha256", actual_digest) != actual_digest:
            raise ValueError("SWE-bench 数据与题目配置的摘要不符")
        grader["datasetSha256"] = actual_digest
        if "python" in grader:
            # 保留 venv 可执行文件自身的路径，避免解析符号链接后绕过虚拟环境。
            python = Path(os.path.abspath(path.parent / grader["python"]))
            if not python.is_file():
                raise ValueError(f"找不到 SWE-bench 的 Python: {python}")
            grader["python"] = str(python)
        instance = swebench_instance(content, grader["instanceId"])
        case["baseCommit"] = instance["base_commit"]
        case["sessions"] = [[instance["problem_statement"]]]
        case["goalRuns"] = [1]
        case["requireVerification"] = True
    elif grader["kind"] == "command":
        command = grader["command"]
        if not isinstance(command, list) or not command or not all(isinstance(arg, str) for arg in command):
            raise ValueError("grader.command 必须为非空的字符串数组")
        grader["command"] = [arg.replace("{caseDir}", str(path.parent)) for arg in command]
    else:
        raise ValueError("grader.kind 必须为 command 或 swebench")
    sessions = case["sessions"]
    if not isinstance(sessions, list) or not sessions or any(
            not isinstance(prompts, list) or not prompts
            or any(not isinstance(prompt, str) or not prompt.strip() for prompt in prompts)
            for prompts in sessions):
        raise ValueError("sessions 必须为非空的 Session 数组，每段包含非空的消息数组")
    goal_runs = case.get("goalRuns", [])
    if (not isinstance(goal_runs, list)
            or any(type(run) is not int or not 1 <= run <= run_count(case) for run in goal_runs)
            or goal_runs != sorted(set(goal_runs))):
        raise ValueError("goalRuns 必须按升序列出需要设置 /goal 的不同 Run 序号")
    checkpoints = case.get("gradeAfterRuns", [])
    if (not isinstance(checkpoints, list)
            or any(type(run) is not int or not 1 <= run < run_count(case) for run in checkpoints)
            or checkpoints != sorted(set(checkpoints))
            or (checkpoints and grader["kind"] != "command")):
        raise ValueError("gradeAfterRuns 必须按升序列出不同的中间 Run 序号，使用命令判分")
    if not isinstance(case.get("gradeFinalOnlyOnCompletion", False), bool):
        raise ValueError("gradeFinalOnlyOnCompletion 必须是布尔值")
    if not isinstance(case["goal"], str) or not case["goal"].strip():
        raise ValueError("goal 必须为非空字符串")
    if "publishAfterSession" in case:
        after = case["publishAfterSession"]
        if type(after) is not int or not 1 <= after < len(sessions):
            raise ValueError("publishAfterSession 必须指向最终 Session 之前的一个 Session")
    case["baseCommit"] = git(case["repository"], "rev-parse", "--verify", "--end-of-options",
                             case["baseCommit"] + "^{commit}").decode().strip()
    if provenance := case.get("provenance"):
        if (case["baseCommit"] != provenance["starterCommit"] or case["image"] != provenance["executionImageId"]
                or json_digest(sessions) != provenance["promptsSha256"]):
            raise ValueError("起始提交、执行镜像或题面与准备清单不一致")
    return case


def regrade(case, trial, output, checkpoint, seconds):
    original_case = read_json(trial / "manifest.json")["case"]
    if not case.get("provenance") or any(case[key] != original_case.get(key) for key in ("id", "provenance")):
        raise ValueError("复判需要与原试次相同的固定输入")
    result = read_json(trial / "result.json")
    number = None if checkpoint == "final" else int(checkpoint)
    info = (result.get("finalPatch") if number is None
            else result.get("checkpointPatches", {}).get(checkpoint))
    if not info or not info["complete"]:
        raise ValueError(f"阶段 {checkpoint} 未交付")
    patch = trial / ("patch.diff" if number is None else f"checkpoints/{number}.diff")
    return regrade_patch(case, patch, output, checkpoint, seconds, trial_id=trial.name, expected_sha=info["sha256"])


def regrade_patch(case, patch, output, checkpoint, seconds, *, trial_id=None, expected_sha=None):
    if not case.get("provenance"):
        raise ValueError("复判需要带固定输入清单的题目")
    number = None if checkpoint == "final" else int(checkpoint)
    with tempfile.TemporaryDirectory(prefix="jadecodeii-regrade-") as directory:
        scratch = Path(directory)
        pinned = scratch / "input.diff"
        shutil.copyfile(patch, pinned)
        digest = file_digest(pinned)
        if expected_sha is not None and digest != expected_sha:
            raise ValueError(f"阶段 {checkpoint} 的补丁摘要不符")
        output.mkdir(mode=0o700, parents=True)
        result = {"trialId": trial_id, "checkpoint": checkpoint, "patchSha256": digest}
        try:
            result["status"] = grade(case, output, scratch, seconds, number, patch=pinned)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            result.update(status="ERROR", error=str(error))
    write_json(output / "regrade.json", result)
    return result["status"]


def positive_seconds(value):
    seconds = float(value)
    if not math.isfinite(seconds) or seconds <= 0:
        raise argparse.ArgumentTypeError("时限必须是有限正数")
    return seconds


def run_trials(args, cases, batch):
    if args.parallel_cases == 1:
        return [run_trial(args, case, batch) for _ in range(args.repeat) for case in cases]

    ready = deque((case, args.repeat) for case in cases)
    active = {}
    statuses = []
    with ThreadPoolExecutor(max_workers=args.parallel_cases) as pool:
        while ready or active:
            while ready and len(active) < args.parallel_cases:
                case, remaining = ready.popleft()
                active[pool.submit(run_trial, args, case, batch)] = (case, remaining)
            finished, _ = wait(active, return_when=FIRST_COMPLETED)
            for future in finished:
                case, remaining = active.pop(future)
                statuses.append(future.result())
                if remaining > 1:
                    ready.append((case, remaining - 1))
    return statuses


def build_service(offline):
    subprocess.run(["mvn", *(["-o"] if offline else []), "-q", "-DskipTests", "test-compile",
                    "dependency:build-classpath", "-Dmdep.outputFile=target/benchmark-classpath.txt"],
                   cwd=ROOT, check=True, env=observation.local_environment())


def trial_has_errors(result):
    return (bool(result["errors"]) or result["graderStatus"] == "ERROR"
            or "ERROR" in result.get("checkpointGrades", {}).values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    run = commands.add_parser("run", help="启动正式服务并执行一组试次")
    run.add_argument("--case", type=Path, action="append", required=True)
    run.add_argument("--service", type=Path, required=True)
    run.add_argument("--batch", type=Path, required=True, help=f"批次目录，单段名称默认放在 {DEFAULT_RESULTS}")
    run.add_argument("--profile", required=True, help="用于区分默认、宽额度等配置")
    run.add_argument("--repeat", type=int, default=1)
    run.add_argument("--parallel-cases", type=int, default=1, help="同时运行的不同题目数，同一道题的试次依次执行")
    run.add_argument("--allow-real-model", action="store_true")
    run.add_argument("--restart-at-r16", action="store_true", help="在文件备份题 R16 的 Verifier 工具登记后退出一次")
    run.add_argument("--offline", action="store_true", help="构建 Java 入口时使用 Maven 离线模式")
    run.add_argument("--startup-timeout", type=positive_seconds, default=45)
    waiting = run.add_mutually_exclusive_group()
    waiting.add_argument("--run-timeout", type=positive_seconds, help="Run 观察上限，默认 1800 秒")
    waiting.add_argument("--wait-for-terminal", dest="run_timeout", action="store_const", const=None,
                         help="持续观察到 Run 终态，30 分钟时采集诊断")
    run.set_defaults(run_timeout=1800)
    run.add_argument("--grade-timeout", type=positive_seconds, default=1800)
    run.add_argument("--observe", type=positive_seconds, default=180)
    read = commands.add_parser("collect", help="从已有 SQLite 快照重新导出执行指标")
    read.add_argument("trace", type=Path)
    merge = commands.add_parser("summarize", help="从所有试次重新生成 summary.csv 和 token-usage.json")
    merge.add_argument("batch", type=Path)
    report = commands.add_parser("report", help="从固定的试次归档重算长程报告")
    report.add_argument("trial", type=Path)
    replay = commands.add_parser("regrade", help="在固定输入下独立复判已交付的阶段补丁")
    replay.add_argument("--case", type=Path, required=True)
    source = replay.add_mutually_exclusive_group(required=True)
    source.add_argument("--trial", type=Path, help="从试次归档读取已交付补丁并核对摘要")
    source.add_argument("--patch", type=Path, help="判分一份指定阶段的补丁")
    replay.add_argument("--checkpoint", required=True)
    replay.add_argument("--output", type=Path, required=True)
    replay.add_argument("--grade-timeout", type=positive_seconds, default=1800)
    args = parser.parse_args()
    if args.action == "collect":
        print(json.dumps(metrics.collect(args.trace.resolve()), ensure_ascii=False, indent=2))
        return 0
    if args.action == "summarize":
        summarize(args.batch)
        return 0
    if args.action == "report":
        print(json.dumps(long_report.collect(args.trial.resolve(strict=True)), ensure_ascii=False, indent=2))
        return 0
    if args.action == "regrade":
        case = read_case(args.case.resolve(strict=True))
        if args.checkpoint not in {"final", *map(str, case.get("gradeAfterRuns", ()))}:
            parser.error("--checkpoint 必须是中间交付 Run 序号或 final")
        if args.trial:
            status = regrade(case, args.trial.resolve(strict=True), args.output.resolve(),
                             args.checkpoint, args.grade_timeout)
        else:
            status = regrade_patch(case, args.patch.resolve(strict=True), args.output.resolve(),
                                   args.checkpoint, args.grade_timeout)
        print(status)
        return {"PASSED": 0, "FAILED": 1, "ERROR": 2}[status]
    if args.repeat < 1:
        parser.error("--repeat 必须大于零")
    if args.parallel_cases < 1:
        parser.error("--parallel-cases 必须大于零")
    args.service = args.service.resolve(strict=True)
    cases = [read_case(path.resolve(strict=True)) for path in args.case]
    if args.restart_at_r16 and (args.run_timeout is not None or len(cases) != 1 or args.repeat != 1
                               or cases[0]["id"] != "scb-file-backup"):
        parser.error("--restart-at-r16 需要 --wait-for-terminal 及单次 scb-file-backup 试次")
    args.parallel_cases = min(args.parallel_cases, len(cases))
    if args.parallel_cases > 1 and len({case["id"] for case in cases}) != len(cases):
        parser.error("并发批次每个 case ID 只可传入一次")
    batch = args.batch if args.batch.is_absolute() or len(args.batch.parts) > 1 else DEFAULT_RESULTS / args.batch
    batch = batch.resolve()
    batch.mkdir(mode=0o700, parents=True, exist_ok=True)
    build_service(args.offline)
    try:
        statuses = run_trials(args, cases, batch)
    finally:
        summarize(batch)
    return 2 if any(map(trial_has_errors, statuses)) else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
