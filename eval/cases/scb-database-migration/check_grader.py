"""Run five reference patches and one incomplete implementation through the pilot's actual grader."""
import argparse
import shutil
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from prepare_case import GRADER_DIR, bench


def check(case_file, output):
    case_file = case_file.resolve(strict=True)
    case = bench.read_case(case_file)
    output = output.resolve()
    output.mkdir(mode=0o700, parents=True)
    problem = case_file.parent / "upstream/database_migration"
    scores = [("4", 1, 39), ("8", 2, 23), ("12", 3, 25), ("16", 4, 30), ("final", 5, 20), ("final", 4, 0)]

    def grade(item):
        stage, reference, expected = item
        label = f"reference-{reference}-on-{stage}"
        patch = output / f"{label}.diff"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            workspace = root / "workspace"
            base = bench.start_workspace(case["repository"], case["baseCommit"], workspace)
            source = problem / "solutions" / f"checkpoint_{reference}" / "migration_tool.py"
            shutil.copyfile(source, workspace / source.name)
            bench.save_patch(workspace, base, root / "index", patch)
        directory = output / label
        digest = bench.file_digest(patch)
        status = bench.regrade_patch(case, patch, directory, stage, 900, expected_sha=digest)
        summary = bench.read_json(directory / ("grader" if stage == "final" else f"checkpoints/{stage}") / "summary.json")
        passed = sum(outcome == "passed" for outcome in summary["cases"].values())
        total = len(summary["cases"])
        if (status != ("PASSED" if expected else "FAILED") or summary["patchSha256"] != digest
                or passed != expected or (not expected and total != 20)):
            raise ValueError(f"{label}: {status}, {passed}/{total}")
        return {"stage": stage, "reference": reference, "passed": passed, "total": total, "patchSha256": digest}

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(grade, scores))
    receipt = {"caseSha256": bench.file_digest(case_file), "promptsSha256": bench.json_digest(case["sessions"]),
               "graderSha256": bench.file_digest(GRADER_DIR / "grade.py"),
               "graderInputsCodeSha256": bench.file_digest(GRADER_DIR / "prepare.py"), "grades": results}
    bench.write_json(output / "receipt.json", receipt)
    print(results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    check(args.case, args.output)
