"""Exercise the configured upstream judge with fresh patches built from reference programs."""
import argparse
import shutil
import tempfile
from pathlib import Path

from eval.engine.archive import stages
from eval.engine.case import read_case
from eval.engine.files import file_digest, read_json, write_json
from eval.engine.workspace import save_patch, start_workspace
from eval.grading import judge_patch


def check(case_file, output):
    case = read_case(case_file)
    command = case["grader"]["command"]
    rules = read_json(Path(command[command.index("--rules") + 1]))
    problem = Path(command[command.index("--problem") + 1])
    output = output.resolve()
    output.mkdir(mode=0o700, parents=True)
    if stages(case).keys() != rules["stages"].keys():
        raise ValueError("Case and judge stages disagree")
    checks = [(stage, reference, expected) for stage, (reference, expected) in rules["stages"].items()]
    checks.append(("final", *rules["negativeReference"]))
    rows = []
    for stage, reference, expected in checks:
        folder = output / f"{stage}-reference-{reference}"
        folder.mkdir()
        patch = folder / "patch.diff"
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            workspace = root / "workspace"
            base = start_workspace(case["repository"], case["baseCommit"], workspace)
            for name in rules["referenceFiles"]:
                source = problem / "solutions" / f"checkpoint_{reference}" / name
                if source.is_dir():
                    shutil.copytree(source, workspace / name)
                else:
                    shutil.copyfile(source, workspace / name)
            save_patch(workspace, base, root / "index", patch)
        outcome = judge_patch(case, patch, stage, folder / "grade", 900, expected_sha=file_digest(patch),
                              origin=f"{case['id']}/reference-{reference}")
        summary = read_json(folder / "grade/details/summary.json")
        total = rules["stages"][stage][1]
        passed = summary["counts"]["passed"]
        if (passed != expected or len(summary["cases"]) != total or summary["patchSha256"] != file_digest(patch)
                or outcome["status"] != ("PASSED" if passed == total else "FAILED")):
            raise ValueError(f"{folder}: {outcome['status']} {passed}/{total} (expected {expected})")
        rows.append({"stage": stage, "reference": reference, "passed": passed, "total": total})
        print(folder.name, passed, total, flush=True)
    write_json(output / "reference.json", rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    check(args.case, args.output)
