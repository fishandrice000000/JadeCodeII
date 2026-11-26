"""从跟踪的起始文件构造一个可供试次隔离复制的 Git 仓库。"""

import os
import shutil
import subprocess
import tempfile
from pathlib import Path


def main():
    case = Path(__file__).resolve().parent
    destination = case.parents[1] / "local" / "settlement"
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        raise SystemExit(f"起始仓库已存在: {destination}")
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix="prepare-settlement-") as directory:
        repository = Path(directory) / "settlement"
        shutil.copytree(case / "fixture", repository, ignore=shutil.ignore_patterns("__pycache__"))
        subprocess.run(["git", "init", "-q", repository], check=True)
        subprocess.run(["git", "-C", repository, "add", "."], check=True)
        environment = {**os.environ, "GIT_AUTHOR_DATE": "2026-01-01T00:00:00+00:00",
                       "GIT_COMMITTER_DATE": "2026-01-01T00:00:00+00:00"}
        subprocess.run(["git", "-C", repository, "-c", "user.name=JadeCode II Benchmark",
                        "-c", "user.email=benchmark@jadecode.invalid", "-c", "commit.gpgsign=false",
                        "-c", "core.hooksPath=/dev/null", "commit", "-qm", "Settlement fixture"],
                       check=True, env=environment)
        repository.rename(destination)
    subprocess.run(["git", "-C", destination, "rev-parse", "HEAD"], check=True)


if __name__ == "__main__":
    main()
