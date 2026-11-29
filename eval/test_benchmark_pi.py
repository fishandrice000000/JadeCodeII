"""Offline acceptance with the real Pi CLI and a scripted Anthropic endpoint."""

import copy
import io
import json
import threading
import unittest
from email.message import Message
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import benchmark as bench
import benchmark_pi as pi
from pi_model_broker import MODEL, OUTPUT
from test_scb_file_backup import fixture_grade


class GradeEvidenceTest(unittest.TestCase):
    def test_early_a3_abort_preserves_the_six_row_report(self):
        from benchmark_pi_comparison import report

        with TemporaryDirectory() as temp:
            batch = Path(temp)
            bench.write_json(batch / "plan.json", {"historical": str(batch / "history")})
            trial = batch / "A3"
            trial.mkdir()
            bench.write_json(trial / "result.json", {"status": "RUN_ABORTED", "graderStatus": "NOT_REACHED",
                             "checkpointGrades": {}, "errors": [], "runs": [{"runId": "run-1", "status": "ABORTED"}]})
            comparison = report(batch)
            self.assertEqual(list(comparison["trials"]), ["A1", "A2", "A3", "P1", "P2", "P3"])
            self.assertEqual(comparison["trials"]["A3"]["status"], "RUN_ABORTED")
            self.assertTrue(all(card["status"] == "NOT_REACHED"
                                for card in comparison["trials"]["A3"]["stages"].values()))
            self.assertEqual(comparison["gradeEvidenceErrors"], [])
            self.assertTrue((batch / "comparison.md").is_file())

    def test_rejects_missing_wrong_patch_or_wrong_checkpoint(self):
        from benchmark_pi_comparison import grade_summary

        with TemporaryDirectory() as temp:
            trial = Path(temp) / "A1"
            folder = trial / "grader"
            folder.mkdir(parents=True)
            patch = trial / "patch.diff"
            patch.write_text("A1 candidate", encoding="utf-8")
            digest = bench.file_digest(patch)
            delivery = {"path": patch.name, "complete": True, "runNumber": 20, "sha256": digest}
            cases = {f"case-{i}": "passed" if i < 4 else "failed" for i in range(21)}
            counts = {"passed": 4, "failed": 17, "skipped": 0, "errors": 0, "notRun": 0}
            summary = {"patchSha256": digest, "checkpoint": "checkpoint_4", "expected": 21,
                       "status": "FAILED", "counts": counts, "cases": cases}
            receipt = folder / "summary.json"
            rejected = grade_summary(trial, "final", "FAILED", delivery)
            self.assertEqual(rejected["status"], "INVALID_EVIDENCE")
            for changes in ({"patchSha256": "another-candidate"}, {"checkpoint": "checkpoint_3"},
                            {"counts": {**counts, "passed": 21}}, {"status": "PASSED"},
                            {"cases": {**cases, "case-5": "notRun"}}):
                with self.subTest(changes=changes):
                    data = {**summary, **changes}
                    bench.write_json(receipt, data)
                    rejected = grade_summary(trial, "final", data["status"], delivery)
                    self.assertEqual(rejected["status"], "INVALID_EVIDENCE")
                    self.assertIsNone(rejected["counts"])
            bench.write_json(receipt, summary)
            self.assertEqual(grade_summary(trial, "final", "FAILED", delivery)["counts"]["passed"], 4)


def fixture_reply(content, *, tool=False):
    usage = {"input_tokens": 10, "cache_read_input_tokens": 5, "cache_creation_input_tokens": 2, "output_tokens": 0}
    message = {"id": "msg_bench", "type": "message", "role": "assistant", "content": [],
               "model": MODEL, "stop_reason": None, "stop_sequence": None, "usage": usage}
    block = {"type": "text", "text": ""}
    delta = {"type": "text_delta", "text": content}
    if tool:
        block = {"type": "tool_use", "id": "toolu_bench", "name": "bash", "input": {}}
        delta = {"type": "input_json_delta", "partial_json": json.dumps({"command": content})}
    events = [
        ("message_start", {"message": message}),
        ("content_block_start", {"index": 0, "content_block": block}),
        ("content_block_delta", {"index": 0, "delta": delta}),
        ("content_block_stop", {"index": 0}),
        ("message_delta", {"delta": {"stop_reason": "tool_use" if tool else "end_turn", "stop_sequence": None},
                           "usage": {"output_tokens": 3}}),
        ("message_stop", {}),
    ]
    body = "".join(f"event: {name}\ndata: {json.dumps(dict(data, type=name))}\n\n" for name, data in events)
    return response(200, body.encode(), "text/event-stream")


def response(status, body, content_type="application/json"):
    headers = Message()
    headers["Content-Type"] = content_type
    return status, headers, io.BytesIO(body), None


class Fixture:
    def __init__(self, *, fail=False, truncate=False):
        self.seen = []
        self.fail = fail
        self.truncate = truncate

    def __call__(self, body, headers):
        request = json.loads(body)
        messages = request["messages"]
        current = next(block["text"] for msg in reversed(messages) for block in msg["content"]
                       if block.get("type") == "text" and block["text"].startswith("Offline fixture run "))
        number = int(current.rsplit(" ", 1)[-1])
        self.seen.append((number, request, headers.get("x-opencode-session")))
        if self.fail and number == 6:
            return response(400, b'{"type":"error","error":{"type":"invalid_request_error","message":"offline failure fixture"}}')
        if not self.fail and len(self.seen) == 1:
            if self.truncate:
                _, _, stream, _ = fixture_reply("Unfinished")
                return response(200, stream.read().split(b"\n\n", 1)[0] + b"\n\n", "text/event-stream")
            return response(529, b'{"type":"error","error":{"type":"overloaded_error","message":"offline retry fixture"}}')
        if any(block.get("type") == "tool_result" for block in messages[-1]["content"]):
            result = messages[-1]["content"][-1]
            if result.get("is_error"):
                return response(400, b'{"type":"error","error":{"type":"invalid_request_error","message":"fixture tool failed"}}')
            return fixture_reply("Finished the offline fixture")
        if number in {5, 11, 15, 20}:
            return fixture_reply(f"printf 'R{number}\\n' > delivery-{number}.txt", tool=True)
        if number in {6, 12, 16}:
            predecessor = number - 1
            write = " && printf 'R16\\n' > delivery-16.txt" if number == 16 else ""
            return fixture_reply(
                f"test \"$(cat delivery-{predecessor}.txt)\" = 'R{predecessor}'"
                " && test ! -e /broker/workspace && test ! -e /state/session-1 && test ! -e /workspace/upstream"
                " && test ! -S /var/run/docker.sock && test -z \"$OPENCODE_GO_API_KEY\""
                " && test -z \"$OPENCODE_API_KEY\" && echo handoff-ok" + write, tool=True)
        return fixture_reply("Finished the offline fixture")


def exercise(case, output, image):
    output.mkdir(mode=0o700)
    case = copy.deepcopy(case)
    messages = iter([f"Offline fixture run {i}" for i in range(1, 21)])
    case["sessions"] = [[next(messages) for _ in group] for group in case["sessions"]]
    case["grader"] = fixture_grade(output)
    cancel = threading.Event()
    fixture = Fixture()
    trial = output / "complete"
    result = pi.run_trial(case, trial, image, fixture, cancel)
    assert result["status"] == "PASSED", (result["status"], result["errors"], result["patches"])
    assert [r["number"] for r in result["runs"] if r["status"] == "COMPLETED"] == list(range(1, 21))
    assert len({r["sessionId"] for r in result["sessions"]}) == 4
    for start in (1, 6, 12, 16):
        _, request, session = next(row for row in fixture.seen if row[0] == start)
        assert len(request["messages"]) == 1, request["messages"]
        assert (request["model"], request["max_tokens"], request["thinking"]["type"],
                request["output_config"]["effort"], bool(session)) == (MODEL, OUTPUT, "adaptive", "high", True)
    assert result["nativeRetries"] == 1
    first_session = [json.loads(line) for line in (trial / "session-1/events.jsonl").read_text().splitlines()]
    kinds = [event["type"] for event in first_session]
    assert kinds.index("agent_end") < kinds.index("auto_retry_start") < kinds.index("agent_settled")
    for (stage, last) in (("5", 5), ("11", 11), ("15", 15), ("final", 20)):
        diff = (trial / result["patches"][stage]["path"]).read_text()
        for milestone in (5, 11, 15, 20):
            assert (f"delivery-{milestone}.txt" in diff) == (milestone <= last)
    for index in (2, 3, 4):
        assert "handoff-ok" in (trial / f"session-{index}/events.jsonl").read_text()
    fail = Fixture(fail=True)
    broken = pi.run_trial(case, output / "failure", image, fail, cancel)
    assert broken["status"] == "RUN_ABORTED", broken
    assert list(broken["patches"]) == ["5"] and broken["patches"]["5"]["status"] == "PASSED"
    assert [row[0] for row in fail.seen].count(6) == 1
    prompt = pi.Rpc.prompt

    def exit_before_ack(rpc, message, receipt, persist):
        if receipt["number"] == 6:
            command = rpc.process.args
            pi.docker("rm", "-f", command[command.index("--name") + 1], capture_output=True)
        return prompt(rpc, message, receipt, persist)

    crash_fixture = Fixture()
    with patch.object(pi.Rpc, "prompt", exit_before_ack):
        interrupted = pi.run_trial(case, output / "process-exit", image, crash_fixture, cancel)
    assert interrupted["status"] == "INCOMPLETE" and list(interrupted["patches"]) == ["5"]
    assert interrupted["runs"][-1]["status"] == "UNCONFIRMED"
    assert not any(number == 6 for number, *_ in crash_fixture.seen)
    from benchmark_pi_comparison import read_row
    observed_ms = read_row(output / "process-exit", "Pi")["observedRunWindowMs"]
    assert observed_ms == interrupted["executionEndedAtMs"] - interrupted["runs"][0]["acceptedAtMs"] > 0
    assert "finishedAtMs" not in interrupted["runs"][-1]
    assert pi.usage(output / "failure")["missingEndRecords"] == 0
    assert pi.usage(output / "failure")["missingFinalUsage"] == 1

    short = {**case, "sessions": [case["sessions"][0][:1]], "gradeAfterRuns": [],
             "grader": fixture_grade(output, final_run=1)}
    truncated_dir = output / "truncated-stream"
    recovered = pi.run_trial(short, truncated_dir, image, Fixture(truncate=True), cancel)
    assert recovered["status"] == "PASSED", recovered
    usage = pi.usage(truncated_dir)
    assert (usage["attempts"], usage["missingEndRecords"], usage["missingFinalUsage"],
            usage["input_tokens"], usage["output_tokens"]) == (2, 0, 1, 20, 3), usage
    bench.write_json(output / "acceptance.json", {"completedRuns": 20, "sessions": 4, "nativeRetries": 1,
                     "firstAttemptFailed": True, "stagePatches": result["patches"],
                     "failedAtRun": 6, "processExitAtRun": 6, "processExitObservedMs": observed_ms,
                     "tokens": pi.usage(trial), "truncatedStreamTokens": usage})
