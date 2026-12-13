"""Create the three pinned Git starters used by the context-wait cases."""

import shutil
import sys
import tempfile
from pathlib import Path


CASES = Path(__file__).resolve().parent
sys.path.insert(0, str(CASES.parents[2]))

from eval.engine.case import read_case
from eval.engine.files import local_environment, read_json
from eval.engine.workspace import git


def prepare(name):
    case_file = CASES / name / "case.json"
    definition = read_json(case_file)
    repository = case_file.parent / definition["repository"]
    if not repository.exists() and not repository.is_symlink():
        repository.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="context-wait-fixture-", dir=repository.parent) as scratch:
            fixture = Path(scratch) / "repository"
            shutil.copytree(CASES / name / "fixture", fixture, ignore=shutil.ignore_patterns("__pycache__"))
            git(fixture, "init", "-q", "--object-format=sha1", "--template=")
            git(fixture, "-c", "core.autocrlf=false", "add", "--force", "--all")
            env = {**local_environment(),
                   "GIT_AUTHOR_NAME": "JadeCode II Benchmark", "GIT_COMMITTER_NAME": "JadeCode II Benchmark",
                   "GIT_AUTHOR_EMAIL": "benchmark@jadecode.invalid", "GIT_COMMITTER_EMAIL": "benchmark@jadecode.invalid",
                   "GIT_AUTHOR_DATE": "2026-01-01T00:00:00Z", "GIT_COMMITTER_DATE": "2026-01-01T00:00:00Z"}
            git(fixture, "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null",
                "commit", "-qm", f"Context wait fixture: {name}", env=env)
            base = git(fixture, "rev-parse", "HEAD").decode().strip()
            if base != definition["baseCommit"]:
                raise ValueError(f"{name} 的起始提交为 {base}，与题目清单不符")
            if not repository.exists() and not repository.is_symlink():
                fixture.rename(repository)
    return read_case(case_file)["baseCommit"]


if __name__ == "__main__":
    for name in ("config", "energy", "backup"):
        print(name, prepare(name))
