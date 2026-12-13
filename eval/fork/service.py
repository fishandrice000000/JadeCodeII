"""编译独立 Java 入口并管理本次评测创建的进程。"""

import os
import re
import shutil
import signal
import subprocess
import sys
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from tempfile import TemporaryDirectory

from eval.agents.jade import service as jade_service
from eval.engine.files import EVAL, ROOT, file_digest, json_digest, local_environment, read_json
from . import plan


FORK_SERVICE = "com.jadecode.eval.fork.ForkServiceMain"
FORK_STATE = "com.jadecode.eval.fork.ForkStateMain"
GATEKEEPER = "jadecodeii-gatekeeper:dev"
_SERVICE_FILES = ("service.json", "effective.json", "drain.json", "policy.json",
                  "restore.json", "seed.json", "cleanup.json")


@dataclass(frozen=True)
class JavaBuild:
    classes: tuple[Path, ...]
    dependencies: tuple[Path, ...]
    source: dict
    compiled: dict = field(init=False, repr=False)

    def __post_init__(self):
        object.__setattr__(self, "compiled", self._compiled_fingerprint())

    def command(self, main, *args):
        classpath = os.pathsep.join(map(str, (*self.classes, *self.dependencies)))
        return ["java", "-cp", classpath, main, *map(str, args)]

    def fingerprint(self):
        if plan.fingerprint() != self.source:
            raise ValueError("当前源码与本次实际编译的源码快照不一致")
        if self._compiled_fingerprint() != self.compiled:
            raise ValueError("评测编译产生的类文件或依赖已变化")
        return {**self.source, **self.compiled}

    def _compiled_fingerprint(self):
        main, tests, extension = self.classes

        def tree(path):
            return {str(file.relative_to(path)): file_digest(file)
                    for file in sorted(path.rglob("*")) if file.is_file()}

        return {"compiledCore": json_digest(tree(main)),
                "compiledExtensions": json_digest({"testClasses": tree(tests), "forkClasses": tree(extension)}),
                "dependencies": [{"name": path.name, "sha256": file_digest(path)} for path in self.dependencies]}


@contextmanager
def build(*, offline=False):
    # 编译当前源码，不复用或覆盖主工作区 target 中的产物。
    with TemporaryDirectory(prefix="jade-fork-build-") as temporary:
        directory = Path(temporary)
        source = plan.fingerprint()
        shutil.copyfile(ROOT / "pom.xml", directory / "pom.xml")
        shutil.copytree(ROOT / "src", directory / "src")
        shutil.copytree(EVAL / "java/fork", directory / "fork-java")
        env = local_environment()
        subprocess.run(["mvn", *(["-o"] if offline else []), "-q", "-DskipTests", "test-compile",
                        "dependency:build-classpath", "-Dmdep.outputFile=target/fork-classpath.txt"],
                       cwd=directory, env=env, stdout=sys.stderr, stderr=sys.stderr, check=True)
        target = directory / "target"
        dependencies = tuple(Path(path).resolve(strict=True) for path in
                             (target / "fork-classpath.txt").read_text(encoding="utf-8").strip().split(os.pathsep))
        classes = (target / "classes", target / "test-classes", target / "fork-classes")
        classes[-1].mkdir()
        sources = sorted((directory / "fork-java").rglob("*.java"))
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp",
                        os.pathsep.join(map(str, (*classes, *dependencies))), "-d", str(classes[-1]), *map(str, sources)],
                       cwd=ROOT, env=env, stdout=sys.stderr, stderr=sys.stderr, check=True)
        if plan.fingerprint() != source:
            raise ValueError("基础或评测扩展源码在编译过程中变化")
        yield JavaBuild(classes, dependencies, source)


def image_identity(reference):
    image = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", reference],
                           capture_output=True, text=True, check=True, timeout=30,
                           env=local_environment()).stdout.strip()
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", image):
        raise ValueError(f"镜像标识无效: {reference}")
    return image


def require_images(images):
    if image_identity(images["workspaceId"]) != images["workspaceId"]:
        raise ValueError("工作区镜像与断点不一致")
    if image_identity(images["gatekeeperRef"]) != images["gatekeeperId"]:
        raise ValueError("Gatekeeper 镜像与断点不一致")


def _service_command(compiled, operation, template, scratch, case, workspace, image, allow_real_model, branch):
    return compiled.command(FORK_SERVICE, operation, template, scratch, case["repository"], workspace,
                            image, str(allow_real_model).lower(), branch)


def prepare(compiled, template, scratch, case, workspace, image, allow_real_model, branch, log):
    command = _service_command(compiled, "prepare", template, scratch, case, workspace, image, allow_real_model, branch)
    with log.open("ab") as stream:
        subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT, timeout=60, check=True)
    return read_json(scratch / "effective.json")


class RunningService:
    def __init__(self, process, address):
        self.process = process
        self.address = address

    def stop(self, *, seal=False):
        if self.process.poll() is not None:
            raise RuntimeError(f"评测服务在关停指令前退出: {self.process.returncode}")
        self.process.stdin.write("SEAL\n" if seal else "STOP\n")
        self.process.stdin.flush()
        code = self.process.wait(timeout=180)
        if code != 0:
            raise RuntimeError(f"评测服务关停失败，退出码 {code}")


class LiveProcess(RuntimeError):
    """无法确认本次评测所启动的服务已退出。"""


class StateUnconfirmed(RuntimeError):
    """Docker 状态命令超时，远端操作的结果不能确认。"""


class StateInterrupted(KeyboardInterrupt):
    """Docker 状态命令被用户中断，远端操作的结果不能确认。"""


@contextmanager
def serve(compiled, template, scratch, case, workspace, image, allow_real_model, branch, log):
    command = _service_command(compiled, "serve", template, scratch, case, workspace, image, allow_real_model, branch)
    with log.open("ab") as stream:
        process = subprocess.Popen(command, cwd=ROOT, stdin=subprocess.PIPE, stdout=stream,
                                   stderr=subprocess.STDOUT, start_new_session=True, text=True)
        try:
            active = RunningService(process, jade_service.service_address(process, log, 60))
            yield active
            if process.poll() is None:
                active.stop()
        finally:
            try:
                if process.poll() is None:
                    jade_service.stop_service(process)
            finally:
                process.stdin.close()
                if process.poll() is None:
                    raise LiveProcess(f"评测服务 {process.pid} 的退出未确认")


def state(compiled, operation, scratch, checkpoint, session_id, log):
    command = compiled.command(FORK_STATE, operation, scratch, checkpoint, session_id)
    with log.open("ab") as stream:
        with subprocess.Popen(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT,
                              env=local_environment(), start_new_session=True) as process:
            try:
                code = process.wait(timeout=180)
            except (subprocess.TimeoutExpired, KeyboardInterrupt) as error:
                # 停止自己启动的本地 CLI。Docker 守护进程可能已收到指令，保留现场且不并发回收。
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                reason = f"状态操作 {operation} 的 Docker 结果未确认，保留现场，详见 {log}"
                if isinstance(error, KeyboardInterrupt):
                    raise StateInterrupted(reason) from error
                raise StateUnconfirmed(reason) from error
            if code != 0:
                raise subprocess.CalledProcessError(code, command)


def publish_receipts(scratch, archive):
    for name in _SERVICE_FILES:
        path = scratch / name
        if path.is_file():
            if name in ("service.json", "effective.json"):
                settings = read_json(path)
                model = (settings if name == "service.json" else settings["settings"])["model"]
                if "apiKey" in model:
                    raise ValueError(f"拒绝归档含模型凭据的文件 {name}")
            shutil.copyfile(path, archive / name)


def script_identity(settings):
    model = settings["model"]
    if "apiKey" in model:
        raise ValueError("已展开服务设置包含不得归档的模型凭据")
    script = model.get("scriptFile")
    if script is not None:
        path = Path(script)
        if not path.is_absolute():
            raise ValueError("固定回复脚本路径未展开为绝对路径")
        return file_digest(path)
    return None
