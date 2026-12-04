"""Run both native adapters with fixed replies on the five-message context-wait case."""
import argparse
import json
import sys
from pathlib import Path

from eval.agents.jade import JadeAgent
from eval.agents.pi import PiAgent
from eval.engine.case import read_case
from eval.engine.files import file_digest, read_json, write_json
from eval.engine.trial import run_trial
from eval.reports.trial import report
from eval.experiments.verifier_replay import replay
from .fixtures import fixture_reply, reply, tool, verify


def exercise(case_file, output, pi_image):
    output = output.resolve()
    output.mkdir(parents=True)
    case = read_case(case_file)
    prompts, = case["sessions"]
    assert len(prompts) == 5 and case["gradeAfterRuns"] == [2, 4]
    checker = output / "check.py"
    checker.write_text(
        "from pathlib import Path\nimport os, sys\n"
        "n = os.environ['JADECODEII_BENCHMARK_CHECKPOINT']\n"
        "n = 5 if n == 'final' else int(n)\n"
        "sys.exit({p.name for p in Path('.').glob('step-*.txt')} != {f'step-{i}.txt' for i in range(1, n+1)})\n")
    case["grader"] = {"kind": "command", "command": [sys.executable, str(checker)]}
    requests = {}
    for n in range(1, 6):
        requests[f"mr-run-{n}-t1"] = tool("write_file", path=f"step-{n}.txt", content=str(n))
        requests[f"mr-run-{n}-t2"] = reply({"type": "text", "text": "已交付"})
        requests[f"vr-verification-reply-run-{n}-t2-t1"] = verify(True)
    write_json(output / "model.json", {"requests": requests})
    config = output / "service.json"
    write_json(config, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": "model.json"}})

    def upstream(body, headers):
        messages = json.loads(body)["messages"]
        if any(block.get("type") == "tool_result" for block in messages[-1]["content"]):
            return fixture_reply("Done")
        prompt = next(prompt for prompt in prompts if any(
            prompt in block.get("text", "") for block in messages[-1]["content"]))
        n = prompts.index(prompt) + 1
        return fixture_reply(f"printf '%s' {n} > step-{n}.txt", tool=True)

    for agent in (JadeAgent(config, run_timeout=40), PiAgent(pi_image, upstream, run_timeout=40)):
        path = output / agent.name
        result = run_trial(case, agent, path, grade_timeout=20)
        stages = report(path)["stages"]
        assert result["status"] == "PASSED", result
        assert [(row["number"], row["status"]) for row in stages] == [(2, "PASSED"), (4, "PASSED"), (5, "PASSED")]
        if agent.name == "jade":
            assert read_json(path / "messages/5.json")["native"]["verificationPassed"]
        print(agent.name, result["stages"], flush=True)

    model = {"requests": {"mr-run-1-t1": reply({"type": "text", "text": "请验收已封存的程序"}),
                          "vr-verification-reply-run-1-t1-t1": verify(True)}}
    write_json(output / "replay-model.json", model)
    template = output / "replay-service.json"
    write_json(template, {"stateDirectory": "unused", "model": {"type": "scripted", "scriptFile": "replay-model.json"}})
    candidate = output / "jade/deliveries/2/patch.diff"
    result = replay(case, candidate, file_digest(candidate), "验收已有程序", JadeAgent(template), output / "replay", 40)
    assert result["status"] == "REPORTED" and result["report"]["passed"] == 1, result
    print("replay", result["status"], flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--pi-image", required=True)
    args = parser.parse_args()
    exercise(args.case, args.output, args.pi_image)
