"""Measure cross-session container reuse with the scripted Jade adapter and real Docker."""
import argparse
import itertools
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

from eval.engine.files import write_json
from eval.reports.sandbox_pool import summarize
from .build import STRATEGIES, build_variants, record_build
from .trial import run_arm
from .workload import SCENARIOS, TOOLS


def schedule(scenario, pairs):
    strategies = STRATEGIES if scenario == "sdk" else ("per-call", "task")
    orders = tuple(itertools.permutations(strategies))
    for index in range(pairs):
        for strategy in orders[index % len(orders)]:
            yield index + 1, strategy


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument("--output", required=True, type=Path)
    run.add_argument("--scenario", action="append", choices=SCENARIOS)
    run.add_argument("--pairs", type=int, help="override pairs per selected scenario")
    run.add_argument("--smoke", action="store_true", help="one pair and shorter workload per scenario")
    run.add_argument("--image", default="jadecodeii-sandbox:dev")
    report = commands.add_parser("report")
    report.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.command == "report":
        return int(summarize(args.directory)["status"] != "PASSED")
    scenarios = args.scenario or SCENARIOS
    if len(set(scenarios)) != len(scenarios) or (args.pairs is not None and (args.pairs < 1 or args.smoke)):
        parser.error("select each scenario once and specify either positive --pairs or --smoke")
    output = args.output.resolve()
    output.mkdir(parents=True)
    trials = []
    for name in scenarios:
        count = 1 if args.smoke else args.pairs or (18 if name == "sdk" else 60 if name in TOOLS else 10)
        for pair, strategy in schedule(name, count):
            trials.append(dict(scenario=name, pair=pair, strategy=strategy, path=f"{name}/{pair:03d}-{strategy}"))
    write_json(output / "plan.json", {"trials": trials, "smoke": args.smoke})
    try:
        with TemporaryDirectory(prefix="jade-pool-build-") as tmp:
            build = Path(tmp) / "variants"
            probe = build_variants(build)
            image = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", args.image],
                                            text=True).strip()
            record_build(output, probe, image)
            for i, item in enumerate(trials, 1):
                print(f"[{i}/{len(trials)}] {item['path']}", flush=True)
                strategy = item["strategy"]
                run_arm(item["scenario"], strategy, item["pair"], args.smoke, build / strategy / "classes",
                        probe, image, output / item["path"])
    finally:
        summarize(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
