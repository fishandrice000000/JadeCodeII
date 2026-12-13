"""分叉观测。只分析新产生的模型请求，另行核对继承的不可变历史。"""
import hashlib
import json
from collections import Counter
from contextlib import closing

from eval.agents.jade import metrics
from eval.engine.files import json_digest, read_json
from eval.experiments import compaction


def install(db):
    compaction.install_capture(db)


def attempts(db):
    return metrics.rows(db, """
        SELECT a.attempt_id, a.request_id, a.purpose, a.provider, a.model, a.attempt_no, u.status,
               u.input_tokens, u.cache_read_tokens, u.cache_write_tokens, u.output_tokens,
               m.attempt_id IS NOT NULL AS adopted
        FROM model_attempts a LEFT JOIN model_attempt_usage u ON u.attempt_id=a.attempt_id
        LEFT JOIN model_replies m ON m.attempt_id=a.attempt_id ORDER BY a.rowid
    """)


def usage(records):
    records = [{**item, "totals": metrics.attempt_token_usage(item)} for item in records]
    return {"total": metrics.token_usage_totals(item["totals"] for item in records),
            "byPurpose": metrics.token_usage_groups(records, ("purpose",))}


def combined_usage(groups):
    return {"total": metrics.token_usage_totals(item["total"] for item in groups),
            "byPurpose": metrics.token_usage_groups(
                (record for item in groups for record in item["byPurpose"]), ("purpose",))}


def history(db, counts=None):
    result = {}
    for table in ("executor_runs", "executor_turns", "verifier_runs", "verifier_turns", "verifier_reports",
                  "model_attempts", "model_attempt_usage", "model_replies", "agent_tool_calls", "agent_tool_results",
                  "task_versions", "session_input_messages", "benchmark_compaction_publications"):
        limit = counts[table]["rows"] if counts else -1
        # 长程试次的历史输入远大于最终报告。逐行提交定长摘要，避免同时驻留整表和 JSON 副本。
        digest = hashlib.sha256()
        count = 0
        for row in db.execute(f"SELECT * FROM {table} ORDER BY rowid LIMIT ?", (limit,)):
            digest.update(bytes.fromhex(json_digest(tuple(row))))
            count += 1
        result[table] = {"rows": count, "sha256": digest.hexdigest()}
    return result


def prefix(directory, task_id, drain):
    with closing(metrics.open_trace(directory / "trace.sqlite")) as db:
        model = attempts(db)
        policy = read_json(directory / "policy.json")
        _outbound(model, policy)
        start = drain["modelAttemptsBefore"]
        if not 0 <= start <= drain["modelAttemptsAfter"] == len(model):
            raise ValueError("补齐调用与前缀模型调用记录数量不符")
        return {"history": history(db), "beforeDrain": usage(model[:start]), "drain": usage(model[start:]),
                "namespace": policy["outboundNamespace"], "elapsedDrainMs": drain["elapsedMs"],
                "version": db.execute("SELECT current_version FROM tasks WHERE id=?", (task_id,)).fetchone()[0]}


def _outbound(model, policy):
    namespace = policy["outboundNamespace"]
    issued = Counter()
    for call in policy["outbound"]:
        scope = call["outboundScope"]
        if not namespace or not scope.startswith(f"jadecodeii-{namespace}-{call['purpose'].lower()}-"):
            raise ValueError("实际出站身份不属于当前用途和试次")
        if call["provider"] == "opencode-go" and call["providerSessionId"] != scope:
            raise ValueError("供应商会话未使用试次独立身份")
        issued[(call["requestId"], call["purpose"], call["attempt"], call["provider"])] += 1
    registered = Counter((a["request_id"], a["purpose"], a["attempt_no"], a["provider"]) for a in model)
    if registered != issued:
        raise ValueError("出站回执与新增模型尝试不匹配")


def _directory(row, workspace, hidden):
    def lines(items):
        return "".join("- " + item + "\n" for item in items) or "（无）\n"

    def routes(scope):
        return lines(f"[{item['topic']}] {item['readWhen']}" for item in json.loads(row["memory"])
                     if not hidden and item["workspace"] == scope)

    return ("【Harness Task 自动快照】\n"
            f"Task {row['task_id']} 版本 {row['version']}（内容版本 {row['content_version']}）\n"
            f"共享目标:\n{row['goal']}\n共享约束:\n{lines(json.loads(row['constraints']))}"
            f"当前 Workspace ({workspace}):\n{routes(workspace)}共享记忆:\n{routes(None)}"
            "按本目录版本调用 read_task_memory(version, scope, topic) 读取正文和证据。"
            "scope 填 shared 或 Workspace 绝对路径。可用 search_task_memory(query) 搜索正文。\n"
            "【Harness Task 自动快照结束】")


def _input(snapshot, versions, workspace, hidden, ceiling):
    index = snapshot.get("taskDirectoryIndex")
    marked = [i for i, msg in enumerate(snapshot["messages"]) if "taskInjection" in msg]
    directories = [i for i, msg in enumerate(snapshot["messages"]) if msg.get("source") == "HARNESS"
                   and any(block.get("text", "").startswith("【Harness Task 自动快照】\n") for block in msg["content"])]
    if marked != directories or marked != ([] if index is None else [index]):
        raise ValueError("模型请求的 Task 目录标记不一致")
    if index is None:
        return None
    message = snapshot["messages"][index]
    mark = message["taskInjection"]
    version = mark["version"]
    row = versions.get(version)
    if not row or mark["taskId"] != row["task_id"] or (ceiling and version > ceiling):
        raise ValueError("实际请求引用了超出可见范围的 Task 版本")
    expected = _directory(row, workspace, hidden)
    if (message["role"] != "USER" or message["source"] != "HARNESS"
            or message["content"] != [{"type": "text", "text": expected}]):
        raise ValueError("实际模型输入的 Task 目录与声明不符")
    return version


def _calls(db, run_id, hidden, ceiling):
    calls = metrics.rows(db, """
        SELECT c.id,c.tool_name AS name,c.arguments_json AS arguments,r.status,r.output,t.id AS requestId,
               r.exit_code AS exitCode
        FROM executor_turns t JOIN model_replies m ON m.executor_turn_id=t.id
        JOIN agent_tool_calls c ON c.model_reply_id=m.id LEFT JOIN agent_tool_results r ON r.tool_call_id=c.id
        WHERE t.executor_run_id=? ORDER BY t.turn_no,c.block_index
    """, run_id)
    for item in calls:
        args = json.loads(item.pop("arguments"))
        output = item.pop("output")
        item["outputSha256"] = json_digest(output)
        if item["name"] in ("read_task_memory", "search_task_memory"):
            version = args.get("version") if isinstance(args, dict) else None
            item["version"] = version
            if item["status"] == "SUCCESS" and (hidden or (ceiling and isinstance(version, int) and version > ceiling)):
                raise ValueError("记忆工具成功读取了不可见的内容")
            if item["status"] == "SUCCESS" and output.startswith("Task ") and " 版本 " in output:
                shown = output.split(" 版本 ", 1)[1].split("（", 1)[0]
                if shown.isdigit():
                    item["returnedVersion"] = int(shown)
                    if (ceiling and int(shown) > ceiling) or (version is not None and int(shown) != version):
                        raise ValueError("记忆工具回执的版本与访问范围或请求不一致")
    return calls


def _initial_input(db, run):
    # 出站身份、目录正文、预算各有独立核验。涉及截断或提前压缩时仍需比较指令、工具及用户输入。
    first = db.execute("SELECT input_snapshot FROM executor_turns WHERE executor_run_id=? AND turn_no=1",
                       (run["id"],)).fetchone()
    if not first:
        return None
    request = json.loads(first[0])
    request["options"].pop("providerSessionId", None)
    full = json_digest(request)
    request["options"].pop("maxOutputTokens")
    index = request.pop("taskDirectoryIndex", None)
    request.pop("taskInjectionIndex", None)
    if index is not None:
        request["messages"].pop(index)
    context = json_digest(request)
    skeleton = json_digest({key: request[key] for key in ("systemInstructions", "tools", "options")})
    return {"fullSha256": full, "contextSha256": context, "instructionsAndToolsSha256": skeleton}


def _observe_run(db, run, effective, versions, workspace, hidden, ceiling):
    identifier = run["id"]
    limits = effective["settings"]["execution"]
    record = db.execute("SELECT * FROM executor_runs WHERE id=?", (identifier,)).fetchone()
    if record["reply_limit"] != limits["executorReplyLimit"]:
        raise ValueError("Executor Run 回复额度未生效")
    run.update(replyLimit=record["reply_limit"], workMs=metrics.work_duration(db, record),
               elapsedMs=metrics.duration(record["accepted_at"], record["finished_at"]))
    for verification in run["verifiers"]:
        verifier = db.execute("SELECT * FROM verifier_runs WHERE id=?", (verification["id"],)).fetchone()
        if verifier["reply_limit"] != limits["verifierReplyLimit"]:
            raise ValueError("Verifier Run 回复额度未生效")
        verification.update(replyLimit=verifier["reply_limit"],
                            elapsedMs=metrics.duration(verifier["accepted_at"], verifier["finished_at"]))
    run["repairs"] = db.execute("""
        SELECT count(*) FROM verifier_runs v JOIN verifier_reports r ON r.verifier_run_id=v.id
        JOIN model_replies m ON m.id=v.executor_final_reply_id JOIN executor_turns t ON t.id=m.executor_turn_id
        WHERE v.executor_run_id=? AND r.passed=0 AND EXISTS (
            SELECT 1 FROM executor_turns next WHERE next.executor_run_id=v.executor_run_id AND next.turn_no>t.turn_no)
    """, (identifier,)).fetchone()[0]
    reminders = db.execute("""SELECT count(*) FROM session_input_messages WHERE original_executor_run_id=?
                           AND source='HARNESS' AND body LIKE 'Task 版本提醒:%'""", (identifier,)).fetchone()[0]
    if reminders and (hidden or ceiling):
        raise ValueError("隐藏或固定版本的分支出现新版本提醒")
    run["reminders"] = reminders
    run["tools"] = _calls(db, identifier, hidden, ceiling)
    run["environments"] = metrics.rows(db, """
        SELECT u.physical_id AS registrationId,p.container_name AS containerName,u.docker_id AS dockerId,
               u.generation,u.phase,u.definition FROM executor_environment_uses u
        JOIN sandbox_registrations r ON r.id=u.registration_id JOIN sandbox_registrations p ON p.id=u.physical_id
        WHERE r.executor_run_id=? AND u.pool_key='main:' || u.session_id ORDER BY u.rowid
    """, identifier)
    run["inputs"] = []
    for turn in db.execute("SELECT * FROM executor_turns WHERE executor_run_id=? ORDER BY turn_no", (identifier,)):
        snapshot = json.loads(turn["input_snapshot"])
        version = _input(snapshot, versions, workspace, hidden, ceiling)
        if snapshot["options"]["maxOutputTokens"] != effective["budgets"]["executor"]["maxOutputTokens"]:
            raise ValueError("请求的最大输出 Token 与展开的预算不符")
        run["inputs"].append({"requestId": turn["id"], "sha256": json_digest(snapshot),
                              "attempts": turn["attempt_count"], "version": version,
                              "injected": "taskInjectionIndex" in snapshot})


def suffix(directory, source, inherited, effective, policy, ceiling):
    trace = directory / "trace.sqlite"
    capture = compaction.collect(trace)
    if not capture["captureInstalled"]:
        raise ValueError("试次缺少压缩采集")
    hidden = policy["taskMemory"]["visibility"] == "HIDDEN"
    with closing(metrics.open_trace(trace)) as db:
        if db.execute("""
            SELECT 1 FROM directory_grants UNION ALL SELECT 1 FROM external_workspace_calls
            UNION ALL SELECT 1 FROM agent_tool_approvals WHERE json_array_length(network_targets)>0
            UNION ALL SELECT 1 FROM sandbox_registrations WHERE external_tool_call_id IS NOT NULL
              OR network_tool_call_id IS NOT NULL OR json_array_length(cache_mounts)>0
              OR json_array_length(network_targets)>0 OR image_identity<>? LIMIT 1
        """, (source["images"]["workspaceId"],)).fetchone():
            raise ValueError("试次出现外部授权、联网、额外挂载或未声明的镜像")
        if history(db, inherited["history"]) != inherited["history"]:
            raise ValueError("分支改写或丢失了检查点历史")
        runs = capture["runs"][source["afterMessage"]:]
        if not runs:
            raise FileNotFoundError("未找到后续 Run 的原生记录")
        versions = {row["version"]: row for row in db.execute("SELECT * FROM task_versions WHERE task_id=?",
                                                             (source["taskId"],))}
        for run in runs:
            _observe_run(db, run, effective, versions, source["workspace"], hidden, ceiling)
        calls = policy["contextCompactor"]["calls"]
        for run in runs:
            for scope in (run["executor"], *run["verifiers"]):
                invocations = [item for item in calls if item.get("verificationId", item["runId"]) == scope["runId"]]
                if scope["generations"] and not invocations:
                    raise FileNotFoundError("有摘要生成请求但缺少对应的压缩组件回执")
                for publication in scope["publications"]:
                    if not any(item.get("coveredThroughTurnId") == publication["coveredThroughTurnId"]
                               for item in invocations):
                        raise ValueError("压缩组件覆盖端点与实际摘要发布不符")
        start = inherited["history"]["model_attempts"]["rows"]
        new = attempts(db)[start:]
        stop = read_json(directory / "drain.json")
        if (stop["status"] != "SETTLED" or stop["rounds"] or stop["blockedExecution"]
                or not start <= stop["modelAttemptsBefore"] <= stop["modelAttemptsAfter"] == start + len(new)):
            raise ValueError("分支关停边界与实际调用数不符")
        _outbound(new, policy)
        if policy["outboundNamespace"] == inherited["namespace"]:
            raise ValueError("分支复用了共同前缀的出站身份")
        count = Counter(call["name"] for run in runs for call in run["tools"])
        return {"runs": runs, "usage": usage(new), "tools": dict(count), "lastVersion": max(versions),
                "shutdown": {"elapsedMs": stop["elapsedMs"], "pendingTasks": stop["pendingTasks"],
                             "includedUsage": usage(new[stop["modelAttemptsBefore"] - start:])},
                "firstInput": _initial_input(db, runs[0]),
                "workMs": sum(run["workMs"] or 0 for run in runs),
                "databaseId": db.execute("SELECT database_id FROM service_state").fetchone()[0]}
