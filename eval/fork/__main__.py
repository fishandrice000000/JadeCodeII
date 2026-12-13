"""同一断点分叉对照命令行。"""

import argparse
import json
import sys
from pathlib import Path

from . import checkpoint, report, runner, service


def _positive(value):
    number = int(value)
    if number <= 0:
        raise argparse.ArgumentTypeError("时限必须大于零")
    return number


def main(argv=None):
    parser = argparse.ArgumentParser(description="Jade 同一断点分叉对照")
    commands = parser.add_subparsers(dest="operation", required=True)
    capture = commands.add_parser("capture")
    capture.add_argument("--case", required=True, type=Path)
    capture.add_argument("--after-message", required=True, type=int)
    inspect = commands.add_parser("inspect")
    inspect.add_argument("checkpoint", type=Path)
    check = commands.add_parser("check")
    run = commands.add_parser("run")
    read_report = commands.add_parser("report")
    read_report.add_argument("output", type=Path)
    for operation in (capture, check, run):
        operation.add_argument("--service", required=True, type=Path)
        operation.add_argument("--offline", action="store_true")
        operation.add_argument("--allow-real-model", action="store_true")
    for operation in (capture, run):
        operation.add_argument("--output", required=True, type=Path)
        operation.add_argument("--run-timeout", type=_positive, default=1800)
        operation.add_argument("--grade-timeout", type=_positive, default=1800)
    for operation in (check, run):
        operation.add_argument("--experiment", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        if args.operation == "inspect":
            outcome = checkpoint.inspect(args.checkpoint)
        elif args.operation == "report":
            outcome = report.report(args.output)
        else:
            with service.build(offline=args.offline) as compiled:
                options = {"compiled": compiled, "allow_real_model": args.allow_real_model}
                if args.operation in ("capture", "run"):
                    options.update(run_timeout=args.run_timeout, grade_timeout=args.grade_timeout)
                if args.operation == "capture":
                    outcome = runner.capture(args.case, args.service, args.after_message, args.output, **options)
                elif args.operation == "check":
                    outcome = runner.check(args.experiment, args.service, **options)
                else:
                    outcome = runner.run(args.experiment, args.service, args.output, **options)
    except KeyboardInterrupt:
        print("分叉评测已中断", file=sys.stderr)
        return 130
    except Exception as error:
        print(f"{args.operation}: {error}", file=sys.stderr)
        return 2
    print(json.dumps(outcome, ensure_ascii=False, indent=2))
    if args.operation == "run" and outcome.get("validity", {}).get("UNCONFIRMED", 0) + outcome.get(
            "validity", {}).get("INVALID", 0):
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
