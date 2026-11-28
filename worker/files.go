package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"unicode/utf8"
)

// lineWindow 描述一页文本的行号、行数和起始行内 UTF-16 偏移。
type lineWindow struct {
	Offset     int `json:"offset"`
	Limit      int `json:"limit"`
	CharOffset int `json:"charOffset"`
}

// EditIntent 是 Harness 在实际写入前提交的目标路径和字节摘要。
type EditIntent struct {
	Path           string `json:"path"`
	OriginalSHA256 string `json:"originalSha256"`
	ResultSHA256   string `json:"resultSha256"`
}

// decodeArguments 拒绝工具契约未声明的参数。
func decodeArguments(raw json.RawMessage, target any) error {
	if !bytes.HasPrefix(bytes.TrimSpace(raw), []byte("{")) {
		return errors.New("参数须为 JSON 对象")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	return decoder.Decode(target)
}

// textWidth 按 Harness 使用的 UTF-16 单元计量字符数。
func textWidth(text string) int {
	width := 0
	for _, r := range text {
		width++
		if r > 0xffff {
			width++
		}
	}
	return width
}

// cutText 返回至多 requested 个 UTF-16 单元对应的字节数和实际单元数。
func cutText(text string, requested int) (int, int) {
	width := 0
	for byteIndex, r := range text {
		next := 1
		if r > 0xffff {
			next = 2
		}
		if width+next > requested {
			return byteIndex, width
		}
		width += next
	}
	return len(text), width
}

// readFile 从源文件生成可直接交给模型的一页。
func readFile(root string, raw json.RawMessage, budget int) Receipt {
	args := struct {
		Path string `json:"path"`
		lineWindow
	}{lineWindow: lineWindow{Offset: 1, Limit: 100}}
	if err := decodeArguments(raw, &args); err != nil || args.Path == "" || args.Offset < 1 || args.Limit < 1 || args.CharOffset < 0 || budget < 1 {
		return Receipt{Status: statusInvalidArguments, Payload: "read_file 需要相对 path、正数 offset/limit 和非负 charOffset"}
	}
	target, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: err.Error()}
	}
	info, err := os.Lstat(target)
	if err != nil || !info.Mode().IsRegular() {
		return Receipt{Status: statusInvalidArguments, Payload: "目标不是可读取的普通文件: " + args.Path}
	}
	file, err := os.Open(target)
	if err != nil {
		return Receipt{Status: statusFailure, Payload: "读取失败: " + err.Error()}
	}
	defer file.Close()
	reader := bufio.NewReader(file)
	for i := 1; i < args.Offset; i++ {
		for {
			_, skipErr := reader.ReadSlice('\n')
			if errors.Is(skipErr, bufio.ErrBufferFull) {
				continue
			}
			if skipErr != nil {
				return Receipt{Status: statusInvalidArguments, Payload: "offset 超出文件行数"}
			}
			break
		}
	}
	header := func(last int) string {
		return fmt.Sprintf("行号范围：%d–%d，起始行内偏移 %d。\n", args.Offset, last, args.CharOffset)
	}
	footer := func(line, column int) string {
		label := "\n下一页："
		if column > 0 {
			label = "\n该行未读完。下一页："
		}
		return fmt.Sprintf("%sread_file(%s)", label, readFileArguments(args.Path, line, column, args.Limit))
	}
	var body strings.Builder
	width, column := 0, args.CharOffset
	for line := args.Offset; line-args.Offset < args.Limit; line++ {
		value, err := reader.ReadString('\n')
		if err != nil && !errors.Is(err, io.EOF) {
			return Receipt{Status: statusFailure, Payload: "读取失败: " + err.Error()}
		}
		if value == "" {
			if line != 1 || column != 0 {
				return Receipt{Status: statusInvalidArguments, Payload: "offset 超出文件行数"}
			}
			return pageReceipt("文件为空。", budget)
		}
		if !utf8.ValidString(value) || strings.ContainsRune(value, 0) {
			return Receipt{Status: statusInvalidArguments, Payload: "目标含非 UTF-8 文本内容"}
		}
		start, startWidth := cutText(value, column)
		if column != startWidth || start == len(value) {
			return Receipt{Status: statusInvalidArguments, Payload: "charOffset 未指向该行中的字符边界"}
		}
		value = value[start:]
		_, peekErr := reader.Peek(1)
		if peekErr != nil && !errors.Is(peekErr, io.EOF) {
			return Receipt{Status: statusFailure, Payload: "读取失败: " + peekErr.Error()}
		}
		end := errors.Is(peekErr, io.EOF)
		next := ""
		if !end {
			next = footer(line+1, 0)
		}
		if textWidth(header(line))+width+textWidth(value)+textWidth(next) > budget {
			if body.Len() > 0 {
				return pageReceipt(header(line-1)+body.String()+footer(line, column), budget)
			}
			available := min(textWidth(value)-1, budget-textWidth(header(line))-textWidth(footer(line, column)))
			for available > 0 {
				used, advance := cutText(value, available)
				if used == 0 || used == len(value) {
					break
				}
				tail := footer(line, column+advance)
				if textWidth(header(line))+advance+textWidth(tail) <= budget {
					return pageReceipt(header(line)+value[:used]+tail, budget)
				}
				available = advance - 1
			}
			return pageReceipt("", budget)
		}
		body.WriteString(value)
		width += textWidth(value)
		column = 0
		if end || line-args.Offset == args.Limit-1 {
			return pageReceipt(header(line)+body.String()+next, budget)
		}
	}
	return pageReceipt("", budget)
}

// readFileArguments 生成模型可直接复制的下一页参数。
func readFileArguments(path string, line, column, limit int) string {
	data, _ := json.Marshal(struct {
		Path string `json:"path"`
		lineWindow
	}{path, lineWindow{line, limit, column}})
	return string(data)
}

// pageReceipt 在预算内生成回执，无法返回正文时给出有界错误。
func pageReceipt(text string, budget int) Receipt {
	if text == "" || textWidth(text) > budget {
		message := "字符额度不足以返回可续读的正文"
		end, _ := cutText(message, budget)
		return Receipt{Status: statusFailure, Payload: message[:end]}
	}
	return Receipt{Status: statusSuccess, Payload: text}
}

// grepFiles 在相对路径范围内搜索 Go 正则或字面文本。
func grepFiles(root string, raw json.RawMessage, budget int) Receipt {
	args := struct {
		Pattern string `json:"pattern"`
		Path    string `json:"path"`
		Glob    string `json:"glob"`
		Literal bool   `json:"literal"`
		Context int    `json:"context"`
		Limit   int    `json:"limit"`
	}{Path: ".", Limit: 200}
	if err := decodeArguments(raw, &args); err != nil || args.Pattern == "" || args.Context < 0 || args.Limit < 1 {
		return Receipt{Status: statusInvalidArguments, Payload: "grep 需要非空 pattern、非负 context 和正数 limit"}
	}
	pattern := args.Pattern
	if args.Literal {
		pattern = regexp.QuoteMeta(pattern)
	}
	re, err := regexp.Compile(pattern)
	if err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: "无效正则: " + err.Error()}
	}
	if _, err := filepath.Match(args.Glob, ""); err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: "无效 glob: " + err.Error()}
	}
	scope, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: err.Error()}
	}
	info, err := os.Lstat(scope)
	if err != nil || (!info.IsDir() && !info.Mode().IsRegular()) {
		return Receipt{Status: statusInvalidArguments, Payload: "搜索路径不可用: " + args.Path}
	}
	var result strings.Builder
	width, count := 0, 0
	const truncated = "结果已达匹配数或字符上限，请缩小搜索范围或用 read_file 查看命中位置。"
	stop := errors.New("结果达到上限")
	walkErr := filepath.WalkDir(scope, func(path string, entry fs.DirEntry, failure error) error {
		if failure != nil {
			return failure
		}
		if !entry.Type().IsRegular() {
			return nil
		}
		relative, err := filepath.Rel(root, path)
		if err != nil {
			return err
		}
		if args.Glob != "" {
			candidate := relative
			if !strings.ContainsRune(args.Glob, '/') {
				candidate = entry.Name()
			}
			matched, _ := filepath.Match(args.Glob, candidate)
			if !matched {
				return nil
			}
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
			return nil
		}
		lines := strings.Split(strings.TrimSuffix(string(data), "\n"), "\n")
		if len(data) == 0 {
			return nil
		}
		for index, line := range lines {
			if !re.MatchString(strings.TrimSuffix(line, "\r")) {
				continue
			}
			if count == args.Limit {
				return stop
			}
			count++
			hit := fmt.Sprintf("%s:%d:%s\n", relative, index+1, strings.TrimSuffix(line, "\r"))
			start := index - min(index, args.Context)
			end := index + min(len(lines)-1-index, args.Context)
			if width+textWidth(hit)+textWidth(truncated) <= budget {
				for start < index {
					row := fmt.Sprintf("%s-%d-%s\n", relative, start+1, strings.TrimSuffix(lines[start], "\r"))
					if width+textWidth(row)+textWidth(hit)+textWidth(truncated) > budget {
						start++
						continue
					}
					result.WriteString(row)
					width += textWidth(row)
					start++
				}
			}
			for pos := index; pos <= end; pos++ {
				row := hit
				if pos != index {
					row = fmt.Sprintf("%s-%d-%s\n", relative, pos+1, strings.TrimSuffix(lines[pos], "\r"))
				}
				if width+textWidth(row)+textWidth(truncated) > budget {
					if pos == index && result.Len() == 0 {
						prefix := fmt.Sprintf("%s:%d:", relative, index+1)
						if textWidth(prefix)+textWidth(truncated)+1 <= budget {
							result.WriteString(prefix + "\n")
						}
					}
					return stop
				}
				result.WriteString(row)
				width += textWidth(row)
			}
		}
		return nil
	})
	if errors.Is(walkErr, stop) {
		return pageReceipt(result.String()+truncated, budget)
	}
	if walkErr != nil {
		return Receipt{Status: statusFailure, Payload: "搜索失败: " + walkErr.Error()}
	}
	if count == 0 {
		return pageReceipt("0 matches", budget)
	}
	return pageReceipt(result.String(), budget)
}

// writeFile 创建或整文件覆盖一个普通文件，覆盖时保留权限位。
func writeFile(root string, raw json.RawMessage) Receipt {
	var args struct {
		Path    string  `json:"path"`
		Content *string `json:"content"`
	}
	if err := decodeArguments(raw, &args); err != nil || args.Path == "" || args.Content == nil {
		return Receipt{Status: statusInvalidArguments, Payload: "write_file 需要 path 和字符串 content"}
	}
	target, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: err.Error()}
	}
	mode := os.FileMode(0o644)
	info, err := os.Lstat(target)
	switch {
	case err == nil && info.Mode().IsRegular():
		mode = info.Mode()
	case err == nil:
		return Receipt{Status: statusInvalidArguments, Payload: "目标不是普通文件: " + args.Path}
	case !os.IsNotExist(err):
		return Receipt{Status: statusFailure, Payload: err.Error()}
	case os.IsNotExist(err):
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return Receipt{Status: statusFailure, Payload: "无法创建父目录: " + err.Error()}
		}
	}
	return saveText(target, *args.Content, mode, nil, "WRITTEN "+args.Path)
}

// editFile 先计算完整替换和摘要，收到 Harness 已登记的同一计划后才写入。
func editFile(root string, raw json.RawMessage, approved *EditIntent) Receipt {
	var args struct {
		Path  string `json:"path"`
		Edits []struct {
			OldText string  `json:"oldText"`
			NewText *string `json:"newText"`
		} `json:"edits"`
	}
	if err := decodeArguments(raw, &args); err != nil || args.Path == "" || len(args.Edits) == 0 {
		return Receipt{Status: statusInvalidArguments, Payload: "edit_file 需要 path 和非空 edits"}
	}
	target, err := safeJoin(root, args.Path)
	if err != nil {
		return Receipt{Status: statusInvalidArguments, Payload: err.Error()}
	}
	info, err := os.Lstat(target)
	if err != nil || !info.Mode().IsRegular() {
		return Receipt{Status: statusInvalidArguments, Payload: "目标不是普通文件: " + args.Path}
	}
	data, err := os.ReadFile(target)
	if err != nil {
		return Receipt{Status: statusFailure, Payload: err.Error()}
	}
	if !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
		return Receipt{Status: statusInvalidArguments, Payload: "目标含非 UTF-8 文本内容"}
	}
	rawText := string(data)
	original := sha256Sum(data)
	if approved != nil && (approved.Path != args.Path || approved.OriginalSHA256 != original) {
		return Receipt{Status: statusConflict, Payload: "登记编辑后原文件已改变，请重新读取"}
	}
	type change struct {
		start, end  int
		replacement string
	}
	changes := make([]change, 0, len(args.Edits))
	for index, edit := range args.Edits {
		if edit.OldText == "" || edit.NewText == nil {
			return Receipt{Status: statusInvalidArguments, Payload: fmt.Sprintf("edits[%d] 需要非空 oldText 和字符串 newText", index)}
		}
		start := strings.Index(rawText, edit.OldText)
		if start < 0 || strings.Contains(rawText[start+1:], edit.OldText) {
			return Receipt{Status: statusConflict, Payload: fmt.Sprintf("edits[%d].oldText 未在原文件中唯一匹配", index)}
		}
		changes = append(changes, change{start, start + len(edit.OldText), *edit.NewText})
	}
	slices.SortFunc(changes, func(a, b change) int { return a.start - b.start })
	var result strings.Builder
	position := 0
	for _, edit := range changes {
		if edit.start < position {
			return Receipt{Status: statusConflict, Payload: "替换的原文在文件中相互重叠"}
		}
		result.WriteString(rawText[position:edit.start])
		result.WriteString(edit.replacement)
		position = edit.end
	}
	result.WriteString(rawText[position:])
	plan := EditIntent{args.Path, original, sha256Sum([]byte(result.String()))}
	if approved == nil {
		return Receipt{Status: statusSuccess, Payload: "编辑已匹配，等待 Harness 登记写入。", Edit: &plan}
	}
	if *approved != plan {
		return Receipt{Status: statusConflict, Payload: "编辑结果与已登记计划不一致"}
	}
	if plan.ResultSHA256 == plan.OriginalSHA256 {
		return Receipt{Status: statusSuccess, Payload: "替换后文件内容与原文相同。"}
	}
	return saveText(target, result.String(), info.Mode(), &plan.OriginalSHA256, "EDITED "+args.Path)
}

// saveText 以原子替换提交一份已准备好的正文。
func saveText(target, content string, mode os.FileMode, expected *string, confirmation string) Receipt {
	if err := atomicWrite(target, content, mode, expected); err != nil {
		if errors.Is(err, errEditSourceChanged) {
			return Receipt{Status: statusConflict, Payload: err.Error()}
		}
		return Receipt{Status: statusFailure, Payload: "写入失败: " + err.Error()}
	}
	return Receipt{Status: statusSuccess, Payload: confirmation}
}
