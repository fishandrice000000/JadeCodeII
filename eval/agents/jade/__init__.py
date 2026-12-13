"""Jade adapter with HTTP acceptance confirmed against the trial's SQLite database."""
import hashlib
import subprocess
from pathlib import Path
from contextlib import closing, contextmanager
from dataclasses import dataclass

from eval.engine.files import EVAL, ROOT, file_digest, read_json, write_json
from . import metrics, observation, service


SERVICE_MAIN = EVAL / "java/BenchmarkServiceMain.java"
SERVICE_SETTINGS = ROOT / "src/test/java/com/jadecode/acceptance/BenchmarkServiceSettings.java"


@dataclass
class JadeAgent:
    template: Path
    allow_real_model: bool = False
    run_timeout: float | None = 1800
    startup_timeout: float = 45
    publication_timeout: float = 30
    name = "jade"

    def java_command(self, *args):
        return service.java(*args)

    @contextmanager
    def start(self, case, archive, scratch, workspace):
        config = scratch / "service.json"
        db = scratch / "state/jadecodeii.db"
        log = archive / "service.log"
        command = self.java_command(SERVICE_MAIN, self.template, config,
                                    case["repository"], workspace, case.get("image", ""),
                                    str(self.allow_real_model).lower(), "", "false")
        with log.open("ab") as output:
            process = subprocess.Popen(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT,
                                       start_new_session=True)
            try:
                address = service.service_address(process, log, self.startup_timeout)
                settings = read_json(config)
                settings.get("model", {}).pop("apiKey", None)
                evidence = {"settings": settings, "serviceMainSha256": file_digest(SERVICE_MAIN),
                            "serviceSettingsSha256": file_digest(SERVICE_SETTINGS)}
                script = settings.get("model", {}).get("scriptFile")
                if script:
                    evidence["scriptSha256"] = file_digest(config.parent / script)
                write_json(archive / "jade.json", evidence)
                yield JadeTrial(self, case, archive, workspace, db, process, address)
            finally:
                try:
                    service.stop_service(process)
                finally:
                    if db.is_file():
                        try:
                            trace = archive / "trace.sqlite"
                            metrics.snapshot_after_exit(db, trace)
                            write_json(archive / "metrics.json", metrics.collect(trace))
                        finally:
                            service.remove_sandbox_registrations(db, log)


class JadeTrial:
    def __init__(self, agent, case, archive, workspace, db, process, address, *, task=None, resume_session=None,
                 prior_runs=()):
        self.agent, self.case, self.archive, self.workspace = agent, case, archive, workspace
        self.db, self.process, self.address = db, process, address
        self.task = task
        self.resume_session = resume_session
        self.ids = set(prior_runs)
        self.observer = None
        if agent.run_timeout is None:
            activity = {"trialId": archive.name}
            self.observer = observation.TrialObservation(archive, db, activity,
                                                        lambda: write_json(archive / "activity.json", activity))

    @contextmanager
    def session(self, number):
        if self.observer:
            self.observer.session = number
        entry = {"number": number}
        path = self.archive / f"session-{number}.json"
        if self.resume_session and self.resume_session[0] == number:
            identifier = self.resume_session[1]
            matches = [row for row in service.workspace_sessions(self.db, self.workspace)
                       if row["sessionId"] == identifier]
            if len(matches) != 1:
                raise ValueError("当前工作区无法唯一确认待续接的原 Session")
            session = matches[0]
            entry["receiptSource"] = "checkpoint"
        else:
            task = ({"existingTaskId": self.task} if self.task else
                    {"newTask": {"goal": self.case["goal"], "constraints": self.case.get("constraints", [])}})
            session = service.create_session(self.address, self.workspace, task, self.db, entry,
                                             lambda: write_json(path, entry))
        if self.task and self.task != session["taskId"]:
            raise ValueError("Jade returned a different Task for the continuation")
        self.task = session["taskId"]
        entry.update(session)
        write_json(path, entry)
        if entry.get("receiptSource") != "checkpoint":
            service.request(self.address, "PUT", f"/sessions/{session['sessionId']}/mode", {"mode": "YOLO"})
        active = JadeSession(self, session["sessionId"])
        yield active
        if number == self.case.get("publishAfterSession") and active.last:
            gate = service.observe_publication(self.db, active.last, self.agent.publication_timeout)
            write_json(self.archive / f"publication-{number}.json", gate)
            if gate["status"] != "COVERED":
                raise RuntimeError("Required Task evidence was not published")


class JadeSession:
    def __init__(self, trial, session_id):
        self.trial = trial
        self.session_id = session_id
        self.last = None

    def accept(self, prompt, receipt, persist):
        trial = self.trial
        if receipt["number"] in trial.case.get("goalRuns", ()):
            prompt = "/goal " + prompt
        native = receipt["native"]
        native.update(sessionId=self.session_id, taskId=trial.task, evidence="trace.sqlite",
                      requestId=receipt["requestId"], bodySha256=hashlib.sha256(prompt.encode()).hexdigest())
        persist()
        accepted = service.send_message(trial.process, trial.address, trial.db, native, prompt, persist)
        if accepted["runId"] in trial.ids:
            raise ValueError("Jade merged another message into a previously accepted Run")
        trial.ids.add(accepted["runId"])
        if trial.observer:
            trial.observer.accepted(accepted)
        native.update(accepted)
        receipt["status"] = "RUNNING"
        persist()
        return native

    def submit(self, prompt, receipt, persist):
        trial = self.trial
        native = self.accept(prompt, receipt, persist)
        run_id = native["runId"]
        try:
            terminal = service.await_run(trial.process, trial.address, run_id, trial.agent.run_timeout,
                                         on_poll=trial.observer.poll if trial.observer else None)
        except service.RunObservationTimeout:
            service.abort_run(trial.process, trial.address, run_id)
            raise
        except service.ServiceExited:
            with closing(metrics.open_trace(trial.db)) as db:
                row = db.execute("SELECT status FROM executor_runs WHERE id=? AND session_id=?",
                                 (run_id, self.session_id)).fetchone()
            if row is None or row[0] not in service.TERMINAL:
                raise
            terminal = {"runId": run_id, "sessionId": self.session_id, "status": row[0], "source": "database"}
        if terminal["runId"] != run_id or terminal["sessionId"] != self.session_id:
            raise ValueError("Jade returned another Run's terminal receipt")
        self.last = native if terminal["status"] == "COMPLETED" else None
        native["terminal"] = terminal
        receipt["status"] = terminal["status"]
        if receipt["number"] == sum(map(len, trial.case["sessions"])) and trial.case.get("requireVerification"):
            with closing(metrics.open_trace(trial.db)) as db:
                report = db.execute(
                    "SELECT r.passed FROM verifier_runs v LEFT JOIN verifier_reports r ON r.verifier_run_id=v.id "
                    "WHERE v.executor_run_id=? ORDER BY v.created_order DESC LIMIT 1", (run_id,)).fetchone()
            native["verificationPassed"] = bool(report and report[0] == 1)
            receipt["acceptancePassed"] = native["verificationPassed"]
