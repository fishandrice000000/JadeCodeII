"""Jade HTTP lifecycle and database-confirmed message acceptance."""
import hashlib
import http.client
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
from contextlib import closing

from . import metrics
from eval.engine.files import ROOT, local_environment

CLASSPATH_FILE = ROOT / "target/benchmark-classpath.txt"
TERMINAL = {"COMPLETED", "ABORTED"}
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class RunObservationTimeout(TimeoutError):
    """Run 尚未结束，且已达到本次试验的观察上限。"""


class ServiceExited(RuntimeError):
    """服务进程在当前操作结束前退出。"""


class ReceiptUnconfirmed(RuntimeError):
    """请求结果无法确认，继续发送可能改变本试次的 Session 或 Run 数。"""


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


def java_classpath(prefix=()):
    return os.pathsep.join([*map(str, prefix), str(ROOT / "target/classes"), str(ROOT / "target/test-classes"),
                            CLASSPATH_FILE.read_text(encoding="utf-8").strip()])


def java(*args, classpath_prefix=(), options=()):
    return ["java", *options, "-cp", java_classpath(classpath_prefix), *map(str, args)]


def remove_sandbox_registrations(database, log):
    with closing(metrics.open_trace(database)) as db:
        if not db.execute("SELECT 1 FROM sandbox_registrations LIMIT 1").fetchone():
            return
    with log.open("ab") as output:
        subprocess.run(java("com.jadecode.acceptance.RegisteredResourceCleanup", database),
                       stdout=output, stderr=subprocess.STDOUT, timeout=90, check=True,
                       env=local_environment())


def build_service(offline):
    subprocess.run(["mvn", *(["-o"] if offline else []), "-q", "-DskipTests", "test-compile",
                    "dependency:build-classpath", "-Dmdep.outputFile=target/benchmark-classpath.txt"],
                   cwd=ROOT, check=True, env=local_environment())
