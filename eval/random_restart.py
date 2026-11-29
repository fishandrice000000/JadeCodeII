"""按活跃 Run 时间从评测进程向当前服务发送随机中断。"""

import math
import os
import random
import signal
import sqlite3
import subprocess
import threading
import time
from contextlib import closing, contextmanager

import benchmark_metrics as metrics
from benchmark_observation import container_states, now_ms, read_activity


class RandomRestart:
    def __init__(self, _directory, archive, database, *, interval, seed, clock=time.monotonic,
                 wall_clock=now_ms, timer_factory=threading.Timer):
        low, high = interval
        if not (math.isfinite(high) and 0 < low <= high):
            raise ValueError("随机中断需要有限、正数且递增的秒数区间")
        self.archive = archive / "recovery"
        self.archive.mkdir()
        self.database = database
        self.interval = interval
        self.random = random.Random(seed)
        self.clock = clock
        self.wall_clock = wall_clock
        self.timer_factory = timer_factory
        self.lock = threading.Lock()
        self.generation = 0
        self.ready_at = None
        self.remaining = 0
        self.data = {"mode": "RANDOM_SIGKILL", "status": "NOT_REACHED", "restarts": 0, "hits": [],
                     "seed": seed, "intervalSeconds": [low, high], "draws": []}
        self.draw_interval()

    def draw_interval(self):
        self.remaining = self.random.uniform(*self.interval)
        self.data["draws"].append(self.remaining)

    def generation_directory(self, resume):
        self.generation += 1
        return ""

    def accepts_startup_exit(self):
        return False

    def arm(self, number):
        pass

    def accepted(self, run, number):
        self.ready_at = None

    @contextmanager
    def watch(self, process, receipt):
        self.data["status"] = "ARMED"
        self.receipt = receipt
        self.pending = None
        self.error = None
        self.signalled = False
        self.paused = False
        # 就绪时间和受理时间来自墙钟，只用于将边界映射到本地单调时钟。
        anchor = self.clock()
        self.anchor_wall = self.wall_clock()
        active_since = self.ready_at if self.ready_at is not None else receipt["acceptedAtMs"]
        started = anchor - max(0, self.anchor_wall - active_since) / 1000
        self.deadline = started + self.remaining
        self.anchor = anchor
        pidfd = os.pidfd_open(process.pid)
        try:
            timer = self.timer_factory(max(0, self.deadline - self.clock()), self.expire, (process, pidfd))
            timer.start()
            try:
                yield self
            finally:
                with self.lock:
                    self.pause()
                    timer.cancel()
                timer.join()
        finally:
            os.close(pidfd)
        self.check()

    def check(self):
        if self.error is not None:
            raise RuntimeError("随机中断调度失败") from self.error

    def status_at_boundary(self):
        with closing(sqlite3.connect(self.database.as_uri() + "?mode=ro", uri=True, timeout=0.25)) as db:
            return db.execute("SELECT finished_at FROM executor_runs WHERE id=?",
                              (self.receipt["runId"],)).fetchone()

    def terminal_observed(self):
        with self.lock:
            boundary = self.status_at_boundary()
            self.pause(boundary[0] if boundary else None)

    def pause(self, finished_at=None):
        if self.paused:
            return
        stop = self.clock()
        if finished_at is not None:
            stop = min(stop, self.anchor + (finished_at - self.anchor_wall) / 1000)
        self.remaining = min(self.remaining, max(0, self.deadline - stop))
        self.paused = True

    def expire(self, process, pidfd):
        with self.lock:
            if self.paused or process.poll() is not None:
                return
            try:
                boundary = self.status_at_boundary()
                if boundary is None:
                    raise RuntimeError("随机中断无法定位已受理的 Run")
                if boundary[0] is not None:
                    self.pause(boundary[0])
                    return
                at = self.wall_clock()
                delay = max(0, self.clock() - self.deadline)
                self.pending = {"number": len(self.data["hits"]) + 1, "generation": self.generation,
                                "pid": process.pid, "runNumber": self.receipt["runNumber"],
                                "runId": self.receipt["runId"], "drawSeconds": self.data["draws"][-1],
                                "dueAtMs": at - round(delay * 1000), "signalAtMs": at,
                                "signal": "SIGKILL"}
                signal.pidfd_send_signal(pidfd, signal.SIGKILL)
                self.signalled = True
                process.wait(timeout=5)
                self.pending["exitAtMs"] = self.wall_clock()
            except ProcessLookupError:
                # 原进程已自行退出，由等待器按照非计划退出处理。
                return
            except (OSError, RuntimeError, sqlite3.Error, subprocess.SubprocessError) as error:
                self.error = error
            finally:
                if self.error is not None:
                    self.pause()

    def capture_exit(self, process, receipt, save_workspace_patch):
        hit = self.pending
        self.data.update(exitObservedAtMs=hit.get("exitAtMs", self.wall_clock()) if hit else self.wall_clock(),
                         exitCode=process.returncode, oldPid=process.pid)
        if (self.error is not None or not self.signalled or hit is None or hit["generation"] != self.generation
                or hit["pid"] != process.pid or hit["runId"] != receipt["runId"]
                or process.returncode != -signal.SIGKILL):
            self.data["status"] = "UNEXPECTED_EXIT" if self.error is None else "ERROR"
            raise RuntimeError(f"第 {self.generation} 代退出与本次随机中断记录不符") from self.error
        evidence = self.archive / f"generation-{self.generation}"
        evidence.mkdir()
        hit.update(exitCode=process.returncode, evidence=evidence.relative_to(self.archive.parent).as_posix())
        self.data["hits"].append(hit)
        self.data["status"] = "HIT"
        self.pending = None
        snapshot = evidence / "before-restart.sqlite"
        metrics.snapshot(self.database, snapshot)
        with closing(metrics.open_trace(snapshot)) as db:
            activity = read_activity(db, receipt["runId"])
            active = metrics.rows(db, """
                SELECT id, status, copy_id, reply_limit FROM verifier_runs
                WHERE executor_run_id=? AND status IN ('ACCEPTED','RUNNING')
            """, receipt["runId"])
            names = [row["container_name"] for row in metrics.rows(db, "SELECT container_name FROM sandbox_registrations")]
        activity["activeVerification"] = active[0] if active else None
        hit["before"] = activity
        hit["runBoundary"] = activity["finished_at"] is not None
        hit["containersAtExit"] = container_states(names)
        save_workspace_patch(evidence / "workspace.diff")

    def restarted(self, process, address):
        self.ready_at = self.wall_clock()
        self.data["hits"][-1].update(newPid=process.pid, newGeneration=self.generation,
                                     readyAtMs=self.ready_at, newAddress=address)
        self.data.update(status="RESTARTED", restarts=self.data["restarts"] + 1)
        self.draw_interval()

    def finished(self, number):
        self.data["status"] = "RESUMED" if self.data["hits"] else "NOT_REACHED"
