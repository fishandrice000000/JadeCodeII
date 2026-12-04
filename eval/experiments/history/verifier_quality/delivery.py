#!/usr/bin/env python3
"""从首次完工断点分叉，按相同预算比较直接交付、两版验收和原 Executor 自查。"""
import argparse
from contextlib import closing, contextmanager
import json
import os
from pathlib import Path
import shutil
import sqlite3
import statistics
import subprocess
import sys
import tempfile
import time
import uuid

import fixed
from fixtures import BASE_PROMPT, EVAL, SEEDS, bench, replay, require, sha
from scoring import grade_patch, transitions

sys.path.insert(0, str(EVAL / "cases/inventory-replay"))
from handoff_store import candidate_patch, dispose_scratch

JAVA = tuple(EVAL / "java" / f for f in ("VerificationDeliveryMain.java", "VerificationStudyBudget.java",
                                        "BenchmarkCandidateDigest.java")) + (
    bench.ROOT / "src/test/java/com/jadecode/app/InventoryHandoffService.java",
    bench.ROOT / "src/test/java/com/jadecode/acceptance/RegisteredResourceCleanup.java")
ARMS = ("direct", "baseline", "revised", "self")
SELF = ("请自行检查刚才的交付，可保留现有代码或完成一轮修复并复核，再给出完工答复。"
        "按当前 /goal 的原文或由它推出的行为核对。每项修改都要有可复查的观察，并说明实际行为怎样违背要求。"
        "多种实现均满足目标时可记录未指定的选择。明确要求仍缺证据时继续检查。")
LIMIT = {"sqlite": 3600, "csv": 1200}
TOKENS = ("input_tokens", "cache_read_tokens", "cache_write_tokens", "output_tokens")


def code_digests():
    files = (*JAVA, Path(__file__), EVAL / "cases/inventory-replay/handoff_store.py")
    return {**fixed.driver_digests(), **{str(p.relative_to(bench.ROOT)): bench.file_digest(p) for p in files}}


def fixed_script(name, arm, run, turn, *, reject_repair=False):
    """固定模型用真实工具制造一项修复及一项回归，校准配对计分。"""
    family = name.split("-")[0]
    work = f"mr-{run}-t"
    first = f"vr-verification-reply-{run}-t{turn}-t"
    requests = {}
    final = replay.script_reply({"type": "text", "text": "已完成本次工作。"})
    passed = replay.script_tool("submit_verification_report", passed=True, summary="检查完成", evidence=["已检查候选。"])
    reject = replay.script_tool("submit_verification_report", passed=False, summary="固定退回", evidence=["固定模型校准返修路径。"])
    read = replay.script_tool("read_file", path=fixed.ENTRY[family], limit=8)
    if arm == "capture":
        for i in range(1, int(run.split("-")[1])):
            requests[f"mr-run-{i}-t1"] = final
            requests[f"vr-verification-reply-run-{i}-t1-t1"] = passed
        requests[work + "1"], requests[work + "2"] = read, final
    else:
        repair = family == "sqlite" or arm == "baseline"
        if family == "sqlite":
            old = '        cursor.execute("DROP TABLE %s" % quote_identifier(table))'
            new = ('        for (child,) in cursor.execute("SELECT name FROM sqlite_schema WHERE type=\'table\'").fetchall():\n'
                   '            for fk in cursor.execute("PRAGMA foreign_key_list(%s)" % quote_identifier(child)):\n'
                   '                if fk[2].lower() == table.lower() and child.lower() != table.lower():\n'
                   '                    raise operation_error("foreign key still references " + table)\n' + old)
        else:
            old = 'open("w", encoding="utf-8-sig", newline="")'
            new = 'open("w", encoding="utf-8", newline="")'
        edit = replay.script_tool("edit_file", path=fixed.ENTRY[family], edits=[{"oldText": old, "newText": new}])
        if arm != "self":
            requests[first + "1"] = replay.script_tool("shell", command=f"test -f {fixed.ENTRY[family]}")
            requests[first + "2"] = reject if repair else passed
        sequence = [read, *([edit] if repair else []), final]
        for i, response in enumerate(sequence, turn + 1):
            requests[work + str(i)] = response
        last = f"vr-verification-reply-{run}-t{turn + len(sequence)}-t"
        requests[last + "1"] = reject if reject_repair else passed
    for i in range(1, 30):
        requests[f"task-rollout-{i}"] = replay.script_tool("record_task_memory", items=[])
    return {"requests": requests, "curator": [{"taskId": "task-1", "turn": 1, "attempts": final}]}


def cutoff_state(db, run):
    row = db.execute("""SELECT e.session_id,e.status,e.phase,m.id,m.content_blocks,t.turn_no,m.committed_at,
        t.goal_message_id,s.goal_body FROM executor_runs e JOIN executor_turns t ON t.executor_run_id=e.id
        JOIN model_replies m ON m.executor_turn_id=t.id JOIN session_input_messages s ON s.id=t.goal_message_id
        WHERE e.id=? ORDER BY t.turn_no DESC LIMIT 1""", (run,)).fetchone()
    require(row and row["phase"] == "WORK" and row["status"] == "RUNNING", "断点没有停在原 Run 工作阶段")
    require(not db.execute("SELECT 1 FROM agent_tool_calls WHERE model_reply_id=?", (row["id"],)).fetchone(),
            "断点回复仍带工具调用")
    require(not db.execute("SELECT 1 FROM verifier_runs WHERE executor_run_id=?", (run,)).fetchone(),
            "断点已经包含本候选的验收")
    require(not db.execute("SELECT 1 FROM session_input_messages WHERE original_executor_run_id=? "
                           "AND included_executor_turn_id IS NULL", (run,)).fetchone(), "完工时尚有待处理消息")
    version, = db.execute("SELECT current_version FROM tasks WHERE id=(SELECT task_id FROM sessions WHERE id=?)",
                          (row["session_id"],)).fetchone()
    return {"run": run, "turn": row["turn_no"], "reply": row["id"], "replySha256": sha(row["content_blocks"]),
            "goalMessage": row["goal_message_id"], "goalSha256": sha(row["goal_body"]), "taskVersion": version,
            "committedMs": row["committed_at"]}


def tree_digest(command, tree):
    return subprocess.check_output([*command[:-1], "BenchmarkCandidateDigest", tree], text=True,
                                   env=bench.observation.local_environment(), timeout=90).strip()


@contextmanager
def process(command, scratch, house, source, settings, control):
    house.mkdir(exist_ok=True)
    cfg = house / "service.json"
    bench.write_json(cfg, {**settings, "stateDirectory": str(scratch / "state"), "port": 0})
    private = house / "control.json"
    bench.write_json(private, {**control, "modelSource": source})
    env = bench.observation.local_environment()
    env["OPENCODE_GO_API_KEY"] = os.environ["OPENCODE_GO_API_KEY"] if source == "real" else "offline-no-network"
    log = house / "service.log"
    with log.open("wb") as out:
        proc = subprocess.Popen([*command, str(cfg), str(private)], stdout=out, stderr=subprocess.STDOUT, env=env)
        try:
            yield proc, log
        finally:
            try:
                if proc.poll() is None:
                    bench.stop_service(proc)
            finally:
                database = scratch / "state/jadecodeii.db"
                if database.is_file():
                    subprocess.run([*command[:-1], "com.jadecode.acceptance.RegisteredResourceCleanup", database],
                                   env=bench.observation.local_environment(), stdout=out, stderr=subprocess.STDOUT,
                                   timeout=90, check=True)


def capture(command, fixed_batch, name, scratch, house, source, settings, case, control):
    workspace, dbfile = scratch / "workspace", scratch / "state/jadecodeii.db"
    bench.start_workspace(case["repository"], case["baseCommit"], workspace)
    # 离线演练沿用已知候选校准计分。正式采样从干净起始提交按原用户消息工作一次。
    if source == "offline":
        bench.git(workspace, "apply", "--binary", str(fixed_batch / "inputs" / name / "patch.diff"))
    run = control["run"]
    target = int(run.split("-")[1])
    with process(command, scratch, house, source, settings, control) as (proc, log):
        address = bench.service_address(proc, log, 60)
        task = None
        number = 0
        for prompts in case["sessions"]:
            session = bench.request(address, "POST", "/sessions", {"workspace": str(workspace), **(
                {"existingTaskId": task} if task else {"newTask": {"goal": case["goal"], "constraints": case.get("constraints", [])}})})
            sid, task = session["sessionId"], session["taskId"]
            bench.request(address, "PUT", f"/sessions/{sid}/mode", {"mode": "YOLO"})
            for prompt in prompts:
                number += 1
                body = "/goal " + prompt if number in case["goalRuns"] else prompt
                accepted = bench.request(address, "POST", f"/sessions/{sid}/messages",
                                         {"requestId": f"{control['trial']}/{number}", "body": body})
                if number == target:
                    require(accepted["runId"] == run, "首次候选的 Run 顺序与原题不符")
                    try:
                        state = bench.await_run(proc, address, run, 7200)
                    except bench.ServiceExited:
                        require(proc.returncode == 42, f"首次完工前退出 {proc.returncode}")
                    else:
                        raise ValueError(f"原 Run 在封存断点前结束 {state['status']} {state.get('statusReason')}")
                    break
                state = bench.await_run(proc, address, accepted["runId"], 7200)
                require(state["status"] == "COMPLETED", f"重录前序 Run 失败 {number} {state}")
            if number == target:
                break
    state_db = house / "state.sqlite"
    bench.metrics.snapshot_after_exit(dbfile, state_db, preserve_raw=False)
    with closing(bench.metrics.open_trace(state_db)) as db:
        receipt = cutoff_state(db, run)
        require(receipt["goalSha256"] == sha(replay.candidate_input(fixed_batch, name)["userGoal"]),
                "重录首次完工的目标与原题不符")
        usage = db.execute("""SELECT count(*) AS attempts, count(*)-count(input_tokens+cache_read_tokens+
            cache_write_tokens+output_tokens) AS missingUsage, sum(input_tokens) AS input_tokens,
            sum(cache_read_tokens) AS cache_read_tokens,sum(cache_write_tokens) AS cache_write_tokens,
            sum(output_tokens) AS output_tokens FROM model_attempts LEFT JOIN model_attempt_usage USING(attempt_id)""").fetchone()
        receipt["sharedUsage"] = dict(usage)
    frozen_tree = house / "workspace"
    shutil.copytree(workspace, frozen_tree, symlinks=True)
    digest = tree_digest(command, frozen_tree)
    require(digest == tree_digest(command, workspace), "首次候选副本与工作区不符")
    candidate_patch(case, frozen_tree, house / "first.diff")
    receipt.update(treeSha256=digest, databaseSha256=bench.file_digest(state_db),
                   patchSha256=bench.file_digest(house / "first.diff"), modelSource=source,
                   origin="recorded" if source == "real" else "scripted-archive-patch")
    bench.write_json(house / "cutoff.json", receipt)
    return receipt


def restore(command, scratch, capture_dir, cutoff):
    tree, database = scratch / "workspace", scratch / "state/jadecodeii.db"
    database.parent.mkdir()
    require(bench.file_digest(capture_dir / "state.sqlite") == cutoff["databaseSha256"], "首次断点被修改")
    shutil.copyfile(capture_dir / "state.sqlite", database)
    shutil.copytree(capture_dir / "workspace", tree, symlinks=True)
    require(tree_digest(command, tree) == cutoff["treeSha256"], "派生工作区与首次候选不符")
    with closing(sqlite3.connect(database)) as db, db:
        db.row_factory = sqlite3.Row
        require(all(cutoff[k] == v for k, v in cutoff_state(db, cutoff["run"]).items()), "派生历史与断点不符")
        # 每个分支有独立的供应商会话。保留历史输入中已记录的旧会话标识。
        db.execute("UPDATE service_state SET database_id=?", (str(uuid.uuid4()),))
        require(not db.execute("PRAGMA foreign_key_check").fetchall(), "派生状态库外键异常")
    return database


def observe(proc, dbfile, run, arm, deadline):
    while True:
        with closing(bench.metrics.open_trace(dbfile)) as db:
            state = db.execute("SELECT status,status_reason,finished_at FROM executor_runs WHERE id=?", (run,)).fetchone()
            if db.execute("SELECT 1 FROM sqlite_master WHERE name='quality_sends'").fetchone():
                denied = db.execute("""SELECT q.state,q.decided_at FROM quality_sends q JOIN model_attempts a USING(attempt_id)
                    WHERE q.state IN ('COST_LIMIT','TIME_LIMIT') AND a.purpose IN ('EXECUTOR','VERIFIER','COMPACTION','DELIVERY')
                    ORDER BY q.decided_at LIMIT 1""").fetchone()
                if denied:
                    return denied[0]
            if state[0] == "COMPLETED":
                require(arm != "self", "自查意外经过正式完成判定")
                return "DELIVERED" if state[2] <= deadline else "TIME_LIMIT"
            if state[0] == "ABORTED":
                return "ABORTED" if state[2] <= deadline else "TIME_LIMIT"
        rc = proc.poll()
        if rc == 42 and arm == "self":
            with closing(bench.metrics.open_trace(dbfile)) as db:
                ended = cutoff_state(db, run)["committedMs"]
            return "DELIVERED" if ended <= deadline else "TIME_LIMIT"
        if rc == 43 and arm in ("baseline", "revised"):
            return "REPAIR_LIMIT"
        if rc is not None:
            raise RuntimeError(f"分支服务在交付前退出 {rc}")
        if bench.observation.now_ms() >= deadline:
            return "TIME_LIMIT"
        time.sleep(.08)


def budget_receipt(db, rates):
    sends = [dict(r) for r in db.execute("""SELECT q.*,a.purpose,u.input_tokens,u.cache_read_tokens,
        u.cache_write_tokens,u.output_tokens FROM quality_sends q JOIN model_attempts a
        USING(attempt_id) LEFT JOIN model_attempt_usage u USING(attempt_id)
        ORDER BY a.started_at,a.attempt_id""")]
    require(len(sends) == db.execute("SELECT count(*) FROM quality_sends").fetchone()[0],
            "发送回执与服务尝试归属不符")
    require(not any(r["state"] == "OVER_RESERVATION" for r in sends), "实际用量超出预留，需复核预算")
    sent = [r for r in sends if r["state"] in ("SENT", "MEASURED", "MISSING_USAGE")]
    for r in sent:
        if r["state"] == "MEASURED":
            require(all(r[k] is not None for k in TOKENS) and
                    r["charged"] == sum(r[k]*weight for k, weight in zip(TOKENS, rates)), "用量权重与实际回执不符")
    return {"attempts": len(sent), "retries": sum(r["attempt"] > 1 for r in sent),
            "charged": sum(r["reserved"] if r["state"] == "SENT" else r["charged"] for r in sent),
            "missingUsage": sum(r["state"] != "MEASURED" for r in sent),
            "denied": [r["state"] for r in sends if r["state"] in ("TIME_LIMIT", "COST_LIMIT")],
            "tokens": {k: sum(r[k] or 0 for r in sent) for k in TOKENS}}


def audit_outcome(db, cutoff, arm, outcome, role, deadline):
    run = cutoff["run"]
    verdicts = list(db.execute("""SELECT r.passed,r.committed_at FROM verifier_reports r JOIN verifier_runs v
        ON r.verifier_run_id=v.id WHERE v.executor_run_id=? ORDER BY v.created_order""", (run,)))
    reports = [bool(r[0]) for r in verdicts]
    state, reason, end = db.execute("SELECT status,status_reason,finished_at FROM executor_runs WHERE id=?", (run,)).fetchone()
    require(outcome in ("DELIVERED", "ABORTED", "REPAIR_LIMIT", "COST_LIMIT", "TIME_LIMIT")
            and len(reports) <= 2, "未知终态或产生多轮返修")
    if outcome == "ABORTED":
        require(state == "ABORTED", "未交付原因与 Run 终态不一致")
    if outcome == "REPAIR_LIMIT":
        require(reports == [False, False], "没有两份退回报告")
        end = verdicts[-1][1]
        require(not db.execute("SELECT 1 FROM model_attempts WHERE purpose='EXECUTOR' AND started_at>=?", (end,)).fetchone(),
                "二次退回后仍向 Executor 发送了请求")
    if outcome == "COST_LIMIT":
        end, = db.execute("""SELECT min(q.decided_at) FROM quality_sends q JOIN model_attempts a USING(attempt_id) WHERE
            q.state='COST_LIMIT' AND a.purpose IN ('EXECUTOR','VERIFIER','COMPACTION','DELIVERY')""").fetchone()
        require(end is not None, "预算用尽缺少前台发送拒绝回执")
    if outcome == "TIME_LIMIT":
        end = deadline
    if arm == "self":
        require(not db.execute("SELECT 1 FROM verifier_runs WHERE executor_run_id=?", (run,)).fetchone(),
                "自查分支产生独立验收")
        if outcome == "DELIVERED":
            info = cutoff_state(db, run)
            end = info["committedMs"]
            require(info["turn"] > cutoff["turn"] and info["goalMessage"] == cutoff["goalMessage"]
                    and db.execute("""SELECT 1 FROM session_input_messages WHERE body=? AND source='HARNESS'
                        AND original_executor_run_id=? AND included_executor_turn_id IS NOT NULL""", (SELF, run)).fetchone(),
                    "原 Executor 尚未消费自查消息并再次完工")
    else:
        if outcome == "DELIVERED":
            require(state == "COMPLETED" and reports in ([True], [False, True]), "交付缺少有效通过报告")
        for row in db.execute("""SELECT t.input_snapshot FROM verifier_turns t JOIN verifier_runs v
                ON t.verifier_run_id=v.id WHERE v.executor_run_id=?""", (run,)):
            inp = json.loads(row[0])
            require(inp["systemInstructions"] == role and sha(inp["messages"][0]["content"][0]["text"]) ==
                    cutoff["goalSha256"], "返修验收使用了其他目标或角色指令")
    require(end is not None and (outcome != "DELIVERED" or end <= deadline), "交付时间超限或缺少终态时刻")
    return reports, reason, end


def run_branch(command, scratch, seed, arm, house, source, settings, case, control, cutoff, capture_dir, grade_dir):
    if arm == "direct":
        shutil.copyfile(capture_dir / "first.diff", house / "final.diff")
        return {"status": "DELIVERED", "elapsedMs": 0, "patch": cutoff["patchSha256"],
                "usage": {"attempts": 0, "retries": 0, "charged": 0, "missingUsage": 0, "denied": [],
                          "tokens": dict.fromkeys(TOKENS, 0)}}
    dbfile = restore(command, scratch, capture_dir, cutoff)
    family = seed.split("-")[0]
    started = bench.observation.now_ms()
    deadline = started + LIMIT[family] * 1000
    with process(command, scratch, house, source, settings, {**control, "deadlineMs": deadline}) as (proc, log):
        outcome = observe(proc, dbfile, cutoff["run"], arm, deadline)
    trace = house / "trace.sqlite"
    bench.metrics.snapshot_after_exit(dbfile, trace, preserve_raw=False)
    with closing(bench.metrics.open_trace(trace)) as db:
        identity, = db.execute("SELECT arm,source FROM quality_launches WHERE trial=?", (control["trial"],)).fetchall()
        require(tuple(identity) == (arm, source), "派生服务身份不符")
        usage = budget_receipt(db, control["rates"])
        require(usage["charged"] <= control["budget"], "分支超过冻结的模型预算")
        role = control.get("baselineInstructions", fixed.current_role())
        reports, reason, ended = audit_outcome(db, cutoff, arm, outcome, role, deadline)
    result = {"status": outcome, "runStatusReason": reason, "elapsedMs": max(0, ended-started),
              "usage": usage, "reports": reports, "patch": None}
    if outcome == "DELIVERED":
        candidate_patch(case, scratch / "workspace", house / "final.diff")
        result["patch"] = bench.file_digest(house / "final.diff")
        if not (grade_dir / result["patch"]).exists():
            grade_patch(case, family, house / "final.diff", grade_dir / result["patch"])
    return result


def seed_trial(command, batch, materials, name, plan):
    source = plan["modelSource"]
    family = name.split("-")[0]
    house = batch / name
    house.mkdir()
    initial = house / "capture"
    initial.mkdir()
    grades = house / "grades"
    grades.mkdir()
    case = bench.read_json(materials / "inputs" / name / "case.json")
    candidate = replay.candidate_input(materials, name)
    settings = {**candidate["settings"], "defaultSandboxImage": case["image"]}
    run = "run-12" if family == "sqlite" else "run-6"
    scratch = Path(tempfile.mkdtemp(prefix="jadecodeii-benchmark-"))
    base = {"run": run, "emptyMemory": name == "csv-b-first", "rates": plan["rates"],
            "budget": plan["budgets"][name], "inputLimit": settings["execution"]["inputWindowTokens"],
            "backgroundLimit": max(settings["execution"]["inputWindowTokens"],
                                   settings["taskMaintenance"].get("curationInputWindowTokens", 348651))}
    baseline = (materials / "baseline.txt").read_text()

    def config(arm, directory, turn, *, reject_repair=False):
        ctl = {**base, "arm": arm, "trial": f"{plan['batchId']}/{name}/{arm}"}
        if arm in ("capture", "baseline"):
            ctl["baselineInstructions"] = baseline
        if arm == "self":
            ctl["selfRequest"] = SELF
        if source == "offline":
            path = directory / "script.json"
            # 所有控件和脚本都在宿主侧，只有候选工作区挂入模型可操作的容器。
            bench.write_json(path, fixed_script(name, arm, run, turn, reject_repair=reject_repair))
            ctl["script"] = str(path)
        return ctl

    try:
        cutoff = capture(command, materials, name, scratch, initial, source, settings, case, config("capture", initial, 2))
        expected = plan["sources"][name]["patchSha256"]
        if source == "offline":
            require(cutoff["patchSha256"] == expected, "固定模型首候选没有重建预期补丁")
        grade_patch(case, family, initial / "first.diff", grades / cutoff["patchSha256"])
        dispose_scratch(scratch, case["image"])
        for arm in plan["order"][name]:
            directory = house / arm
            directory.mkdir()
            scratch.mkdir()
            result = run_branch(command, scratch, name, arm, directory, source, settings, case,
                                config(arm, directory, cutoff["turn"]), cutoff, initial, grades)
            result.update(modelSource=source, cutoffSha256=bench.file_digest(initial / "cutoff.json"))
            bench.write_json(directory / "result.json", result)
            dispose_scratch(scratch, case["image"])
        if source == "offline" and name == "csv-first":
            # 另用同一个真正可交付的候选校准未交付计分，独立保留在主对照之外。
            for label in ("COST_LIMIT", "REPAIR_LIMIT"):
                directory = house / "controls" / label
                directory.mkdir(parents=True)
                ctl = config("baseline", directory, cutoff["turn"], reject_repair=label == "REPAIR_LIMIT")
                if label == "COST_LIMIT":
                    ctl["budget"] = 0
                scratch.mkdir()
                control_result = run_branch(command, scratch, name, "baseline", directory, source, settings, case,
                                            ctl, cutoff, initial, grades)
                require(control_result["status"] == label and control_result["patch"] is None, "未交付反例失效")
                if label == "COST_LIMIT":
                    require(control_result["usage"]["attempts"] == 0, "额度为零时仍然发送了请求")
                bench.write_json(directory / "result.json", control_result)
                dispose_scratch(scratch, case["image"])
    finally:
        if scratch.exists():
            dispose_scratch(scratch, case["image"])


def report(batch, *, regrade=False):
    plan = bench.read_json(batch / "plan.json")
    materials = Path(plan["materials"])
    require(fixed.tree_hashes(materials / "inputs") == plan["inputs"], "判分配置或首次候选材料发生变化")
    roles = {arm: (materials / f"{arm}.txt").read_text() for arm in ("baseline", "revised")}
    require(plan["roles"] == {k: sha(v) for k, v in roles.items()}, "分支角色指令与冻结版本不同")
    rows, totals = [], {}
    for name in SEEDS:
        house = batch / name
        cutoff = bench.read_json(house / "capture/cutoff.json")
        cutoff_sha = bench.file_digest(house / "capture/cutoff.json")
        require(cutoff["modelSource"] == plan["modelSource"]
                and bench.file_digest(house / "capture/state.sqlite") == cutoff["databaseSha256"]
                and bench.file_digest(house / "capture/first.diff") == cutoff["patchSha256"], "首次断点证据不符")
        first = bench.read_json(house / "grades" / cutoff["patchSha256"] / "behaviors.json")
        require(first["patchSha256"] == cutoff["patchSha256"], "首次判分归属不符")
        checked = set()
        for arm in ARMS:
            directory = house / arm
            row = bench.read_json(directory / "result.json")
            require(row["modelSource"] == plan["modelSource"] and row["cutoffSha256"] == cutoff_sha,
                    "分支与冻结断点或模型来源不符")
            if arm == "direct":
                require(row["patch"] == cutoff["patchSha256"] and row["elapsedMs"] == row["usage"]["attempts"] == 0,
                        "直接交付发生额外操作")
            else:
                ctl = bench.read_json(directory / "control.json")
                require(ctl["rates"] == plan["rates"] and ctl["budget"] == plan["budgets"][name]
                        and ctl["arm"] == arm and ctl["run"] == cutoff["run"] and ctl["modelSource"] == plan["modelSource"]
                        and row["usage"]["charged"] <= ctl["budget"], "分支预算、模型来源或目标 Run 不符")
                with closing(bench.metrics.open_trace(directory / "trace.sqlite")) as db:
                    launch = [tuple(r) for r in db.execute("SELECT arm,source FROM quality_launches WHERE trial=?",
                                                           (f"{plan['batchId']}/{name}/{arm}",))]
                    require(launch == [(arm, plan["modelSource"])] and budget_receipt(db, plan["rates"]) == row["usage"],
                            "分支运行身份或用量不符")
                    reports, reason, end = audit_outcome(db, cutoff, arm, row["status"], roles.get(arm), ctl["deadlineMs"])
                    start = ctl["deadlineMs"] - 1000 * plan["wallSeconds"][name.split("-")[0]]
                    require(reports == row["reports"] and reason == row["runStatusReason"]
                            and end-start == row["elapsedMs"], "报告、耗时或交付记录与原 Run 不符")
            final = None
            require((row["patch"] is not None) == (row["status"] == "DELIVERED"), "交付状态与候选补丁不符")
            if row["patch"] is not None:
                patch = directory / "final.diff"
                digest = bench.file_digest(patch)
                grade = bench.read_json(house / "grades" / digest / "behaviors.json")
                require(grade["patchSha256"] == row["patch"] == digest, "最终判分对应另一份补丁")
                final = grade["checks"]
                if regrade and digest not in checked:
                    with tempfile.TemporaryDirectory() as tmp:
                        case = bench.read_json(materials / "inputs" / name / "case.json")
                        require(grade_patch(case, name.split("-")[0], patch, Path(tmp) / "grade") == grade,
                                f"{name} 的独立复判与归档不符")
                    checked.add(digest)
            detail = transitions(first["checks"], final)
            rows.append({"seed": name, "arm": arm, **detail, **row})
    for arm in ARMS:
        group = [row for row in rows if row["arm"] == arm]
        total = {k: sum(row[k] for row in group) for k in ("N", "initialPassed", "F", "B", "U", "undelivered")}
        total.update(netPercentagePoints=100*(total["F"]-total["B"]-total["U"])/total["N"],
                     deliveredPassed=total["initialPassed"]+total["F"]-total["B"]-total["U"],
                     medianExtraMs=statistics.median(row["elapsedMs"] for row in group),
                     **{k: sum(row["usage"][k] for row in group) for k in ("charged", "attempts", "retries", "missingUsage")},
                     tokens={k: sum(row["usage"]["tokens"][k] for row in group) for k in TOKENS})
        totals[arm] = total
    gain = totals["revised"]["netPercentagePoints"] - totals["self"]["netPercentagePoints"]
    result = {"modelSource": plan["modelSource"], "totals": totals, "paired": rows, "revisedMinusSelfPoints": gain}
    if plan["modelSource"] == "offline":
        expected = {"direct": (0, 0), "baseline": (1, 2), "revised": (1, 0), "self": (1, 0)}
        for arm, (f, b) in expected.items():
            total = totals[arm]
            require((total["N"], total["F"], total["B"], total["U"], total["undelivered"]) == (44, f, b, 0, 0),
                    f"{arm} 固定回复的计分与预设转换不一致 {total}")
        controls = {}
        cutoff = bench.read_json(batch / "csv-first/capture/cutoff.json")
        first = bench.read_json(batch / "csv-first/grades" / cutoff["patchSha256"] / "behaviors.json")["checks"]
        for label in ("COST_LIMIT", "REPAIR_LIMIT"):
            path = batch / "csv-first/controls" / label
            ctl, row = bench.read_json(path / "control.json"), bench.read_json(path / "result.json")
            with closing(bench.metrics.open_trace(path / "trace.sqlite")) as db:
                reports, _, _ = audit_outcome(db, cutoff, "baseline", label, roles["baseline"], ctl["deadlineMs"])
                usage = budget_receipt(db, plan["rates"])
            require(row["status"] == label and row["patch"] is None and reports == row["reports"] and usage == row["usage"],
                    "未交付反例回执不符")
            require(label != "COST_LIMIT" or ctl["budget"] == usage["attempts"] == 0, "零预算反例产生了发送")
            controls[label] = transitions(first, None)
        result["undeliveredControls"] = controls
    bench.write_json(batch / "delivery-report.json", result)
    return result


def parse_rates(raw):
    values = [int(v) for v in raw.split(",")]
    if len(values) != 4 or any(v < 0 or v > 1_000_000 for v in values) or not values[3] or not max(values[:3]):
        raise argparse.ArgumentTypeError("需指定四个非负整数权重，输入和输出两侧均需计额")
    return values


def execute(batch, materials, preflight, rates):
    source = "real" if preflight else "offline"
    if preflight:
        prior = bench.read_json(preflight / "plan.json")
        require(prior["modelSource"] == "offline" and code_digests() == prior["driver"], "需要当前实现的四组离线预检")
        report(preflight)
        materials = Path(prior["materials"])
        rates = prior["rates"]
        require(os.environ.get("OPENCODE_GO_API_KEY"), "真实试验需要 OPENCODE_GO_API_KEY")
    check = fixed.summarize(materials)
    frozen = bench.read_json(materials / "plan.json")
    require(check["modelSource"] == "offline" and frozen["driver"] == fixed.driver_digests()
            and frozen["roles"]["revised"] == sha(fixed.current_role())
            and frozen["roles"]["baseline"] == BASE_PROMPT, "需要两版角色的固定补丁预检")
    batch.mkdir(mode=0o700, parents=True)
    budgets = {n: sum(t*w for t, w in zip(frozen["sources"][n]["historicalTokens"], rates))*5//4 for n in SEEDS}
    order = {name: ["direct", *arms] for name, arms in zip(SEEDS, (
        ("baseline", "revised", "self"), ("revised", "self", "baseline"), ("self", "baseline", "revised")))}
    plan = {"batchId": uuid.uuid4().hex, "modelSource": source, "materials": str(materials), "inputs": frozen["inputs"],
            "roles": frozen["roles"],
            "driver": code_digests(), "rates": rates, "budgets": budgets, "sources": frozen["sources"], "order": order,
            "wallSeconds": LIMIT}
    if preflight:
        require(all(prior[k] == plan[k] for k in ("inputs", "roles", "sources", "rates", "budgets", "order", "wallSeconds")),
                "正式对照配置与离线预检不同")
    bench.write_json(batch / "plan.json", plan)
    with tempfile.TemporaryDirectory() as tmp:
        shared = replay.build(Path(tmp), extra_sources=JAVA)
        command = [*shared[:-1], "com.jadecode.app.VerificationDeliveryMain"]
        for seed in SEEDS:
            seed_trial(command, batch, materials, seed, plan)
    return report(batch)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    check = sub.add_parser("check")
    check.add_argument("batch", type=Path)
    check.add_argument("--fixed", type=Path, required=True)
    check.add_argument("--rates", type=parse_rates, default=parse_rates("1,1,1,1"))
    run = sub.add_parser("run")
    run.add_argument("batch", type=Path)
    run.add_argument("--preflight", type=Path, required=True)
    run.add_argument("--allow-real-model", action="store_true", required=True)
    view = sub.add_parser("report")
    view.add_argument("batch", type=Path)
    view.add_argument("--regrade", action="store_true")
    args = cli.parse_args()
    batch = args.batch.resolve()
    if args.action == "report":
        result = report(batch, regrade=args.regrade)
    elif args.action == "check":
        result = execute(batch, args.fixed.resolve(), None, args.rates)
    else:
        result = execute(batch, None, args.preflight.resolve(), None)
    print(result["modelSource"], "branches", len(result["paired"]), "revised-self pp", result["revisedMinusSelfPoints"])


if __name__ == "__main__":
    main()
