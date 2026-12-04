"""Standard coding trial: start an agent, advance messages and seal deliveries in order."""
import hashlib
import re
import sys
import tempfile
import uuid
from pathlib import Path
from typing import ContextManager, Protocol

from eval.grading import criteria, judge
from .archive import message_path, seal, stages
from .files import driver_digest, now_ms, write_json
from .workspace import save_patch, start_workspace


class Session(Protocol):
    def submit(self, prompt: str, receipt: dict, persist) -> None:
        """Persist native acceptance evidence and set status to COMPLETED or ABORTED."""


class ActiveTrial(Protocol):
    def session(self, number: int) -> ContextManager[Session]: ...


class Agent(Protocol):
    name: str

    def start(self, case: dict, archive: Path, scratch: Path, workspace: Path) -> ContextManager[ActiveTrial]:
        """Yield an object with session(number) context managers yielding Session instances."""


def run_sessions(case, active, archive, workspace, baseline, scratch, result, progress):
    by_number = {number: stage for stage, number in stages(case).items()}
    number = 0
    for index, prompts in enumerate(case["sessions"], 1):
        with active.session(index) as session:
            for position, prompt in enumerate(prompts, 1):
                number += 1
                receipt = {"trialId": result["trialId"], "number": number, "sessionNumber": index,
                           "promptNumber": position, "requestId": str(uuid.uuid4()), "sentAtMs": now_ms(),
                           "bodySha256": hashlib.sha256(prompt.encode()).hexdigest(),
                           "native": {}, "status": "UNCONFIRMED"}
                path = message_path(archive, number)

                def persist():
                    write_json(path, receipt)

                persist()
                try:
                    session.submit(prompt, receipt, persist)
                finally:
                    persist()
                if receipt["status"] == "ABORTED":
                    return
                if receipt["status"] != "COMPLETED":
                    raise RuntimeError(f"Unconfirmed message {number}")
                if receipt.get("acceptancePassed") is False:
                    result["acceptancePassed"] = False
                if stage := by_number.get(number):
                    try:
                        seal(archive, case, stage, receipt, workspace, baseline, scratch / "patch.index")
                    except Exception:
                        result["stages"][stage] = "CAPTURE_ERROR"
                        progress()
                        raise
                    result["stages"][stage] = "DELIVERED"
                    progress()


def run_trial(case, agent: Agent, archive: Path, *, grade_timeout=1800, profile=None):
    if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", case["baseCommit"]):
        raise ValueError("run_trial requires a resolved case from read_case")
    archive = archive.resolve()
    original_criteria = criteria(case)
    archive.mkdir(mode=0o700, parents=True)
    (archive / "messages").mkdir()
    trial_id = uuid.uuid4().hex
    write_json(archive / "manifest.json", {"trialId": trial_id, "case": case, "agent": agent.name,
                                           "driverSha256": driver_digest(), "python": sys.version,
                                           "criteria": original_criteria, "profile": profile, "startedAtMs": now_ms()})
    scheduled = stages(case)
    result = {"trialId": trial_id, "status": "RUNNING", "stages": dict.fromkeys(scheduled, "NOT_REACHED"),
              "errors": []}

    def progress():
        write_json(archive / "result.json", result)

    progress()
    with tempfile.TemporaryDirectory(prefix="agent-eval-") as root:
        scratch = Path(root)
        workspace = scratch / "workspace"
        baseline = None
        interrupted = False
        try:
            baseline = start_workspace(case["repository"], case["baseCommit"], workspace)
            with agent.start(case, archive, scratch, workspace) as active:
                run_sessions(case, active, archive, workspace, baseline, scratch, result, progress)
        except (Exception, KeyboardInterrupt) as error:
            result["errors"].append({"phase": "execution", "error": repr(error)})
            interrupted = isinstance(error, KeyboardInterrupt)
        if baseline and message_path(archive, 1).exists() and result["stages"]["final"] != "DELIVERED":
            try:
                save_patch(workspace, baseline, scratch / "partial.index", archive / "partial.diff")
                result["partialPatch"] = "partial.diff"
            except Exception as error:
                result["errors"].append({"phase": "partial", "error": repr(error)})
    for stage, state in result["stages"].items():
        if state == "DELIVERED":
            try:
                outcome = judge(archive, stage, case, archive / "grades" / stage, grade_timeout,
                                expected_criteria=original_criteria["sha256"])
                result["stages"][stage] = outcome["status"]
            except Exception as error:
                result["errors"].append({"phase": f"grade/{stage}", "error": repr(error)})
                result["stages"][stage] = "ERROR"
    states = set(result["stages"].values())
    if result["errors"] or "ERROR" in states:
        result["status"] = "INCOMPLETE"
    elif "NOT_REACHED" in states:
        result["status"] = "RUN_ABORTED"
    elif result.get("acceptancePassed") is False:
        result["status"] = "VERIFICATION_MISSING"
    elif "FAILED" in states:
        result["status"] = "TEST_FAILED"
    else:
        result["status"] = "PASSED"
    result["finishedAtMs"] = now_ms()
    progress()
    if interrupted:
        raise KeyboardInterrupt
    return result
