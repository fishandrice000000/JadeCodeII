#!/usr/bin/env python3
"""从固定题库提交生成只含公开起始材料的 Workspace 和独立评测输入。"""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


CASE_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(CASE_DIR.parents[1]))
import benchmark as bench


UPSTREAM = "https://github.com/gabeorlanski/scb-problems.git"
REVISION = "9cd9ca3a51c3d3e2a99d2488a25baf73a2204451"
IMAGE = "jadecodeii-scb-file-backup:local"
SIZES = (5, 6, 4, 5)
PUBLIC_FILES = (
    "A/B/C/D.py", "A/B/E.bin", "A/F/G.bin", "A/F/H.py", "A/I.py", "A/J.bin", "A/K.html",
    "A/L.md", "M.py", "N.py", "O.md",
)


def contents_digest(problem, directories=("tests", "files")):
    """覆盖受信测试及公开静态资源，保留文件名、链接目标与内容。"""
    records = []
    for name in directories:
        directory = problem / name
        if not directory.is_dir():
            raise FileNotFoundError(directory)
        for path in sorted(directory.rglob("*")):
            if path.is_symlink():
                payload = "symlink:" + os.readlink(path)
            elif path.is_file():
                payload = hashlib.sha256(path.read_bytes()).hexdigest()
            else:
                continue
            records.append((str(path.relative_to(problem)), payload))
    return bench.json_digest(records)


def prompts(problem):
    layout = bench.read_json(CASE_DIR / "runs.json")
    if tuple(map(len, layout)) != SIZES:
        raise ValueError("题面必须按 5、6、4、5 条消息拆分")
    sessions = []
    for checkpoint, requests in enumerate(layout, start=1):
        lines = (problem / f"checkpoint_{checkpoint}.md").read_text(encoding="utf-8").splitlines()
        messages = []
        for request in requests:
            excerpts = []
            for start, end in request["lines"]:
                if not 4 <= start <= end <= len(lines):
                    raise ValueError(f"题面行范围无效: checkpoint_{checkpoint} {start}–{end}")
                excerpt = "\n".join(lines[start - 1:end]).strip()
                excerpts.append(excerpt.replace("%%%ENTRYPOINT:entry_file%%%", "backup_scheduler.py")
                                .replace("%%%ENTRYPOINT:entry_command%%%", "python3 backup_scheduler.py"))
            message = "\n\n".join([request["request"], *excerpts])
            if sum(line.startswith("```") for line in message.splitlines()) % 2:
                raise ValueError(f"题面代码块未闭合: checkpoint_{checkpoint} {request['lines']}")
            messages.append(message)
        sessions.append(messages)
    return sessions


def create_starter(problem, starter):
    starter.mkdir()
    (starter / "README.md").write_text(
        "# Backup scheduler\n\nEntry point: `python3 backup_scheduler.py` from this directory.\n"
        "The environment includes Python 3.12 and PyYAML. The public mount tree used in the examples "
        "is in `files/`.\n", encoding="utf-8")
    for name in PUBLIC_FILES:
        target = starter / "files" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(problem / "files" / name, target)
    bench.git(starter, "init", "-q", "--template=")
    bench.git(starter, "add", "--force", "-A")
    env = {**bench.observation.local_environment(), "GIT_AUTHOR_DATE": "2000-01-01T00:00:00Z",
           "GIT_COMMITTER_DATE": "2000-01-01T00:00:00Z"}
    bench.git(starter, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
              "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false", "commit", "-qm",
              "SlopCodeBench file_backup public starting tree", env=env)
    return bench.git(starter, "rev-parse", "HEAD").decode().strip()


def resolve_image(image):
    result = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", image], check=True,
                            capture_output=True, text=True, timeout=15, env=bench.observation.local_environment())
    identity = result.stdout.strip()
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", identity):
        raise ValueError(f"无法解析评测镜像 ID: {image}")
    subprocess.run(["docker", "run", "--rm", "--pull=never", "--network=none", "--entrypoint", "python3",
                    identity, "-c", "import yaml; from zoneinfo import ZoneInfo; ZoneInfo('America/New_York')"],
                   check=True, timeout=30, env=bench.observation.local_environment())
    return identity


def prepare(output, repository, image):
    image_id = resolve_image(image)
    output = output.resolve()
    output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".prepare-file-backup-") as temporary:
        root = Path(temporary)
        if repository is None:
            repository = root / "source"
            repository.mkdir()
            bench.git(repository, "init", "-q", "--template=")
            bench.git(repository, "fetch", "--quiet", "--depth=1", "--no-tags", UPSTREAM, REVISION)
        prepared = root / "prepared"
        prepared.mkdir(mode=0o700)
        upstream = prepared / "upstream"
        # Git 只导出提交中的文件，工作树的任何本地修改及 Git 历史均不进入产物。
        bench.prepare_checkout(repository, REVISION, upstream, "LICENSE", "file_backup")
        problem = upstream / "file_backup"
        # 上游 tests/conftest.py 通过这个路径寻找 config.yaml 声明的静态资源。
        assets = problem / "tests/assets"
        assets.mkdir(exist_ok=True)
        (assets / "files").symlink_to("../../files", target_is_directory=True)
        sessions = prompts(problem)
        starter_commit = create_starter(problem, prepared / "starter")
        provenance = {
            "upstreamCommit": REVISION,
            "starterCommit": starter_commit,
            "promptsSha256": bench.json_digest(sessions),
            "testsAndAssetsSha256": contents_digest(problem),
            "executionImageId": image_id,
            "gradingImageId": image_id,
        }
        bench.write_json(prepared / "inputs.json", provenance)
        case = {
            "id": "scb-file-backup", "repository": "starter", "baseCommit": starter_commit,
            "goal": "Implement a command-line backup scheduler that reads job schedules and emits an event history.",
            "sessions": sessions, "image": image_id, "provenance": provenance,
            "goalRuns": list(range(1, sum(map(len, sessions)) + 1)), "gradeAfterRuns": [5, 11, 15],
            "gradeFinalOnlyOnCompletion": True, "requireVerification": True,
            "grader": {"kind": "command", "command": [
                "python3", str(CASE_DIR / "grade.py"), "--problem", "{caseDir}/upstream/file_backup",
                "--image", image_id, "--test-sha", provenance["testsAndAssetsSha256"],
            ]},
        }
        bench.write_json(prepared / "case.json", case)
        if output.exists():
            if (bench.read_json(output / "case.json") != case or bench.read_json(output / "inputs.json") != provenance
                    or contents_digest(output / "upstream/file_backup") != provenance["testsAndAssetsSha256"]
                    or bench.git(output / "starter", "rev-parse", "HEAD").decode().strip() != starter_commit):
                raise ValueError(f"已有评测输入与本次准备不一致: {output}")
        else:
            prepared.rename(output)
    return output / "case.json"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=bench.EVAL / "local/scb-file-backup")
    parser.add_argument("--upstream", type=Path, help="已有固定提交的本地 Git 题库，省略时获取该提交")
    parser.add_argument("--image", default=IMAGE)
    args = parser.parse_args()
    print(prepare(args.output, args.upstream, args.image))


if __name__ == "__main__":
    main()
