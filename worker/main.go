// jadecode-worker 在沙箱容器内执行一次已获准的工具调用并返回结构化结果。
// 输入是标准输入上的 JSON 包络，包含调用参数和 Harness 的执行边界，
// 输出是标准输出上的 JSON 回执 {"status","payload"}，进程随后退出。
// 文件路径一律以当前工作目录为根按相对路径解析，目标及父目录禁止经过符号链接。
package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

// Request 表示一次工具调用的输入包络，由 Java 服务随标准输入传入。
type Request struct {
	RootIdentity string          `json:"rootIdentity,omitempty"`
	CwdIdentity  string          `json:"cwdIdentity,omitempty"`
	ToolCallID   string          `json:"toolCallId"`
	Name         string          `json:"name"`
	Arguments    json.RawMessage `json:"arguments"`
	ExcerptChars int             `json:"excerptChars"`
	Edit         *EditIntent     `json:"edit"`
}

// Receipt 表示工具执行的结构化回执，由标准输出发回 Java 服务。
type Receipt struct {
	Status   string      `json:"status"`
	Payload  string      `json:"payload"`
	ExitCode *int        `json:"exitCode,omitempty"`
	Edit     *EditIntent `json:"edit,omitempty"`
}

// 四种回执状态与 Sandbox.WorkerStatus 一一对应。
const (
	statusSuccess          = "SUCCESS"
	statusConflict         = "CONFLICT"
	statusInvalidArguments = "INVALID_ARGUMENTS"
	statusFailure          = "FAILURE"
)

// main 按首参数分派运行模式：无参数时按次执行工具调用，-proxy 常驻白名单转发代理，
// -tlsserve 常驻受控 TLS 测试目标。
func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "-workspace-identity":
			var st syscall.Stat_t
			if syscall.Stat("/workspace", &st) != nil {
				os.Exit(4)
			}
			fmt.Printf("%d:%d\n", st.Dev, st.Ino)
			return
		case "-check-offline":
			interfaces, err := net.Interfaces()
			if err != nil || len(interfaces) != 1 || interfaces[0].Name != "lo" {
				os.Exit(4)
			}
			fmt.Println("lo")
			return
		case "-idle":
			for {
				time.Sleep(24 * time.Hour)
			}
		case "-proxy-until":
			if len(os.Args) < 4 {
				os.Exit(4)
			}
			millis, err := strconv.ParseInt(os.Args[2], 10, 64)
			remaining := time.Until(time.UnixMilli(millis))
			if err != nil || remaining <= 0 {
				os.Exit(4)
			}
			// 退出整个进程会同时关闭监听套接字和正在转发的连接。
			time.AfterFunc(remaining, func() { os.Exit(0) })
			if err := runProxy(os.Args[3:]); err != nil {
				fmt.Fprintln(os.Stderr, err)
				os.Exit(4)
			}
			return
		case "-proxy":
			if err := runProxy(os.Args[2:]); err != nil {
				fmt.Fprintln(os.Stderr, "代理模式启动失败: "+err.Error())
				os.Exit(4)
			}
			return
		case "-tlsserve":
			if err := runTlsServe(os.Args[2:]); err != nil {
				fmt.Fprintln(os.Stderr, "受控 TLS 目标模式启动失败: "+err.Error())
				os.Exit(4)
			}
			return
		}
	}
	data, err := io.ReadAll(os.Stdin)
	if err != nil {
		os.Exit(3)
	}
	var request Request
	if err := json.Unmarshal(data, &request); err != nil {
		emit(Receipt{Status: statusInvalidArguments, Payload: "请求不是有效的 JSON 包络: " + err.Error()})
		return
	}
	if request.RootIdentity != "" || request.CwdIdentity != "" {
		for path, want := range map[string]string{"/workspace": request.RootIdentity, ".": request.CwdIdentity} {
			var st syscall.Stat_t
			if err := syscall.Stat(path, &st); err != nil || fmt.Sprintf("%d:%d", st.Dev, st.Ino) != want {
				emit(Receipt{Status: statusFailure, Payload: "外部目录挂载身份与授权不符"})
				return
			}
		}
		if request.Name == "shell" {
			if err := restrictExternalShell(); err != nil {
				emit(Receipt{Status: statusFailure, Payload: "外部 Shell 本机套接字隔离失败: " + err.Error()})
				return
			}
		}

	}
	emit(dispatch(request))
}

// runProxy 以白名单转发代理模式常驻运行，只放行 -allow 登记的 CONNECT 隧道与
// 绝对 URI 请求，其余一律拒绝。临时联网沙箱只能经本代理访问获准目标。
func runProxy(args []string) error {
	allows := parseAllowList(args)
	if len(allows) == 0 {
		return errors.New("代理至少需要一个 -allow 目标")
	}
	listener, err := net.Listen("tcp", ":8080")
	if err != nil {
		return err
	}
	for {
		client, err := listener.Accept()
		if err != nil {
			return err
		}
		go handleProxy(client, allows)
	}
}

// runTlsServe 以受控 TLS 测试目标模式常驻运行：加载调用方提供的证书私钥监听 443，
// 对任意请求返回登记的固定正文。只供联网范围验收使用，不提供其他能力。
func runTlsServe(args []string) error {
	if len(args) < 3 {
		return errors.New("-tlsserve 需要 正文、证书路径与私钥路径 三个参数")
	}
	marker := args[0]
	certificate, err := tls.LoadX509KeyPair(args[1], args[2])
	if err != nil {
		return err
	}
	listener, err := tls.Listen("tcp", ":443", &tls.Config{Certificates: []tls.Certificate{certificate}})
	if err != nil {
		return err
	}
	for {
		client, err := listener.Accept()
		if err != nil {
			return err
		}
		go serveMarker(client, marker)
	}
}

// handleProxy 解析一个代理请求并按白名单转发或拒绝。
// 首版联网只支持 HTTPS 仓库：代理只放行 CONNECT 隧道，TLS 证书由客户端校验，
// 明文 HTTP 一律拒绝，不存在需要逐请求改写的转发分支。
func handleProxy(client net.Conn, allows []string) {
	defer client.Close()
	reader := bufio.NewReader(client)
	requestLine, err := reader.ReadString('\n')
	if err != nil {
		return
	}
	requestLine = strings.TrimRight(requestLine, "\r\n")
	parts := strings.SplitN(requestLine, " ", 3)
	if len(parts) < 3 {
		writeStatus(client, "400 Bad Request")
		return
	}
	var headers []string
	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			return
		}
		if strings.TrimRight(line, "\r\n") == "" {
			break
		}
		headers = append(headers, strings.TrimRight(line, "\r\n"))
		if len(headers) > 200 {
			writeStatus(client, "400 Bad Request")
			return
		}
	}
	if parts[0] == "CONNECT" {
		// 隧道转发原始 TCP 字节，TLS 证书由客户端正常校验。
		if !allowedTarget(parts[1], allows) {
			writeStatus(client, "403 Forbidden")
			return
		}
		relayConnect(client, reader, parts[1])
	} else {
		// 明文 HTTP 不受支持：首版联网只面向 HTTPS 仓库目标。
		writeStatus(client, "403 Forbidden")
	}
}

// relayConnect 处理 CONNECT 隧道：核对目标后建立上游连接并双向转发。
func relayConnect(client net.Conn, reader *bufio.Reader, target string) {
	host, port := splitTarget(target, 443)
	upstream, err := net.DialTimeout("tcp", net.JoinHostPort(host, port), 15*time.Second)
	if err != nil {
		writeStatus(client, "502 Bad Gateway")
		return
	}
	if _, err := client.Write([]byte("HTTP/1.1 200 Connection established\r\n\r\n")); err != nil {
		upstream.Close()
		return
	}
	splice(client, reader, upstream)
}

// splice 双向转发两个连接的剩余流量，任一方向结束时关闭两侧。
func splice(client net.Conn, reader *bufio.Reader, upstream net.Conn) {
	finished := make(chan struct{}, 2)
	go func() {
		io.Copy(upstream, reader)
		finished <- struct{}{}
	}()
	go func() {
		io.Copy(client, upstream)
		finished <- struct{}{}
	}()
	<-finished
	client.Close()
	upstream.Close()
}

// serveMarker 读取并丢弃请求头后返回固定正文。
func serveMarker(client net.Conn, marker string) {
	defer client.Close()
	reader := bufio.NewReader(client)
	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			return
		}
		if strings.TrimRight(line, "\r\n") == "" {
			break
		}
	}
	body := append([]byte(marker), '\n')
	fmt.Fprintf(client, "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n", len(body))
	client.Write(body)
}

// parseAllowList 从代理模式参数中取出全部 -allow 登记的目标。
func parseAllowList(args []string) []string {
	var allows []string
	for index := 0; index+1 < len(args); index++ {
		if args[index] == "-allow" {
			allows = append(allows, args[index+1])
		}
	}
	return allows
}

// allowedTarget 判断请求目标是否在白名单内。「主机:端口」登记精确匹配；
// 裸主机登记只放行该主机的 443 端口（CONNECT 隧道的默认端口），
// 明文 HTTP 目标必须以主机:端口形式显式登记。
func allowedTarget(target string, allows []string) bool {
	host, port, err := net.SplitHostPort(target)
	if err != nil {
		host, port = target, ""
	}
	for _, allow := range allows {
		if _, _, allowErr := net.SplitHostPort(allow); allowErr == nil {
			if allow == target {
				return true
			}
		} else if allow == host && port == "443" {
			return true
		}
	}
	return false
}

// splitTarget 把目标拆成主机与端口，缺失端口时使用默认值。
func splitTarget(target string, fallback int) (string, string) {
	if host, port, err := net.SplitHostPort(target); err == nil {
		return host, port
	}
	return target, fmt.Sprintf("%d", fallback)
}

// writeStatus 向客户端写出一个无正文的状态响应并结束连接。
func writeStatus(client net.Conn, status string) {
	fmt.Fprintf(client, "HTTP/1.1 %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", status)
}

// dispatch 按工具名把请求路由到对应执行函数。
func dispatch(request Request) Receipt {
	root, err := os.Getwd()
	if err != nil {
		return Receipt{Status: statusFailure, Payload: "无法确定工作目录: " + err.Error()}
	}
	switch request.Name {
	case "read_file":
		return readFile(root, request.Arguments, request.ExcerptChars)
	case "grep":
		return grepFiles(root, request.Arguments, request.ExcerptChars)
	case "write_file":
		return writeFile(root, request.Arguments)
	case "edit_file":
		return editFile(root, request.Arguments, request.Edit)
	case "shell":
		return runShell(root, request.Arguments)
	default:
		return Receipt{Status: statusInvalidArguments, Payload: "未知工具: " + request.Name}
	}
}

// runShell 收集命令的标准输出和标准错误，将退出码保存在独立回执字段中。
func runShell(root string, raw json.RawMessage) Receipt {
	var args struct {
		Command string `json:"command"`
	}
	if err := json.Unmarshal(raw, &args); err != nil || strings.TrimSpace(args.Command) == "" {
		return Receipt{Status: statusInvalidArguments, Payload: "shell 需要 command 参数"}
	}
	command := exec.Command("sh", "-c", args.Command)
	command.Dir = root
	var stdout, stderr bytes.Buffer
	command.Stdout = &stdout
	command.Stderr = &stderr
	runErr := command.Run()
	exitCode := 0
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			exitCode = exitErr.ExitCode()
		} else {
			return Receipt{Status: statusFailure, Payload: "无法执行命令: " + runErr.Error()}
		}
	}
	var payload strings.Builder
	if stdout.Len() > 0 {
		payload.WriteString("--- stdout ---\n")
		payload.Write(stdout.Bytes())
	}
	if stderr.Len() > 0 {
		if stdout.Len() > 0 && stdout.Bytes()[stdout.Len()-1] != '\n' {
			payload.WriteByte('\n')
		}
		payload.WriteString("--- stderr ---\n")
		payload.Write(stderr.Bytes())
	}
	return Receipt{Status: statusSuccess, Payload: payload.String(), ExitCode: &exitCode}
}

// safeJoin 把相对路径解析到工作目录下，拒绝绝对路径、越界路径和经过符号链接的组件。
func safeJoin(root, relative string) (string, error) {
	cleaned := filepath.Clean(relative)
	if filepath.IsAbs(cleaned) || cleaned == ".." || strings.HasPrefix(cleaned, ".."+string(filepath.Separator)) {
		return "", fmt.Errorf("路径必须是工作目录内的相对路径: %s", relative)
	}
	current := root
	for _, part := range strings.Split(cleaned, string(filepath.Separator)) {
		if part == "." || part == "" {
			continue
		}
		current = filepath.Join(current, part)
		info, err := os.Lstat(current)
		if err != nil {
			if os.IsNotExist(err) {
				// 尚不存在的尾部组件由写入方创建，继续核验其余父级。
				continue
			}
			return "", fmt.Errorf("无法核验路径组件: %s", part)
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return "", fmt.Errorf("路径经过符号链接: %s", part)
		}
	}
	return filepath.Join(root, cleaned), nil
}

// errEditSourceChanged 表示提交前的原文件已被其他操作修改。
var errEditSourceChanged = errors.New("登记编辑后原文件已改变，请重新读取")

// atomicWrite 同步临时文件，并在同目录原子替换目标。局部编辑在替换前再次核对原文件。
func atomicWrite(target, content string, mode os.FileMode, expected *string) error {
	temporary, err := os.CreateTemp(filepath.Dir(target), ".jadecode-write-*")
	if err != nil {
		return err
	}
	name := temporary.Name()
	defer os.Remove(name)
	if _, err := temporary.WriteString(content); err != nil {
		temporary.Close()
		return err
	}
	if err := temporary.Sync(); err != nil {
		temporary.Close()
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	if err := os.Chmod(name, mode.Perm()); err != nil {
		return err
	}
	if expected != nil {
		info, err := os.Lstat(target)
		if err != nil || !info.Mode().IsRegular() {
			return errEditSourceChanged
		}
		actual, err := os.ReadFile(target)
		if err != nil || sha256Sum(actual) != *expected {
			return errEditSourceChanged
		}
	}
	if err := os.Rename(name, target); err != nil {
		return err
	}
	return nil
}

// sha256Sum 返回字节内容的十六进制 SHA-256 摘要。
func sha256Sum(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// emit 把回执写成单行 JSON 输出到标准输出，写出失败时以非零码退出。
func emit(receipt Receipt) {
	if err := json.NewEncoder(os.Stdout).Encode(receipt); err != nil {
		os.Exit(3)
	}
}
