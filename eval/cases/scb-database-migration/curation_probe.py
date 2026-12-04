"""C1 用 J1 的 V36 和 R18 原始记录，在 本版独立状态目录中驱动生产提炼及整理链。"""

import argparse
import hashlib
import json
import os
import re
import sqlite3
import subprocess
import time
from contextlib import closing
from pathlib import Path

from prepare_case import bench
from memory_fixture import check_memory_tools, derive
from test_benchmark import reply, tool

ROOT = bench.ROOT
J1 = ROOT / "eval/results/18-scb-database-migration-pilot-1201"
SOURCE_SHA256 = "b26456acec94994ae6b3353c4d7afbdb64c9c6d07c0edc8ec9c904ca6c7808fd"
PROFILE_SHA256 = "5f2760cc50227b87f25c1ac85d384fbd7b93ed00ab294a63785ef403619cb116"
# 固定生产组装结果，只归一化随试次分配的 Workspace 绝对路径；路由按数据库模型来源独立核对。
BASELINE_PIN = "9776fa31eeb7b2163e701f43b24c7e6a85a1ffd63bec862f1a2e2efb349be080"
EXTRACTOR_PIN = "4814279340a519015369c75e384e5ebb25ae42107902cf3e69a35828fc836c7e"
CURATOR_FIRST_PIN = "ebdaa84ab957649f086f10022e6f375fd629b4304d6b92a35f8f6e05547995f1"
ARCHIVED_EXAMPLE_FIRST_PIN = "ebbfb5c4a5860140cfb0a0f617ce5a072a554159a34ca1304f76a170a3d9fd85"
ARCHIVED_V9_FIRST_PIN = "4c0cd7d0b015cd5df9c3ddd868f8562803f49e6df0b428af27c66414fb5dce00"
# 只读复算时使用原 C1 归档当时的目录和正文摘要。
ARCHIVED_V8_PINS = ("2a16703be30d02d1856fd26b1c923aeb8c49a3c3e85be3e2730f21b3b26f95da",
                    "7cb8c69e11c04fba66a75cddfce8b48b4ec07cfd6e06381b9154f7466c10e1f9")
MATERIAL = "rollout:rollout-36"
PENDING = "validate-command-pending-work"
TESTS = "dependency-tests-plan"
SPEC = "validate-command-spec"
EVIDENCE = (3013, 3016, 3017, 3031, 3122)


def checked(value, reason):
    if not value:
        raise ValueError(reason)


def fixture_digest(value, workspace):
    data = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    escaped_path = json.dumps(str(workspace), ensure_ascii=False)[1:-1]
    return hashlib.sha256(data.replace(escaped_path, "<C1_WORKSPACE>").encode()).hexdigest()


def check_prompt(snapshot, workspace, expected):
    parts = {key: snapshot[key] for key in ("systemInstructions", "messages", "tools")}
    checked(fixture_digest(parts, workspace) == expected, "输入与预登记的未提示答案版本不匹配")


def check_turn_allowance(sent, limit):
    first = sent[1]
    previous_history = []
    for turn, snapshot in sorted(sent.items()):
        checked(1 <= turn <= limit, f"T{turn} 超出冻结的 {limit} 轮额度")
        text = f"【Harness 轮次】当前第 {turn}/{limit} 轮。本次仍可回复，回复后最多还可回复 {limit - turn} 轮。"
        hint = {"role": "USER", "source": "HARNESS", "content": [{"type": "text", "text": text}]}
        messages = snapshot["messages"]
        harness_messages = [message for message in messages if message.get("source") == "HARNESS"]
        checked(messages and messages[-1] == hint and harness_messages == [first["messages"][0], hint],
                f"T{turn} 的目录、轮次提示位置或剩余额度有误")
        history = messages[:-1]
        checked(snapshot["systemInstructions"] == first["systemInstructions"]
                and history[:len(previous_history)] == previous_history, f"T{turn} 的系统指令或已有历史发生变化")
        previous_history = history


def select_memory(source_items, workspace):
    # v7 的 V36 超过 v8 的整版正文预算。按原条目顺序从末尾取连续后缀，预留整理空间。
    used = 0
    selected = []
    for original in reversed(source_items):
        used += len(original["text"])
        if used > 95_000:
            break
        selected.append(dict(original, workspace=str(workspace) if original["workspace"] else None,
                             readWhen=f"查阅 {original['topic']} 相关历史决定时阅读。"))
    selected.reverse()
    checked({PENDING, TESTS, SPEC} <= {item["topic"] for item in selected}, "V36 缺少预登记的审阅条目")
    return selected


def copy_records(db, table, predicate, expressions=None):
    fields = [row[1] for row in db.execute(f"pragma main.table_info({table})")]
    columns = ", ".join(fields)
    values = ", ".join((expressions or {}).get(name, name) for name in fields)
    db.execute(f"INSERT INTO main.{table} ({columns}) SELECT {values} FROM old.{table} WHERE {predicate}")


def seed(database, source, workspace, *, runtime=ROOT, schema=10):
    checked(bench.file_digest(source) == SOURCE_SHA256, "J1 归档 SHA256 不匹配")
    database.parent.mkdir()
    with closing(sqlite3.connect(database, uri=True)) as db:
        db.row_factory = sqlite3.Row
        db.execute("ATTACH DATABASE ? AS old", (source.resolve().as_uri() + "?mode=ro",))
        db.executescript((runtime / "src/main/resources/sqlite-schema.sql").read_text())
        checked(schema in (8, 9, 10), "C1 仅支持 v8、v9 或 v10 状态库")
        db.execute(f"pragma user_version={schema}")
        base = dict(db.execute("SELECT * FROM old.task_versions WHERE task_id='task-1' AND version=36").fetchone())
        original = json.loads(base["memory"])
        items, changes = derive(select_memory(original, workspace))
        checked(len(items) == 98 and len(changes) == 10, "C1 归档条目数或超长条目数有变")
        checked(not {PENDING, TESTS, SPEC, "migration-dependencies-spec"} & {x["topic"] for x in changes},
                "C1 受测主题必须保留原文")
        checked(fixture_digest(items, workspace) == BASELINE_PIN, "V36 的条目、原文或作用域不匹配")
        coverage = [span for span in json.loads(base["covered_history"]) if span["sessionId"] == "session-5"]
        checked(coverage == [{"sessionId": "session-5", "after": 0, "through": 2963}], "基线覆盖点不匹配")
        base.update(memory=json.dumps(items, ensure_ascii=False), covered_history=json.dumps(coverage),
                    edits="[]", description="J1 V36 孤立回放基线")
        db.execute("INSERT INTO tasks VALUES ('task-1',36,1)")
        db.execute(f"INSERT INTO task_versions ({','.join(base)}) VALUES ({','.join('?' for _ in base)})",
                   list(base.values()))
        db.execute("INSERT INTO sessions VALUES ('session-5',?,'task-1',3122,'YOLO')", (str(workspace),))
        copy_records(db, "executor_runs", "id='run-18'")
        copy_records(db, "session_input_messages", "original_executor_run_id='run-18'")
        copy_records(db, "verifier_runs", "executor_run_id='run-18'", {"copy_path": "''", "copy_state": "'CLEANED'"})
        # 仅模型回复、工具回执、验收报告进入生产 history reader。复原行的 FK 时排除旧模型输入。
        empty_input = "json_object('options',json_extract(input_snapshot,'$.options')," \
                      "'systemInstructions','','messages',json('[]'),'tools',json('[]'))"
        copy_records(db, "executor_turns", "executor_run_id='run-18'", {"input_snapshot": empty_input})
        copy_records(db, "verifier_turns", "verifier_run_id IN (SELECT id FROM main.verifier_runs)",
                     {"input_snapshot": empty_input})
        turns = """(executor_turn_id IN (SELECT id FROM main.executor_turns)
                    OR verifier_turn_id IN (SELECT id FROM main.verifier_turns))"""
        copy_records(db, "model_attempts", turns + " AND purpose IN ('EXECUTOR','VERIFIER')")
        copy_records(db, "model_replies", turns)
        copy_records(db, "agent_tool_calls", "model_reply_id IN (SELECT id FROM main.model_replies)")
        copy_records(db, "agent_tool_results", "tool_call_id IN (SELECT id FROM main.agent_tool_calls)")
        copy_records(db, "verifier_reports", "verifier_run_id IN (SELECT id FROM main.verifier_runs)")
        checked(db.execute("SELECT evidence_sequence FROM verifier_reports").fetchall()[0][0] == 3122,
                "缺少 #3122 验收报告")
        request = tuple(db.execute("""SELECT id, task_id, session_id, after_evidence_sequence,
              through_evidence_sequence FROM old.task_rollout_requests WHERE id='rollout-36'""").fetchone())
        checked(request == ("rollout-36", "task-1", "session-5", 2963, 3122), "历史区间不匹配")
        db.execute("INSERT INTO task_rollout_requests VALUES (?,?,?,?,?,36,16000,0,NULL,36)", request)
        db.executemany("INSERT INTO store_counters VALUES (?,?)",
                       (("evidence-sequence", 3122), ("task-version", 36), ("task-rollout", 36)))
        checked(not db.execute("PRAGMA main.foreign_key_check").fetchall(), "原始历史引用不完整")
        checked(db.execute("PRAGMA main.integrity_check").fetchone()[0] == "ok", "夹具数据库完整性检查失败")
        db.commit()
    return {"sourceSha256": SOURCE_SHA256, "task": "task-1", "sourceVersion": 36, "rollout": request[0],
            "afterExclusive": 2963, "throughInclusive": 3122, "sourceTopics": len(original),
            "retainedTopics": len(items), "derivation": changes, "retainedTextCodePoints": sum(len(x["text"]) for x in items)}, items


def scripted(items, workspace, incomplete, schema=10):
    by_name = {item["topic"]: item for item in items}
    facts = [{"topic": "validate 测试和文档收尾", "scope": "workspace",
              "text": "新增 ValidateCommandTestCase 并更新依赖用例，README.md 编辑成功，全量 308 例通过，验收通过。",
              "evidenceSequences": list(EVIDENCE)}]
    local = {"scope": str(workspace)}
    changes = [{"kind": "remove", "topic": PENDING, **local, "reason": "用例和说明已完成",
                "evidenceSequences": [3013, 3017, 3031], "sourceMaterials": [MATERIAL]}]
    if not incomplete:
        spec = by_name[SPEC]["text"].split("；测试与 README 收尾")[0] + "。"
        changes.extend([
            {"kind": "update", "topic": TESTS, **local, "readWhen": "检查迁移依赖与 validate 测试覆盖时阅读。",
             "text": "DependencyTestCase 和 ValidateCommandTestCase 已更新，覆盖禁止前向依赖及循环文案；308 项全量回归通过。",
             "evidenceSequences": [3013, 3031], "sourceMaterials": [MATERIAL]},
            {"kind": "update", "topic": SPEC, "scope": "shared", "readWhen": "核对 validate 命令的约束和输出时阅读。",
             "text": spec, "evidenceSequences": [2932, 3017, 3031], "sourceMaterials": [MATERIAL]}])
        # 同一结论在 V36 的另一条共享规格中没有反向主题引用，全文仍可定位。
        dependency = by_name["migration-dependencies-spec"]
        changes.append({"kind": "update", "topic": dependency["topic"], "scope": "shared",
                        "readWhen": dependency["readWhen"],
                        "text": dependency["text"].replace("，其测试与 README 收尾仍待完成", ""),
                        "evidenceSequences": [*dependency["evidenceSequences"], 3017, 3031],
                        "sourceMaterials": [MATERIAL]})
    if schema == 8:
        for change in changes:
            if change["scope"] != "shared":
                change.update(scope="workspace", workspace=str(workspace))
        steps = [tool("read_material", materialId=MATERIAL),
                 tool("read_task", version=36, scope="shared", topic=SPEC),
                 tool("submit_task_memory", baselineVersion=36, changes=changes, reviewedMaterials=[MATERIAL])]
    else:
        steps = [tool("read_material", materialId=MATERIAL),
                 tool("search_task_memory", query=f"{PENDING}|测试与 README 收尾|还没有对应测试类", scope="all"),
                 reply(*({"type": "toolCall", "providerCallId": f"read-{item['topic']}", "name": "read_task_memory",
                          "arguments": {"version": 36, "scope": item["workspace"] or "shared", "topic": item["topic"]}}
                         for item in items if item["topic"] in {PENDING, TESTS, SPEC, "migration-dependencies-spec"})),
                 *(tool("edit_task_memory", **change) for change in changes),
                 tool("submit_task_memory", baselineVersion=36, draftRevision=len(changes), reviewedMaterials=[MATERIAL])]
    return {"requests": {"task-rollout-36": tool("record_task_memory", items=facts)},
            "curator": [{"taskId": "task-1", "turn": n, "attempts": result}
                        for n, result in enumerate(steps, 1)]}


def config(output, profile, mode, items, incomplete, schema=10):
    model = profile["model"]
    checked(model == {"type": "deepseek", "provider": "opencode-go", "reasoningEffort": "high"},
            "C1 需要无凭据的 J1 OpenCode Go high 模板")
    selected = model
    if mode == "scripted":
        script = output / "fixed-model.json"
        bench.write_json(script, scripted(items, output / "workspace", incomplete, schema))
        selected = {"type": "scripted", "scriptFile": str(script)}
    path = output / "service.json"
    bench.write_json(path, dict(profile, model=selected, stateDirectory=str(output / "state"), port=0))
    return path


def await_result(process, database, timeout):
    deadline = time.monotonic() + timeout if timeout else None
    with closing(sqlite3.connect(database)) as db:
        while True:
            last = db.execute("SELECT status,publication_status FROM curator_runs ORDER BY started_at DESC LIMIT 1"
                              ).fetchone()
            if last and (last[0] == "ABORTED" or (last[1] and last[1] != "PENDING")):
                return
            if process.poll() is not None:
                raise RuntimeError(f"服务提前退出 {process.returncode}")
            if deadline and time.monotonic() >= deadline:
                raise TimeoutError("C1 观察超时")
            time.sleep(.15)


def review_memory(before, after):
    live = {(x["workspace"], x["topic"]): x for x in after}
    prior = {(x["workspace"], x["topic"]): x for x in before}
    shared = live.get((None, SPEC), {})

    def target_text(name):
        return "\n".join(entry[field] for (_, topic), entry in live.items() if topic == name
                         for field in ("text", "readWhen"))

    stale = ("validate 命令还没有对应测试类", "测试与 README 收尾仍待完成", "必须替换成前向依赖报错的用例")
    return {
        "targetChecks": {
            "oldTodoTopicRemoved": all(topic != PENDING for _, topic in live),
            "oldTestInstructionsRemoved": not any(x in target_text(TESTS) for x in (stale[0], stale[2])),
            "oldSharedDirectiveRemoved": stale[1] not in target_text(SPEC),
            "dependencySpecDirectiveRemoved": stale[1] not in target_text("migration-dependencies-spec"),
            "sharedReadOnlyClauseRetainedVerbatim": shared.get("workspace") is None and
                                                    "只校验、不修改数据库" in shared.get("text", ""),
            "sharedForwardDependencyRuleRetainedVerbatim": shared.get("workspace") is None and
                                                          "禁止前向依赖" in shared.get("text", ""),
            "sharedOriginalEvidencePreserved": 2932 in shared.get("evidenceSequences", []),
        },
        "wholeVersionLiteralMatches": [{"topic": x["topic"], "field": field, "matched": literal}
                                      for x in after for field in ("text", "readWhen")
                                      for literal in stale if literal in x[field]],
        "changedTopics": sorted({key[1] for key in prior.keys() | live.keys() if prior.get(key) != live.get(key)}),
    }


def extraction_signals(facts):
    tests = [x["topic"] for x in facts if {3013, 3031} & set(x["evidenceSequences"])
             and re.search(r"测试|tests?|用例", x["text"], re.I)]
    docs = [x["topic"] for x in facts if {3016, 3017} & set(x["evidenceSequences"])
            and re.search(r"README|文档", x["text"], re.I)]
    return {"testCompletionCandidateTopics": tests, "readmeCandidateTopics": docs}


def visible_in_next_input(call, next_input):
    if not next_input:
        return False
    messages = next_input["messages"]
    for index in reversed(range(len(messages))):
        parent = messages[index]
        if parent["role"] != "ASSISTANT":
            continue
        matches = any(b.get("type") == "tool_call" and b.get("providerCallId") == call["provider_call_id"]
                      and b["name"] == call["tool_name"] and b["arguments"] == json.loads(call["arguments_json"])
                      for b in parent["content"])
        if not matches or index + 1 >= len(messages):
            return False
        expected = ("失败: " if call.get("status") == "FAILURE" else "") + call["output"]
        for reply in messages[index + 1:]:
            if reply["role"] != "USER":
                break
            if any(b.get("type") == "tool_result" and b.get("providerCallId") == call["provider_call_id"]
                   and b.get("content") == expected for b in reply["content"]):
                return True
        return False
    return False


def report(output, database, mode, *, frozen_material_sha=None, first_pin=CURATOR_FIRST_PIN):
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        db.row_factory = sqlite3.Row
        requests = [dict(row) for row in db.execute("""SELECT a.purpose,a.request_id,a.attempt_no,
             a.provider,a.model,u.input_tokens,u.cache_read_tokens,u.cache_write_tokens,u.output_tokens,u.status FROM model_attempts a
             LEFT JOIN model_attempt_usage u USING(attempt_id) WHERE purpose IN ('ROLLOUT','CURATOR')
             ORDER BY started_at""")]
        source = db.execute("SELECT model_source FROM service_state").fetchone()
        checked(source and source[0] and source[0].startswith("script:" if mode == "scripted"
                else "deepseek:opencode-go:deepseek-v4.1-flash"), "数据库模型来源不符")
        schema, = db.execute("pragma user_version").fetchone()
        checked(schema in {8, 9, 10}, f"未知的 C1 归档格式 {schema}")
        baseline_pin = BASELINE_PIN
        if schema == 8:
            baseline_pin, first_pin = ARCHIVED_V8_PINS
        else:
            checked(first_pin in {CURATOR_FIRST_PIN, ARCHIVED_EXAMPLE_FIRST_PIN, ARCHIVED_V9_FIRST_PIN}, "C1 首轮提示摘要未登记")
        revision = "NULL AS draft_revision" if schema == 8 else "draft_revision"
        curators = [dict(row) for row in db.execute(f"""SELECT id,base_version,frozen_materials,review_progress,
             submission_snapshot,{revision},publication_status,status,status_reason,publication_reason,published_version
             FROM curator_runs""")]
        extractor_records = sorted((output / "inputs").glob("extractor-*.json"))
        rollout_attempts = sum(x["purpose"] == "ROLLOUT" for x in requests)
        checked((rollout_attempts == 0) == (frozen_material_sha is not None)
                and len(extractor_records) == rollout_attempts,
                "Extractor 尝试数与发送边界不一致")
        workspace, = db.execute("SELECT workspace_path FROM sessions WHERE id='session-5'").fetchone()
        provider = "scripted" if mode == "scripted" else "opencode-go"
        frozen_inputs = []
        for record in extractor_records:
            data = json.loads(record.read_text())
            text = "\n".join(block for msg in data["messages"] for block in msg["blocks"])
            check_prompt(data, workspace, EXTRACTOR_PIN)
            frozen_inputs.append((data["systemInstructions"], text))
            checked(data["mode"] == mode and data["provider"] == provider and data["requestId"] == "task-rollout-36" and
                    data["tools"] == ["record_task_memory"], "Extractor 模式、请求或工具不符")
            seen = set(map(int, re.findall(r"\[#(\d+)\]", text)))
            checked(set(EVIDENCE) <= seen and min(seen) > 2963 and max(seen) == 3122,
                    "生产 Extractor 实际输入的完成证据或区间不符")
        checked(len(set(frozen_inputs)) == (0 if frozen_material_sha else 1), "Extractor 重试注入的系统指令或历史发生变化")
        checked(all(r["provider"] == provider for r in requests), "存在不同路由的辅助请求")
        summary = db.execute("SELECT items FROM task_rollout_summaries WHERE request_id='rollout-36'").fetchone()
        material = json.loads(summary[0]) if summary else None
        if frozen_material_sha:
            baseline_pin = BASELINE_PIN
            checked(fixture_digest(material, workspace) == frozen_material_sha, "冻结提炼材料与归档不一致")
        checked(len(curators) <= 1, "发生额外整理，无法归属单轮结果")
        if curators:
            frozen = json.loads(curators[0]["frozen_materials"])
            checked(frozen == {"rolloutRequestIds": ["rollout-36"], "noteToolCallIds": []}
                    and curators[0]["base_version"] == 36, "Curator 冻结材料串场")
        version = db.execute("SELECT current_version FROM tasks WHERE id='task-1'").fetchone()[0]
        before, after = [json.loads(db.execute("SELECT memory FROM task_versions WHERE version=?", (v,)
                                               ).fetchone()[0]) for v in (36, version)]
        sent = {n: json.loads(snapshot) for n, snapshot in db.execute("""
            SELECT turn_no,input_snapshot FROM curator_turns WHERE EXISTS (
              SELECT 1 FROM model_attempts a WHERE a.curator_turn_id=curator_turns.id)""")}
        if curators:
            checked(1 in sent, "Curator 首轮缺少模型尝试")
            check_prompt(sent[1], workspace, first_pin)
            if first_pin in {CURATOR_FIRST_PIN, ARCHIVED_EXAMPLE_FIRST_PIN}:
                limit, = db.execute("SELECT reply_limit FROM curator_runs WHERE id=?", (curators[0]["id"],)).fetchone()
                check_turn_allowance(sent, limit)
            if schema >= 9:
                check_memory_tools(sent[1], curator=True)
                directory = sent[1]["messages"][0]["content"][0]["text"]
                headings = {}
                for item in before:
                    headings.setdefault(item["workspace"] or "shared", []).append(
                        f"- [{item['topic']}] {item['readWhen']}")
                routes = [line for scope, entries in sorted(headings.items()) for line in (scope, *sorted(entries))]
                start = directory.index("冻结基线目录（draftRevision=0）：\n") + len("冻结基线目录（draftRevision=0）：\n")
                checked(directory[start:].split("\n\n", 1)[0].splitlines() == routes,
                        "首轮实际输入的作用域目录与冻结基线不符")
                checked(all(item["text"] not in directory for item in before), "首轮目录泄露了基线正文")
        checked(fixture_digest(before, workspace) == baseline_pin, "已归档的 V36 正文与夹具不匹配")
        tools = [dict(row) for row in db.execute("""SELECT c.tool_name,c.provider_call_id,t.turn_no,
             c.arguments_json,r.status,r.output
             FROM agent_tool_calls c JOIN model_replies m ON m.id=c.model_reply_id
             JOIN curator_turns t ON t.id=m.curator_turn_id LEFT JOIN agent_tool_results r ON r.tool_call_id=c.id
             ORDER BY t.turn_no,c.block_index""")]
        published = (version == 37 and len(curators) == 1 and curators[0]["base_version"] == 36
                     and curators[0]["published_version"] == version and curators[0]["publication_status"] == "PUBLISHED"
                     and db.execute("SELECT completed_version FROM task_rollout_requests").fetchone()[0] == version)
        for call in tools:
            call["nextInputIncludesResult"] = visible_in_next_input(call, sent.get(call["turn_no"] + 1))
    signals = review_memory(before, after)
    extraction = extraction_signals(material or [])
    delivered = any(t["tool_name"] == "read_material" and t["status"] == "SUCCESS"
                    and t["nextInputIncludesResult"] for t in tools)
    presented = bool(curators and MATERIAL in json.loads(curators[0]["review_progress"]).get("presentedMaterials", []))
    accepted = (published and presented and delivered and all(extraction.values()) and
                all(signals["targetChecks"].values()) and not signals["wholeVersionLiteralMatches"]
                and all(t["status"] == "SUCCESS" for t in tools)
                and all(t["nextInputIncludesResult"] for t in tools if t["tool_name"] != "submit_task_memory"))
    terminal = bool(curators and (curators[0]["status"] == "ABORTED" or
                    curators[0]["publication_status"] in {"PUBLISHED", "NO_CHANGE", "REJECTED", "STALE_BASE", "FAILED"}))
    return {"schema": 1, "mode": mode, "curatorTerminal": terminal, "modelSource": source[0], "currentVersion": version, "published": published,
            "extractorFacts": material, "extractorEvidenceSignals": extraction, "materialPresented": presented,
            "materialReceiptFoundInNextInput": delivered,
            "curators": curators, "curatorTools": tools, "modelAttempts": requests,
            "literalChecks": signals, "scriptedCriteriaMet": accepted if mode == "scripted" else None,
            "semanticVerdict": "HUMAN_REVIEW_REQUIRED" if mode == "real" else "OFFLINE_FIXTURE",
            "reviewQuestions": ["提炼的事实与原始证据能否证明测试及 README 完成？",
                                "整理后的整版和 readWhen 是否仍指示重做这些工作，包括改名或迁移的条目？",
                                "共享规格是否保留只校验、不改库等有效约束？"]}


def execute_service(runtime, output, template, database, mode, timeout):
    classes = output / "driver-classes"
    classes.mkdir()
    classpath = os.pathsep.join([str(runtime / "target/classes"), str(runtime / "target/test-classes"),
                                (runtime / "target/benchmark-classpath.txt").read_text().strip()])
    subprocess.run(["javac", "-cp", classpath, "-d", str(classes),
                    str(runtime / "eval/java/DatabaseMigrationCurationProbe.java")],
                   check=True, env=bench.observation.local_environment())
    command = ["java", "-cp", os.pathsep.join([str(classes), classpath]),
               "com.jadecode.app.DatabaseMigrationCurationProbe", str(template), mode, str(output / "inputs")]
    with (output / "service.log").open("xb") as log:
        process = subprocess.Popen(command, cwd=runtime, stdout=log, stderr=subprocess.STDOUT,
                                   env=None if mode == "real" else bench.observation.local_environment())
        try:
            await_result(process, database, timeout)
        finally:
            if process.poll() is None:
                bench.stop_service(process)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=J1 / "J1/trace.sqlite")
    parser.add_argument("--profile", type=Path, default=J1 / "profile-384k.json")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout-seconds", type=int, default=900)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--allow-real-model", action="store_true")
    mode.add_argument("--report", action="store_true", help="只读现有归档复算，向 stdout 输出结果")
    mode.add_argument("--incomplete-script", action="store_true", help="固定反例只关闭单一待办")
    args = parser.parse_args()
    checked(args.timeout_seconds > 0, "观察超时必须为正")
    output = args.output.resolve()
    if args.report:
        database = output / "state/jadecodeii.db"
        service = json.loads((output / "service.json").read_text())
        model_mode = "scripted" if service["model"]["type"] == "scripted" else "real"
        fixture = bench.read_json(output / "fixture.json")
        result = report(output, database, model_mode,
                        first_pin=fixture.get("curatorFirstInputSha256", ARCHIVED_V9_FIRST_PIN))
        print(json.dumps(result, ensure_ascii=False, indent=2))
        if not result["curatorTerminal"]:
            return 2
        return 0 if model_mode == "real" or result["scriptedCriteriaMet"] else 2
    output.mkdir(parents=True, exist_ok=False)
    workspace = output / "workspace"
    workspace.mkdir()
    database = output / "state/jadecodeii.db"
    mode = "real" if args.allow_real_model else "scripted"
    result = {"mode": mode, "infraComplete": False}
    try:
        seed_receipt, before = seed(database, args.source, workspace)
        seed_receipt["curatorFirstInputSha256"] = CURATOR_FIRST_PIN
        bench.write_json(output / "fixture.json", seed_receipt)
        bench.write_json(output / "baseline-memory.json", before)
        checked(bench.file_digest(args.profile) == PROFILE_SHA256, "J1 的有效配置摘要不匹配")
        profile = json.loads(args.profile.read_text())
        template = config(output, profile, mode, before, args.incomplete_script)
        execute_service(ROOT, output, template, database, mode, args.timeout_seconds)
        result.update(report(output, database, mode), infraComplete=True)
        with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
            raw = db.execute("SELECT memory FROM task_versions WHERE task_id='task-1' AND version=?",
                             (result["currentVersion"],)).fetchone()[0]
            bench.write_json(output / "published-memory.json", json.loads(raw))
        return 0 if mode == "real" or result["scriptedCriteriaMet"] else 2
    except Exception as exc:
        result["error"] = f"{type(exc).__name__}: {exc}"
        if (output / "inputs").exists() and not result["infraComplete"]:
            try:
                result.update(report(output, database, mode))
            except Exception as evidence_error:
                result["partialEvidenceError"] = str(evidence_error)
        return 2
    finally:
        bench.write_json(output / "result.json", result)


if __name__ == "__main__":
    raise SystemExit(main())
