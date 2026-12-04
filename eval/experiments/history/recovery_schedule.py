"""按 Run 和业务 ID 注入多次进程退出，并保留每一代的持久快照。"""

import os
import sqlite3
from dataclasses import asdict, dataclass

import benchmark_metrics as metrics
from benchmark_observation import now_ms
from benchmark_recovery import FAULT_EXIT


@dataclass(frozen=True)
class Crash:
    run_number: int
    point: str
    subject: str
    during_restart: bool = False


class ScheduledRestart:
    def __init__(self, directory, archive, database, crashes):
        self.directory = directory
        self.archive = archive / "recovery"
        self.archive.mkdir()
        self.database = database
        self.crashes = tuple(crashes)
        self.next_crash = 0
        self.generation = 0
        self.armed = None
        self.data = {"status": "NOT_REACHED", "restarts": 0,
                     "schedule": [asdict(crash) for crash in self.crashes], "hits": []}
        previous = None
        for crash in self.crashes:
            if (crash.run_number < 1 or not crash.point or not crash.subject
                    or len(crash.point.splitlines()) != 1 or len(crash.subject.splitlines()) != 1
                    or "\n" in crash.point or "\n" in crash.subject
                    or crash.point != crash.point.strip() or crash.subject != crash.subject.strip()):
                raise ValueError("故障登记需要 Run 编号、断点和单行业务 ID")
            if (crash.during_restart and (previous is None or previous.run_number != crash.run_number)
                    or not crash.during_restart and previous is not None and previous.run_number >= crash.run_number):
                raise ValueError("同一 Run 的后续断点必须登记在其重启阶段")
            previous = crash

    def pending(self):
        return self.crashes[self.next_crash] if self.next_crash < len(self.crashes) else None

    def generation_directory(self, resume):
        self.generation += 1
        self.active_directory = self.directory / f"generation-{self.generation}"
        self.active_directory.mkdir(parents=True)
        crash = self.pending()
        if resume and crash and crash.during_restart and crash.run_number == self.data["hits"][-1]["runNumber"]:
            self.register(crash)
        return self.active_directory

    def accepts_startup_exit(self):
        return self.armed is not None and self.armed.during_restart

    def arm(self, number):
        crash = self.pending()
        if crash and crash.run_number == number:
            self.register(crash)

    def register(self, crash):
        if self.armed is not None:
            raise ValueError("当前进程已登记故障")
        temporary = self.active_directory / "next"
        temporary.write_text(f"{crash.point}\n{crash.subject}\n", encoding="utf-8")
        os.replace(temporary, self.active_directory / "armed")
        self.armed = crash
        self.data.update(status="ARMED", armedAtMs=now_ms())

    def accepted(self, run, number):
        if self.data["hits"] and number > self.data["hits"][-1]["runNumber"]:
            self.data["hits"][-1].setdefault("followingRunId", run["runId"])

    def capture_exit(self, process, receipt, save_workspace_patch):
        evidence = self.archive / f"generation-{self.generation}"
        evidence.mkdir()
        at = now_ms()
        self.data.update(exitCode=process.returncode, exitObservedAtMs=at, oldPid=process.pid)
        hit = self.active_directory / "hit"
        text = ""
        if hit.is_file():
            text = hit.read_text(encoding="utf-8")
            (evidence / "hit").write_text(text, encoding="utf-8")
        crash = self.armed
        if (crash is None or process.returncode != FAULT_EXIT or crash.run_number != receipt["runNumber"]
                or text.splitlines() != [crash.point, crash.subject, str(process.pid)]):
            self.data.update(status="UNEXPECTED_EXIT")
            raise RuntimeError(f"第 {self.generation} 代退出与登记不符，见 {evidence}")
        self.data.update(status="HIT")
        self.data["hits"].append({
            "point": crash.point, "subjectId": crash.subject, "pid": process.pid,
            "generation": self.generation, "exitAtMs": at, "runNumber": crash.run_number,
            "runId": receipt["runId"], "evidence": evidence.relative_to(self.archive.parent).as_posix(),
        })
        self.armed = None
        self.next_crash += 1
        snapshot = evidence / "before-restart.sqlite"
        try:
            metrics.snapshot_after_exit(self.database, snapshot)
            save_workspace_patch(evidence / "workspace.diff")
        except (OSError, RuntimeError, sqlite3.Error) as error:
            self.data.update(status="ERROR", error=str(error))
            raise
        return snapshot, ()

    def restarted(self, process, address):
        # 这里按实际启动次数计数，包含启动期间再次命中退出的进程。
        self.data.update(restarts=self.generation - 1, newPid=process.pid, newAddress=address)
        if self.armed is None:
            self.data.update(status="RESTARTED")

    def finished(self, number):
        crash = self.pending()
        if crash and crash.run_number == number:
            self.data.update(status="NOT_HIT")
            raise RuntimeError(f"R{number} 结束时未命中 {crash.point} {crash.subject}")
        for hit in reversed(self.data["hits"]):
            if hit["runNumber"] != number:
                break
            hit["terminalObservedAtMs"] = now_ms()
        if self.data["status"] == "RESTARTED":
            self.data.update(status="RESUMED")
