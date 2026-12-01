"""Prepare the public prompts, isolated starter and pinned official SQLite migration tests."""
import argparse
import sys
import tempfile
from pathlib import Path

CASE_DIR = Path(__file__).resolve().parent
GRADER_DIR = CASE_DIR.parent / "scb-file-backup"
sys.path.insert(0, str(GRADER_DIR))
from prepare import REVISION, UPSTREAM, bench, contents_digest


def make_sessions(problem):
    layout = bench.read_json(CASE_DIR / "runs.json")
    if list(map(len, layout)) != [4] * 5:
        raise ValueError("Expected four requests per upstream checkpoint")
    sessions = []
    for number, requests in enumerate(layout, 1):
        lines = (problem / f"checkpoint_{number}.md").read_text().splitlines()
        covered = set()
        messages = []
        for item in requests:
            parts = [item["request"]]
            for first, last in item["lines"]:
                if not 4 <= first <= last <= len(lines):
                    raise ValueError(f"Invalid range in checkpoint {number}: {first}–{last}")
                covered.update(range(first, last + 1))
                parts.append("\n".join(lines[first - 1:last]).strip())
            prompt = "\n\n".join(parts).replace("%%%ENTRYPOINT:entry_command%%%", "python3 migration_tool.py")
            if "%%%ENTRYPOINT:" in prompt or sum(s.startswith("```") for s in prompt.splitlines()) % 2:
                raise ValueError(f"Invalid specification excerpt in checkpoint {number}")
            messages.append(prompt)
        missing = [i for i in range(4, len(lines) + 1) if lines[i - 1].strip() and i not in covered]
        if missing:
            raise ValueError(f"Unassigned specification lines in checkpoint {number}: {missing}")
        sessions.append(messages)
    return sessions


def make_starter(directory):
    directory.mkdir()
    (directory / "README.md").write_text("# SQLite migration tool\n\nEntry point: `python3 migration_tool.py`.\n")
    (directory / ".gitignore").write_text("__pycache__/\n*.py[cod]\n.pytest_cache/\n")
    bench.git(directory, "init", "-q", "--template=")
    bench.git(directory, "add", "--force", "-A")
    env = {**bench.observation.local_environment(), "GIT_AUTHOR_DATE": "2000-01-01T00:00:00Z",
           "GIT_COMMITTER_DATE": "2000-01-01T00:00:00Z"}
    bench.git(directory, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
              "-c", "core.hooksPath=/dev/null", "commit", "-qm", "Public SQLite migration starter", env=env)
    return bench.git(directory, "rev-parse", "HEAD").decode().strip()


def prepare(args):
    output = args.output.resolve()
    if output.exists():
        raise FileExistsError(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        root = Path(temporary)
        source = args.upstream
        if source is None:
            source = root / "upstream-git"
            source.mkdir()
            bench.git(source, "init", "-q", "--template=")
            bench.git(source, "fetch", "-q", "--depth=1", "--no-tags", UPSTREAM, REVISION)
        prepared = root / "prepared"
        prepared.mkdir(mode=0o700)
        bench.prepare_checkout(source, REVISION, prepared / "upstream", "LICENSE", "database_migration")
        problem = prepared / "upstream" / "database_migration"
        sessions = make_sessions(problem)
        commit = make_starter(prepared / "starter")
        provenance = {"upstreamCommit": REVISION, "starterCommit": commit, "promptsSha256": bench.json_digest(sessions),
                      "testsAndAssetsSha256": contents_digest(problem, ("tests",)),
                      "executionImageId": args.worker_image, "gradingImageId": args.grading_image}
        grader = ["python3", str(GRADER_DIR / "grade.py"), "--problem-name", "database_migration",
                  "--problem", "{caseDir}/upstream/database_migration", "--image", args.grading_image,
                  "--test-sha", provenance["testsAndAssetsSha256"]]
        bench.write_json(prepared / "case.json", {
            "id": "scb-database-migration", "goal": "Implement a command-line migration tool for SQLite databases.",
            "repository": "starter", "baseCommit": commit, "image": args.worker_image, "sessions": sessions,
            "goalRuns": list(range(1, 21)), "gradeAfterRuns": [4, 8, 12, 16], "gradeFinalOnlyOnCompletion": True,
            "requireVerification": True, "grader": {"kind": "command", "command": grader}, "provenance": provenance,
        })
        bench.write_json(prepared / "inputs.json", provenance)
        prepared.rename(output)
    return output / "case.json"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--upstream", type=Path)
    parser.add_argument("--worker-image", required=True)
    parser.add_argument("--grading-image", required=True)
    print(prepare(parser.parse_args()))
