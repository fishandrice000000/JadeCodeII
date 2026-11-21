// jadecode-worker 在沙箱容器内执行一次已获准的工具调用并返回结构化结果。
// 输入是标准输入上的 JSON 包络 {"toolCallId","name","arguments"}，
// 输出是标准输出上的 JSON 回执 {"status","payload"}，进程随后退出。
// 文件路径一律以当前工作目录为根按相对路径解析，目标及父目录禁止经过符号链接。
package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// Request 表示一次工具调用的输入包络，由 Java 服务随标准输入传入。
type Request struct {
	ToolCallID string          `json:"toolCallId"`
	Name       string          `json:"name"`
	Arguments  json.RawMessage `json:"arguments"`
}

// Receipt 表示工具执行的结构化回执，由标准输出发回 Java 服务。
type Receipt struct {
	Status  string `json:"status"`
	Payload string `json:"payload"`
}

// 四种回执状态与 Sandbox.WorkerStatus 一一对应。
const (
	statusSuccess          = "SUCCESS"
	statusConflict         = "CONFLICT"
	statusInvalidArguments = "INVALID_ARGUMENTS"
	statusFailure          = "FAILURE"
)

// readFileLimit 限制单次读取与单个搜索匹配文件的大小，避免把超大内容塞回模型。
const readFileLimit = 2 << 20

// searchMatchLimit 限制单次搜索返回的匹配行数。
const searchMatchLimit = 200

// main 按首参数分派运行模式：无参数时按次执行工具调用，-proxy 常驻白名单转发代理，
// -serve 常驻受控测试目标。
func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "-proxy":
			if err := runProxy(os.Args[2:]); err != nil {
				fmt.Fprintln(os.Stderr, "代理模式启动失败: "+err.Error())
				os.Exit(4)
			}
			return
		case "-serve":
			if err := runServe(os.Args[2:]); err != nil {
				fmt.Fprintln(os.Stderr, "受控目标模式启动失败: "+err.Error())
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
		emit(Receipt{statusInvalidArguments, "请求不是有效的 JSON 包络: " + err.Error()})
		return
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

// runServe 以受控测试目标模式常驻运行，对任意请求返回登记的固定正文。
// 只供联网范围验收使用，不提供其他能力。
func runServe(args []string) error {
	if len(args) == 0 {
		return errors.New("-serve 需要一个正文参数")
	}
	marker := args[0]
	listener, err := net.Listen("tcp", ":8080")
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
// 每条客户端连接只处理一个已校验的请求：明文请求强制 Connection: close，
// 后续请求必须重新建连并再次校验目标，无法在同一连接上夹带未校验的请求。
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
	} else if strings.HasPrefix(parts[1], "http://") {
		target := authorityOf(parts[1])
		if !allowedTarget(target, allows) {
			writeStatus(client, "403 Forbidden")
			return
		}
		relayPlainRequest(client, reader, requestLine, headers, parts[1])
	} else {
		writeStatus(client, "400 Bad Request")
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

// relayPlainRequest 处理绝对 URI 形式的普通请求：把请求行改写为源形式转发并双向转发剩余流量。
func relayPlainRequest(client net.Conn, reader *bufio.Reader, requestLine string, headers []string,
	absoluteUri string) {
	target := authorityOf(absoluteUri)
	host, port := splitTarget(target, 80)
	upstream, err := net.DialTimeout("tcp", net.JoinHostPort(host, port), 15*time.Second)
	if err != nil {
		writeStatus(client, "502 Bad Gateway")
		return
	}
	parts := strings.SplitN(requestLine, " ", 3)
	var request bytes.Buffer
	request.WriteString(parts[0] + " " + pathOf(absoluteUri) + " HTTP/1.1\r\n")
	for _, header := range headers {
		// 丢弃连接控制头并强制单请求：上游响应完成后关闭连接，
		// 客户端的后续请求必须重新建连并重新校验目标。
		name := strings.TrimSpace(header)
		if index := strings.Index(name, ":"); index > 0 {
			lower := strings.ToLower(name[:index])
			if lower == "connection" || lower == "proxy-connection" {
				continue
			}
		}
		request.WriteString(header + "\r\n")
	}
	request.WriteString("Connection: close\r\n\r\n")
	if _, err := upstream.Write(request.Bytes()); err != nil {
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

// authorityOf 从绝对 URI 中取出授权部分。
func authorityOf(absoluteUri string) string {
	rest := strings.TrimPrefix(absoluteUri, "http://")
	if slash := strings.Index(rest, "/"); slash >= 0 {
		return rest[:slash]
	}
	return rest
}

// pathOf 从绝对 URI 中取出源形式的路径部分。
func pathOf(absoluteUri string) string {
	rest := strings.TrimPrefix(absoluteUri, "http://")
	if slash := strings.Index(rest, "/"); slash >= 0 {
		return rest[slash:]
	}
	return "/"
}

// writeStatus 向客户端写出一个无正文的状态响应并结束连接。
func writeStatus(client net.Conn, status string) {
	fmt.Fprintf(client, "HTTP/1.1 %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", status)
}

// dispatch 按工具名把请求路由到对应执行函数。
func dispatch(request Request) Receipt {
	root, err := os.Getwd()
	if err != nil {
		return Receipt{statusFailure, "无法确定工作目录: " + err.Error()}
	}
	switch request.Name {
	case "read_file":
		return readFile(root, request.Arguments)
	case "search_files":
		return searchFiles(root, request.Arguments)
	case "write_file":
		return writeFile(root, request.Arguments)
	case "shell":
		return runShell(root, request.Arguments)
	default:
		return Receipt{statusInvalidArguments, "未知工具: " + request.Name}
	}
}

// readFile 读取工作目录内的普通文本文件并返回全部内容。
func readFile(root string, raw json.RawMessage) Receipt {
	var args struct {
		Path string `json:"path"`
	}
	if err := json.Unmarshal(raw, &args); err != nil || args.Path == "" {
		return Receipt{statusInvalidArguments, "read_file 需要 path 参数"}
	}
	target, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{statusInvalidArguments, err.Error()}
	}
	info, err := os.Lstat(target)
	if err != nil || !info.Mode().IsRegular() {
		return Receipt{statusInvalidArguments, "目标不是可读取的普通文件: " + args.Path}
	}
	if info.Size() > readFileLimit {
		return Receipt{statusInvalidArguments, "文件超出单次读取上限: " + args.Path}
	}
	data, err := os.ReadFile(target)
	if err != nil {
		return Receipt{statusFailure, "读取失败: " + err.Error()}
	}
	return Receipt{statusSuccess, string(data)}
}

// searchFiles 在工作目录的指定范围内查找匹配文本，返回「路径:行号:正文」形式的匹配列表。
func searchFiles(root string, raw json.RawMessage) Receipt {
	var args struct {
		Query string `json:"query"`
		Path  string `json:"path"`
	}
	if err := json.Unmarshal(raw, &args); err != nil || args.Query == "" {
		return Receipt{statusInvalidArguments, "search_files 需要 query 参数"}
	}
	scope := root
	if args.Path != "" {
		resolved, err := safeJoin(root, args.Path)
		if err != nil {
			return Receipt{statusInvalidArguments, err.Error()}
		}
		scope = resolved
	}
	var matches []string
	err := filepath.WalkDir(scope, func(path string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return nil
		}
		// 不进入符号链接，也不读取符号链接指向的内容。
		if entry.Type()&fs.ModeSymlink != 0 {
			if entry.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if !entry.Type().IsRegular() {
			return nil
		}
		info, err := entry.Info()
		if err != nil || info.Size() > readFileLimit {
			return nil
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return nil
		}
		if bytes.IndexByte(data, 0) >= 0 {
			return nil
		}
		relative, err := filepath.Rel(root, path)
		if err != nil {
			relative = path
		}
		for line, text := range strings.Split(string(data), "\n") {
			if strings.Contains(text, args.Query) {
				matches = append(matches, fmt.Sprintf("%s:%d:%s", relative, line+1, text))
				if len(matches) >= searchMatchLimit {
					return errStopWalking
				}
			}
		}
		return nil
	})
	if err != nil && !errors.Is(err, errStopWalking) {
		return Receipt{statusFailure, "搜索失败: " + err.Error()}
	}
	if len(matches) == 0 {
		return Receipt{statusSuccess, "未找到匹配。"}
	}
	return Receipt{statusSuccess, strings.Join(matches, "\n")}
}

// errStopWalking 用于在达到匹配上限时提前结束目录遍历。
var errStopWalking = errors.New("达到匹配上限")

// writeFile 按前置条件创建或覆盖工作目录内的普通文件，条件不符时返回冲突并保留原内容。
func writeFile(root string, raw json.RawMessage) Receipt {
	var args struct {
		Path           string  `json:"path"`
		Content        string  `json:"content"`
		Expected       *string `json:"expectedContent"`
		ExpectedSha256 *string `json:"expectedSha256"`
	}
	if err := json.Unmarshal(raw, &args); err != nil {
		return Receipt{statusInvalidArguments, "write_file 参数必须是 JSON 对象"}
	}
	if args.Path == "" {
		return Receipt{statusInvalidArguments, "write_file 需要 path 参数"}
	}
	if args.Expected != nil && args.ExpectedSha256 != nil {
		return Receipt{statusInvalidArguments, "expectedContent 与 expectedSha256 不能同时声明"}
	}
	target, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{statusInvalidArguments, err.Error()}
	}
	info, statErr := os.Lstat(target)
	if args.Expected == nil && args.ExpectedSha256 == nil {
		// 无前置条件表示请求创建，目标必须不存在。
		if statErr == nil {
			return Receipt{statusConflict, "目标已存在，创建条件不满足: " + args.Path}
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return Receipt{statusFailure, "无法创建父目录: " + err.Error()}
		}
	} else {
		// 覆盖要求目标是普通文件且现有字节符合声明的前置条件。
		if statErr != nil {
			return Receipt{statusConflict, "目标不存在，覆盖条件不满足: " + args.Path}
		}
		if !info.Mode().IsRegular() {
			return Receipt{statusConflict, "目标不是普通文件，无法覆盖: " + args.Path}
		}
		existing, err := os.ReadFile(target)
		if err != nil {
			return Receipt{statusFailure, "无法读取现有内容: " + err.Error()}
		}
		actual := sha256Sum(existing)
		if args.Expected != nil && string(existing) != *args.Expected {
			return Receipt{statusConflict, "现有内容与声明不符，实际摘要: " + actual}
		}
		if args.ExpectedSha256 != nil && !strings.EqualFold(actual, *args.ExpectedSha256) {
			return Receipt{statusConflict, "现有摘要与声明不符，实际摘要: " + actual}
		}
	}
	if err := atomicWrite(target, args.Content); err != nil {
		return Receipt{statusFailure, "写入失败: " + err.Error()}
	}
	written := sha256Sum([]byte(args.Content))
	return Receipt{statusSuccess, "WRITTEN " + args.Path + "（sha256 " + written + "）"}
}

// runShell 在工作目录内执行一条命令，回执正文保留退出码、标准输出和标准错误。
// 命令运行完成即视为工具执行成功，非零退出码记录在正文里由模型判断。
func runShell(root string, raw json.RawMessage) Receipt {
	var args struct {
		Command string `json:"command"`
	}
	if err := json.Unmarshal(raw, &args); err != nil || strings.TrimSpace(args.Command) == "" {
		return Receipt{statusInvalidArguments, "shell 需要 command 参数"}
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
			return Receipt{statusFailure, "无法执行命令: " + runErr.Error()}
		}
	}
	payload := fmt.Sprintf("exit=%d\n--- stdout ---\n%s--- stderr ---\n%s", exitCode, stdout.String(), stderr.String())
	return Receipt{statusSuccess, payload}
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

// atomicWrite 以临时文件加改名的方式写入完整内容，崩溃时目标只保留旧内容或新内容。
func atomicWrite(target, content string) error {
	temporary, err := os.CreateTemp(filepath.Dir(target), ".jadecode-write-*")
	if err != nil {
		return err
	}
	name := temporary.Name()
	if _, err := temporary.WriteString(content); err != nil {
		temporary.Close()
		os.Remove(name)
		return err
	}
	if err := temporary.Sync(); err != nil {
		temporary.Close()
		os.Remove(name)
		return err
	}
	if err := temporary.Close(); err != nil {
		os.Remove(name)
		return err
	}
	if err := os.Chmod(name, 0o644); err != nil {
		os.Remove(name)
		return err
	}
	if err := os.Rename(name, target); err != nil {
		os.Remove(name)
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
