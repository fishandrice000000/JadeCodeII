"""封存完整工作目录，并在检查点原路径独占恢复。"""

import fcntl
import hashlib
import os
import re
import shutil
import stat
import tarfile
from contextlib import contextmanager
from pathlib import PurePosixPath


def runtime_path(checkpoint, identifier):
    if not isinstance(identifier, str) or not re.fullmatch(r"[a-f0-9]{32}", identifier):
        raise ValueError("检查点 ID 格式错误")
    return checkpoint.parent / f".jadecode-fork-{identifier}"


def _private_directory(path):
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError(f"运行目录不是当前用户的独立私有目录: {path}")


class WorkspaceSlot:
    """持锁期间记录实际创建的目录及其身份，确认清理后才能释放占用标记。"""

    def __init__(self, root):
        self.path = root / "workspace"
        self.marker = root / "active"
        self.identity = None

    def claim(self, owner):
        if os.path.lexists(self.path) or os.path.lexists(self.marker):
            raise ValueError(f"有遗留运行现场，保留原现场并停止: {self.path.parent}")
        with self.marker.open("x", encoding="utf-8") as stream:
            stream.write(f"{owner}\n")

    def record_workspace(self):
        info = self.path.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
            raise ValueError(f"工作目录归属无法确认: {self.path}")
        self.identity = info.st_dev, info.st_ino

    def clear(self, owner):
        if self.marker.is_symlink() or self.marker.read_text(encoding="utf-8") != f"{owner}\n":
            raise ValueError(f"运行标记归属无法确认: {self.marker}")
        if os.path.lexists(self.path):
            info = self.path.lstat()
            if not stat.S_ISDIR(info.st_mode) or (info.st_dev, info.st_ino) != self.identity:
                raise ValueError(f"工作目录身份发生变化: {self.path}")
            shutil.rmtree(self.path)
        self.identity = None
        self.marker.unlink()


@contextmanager
def exclusive(checkpoint, identifier, *, create=False):
    root = runtime_path(checkpoint, identifier)
    if create:
        root.mkdir(mode=0o700)
        with (root / "owner").open("x", encoding="utf-8") as stream:
            stream.write(f"{identifier}\n")
    _private_directory(root)
    descriptor = os.open(root / "owner", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, encoding="utf-8") as stream:
        metadata = os.fstat(stream.fileno())
        if (not stat.S_ISREG(metadata.st_mode) or metadata.st_uid != os.getuid()
                or metadata.st_nlink != 1 or stream.read() != f"{identifier}\n"):
            raise ValueError(f"运行目录所属检查点无法确认: {root}")
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise ValueError(f"检查点工作区正在被其他进程使用: {root}") from error
        current = (root / "owner").lstat()
        if (metadata.st_dev, metadata.st_ino) != (current.st_dev, current.st_ino):
            raise ValueError(f"运行目录锁的身份发生变化: {root}")
        yield WorkspaceSlot(root)


def _members(archive):
    seen = {}
    for member in archive:
        path = PurePosixPath(member.name)
        if not path.parts or path.parts[0] != "workspace" or ".." in path.parts or path in seen:
            raise ValueError(f"工作区归档含无效或重复路径: {member.name}")
        if len(path.parts) == 1:
            if not member.isdir():
                raise ValueError("工作区归档根必须是目录")
        elif path.parent not in seen or not seen[path.parent].isdir():
            raise ValueError(f"工作区归档父目录缺失或为链接: {member.name}")
        if member.islnk():
            target = PurePosixPath(member.linkname)
            if target not in seen or not seen[target].isreg():
                raise ValueError(f"工作区硬链接引用非归档文件: {member.name}")
        elif not (member.isdir() or member.isreg() or member.issym()):
            raise ValueError(f"工作区含无法派生的特殊文件: {member.name}")
        seen[path] = member
    git_dir = seen.get(PurePosixPath("workspace/.git"))
    if git_dir is None or not git_dir.isdir():
        raise ValueError("工作区归档缺少独立 Git 目录")
    return list(seen.values())


def pack(workspace, archive):
    def supported(member):
        if not (member.isdir() or member.isreg() or member.issym() or member.islnk()):
            raise ValueError(f"工作区含无法派生的特殊文件: {member.name}")
        return member

    # tarfile 会跳过 socket。先检查目录项，避免发布缺失文件的检查点。
    for parent, dirs, files in os.walk(workspace):
        for name in (*dirs, *files):
            path = os.path.join(parent, name)
            mode = os.lstat(path).st_mode
            if not (stat.S_ISDIR(mode) or stat.S_ISREG(mode) or stat.S_ISLNK(mode)):
                raise ValueError(f"工作区含无法派生的特殊文件: {path}")
    with archive.open("xb") as stream, tarfile.open(fileobj=stream, mode="w", dereference=False) as sealed:
        sealed.add(workspace, arcname="workspace", filter=supported)
    with tarfile.open(archive, mode="r:") as sealed:
        _members(sealed)


def restore(archive, slot, expected_sha):
    if os.path.lexists(slot.path):
        raise ValueError(f"恢复路径已存在: {slot.path}")
    with archive.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected_sha:
            raise ValueError("还原前工作区归档摘要不匹配")
        stream.seek(0)
        with tarfile.open(fileobj=stream, mode="r:") as sealed:
            members = _members(sealed)
            # 先完整校验目录与硬链接关系，再保留原符号链接和权限解包。
            slot.path.mkdir()
            slot.record_workspace()
            sealed.extractall(slot.path.parent, members=members, filter="fully_trusted")
