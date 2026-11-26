"""以固定模型、正式服务和本机 Sandbox 镜像验收 Benchmark 归档。"""

import csv
import json
import subprocess
import sys
import tempfile
from contextlib import closing
from pathlib import Path
from unittest.mock import Mock, patch

import benchmark as bench
import benchmark_metrics as metrics


def reply(*content):
    return [{"reply": {"content": content, "inputTokens": 12, "stopReason": "end_turn"}}]


def tool(name, **arguments):
    return reply({"type": "toolCall", "providerCallId": f"call-{name}", "name": name, "arguments": arguments})


def decision(required):
    return tool("record_delivery_decision", requiresDelivery=required, reason="固定判定")


def verify(passed):
    return tool("submit_verification_report", passed=passed, summary="固定验收", evidence=["固定证据"])


def delivery_script(output):
    submit = tool("submit_verification", goal="交付 app.txt", acceptanceCriteria=["内容为 ok"])
    return {
        "delivery-run-1-t1": decision(True),
        "mr-run-1-t1": submit if output == "ok" else tool("write_file", path="app.txt", content=output),
        "vr-verification-call-run-1-t1-b0-t1": verify(False),
        "mr-run-1-t2": tool("write_file", path="app.txt", content=output),
        "mr-run-1-t3": submit,
        "vr-verification-call-run-1-t3-b0-t1": verify(True),
    }


def continuation_script():
    requests = {
        "delivery-run-1-t1": decision(False),
        "mr-run-1-t1": reply({"type": "text", "text": "已确认规则"}),
        "task-rollout-1": tool("record_task_memory", items=[
            {"topic": "结算规则", "scope": "shared", "text": "输出 ok，规则编号 benchmark-rule-42",
             "evidenceSequences": [1]}
        ]),
        "delivery-run-2-t1": decision(False),
        "mr-run-2-t1": tool("write_file", path="app.txt", content="ok"),
        "mr-run-2-t2": reply({"type": "text", "text": "完成"}),
    }
    curator = [
        {"taskId": "task-1", "turn": 1, "attempts": tool("read_material", materialId="rollout:rollout-1")},
        {"taskId": "task-1", "turn": 2, "attempts": tool(
            "submit_task_memory", baselineVersion=1, reviewedMaterials=["rollout:rollout-1"], changes=[
                {"kind": "add", "topic": "结算规则", "scope": "shared",
                 "text": "输出 ok，规则编号 benchmark-rule-42", "evidenceSequences": [1],
                 "sourceMaterials": ["rollout:rollout-1"]}
            ])},
    ]
    return {"requests": requests, "curator": curator}


def run_benchmark(root, repository, profile, script, limit, sessions):
    config = root / f"{profile}-service.json"
    case = root / f"{profile}-case.json"
    model = root / f"{profile}-model.json"
    bench.write_json(model, script)
    bench.write_json(config, {
        "stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": model.name},
        "execution": {"executorReplyLimit": limit}, "taskMaintenance": {"contextWaitSeconds": 3},
    })
    bench.write_json(case, {
        "id": profile, "repository": str(repository), "baseCommit": "HEAD",
        "goal": "验收 Benchmark", "sessions": sessions,
        "grader": {"kind": "command", "command": [sys.executable, "{caseDir}/grader.py"]},
        **({"publishAfterSession": 1} if profile == "continuation" else {}),
        **({"gradeAfterRuns": [1]} if profile == "same-session" else {}),
    })
    batch = root / "results"
    subprocess.run([
        sys.executable, str(bench.EVAL / "benchmark.py"), "run",
        "--offline", "--service", str(config), "--case", str(case), "--batch", str(batch),
        "--profile", profile, "--run-timeout", "20", "--observe", "3",
    ], check=True, timeout=150)
    paths = [path for path in batch.glob("*/result.json") if json.loads(path.read_text())["profile"] == profile]
    assert len(paths) == 1
    result = bench.read_json(paths[0])
    folder = paths[0].parent
    assert result["errors"] == []
    for name in ("manifest.json", "trace.sqlite", "patch.diff", "grader.log", "service.log"):
        assert (folder / name).is_file(), name
    assert result["trace"] == metrics.collect(folder / "trace.sqlite")
    with closing(metrics.open_trace(folder / "trace.sqlite")) as db:
        assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
        if profile == "continuation":
            first_input = db.execute("""
                SELECT input_snapshot FROM executor_turns WHERE executor_run_id = 'run-2' AND turn_no = 1
            """).fetchone()[0]
            assert "benchmark-rule-42" in first_input
        if profile == "same-session":
            first_input = db.execute("""
                SELECT input_snapshot FROM executor_turns WHERE executor_run_id = 'run-2' AND turn_no = 1
            """).fetchone()[0]
            assert "same-session-user-cue" in first_input
            assert (folder / "checkpoints/1.diff").is_file()
            assert (folder / "checkpoints/1.log").is_file()
    return result


def check_swebench_adapter(root, repository):
    instance_id = "example__example-1"
    dataset = root / "verified.json"
    case_file = root / "swebench-case.json"
    bench.write_json(dataset, [
        {"instance_id": instance_id, "base_commit": "HEAD", "problem_statement": "修复公开题目",
         "test_patch": "独立测试", "patch": "参考补丁"}
    ])
    bench.write_json(case_file, {
        "id": "public-task", "repository": str(repository), "goal": "公开题目",
        "grader": {"kind": "swebench", "datasetFile": dataset.name, "instanceId": instance_id},
    })
    case = bench.read_case(case_file)
    prompt = case["sessions"][0][0]
    assert prompt.startswith("修复公开题目") and "参考补丁" not in prompt
    archive = root / "swebench-adapter"
    archive.mkdir()
    (archive / "patch.diff").write_text("试次补丁\n", encoding="utf-8")

    def fake_grader(command, directory, log, environment, seconds):
        assert command[1:3] == ["-m", "swebench.harness.run_evaluation"]
        assert directory == archive
        assert command[command.index("--run_id") + 1] == archive.name
        assert "DEEPSEEK_API_KEY" not in environment
        predictions = bench.read_json(Path(command[command.index("--predictions_path") + 1]))
        assert predictions["instance_id"] == instance_id and predictions["model_patch"] == "试次补丁\n"
        report = directory / "logs/run_evaluation" / archive.name / "jadecodeii" / instance_id / "report.json"
        report.parent.mkdir(parents=True)
        bench.write_json(report, {instance_id: {"resolved": True}})
        return 0

    with patch.object(bench, "run_grader", side_effect=fake_grader):
        assert bench.grade(case, archive, root, 10) == "PASSED"


def check_poll_retry():
    process = Mock()
    process.poll.return_value = None
    terminal = {"status": "COMPLETED"}
    with patch.object(bench, "request", side_effect=[TimeoutError("单次读超时"), terminal]) as call:
        assert bench.await_run(process, "http://127.0.0.1", "run-1", 2) == terminal
        assert call.call_count == 2


def main():
    check_poll_retry()
    with tempfile.TemporaryDirectory(prefix="jadecodeii-benchmark-smoke-") as temporary:
        root = Path(temporary)
        repository = root / "source"
        repository.mkdir()
        (repository / "README.md").write_text("Benchmark fixture\n", encoding="utf-8")
        bench.git(repository, "init", "-q")
        bench.git(repository, "add", "README.md")
        bench.git(repository, "-c", "user.name=Benchmark", "-c", "user.email=benchmark@example.invalid",
                  "commit", "-qm", "Fixture")
        check_swebench_adapter(root, repository)
        (root / "grader.py").write_text(
            "import os\nfrom pathlib import Path\n"
            "p = Path('app.txt')\n"
            "expected = 'draft' if os.environ.get('JADECODEII_BENCHMARK_CHECKPOINT') == '1' else 'ok'\n"
            "raise SystemExit(0 if p.is_file() and p.read_text() == expected else 1)\n",
            encoding="utf-8")
        success = run_benchmark(root, repository, "repair", {"requests": delivery_script("ok")}, 8, [["提交交付"]])
        run = success["trace"]["tasks"][0]["runs"][0]
        assert success["status"] == "PASSED"
        assert [item["passed"] for item in run["verifications"]] == [0, 1]
        assert all(item["model"]["replies"] == 1 for item in run["verifications"])
        assert run["work_ms"] is not None and run["total_ms"] >= run["work_ms"]
        assert any(item["image_identity"].startswith("sha256:") for item in run["sandboxes"])

        exhausted = run_benchmark(root, repository, "cap", {"requests": delivery_script("draft")}, 1, [["提交交付"]])
        run = exhausted["trace"]["tasks"][0]["runs"][0]
        assert exhausted["status"] == "RUN_ABORTED" and exhausted["graderStatus"] == "FAILED"
        assert run["model"]["replies"] == run["reply_limit"] == 1
        assert run["quota_exhausted"]

        continuation = run_benchmark(root, repository, "continuation", continuation_script(), 8,
                                     [["确认共享规则，输出 ok"], ["按上一阶段确认的规则生成 app.txt"]])
        task = continuation["trace"]["tasks"][0]
        assert continuation["status"] == "PASSED"
        assert continuation["publicationGate"]["status"] == "COVERED"
        assert continuation["taskObservation"]["status"] == "COVERED"
        assert len(task["runs"]) == 2
        assert task["runs"][1]["task_waits"][0]["taskVersionUsed"] >= 2
        assert any(run["publication_status"] == "PUBLISHED" and run["model"]["replies"] == 2
                   for run in task["curations"])
        script = continuation_script()
        script["requests"]["mr-run-1-t1"] = tool("write_file", path="app.txt", content="draft")
        script["requests"]["mr-run-1-t2"] = reply({"type": "text", "text": "初稿完成"})
        script["requests"]["mr-run-2-t1"] = tool("write_file", path="app.txt", content="ok", expectedContent="draft")
        same = run_benchmark(root, repository, "same-session", script, 8,
                             [["请先准备初稿 same-session-user-cue", "直接交付最终版本"]])
        assert same["status"] == "PASSED"
        assert same["checkpointGrades"] == {"1": "PASSED"}
        assert [(run["sessionId"], run["promptNumber"]) for run in same["runs"]] == [
            ("session-1", 1), ("session-1", 2)]
        assert len({run["runId"] for run in same["runs"]}) == 2
        assert all(run["task_waits"][0]["trigger"] == "INITIAL_CONTEXT_LOAD"
                   for run in same["trace"]["tasks"][0]["runs"])
        with (root / "results/summary.csv").open(encoding="utf-8") as report:
            assert {row["status"] for row in csv.DictReader(report)} == {"PASSED", "RUN_ABORTED"}


if __name__ == "__main__":
    main()
