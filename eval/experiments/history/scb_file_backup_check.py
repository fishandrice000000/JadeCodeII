#!/usr/bin/env python3
"""用固定上游参考程序验收四个复判入口及判分错误归档。"""

import argparse
import copy
import shutil
import tempfile
from pathlib import Path

from prepare import bench, contents_digest


def reference_trial(case, problem, root, programs):
    trial = root / "trial"
    (trial / "checkpoints").mkdir(parents=True)
    bench.write_json(trial / "manifest.json", {"case": case})
    patches = {}
    for checkpoint, source in programs.items():
        workspace = root / f"reference-{checkpoint}"
        baseline = bench.start_workspace(case["repository"], case["baseCommit"], workspace)
        reference = problem / "solutions" / f"checkpoint_{source}"
        shutil.copyfile(reference / "backup_scheduler.py", workspace / "backup_scheduler.py")
        shutil.copytree(reference / "scheduler", workspace / "scheduler")
        path = trial / ("patch.diff" if checkpoint == "final" else f"checkpoints/{checkpoint}.diff")
        bench.save_patch(workspace, baseline, root / f"index-{checkpoint}", path)
        patches[checkpoint] = {"complete": True, "sha256": bench.file_digest(path)}
    bench.write_json(trial / "result.json", {"finalPatch": patches.pop("final"), "checkpointPatches": patches})
    return trial


def check_infrastructure(case, trial, root, problem):
    def failed_at(stage, flag, value):
        modified = copy.deepcopy(case)
        command = modified["grader"]["command"]
        command[command.index(flag) + 1] = str(value)
        output = root / stage
        assert bench.regrade(modified, trial, output, "5", 90) == "ERROR"
        artifacts = output / "checkpoints/5"
        result = bench.read_json(artifacts / "summary.json")
        assert result["status"] == "ERROR" and (artifacts / "pytest.log").stat().st_size > 0
        return result

    assert failed_at("missing-image", "--image", "sha256:" + "0" * 64)["pytestExitCode"] is None
    incomplete = root / "missing-data"
    shutil.copytree(problem, incomplete, symlinks=True)
    next((incomplete / "tests/data/checkpoint_1").rglob("expected.jsonl")).unlink()
    assert failed_at("missing-data-grade", "--problem", incomplete)["pytestExitCode"] is None
    # 让测试文件可通过摘要核对，验证 pytest 收集自身出错时仍被判为基础设施错误。
    broken = root / "broken-collection"
    shutil.copytree(problem, broken, symlinks=True)
    (broken / "tests/test_checkpoint_1.py").write_text("def\n", encoding="utf-8")
    modified = copy.deepcopy(case)
    command = modified["grader"]["command"]
    command[command.index("--problem") + 1] = str(broken)
    command[command.index("--test-sha") + 1] = contents_digest(broken)
    output = root / "broken-collection-grade"
    assert bench.regrade(modified, trial, output, "5", 90) == "ERROR"
    result = bench.read_json(output / "checkpoints/5/summary.json")
    assert result["pytestExitCode"] == 2 and (output / "checkpoints/5/pytest.log").stat().st_size > 0
    print("缺镜像、缺数据和收集出错均归档为 ERROR", flush=True)


def check(case_file, output):
    case = bench.read_case(case_file)
    problem = case_file.parent / "upstream/file_backup"
    assert [len(session) for session in case["sessions"]] == [5, 6, 4, 5]
    assert case["gradeAfterRuns"] == [5, 11, 15]
    assert set(bench.git(case["repository"], "ls-tree", "--name-only", case["baseCommit"]).decode().splitlines()) == {
        "README.md", "files",
    }
    trial = reference_trial(case, problem, output, {"5": 1, "11": 2, "15": 3, "final": 4})
    for stage, expected in (("5", 32), ("11", 18), ("15", 18), ("final", 21)):
        folder = output / f"score-{stage}"
        status = bench.regrade(case, trial, folder, stage, 180)
        artifacts = folder / ("grader" if stage == "final" else f"checkpoints/{stage}")
        result = bench.read_json(artifacts / "summary.json")
        print(f"{stage}: {status} {result['counts']}", flush=True)
        assert status == "PASSED" and result["counts"]["passed"] == expected, artifacts
        assert (artifacts / "junit.xml").is_file()
    negative = output / "negative"
    negative.mkdir()
    trial_3 = reference_trial(case, problem, negative, {"final": 3})
    assert bench.regrade(case, trial_3, negative / "score", "final", 180) == "FAILED"
    result = bench.read_json(negative / "score/grader/summary.json")
    assert result["counts"] == {"passed": 14, "failed": 7, "skipped": 0, "errors": 0, "notRun": 0}
    print(f"checkpoint 3 → 4: {result['counts']}", flush=True)
    check_infrastructure(case, trial, output, problem)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", type=Path, required=True)
    parser.add_argument("--output", type=Path, help="新目录，保存参考补丁和判分证据")
    args = parser.parse_args()
    case_file = args.case.resolve(strict=True)
    if args.output is None:
        with tempfile.TemporaryDirectory(prefix="jadecodeii-scb-grader-check-") as directory:
            check(case_file, Path(directory))
    else:
        output = args.output.resolve()
        output.mkdir(mode=0o700, parents=True)
        check(case_file, output)


if __name__ == "__main__":
    main()
