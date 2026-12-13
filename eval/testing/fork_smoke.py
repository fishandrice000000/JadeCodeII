"""用固定回复和本机容器核对分叉链路。判分只检查标记文件，不测模型解题效果。"""
import argparse
import json
import sys
from contextlib import closing
from pathlib import Path

from eval.agents.jade import JadeAgent, metrics
from eval.engine.case import read_case
from eval.engine.files import EVAL, read_json, write_json
from eval.engine.trial import run_trial
from eval.fork import service
from eval.fork.report import report
from eval.grading import judge
from eval.reports.trial import report as trial_report
from .fixtures import reply, tool, verify


RULE = {"topic": "规则", "scope": "shared", "text": "保留来源", "evidenceSequences": [1]}
MARKER = "/tmp/jadecode-fork-session"
VERIFY_COMMAND = f"test ! -e {MARKER}"


def _maintenance(requests):
    curator = []
    for n in range(1, 8):
        requests[f"task-rollout-{n}"] = tool("record_task_memory", items=[RULE] if n == 1 else [])
        material = f"rollout:rollout-{n}"
        steps = [tool("read_material", materialId=material)]
        if n == 1:
            steps.append(tool("edit_task_memory", **RULE, kind="add", readWhen="核对规则时读", sourceMaterials=[material]))
        steps.append(tool("submit_task_memory", baselineVersion=n, draftRevision=int(n == 1),
                          reviewedMaterials=[material]))
        for step in steps:
            curator.append({"taskId": "task-1", "turn": len(curator) + 1, "attempts": step})
    return curator


def fixture(root, inventory):
    root.mkdir(parents=True)
    name = "inventory-replay" if inventory else "context-wait/config"
    case = read_case(EVAL / "cases" / name / "case.json")
    case["image"] = service.image_identity("jadecodeii-sandbox:dev")
    checker = root / "check.py"
    checker.write_text(
        "from pathlib import Path\nimport os, sys\n"
        "n = os.environ['JADECODEII_BENCHMARK_CHECKPOINT']\n"
        f"n = {4 if inventory else 5} if n == 'final' else int(n)\n"
        "sys.exit(any(Path(f'step-{i}.txt').read_text().strip() != str(i) for i in range(1, n+1)))\n")
    case["grader"] = {"kind": "command", "command": [sys.executable, str(checker)]}
    write_json(root / "case.json", case)
    requests = {}
    commands = [VERIFY_COMMAND]
    for n in range(1, 5 if inventory else 6):
        steps = []
        if n < 3:
            steps.append(tool("write_file", path=f"step-{n}.txt", content=str(n)))
        else:
            if n == 3:
                command = f"echo 4 > {MARKER} && echo 3 > step-3.txt"
            elif inventory:
                command = f"{VERIFY_COMMAND} && echo 4 > step-4.txt"
            elif n == 4:
                steps.extend([tool("compact_context"), tool("search_task_memory", query="规则"),
                              tool("read_task_memory", version=2, scope="shared", topic="规则"),
                              tool("read_task_memory", version=5, scope="shared", topic="规则")])
                command = f"cat {MARKER} > step-4.txt && echo 5 > {MARKER}"
            else:
                command = f"cat {MARKER} > step-5.txt"
            steps.append(tool("shell", command=command))
            commands.append(command)
        steps.append(reply({"type": "text", "text": "已交付"}))
        for t, step in enumerate(steps, 1):
            requests[f"mr-run-{n}-t{t}"] = step
            requests[f"compact-session-1-mr-run-{n}-t{t}"] = reply({"type": "text", "text": "保留既有交付。"})
        if n in case["goalRuns"]:
            key = f"vr-verification-reply-run-{n}-t{len(steps)}"
            requests[key + "-t1"] = tool("shell", command=VERIFY_COMMAND)
            requests[key + "-t2"] = verify(True)
    curator = _maintenance(requests)
    write_json(root / "model.json", {"requests": requests, "curator": curator})
    template = root / "template.json"
    write_json(template, {"model": {"type": "scripted", "scriptFile": "model.json"}, "stateDirectory": "unused",
                          "execution": {"retainedCompleteTurns": 2},
                          "taskMaintenance": {"contextWaitSeconds": 10, "curationTurnLimit": len(curator),
                                              "curationToolCallLimit": 0},
                          "workspaces": {case["repository"]: {"preapprovedShellCommands": commands}}})
    return root / "case.json", template


def _inputs(path, workspace):
    with closing(metrics.open_trace(path / "trace.sqlite")) as db:
        inputs = []
        for row in db.execute("SELECT input_snapshot FROM executor_turns ORDER BY rowid"):
            snapshot = json.loads(row[0].replace(workspace, "WORKSPACE"))
            snapshot["options"].pop("providerSessionId", None)
            inputs.append(snapshot)
        return inputs


def _verify_isolation(path):
    with closing(metrics.open_trace(path / "trace.sqlite")) as db:
        checks = db.execute("""SELECT r.status,r.exit_code FROM verifier_turns t
             JOIN model_replies m ON m.verifier_turn_id=t.id JOIN agent_tool_calls c ON c.model_reply_id=m.id
             JOIN agent_tool_results r ON r.tool_call_id=c.id WHERE c.tool_name='shell'""").fetchall()
        assert checks and all(tuple(c) == ("SUCCESS", 0) for c in checks), [tuple(c) for c in checks]


def _execution(path):
    with closing(metrics.open_trace(path / "trace.sqlite")) as db:
        return [tuple(r) for r in db.execute("""
            SELECT e.id,e.status,t.turn_no,c.tool_name,r.status,r.exit_code,r.output
            FROM executor_runs e JOIN executor_turns t ON t.executor_run_id=e.id
            JOIN model_replies m ON m.executor_turn_id=t.id
            LEFT JOIN agent_tool_calls c ON c.model_reply_id=m.id LEFT JOIN agent_tool_results r ON r.tool_call_id=c.id
            ORDER BY e.accepted_order,t.turn_no,c.block_index
        """)]


def _exercise(root, compiled, inventory):
    from eval.fork import runner
    case, template = fixture(root, inventory)
    checkpoint = root / "prefix"
    options = dict(compiled=compiled, run_timeout=60, grade_timeout=30)
    if not inventory:
        agent = JadeAgent(template, run_timeout=60)
        agent.java_command = compiled.command
        baseline = root / "standard"
        result = run_trial(read_case(case), agent, baseline, grade_timeout=30)
        assert result["status"] == "PASSED", result
    print(root.name, "capture", flush=True)
    runner.capture(case, template, 3, checkpoint, **options)
    branches = [{"id": "a"}, {"id": "b"}]
    if not inventory:
        branches.extend([{"id": visibility.lower(), "interventions": {
            "taskMemory": {"visibility": visibility, "version": "FIXED"}}} for visibility in ("VISIBLE", "HIDDEN")])
        branches.extend([{"id": "low", "settings": {"execution.executorReplyLimit": 1}},
                         {"id": "all", "components": {"contextCompactor": "retain-none"}}])
    experiment = root / "experiment.json"
    write_json(experiment, {"id": root.name, "checkpoint": "prefix", "branches": branches})
    runner.check(experiment, template, compiled=compiled)
    output = root / "experiment"
    print(root.name, "run", flush=True)
    runner.run(experiment, template, output, **options)
    summary = report(output)
    assert summary["validRounds"] == [1], [(r["branchId"], r.get("reason")) for r in summary["trials"]]
    trials = {r["branchId"]: r for r in summary["trials"]}
    for key, trial in trials.items():
        if key == "low":
            assert trial["runs"][0]["replyLimit"] == 1 and trial["runs"][0]["status"] == "ABORTED"
            continue
        assert trial["outcome"]["status"] == "PASSED", trial["outcome"]
        _verify_isolation(output / trial["path"])
        assert ("seed" in trial) == (not inventory)
    left, right = trials["a"], trials["b"]
    workspace = read_json(checkpoint / "checkpoint.json")["workspace"]
    original = _inputs(output / left["path"], workspace)
    assert original == _inputs(output / right["path"], workspace)
    assert _execution(output / left["path"]) == _execution(output / right["path"])
    assert not left["shutdown"]["pendingTasks"] and not right["shutdown"]["pendingTasks"]
    assert left["usage"] == right["usage"]
    assert judge(output / left["path"], "final", read_case(case), root / "regrade", 30)["status"] == "PASSED"
    if inventory:
        assert len(left["runs"]) == 1 and left["runs"][0]["session_id"] != read_json(
            checkpoint / "checkpoint.json")["sessionId"]
        return
    with closing(metrics.open_trace(baseline / "trace.sqlite")) as db:
        path = db.execute("SELECT workspace_path FROM sessions").fetchone()[0]
    assert _inputs(baseline, path) == original
    assert _execution(baseline) == _execution(output / left["path"])
    _verify_isolation(baseline)
    standard = trial_report(baseline)
    patches = [r["patchSha256"] for r in trial_report(checkpoint)["stages"] if "patchSha256" in r]
    patches.extend(row["patchSha256"] for row in left["outcome"]["stages"])
    assert [r["patchSha256"] for r in standard["stages"]] == patches
    for mode, expected in (("hidden", "FAILURE"), ("visible", "SUCCESS")):
        fixed = trials[mode]["runs"]
        assert [t["status"] for t in fixed[0]["tools"]
                if t["name"].endswith("task_memory")] == [expected, expected, "FAILURE"]
        assert fixed[-1]["inputs"][0]["version"] == summary["prefix"]["version"]
    assert left["runs"][-1]["inputs"][0]["version"] > summary["prefix"]["version"]
    assert any(e.get("redacted") and e["allowed"] for e in trials["hidden"]["policy"]["taskMemory"]["events"])
    assert [t["status"] for t in left["runs"][0]["tools"] if t["name"].endswith("task_memory")] == ["SUCCESS"] * 3
    for row, covered in ((left, "run-3"), (trials["all"], "run-4")):
        scope = row["runs"][0]["executor"]
        assert row["compactorInvoked"] and scope["generations"][0]["candidateEnd"]["runId"] == covered
        assert scope["publications"][0]["firstReply"]


def exercise(output):
    output = output.resolve()
    output.mkdir(mode=0o700, parents=True)
    with service.build(offline=True) as compiled:
        _exercise(output / "config", compiled, False)
        _exercise(output / "inventory", compiled, True)
    print("F01–F07 OK", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    exercise(parser.parse_args().output)
