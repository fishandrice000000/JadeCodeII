"""Prepare the public prompts, isolated starter and pinned official SQLite migration tests."""
import argparse
import sys
import tempfile
from pathlib import Path

CASE_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(CASE_DIR.parents[2]))
from eval.engine.files import json_digest, local_environment, read_json, write_json
from eval.engine.workspace import git, prepare_checkout
from eval.suites.slopcodebench.inputs import REVISION, UPSTREAM, contents_digest, grader


def make_sessions(problem):
    layout = read_json(CASE_DIR / "runs.json")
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
    git(directory, "init", "-q", "--template=")
    git(directory, "add", "--force", "-A")
    env = {**local_environment(), "GIT_AUTHOR_DATE": "2000-01-01T00:00:00Z",
           "GIT_COMMITTER_DATE": "2000-01-01T00:00:00Z"}
    git(directory, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
              "-c", "core.hooksPath=/dev/null", "commit", "-qm", "Public SQLite migration starter", env=env)
    return git(directory, "rev-parse", "HEAD").decode().strip()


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
            git(source, "init", "-q", "--template=")
            git(source, "fetch", "-q", "--depth=1", "--no-tags", UPSTREAM, REVISION)
        prepared = root / "prepared"
        prepared.mkdir(mode=0o700)
        prepare_checkout(source, REVISION, prepared / "upstream", "LICENSE", "database_migration")
        problem = prepared / "upstream" / "database_migration"
        sessions = make_sessions(problem)
        commit = make_starter(prepared / "starter")
        provenance = {"upstreamCommit": REVISION, "starterCommit": commit, "promptsSha256": json_digest(sessions),
                      "testsAndAssetsSha256": contents_digest(problem, ("tests",)),
                      "executionImageId": args.worker_image, "gradingImageId": args.grading_image}
        write_json(prepared / "case.json", {
            "id": "scb-database-migration", "goal": "Implement a command-line migration tool for SQLite databases.",
            "repository": "starter", "baseCommit": commit, "image": args.worker_image, "sessions": sessions,
            "goalRuns": list(range(1, 21)), "gradeAfterRuns": [4, 8, 12, 16],
            "requireVerification": True, "grader": grader(CASE_DIR, "database_migration", args.grading_image, provenance["testsAndAssetsSha256"]), "provenance": provenance,
        })
        write_json(prepared / "inputs.json", provenance)
        prepared.rename(output)
    return output / "case.json"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--upstream", type=Path)
    parser.add_argument("--worker-image", required=True)
    parser.add_argument("--grading-image", required=True)
    print(prepare(parser.parse_args()))
