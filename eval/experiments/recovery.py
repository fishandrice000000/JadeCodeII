"""在同一 Run 的离线 Shell 执行期间随机终止服务，核对每次自动续跑。"""
import argparse
import hashlib
import math
import random
import signal
import subprocess
import time
from contextlib import closing, contextmanager
from pathlib import Path

from eval.agents.jade import SERVICE_MAIN, metrics, service
from eval.engine.files import ROOT, local_environment, now_ms, write_json
from eval.testing.fixtures import reply, tool


def schedule(seed, count, low, high):
    if count < 1 or not 0 < low <= high <= 3500:
        raise ValueError("中断次数须为正，活跃时间须满足 0 < 下限 <= 上限 <= 3500 秒")
    rng = random.Random(seed)
    return [rng.uniform(low, high) for _ in range(count)]


def prepare(output, count, high):
    workspace = output / "workspace"
    workspace.mkdir()
    # 只预授权本次生成的离线命令。每个标记只由对应一轮的 Worker 写入。
    # 为调度抖动预留 30 秒，命令超时仍在服务默认的 3600 秒上限内。
    seconds = math.ceil(high) + 30
    commands = [f"echo started >> turn-{n}; sleep {seconds}" for n in range(1, count + 1)]
    requests = {f"mr-run-1-t{n}": tool("shell", command=command, timeoutSeconds=seconds + 10)
                for n, command in enumerate(commands, 1)}
    requests[f"mr-run-1-t{count + 1}"] = reply({"type": "text", "text": "续跑完成"})
    # 重启补扫和正常终结均可能触发 Task 维护。脚本按材料顺序读取并提交空改动。
    curator = []
    for n in range(1, count + 2):
        requests[f"task-rollout-{n}"] = tool("record_task_memory", items=[])
        material = f"rollout:rollout-{n}"
        for step in (tool("read_material", materialId=material),
                     tool("submit_task_memory", baselineVersion=n, draftRevision=0, reviewedMaterials=[material])):
            curator.append({"taskId": "task-1", "turn": len(curator) + 1, "attempts": step})
    write_json(output / "model.json", {"requests": requests, "curator": curator})
    write_json(output / "template.json", {
        "stateDirectory": "state", "model": {"type": "scripted", "scriptFile": "model.json"},
        "execution": {"executorReplyLimit": count + 2},
        "taskMaintenance": {"curationTurnLimit": len(curator)},
        "workspaces": {str(workspace): {"preapprovedShellCommands": commands}},
    })
    return workspace


def progress(database, receipt):
    """仅统计本次受理消息所属原 Run 内已提交的回复和工具结果。"""
    with closing(metrics.open_trace(database)) as db:
        row = db.execute("""
            SELECT r.status, count(m.id) AS replies, count(o.tool_call_id) AS results,
                   count(*) FILTER (WHERE o.status='OUTCOME_UNKNOWN') AS unknowns,
                   count(a.attempt_no) AS attempts,
                   count(*) FILTER (WHERE a.started_at IS NOT NULL AND a.finished_at IS NULL) AS active
            FROM session_input_messages i
            JOIN sessions s ON s.id=i.session_id
            JOIN executor_runs r ON r.id=i.original_executor_run_id AND r.session_id=s.id
            LEFT JOIN executor_turns t ON t.executor_run_id=r.id
            LEFT JOIN model_replies m ON m.executor_turn_id=t.id
            LEFT JOIN agent_tool_calls c ON c.model_reply_id=m.id
            LEFT JOIN agent_tool_attempts a ON a.tool_call_id=c.id
            LEFT JOIN agent_tool_results o ON o.tool_call_id=c.id
            WHERE s.task_id=:taskId AND s.id=:sessionId AND i.client_request_id=:requestId
              AND i.id=:messageId AND r.id=:runId
            GROUP BY r.id
        """, receipt).fetchone()
        if not row:
            raise RuntimeError("未找到原 Task、Session、消息及 Run 的受理关系")
        return dict(row)


def check_step(state, completed, final=False):
    # 每次续跑必须结清一次未知副作用、提交下一条回复，且没有重试旧 Shell。
    expected = {"status": "COMPLETED" if final else "RUNNING", "replies": completed + 1,
                "results": completed, "unknowns": completed, "attempts": completed if final else completed + 1,
                "active": 0 if final else 1}
    if state != expected:
        raise RuntimeError(f"原 Run 未按预期推进，期望 {expected}，实际 {state}")


def wait_for_shell(process, marker, timeout=60):
    deadline = time.monotonic() + timeout
    while not marker.exists():
        if process.poll() is not None:
            raise service.ServiceExited(f"服务提前退出，退出码 {process.returncode}")
        if time.monotonic() >= deadline:
            raise TimeoutError(f"未观察到 Worker 启动 {marker.name}")
        time.sleep(0.05)


def interrupt(process, delay, database, receipt, generation, hits):
    # 只在 Worker 正在执行时计时，不计入编译、重启及服务就绪时间。
    started = time.monotonic()
    try:
        process.wait(timeout=delay)
    except subprocess.TimeoutExpired:
        pass
    else:
        raise service.ServiceExited(f"计时期间服务退出，退出码 {process.returncode}")
    before = progress(database, receipt)
    check_step(before, generation)
    hit = {"pid": process.pid, "before": before, "sentAtMs": now_ms(),
           "activeSeconds": time.monotonic() - started}
    hits.append(hit)
    process.kill()
    hit["exitCode"] = process.wait(timeout=15)
    if hit["exitCode"] != -signal.SIGKILL:
        raise RuntimeError(f"未确认 SIGKILL，退出码 {process.returncode}")


@contextmanager
def launch(output, workspace, generation):
    """每代独立记录监听地址和日志。首代之后只从原状态目录重开。"""
    log = output / f"service-{generation}.log"
    command = service.java(SERVICE_MAIN, output / "template.json", output / "service.json",
                           workspace, workspace, "", "false", "", str(generation > 0).lower())
    with log.open("xb") as stream:
        process = subprocess.Popen(command, cwd=ROOT, env=local_environment(), stdout=stream,
                                   stderr=subprocess.STDOUT, start_new_session=True)
    try:
        yield process, service.service_address(process, log, 60)
    finally:
        if process.poll() is None:
            service.stop_service(process)


def submit(process, address, database, workspace, receipt, persist):
    body = "执行离线任务并在中断后继续"
    session = service.create_session(address, workspace, {"newTask": {"goal": body, "constraints": []}},
                                     database, receipt, persist)
    receipt.update(sessionId=session["sessionId"], taskId=session["taskId"],
                   bodySha256=hashlib.sha256(body.encode()).hexdigest())
    receipt.update(service.send_message(process, address, database, receipt, body, persist))
    persist()


def exercise(output, seed, count, low, high):
    delays = schedule(seed, count, low, high)
    output = output.resolve()
    output.mkdir(parents=True)
    database = output / "state/jadecodeii.db"
    receipt = {"requestId": "recovery-1"}
    hits = []
    report = {"status": "RUNNING", "seed": seed, "intervalSeconds": [low, high],
              "draws": delays, "receipt": receipt, "hits": hits}

    def persist():
        write_json(output / "result.json", report)

    persist()
    try:
        service.build_service(offline=True)
        workspace = prepare(output, count, high)
        for generation in range(count + 1):
            with launch(output, workspace, generation) as (process, address):
                if generation == 0:
                    submit(process, address, database, workspace, receipt, persist)
                final = generation == count
                if final:
                    service.await_run(process, address, receipt["runId"], 60)
                else:
                    wait_for_shell(process, workspace / f"turn-{generation + 1}")
                state = progress(database, receipt)
                check_step(state, generation, final)
                if generation:
                    hits[-1].update(after=state, observedAtMs=now_ms())
                    persist()
                if final:
                    break

                interrupt(process, delays[generation], database, receipt, generation, hits)
                persist()

        for n in range(1, count + 1):
            if (workspace / f"turn-{n}").read_bytes() != b"started\n":
                raise RuntimeError(f"第 {n} 轮 Shell 未恰好执行一次")
        metrics.snapshot_after_exit(database, output / "trace.sqlite")
        report.update(status="PASSED")
    except BaseException as error:
        report.update(status="FAILED", error=repr(error))
        raise
    finally:
        try:
            if database.is_file():
                service.remove_sandbox_registrations(database, output / "cleanup.log")
        except Exception as error:
            report.update(status="FAILED", cleanupError=repr(error))
            raise
        finally:
            persist()
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--count", type=int, default=2)
    parser.add_argument("--interval", nargs=2, type=float, default=(0.25, 1.0), metavar=("MIN", "MAX"))
    args = parser.parse_args()
    result = exercise(args.output, args.seed, args.count, *args.interval)
    print(result["status"], result["receipt"]["runId"], len(result["hits"]))
