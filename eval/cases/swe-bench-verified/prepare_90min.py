"""导出本轮三条固定 SWE-bench 记录并获取对应的起始提交。"""

import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

import pyarrow.parquet as pq
from huggingface_hub import hf_hub_download


CASES = (
    "scikit-learn__scikit-learn-13142",
    "sphinx-doc__sphinx-10673",
    "sympy__sympy-17630",
)


def prepare_repository(destination: Path, row: dict):
    base = row["base_commit"]
    if not destination.exists():
        with tempfile.TemporaryDirectory(dir=destination.parent, prefix="prepare-swe-") as directory:
            repository = Path(directory) / "repository"
            subprocess.run(["git", "init", "-q", "--bare", "--initial-branch=benchmark-base",
                            repository], check=True)
            subprocess.run(["git", "-C", repository, "fetch", "--depth=1", "--no-tags",
                            f"https://github.com/{row['repo']}.git",
                            f"{base}:refs/heads/benchmark-base"], check=True)
            repository.rename(destination)
    subprocess.run(["git", "-C", destination, "cat-file", "-e", f"{base}^{{commit}}"], check=True)
    print(f"{row['instance_id']} {base}")


def main():
    directory = Path(__file__).resolve().parent
    local = directory.parents[1] / "local"
    local.mkdir(exist_ok=True)
    cases = [json.loads((directory / f"{name}.json").read_text(encoding="utf-8")) for name in CASES]
    sources = {(case["grader"]["datasetFile"], case["grader"]["datasetRevision"],
                case["grader"]["datasetSha256"]) for case in cases}
    if len(sources) != 1:
        raise SystemExit("三道题的固定数据文件、修订版与摘要必须相同")
    output, revision, digest = sources.pop()
    parquet = hf_hub_download(repo_id="princeton-nlp/SWE-bench_Verified", repo_type="dataset",
                              revision=revision, filename="data/test-00000-of-00001.parquet",
                              cache_dir=local / "hf-cache")
    records = {row["instance_id"]: row for row in pq.read_table(parquet).to_pylist()}
    rows = [records[case["grader"]["instanceId"]] for case in cases]
    content = (json.dumps(rows, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode("utf-8")
    if hashlib.sha256(content).hexdigest() != digest:
        raise SystemExit("导出的 SWE-bench 数据与固定摘要不一致")

    target = directory / output
    if target.exists():
        if target.read_bytes() != content:
            raise SystemExit(f"已有数据文件与固定摘要不一致: {target}")
    else:
        with target.open("xb") as stream:
            stream.write(content)
    for case, row in zip(cases, rows, strict=True):
        prepare_repository((directory / case["repository"]).resolve(), row)


if __name__ == "__main__":
    main()
