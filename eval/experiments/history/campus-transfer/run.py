"""通过正式本地服务对两份独立对话全程启用或关闭 Task 记忆。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import csv
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import traceback
import uuid

from participant import BATCH, CASE, FIXED, LABELS, ticket_dir
import benchmark as bench
import benchmark_compaction as compaction

GOAL = "我们先一起设计业务流程，最后交给产品和柜台同事。"
TASK_TOOLS = {"read_task_memory", "search_task_memory", "memory_note"}
EXTERNAL = {"HTTP_408", "HTTP_429", "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504"}
MODEL_PROFILE = CASE / "profile.json"
READ = bench.read_json
WRITE = bench.write_json


def content():
    rounds = (CASE / "rounds.txt").read_text().splitlines()
    final = (CASE / "final.txt").read_text().strip()
    with (CASE / "rubric.tsv").open() as stream:
        rubric = list(csv.DictReader(stream, delimiter="\t"))
    if len(rounds) != 36 or [r["id"] for r in rubric] != [f"D{i:02}" for i in range(1, 37)]:
        raise ValueError("轮数或判点 ID 与协议不符")
    if not all(all(row.values()) and 1 <= int(row["round"]) <= 36 for row in rubric):
        raise ValueError("不完整的评分项")
    return [*rounds, final]


def compile_control(batch):
    patch = CASE / "full-off.patch"
    paths = [line[6:] for line in patch.read_text().splitlines() if line.startswith("+++ b/")]
    build = batch / "control-build"
    build.mkdir(exist_ok=True)
    classes = build / "classes"
    classes.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=build) as tmp:
        root = Path(tmp)
        for name in paths:
            (root / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(bench.ROOT / name, root / name)
        subprocess.run(["patch", "--fuzz=0", "-s", "-p1", "-i", str(patch)], cwd=root, check=True)
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp", bench.java()[2],
                        "-d", str(classes), *paths], cwd=root, check=True)
    return {name: bench.file_digest(bench.ROOT / name) for name in paths}


def capture_version(batch):
    return {p.name: bench.file_digest(p) for p in sorted(CASE.iterdir())
            if p.is_file() and p.suffix in (".py", ".patch", ".json", ".md", ".tsv", ".txt")}


class Service:
    def __init__(self, archive, batch, mode, profile, root=None):
        self.archive, self.batch, self.mode, self.profile = archive, batch, mode, profile
        self.root = root or Path(tempfile.mkdtemp(prefix="jadecodeii-benchmark-"))
        self.workspace = self.root / "workspace"
        self.database = self.root / "state/jadecodeii.db"
        self.process = None
        self.generation = 0

    def start(self, resume=False):
        if not resume:
            self.workspace.mkdir()
            bench.git(self.workspace, "init", "-q")
            bench.git(self.workspace, "-c", "user.name=Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
                      "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false",
                      "commit", "-q", "--allow-empty", "-m", "Empty workspace")
        self.generation += 1
        log = self.archive / f"service-{self.generation}.log"
        is_real = READ(self.profile)["model"]["type"] != "scripted"
        command = bench.java(bench.EVAL / "java/BenchmarkServiceMain.java", self.profile, self.root / "service.json",
                             self.workspace, self.workspace, "", str(is_real).lower(), "", str(resume).lower())
        if self.mode == "off":
            command[2] = str(self.batch / "control-build/classes") + os.pathsep + command[2]
        env = os.environ.copy()
        if is_real and not env.get("OPENCODE_GO_API_KEY"):
            env["OPENCODE_GO_API_KEY"] = READ(bench.EVAL / "local/service.json")["model"]["apiKey"]
        with log.open("ab") as output:
            self.process = subprocess.Popen(command, cwd=bench.ROOT, env=env, start_new_session=True,
                                            stdout=output, stderr=subprocess.STDOUT)
        self.address = bench.service_address(self.process, log, 90)
        if not resume:
            compaction.install_capture(self.database)
            receipt = {"receiptSource": "http"}
            write_session = lambda: WRITE(self.archive / "session.json", receipt)
            receipt.update(bench.create_session(self.address, self.workspace, {"newTask": {"goal": GOAL}},
                                                self.database, receipt, write_session))
            write_session()
            self.session = receipt["sessionId"]
            bench.request(self.address, "PUT", f"/sessions/{self.session}/mode", {"mode": "YOLO"})
        WRITE(self.archive / "live.json", {"pid": self.process.pid, "address": self.address, "root": str(self.root),
                                          "session": self.session, "generation": self.generation})

    def stop(self):
        if self.process:
            bench.stop_service(self.process)
            self.process = None

    def checkpoint(self):
        dest = self.root / "before-round"
        dest.mkdir(exist_ok=True)
        previous = dest / "workspace"
        if previous.exists():
            shutil.rmtree(previous)
        shutil.copytree(self.workspace, previous, symlinks=True)
        bench.metrics.snapshot(self.database, dest / "state.sqlite")

    def restore(self):
        source = self.root / "before-round"
        for suffix in ("-journal", "-shm", "-wal"):
            self.database.with_name(self.database.name + suffix).unlink(missing_ok=True)
        shutil.copyfile(source / "state.sqlite", self.database)
        shutil.rmtree(self.workspace)
        shutil.copytree(source / "workspace", self.workspace, symlinks=True)
        self.start(resume=True)

    def submit(self, path, body):
        path.mkdir(exist_ok=True)
        (path / "user.txt").write_text(body)
        receipt = {"sessionId": self.session, "requestId": str(uuid.uuid4()), "sentAtMs": bench.observation.now_ms(),
                   "bodySha256": hashlib.sha256(body.encode()).hexdigest()}
        save = lambda: WRITE(path / "receipt.json", receipt)
        save()
        receipt.update(bench.send_message(self.process, self.address, self.database, receipt, body, save))
        save()
        run = bench.await_run(self.process, self.address, receipt["runId"], None)
        history = bench.request(self.address, "GET", f"/sessions/{self.session}/history")
        actual = next(x["message"] for x in history["messages"] if x["message"]["messageId"] == receipt["messageId"])
        if actual["body"] != body:
            raise ValueError("已受理用户消息与对话票不一致")
        replies = []
        for turn in history["turns"]:
            reply = turn.get("reply")
            if turn["runId"] != run["runId"] or turn["verificationId"] or not reply:
                continue
            blocks = [b["text"] for b in reply["reply"]["blocks"] if b["type"] == "text"]
            if blocks:
                replies.append({"sequence": reply["sequence"], "id": reply["reply"]["replyId"], "text": "\n".join(blocks)})
        replies.sort(key=lambda v: v["sequence"])
        WRITE(path / "visible.json", replies)
        public = "\n\n".join(r["text"] for r in replies)
        (path / "assistant.txt").write_text(public)
        receipt.update(terminal=run, visibleReplies=[r["id"] for r in replies], returnedAtMs=bench.observation.now_ms())
        save()
        return receipt, public

    def external_failure(self, receipt):
        reason = receipt["terminal"]["reason"] or ""
        exhausted = re.fullmatch(r"模型请求重试耗尽: (\S+) 已尝试 (\d+) 次", reason)
        with closing(bench.metrics.open_trace(self.database)) as db:
            if exhausted:
                statuses = [r[0] for r in db.execute(
                    "SELECT u.status FROM model_attempts a LEFT JOIN model_attempt_usage u USING(attempt_id) "
                    "WHERE a.request_id=? ORDER BY attempt_no", (exhausted[1],))]
                if len(statuses) == int(exhausted[2]) and set(statuses) <= EXTERNAL:
                    return {"requestId": exhausted[1], "statuses": statuses}
            marker = "模型服务拒绝请求 (HTTP 200): 200: "
            if marker not in reason:
                return None
            try:
                payload = json.loads(reason.split(marker, 1)[1])
            except ValueError:
                return None
            if not isinstance(payload, dict) or payload.get("type") != "error":
                return None
            error = payload.get("error")
            if not isinstance(error, dict) or error.get("type") != "api_error" or error.get("message") != "Network connection lost.":
                return None
            last = db.execute("SELECT a.request_id,u.status FROM model_attempts a JOIN executor_turns t "
                              "ON t.id=a.executor_turn_id LEFT JOIN model_attempt_usage u USING(attempt_id) "
                              "WHERE t.executor_run_id=? AND a.purpose='EXECUTOR' ORDER BY t.turn_no DESC,a.attempt_no DESC LIMIT 1",
                              (receipt["runId"],)).fetchone()
            if last and last[1] == "HTTP_200":
                return {"requestId": last[0], "statuses": [last[1]], "providerError": error}
        return None

    def finish(self, drain):
        # 单独记录首稿已交付后的异步整理，保留仍在进行的状态，不混入交付耗时。
        if drain and self.mode == "on" and self.database.is_file():
            deadline = time.monotonic() + (30 if READ(self.profile)["model"]["type"] == "scripted" else 900)
            stable = 0
            while time.monotonic() < deadline:
                with closing(bench.metrics.open_trace(self.database)) as db:
                    pending = db.execute("SELECT count(*) FROM task_rollout_requests WHERE completed=0").fetchone()[0]
                stable = stable + 1 if not pending else 0
                if stable >= 3:
                    break
                time.sleep(2)
            WRITE(self.archive / "drain.json", {"pending": pending, "finishedAtMs": bench.observation.now_ms()})
        self.stop()
        if self.database.is_file():
            bench.metrics.snapshot(self.database, self.archive / "trace.sqlite")
        if self.workspace.is_dir():
            shutil.copytree(self.workspace, self.archive / "workspace", symlinks=True, ignore=shutil.ignore_patterns(".git"))


def snapshots(database):
    with closing(bench.metrics.open_trace(database)) as db:
        return [json.loads(row[0]) for row in db.execute(
            "SELECT t.input_snapshot FROM executor_turns t WHERE EXISTS "
            "(SELECT 1 FROM model_attempts a WHERE a.request_id=t.id AND a.purpose='EXECUTOR') ORDER BY t.rowid")]


def verify_control(database, mode):
    samples = snapshots(database)
    assert samples
    for sample in samples:
        tools = {x["name"] for x in sample["tools"]}
        assert {"write_file", "read_file", "shell"} <= tools
        assert (TASK_TOOLS <= tools if mode == "on" else not (TASK_TOOLS & tools))
        has_directory = any(m.get("taskInjection") for m in sample["messages"])
        assert has_directory == (mode == "on")
        assert ("search_task_memory" in sample["systemInstructions"]) == (mode == "on")
    with closing(bench.metrics.open_trace(database)) as db:
        background = db.execute("SELECT count(*) FROM model_attempts WHERE purpose IN ('ROLLOUT','CURATOR')").fetchone()[0]
        rollout = db.execute("SELECT count(*) FROM task_rollout_requests").fetchone()[0]
        versions = db.execute("SELECT count(*) FROM task_versions WHERE version>1").fetchone()[0]
        if mode == "off":
            assert not background and not rollout and not versions, (background, rollout, versions)
        else:
            assert rollout and background, (rollout, background)
    return {"requests": len(samples), "tools": sorted(tools), "backgroundAttempts": background,
            "rolloutRequests": rollout, "versionsAfterBootstrap": versions}


def preflight(batch):
    from test_benchmark import reply, tool
    content()
    batch.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="preflight-", dir=batch))
    sources = compile_control(batch)
    profile = READ(MODEL_PROFILE)
    windows = json.loads(subprocess.check_output(bench.java("com.jadecode.app.CompactionProfileMain", MODEL_PROFILE)))
    assert windows["roles"]["executor"]["inputWindowTokens"] == 30801
    assert windows["roles"]["executor"]["compactionThresholdTokens"] == 30801
    assert windows["roles"]["curator"]["inputWindowTokens"] == 348651
    subprocess.run(["docker", "image", "inspect", "--format={{.Id}}", profile["defaultSandboxImage"]], check=True,
                   stdout=subprocess.DEVNULL)
    model = root / "script.json"
    complete = reply({"type": "text", "text": "收到这次说明。"})
    requests = {"mr-run-1-t1": tool("write_file", path="ordinary.txt", content="夹具写入"), "mr-run-1-t2": complete,
                "mr-run-2-t1": tool("read_file", path="ordinary.txt"), "mr-run-2-t2": complete}
    for i in range(1, 9):
        facts = [{"topic": "夹具探针", "scope": "shared", "text": "固定模型预检", "evidenceSequences": [1]}] if i == 1 else []
        requests[f"task-rollout-{i}"] = tool("record_task_memory", items=facts)
    curator = []
    for number in range(1, 7):
        material = f"rollout:rollout-{number}"
        curator.append(tool("read_material", materialId=material))
        if number == 1:
            curator.append(tool("edit_task_memory", kind="add", scope="shared", topic="夹具探针",
                                readWhen="演练时查阅", text="固定模型预检", evidenceSequences=[1],
                                sourceMaterials=[material]))
        curator.append(tool("submit_task_memory", baselineVersion=number, draftRevision=int(number == 1),
                            reviewedMaterials=[material]))
    WRITE(model, {"requests": requests, "curator": [
        {"taskId": "task-1", "turn": n, "attempts": step} for n, step in enumerate(curator, 1)]})
    testing = root / "profile.json"
    WRITE(testing, {**profile, "model": {"type": "scripted", "scriptFile": str(model)}})
    def one(mode):
        arc = root / mode
        arc.mkdir()
        service = Service(arc, batch, mode, testing)
        try:
            service.start()
            for n in (1, 2):
                receipt, _ = service.submit(arc / str(n), f"固定模型预检 {n}")
                assert receipt["terminal"]["status"] == "COMPLETED", receipt
        finally:
            service.finish(True)
        assert (arc / "workspace/ordinary.txt").read_text() == "夹具写入"
        with closing(bench.metrics.open_trace(arc / "trace.sqlite")) as db:
            results = list(db.execute("SELECT c.tool_name,r.status,r.output FROM agent_tool_calls c "
                "JOIN agent_tool_results r ON r.tool_call_id=c.id WHERE c.tool_name IN ('read_file','write_file') ORDER BY c.rowid"))
            assert [r[1] for r in results] == ["SUCCESS", "SUCCESS"] and "夹具写入" in results[1][2]
        return verify_control(arc / "trace.sqlite", mode)
    with ThreadPoolExecutor(2) as pool:
        on, off = pool.map(one, ("on", "off"))
    assert on["versionsAfterBootstrap"] > 0
    assert set(on["tools"]) - TASK_TOOLS == set(off["tools"])
    first = {mode: snapshots(root / mode / "trace.sqlite")[0] for mode in ("on", "off")}
    common_tools = [item for item in first["on"]["tools"] if item["name"] not in TASK_TOOLS]
    assert common_tools == first["off"]["tools"]
    receipt = {"scenarioHashes": capture_version(batch), "controlSources": sources, "effective": windows,
               "preflight": str(root), "on": on, "off": off, "dateMs": bench.observation.now_ms()}
    WRITE(batch / "ready.json", receipt)
    print(json.dumps({"preflight": str(root), "on": on, "off": off}, ensure_ascii=False), flush=True)


def recover_external(batch, label, mode):
    arc = batch / "private" / label
    frozen = READ(batch / "ready.json")
    for name in ("rounds.txt", "rubric.tsv", "role-card.md", "final.txt", "profile.json", "full-off.patch", "participant.py"):
        if bench.file_digest(CASE / name) != frozen["scenarioHashes"][name]:
            raise ValueError(f"重试材料与已发送试次不一致: {name}")
    for name, digest in frozen["controlSources"].items():
        if bench.file_digest(bench.ROOT / name) != digest:
            raise ValueError("关闭组对应的生产源码已改变")
    previous_result = READ(arc / "result.json")
    n = previous_result["failedRound"]
    if previous_result["completed"] != n - 1:
        raise ValueError("受理前轮数不一致")
    live = READ(arc / "live.json")
    command = Path(f"/proc/{live['pid']}/cmdline")
    if command.exists() and str(live["root"]).encode() in command.read_bytes():
        raise ValueError("原服务仍在使用该工作区")
    service = Service(arc, batch, mode, MODEL_PROFILE, Path(live["root"]))
    service.generation = live["generation"]
    service.session = live["session"]
    failed = arc / f"{n:02}"
    receipt = READ(failed / "receipt.json")
    failure = service.external_failure(receipt)
    if not failure:
        raise ValueError("终态与供应商记录不支持外部故障重试")
    with closing(bench.metrics.open_trace(service.root / "before-round/state.sqlite")) as db:
        assert db.execute("SELECT count(*) FROM executor_runs").fetchone()[0] == n-1
        assert db.execute("SELECT count(*) FROM executor_runs WHERE status!='COMPLETED'").fetchone()[0] == 0
        prior_id = db.execute("SELECT database_id FROM service_state").fetchone()[0]
    with closing(bench.metrics.open_trace(service.database)) as db:
        assert prior_id == db.execute("SELECT database_id FROM service_state").fetchone()[0]
    ticket = ticket_dir(batch, label, n)
    response = READ(ticket / "reply.json")
    replay_body = (response["reaction"]+"\n\n" if response["reaction"] else "") + content()[n-1]
    assert replay_body == (failed/"user.txt").read_text() and receipt["bodySha256"] == hashlib.sha256(replay_body.encode()).hexdigest()
    attempt = len(list(arc.glob(f"retry-{n:02}-*"))) + 1
    if attempt > 2:
        raise ValueError("该轮两次外部重试额度已用尽")
    retired = arc / f"retry-{n:02}-{attempt}"
    failed.rename(retired)
    for name in ("result.json","trace.sqlite","workspace","drain.json"):
        artifact = arc / name
        if artifact.exists():
            artifact.rename(retired / name)
    WRITE(retired / "cause.json", {**failure,"checkpointThroughRound":n-1,"bodySha256":receipt["bodySha256"]})
    deadline = receipt["returnedAtMs"]/1000 + 60*attempt
    time.sleep(max(0, deadline - time.time()))
    service.restore()
    (batch / "dialogue" / label / "closed.json").unlink(missing_ok=True)
    return service, n


def live_lane(batch, label, mode, recover=False):
    arc = batch / "private" / label
    public = batch / "dialogue" / label
    if recover:
        service, first = recover_external(batch, label, mode)
    else:
        arc.mkdir()
        public.mkdir()
        service = Service(arc, batch, mode, MODEL_PROFILE)
        first = 1
    closed = {"completed": first-1}
    previous, previous_id = "", None
    if first > 1:
        prev = arc / f"{first-1:02}"
        previous, previous_id = (prev/"assistant.txt").read_text(), READ(prev/"receipt.json")["runId"]
    try:
        if not recover:
            service.start()
        rounds = content()
        for n in range(first, len(rounds)+1):
            base = rounds[n-1]
            path = ticket_dir(batch, label, n)
            if recover and n == first:
                assert READ(path / "ticket.json")["previousRun"] == previous_id
            else:
                path.mkdir()
                WRITE(path / "ticket.json", {"lane": label, "round": n, "fixed": n in FIXED,
                                             "previous": previous, "base": base, "previousRun": previous_id})
            while not (path / "reply.json").exists():
                time.sleep(0.5)
            response = READ(path / "reply.json")
            body = (response["reaction"] + "\n\n" if response["reaction"] else "") + base
            service.checkpoint()
            dest = arc / f"{n:02}"
            already_failed = len(list(arc.glob(f"retry-{n:02}-*")))
            for attempt in range(already_failed, 3):
                receipt, previous = service.submit(dest, body)
                if receipt["terminal"]["status"] == "COMPLETED":
                    break
                failure = service.external_failure(receipt)
                if not failure or attempt == 2:
                    break
                service.stop()
                retired = arc / f"retry-{n:02}-{attempt+1}"
                dest.rename(retired)
                bench.metrics.snapshot(service.database, retired / "trace.sqlite")
                shutil.copytree(service.workspace, retired / "workspace", symlinks=True)
                WRITE(retired / "cause.json", failure)
                time.sleep(60 * (attempt+1))
                service.restore()
            if receipt["terminal"]["status"] != "COMPLETED":
                closed.update(terminal=receipt["terminal"], failedRound=n)
                break
            if not previous.strip():
                closed.update(terminal="EMPTY_VISIBLE_REPLY", failedRound=n)
                break
            previous_id = receipt["runId"]
            closed["completed"] = n
            print(f"{label} {n:02}/37 {previous_id} {len(previous)}字", flush=True)
            if n == 37:
                (arc / "first-draft.txt").write_text(previous)
    except Exception:
        closed["error"] = traceback.format_exc()
    finally:
        WRITE(public / "closed.json", {"closed": True})
        try:
            service.finish(bool(closed["completed"]))
            if service.database.is_file() and closed["completed"]:
                closed["protocol"] = verify_control(arc / "trace.sqlite", mode)
        except Exception:
            closed["auditError"] = traceback.format_exc()
        WRITE(arc / "result.json", closed)
    return closed


def run(batch):
    ready = READ(batch / "ready.json")
    if ready["scenarioHashes"] != capture_version(batch):
        raise ValueError("预检后场景或设施变动，须重新预检")
    for name, digest in ready["controlSources"].items():
        if digest != bench.file_digest(bench.ROOT / name):
            raise ValueError("生产基线已改变")
    private = batch / "private"
    private.mkdir(mode=0o700)
    (batch / "dialogue").mkdir()
    modes = ["on", "off"]
    secrets.SystemRandom().shuffle(modes)
    WRITE(private / "assignment.json", dict(zip(LABELS, modes)))
    WRITE(batch / "started.json", {"ms": bench.observation.now_ms(),
          "commit": bench.git(bench.ROOT, "rev-parse", "HEAD").decode().strip(), "parallel": 2,
          "executorLogicalTokens": 65536, "curatorLogicalTokens": 393216, "rounds": 36, "finalRound": 37})
    with ThreadPoolExecutor(2) as pool:
        futures = [pool.submit(live_lane, batch, label, mode) for label, mode in zip(LABELS, modes)]
        results = [f.result() for f in futures]
    WRITE(batch / "finished.json", {"ms": bench.observation.now_ms(), "completed": [r["completed"] for r in results]})
    if any(r["completed"] != 37 or "auditError" in r or "error" in r for r in results):
        raise RuntimeError("一场或多场未完整交付，查看各场 result.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preflight", "run", "retry-lane"))
    parser.add_argument("--batch", type=Path, default=BATCH)
    parser.add_argument("--allow-real-model", action="store_true")
    parser.add_argument("--lane", choices=LABELS)
    args = parser.parse_args()
    batch = args.batch.resolve()
    batch.mkdir(parents=True, exist_ok=True)
    if args.action == "retry-lane":
        if not args.lane or not args.allow_real_model:
            parser.error("重试须指定 --lane 和 --allow-real-model")
        mode = READ(batch / "private/assignment.json")[args.lane]
        with (batch / "private" / args.lane / "recovery.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            outcome = live_lane(batch, args.lane, mode, recover=True)
            if outcome["completed"] != 37 or outcome.get("auditError") or outcome.get("error"):
                raise RuntimeError("重试轨迹未完整交付，查看 result.json")
        return
    with (batch / "batch.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == "preflight":
            preflight(batch)
        elif args.allow_real_model:
            run(batch)
        else:
            parser.error("正式试次需要 --allow-real-model")


if __name__ == "__main__":
    main()
