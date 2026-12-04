"""Pi adapter. One native RPC process owns each session and its event stream."""
import threading
from contextlib import contextmanager
from dataclasses import dataclass
from typing import Callable

from eval.engine.files import write_json
from .broker import model_broker
from .rpc import VERSION, docker, pi_session, usage


@dataclass
class PiAgent:
    image: str
    upstream: Callable
    run_timeout: float | None = 1800
    name = "pi"

    @contextmanager
    def start(self, case, archive, scratch, workspace):
        if "publishAfterSession" in case:
            raise ValueError("Pi does not expose a Jade Task publication gate")
        socket_dir = scratch / "broker"
        socket_dir.mkdir()
        image = docker("image", "inspect", "--format", "{{.Id}}", self.image,
                       capture_output=True, text=True).stdout.strip()
        write_json(archive / "pi.json", {"image": image, "version": VERSION})
        with model_broker(socket_dir, archive / "model", self.upstream) as broker:
            try:
                yield PiTrial(image, archive, socket_dir, workspace, broker, self.run_timeout)
            finally:
                write_json(archive / "usage.json", usage(archive))


class PiTrial:
    def __init__(self, image, archive, socket_dir, workspace, broker, timeout):
        self.timeout = timeout
        self.image, self.archive, self.socket_dir = image, archive, socket_dir
        self.workspace, self.broker = workspace, broker

    @contextmanager
    def session(self, number):
        directory = self.archive / f"session-{number}"
        state = directory / "state"
        state.mkdir(parents=True)
        with pi_session(self.image, self.workspace, state, self.socket_dir, directory, threading.Event()) as rpc:
            initial = rpc.state()
            write_json(directory / "initial-state.json", initial)
            yield PiSession(rpc, self.broker, initial["sessionId"], directory.name + "/events.jsonl", self.timeout)


class PiSession:
    def __init__(self, rpc, broker, session_id, evidence, timeout):
        self.timeout = timeout
        self.rpc, self.broker, self.session_id, self.evidence = rpc, broker, session_id, evidence

    def submit(self, prompt, receipt, persist):
        receipt["native"].update(sessionId=self.session_id, evidence=self.evidence)
        persist()
        with self.broker.guard:
            self.broker.current = {"runNumber": receipt["number"], "sessionNumber": receipt["sessionNumber"],
                                   "sessionId": self.session_id}
        try:
            self.rpc.prompt(prompt, receipt, persist, self.timeout)
        finally:
            with self.broker.guard:
                self.broker.current = None
