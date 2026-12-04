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
    return [{"reply": {"content": content, "inputTokens": 12, "cacheReadTokens": 8, "cacheWriteTokens": 0,
                       "outputTokens": 4, "stopReason": "end_turn"}}]


def tool(name, **arguments):
    return reply({"type": "toolCall", "providerCallId": f"call-{name}", "name": name, "arguments": arguments})


def verify(passed):
    return tool("submit_verification_report", passed=passed, summary="固定验收", evidence=["固定证据"])


def delivery_script(output):
    complete = reply({"type": "text", "text": "已完成本次交付"})
    return {
        "mr-run-1-t1": complete if output == "ok" else tool("write_file", path="app.txt", content=output),
        "vr-verification-reply-run-1-t1-t1": verify(False),
        "mr-run-1-t2": tool("write_file", path="app.txt", content=output),
        "mr-run-1-t3": complete,
        "vr-verification-reply-run-1-t3-t1": verify(True),
    }


def continuation_script():
    requests = {
        "mr-run-1-t1": reply({"type": "text", "text": "已确认规则"}),
        "task-rollout-1": tool("record_task_memory", items=[
            {"topic": "结算规则", "scope": "shared", "text": "输出 ok，规则编号 benchmark-rule-42",
             "evidenceSequences": [1]}
        ]),
        "mr-run-2-t1": tool("search_task_memory", query="结算"),
        "mr-run-2-t2": tool("read_task_memory", version=2, scope="shared", topic="结算规则"),
        "mr-run-2-t3": tool("write_file", path="app.txt", content="ok"),
        "mr-run-2-t4": reply({"type": "text", "text": "完成"}),
    }
    curator = [
        {"taskId": "task-1", "turn": 1, "attempts": tool("read_material", materialId="rollout:rollout-1")},
        {"taskId": "task-1", "turn": 2, "attempts": tool(
            "edit_task_memory", kind="add", topic="结算规则", scope="shared", readWhen="写交付输出前查看",
            text="输出 ok，规则编号 benchmark-rule-42", evidenceSequences=[1], sourceMaterials=["rollout:rollout-1"])},
        {"taskId": "task-1", "turn": 3, "attempts": tool(
            "submit_task_memory", baselineVersion=1, draftRevision=1, reviewedMaterials=["rollout:rollout-1"])},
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
        **({"goalRuns": [1]} if profile in {"repair", "cap"} else {}),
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
        assert db.execute("PRAGMA foreign_key_check").fetchone() is None
        usage = result["trace"]["tokenUsage"]["total"]
        assert usage["attempts"] == db.execute("SELECT count(*) FROM model_attempts").fetchone()[0]
        assert usage["cache_eligible_read_tokens"] == db.execute(
            "SELECT sum(cache_read_tokens) FROM model_attempt_usage").fetchone()[0]
        assert usage["cache_eligible_input_tokens"] == db.execute(
            "SELECT sum(input_tokens + cache_read_tokens + cache_write_tokens) FROM model_attempt_usage"
        ).fetchone()[0]
        if profile == "continuation":
            first_input = db.execute("""
                SELECT input_snapshot FROM executor_turns WHERE executor_run_id = 'run-2' AND turn_no = 1
            """).fetchone()[0]
            assert "写交付输出前查看" in first_input and "benchmark-rule-42" not in first_input
            reads = result["trace"]["tasks"][0]["runs"][1]["tool_readbacks"]
            assert [(entry["tool_name"], entry["status"]) for entry in reads] == [
                ("search_task_memory", "SUCCESS"), ("read_task_memory", "SUCCESS")]
            after_read = db.execute("""
                SELECT input_snapshot FROM executor_turns WHERE executor_run_id = 'run-2' AND turn_no = 3
            """).fetchone()[0]
            assert "benchmark-rule-42" in after_read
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


def check_long_notice():
    elapsed = 0.0
    archive_writes = []
    run = {"runId": "run-1", "acceptedAtMs": 1_000}
    result = {"trialId": "check-long-notice", "runs": [run]}
    saved = bench.observation.TrialObservation(None, None, result,
                                               lambda: archive_writes.append((elapsed, len(result["runNotices"]))))
    process = Mock(pid=42, returncode=None)
    process.poll.return_value = None

    def advance(seconds):
        nonlocal elapsed
        elapsed += seconds

    def sample(event, process, reachable):
        saved.next_sample = elapsed + 60
        return {"atMs": 1_000 + round(elapsed * 1000), "errors": [],
                "run": {"status": "RUNNING", "activity": "TOOL_IN_FLIGHT", "lastProgressAtMs": 1_000}}

    def respond(address, method, path):
        assert method == "GET" and path == "/runs/run-1"
        return {"runId": "run-1", "status": "RUNNING" if elapsed < 1_920 else "COMPLETED"}

    with (patch.object(bench.time, "monotonic", side_effect=lambda: elapsed),
          patch.object(bench.time, "sleep", side_effect=advance),
          patch.object(bench.observation, "now_ms", return_value=1_000),
          patch.object(saved, "sample", side_effect=sample), patch.object(bench, "request", side_effect=respond)):
        saved.accepted(run)
        terminal = bench.await_run(process, "http://127.0.0.1", "run-1", None, on_poll=saved.poll)
    assert terminal == {"runId": "run-1", "status": "COMPLETED"}
    notice, = result["runNotices"]
    assert notice["runId"] == "run-1" and notice["afterSeconds"] == 1_800
    assert notice["activity"]["lastProgressAtMs"] == 1_000 and (1_800, 1) in archive_writes


def check_lost_terminal_receipt():
    for status in ("COMPLETED", "ABORTED", "RUNNING"):
        result = {"runs": [{"runId": "run-5"}], "trace": {"tasks": [{"runs": [
            {"id": "run-5", "status": status, "status_reason": None},
        ]}]}}
        with patch.object(bench, "record_run_progress") as capture:
            bench.reconcile_run_progress(None, result, None, None, "base", None)
        assert result["runs"][0]["status"] == status
        assert capture.call_count == int(status == "COMPLETED")


def check_usage_formula():
    attempt = {"provider": "opencode-go", "attempt_no": 1, "status": "OK", "adopted": False,
               "input_tokens": 20, "cache_read_tokens": 80, "cache_write_tokens": 0, "output_tokens": None}
    first = metrics.attempt_token_usage(attempt)
    larger = metrics.attempt_token_usage({**attempt, "input_tokens": 300, "cache_read_tokens": 100,
                                         "cache_write_tokens": 100})
    missing_write = metrics.attempt_token_usage({**attempt, "cache_write_tokens": None})
    adopted_missing = metrics.attempt_token_usage({
        **attempt, "status": None, "adopted": True, **dict.fromkeys(metrics.TOKEN_FIELDS),
    })
    failed = metrics.attempt_token_usage({**attempt, "status": "HTTP_429", **dict.fromkeys(metrics.TOKEN_FIELDS)})
    report = {"byProviderModelPurpose": [], "byAttemptKind": [], "executorBoundaries": []}
    reports = [{"total": metrics.token_usage_totals(records), **report}
               for records in ([first], [larger, missing_write, adopted_missing, failed])]
    totals = metrics.batch_token_usage(reports)["total"]
    assert totals["cache_eligible_read_tokens"] == 180 and totals["cache_eligible_input_tokens"] == 600
    assert totals["cache_hit_rate"] == 0.3 and totals["cache_eligible_attempts"] == 2
    assert totals["output_tokens"] is None and totals["ok_missing_input_attempts"] == 1
    assert totals["failed_attempts"] == totals["missing_snapshots"] == totals["adopted_replies_missing_usage"] == 1
    assert metrics.token_usage_totals([missing_write])["cache_hit_rate"] is None
    assert metrics.attempt_token_usage({**attempt, "provider": "deepseek", "cache_write_tokens": None}
                                      )["cache_eligible_attempts"] == 1


def check_fork_grades(archive):
    history = [{"id": key, "status": "COMPLETED", "verifications": [{"id": key + "-verifier"}]}
               for key in ("earlier", "current")]
    result = {"runs": [{"runId": "current"}], "checkpointGrades": {}, "graderStatus": "PASSED",
              "finalPatch": {"runId": "current", "runNumber": 1, "complete": True}}
    final = bench.long_report.grades(archive, {"sessions": [["接手"]]}, result, history)["final"]
    assert final["runId"] == "current" and final["verifications"] == history[1]["verifications"]
    result["graderStatus"] = "NOT_REACHED"
    result["finalPatch"]["complete"] = False
    absent = bench.long_report.grades(archive, {"sessions": [["接手", "后续"]]}, result, history)["final"]
    assert absent["runId"] is None and absent["verifications"] == []


def main():
    check_poll_retry()
    check_long_notice()
    check_lost_terminal_receipt()
    check_usage_formula()
    with tempfile.TemporaryDirectory(prefix="jadecodeii-benchmark-smoke-") as temporary:
        root = Path(temporary)
        check_fork_grades(root)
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
        purposes = {item["purpose"] for item in success["trace"]["tokenUsage"]["byProviderModelPurpose"]}
        assert {"EXECUTOR", "VERIFIER"} <= purposes and "DELIVERY" not in purposes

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
        assert any(run["publication_status"] == "PUBLISHED" and run["model"]["replies"] == 3
                   for run in task["curations"])
        purposes = {item["purpose"] for item in continuation["trace"]["tokenUsage"]["byProviderModelPurpose"]}
        assert {"ROLLOUT", "CURATOR"} <= purposes
        script = continuation_script()
        script["requests"]["mr-run-1-t1"] = tool("write_file", path="app.txt", content="draft")
        script["requests"]["mr-run-1-t2"] = reply({"type": "text", "text": "初稿完成"})
        retryable = {"error": {"kind": "MISSING_COMPLETION", "retryable": True, "message": "固定断流"}}
        script["requests"]["mr-run-2-t1"] = [
            retryable, *tool("edit_file", path="app.txt", edits=[{"oldText": "draft", "newText": "ok"}]),
        ]
        script["requests"]["mr-run-2-t2"] = reply({"type": "text", "text": "完成"})
        same = run_benchmark(root, repository, "same-session", script, 8,
                             [["请先准备初稿 same-session-user-cue", "直接交付最终版本"]])
        assert same["status"] == "PASSED"
        assert same["checkpointGrades"] == {"1": "PASSED"}
        assert [(run["sessionId"], run["promptNumber"]) for run in same["runs"]] == [
            ("session-1", 1), ("session-1", 2)]
        assert len({run["runId"] for run in same["runs"]}) == 2
        assert all(run["task_waits"][0]["trigger"] == "INITIAL_CONTEXT_LOAD"
                   for run in same["trace"]["tasks"][0]["runs"])
        usage = same["trace"]["tokenUsage"]
        boundaries = {group["boundary"]: group["totals"] for group in usage["executorBoundaries"]}
        assert boundaries["SESSION_FIRST"]["attempts"] == 1
        assert boundaries["RUN_FIRST"]["attempts"] == 2 and boundaries["RUN_FIRST"]["retries"] == 1
        assert boundaries["RUN_CONTINUATION"]["attempts"] == 2
        executor = next(group["totals"] for group in usage["byProviderModelPurpose"]
                        if group["purpose"] == "EXECUTOR")
        assert executor["retries"] == executor["failed_attempts"] == 1
        batch_usage = bench.read_json(root / "results/token-usage.json")
        reports = [result["trace"]["tokenUsage"] for result in (success, exhausted, continuation, same)]
        assert batch_usage == {"trialsWithUsage": 4, "trialsWithoutUsage": 0, **metrics.batch_token_usage(reports)}
        with (root / "results/summary.csv").open(encoding="utf-8") as report:
            assert {row["status"] for row in csv.DictReader(report)} == {"PASSED", "RUN_ABORTED"}


if __name__ == "__main__":
    main()
