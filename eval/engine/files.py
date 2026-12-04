"""Atomic archive files, deterministic digests and process environment."""
import hashlib
import json
import os
import tempfile
import time
from pathlib import Path

EVAL = Path(__file__).resolve().parents[1]
ROOT = EVAL.parent


def write_json(path, data):
    # 同一路径可被汇总器读取，替换完成时始终是一份完整的 JSON。
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as temp:
        temporary = Path(temp.name)
        try:
            json.dump(data, temp, ensure_ascii=False, indent=2)
            temp.write("\n")
            temp.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def json_digest(data):
    payload = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(payload).hexdigest()


def file_digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def local_environment():
    """评测用的子进程不使用模型凭据。"""
    return {key: value for key, value in os.environ.items()
            if key not in {"DEEPSEEK_API_KEY", "OPENCODE_GO_API_KEY", "JADECODEII_CONFIG"}}


def now_ms():
    return time.time_ns() // 1_000_000

def driver_digest():
    """Fingerprint the package code used by standard trials, independent of checkout location."""
    sources = [EVAL / "benchmark.py"]
    for group in ("engine", "grading", "agents", "reports"):
        sources.extend((EVAL / group).rglob("*.py"))
    return json_digest({path.relative_to(EVAL).as_posix(): file_digest(path) for path in sources})
