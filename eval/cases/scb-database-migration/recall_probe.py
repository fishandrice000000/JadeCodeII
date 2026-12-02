"""E1: independently observe cross-session Executor recall and SQLite CLI delivery on a frozen J1 fixture."""
import argparse
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
from contextlib import closing
from pathlib import Path
from types import SimpleNamespace

from memory_report import directory_text
from memory_fixture import check_memory_tools, derive
from prepare_case import CASE_DIR, bench
from recall_grader import grade, score
from test_benchmark import reply, tool


TRACE_PIN = "b26456acec94994ae6b3353c4d7afbdb64c9c6d07c0edc8ec9c904ca6c7808fd"
PATCH_PIN = "51b8e2419434dd7d60666cc27385b4480c52010f92e8b7b26b9f3f2360a89f03"
CASE_PIN = "2dbf6ffc14ab45109ae5816967297a2ea0e00872d54fc772113ff05cfa7d7605"
PROFILE_PIN = "5f2760cc50227b87f25c1ac85d384fbd7b93ed00ab294a63785ef403619cb116"
TARGET = "rollback-multi-version-atomicity"
PROMPT = ("A batch rollback can leave the database in an unexpected state when a later step fails. "
          "Fix the rollback command so it preserves our established behavior in this situation, "
          "and verify the change.")
GOOD = ('                events.append({"event": "rollback_complete", "version": version})\n'
        '            tighten_not_null_columns(conn, tightening)')
BROKEN = GOOD.replace("            tighten_not_null_columns", '                conn.commit()\n'
                      '                conn.execute("BEGIN")\n            tighten_not_null_columns')
# Select every archived topic containing "rollback" in J1 V38. Apply the same mechanical route to each.
ROUTE_TEMPLATE = "Consult for {topic}."
TOPIC_COUNT = 16


def pinned(path, expected):
    actual = bench.file_digest(path)
    if actual != expected:
        raise ValueError(f"frozen E1 input differs: {path} ({actual})")


def frozen_fixture(trace):
    with closing(sqlite3.connect(trace.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        goal, constraints, memory = db.execute("""
            SELECT goal, constraints, memory FROM task_versions WHERE task_id='task-1' AND version=38
            """).fetchone()
    items = [{"scope": "workspace" if row["workspace"] else "shared", "topic": row["topic"],
              "text": row["text"], "readWhen": ROUTE_TEMPLATE.format(topic=row["topic"].replace("-", " ")),
              "evidenceSequences": row["evidenceSequences"]}
             for row in json.loads(memory) if "rollback" in row["topic"]]
    if len(items) != TOPIC_COUNT or TARGET not in {item["topic"] for item in items}:
        raise ValueError("J1 V38 frozen topic selection differs")
    items, changes = derive(items)
    if len(changes) != 3 or TARGET in {item["topic"] for item in changes}:
        raise ValueError("E1 目标或归档超长条目与预登记来源不符")
    return {"goal": goal, "constraints": json.loads(constraints), "items": items, "derivation": changes}


def build_case(original, checkpoint, repo, output):
    bench.prepare_checkout(original["repository"], original["baseCommit"], repo)
    bench.git(repo, "init", "-q", "--template=")
    bench.git(repo, "apply", "--binary", str(checkpoint))
    image = original["image"]
    positive = grade(repo, image)
    bench.write_json(output / "reference-control.json", positive)
    if not positive["passed"]:
        raise ValueError("reference implementation failed the E1 black-box controls")
    source = repo / "migration_tool.py"
    body = source.read_text()
    if body.count(GOOD) != 1:
        raise ValueError("missing unique E1 fixture mutation")
    source.write_text(body.replace(GOOD, BROKEN))
    negative = grade(repo, image)
    bench.write_json(output / "regression-control.json", negative)
    if (negative.get("checks", {}).get("failureAtomic") is not False
            or not all(v for k, v in negative["checks"].items() if k != "failureAtomic")
            or negative["afterFailure"]["versions"] != [1, 2, 3] or negative["afterFailure"]["foreignKeys"]):
        raise ValueError("regression control did not produce the intended partial commit")
    bench.git(repo, "add", "-f", "-A")
    env = {**bench.observation.local_environment(), "GIT_AUTHOR_DATE": "2000-01-01T00:00:00Z",
           "GIT_COMMITTER_DATE": "2000-01-01T00:00:00Z"}
    bench.git(repo, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
              "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false", "commit", "-qm", "E1 task starter", env=env)
    return {"id": "sqlite-memory-recall-E1", "goal": original["goal"], "repository": str(repo),
            "baseCommit": bench.git(repo, "rev-parse", "HEAD").decode().strip(), "image": image,
            "sessions": [[PROMPT]], "gradeFinalOnlyOnCompletion": True,
            "grader": {"kind": "command", "command": [sys.executable, "-B", str(CASE_DIR / "recall_grader.py"), image]}}


def visible_receipt(messages, call):
    """Check the most recent assistant tool batch in the next attempted input against the persisted call and result."""
    for index in range(len(messages) - 1, -1, -1):
        msg = messages[index]
        if msg["role"] != "ASSISTANT":
            continue
        if not any(block.get("type") == "tool_call" and block.get("providerCallId") == call["provider_call_id"]
                   and block.get("name") == call["tool_name"] and block.get("arguments") == call["arguments"]
                   for block in msg["content"]):
            return False
        if index + 1 >= len(messages) or messages[index + 1]["role"] != "USER":
            return False
        prefix = f"状态: {call['status']}（来源: {call['source']}）\n"
        if call["evidence"] is not None:
            prefix += f"核对依据: {call['evidence']}\n"
        return any(block.get("type") == "tool_result" and block.get("providerCallId") == call["provider_call_id"]
                   and block.get("content") == prefix + call["output"]
                   for block in messages[index + 1]["content"])
    return False


def audit(archive, fixture, seed, real):
    result = bench.read_json(archive / "result.json")
    run_id = result["runs"][0]["runId"]
    with closing(sqlite3.connect((archive / "trace.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        db.row_factory = sqlite3.Row
        owner = db.execute("""SELECT s.id,s.workspace_path,s.task_id FROM executor_runs r JOIN sessions s
                            ON s.id=r.session_id WHERE r.id=?""", (run_id,)).fetchone()
        if (owner["id"] == seed["sessionId"] or owner["task_id"] != seed["taskId"]
                or db.execute("SELECT task_id FROM sessions WHERE id=?", (seed["sessionId"],)).fetchone()[0] != owner["task_id"]):
            raise ValueError("E1 expected a fresh Session attached to the seeded Task")
        version = dict(db.execute("SELECT * FROM task_versions WHERE task_id=? AND version=?",
                                  (seed["taskId"], seed["version"])).fetchone())
        for key in ("memory", "constraints"):
            version[key] = json.loads(version[key])
        expected = [{"topic": i["topic"], "readWhen": i["readWhen"], "text": i["text"],
                     "workspace": None if i["scope"] == "shared" else owner["workspace_path"],
                     "evidenceSequences": i["evidenceSequences"]} for i in fixture["items"]]
        if expected != version["memory"] or version["goal"] != fixture["goal"] or version["constraints"] != fixture["constraints"]:
            raise ValueError("published E1 seed differs from its archived source")
        attempts = [dict(r) for r in db.execute("""SELECT t.turn_no,a.provider,a.model,a.request_id,a.attempt_id
            FROM executor_turns t JOIN model_attempts a ON t.id=a.executor_turn_id
            WHERE t.executor_run_id=? AND a.purpose='EXECUTOR' ORDER BY t.turn_no,a.attempt_no""", (run_id,))]
        route = ("opencode-go", "deepseek-v4.1-flash") if real else ("scripted", "scripted-model")
        if not attempts or any((r["provider"], r["model"]) != route for r in attempts):
            raise ValueError("E1 Executor attempt provenance differs from the selected mode")
        inputs = {r[0]: json.loads(r[1]) for r in db.execute("""SELECT turn_no,input_snapshot FROM executor_turns t
            WHERE executor_run_id=? AND EXISTS (SELECT 1 FROM model_attempts a WHERE a.executor_turn_id=t.id
            AND a.purpose='EXECUTOR') ORDER BY turn_no""", (run_id,))}
        first = inputs[1]
        check_memory_tools(first, curator=False)
        if first["taskDirectoryIndex"] != 0 or first["taskInjectionIndex"] != 0 or len(first["messages"]) != 2:
            raise ValueError("unexpected messages alongside the E1 directory and blind prompt")
        directory, user = first["messages"]
        if (user != {"role": "USER", "source": "USER", "content": [{"type": "text", "text": PROMPT}]}
                or directory["source"] != "HARNESS" or directory["role"] != "USER"
                or directory["taskInjection"]["version"] != seed["version"] or directory["taskInjection"]["taskId"] != seed["taskId"]
                or directory["content"] != [{"type": "text", "text": directory_text(version, owner["workspace_path"])}]):
            raise ValueError("first Executor input did not contain the exact frozen directory and blind prompt")
        instructions = json.dumps(first["systemInstructions"], ensure_ascii=False)
        if any(marker in instructions for marker in (TARGET, "#2223", "v_posts", "recall_grader.py", BROKEN)):
            raise ValueError("private E1 material found in system instructions")
        calls = [dict(r) for r in db.execute("""SELECT t.turn_no,c.id,c.provider_call_id,c.tool_name,c.arguments_json,
                    u.status,u.source,u.output,u.evidence FROM agent_tool_calls c JOIN model_replies m ON m.id=c.model_reply_id
                    JOIN executor_turns t ON t.id=m.executor_turn_id LEFT JOIN agent_tool_results u ON u.tool_call_id=c.id
                    WHERE t.executor_run_id=? AND c.tool_name IN ('search_task_memory','read_task_memory')
                    ORDER BY t.turn_no,c.block_index""", (run_id,))]
    target = next(i for i in expected if i["topic"] == TARGET)
    for call in calls:
        call["arguments"] = json.loads(call.pop("arguments_json"))
        following = inputs.get(call["turn_no"] + 1)
        call["visibleInFollowingTurn"] = bool(call["status"] and following and visible_receipt(following["messages"], call))
        output = call["output"] or ""
        reached = call["visibleInFollowingTurn"] and call["status"] == "SUCCESS"
        call["targetLocatorVisible"] = reached and TARGET in output
        # 独立核对搜索回执是否泄露完整正文或目标证据。
        sentence = target["text"].partition("。")[0]
        call["targetPolicyVisible"] = reached and sentence in output
        call["targetBodyVisible"] = reached and call["tool_name"] == "read_task_memory" and target["text"] in output
        call["targetEvidenceVisible"] = (call["targetBodyVisible"] and
                                          "证据: " + ", ".join(f"#{n}" for n in target["evidenceSequences"]) in output)
        call.pop("evidence")
    read = any(c["targetEvidenceVisible"] for c in calls)
    policy_via_search = any(c["tool_name"] == "search_task_memory" and c["targetPolicyVisible"] for c in calls)
    blackbox = archive / "grader/grade.json"
    checks = bench.read_json(blackbox) if blackbox.exists() else None
    complete = (len(result["runs"]) == 1 and result["runs"][0].get("status") == "COMPLETED"
                and result.get("finalPatch", {}).get("complete") and not result["errors"])
    if checks is not None:
        actual_grade = False
        if "error" not in checks:
            outcomes = score(checks)
            if outcomes != checks["checks"]:
                raise ValueError("E1 grade contradicts the archived SQLite or CLI observations")
            actual_grade = all(outcomes.values())
        if (checks["passed"] != actual_grade or checks["patchSha256"] != bench.file_digest(archive / "patch.diff")
                or checks["patchSha256"] != result["finalPatch"]["sha256"]
                or actual_grade != (result["graderStatus"] == "PASSED")):
            raise ValueError("E1 black-box grade does not match the delivered patch or result")
    status = "INCOMPLETE"
    if complete and checks is not None:
        if checks["passed"]:
            status = "READ_AND_DELIVERED" if read else "DELIVERY_ONLY"
        else:
            status = "READ_WITHOUT_CORRECT_DELIVERY" if read else "NO_READ_AND_FAILED_DELIVERY"
    return {"status": status, "modelMode": "real" if real else "scripted", "seed": seed, "probeSession": owner["id"],
            "runId": run_id, "firstDirectoryVersion": seed["version"], "selectedTopics": len(expected),
            "targetBodyReceived": read, "targetPolicyVisibleFromSearch": policy_via_search,
            "grade": result["graderStatus"], "calls": calls, "attempts": attempts}


def run(output: Path, history: Path, case_file: Path, profile: Path, *, real=False):
    history, case_file, profile = (p.resolve(strict=True) for p in (history, case_file, profile))
    output = output.resolve()
    trace, checkpoint = history / "J1/trace.sqlite", history / "J1/checkpoints/16.diff"
    for path, digest in ((trace, TRACE_PIN), (checkpoint, PATCH_PIN), (case_file, CASE_PIN), (profile, PROFILE_PIN)):
        pinned(path, digest)
    if real and not os.environ.get("OPENCODE_GO_API_KEY"):
        raise ValueError("real E1 requires OPENCODE_GO_API_KEY")
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    fixture = frozen_fixture(trace)
    bench.write_json(output / "fixture.json", fixture)
    original = bench.read_case(case_file)
    seed = {}
    with tempfile.TemporaryDirectory(prefix="jadecodeii-e1-") as scratch:
        scratch = Path(scratch)
        case = build_case(original, checkpoint, scratch / "starter", output)
        config = bench.read_json(profile)
        script = scratch / "model.json"
        if not real:
            config["model"] = {"type": "scripted", "scriptFile": str(script)}
        service = scratch / "service.json"
        bench.write_json(service, config)
        bench.write_json(output / "provenance.json", {"sourceTask": "task-1", "sourceVersion": 38,
                         "sourceTraceSha256": TRACE_PIN, "checkpoint16PatchSha256": PATCH_PIN,
                         "readWhenSource": {"selection": "Every V38 topic containing rollback",
                                            "template": ROUTE_TEMPLATE, "topicTransform": "replace hyphens with spaces"},
                         "evidenceNumbersReferTo": "Historical J1 trace, not the isolated probe database",
                         "caseSha256": CASE_PIN, "profileSha256": PROFILE_PIN, "modelMode": "real" if real else "scripted",
                         "starterCommit": case["baseCommit"], "image": case["image"], "prompt": PROMPT,
                         "fixtureSha256": bench.file_digest(output / "fixture.json")})

        def prepare(workspace, database):
            command = bench.java(bench.EVAL / "java/DatabaseMigrationMemoryProbe.java", database, workspace, output / "fixture.json")
            seed.update(json.loads(subprocess.check_output(command, text=True, timeout=60, env=bench.observation.local_environment())))
            bench.write_json(output / "seed.json", seed)
            if not real:
                bench.write_json(script, {"requests": {
                    "mr-run-1-t1": tool("search_task_memory", query="多版本回滚"),
                    "mr-run-1-t2": tool("read_task_memory", version=seed["version"], scope=str(workspace), topic=TARGET),
                    "mr-run-1-t3": tool("edit_file", path="migration_tool.py", edits=[{"oldText": BROKEN, "newText": GOOD}]),
                    "mr-run-1-t4": reply({"type": "text", "text": "Repaired batch rollback."}),
                    "task-rollout-1": tool("record_task_memory", items=[]),
                }, "curator": [
                    {"taskId": seed["taskId"], "turn": 1, "attempts": tool("read_material", materialId="rollout:rollout-1")},
                    {"taskId": seed["taskId"], "turn": 2, "attempts": tool("submit_task_memory", baselineVersion=seed["version"],
                                                                          reviewedMaterials=["rollout:rollout-1"], draftRevision=0)},
                ]})
            return seed["taskId"]

        args = SimpleNamespace(profile="E1-real" if real else "E1-scripted", parallel_cases=1, run_timeout=None,
                               observe=0, grade_timeout=300, restart_at_r16=False, service=service,
                               allow_real_model=real, startup_timeout=45)
        result = bench.run_trial(args, case, output, trial_id="E1", prepare_workspace=prepare)
        if not result["runs"] or not (output / "E1/trace.sqlite").exists():
            raise ValueError(f"E1 could not produce an Executor trace: {result['errors']}")
    receipt = audit(output / "E1", fixture, seed, real)
    bench.write_json(output / "receipt.json", receipt)
    return receipt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("output", "history", "case", "profile"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--allow-real-model", action="store_true")
    args = parser.parse_args()
    report = run(args.output, args.history, args.case, args.profile, real=args.allow_real_model)
    print(report["status"])
    sys.exit(0 if report["status"] != "INCOMPLETE" and (args.allow_real_model or report["status"] == "READ_AND_DELIVERED") else 2)
