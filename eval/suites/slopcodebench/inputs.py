"""Pinned upstream source and trusted assets of a SlopCodeBench case."""
import hashlib
import os
from pathlib import Path

from eval.engine.files import json_digest

UPSTREAM = "https://github.com/gabeorlanski/scb-problems.git"
REVISION = "9cd9ca3a51c3d3e2a99d2488a25baf73a2204451"

SUITE = Path(__file__).resolve().parent


def grader(case_dir, problem, image, tests_digest):
    return {"kind": "command", "files": [str(SUITE / "inputs.py")],
            "command": ["python3", str(SUITE / "grader.py"), "--rules", str(case_dir / "rules.json"),
                        "--problem", "{caseDir}/upstream/" + problem, "--image", image, "--test-sha", tests_digest]}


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
    return json_digest(records)
