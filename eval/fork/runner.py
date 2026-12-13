"""编排共同前缀、封存和逐个派生的标准评测试次。"""

import shutil
import uuid
from pathlib import Path
from tempfile import TemporaryDirectory

from eval.agents.jade import JadeAgent, JadeTrial, metrics
from eval.engine.archive import message_path
from eval.engine.case import read_case
from eval.engine.files import file_digest, read_json, write_json
from eval.engine.trial import grade_trial, prepare_trial, run_sessions
from eval.engine.workspace import git, save_patch, start_workspace
from eval.grading import criteria as grading_criteria
from . import checkpoint, observations, plan, report, service, workspace


PREFIX = {"id": "prefix"}


class CaptureFailed(RuntimeError):
    pass


def _build(compiled):
    return compiled.fingerprint()


class Evidence:
    def __init__(self, archive):
        self.archive = archive
        self.control = archive / ".control"
        self.control.mkdir(mode=0o700)
        self.database = self.control / "state/jadecodeii.db"
        self.log = archive / "service.log"
        self.state_log = archive / "state.log"
        self.branch = self.control / "branch.json"

    def snapshot(self):
        if self.database.is_file() and not (self.archive / checkpoint.TRACE).exists():
            metrics.snapshot_after_exit(self.database, self.archive / checkpoint.TRACE)

    def cleanup(self, compiled, source, session):
        if self.database.is_file() or (self.control / "restore.json").exists():
            service.state(compiled, "cleanup", self.control, source, session, self.state_log)
            receipt = read_json(self.control / "cleanup.json")
            if receipt.get("status") != "CLEANED" or receipt.get("errors"):
                raise RuntimeError("Java 资源回收未确认干净")
        else:
            write_json(self.control / "cleanup.json", {"status": "CLEANED", "removedContainers": [],
                                                       "removedImages": [], "errors": []})


def _effect(compiled, template, evidence, case, slot, image, allow):
    return service.prepare(compiled, template, evidence.control, case, slot.path, image, allow,
                           evidence.branch, evidence.log)


def _run_messages(case, archive, evidence, slot, baseline, template, active, result, first, through,
                  run_timeout, *, source=None, prefix=None):
    agent = JadeAgent(template, run_timeout=run_timeout)
    options = {}
    if source:
        previous = source["lastMessage"]["sessionNumber"]
        same_session = previous == source["nextMessage"]["sessionNumber"]
        options = {"task": source["taskId"], "prior_runs": [item["native"]["runId"] for item in prefix],
                   "resume_session": (previous, source["sessionId"]) if same_session else None}
    trial = JadeTrial(agent, case, archive, slot.path, evidence.database, active.process, active.address, **options)
    run_sessions(case, trial, archive, slot.path, baseline, evidence.control, result,
                 lambda: write_json(archive / "result.json", result), first=first, through=through)
    last = message_path(archive, through)
    result["executionCompleted"] = last.exists() and read_json(last)["status"] == "COMPLETED"
    return trial


def _partial(archive, slot, baseline, evidence, result):
    if baseline and not result.get("executionCompleted") and (archive / "messages").is_dir() and any(
            (archive / "messages").iterdir()):
        try:
            save_patch(slot.path, baseline, evidence.control / "partial.index", archive / "partial.diff")
            result["partialPatch"] = "partial.diff"
        except Exception as error:
            _error(result, "partial", error)


def _error(result, phase, error):
    result["errors"].append({"phase": phase, "error": repr(error)})


def _can_cleanup(error):
    return not isinstance(error, (service.LiveProcess, service.StateUnconfirmed, service.StateInterrupted))


def _finish(compiled, evidence, slot, owner, source, session, result, *, can_cleanup):
    if not can_cleanup:
        return False
    cleaned = False
    try:
        evidence.cleanup(compiled, source, session)
        cleaned = True
    except Exception as error:
        _error(result, "cleanup", error)
    try:
        service.publish_receipts(evidence.control, evidence.archive)
        if not cleaned:
            return False
        slot.clear(owner)
        if not any(entry["phase"] in {"execution", "partial", "snapshot"} for entry in result["errors"]):
            shutil.rmtree(evidence.control)
    except Exception as error:
        _error(result, "cleanup", error)
        return False
    return True


def _snapshot(evidence, result):
    try:
        evidence.snapshot()
        service.publish_receipts(evidence.control, evidence.archive)
    except Exception as error:
        _error(result, "snapshot", error)


def capture(case_file, template, after_message, output, *, compiled, allow_real_model=False,
            run_timeout=1800, grade_timeout=1800):
    case = case_file if isinstance(case_file, dict) else read_case(Path(case_file))
    template, output = Path(template).resolve(strict=True), Path(output).resolve()
    if type(after_message) is not int or not 1 <= after_message < len(checkpoint.messages(case)):
        raise ValueError("封存位置必须在最后一条消息之前")
    identifier = uuid.uuid4().hex
    build = _build(compiled)
    criteria, result = prepare_trial(case, "jade", output, profile={"checkpointId": identifier}, through=after_message)
    evidence = Evidence(output)
    write_json(evidence.branch, PREFIX)
    baseline = None
    record = None
    interrupted = None
    can_cleanup = True
    try:
        with workspace.exclusive(output, identifier, create=True) as slot:
            owner = result["trialId"]
            slot.claim(owner)
            try:
                try:
                    baseline = start_workspace(case["repository"], case["baseCommit"], slot.path)
                finally:
                    if slot.path.exists():
                        slot.record_workspace()
                preliminary = _effect(compiled, template, evidence, case, slot, case.get("image", ""), allow_real_model)
                reference = preliminary["settings"]["defaultSandboxImage"]
                images = {"workspaceRef": reference, "workspaceId": service.image_identity(reference),
                          "gatekeeperRef": service.GATEKEEPER, "gatekeeperId": service.image_identity(service.GATEKEEPER)}
                image = images["workspaceId"]
                effective = _effect(compiled, template, evidence, case, slot, image, allow_real_model)
                script_sha = service.script_identity(effective["settings"])
                with service.serve(compiled, template, evidence.control, case, slot.path, image, allow_real_model,
                                   evidence.branch, evidence.log) as active:
                    if read_json(evidence.control / "effective.json") != effective:
                        raise ValueError("服务实际启动设置与预检不同")
                    observations.install(evidence.database)
                    trial = _run_messages(case, output, evidence, slot, baseline, template, active, result,
                                          1, after_message, run_timeout)
                    if not result["executionCompleted"]:
                        raise ValueError("共同前缀未完成指定消息")
                    active.stop(seal=True)
                evidence.snapshot()
                last = checkpoint.assert_messages(output, case, 1, after_message, trial.task, slot.path)
                session = last["native"]["sessionId"]
                service.state(compiled, "capture", evidence.control, output, session, evidence.state_log)
                workspace.pack(slot.path, output / checkpoint.WORKSPACE)
                service.require_images(images)
                if service.script_identity(effective["settings"]) != script_sha:
                    raise ValueError("固定回复脚本在封存过程中变化")
                if _build(compiled) != build:
                    raise ValueError("评测构建在封存过程中变化")
                record = {"id": identifier, "case": case, "workspace": str(slot.path), "baseline": baseline,
                          "afterMessage": after_message, "sessionId": session, "taskId": trial.task, "build": build,
                          "images": images, "scriptSha256": script_sha,
                          "lastMessage": checkpoint.position(case, after_message),
                          "nextMessage": checkpoint.position(case, after_message + 1)}
            except (Exception, KeyboardInterrupt) as error:
                _error(result, "execution", error)
                can_cleanup = _can_cleanup(error)
                if isinstance(error, KeyboardInterrupt):
                    interrupted = error
            finally:
                if can_cleanup:
                    _snapshot(evidence, result)
                    _partial(output, slot, baseline, evidence, result)
                _finish(compiled, evidence, slot, owner, output, "", result, can_cleanup=can_cleanup)
    except (OSError, ValueError) as error:
        _error(result, "workspace", error)
    grade_trial(case, output, result, criteria, grade_timeout, through=after_message)
    if interrupted:
        raise interrupted
    if record is None or any(not error["phase"].startswith("grade/") for error in result["errors"]):
        raise CaptureFailed(f"检查点未发布，详见 {output / 'result.json'}")
    checkpoint.publish(output, record)
    return record


def _load(experiment, compiled):
    declaration = plan.normalize(experiment, Path.cwd()) if isinstance(experiment, dict) else plan.load(Path(experiment))
    root = Path(declaration["checkpoint"]).resolve(strict=True)
    source = checkpoint.inspect(root)
    if grading_criteria(source["case"]) != read_json(root / "manifest.json")["criteria"]:
        raise ValueError("当前判据与检查点的固定判据不同")
    build = _build(compiled)
    through = plan.validate(declaration, source, build)
    service.require_images(source["images"])
    return declaration, root, source, build, through


def _normalized(effective):
    settings = dict(effective["settings"])
    settings.pop("stateDirectory", None)
    return {**effective, "settings": settings}


def _preflight(compiled, template, slot, root, declaration, source, allow_real_model, diagnostics=None):
    owner = f"preflight-{uuid.uuid4().hex}"
    slot.claim(owner)
    try:
        slot.path.mkdir()
        slot.record_workspace()
        effective = {}
        checks = []
        with TemporaryDirectory(prefix="jade-fork-preflight-") as temporary:
            directory_root = diagnostics or Path(temporary)
            if diagnostics is not None:
                diagnostics.mkdir(mode=0o700)
            for branch in declaration["branches"]:
                directory = directory_root / branch["id"]
                directory.mkdir(mode=0o700)
                disk = directory / "branch.json"
                write_json(disk, branch)
                settings = service.prepare(compiled, template, directory, source["case"], slot.path,
                                           source["images"]["workspaceId"], allow_real_model, disk, directory / "service.log")
                checks.append(plan.preflight(source, root, branch, settings))
                effective[branch["id"]] = _normalized(settings)
            if diagnostics is not None:
                shutil.rmtree(diagnostics)
        return checks, effective
    finally:
        slot.clear(owner)


def check(experiment, template, *, compiled, allow_real_model=False):
    declaration, root, source, build, through = _load(experiment, compiled)
    template = Path(template).resolve(strict=True)
    with workspace.exclusive(root, source["id"]) as slot:
        checks, _ = _preflight(compiled, template, slot, root, declaration, source, allow_real_model)
        if _build(compiled) != build:
            raise ValueError("评测构建在预检期间变化")
    return {"id": declaration["id"], "checkpointId": source["id"], "build": build, "throughMessage": through,
            "branches": checks}


def _execute(compiled, template, slot, root, source, branch, expected, prefix, through, archive, *,
             allow_real_model, run_timeout, grade_timeout):
    case = source["case"]
    first = source["afterMessage"] + 1
    criteria, result = prepare_trial(case, "jade", archive, profile={"checkpointId": source["id"],
                                     "branchId": branch["id"]}, first=first, through=through)
    owner = result["trialId"]
    evidence = None
    claimed = False
    interrupted = None
    can_cleanup = True
    baseline = None
    try:
        if criteria != read_json(root / "manifest.json")["criteria"]:
            raise ValueError("判分规则较断点发生变化")
        evidence = Evidence(archive)
        write_json(evidence.branch, branch)
        slot.claim(owner)
        claimed = True
        service.require_images(source["images"])
        workspace.restore(root / checkpoint.WORKSPACE, slot, source["workspaceSha256"])
        baseline = git(slot.path, "rev-parse", "--verify", source["baseline"] + "^{commit}").decode().strip()
        if baseline != source["baseline"]:
            raise ValueError("工作区还原后丢失共同起始树")
        evidence.database.parent.mkdir(mode=0o700)
        shutil.copyfile(root / checkpoint.TRACE, evidence.database)
        if file_digest(evidence.database) != source["artifacts"][checkpoint.TRACE]:
            raise ValueError("待派生数据库内容与已封存断点不同")
        service.state(compiled, "derive", evidence.control, root, source["sessionId"], evidence.state_log)
        image = source["images"]["workspaceId"]
        effective = _effect(compiled, template, evidence, case, slot, image, allow_real_model)
        if (_normalized(effective) != expected
                or service.script_identity(effective["settings"]) != source["scriptSha256"]):
            raise ValueError("待启动分支与预检设置不同")
        with service.serve(compiled, template, evidence.control, case, slot.path, image, allow_real_model,
                           evidence.branch, evidence.log) as active:
            if read_json(evidence.control / "effective.json") != effective:
                raise ValueError("分支实际启动设置与预检不同")
            _run_messages(case, archive, evidence, slot, baseline, template, active, result, first, through,
                          run_timeout, source=source, prefix=prefix)
            active.stop()
        evidence.snapshot()
        checkpoint.assert_messages(archive, case, first, through, source["taskId"], slot.path, inherited=prefix)
        service.require_images(source["images"])
        if service.script_identity(effective["settings"]) != source["scriptSha256"]:
            raise ValueError("固定回复脚本在分支运行中变化")
    except (Exception, KeyboardInterrupt) as error:
        _error(result, "execution", error)
        can_cleanup = _can_cleanup(error)
        if isinstance(error, KeyboardInterrupt):
            interrupted = error
    finally:
        cleaned = False
        if claimed and can_cleanup:
            _snapshot(evidence, result)
            _partial(archive, slot, baseline, evidence, result)
            cleaned = _finish(compiled, evidence, slot, owner, root, source["sessionId"], result,
                              can_cleanup=can_cleanup)
    grade_trial(case, archive, result, criteria, grade_timeout, first=first, through=through)
    return result, cleaned, interrupted


def run(experiment, template, output, *, compiled, allow_real_model=False, run_timeout=1800, grade_timeout=1800):
    declaration, root, source, build, through = _load(experiment, compiled)
    template, output = Path(template).resolve(strict=True), Path(output).resolve()
    if output.is_relative_to(root) or output.is_relative_to(workspace.runtime_path(root, source["id"])):
        raise ValueError("实验输出目录必须独立于检查点和运行目录")
    interrupted = None
    with workspace.exclusive(root, source["id"]) as slot:
        output.mkdir(mode=0o700, parents=True)
        write_json(output / "experiment.json", declaration)
        schedule = {"checkpointId": source["id"], "build": build, "trials": [],
                    "experimentSha256": file_digest(output / "experiment.json"),
                    "checkpointSha256": (root / checkpoint.CHECKSUM).read_text(encoding="ascii").strip()}
        log = output / "run.json"
        write_json(log, schedule)
        try:
            checks, effective = _preflight(compiled, template, slot, root, declaration, source, allow_real_model,
                                           diagnostics=output / ".preflight")
            if _build(compiled) != build:
                raise ValueError("评测构建在预检期间变化")
            write_json(output / "preflight.json", {"branches": checks, "throughMessage": through})
            schedule["preflightSha256"] = file_digest(output / "preflight.json")
            write_json(log, schedule)
        except (Exception, KeyboardInterrupt) as error:
            schedule["error"] = repr(error)
            write_json(log, schedule)
            raise
        prefix = [read_json(message_path(root, number)) for number in range(1, source["afterMessage"] + 1)]
        for round_no, branch in plan.schedule(declaration):
            identifier = branch["id"]
            relative = f"trials/{round_no:03d}-{identifier}"
            archive = output / relative
            entry = {"round": round_no, "branchId": identifier, "path": relative}
            schedule["trials"].append(entry)
            write_json(log, schedule)
            try:
                if _build(compiled) != build:
                    raise ValueError("评测构建在后续分支开始前变化")
                result, cleaned, interrupted = _execute(compiled, template, slot, root, source, branch,
                    effective[identifier], prefix, through, archive, allow_real_model=allow_real_model,
                    run_timeout=run_timeout, grade_timeout=grade_timeout)
                entry.update(trialId=result["trialId"], status=result["status"], artifacts=checkpoint.artifacts(archive))
                execution_errors = [item["error"] for item in result["errors"] if item["phase"] in ("execution", "snapshot")]
                if execution_errors:
                    entry["error"] = "; ".join(execution_errors)
                if _build(compiled) != build:
                    raise ValueError("试次执行期间评测构建发生变化")
            except (Exception, KeyboardInterrupt) as error:
                entry["error"] = repr(error)
                cleaned = False
                if isinstance(error, KeyboardInterrupt):
                    interrupted = error
            write_json(log, schedule)
            if not cleaned or interrupted:
                break
    summary = report.report(output)
    write_json(output / "report.json", summary)
    if interrupted:
        raise interrupted
    return summary
