"""Prepare isolated Git trees and export candidate changes."""
import subprocess
import tarfile
import tempfile

from .files import local_environment


def git(repo, *args, stdout=subprocess.PIPE, env=None):
    return subprocess.run(["git", "-C", str(repo), *args], env=local_environment() if env is None else env,
                          stdout=stdout, check=True,
                          timeout=90).stdout


def prepare_checkout(repository, base, destination, *paths):
    destination.mkdir()
    with tempfile.TemporaryFile() as archive:
        git(repository, "archive", "--format=tar", base, *paths, stdout=archive)
        archive.seek(0)
        try:
            contents = tarfile.open(fileobj=archive)
        except tarfile.ReadError:
            # Git emits only a global pax header for an empty starter.
            if git(repository, "ls-tree", "-r", "--name-only", base, "--", *paths):
                raise
            return
        with contents:
            contents.extractall(destination, filter="data")


def start_workspace(repository, base, destination):
    prepare_checkout(repository, base, destination)
    git(destination, "init", "-q")
    git(destination, "add", "--force", "-A")
    git(destination, "-c", "user.name=JadeCode II Benchmark", "-c", "user.email=benchmark@jadecode.invalid",
        "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false",
        "commit", "-q", "--allow-empty", "-m", "Benchmark base")
    return git(destination, "rev-parse", "HEAD").decode().strip()


def save_patch(workspace, baseline, index, path):
    env = {**local_environment(), "GIT_INDEX_FILE": str(index)}
    git(workspace, "read-tree", baseline, env=env)
    git(workspace, "add", "-A", env=env)
    with path.open("wb") as output:
        git(workspace, "diff", "--cached", "--binary", "--no-ext-diff", "--no-textconv",
            "--src-prefix=a/", "--dst-prefix=b/", baseline, env=env, stdout=output)
