// jadecode-worker 在沙箱容器内执行一次已获准的工具调用并返回结构化结果。
// 输入是标准输入上的 JSON 包络 {"toolCallId","name","arguments"}，
// 输出是标准输出上的 JSON 回执 {"status","payload"}，进程随后退出。
// 文件路径一律以当前工作目录为根按相对路径解析，目标及父目录禁止经过符号链接。
package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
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

// main 读取标准输入的请求包络，执行对应工具并写出一条回执。
func main() {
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
