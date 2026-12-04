"""Observe the first Verifier decision on a fixed patch using an explicit Jade service profile."""
import argparse
import hashlib
import shutil
import tempfile
import time
import uuid
from contextlib import closing
from pathlib import Path

from eval.agents.jade import JadeAgent, metrics, service
from eval.engine.case import read_case
from eval.engine.files import file_digest, write_json
from eval.engine.workspace import git, save_patch, start_workspace


def first_report(trial, run_id, timeout):
    deadline = time.monotonic() + timeout
    with closing(metrics.open_trace(trial.db)) as db:
        while time.monotonic() < deadline:
            row = db.execute("""
                SELECT v.id, v.status, v.copy_state, r.passed, r.summary FROM verifier_runs v
                LEFT JOIN verifier_reports r ON r.verifier_run_id=v.id
                WHERE v.executor_run_id=? ORDER BY v.created_order LIMIT 1
            """, (run_id,)).fetchone()
            if row and row["passed"] is not None and row["copy_state"] == "CLEANED":
                return dict(row)
            if trial.process.poll() is not None or (row and row["status"] == "ABORTED"):
                raise RuntimeError("Verifier exited before confirming the first report and copy cleanup")
            time.sleep(0.2)
    raise TimeoutError("First verifier report or copy cleanup exceeded the observation window")


def replay(case, patch, expected_sha, prompt, agent, output, timeout):
    output = output.resolve()
    output.mkdir(parents=True, mode=0o700)
    pinned = output / "candidate.diff"
    shutil.copyfile(patch, pinned)
    result = {"trialId": uuid.uuid4().hex, "baseCommit": case["baseCommit"], "candidateSha256": expected_sha,
              "prompt": prompt, "status": "INCOMPLETE"}
    receipt = {"requestId": uuid.uuid4().hex, "number": 1, "bodySha256": hashlib.sha256(prompt.encode()).hexdigest(),
               "native": {}, "status": "UNCONFIRMED"}
    def persist():
        write_json(output / "message.json", receipt)

    try:
        if file_digest(pinned) != expected_sha:
            raise ValueError("Candidate input digest mismatch")
        with tempfile.TemporaryDirectory() as temp:
            scratch = Path(temp)
            workspace = scratch / "workspace"
            baseline = start_workspace(case["repository"], case["baseCommit"], workspace)
            if pinned.stat().st_size:
                git(workspace, "apply", "--binary", str(pinned))
            index = scratch / "index"
            save_patch(workspace, baseline, index, output / "before.diff")
            if file_digest(output / "before.diff") != expected_sha:
                raise ValueError("Workspace does not reproduce the supplied candidate patch")
            persist()
            with agent.start({**case, "goalRuns": [1]}, output, scratch, workspace) as trial:
                with trial.session(1) as session:
                    accepted = session.accept(prompt, receipt, persist)
                    result["report"] = first_report(trial, accepted["runId"], timeout)
            save_patch(workspace, baseline, index, output / "after.diff")
            if file_digest(output / "after.diff") != expected_sha:
                raise ValueError("Workspace changed while observing the verifier")
            result["status"] = "REPORTED"
    except Exception as error:
        result["error"] = repr(error)
    finally:
        persist()
        write_json(output / "replay.json", result)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("case", "patch", "service", "output"):
        parser.add_argument("--" + option, type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--prompt", required=True)
    parser.add_argument("--timeout", type=float, default=120)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--allow-real-model", action="store_true")
    args = parser.parse_args()
    service.build_service(args.offline)
    result = replay(read_case(args.case), args.patch, args.sha256, args.prompt,
                    JadeAgent(args.service.resolve(), args.allow_real_model), args.output, args.timeout)
    raise SystemExit(0 if result["status"] == "REPORTED" else 1)
