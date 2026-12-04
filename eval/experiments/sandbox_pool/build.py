"""Compile isolated benchmark variants against the current service classes."""
import shutil
import subprocess
from dataclasses import dataclass
from pathlib import Path

from eval.agents.jade import JadeAgent, service
from eval.engine.files import EVAL, ROOT, driver_digest, file_digest, local_environment, write_json

HERE = Path(__file__).resolve().parent
JAVA = Path("src/main/java/com/jadecode/harness")
STRATEGIES = ("per-call", "session", "task")


def apply_patch(directory, name):
    # Git 在检出内的子目录运行时会忽略不在其路径前缀下的补丁。
    # 每个变体拥有独立根，TMPDIR 即使位于项目内也使用相同的源码。
    if not (directory / ".git").exists():
        subprocess.run(["git", "init", "-q", str(directory)], check=True)
    subprocess.run(["git", "apply", "--whitespace=error", str(HERE / name)], cwd=directory, check=True)


def build_variants(build):
    service.build_service(True)
    build.mkdir()
    worker = build / "worker"
    shutil.copytree(ROOT / "worker", worker)
    apply_patch(build, "worker.patch")
    image = subprocess.check_output(["docker", "build", "--network=none", "--pull=false", "-q",
                                     "-f", str(worker / "Dockerfile.proxy"), str(worker)], text=True).strip()
    classpath = service.java_classpath()
    sources = [JAVA / "tool/SessionSandbox.java", JAVA / "storage/ExecutorEnvironmentStore.java"]
    for strategy in STRATEGIES:
        directory = build / strategy
        for source in sources:
            destination = directory / source
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / source, destination)
        apply_patch(directory, "probe-image.patch")
        if strategy != "task":
            apply_patch(directory, strategy + ".patch")
        classes = directory / "classes"
        classes.mkdir()
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp", classpath, "-d", classes,
                        *sources], cwd=directory, check=True, env=local_environment())
    return image


@dataclass(kw_only=True)
class PoolAgent(JadeAgent):
    classes: Path
    probe_image: str

    def java_command(self, *args):
        return service.java(*args, classpath_prefix=(self.classes,), options=("-Dpool.probe.image=" + self.probe_image,))


def record_build(output, image, sandbox_image):
    write_json(output / "build.json", {
        "commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "driverSha256": driver_digest(),
        "experimentSources": {p.relative_to(ROOT).as_posix(): file_digest(p) for p in sorted([
            *HERE.glob("*.py"), *(EVAL / "cases/sandbox-sdk").glob("*.py"), EVAL / "java/SandboxPoolGc.java", EVAL / "testing/fixtures.py",
            EVAL / "reports/sandbox_pool.py", ROOT / JAVA / "tool/SessionSandbox.java",
            ROOT / JAVA / "storage/ExecutorEnvironmentStore.java"])},
        "patches": {p.name: file_digest(p) for p in sorted(HERE.glob("*.patch"))},
        "workerImage": image, "sandboxImage": sandbox_image,
        "docker": subprocess.check_output(["docker", "version", "--format", "{{.Server.Version}}"], text=True).strip(),
    })
