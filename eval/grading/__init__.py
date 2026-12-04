"""Independent judging of immutable deliveries. Each invocation owns its output directory."""
import shutil
import subprocess
import tempfile
from pathlib import Path

from eval.engine.archive import delivery, stages
from eval.engine.files import file_digest, json_digest, write_json
from .runner import run_grade


def criteria(case):
    grader = case["grader"]
    files = [*grader.get("files", [])]
    if grader["kind"] == "command":
        files.extend(arg for arg in grader["command"] if Path(arg).is_absolute() and Path(arg).is_file())
    inputs = {str(path): file_digest(Path(path)) for path in sorted(set(files))}
    description = {"runnerSha256": file_digest(Path(__file__).with_name("runner.py")), "grader": grader, "inputs": inputs, "provenance": case.get("provenance", {})}
    return {"sha256": json_digest(description), **description}


def judge(archive, stage, case, output, seconds=1800, *, expected_criteria=None):
    record, patch = delivery(archive, stage)
    if ((record["caseId"], record["baseCommit"]) != (case["id"], case["baseCommit"])
            or stages(case).get(stage) != record["number"]):
        raise ValueError("Judge inputs refer to a different case, stage or base commit")
    return judge_patch(case, patch, stage, output, seconds, origin=record["id"], expected_sha=record["patchSha256"],
                       expected_criteria=expected_criteria)


def judge_patch(case, patch, stage, output, seconds, *, origin, expected_sha, expected_criteria=None):
    if stage not in stages(case):
        raise ValueError(f"Unknown stage {stage!r}")
    output = output.resolve()
    output.mkdir(mode=0o700, parents=True)
    result = {"deliveryId": origin, "caseId": case["id"], "baseCommit": case["baseCommit"],
              "stage": stage, "patchSha256": expected_sha, "status": "ERROR"}
    try:
        with tempfile.TemporaryDirectory(prefix="agent-judge-") as directory:
            scratch = Path(directory)
            pinned = scratch / "candidate.diff"
            shutil.copyfile(patch, pinned)
            if file_digest(pinned) != expected_sha:
                raise ValueError("Patch changed before grading")
            result["criteria"] = criteria(case)
            if expected_criteria is not None and result["criteria"]["sha256"] != expected_criteria:
                raise ValueError("Grader inputs changed since the trial was prepared")
            status = run_grade(case, output, scratch, seconds, stage, pinned)
            if criteria(case) != result["criteria"]:
                raise ValueError("Grader inputs changed during evaluation")
            result["status"] = status
    except (OSError, KeyError, ValueError, subprocess.SubprocessError) as error:
        result["error"] = str(error)
    if case["grader"]["kind"] == "swebench":
        official = output / "logs/run_evaluation" / output.name / "jadecodeii" / case["grader"]["instanceId"] / "report.json"
        if official.is_file():
            result["officialReport"] = str(official.relative_to(output))
            result["officialReportSha256"] = file_digest(official)
    if (output / "grader.log").is_file():
        result["log"] = "grader.log"
    if (output / "details/summary.json").is_file():
        result["details"] = "details/summary.json"
        result["detailsSha256"] = file_digest(output / result["details"])
    write_json(output / "grade.json", result)
    return result
