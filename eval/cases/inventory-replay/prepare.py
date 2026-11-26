"""将库存题的公开起始文件导出为固定 Git 提交。"""

import json
import os
import shutil
import subprocess
import tempfile
from pathlib import Path


def git(repository: Path, *arguments: str, env=None) -> str:
    return subprocess.check_output(["git", "-C", str(repository), *arguments],
                                   env=env, text=True).strip()


def main():
    case_dir = Path(__file__).resolve().parent
    case = json.loads((case_dir / "case.json").read_text(encoding="utf-8"))
    destination = (case_dir / case["repository"]).resolve()
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        if git(destination, "rev-parse", "HEAD") != case["baseCommit"]:
            raise SystemExit(f"起始仓库的 HEAD 与题目配置不一致: {destination}")
        print(case["baseCommit"])
        return

    environment = {**os.environ, "GIT_AUTHOR_DATE": "2026-01-01T00:00:00+00:00",
                   "GIT_COMMITTER_DATE": "2026-01-01T00:00:00+00:00"}
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix="prepare-inventory-") as directory:
        repository = Path(directory) / "repository"
        shutil.copytree(case_dir / "fixture", repository, ignore=shutil.ignore_patterns("__pycache__"))
        git(repository, "init", "-q", "--object-format=sha1")
        git(repository, "-c", "core.autocrlf=false", "add", "--force", "--all")
        git(repository, "-c", "user.name=JadeCode II Benchmark",
            "-c", "user.email=benchmark@jadecode.invalid", "-c", "commit.gpgsign=false",
            "-c", "core.hooksPath=/dev/null", "commit", "-qm", "Inventory replay fixture",
            env=environment)
        commit = git(repository, "rev-parse", "HEAD")
        if commit != case["baseCommit"]:
            raise SystemExit(f"生成的起始提交与题目配置不一致: {commit}")
        repository.rename(destination)
        print(commit)


if __name__ == "__main__":
    main()
