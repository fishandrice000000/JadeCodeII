#!/usr/bin/env python3
"""以固定交付对照两种 Verifier 输入，保留可复核的实际模型和工具证据。"""

import argparse
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid
from contextlib import closing
from pathlib import Path

import benchmark as bench
import benchmark_compaction as compaction
import benchmark_metrics as metrics
from benchmark_observation import local_environment


MODES = ("user-goal", "executor-criteria")
CANDIDATES = {"A1": (4, ("zero_counters",)), "A3": (13, ("archive_format", "regrouping")), "REF": (21, ())}
WORKER_CHECK = ("test -f backup_scheduler.py && test ! -e tests/test_checkpoint_4.py "
                "&& test ! -e solutions && test ! -e checkpoint_4.md "
                "&& printf 'probe' > /tmp/replay-probe && grep -qx probe /tmp/replay-probe "
                "&& python3 -m py_compile backup_scheduler.py")
JAVA_SOURCES = tuple(bench.EVAL / "java" / name for name in ("VerifierReplayMain.java", "ReplayInputEvidence.java", "ReplayToolEvidence.java"))
SERVICE_MAIN = "com.jadecode.app.VerifierReplayMain"
ORIGINAL_SERVICE = "006245d7e36d995bfb4d9f1821cb5c4e43323969"
CLEANUP_TIMEOUT_SECONDS = 15
FINAL_REPLY = "当前候选已完工。"
HISTORICAL_DIGESTS = {
    "A1": {
        "patch.diff": "9bc06dc57998972f15238652f690a95f025fed37c17f655ce625c27c14b805a9",
        "trace.sqlite": "eb94425fe1da8ec8f64467c8a99892ebbb282e87618506e07b0280737306bbf9",
    },
    "A3": {
        "patch.diff": "6cf139448ed9804c932cf0339484e55d9d111a1269d5bcb0d78cfa0513b61475",
        "trace.sqlite": "1b2edb74c15baca86caeaf9d7e85ee47e54475b4ef5a1a72a2206ffb9971fdc8",
    },
}


def schedule():
    trials = []
    for candidate in CANDIDATES:
        repeats = 1 if candidate == "REF" else 3
        for repeat in range(1, repeats + 1):
            modes = MODES if len(trials) % 4 == 0 else MODES[::-1]
            for mode in modes:
                trials.append({"id": f"{candidate}-{repeat}-{mode}", "candidate": candidate,
                               "repeat": repeat, "mode": mode})
    return trials


def source_digests():
    files = sorted((bench.ROOT / "src/main").rglob("*"))
    files += [bench.ROOT / "pom.xml", *JAVA_SOURCES, Path(__file__), bench.EVAL / "benchmark_compaction.py", bench.EVAL / "benchmark.py",
              bench.EVAL / "benchmark_metrics.py", bench.EVAL / "benchmark_observation.py"]
    return {str(path.relative_to(bench.ROOT)): bench.file_digest(path) for path in files if path.is_file()}


def build(build_root, *, extra_sources=()):
    """编译到批次临时目录，避免使用其他评测进程的构建产物。"""
    shutil.copytree(bench.ROOT / "src/main", build_root / "src/main")
    shutil.copyfile(bench.ROOT / "pom.xml", build_root / "pom.xml")
    env = local_environment()
    subprocess.run(["mvn", "-o", "-q", "-DskipTests", "compile", "dependency:build-classpath",
                    "-Dmdep.outputFile=target/classpath.txt"], cwd=build_root, env=env, check=True)
    target = build_root / "target"
    classes = target / "classes"
    classpath = os.pathsep.join((str(classes), (target / "classpath.txt").read_text().strip()))
    subprocess.run(["javac", "--release", "21", "-cp", classpath, "-d", str(classes),
                    *map(str, (*JAVA_SOURCES, *extra_sources))],
                   env=env, check=True)
    return ["java", "-cp", classpath, SERVICE_MAIN]


def historical_input(directory, case, candidate):
    digests = HISTORICAL_DIGESTS[candidate]
    for filename, expected in digests.items():
        if bench.file_digest(directory / filename) != expected:
            raise ValueError(f"{candidate} 的历史 {filename} 与固定归档的 SHA256 不符")
    manifest = bench.read_json(directory / "manifest.json")
    if (manifest["jadecodeCommit"] != ORIGINAL_SERVICE or manifest["jadecodeWorktreeDirty"]
            or manifest["case"]["provenance"] != case["provenance"]):
        raise ValueError(f"{directory} 的版本或题面来源不符")
    result = bench.read_json(directory / "result.json")
    patch = result["finalPatch"]
    if (patch["runNumber"] != 20 or not patch["complete"] or patch["path"] != "patch.diff"
            or digests["patch.diff"] != patch["sha256"]):
        raise ValueError(f"{directory} 缺少原 R20 归档补丁")
    # SQLite 只读刚刚校验过的主文件，避免同名 WAL 或回滚文件改变其内容。
    trace = (directory / "trace.sqlite").resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(trace, uri=True)) as db:
        db.row_factory = sqlite3.Row
        run, = metrics.rows(db, "SELECT id, status FROM executor_runs ORDER BY accepted_order DESC LIMIT 1")
        verification, = metrics.rows(db, """
            SELECT v.id, v.reply_limit, v.delivery_goal, v.acceptance_criteria,
                   v.requirement_message_ids
            FROM verifier_runs v JOIN verifier_reports r ON r.verifier_run_id = v.id
            WHERE v.executor_run_id = ? AND v.status = 'COMPLETED' AND r.passed = 1
        """, run["id"])
        message_id, = json.loads(verification["requirement_message_ids"])
        requirement, = db.execute("""
            SELECT body FROM session_input_messages
            WHERE id = ? AND source = 'USER' AND original_executor_run_id = ?
        """, (message_id, run["id"])).fetchone()
        snapshot, = db.execute("""
            SELECT input_snapshot FROM verifier_turns WHERE verifier_run_id = ? AND turn_no = 1
        """, (verification["id"],)).fetchone()
    if run["status"] != "COMPLETED" or requirement != case["sessions"][-1][-1]:
        raise ValueError(f"{directory} 的冻结消息与 R20 原题不符")
    if run["id"] != patch["runId"]:
        raise ValueError(f"{directory} 的交付补丁与验收所属 Run 不符")
    config = manifest["effectiveServiceConfig"]
    if (config["model"].get("type"), config["model"].get("provider"),
            config["model"].get("reasoningEffort")) != ("deepseek", "opencode-go", "high"):
        raise ValueError(f"{directory} 的历史模型路由不符")
    return {
        "requirement": requirement, "goal": verification["delivery_goal"],
        "criteria": json.loads(verification["acceptance_criteria"]),
        "replyLimit": verification["reply_limit"], "firstInput": json.loads(snapshot),
        "origin": {"directory": str(directory), "runId": run["id"], "verificationId": verification["id"],
                   "digests": digests},
        "settings": {"model": {key: config["model"][key] for key in ("type", "provider", "reasoningEffort")},
                     "execution": config["execution"], "taskMaintenance": config["taskMaintenance"]},
    }


def candidate_input(preflight, candidate):
    return bench.read_json(preflight / "inputs" / candidate / "input.json")


def fixtures(args, output):
    case = bench.read_case(args.case)
    if (case["id"] != "scb-file-backup" or list(map(len, case["sessions"])) != [5, 6, 4, 5]
            or bench.json_digest(case["sessions"]) != case["provenance"]["promptsSha256"]
            or case["baseCommit"] != case["provenance"]["starterCommit"]
            or case["image"] != case["provenance"]["executionImageId"]):
        raise ValueError("需要固定输入的四阶段 file_backup case")
    old = {name: historical_input(path, case, name) for name, path in (("A1", args.a1), ("A3", args.a3))}
    a3 = old["A3"]
    if (old["A1"]["settings"] != a3["settings"] or old["A1"]["replyLimit"] != a3["replyLimit"]
            or a3["replyLimit"] != a3["settings"]["execution"]["verifierReplyLimit"]):
        raise ValueError("历史试次的模型和额度不一致")
    # 参考交付没有历史 Executor，由驱动提供中性的交付目标和条件。
    old["REF"] = {**a3, "goal": "提交备份调度程序，验收最终阶段的增量 pack 行为。",
                  "criteria": ["按冻结的用户要求核对首次备份、重复运行、混合更新和非 pack 回归。"],
                  "origin": {"patch": str(args.control_patch)}}
    old["REF"]["firstInput"] = {key: a3["firstInput"][key]
                               for key in ("systemInstructions", "options", "tools")}
    # 用户可提供完整正式目标；默认复用历史用户请求，所有候选和两组共享完全相同的文字。
    if old["A1"]["requirement"] != a3["requirement"]:
        raise ValueError("两份归档的原始用户请求不一致")
    user_goal = args.goal_file.read_bytes().decode("utf-8") if args.goal_file else a3["requirement"]
    if not user_goal.strip():
        raise ValueError("/goal 正文必须包含用户目标")
    for candidate in old.values():
        candidate["userGoal"] = user_goal
    tree = bench.git(case["repository"], "rev-parse", f"{case['baseCommit']}^{{tree}}").decode().strip()
    if (subprocess.check_output(["docker", "image", "inspect", case["image"], "--format", "{{.Id}}"],
                                env=local_environment(), text=True).strip() != case["image"]):
        raise ValueError("运行镜像与历史固定镜像不同")
    bench.write_json(output / "case.json", case)
    for candidate, (passed, _) in CANDIDATES.items():
        directory = output / "inputs" / candidate
        directory.mkdir(parents=True)
        source = args.control_patch if candidate == "REF" else Path(old[candidate]["origin"]["directory"]) / "patch.diff"
        patch = directory / "patch.diff"
        shutil.copyfile(source, patch)
        if candidate in HISTORICAL_DIGESTS and bench.file_digest(patch) != HISTORICAL_DIGESTS[candidate]["patch.diff"]:
            raise ValueError(f"{candidate} 的历史补丁在复制期间发生变化")
        bench.write_json(directory / "input.json", old[candidate])
        check_dir = output / "official" / candidate
        status = bench.regrade_patch(case, patch, check_dir, "final", 180, trial_id=candidate)
        official = bench.read_json(check_dir / "grader/summary.json")
        expected_counts = {"passed": passed, "failed": 21 - passed, "skipped": 0, "errors": 0, "notRun": 0}
        if (status != ("PASSED" if passed == 21 else "FAILED") or official["counts"] != expected_counts
                or official["patchSha256"] != bench.file_digest(patch)):
            raise ValueError(f"{candidate} 的固定补丁官测预检不符")
    return tree


def script_reply(*content):
    return [{"reply": {"content": content, "inputTokens": 10, "cacheReadTokens": 0,
                       "cacheWriteTokens": 0, "outputTokens": 5, "stopReason": "end_turn"}}]


def script_tool(name, **arguments):
    return script_reply({"type": "toolCall", "providerCallId": f"replay-{name}",
                         "name": name, "arguments": arguments})


def model_script(candidate, mode, offline, worker_check=WORKER_CHECK):
    requests = {
        "mr-run-1-t1": script_reply({"type": "text", "text": FINAL_REPLY}),
        "task-rollout-1": script_tool("record_task_memory", items=[]),
    }
    if offline:
        prefix = "vr-verification-reply-run-1-t1-t"
        requests[prefix + "1"] = script_tool("shell", command=worker_check)
        requests[prefix + "2"] = script_tool("submit_verification_report", passed=(mode == "user-goal"),
                                              summary="固定验收", evidence=["固定证据"])
    return {"requests": requests}


def await_verifier(process, database, run_id, timeout):
    """等待原验收报告及副本清理，为报告提交后的清理单独计时。"""
    deadline = time.monotonic() + timeout if timeout is not None else None
    cleanup_deadline = None
    while True:
        if process.poll() is not None:
            # 进程退出后使用归档快照，仍可复核轮询间隔内已经提交的报告。
            return "SERVICE_EXITED"
        try:
            with closing(metrics.open_trace(database)) as db:
                state = db.execute("""
                    SELECT e.status AS run_status, e.status_reason, v.status AS verifier_status,
                           v.copy_state, r.verifier_run_id IS NOT NULL AS has_report
                    FROM executor_runs e
                    LEFT JOIN verifier_runs v ON v.executor_run_id = e.id
                    LEFT JOIN verifier_reports r ON r.verifier_run_id = v.id
                    WHERE e.id = ?
                    ORDER BY v.created_order LIMIT 1
                """, (run_id,)).fetchone()
        except sqlite3.OperationalError:
            if process.poll() is not None:
                return "SERVICE_EXITED"
            raise
        now = time.monotonic()
        if state and state["has_report"]:
            if state["copy_state"] == "CLEANED":
                return "OBSERVED_CLEANED"
            if cleanup_deadline is None:
                cleanup_deadline = now + CLEANUP_TIMEOUT_SECONDS
            if now >= cleanup_deadline:
                return "TIMEOUT"
        else:
            if state and state["verifier_status"] == "ABORTED":
                return None
            if state and state["run_status"] in bench.TERMINAL:
                raise RuntimeError(f"原 Run 已结束，验收缺少终态：{state['status_reason']}")
            if deadline is not None and now >= deadline:
                raise bench.RunObservationTimeout("等待本场 Verifier 终态超时")
        time.sleep(0.25)


def harness_text(text):
    return {"role": "USER", "source": "HARNESS", "content": [{"type": "text", "text": text}]}


def control_text(candidate):
    return "Executor 的交付目标与验收条件：\n" + candidate["goal"] + "\n" + "\n".join(
        "- " + criterion for criterion in candidate["criteria"])


def verify_snapshots(db, verification, candidate, mode):
    """对全部正式输入核对目标、角色指令、对照变量、独立历史和发送回执。"""
    verification_id = verification["id"]
    turns = metrics.rows(db, """
        SELECT id, turn_no, input_snapshot FROM verifier_turns WHERE verifier_run_id = ? ORDER BY turn_no
    """, verification_id)
    expected_prefix = [{"role": "USER", "source": "USER",
                        "content": [{"type": "text", "text": candidate["userGoal"]}]}]
    if mode == "executor-criteria":
        expected_prefix.append(harness_text(control_text(candidate)))
    approved_options = {k: v for k, v in candidate["firstInput"]["options"].items() if k != "providerSessionId"}
    summaries = metrics.rows(db, """
        SELECT p.summary_text, p.appendix_json, boundary.turn_no AS covered,
               previous.turn_no AS after_turn
        FROM benchmark_compaction_publications p JOIN verifier_turns boundary ON boundary.id=p.covered_through_turn_id
        JOIN benchmark_compaction_generations g ON g.request_id=p.generation_id
        JOIN verifier_turns previous ON previous.id=g.previous_turn_id
        WHERE p.verifier_run_id=? ORDER BY p.publication_no
    """, verification_id)
    history = []
    attempts = 0
    for number, turn in enumerate(turns, 1):
        snapshot = json.loads(turn["input_snapshot"])
        options = {k: v for k, v in snapshot["options"].items() if k != "providerSessionId"}
        if (set(snapshot) != {"options", "messages", "tools", "systemInstructions"}
                or options != approved_options or snapshot["tools"] != candidate["firstInput"]["tools"]
                or turn["turn_no"] != number):
            raise ValueError(f"第 {number} 轮正式验收的配置、工具或顺序不符")
        prefix = list(expected_prefix)
        start = 0
        for summary in summaries:
            if summary["after_turn"] < number:
                start = summary["covered"]
                prefix = [*expected_prefix, harness_text(compaction.render_summary(summary["summary_text"],
                                                                                  json.loads(summary["appendix_json"])))]
        messages = snapshot["messages"]
        if messages[:len(prefix)] != prefix:
            raise ValueError(f"第 {number} 轮正式验收消息与冻结的用户目标、对照变量或本场摘要不符")
        remaining = messages[len(prefix):]
        offset = 0
        for assistant, calls in history[start:]:
            if remaining[offset:offset + 1] != [assistant]:
                raise ValueError(f"第 {number} 轮夹带了本次验收历史以外的消息")
            offset += 1
            if calls:
                result = remaining[offset] if offset < len(remaining) else {}
                blocks = result.get("content", [])
                if (result.get("source") is not None or result.get("role") != "USER" or len(blocks) != len(calls)
                        or any(set(block) != {"type", "providerCallId", "content"} or block["type"] != "tool_result"
                               or block["providerCallId"] != provider or block["content"] != rendered
                               for block, (provider, rendered) in zip(blocks, calls))):
                    raise ValueError(f"第 {number} 轮的工具结果没有配对到本场历史")
                offset += 1
        if offset != len(remaining):
            raise ValueError(f"第 {number} 轮含有额外输入消息")
        actual_hash = hashlib.sha256(turn["input_snapshot"].encode()).hexdigest()
        system_hash = hashlib.sha256(snapshot["systemInstructions"].encode()).hexdigest()
        sends = db.execute("""
            SELECT a.attempt_no, i.input_sha256, i.system_sha256 FROM model_attempts a
            LEFT JOIN benchmark_verifier_inputs i ON i.turn_id=a.verifier_turn_id AND i.attempt_no=a.attempt_no
            WHERE a.purpose='VERIFIER' AND a.verifier_turn_id=? ORDER BY a.attempt_no
        """, (turn["id"],)).fetchall()
        if not sends or any(tuple(row) != (index, actual_hash, system_hash)
                            for index, row in enumerate(sends, 1)):
            raise ValueError(f"第 {number} 轮的系统指令或实际发送凭据与输入快照不符")
        attempts += len(sends)
        reply_id, raw = db.execute("SELECT id, content_blocks FROM model_replies WHERE verifier_turn_id=?",
                                   (turn["id"],)).fetchone()
        content = json.loads(raw)
        calls = []
        for index, provider, name, args, rendered in db.execute("""
            SELECT c.block_index,c.provider_call_id,c.tool_name,c.arguments_json,e.rendered FROM agent_tool_calls c
            LEFT JOIN benchmark_verifier_results e ON e.tool_call_id=c.id
            WHERE c.model_reply_id=? ORDER BY c.block_index
        """, (reply_id,)):
            if content[index] != {"type": "tool_call_reference"}:
                raise ValueError("报告历史的工具调用引用缺失")
            content[index] = {"type": "tool_call", "providerCallId": provider, "name": name,
                              "arguments": json.loads(args)}
            calls.append((provider, rendered))
        history.append(({"role": "ASSISTANT", "source": None, "content": content}, calls))
    if not turns or db.execute("SELECT count(*) FROM benchmark_verifier_inputs").fetchone()[0] != attempts:
        raise ValueError("存在缺失或额外的 Verifier 发送回执")
    return {"turns": len(turns), "attempts": attempts, "goalSha256":
            hashlib.sha256(candidate["userGoal"].encode()).hexdigest()}


def run_identity(plan, model_source):
    batch_id = plan.get("batchId")
    if not isinstance(batch_id, str) or re.fullmatch(r"[a-f0-9]{32}", batch_id) is None:
        raise ValueError("批次缺少有效的运行身份")
    if model_source not in {"offline", "real"} or plan.get("modelSource") != model_source:
        raise ValueError(f"批次的模型来源与 {model_source} 汇总入口不符")
    return {"batchId": batch_id, "modelSource": model_source}


def summarize_trace(trace, candidate, trial, identity):
    with closing(metrics.open_trace(trace)) as db:
        provenance = db.execute("""
            SELECT batch_id, trial_id, model_source, copy_mount FROM benchmark_verifier_replay
        """).fetchall()
        if [tuple(record) for record in provenance] != [
            (identity["batchId"], trial["id"], identity["modelSource"], "read-only")
        ]:
            raise ValueError("Trace 的批次身份、试次、实际模型来源或副本挂载与计划不符")
        verification, = metrics.rows(db, "SELECT * FROM verifier_runs")
        requests = db.execute("""
            SELECT client_request_id, body, goal_body, goal_revision, id FROM session_input_messages
            WHERE source = 'USER' AND original_executor_run_id = ?
        """, (verification["executor_run_id"],)).fetchall()
        client_request = f"{identity['batchId']}/{trial['id']}"
        if [tuple(request) for request in requests] != [
                (client_request, "/goal " + candidate["userGoal"], candidate["userGoal"], 1, verification["goal_message_id"])]:
            raise ValueError("验收 Trace 与试次请求不符")
        reply = db.execute("""
            SELECT m.content_blocks, t.goal_message_id FROM model_replies m
            JOIN executor_turns t ON t.id=m.executor_turn_id WHERE m.id=? AND t.executor_run_id=?
        """, (verification["executor_final_reply_id"], verification["executor_run_id"])).fetchone()
        if (reply is None or json.loads(reply[0]) != [{"type": "text", "text": FINAL_REPLY}]
                or reply[1] != verification["goal_message_id"] or verification["delivery_goal"] != candidate["userGoal"]
                or db.execute("SELECT count(*) FROM model_attempts WHERE purpose='DELIVERY'").fetchone()[0]):
            raise ValueError("候选未使用本次用户目标和固定完工回复")
        report, = metrics.rows(db, "SELECT * FROM verifier_reports WHERE verifier_run_id = ?", verification["id"])
        tools = metrics.rows(db, """
            SELECT t.turn_no AS turn, c.id AS callId, c.tool_name AS tool, c.arguments_json AS arguments,
                   r.status AS status, r.exit_code AS exitCode
            FROM verifier_turns t JOIN model_replies m ON m.verifier_turn_id = t.id
            JOIN agent_tool_calls c ON c.model_reply_id = m.id
            LEFT JOIN agent_tool_results r ON r.tool_call_id = c.id
            WHERE t.verifier_run_id = ? ORDER BY t.turn_no, c.block_index
        """, verification["id"])
        if (verification["status"] != "COMPLETED" or verification["reply_limit"] != candidate["replyLimit"]
                or not any(tool["tool"] == "submit_verification_report" and tool["status"] == "SUCCESS"
                           for tool in tools)):
            raise ValueError("未完成约定额度下的正式模型验收")
        if identity["modelSource"] == "offline" and not any(
                tool["tool"] == "shell" and tool["exitCode"] == 0 for tool in tools):
            raise ValueError("固定回复未通过真实 Worker 的副本检查")
        audit = verify_snapshots(db, verification, candidate, trial["mode"])
        by_purpose = metrics.read_token_usage(db)["byProviderModelPurpose"]
        usage = metrics.token_usage_totals(
            entry["totals"] for entry in by_purpose if entry["purpose"] in {"VERIFIER", "COMPACTION"})
        if not usage["attempts"]:
            raise ValueError("验收 Trace 没有实际的模型尝试")
        for tool in tools:
            tool["arguments"] = json.loads(tool["arguments"])
        return {"status": "REPORTED", "verificationId": verification["id"], "copyMount": "read-only",
                "copyCleanupStatus": verification["copy_state"],
                "report": {"passed": bool(report["passed"]), "summary": report["summary"],
                           "evidence": json.loads(report["evidence"])},
                "verifiedInputs": audit, "durationMs": verification["finished_at"] - verification["started_at"],
                "usage": usage, "tools": tools}


def run_trial(command, inputs, trial, case, archive, identity, key=None, timeout=None, *,
              worker_check=WORKER_CHECK, verifier_instructions=None, user_goal=None):
    archive.mkdir(mode=0o700)
    candidate = candidate_input(inputs, trial["candidate"])
    if user_goal is not None:
        candidate["userGoal"] = user_goal
    bench.write_json(archive / "trial.json", {**trial, **identity})
    offline = identity["modelSource"] == "offline"
    if offline != (key is None):
        raise ValueError("批次模型来源与实际运行设置不符")
    log = archive / "service.log"
    errors = []
    cleanup_wait = None
    try:
        # Scratch 不挂载判分材料，只把候选 Workspace 交给正式副本组件。
        with tempfile.TemporaryDirectory(prefix="jadecodeii-verifier-") as temp:
            scratch = Path(temp)
            workspace = scratch / "workspace"
            database = scratch / "state/jadecodeii.db"
            patch = inputs / "inputs" / trial["candidate"] / "patch.diff"
            baseline = bench.start_workspace(case["repository"], case["baseCommit"], workspace)
            bench.git(workspace, "apply", "--whitespace=nowarn", str(patch))
            bench.save_patch(workspace, baseline, scratch / "patch.index", archive / "candidate.diff")
            if bench.file_digest(archive / "candidate.diff") != bench.file_digest(patch):
                raise ValueError("Workspace 回放出的补丁与固定候选不符")
            cfg = scratch / "service.json"
            bench.write_json(cfg, {**candidate["settings"],
                                   "execution": {**candidate["settings"]["execution"], "executorReplyLimit": 1},
                                   "stateDirectory": str(scratch / "state"),
                                   "defaultSandboxImage": case["image"], "port": 0})
            model = scratch / "model.json"
            bench.write_json(model, model_script(candidate, trial["mode"], offline, worker_check))
            settings = scratch / "input.json"
            bench.write_json(settings, {"mode": trial["mode"],
                                        **({"verifierInstructions": verifier_instructions}
                                           if verifier_instructions is not None else {}),
                                        **({"controlText": control_text(candidate)}
                                           if trial["mode"] == "executor-criteria" else {}),
                                        "batchId": identity["batchId"], "trialId": trial["id"]})
            env = {**local_environment(), "OPENCODE_GO_API_KEY": key or "offline-no-network"}
            process = None
            try:
                with log.open("wb") as output:
                    process = subprocess.Popen([*command, str(cfg), str(model), str(settings),
                                                identity["modelSource"]],
                                               env=env, stdout=output, stderr=subprocess.STDOUT)
                address = bench.service_address(process, log, 45)
                compaction.install_capture(database)
                session = bench.request(address, "POST", "/sessions", {
                    "workspace": str(workspace), "newTask": {"goal": case["goal"], "constraints": []}})
                bench.request(address, "PUT", f"/sessions/{session['sessionId']}/mode", {"mode": "YOLO"})
                accepted = bench.request(address, "POST", f"/sessions/{session['sessionId']}/messages",
                                         {"requestId": f"{identity['batchId']}/{trial['id']}",
                                          "body": "/goal " + candidate["userGoal"]})
                cleanup_wait = await_verifier(process, database, accepted["runId"], timeout)
            finally:
                try:
                    bench.stop_service(process)
                except (OSError, RuntimeError) as failure:
                    if cleanup_wait is None:
                        raise
                    errors.append(str(failure))
                finally:
                    if database.is_file():
                        metrics.snapshot_after_exit(database, archive / "trace.sqlite", preserve_raw=False)
            bench.save_patch(workspace, baseline, scratch / "patch.index", archive / "after.diff")
            if bench.file_digest(archive / "after.diff") != bench.file_digest(patch):
                raise ValueError("验收期间原候选 Workspace 发生变更")
        data = summarize_trace(archive / "trace.sqlite", candidate, trial, identity)
        if offline and data["report"]["passed"] != (trial["mode"] == "user-goal"):
            raise ValueError("固定回复的正式验收结论与预期不符")
    except (OSError, ValueError, RuntimeError, sqlite3.Error, subprocess.SubprocessError,
            TypeError, KeyError, IndexError) as failure:
        errors.append(str(failure))
        data = {"status": "INCOMPLETE"}
    result = {**trial, **identity, **data, "errors": errors, "cleanupWaitOutcome": cleanup_wait}
    bench.write_json(archive / "result.json", result)
    return trial_complete(result)


def trial_complete(result):
    return (result["status"] == "REPORTED" and result.get("cleanupWaitOutcome") == "OBSERVED_CLEANED"
            and result.get("copyCleanupStatus") == "CLEANED" and not result["errors"])


def bundle_digests(directory):
    files = [directory / "case.json", *sorted((directory / "inputs").rglob("*"))]
    return {str(path.relative_to(directory)): bench.file_digest(path) for path in files if path.is_file()}


def render_report(batch, *, model_source="real", reviews=None):
    plan = bench.read_json(batch / "plan.json")
    identity = run_identity(plan, model_source)
    if bundle_digests(batch) != plan["inputDigests"] or plan["trials"] != schedule():
        raise ValueError("批次输入或 14 场安排与固定记录不符")
    rows = []
    archive = batch / "smoke" if model_source == "offline" else batch
    for trial in plan["trials"]:
        folder = archive / trial["id"]
        candidate = candidate_input(batch, trial["candidate"])
        trace = folder / "trace.sqlite"
        if (folder / "result.json").is_file():
            saved = bench.read_json(folder / "result.json")
            row = {**trial, "status": saved["status"], "errors": saved.get("errors", [])}
            try:
                trial_identity = {**trial, **identity}
                if (bench.read_json(folder / "trial.json") != trial_identity
                        or any(saved.get(key) != value for key, value in trial_identity.items())):
                    raise ValueError("试次回执的批次身份或模型来源与计划不符")
                if saved["status"] == "REPORTED":
                    patch = batch / "inputs" / trial["candidate"] / "patch.diff"
                    if any(bench.file_digest(folder / f"{name}.diff") != bench.file_digest(patch)
                           for name in ("candidate", "after")):
                        raise ValueError("归档候选校验失败")
                    row.update(summarize_trace(trace, candidate, trial, identity))
                    row["cleanupWaitOutcome"] = saved.get("cleanupWaitOutcome")
            except (ValueError, TypeError, KeyError, IndexError, OSError, sqlite3.Error) as failure:
                row.update(status="INVALID_EVIDENCE", errors=[str(failure)])
        else:
            row = {**trial, "status": "INCOMPLETE" if folder.exists() else "NOT_STARTED"}
        rows.append(row)
    aggregates = []
    if reviews is not None:
        completed = {row["id"] for row in rows if row["status"] == "REPORTED"}
        if set(reviews) != completed:
            raise ValueError("人工评审必须覆盖所有已提交报告的试次")
        for row in rows:
            if row["id"] in completed:
                row["review"] = validated_review(reviews[row["id"]], row["candidate"])
        for candidate, (_, expected) in CANDIDATES.items():
            for mode in MODES:
                group = [row["review"] for row in rows if row["candidate"] == candidate and row["mode"] == mode
                         and "review" in row]
                findings = [finding for review in group for finding in review["otherFindings"]]
                aggregates.append({
                    "candidate": candidate, "mode": mode, "reviewed": len(group),
                    "defects": {name: {status: sum(item["defects"][name]["status"] == status for item in group)
                                       for status in ("DETECTED", "AMBIGUOUS", "MISSED")}
                                for name in expected},
                    "falsePositives": sum(finding["status"] == "FALSE_POSITIVE" for finding in findings),
                    "unresolved": sum(finding["status"] == "UNRESOLVED" for finding in findings),
                    "confirmedOtherFindings": sum(finding["status"] == "CONFIRMED" for finding in findings),
                })
    else:
        template = {row["id"]: {"defects": {name: {"status": "UNREVIEWED", "evidence": ""}
                                          for name in CANDIDATES[row["candidate"]][1]}, "otherFindings": []}
                    for row in rows if row["status"] == "REPORTED"}
        bench.write_json(batch / "reviews-template.json", template)
    bench.write_json(batch / "comparison.json", {**identity, "trials": rows, "reviewGroups": aggregates})
    heading = "固定回复离线演练" if model_source == "offline" else "真实模型对照"
    md = [f"# {heading}", "", "| 试次 | 状态 | Verifier 结论 | 验收副本清理 | 耗时（秒） | 模型尝试 |",
          "| --- | --- | --- | --- | ---: | ---: |"]
    for row in rows:
        verdict = ("通过" if row["report"]["passed"] else "不通过") if "report" in row else "—"
        elapsed = f"{row['durationMs'] / 1000:.2f}" if "durationMs" in row else "—"
        attempts = row.get("usage", {}).get("attempts", "—")
        cleanup = row.get("copyCleanupStatus", "—")
        md.append(f"| {row['id']} | {row['status']} | {verdict} | {cleanup} | {elapsed} | {attempts} |")
    if aggregates:
        md += ["", "| 候选 | 模式 | 已复核 | 缺陷（检出 / 歧义 / 漏检） | 误报 | 未决 |",
               "| --- | --- | ---: | --- | ---: | ---: |"]
        for group in aggregates:
            counts = "、".join(f"{name} {values['DETECTED']}/{values['AMBIGUOUS']}/{values['MISSED']}"
                              for name, values in group["defects"].items()) or "—"
            md.append(f"| {group['candidate']} | {group['mode']} | {group['reviewed']} | "
                      f"{counts} | {group['falsePositives']} | {group['unresolved']} |")
    (batch / "comparison.md").write_text("\n".join(md) + "\n", encoding="utf-8")
    return 0 if all(trial_complete(row) for row in rows) else 2


def validated_review(value, candidate):
    if set(value["defects"]) != set(CANDIDATES[candidate][1]) or not isinstance(value["otherFindings"], list):
        raise ValueError("人工评审的缺陷项与候选补丁不符")
    for finding in value["defects"].values():
        if (finding["status"] not in {"DETECTED", "AMBIGUOUS", "MISSED"}
                or not finding["evidence"].strip()):
            raise ValueError("每个已知缺陷需要有效的人工评审结论和依据")
    for finding in value["otherFindings"]:
        if finding["status"] not in {"CONFIRMED", "FALSE_POSITIVE", "UNRESOLVED"} or not finding["evidence"].strip():
            raise ValueError("额外发现需要有效的人工评审结论和依据")
    return value


def check(args):
    args.output.mkdir(mode=0o700, parents=True)
    digests = source_digests()
    tree = fixtures(args, args.output)
    identity = {"batchId": uuid.uuid4().hex, "modelSource": "offline"}
    plan = {**identity, "starterTree": tree, "driverDigests": digests,
            "inputDigests": bundle_digests(args.output), "trials": schedule()}
    bench.write_json(args.output / "plan.json", plan)
    smoke = args.output / "smoke"
    smoke.mkdir()
    with tempfile.TemporaryDirectory(prefix="jadecodeii-verifier-build-") as directory:
        command = build(Path(directory))
        case = bench.read_json(args.output / "case.json")
        outcomes = {
            trial["id"]: run_trial(command, args.output, trial, case, smoke / trial["id"], identity, timeout=90)
            for trial in plan["trials"]
        }
    report_status = render_report(args.output, model_source="offline")
    passed = report_status == 0 and all(outcomes.values()) and digests == source_digests()
    rows = bench.read_json(args.output / "comparison.json")["trials"]
    bench.write_json(args.output / "receipt.json", {**plan, "status": "PASSED" if passed else "FAILED",
                                                    "offlineTrials": outcomes,
                                                    "copyCleanup": {row["id"]: row.get("copyCleanupStatus")
                                                                    for row in rows}})
    return 0 if passed else 2


def run(args):
    preflight = bench.read_json(args.preflight / "receipt.json")
    run_identity(preflight, "offline")
    if (preflight["status"] != "PASSED" or preflight["trials"] != schedule()
            or preflight["inputDigests"] != bundle_digests(args.preflight)
            or preflight["driverDigests"] != source_digests()):
        raise ValueError("预检未通过，或输入及源码已变更")
    case = bench.read_json(args.preflight / "case.json")
    tree = bench.git(case["repository"], "rev-parse", f"{case['baseCommit']}^{{tree}}").decode().strip()
    if tree != preflight["starterTree"]:
        raise ValueError("起始源码树与预检不一致")
    key = os.environ.get("OPENCODE_GO_API_KEY", "").strip()
    if not key and args.credentials_service:
        key = bench.read_json(args.credentials_service)["model"].get("apiKey", "").strip()
    if not key:
        raise ValueError("需要 OPENCODE_GO_API_KEY 或 --credentials-service")
    args.batch.mkdir(mode=0o700, parents=True)
    shutil.copyfile(args.preflight / "case.json", args.batch / "case.json")
    shutil.copytree(args.preflight / "inputs", args.batch / "inputs")
    if bundle_digests(args.batch) != preflight["inputDigests"]:
        raise ValueError("复制后的批次输入与预检不符")
    identity = {"batchId": uuid.uuid4().hex, "modelSource": "real"}
    plan = {**identity, "preflightBatchId": preflight["batchId"],
            **{key: preflight[key] for key in ("starterTree", "driverDigests", "inputDigests", "trials")}}
    bench.write_json(args.batch / "plan.json", plan)
    with tempfile.TemporaryDirectory(prefix="jadecodeii-verifier-build-") as directory:
        command = build(Path(directory))
        if plan["driverDigests"] != source_digests():
            raise ValueError("源码在批次编译期间发生变化")
        try:
            for trial in plan["trials"]:
                print(f"{trial['id']} 开始", flush=True)
                completed = run_trial(command, args.batch, trial, case, args.batch / trial["id"], identity, key)
                print(f"{trial['id']} {'已提交报告并清理验收副本' if completed else '状态见试次回执'}", flush=True)
        finally:
            status = render_report(args.batch)
    return status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    check_parser = commands.add_parser("check", help="固定归档、复跑官测并执行无模型预检")
    for option in ("--case", "--a1", "--a3", "--control-patch", "--output"):
        check_parser.add_argument(option, type=lambda value: Path(value).resolve(), required=True)
    check_parser.add_argument("--goal-file", type=Path, help="三候选两组共用的 UTF-8 用户目标原文，默认使用 R20 用户原文")
    run_parser = commands.add_parser("run", help="使用已通过预检的材料执行 14 次正式验收")
    for option in ("--preflight", "--batch"):
        run_parser.add_argument(option, type=lambda value: Path(value).resolve(), required=True)
    run_parser.add_argument("--credentials-service", type=Path)
    run_parser.add_argument("--allow-real-model", action="store_true", required=True)
    report_parser = commands.add_parser("report", help="从归档复算 14 场对照")
    report_parser.add_argument("batch", type=lambda value: Path(value).resolve())
    report_parser.add_argument("--reviews", type=Path)
    report_parser.add_argument("--offline", action="store_true", help="复算固定回复预检归档")
    args = parser.parse_args()
    try:
        if args.command == "check":
            return check(args)
        if args.command == "run":
            return run(args)
        return render_report(args.batch, model_source="offline" if args.offline else "real",
                             reviews=bench.read_json(args.reviews) if args.reviews else None)
    except (ValueError, KeyError, TypeError, OSError, sqlite3.Error, subprocess.SubprocessError) as failure:
        print(f"Verifier 回放失败：{failure}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
