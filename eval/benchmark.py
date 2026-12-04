#!/usr/bin/env python3
"""Run a coding trial or grade and inspect its sealed deliveries."""
import argparse
import json
import math
import os
import sys
import uuid
from functools import partial
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from eval.agents.jade import JadeAgent
from eval.agents.jade.service import build_service
from eval.agents.pi import PiAgent
from eval.agents.pi.broker import upstream_request
from eval.engine.batch import run_trials
from eval.engine.case import read_case
from eval.engine.files import read_json, write_json
from eval.engine.trial import run_trial
from eval.grading import judge
from eval.reports.batch import report_batch
from eval.reports.trial import report


def seconds(value):
    number = float(value)
    if not math.isfinite(number) or number <= 0:
        raise argparse.ArgumentTypeError("expected a finite positive timeout")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument("--case", type=Path, action="append", required=True)
    run.add_argument("--batch", type=Path, required=True)
    run.add_argument("--profile")
    run.add_argument("--agent", choices=["jade", "pi"], required=True)
    run.add_argument("--service", type=Path)
    run.add_argument("--pi-image")
    run.add_argument("--allow-real-model", action="store_true")
    run.add_argument("--offline", action="store_true", help="use the Maven offline cache")
    run.add_argument("--repeat", type=int, default=1)
    run.add_argument("--parallel-cases", type=int, default=1)
    timing = run.add_mutually_exclusive_group()
    timing.add_argument("--run-timeout", type=seconds, default=1800)
    timing.add_argument("--wait-for-terminal", action="store_const", const=None, dest="run_timeout")
    run.add_argument("--grade-timeout", type=seconds, default=1800)
    again = commands.add_parser("regrade")
    again.add_argument("--trial", type=Path, required=True)
    again.add_argument("--case", type=Path, help="alternate judge for the same case and stage")
    again.add_argument("--stage", required=True)
    again.add_argument("--output", type=Path, required=True)
    again.add_argument("--grade-timeout", type=seconds, default=1800)
    show = commands.add_parser("report")
    show.add_argument("path", type=Path)
    show.add_argument("--batch", action="store_true")
    args = parser.parse_args()
    if args.command == "report":
        data = report_batch(args.path.resolve()) if args.batch else report(args.path.resolve())
        print(json.dumps(data, ensure_ascii=False, indent=2))
        return int("EVIDENCE_ERROR" in data.get("counts", {}))
    if args.command == "regrade":
        manifest = read_json(args.trial / "manifest.json")
        case = read_case(args.case) if args.case else manifest["case"]
        outcome = judge(args.trial.resolve(), args.stage, case, args.output, args.grade_timeout,
                        expected_criteria=None if args.case else manifest["criteria"]["sha256"])
        print(outcome["status"])
        return {"PASSED": 0, "FAILED": 1, "ERROR": 2}[outcome["status"]]
    cases = [read_case(path) for path in args.case]
    if min(args.repeat, args.parallel_cases) < 1 or len({case["id"] for case in cases}) != len(cases):
        parser.error("repeat, concurrency and distinct case ids are required")
    if args.agent == "jade":
        if not args.service:
            parser.error("--agent jade requires --service")
        agent = JadeAgent(args.service.resolve(strict=True), args.allow_real_model, args.run_timeout)
        build_service(args.offline)
    else:
        if not args.pi_image or not args.allow_real_model or not os.environ.get("OPENCODE_GO_API_KEY"):
            parser.error("Pi requires --pi-image, --allow-real-model and OPENCODE_GO_API_KEY")
        agent = PiAgent(args.pi_image, partial(upstream_request, key=os.environ["OPENCODE_GO_API_KEY"]),
                        run_timeout=args.run_timeout)
    batch = args.batch.resolve()
    batch.mkdir(mode=0o700, parents=True)

    def execute(case):
        archive = batch / uuid.uuid4().hex
        outcome = run_trial(case, agent, archive, grade_timeout=args.grade_timeout, profile=args.profile)
        print(archive, outcome["status"], flush=True)
        return outcome["status"]

    outcomes = run_trials(cases, args.repeat, args.parallel_cases, execute)
    summary = report_batch(batch)
    write_json(batch / "summary.json", summary)
    return 0 if all(status == "PASSED" for status in outcomes) and "EVIDENCE_ERROR" not in summary["counts"] else 1


if __name__ == "__main__":
    sys.exit(main())
