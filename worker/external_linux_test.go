package main

import (
	"errors"
	"os"
	"os/exec"
	"runtime"
	"syscall"
	"testing"
)

// 仅在子进程安装不可撤销的 seccomp 规则，检查正常 IP 套接字与本机套接字的不同结果。
func TestExternalShellSockets(t *testing.T) {
	if os.Getenv("JADECODE_TEST_EXTERNAL_FILTER") == "" {
		command := exec.Command(os.Args[0], "-test.run=^TestExternalShellSockets$")
		command.Env = append(os.Environ(), "JADECODE_TEST_EXTERNAL_FILTER=1")
		if out, err := command.CombinedOutput(); err != nil {
			t.Fatalf("%v: %s", err, out)
		}
		return
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	const prSetNoNewPrivs = 38
	if _, _, err := syscall.RawSyscall6(syscall.SYS_PRCTL, prSetNoNewPrivs, 1, 0, 0, 0, 0); err != 0 {
		t.Fatal(err)
	}
	if err := restrictExternalShell(); err != nil {
		t.Fatal(err)
	}
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	syscall.Close(fd)
	if _, err := syscall.Socket(syscall.AF_UNIX, syscall.SOCK_STREAM, 0); !errors.Is(err, syscall.EPERM) {
		t.Fatalf("Unix socket: %v", err)
	}
}
