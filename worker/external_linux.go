package main

import (
	"fmt"
	"runtime"
	"syscall"
	"unsafe"
)

// restrictExternalShell 在 Docker 默认策略之上收紧外部 Shell 的套接字权限。
// 只读绑定仍可能包含宿主的 Unix 套接字。子进程只需使用 IP 套接字访问已批准的代理。
func restrictExternalShell() error {
	var seccomp uintptr
	var arch uint32
	switch runtime.GOARCH {
	case "amd64":
		seccomp, arch = 317, 0xc000003e
	case "arm64":
		seccomp, arch = 277, 0xc00000b7
	default:
		return fmt.Errorf("外部 Shell 尚未支持当前 Linux 架构 %s", runtime.GOARCH)
	}

	const (
		loadWord  = 0x20
		jumpEqual = 0x15
		jumpBits  = 0x45
		ret       = 0x06
		allow     = 0x7fff0000
		deny      = 0x00050000 | uint32(syscall.EPERM)
	)
	// seccomp_data 的 nr、arch 和第一个 64 位参数分别位于 0、4、16。
	// 仅接受本机系统调用 ABI，避免按另一套编号解释 socket 相关操作。
	filter := []syscall.SockFilter{
		{Code: loadWord, K: 4},
		{Code: jumpEqual, K: arch, Jt: 1},
		{Code: ret, K: deny},
		{Code: loadWord, K: 0},
		{Code: jumpBits, K: 0x40000000, Jf: 1},
		{Code: ret, K: deny},
		{Code: jumpEqual, K: 425, Jf: 1}, // io_uring_setup
		{Code: ret, K: deny},
		{Code: jumpEqual, K: syscall.SYS_SOCKETPAIR, Jf: 1},
		{Code: ret, K: deny},
		{Code: jumpEqual, K: syscall.SYS_SOCKET, Jt: 1},
		{Code: ret, K: allow},
		{Code: loadWord, K: 16},
		{Code: jumpEqual, K: syscall.AF_INET, Jt: 2},
		{Code: jumpEqual, K: syscall.AF_INET6, Jt: 1},
		{Code: ret, K: deny},
		{Code: ret, K: allow},
	}
	program := syscall.SockFprog{Len: uint16(len(filter)), Filter: &filter[0]}
	// SECCOMP_SET_MODE_FILTER 与 TSYNC 同时作用于 Go 当前已有的所有线程。
	result, _, errno := syscall.RawSyscall(seccomp, 1, 1, uintptr(unsafe.Pointer(&program)))
	runtime.KeepAlive(filter)
	if errno != 0 {
		return errno
	}
	if result != 0 {
		return fmt.Errorf("无法同步线程 %d 的外部目录策略", result)
	}
	return nil
}
