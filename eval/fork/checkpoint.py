"""检查点的内容封存、原生归属和离线完整性复核。"""

import hashlib
import re
from contextlib import closing
from pathlib import Path, PurePosixPath

from eval.agents.evidence import verify
from eval.agents.jade.metrics import evidence_end, open_trace
from eval.engine.archive import delivery, message_path, stages
from eval.engine.files import file_digest, read_json, write_json
from .workspace import runtime_path


MANIFEST = "checkpoint.json"
CHECKSUM = "checkpoint.sha256"
WORKSPACE = "workspace.tar"
TRACE = "trace.sqlite"
SCHEMA = 12


def messages(case):
    return [(number, position, prompt) for number, prompts in enumerate(case["sessions"], 1)
            for position, prompt in enumerate(prompts, 1)]


def position(case, number):
    session, prompt, _ = messages(case)[number - 1]
    return {"number": number, "sessionNumber": session, "promptNumber": prompt}


def artifacts(directory, *, exclude=()):
    found = {}
    for path in sorted(directory.rglob("*")):
        relative = path.relative_to(directory).as_posix()
        if relative == ".control" or relative.startswith(".control/"):
            continue
        if path.is_symlink():
            raise ValueError(f"归档含符号链接: {relative}")
        if path.is_file() and relative not in exclude:
            found[relative] = file_digest(path)
    return found


def artifact(directory, relative):
    name = PurePosixPath(relative)
    if not name.parts or name.is_absolute() or ".." in name.parts or str(name) != relative:
        raise ValueError(f"无效的归档相对路径: {relative}")
    path = directory / relative
    if path.resolve(strict=True) != path or not path.is_file():
        raise ValueError(f"归档资源未由本目录持有: {relative}")
    return path


def assert_messages(directory, case, start, through, task_id, workspace, *, inherited=()):
    trial = read_json(directory / "manifest.json")
    observed = {item["requestId"] for item in inherited}
    session_ids = {item["sessionNumber"]: item["native"]["sessionId"] for item in inherited}
    last = None
    case_messages = messages(case)
    with closing(open_trace(directory / TRACE)) as db:
        for number in range(start, through + 1):
            receipt = read_json(message_path(directory, number))
            native = receipt["native"]
            _, _, prompt = case_messages[number - 1]
            sent = "/goal " + prompt if number in case.get("goalRuns", ()) else prompt
            if (receipt["trialId"] != trial["trialId"] or any(receipt[key] != value
                    for key, value in position(case, number).items()) or receipt["requestId"] in observed
                    or receipt["bodySha256"] != hashlib.sha256(prompt.encode()).hexdigest()
                    or native["evidence"] != TRACE or native.get("taskId") != task_id
                    or native.get("requestId") != receipt["requestId"]
                    or native.get("bodySha256") != hashlib.sha256(sent.encode()).hexdigest()
                    or receipt["status"] not in ("COMPLETED", "ABORTED")):
                raise ValueError(f"消息 {number} 的试次归属或题面与原生回执不一致")
            verify(directory, "jade", receipt)
            owner = db.execute("SELECT task_id, workspace_path FROM sessions WHERE id=?",
                               (native["sessionId"],)).fetchone()
            if owner is None or tuple(owner) != (task_id, str(workspace)):
                raise ValueError(f"消息 {number} 并非由预期 Task 和工作区执行")
            session_no = receipt["sessionNumber"]
            native_session = native["sessionId"]
            previous = session_ids.get(session_no)
            if (previous is not None and native_session != previous) or (
                    previous is None and native_session in session_ids.values()):
                raise ValueError(f"消息 {number} 的原生 Session 与题面边界不同")
            session_ids[session_no] = native_session
            observed.add(receipt["requestId"])
            last = receipt
            if receipt["status"] == "ABORTED":
                break
        actual = {row[0] for row in db.execute("SELECT client_request_id FROM session_input_messages WHERE source='USER'")}
        if actual != observed:
            raise ValueError("原生数据库的外部受理历史和试次回执不一致")
    return last


def publish(directory, record):
    record["artifacts"] = artifacts(directory, exclude=(MANIFEST, CHECKSUM))
    record["workspaceSha256"] = record["artifacts"][WORKSPACE]
    _validate(directory, record, verify_artifacts=False)
    write_json(directory / MANIFEST, record)
    checksum = directory / (CHECKSUM + ".tmp")
    with checksum.open("x", encoding="ascii") as stream:
        stream.write(file_digest(directory / MANIFEST) + "\n")
    checksum.replace(directory / CHECKSUM)


def inspect(path):
    directory = Path(path).resolve(strict=True)
    expected = artifact(directory, CHECKSUM).read_text(encoding="ascii").strip()
    manifest_path = artifact(directory, MANIFEST)
    if not re.fullmatch(r"[a-f0-9]{64}", expected) or file_digest(manifest_path) != expected:
        raise ValueError("检查点发布清单摘要不匹配")
    record = read_json(manifest_path)
    _validate(directory, record)
    return record


def _drain(db, receipt):
    if (receipt["status"] != "COMPLETE" or receipt["pendingTasks"] or receipt["blockedExecution"]
            or type(receipt["rounds"]) is not int or not 0 <= receipt["rounds"] <= 2):
        raise ValueError("检查点前缀缺少已排空的执行和记忆维护回执")
    attempts = db.execute("SELECT count(*) FROM model_attempts").fetchone()[0]
    if (not 0 <= receipt["modelAttemptsBefore"] <= receipt["modelAttemptsAfter"] == attempts
            or dict(db.execute("SELECT id, current_version FROM tasks")) != receipt["versions"]):
        raise ValueError("排空回执中的模型尝试或 Task 发布版本与 SQLite 不符")
    unfinished = db.execute("""
        SELECT 1 FROM task_rollout_requests WHERE completed=0
        UNION ALL SELECT 1 FROM task_memory_notes WHERE status='PENDING'
        UNION ALL SELECT 1 FROM curator_runs WHERE status='RUNNING' OR publication_status='PENDING'
        UNION ALL SELECT 1 FROM executor_runs WHERE status IN ('QUEUED','RUNNING')
        LIMIT 1
        """).fetchone()
    if unfinished:
        raise ValueError("SQLite 在已封存边界仍出现未完成的执行或记忆维护")
    sessions = []
    for identifier, task, registered in db.execute(
            "SELECT id, task_id, rollout_registered_through FROM sessions ORDER BY id"):
        latest = max((evidence_end(db, row[0]) or 0 for row in db.execute(
            "SELECT id FROM executor_runs WHERE session_id=?", (identifier,))), default=0)
        covered = 0
        for start, through, version in db.execute("""
            SELECT r.after_evidence_sequence, r.through_evidence_sequence, v.version
            FROM task_rollout_requests r LEFT JOIN task_versions v
            ON v.task_id=r.task_id AND v.version=r.completed_version
            WHERE r.session_id=? ORDER BY r.after_evidence_sequence
            """, (identifier,)):
            if version is None or start != covered:
                break
            covered = through
        if (registered, covered) != (latest, latest):
            raise ValueError(f"Session {identifier} 的记忆证据未连续覆盖到断点")
        sessions.append({"sessionId": identifier, "taskId": task, "registeredThrough": registered,
                         "latestEvidence": latest, "coveredThrough": covered})
    if sessions != receipt["sessions"]:
        raise ValueError("排空回执与 SQLite 的 Session 覆盖边界不符")


def _validate(directory, record, *, verify_artifacts=True):
    pinned = record["artifacts"]
    case = record["case"]
    after = record["afterMessage"]
    if (type(after) is not int or not 1 <= after < len(messages(case))
            or record["lastMessage"] != position(case, after) or record["nextMessage"] != position(case, after + 1)):
        raise ValueError("检查点的前后消息位置无效")
    root = runtime_path(directory, record["id"])
    if Path(record["workspace"]) != root / "workspace":
        raise ValueError("检查点工作区不是本资产的专用原路径")
    required = {TRACE, WORKSPACE, "manifest.json", "result.json", "sandbox.json", "cleanup.json",
                "service.json", "drain.json", "effective.json", "policy.json"}
    required.update(f"messages/{number}.json" for number in range(1, after + 1))
    if not required.issubset(pinned) or record["workspaceSha256"] != pinned[WORKSPACE]:
        raise ValueError("检查点缺少必需的归档资源")
    if verify_artifacts:
        for relative, digest in pinned.items():
            if file_digest(artifact(directory, relative)) != digest:
                raise ValueError(f"检查点资源摘要不匹配: {relative}")
    prefix = read_json(directory / "manifest.json")
    outcome = read_json(directory / "result.json")
    sandbox = read_json(directory / "sandbox.json")
    cleanup = read_json(directory / "cleanup.json")
    policy = read_json(directory / "policy.json")
    effective = read_json(directory / "effective.json")
    settings = read_json(directory / "service.json")
    if (case != prefix["case"] or outcome["trialId"] != prefix["trialId"]
            or prefix["agent"] != "jade" or not outcome.get("executionCompleted")
            or any(not item["phase"].startswith("grade/") for item in outcome["errors"])
            or cleanup["status"] != "CLEANED" or cleanup["errors"]):
        raise ValueError("检查点前缀未完成封存或清理")
    images = record["images"]
    if (policy["id"] != "prefix" or effective["id"] != "prefix" or settings != effective["settings"]
            or any(not re.fullmatch(r"sha256:[a-f0-9]{64}", images[key]) for key in ("workspaceId", "gatekeeperId"))
            or settings["defaultSandboxImage"] != images["workspaceId"]):
        raise ValueError("检查点的前缀策略、设置或镜像证据不一致")
    for stage, number in stages(case).items():
        if number <= after:
            delivery(directory, stage)
    with closing(open_trace(directory / TRACE)) as db:
        if (db.execute("PRAGMA user_version").fetchone()[0] != SCHEMA
                or db.execute("PRAGMA quick_check").fetchone()[0] != "ok"
                or db.execute("PRAGMA foreign_key_check").fetchone() is not None):
            raise ValueError("检查点 SQLite 版本或完整性校验失败")
        database_id = db.execute("SELECT database_id FROM service_state WHERE singleton=1").fetchone()[0]
        _drain(db, read_json(directory / "drain.json"))
    last = assert_messages(directory, case, 1, after, record["taskId"], record["workspace"])
    if (last["number"] != after or last["status"] != "COMPLETED" or last["native"]["sessionId"] != record["sessionId"]
            or any(sandbox[key] != item for key, item in {"databaseId": database_id, "schemaVersion": SCHEMA,
                "taskId": record["taskId"], "sessionId": record["sessionId"], "workspace": record["workspace"],
                "runId": last["native"]["runId"]}.items())):
        raise ValueError("检查点 SQLite、Sandbox 和最后一条消息对应不同的执行现场")
    if sandbox["image"]:
        image = sandbox["image"]
        if (pinned.get(image["artifact"]) != image["sha256"] or image["baseImageId"] != images["workspaceId"]
                or image["trustedImageId"] != images["gatekeeperId"]):
            raise ValueError("已封存的 Sandbox 镜像不属于检查点")
