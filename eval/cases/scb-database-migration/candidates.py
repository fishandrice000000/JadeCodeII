"""Archive the workspace at each persisted candidate, verified with the production content digest."""
import json
import shutil
import sqlite3
import subprocess
import tempfile
from contextlib import closing
from pathlib import Path

from prepare_case import bench


def observe(database, archive, case, stop):
    output = archive / "candidates"
    output.mkdir(mode=0o700)
    captured = set()
    errors = {}
    workspace = database.parent.parent / "workspace"
    with tempfile.TemporaryDirectory() as temp:
        cache = Path(temp)
        repo = cache / "repository"
        base = bench.start_workspace(case["repository"], case["baseCommit"], repo)
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=2)) as db:
            while not stop.is_set():
                try:
                    rows = db.execute("""
                        SELECT v.id, v.executor_run_id, v.executor_final_reply_id, v.content_digest
                        FROM verifier_runs v
                        WHERE v.status != 'COMPLETED' ORDER BY v.created_order DESC
                    """).fetchall()
                except sqlite3.OperationalError:
                    rows = []
                for vid, run_id, reply_id, expected in rows:
                    if vid in captured or not expected:
                        continue
                    try:
                        with tempfile.TemporaryDirectory(dir=cache) as work:
                            saved = Path(work) / "candidate"
                            shutil.copytree(workspace, saved, symlinks=True)
                            actual = subprocess.check_output(
                                bench.java(bench.EVAL / "java/BenchmarkCandidateDigest.java", saved),
                                env=bench.observation.local_environment(), text=True, timeout=45).strip()
                            if actual != expected:
                                raise ValueError("candidate content digest changed")
                            env = {**bench.observation.local_environment(), "GIT_DIR": str(repo / ".git"),
                                   "GIT_WORK_TREE": str(saved), "GIT_INDEX_FILE": str(Path(work) / "index")}
                            bench.git(saved, "read-tree", base, env=env)
                            bench.git(saved, "add", "-A", "--", ".", ":(exclude).jadecode-verification-copy", env=env)
                            patch = output / f"{vid}.diff"
                            with patch.open("wb") as stream:
                                bench.git(saved, "diff", "--cached", "--binary", "--no-ext-diff", "--no-textconv",
                                          "--src-prefix=a/", "--dst-prefix=b/", base, env=env, stdout=stream)
                            bench.write_json(output / f"{vid}.json", {
                                "id": vid, "runId": run_id, "replyId": reply_id, "contentDigest": expected,
                                "patch": patch.name, "patchSha256": bench.file_digest(patch)})
                            captured.add(vid)
                            errors.pop(vid, None)
                    except (OSError, ValueError, subprocess.SubprocessError) as error:
                        errors[vid] = str(error)
                stop.wait(1)
    (output / "capture-errors.json").write_text(json.dumps(errors, ensure_ascii=False, indent=2) + "\n")
