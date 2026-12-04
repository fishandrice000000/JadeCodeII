"""冻结可复制的交接点，并从真实输入、候选副本和独立回执核对一段交付。"""
import json
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import uuid
from contextlib import closing
from pathlib import Path

HERE = Path(__file__).resolve().parent
EVAL = HERE.parents[1]
sys.path.insert(0, str(EVAL))
import benchmark as bench
import benchmark_metrics as metrics

sys.path.insert(0, str(EVAL / "cases/scb-database-migration"))
from memory_report import directory_text


def check(value, message):
    if not value:
        raise ValueError(message)


def tree_digest(tree):
    return subprocess.check_output(bench.java(EVAL / "java/BenchmarkCandidateDigest.java", tree),
                                   env=bench.observation.local_environment(), text=True, timeout=90).strip()


def checkpoint(directory, workspace, database, baseline, run):
    directory.mkdir()
    # 终态回调内没有下一个用户请求。先冻结 SQLite，不等待额外的维护轮。
    bench.metrics.snapshot(database, directory / "state.sqlite")
    captured = directory / "workspace"
    shutil.copytree(workspace, captured, symlinks=True)
    content = tree_digest(captured)
    check(content == tree_digest(workspace), "交接点复制期间工作区发生变化")
    record = {"workspace": str(workspace), "baseline": baseline, "runId": run["runId"],
              "status": run["status"], "treeSha256": content,
              "databaseSha256": bench.file_digest(directory / "state.sqlite")}
    bench.write_json(directory / "checkpoint.json", record)


def restore_tree(parent, workspace):
    record = bench.read_json(parent / "checkpoint.json")
    shutil.copytree(parent / "workspace", workspace, symlinks=True)
    check(tree_digest(workspace) == record["treeSha256"], "派生工作区完整摘要不一致")
    return record["baseline"]


def restore_database(parent, workspace, database):
    record = bench.read_json(parent / "checkpoint.json")
    source = parent / "state.sqlite"
    check(bench.file_digest(source) == record["databaseSha256"], "断点 SQLite 摘要不一致")
    database.parent.mkdir()
    metrics.snapshot(source, database)
    old_root = str(Path(record["workspace"]).parent) + "/"
    new_root = str(workspace.parent) + "/"
    with closing(sqlite3.connect(database)) as db, db:
        check(db.execute("pragma user_version").fetchone()[0] == 10, "库存接手需要 SQLite v10")
        task, = db.execute("select id from tasks").fetchall()
        check(not db.execute("select 1 from executor_runs where status not in ('COMPLETED','ABORTED')").fetchone(),
              "交接点仍有 Executor 在运行")
        # 历史回执、已有版本、未完成的整理草稿和其工具参数共享 Workspace 身份。
        # 保留工具尝试到旧注册的外键。派生服务的清理器只能访问本分支的容器名。
        identity = str(uuid.uuid4())
        db.execute("update executor_environment_uses set phase='RETIRED', retirement_reason='派生独立评测分支' where phase!='RETIRED'")
        db.execute("update sandbox_registrations set container_name=? || rowid", ("jade-historical-"+identity+"-",))
        db.execute("update service_state set database_id=?", (identity,))
        tables = db.execute("select name from sqlite_schema where type='table' and name not like 'sqlite_%'").fetchall()
        for (table,) in tables:
            for _, column, kind, *_ in db.execute(f'pragma table_info("{table}")').fetchall():
                if kind == "TEXT":
                    db.execute(f'update "{table}" set "{column}"=replace("{column}",?,?) where instr("{column}",?)>0',
                               (old_root, new_root, old_root))
        check(db.execute("pragma integrity_check").fetchone()[0] == "ok"
              and not db.execute("pragma foreign_key_check").fetchall(), "派生状态库完整性检查失败")
        check({r[0] for r in db.execute("select workspace_path from sessions")} == {str(workspace)},
              "继承 Session 没有绑定派生工作区")
    return task[0]


def dispose_scratch(scratch, image):
    """容器停止并归档后，清理试次私有目录和其中由容器创建的文件。"""
    check(scratch.parent == Path(tempfile.gettempdir()).resolve()
          and scratch.name.startswith("jadecodeii-benchmark-") and not scratch.is_symlink(),
          "清理范围需要是本试次的临时目录")
    try:
        shutil.rmtree(scratch)
        return
    except PermissionError:
        workspace = scratch / "workspace"
        check(workspace.is_dir() and not workspace.is_symlink(), "清理范围需要是本试次的临时 Workspace")
    try:
        subprocess.run(["docker", "run", "--rm", "--network", "none", "--read-only", "--user", "0:0",
                        "--mount", f"type=bind,src={workspace},dst=/cleanup",
                        "--entrypoint", "/usr/bin/find", image, "-P", "/cleanup", "-mindepth", "1", "-delete"],
                       check=True, timeout=60, capture_output=True, text=True, env=bench.observation.local_environment())
    except subprocess.SubprocessError as error:
        raise OSError(f"清理试次 Workspace 内的容器文件失败 {workspace}") from error
    shutil.rmtree(scratch)


def resume_cleanup(path, case, result):
    """为已确认终态且仅宿主删除失败的旧试次补做清理，保留原始结果。"""
    errors = result["errors"]
    if not errors:
        return
    check(all(e["stage"] == "cleanup" and e["type"] == "PermissionError" for e in errors),
          f"{path} 设施错误 {errors}")
    recovery = path / "cleanup-recovery.json"
    if recovery.is_file():
        return
    origin = bench.read_json(path / "origin.json")
    scratch = Path(result["retainedWorkDirectory"])
    check(Path(origin["workspace"]) == scratch / "workspace" and (path/"trace.sqlite").is_file()
          and len(result["runs"]) == 1 and result["runs"][0]["status"] in bench.TERMINAL,
          "无法确认旧试次终态与保留的工作目录")
    generations = bench.read_json(path/"manifest.json")["serviceGenerations"]
    check(all(g.get("exitedAtMs") for g in generations), "还有服务正在使用旧试次目录")
    if scratch.exists():
        dispose_scratch(scratch, case["image"])
    bench.write_json(recovery, {"status": "CLEANED", "originalErrors": errors, "directory": str(scratch)})


def candidate_patch(case, tree, destination):
    # 使用外部 Git 对象库和索引，使计算补丁不会改变封存候选（完整摘要包含 .git）。
    with tempfile.TemporaryDirectory() as temp:
        repo = Path(temp) / "repository"
        base = bench.start_workspace(case["repository"], case["baseCommit"], repo)
        env = {**bench.observation.local_environment(), "GIT_DIR": str(repo / ".git"),
               "GIT_WORK_TREE": str(tree), "GIT_INDEX_FILE": str(Path(temp) / "index")}
        bench.git(tree, "read-tree", base, env=env)
        bench.git(tree, "add", "-A", "--", ".", ":(exclude).jadecode-verification-copy", env=env)
        with destination.open("wb") as out:
            bench.git(tree, "diff", "--cached", "--binary", "--no-ext-diff", "--no-textconv",
                      "--src-prefix=a/", "--dst-prefix=b/", base, env=env, stdout=out)


def independent_grade(case, patch, output):
    """允许从已封存补丁恢复离线判分，期间不再次向 Harness 发送用户请求。"""
    digest = bench.file_digest(patch)
    report = output / "regrade.json"
    summary = output / "grader/summary.json"
    if report.is_file() and summary.is_file():
        old = bench.read_json(report)
        check(old["patchSha256"] == digest, "已存在的复判对应不同补丁")
        if old["status"] in ("PASSED", "FAILED"):
            result = bench.read_json(summary)
            check(result["patchSha256"] == digest and result["image"] == case["image"], "复判输入不一致")
            return result
    if output.exists():
        output.rename(output.with_name(f"{output.name}-incomplete-{uuid.uuid4().hex}"))
    status = bench.regrade_patch(case, patch, output, "final", 240, expected_sha=digest)
    check(status in ("PASSED", "FAILED"), f"独立判分未完成 {output}")
    result = bench.read_json(summary)
    check(result["patchSha256"] == digest and result["image"] == case["image"], "复判输入不一致")
    return result


def grade_candidates(db, path, case, run):
    rows = db.execute("""select v.id,v.executor_final_reply_id,v.copy_id,v.content_digest,v.accepted_at,p.passed
                         from verifier_runs v left join verifier_reports p on p.verifier_run_id=v.id
                         where v.executor_run_id=? order by v.created_order""", (run,)).fetchall()
    candidates = []
    for number, row in enumerate(rows, start=1):
        d = path / "grades" / f"candidate-{number}"
        d.mkdir(parents=True, exist_ok=True)
        tree = path / "candidate-trees" / row["copy_id"]
        if not tree.is_dir():
            # 在首次 Verifier 模型请求前即被中止的验收没有可评分的送验副本。
            started = db.execute("select 1 from verifier_turns where verifier_run_id=? limit 1", (row["id"],)).fetchone()
            check(not started and row["passed"] is None, "已经开始验收，缺少封存的候选副本")
            candidates.append({**dict(row), "grade": None})
            continue
        check(tree_digest(tree) == row["content_digest"], "封存候选与 Harness 受理摘要不一致")
        patch = d / "candidate.diff"
        candidate_patch(case, tree, patch)
        grade = independent_grade(case, patch, d / "regrade")
        candidates.append({**dict(row), "patchSha256": grade["patchSha256"], "grade": grade})
    return candidates


def usage(rows):
    totals = metrics.token_usage_totals(metrics.attempt_token_usage(r) for r in rows)
    totals["missingFieldsAttempts"] = sum(any(r[k] is None for k in metrics.TOKEN_FIELDS) for r in rows)
    return totals


def usage_by_role(rows):
    return {role: usage([r for r in rows if r["purpose"] == role]) for role in sorted({r["purpose"] for r in rows})}


def attempted_inputs(db, run):
    return [(r[0], json.loads(r[1])) for r in db.execute("""
          select t.turn_no,t.input_snapshot from executor_turns t where t.executor_run_id=?
          and exists(select 1 from model_attempts a where a.executor_turn_id=t.id and a.purpose='EXECUTOR')
          order by t.turn_no""", (run,))]


def read_audit(db, inputs, run, workspace, mode, prompt):
    versions = {}
    identity = db.execute("select database_id from service_state").fetchone()[0]
    expected = None
    directory_versions = set()
    first_topics = []
    for turn, snapshot in inputs:
        for index, msg in enumerate(snapshot["messages"]):
            metadata = msg.get("taskInjection")
            if not metadata:
                continue
            check(index == snapshot.get("taskDirectoryIndex"), f"T{turn} 的 Task 目录位置不符")
            v = metadata["version"]
            if v not in versions:
                row = dict(db.execute("select * from task_versions where task_id=? and version=?",
                                      (metadata["taskId"], v)).fetchone())
                row["memory"] = json.loads(row["memory"]) if mode == "published" else []
                row["constraints"] = json.loads(row["constraints"])
                versions[v] = directory_text(row, workspace)
            check(msg["content"] == [{"type": "text", "text": versions[v]}], f"T{turn} 的 Task 目录与组别不符")
            directory_versions.add(v)
            if turn == 1:
                first_topics = [line for line in versions[v].splitlines() if line.startswith("- [")]
        if turn == 1:
            normalized = json.loads(json.dumps(snapshot, ensure_ascii=False).replace(workspace, "<workspace>")
                                    .replace(identity, "<database>"))
            msgs = normalized["messages"]
            check(any(m.get("taskInjection") for m in msgs), "首次输入缺少 Task 目录")
            normalized["messages"] = [m for m in msgs if not m.get("taskInjection")]
            common = normalized["messages"]
            check([m["content"] for m in common] == [[{"type": "text", "text": text}]
                  for text in ("当前 Run 的 /goal 原文:\n" + prompt, "/goal " + prompt)]
                  and all(m["role"] == "USER" and m.get("source") == "USER" for m in common),
                  "新 Session 首个请求混入了其他消息或缺少原始目标")
            expected = bench.json_digest(normalized)
    reads = []
    snapshots = dict(inputs)
    for row in db.execute("""select t.turn_no,c.provider_call_id,c.tool_name,c.arguments_json,u.status,u.output
          from executor_turns t join model_replies m on m.executor_turn_id=t.id
          join agent_tool_calls c on c.model_reply_id=m.id join agent_tool_results u on u.tool_call_id=c.id
          where t.executor_run_id=? and c.tool_name in ('read_task_memory','search_task_memory')
          order by t.turn_no,c.block_index""", (run,)):
        turn, call_id, name, args, status, output = row
        messages = snapshots.get(turn+1, {}).get("messages", [])
        reply = max((i for i, m in enumerate(messages) if m["role"] == "ASSISTANT"), default=-1)
        blocks = [b for m in messages[reply+1:] for b in m["content"]
                  if b.get("type") == "tool_result" and b.get("providerCallId") == call_id]
        visible = any(b["content"].endswith(output) for b in blocks)
        if mode == "empty" and status == "SUCCESS":
            check(name == "search_task_memory" and "无匹配" in output, f"T{turn} 空视图返回历史内容")
        reads.append({"turn": turn, "name": name, "args": json.loads(args), "status": status,
                      "output": output, "nextInputTurn": turn+1 if visible else None})
    return {"commonFirstInputSha256": expected, "firstDirectoryTopics": first_topics,
            "directoryVersions": sorted(directory_versions), "memoryCalls": reads, "databaseId": identity}


def receipt(path, case, parent, mode, result):
    # 每份派生库均包含历史尝试，不能把断点之前的 token 再计入新 Run。
    inherited = set()
    if parent:
        with closing(metrics.open_trace(parent / "state.sqlite")) as prior:
            inherited = {r[0] for r in prior.execute("select attempt_id from model_attempts")}
    check(len(result["runs"]) == len(result["sessionReceipts"]) == len(result["messageReceipts"]) == 1,
          "试次缺少唯一受理回执")
    run = result["runs"][0]
    rid = run["runId"]
    with closing(metrics.open_trace(path / "trace.sqlite")) as db:
        attempts = [dict(r) for r in db.execute("""select a.*,u.finished_at,u.status,u.input_tokens,u.cache_read_tokens,
                  u.cache_write_tokens,u.output_tokens,m.attempt_id is not null as adopted
                  from model_attempts a left join model_attempt_usage u using(attempt_id)
                  left join model_replies m using(attempt_id)""") if r["attempt_id"] not in inherited]
        start, finish = db.execute("select accepted_at,finished_at from executor_runs where id=?", (rid,)).fetchone()
        workspace, task = db.execute("select workspace_path,task_id from sessions where id=?", (run["sessionId"],)).fetchone()
        check(task == result["taskId"] and db.execute(
            "select goal_body from session_input_messages where original_executor_run_id=? and goal_body is not null",
            (rid,)).fetchone()[0] == case["sessions"][0][0], "Task 或 /goal 不一致")
        inputs = attempted_inputs(db, rid)
        audit = read_audit(db, inputs, rid, workspace, mode, case["sessions"][0][0])
        if inputs:
            options = inputs[0][1]["options"]
            sid = options.get("providerSessionId")
            expected_sid = "jadecodeii-" + audit["databaseId"] + "-session-" + run["sessionId"]
            if result["profile"] == "inventory-real":
                check(options["provider"] == "opencode-go" and sid == expected_sid, "真实模型会话身份与派生库不符")
            else:
                check(options["provider"] == "scripted", "固定演练出现了外部模型路由")
            audit["providerSessionId"] = sid
        candidates = grade_candidates(db, path, case, rid)
    reported = bench.read_json(path / "long-report.json")["quality"]["final"]
    check(reported["runId"] == rid and [v["id"] for v in reported["verifications"]] ==
          [v["id"] for v in candidates], "阶段报告与当前 Run 的送验记录不符")
    final = None
    check(result["graderStatus"] in ("PASSED", "FAILED") if run["status"] == "COMPLETED"
          else result["graderStatus"] == "NOT_REACHED", "终态与最终判分不一致")
    if result["graderStatus"] in ("PASSED", "FAILED"):
        final = bench.read_json(path / "grader/summary.json")
        check(final["patchSha256"] == bench.file_digest(path / "patch.diff"), "最终评分证据不一致")
    successful = next((c for c in candidates if c["grade"] and all(c["grade"]["checks"].values())), None)
    measured = None
    if successful:
        cutoff = successful["accepted_at"]
        finished = [r for r in attempts if r["finished_at"] is not None and r["finished_at"] <= cutoff]
        measured = {"elapsedMs": cutoff-start, "candidate": candidates.index(successful)+1,
                    "turns": sum(r["purpose"] == "EXECUTOR" and r["adopted"] for r in finished),
                    "usageByRole": usage_by_role(finished),
                    "unfinishedAtCutoff": sum(r["started_at"] <= cutoff and (
                        r["finished_at"] is None or r["finished_at"] > cutoff) for r in attempts)}
    return {"taskId": task, "runId": rid, "sessionId": run["sessionId"], "terminal": run["status"], "runMillis": finish-start,
            "attemptedExecutorTurns": len(inputs), "input": audit, "candidates": candidates, "final": final,
            "firstQualified": measured, "usageByRole": usage_by_role(attempts)}
