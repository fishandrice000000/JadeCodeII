package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestReadFilePagesWithoutLosingText verifies line limits and UTF-16 continuations.
func TestReadFilePagesWithoutLosingText(t *testing.T) {
	root := t.TempDir()
	contents := "first\r\n" + strings.Repeat("😀a", 180) + "\nlast"
	if err := os.WriteFile(filepath.Join(root, "notes.txt"), []byte(contents), 0o644); err != nil {
		t.Fatal(err)
	}
	request := json.RawMessage(`{"path":"notes.txt","limit":1}`)
	var actual strings.Builder
	for attempt := 0; attempt < 30; attempt++ {
		receipt := readFile(root, request, 155)
		if receipt.Status != statusSuccess || textWidth(receipt.Payload) > 155 {
			t.Fatalf("page %d: %#v", attempt, receipt)
		}
		_, body, _ := strings.Cut(receipt.Payload, "\n")
		if prefix, next, ok := strings.Cut(body, "read_file("); ok {
			prefix = strings.TrimSuffix(prefix, "该行未读完。下一页：")
			prefix = strings.TrimSuffix(prefix, "下一页：")
			actual.WriteString(strings.TrimSuffix(prefix, "\n"))
			request = json.RawMessage(strings.TrimSuffix(next, ")"))
			continue
		}
		actual.WriteString(body)
		if actual.String() != contents {
			t.Fatal("page contents differ from original file")
		}
		return
	}
	t.Fatal("continuations did not reach EOF")
}

// TestStructuredEditChecksTheOriginalVersion verifies complete validation before write.
func TestStructuredEditChecksTheOriginalVersion(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "notes.txt")
	const old = "begin\nrepeat repeat\nend\n"
	if err := os.WriteFile(path, []byte(old), 0o755); err != nil {
		t.Fatal(err)
	}
	for _, input := range []string{
		`{"path":"notes.txt","edits":[{"oldText":"begin","newText":"start"},{"oldText":"missing","newText":"x"}]}`,
		`{"path":"notes.txt","edits":[{"oldText":"repeat","newText":"x"}]}`,
		`{"path":"notes.txt","edits":[{"oldText":"begin","newText":"x"},{"oldText":"gin","newText":"y"}]}`,
	} {
		if result := editFile(root, json.RawMessage(input), nil); result.Status != statusConflict {
			t.Fatalf("expected conflict, got %#v", result)
		}
		data, err := os.ReadFile(path)
		if err != nil || string(data) != old {
			t.Fatalf("file changed after conflict: %q %v", data, err)
		}
	}
	edit := json.RawMessage(`{"path":"notes.txt","edits":[{"oldText":"begin","newText":"start"},{"oldText":"end\n","newText":""}]}`)
	plan := editFile(root, edit, nil)
	if plan.Status != statusSuccess || plan.Edit == nil {
		t.Fatalf("invalid plan: %#v", plan)
	}
	if err := os.WriteFile(path, []byte(old+"external\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	if result := editFile(root, edit, plan.Edit); result.Status != statusConflict {
		t.Fatalf("expected changed preimage to block write: %#v", result)
	}
	if err := os.WriteFile(path, []byte(old), 0o755); err != nil {
		t.Fatal(err)
	}
	if result := editFile(root, edit, plan.Edit); result.Status != statusSuccess {
		t.Fatalf("commit failed: %#v", result)
	}
	data, err := os.ReadFile(path)
	if err != nil || string(data) != "start\nrepeat repeat\n" {
		t.Fatalf("wrong committed bytes: %q %v", data, err)
	}
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm() != 0o755 {
		t.Fatalf("permissions changed: %v %v", info, err)
	}
}

// TestGrepDistinguishesInvalidQueriesAndNoMatches verifies the search contract.
func TestGrepDistinguishesInvalidQueriesAndNoMatches(t *testing.T) {
	root := t.TempDir()
	for _, name := range []string{"sample.java", "sample.txt"} {
		if err := os.WriteFile(filepath.Join(root, name), []byte("before\nalpha\nafter\nbeta\n"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	query := json.RawMessage(`{"pattern":"alpha|beta","glob":"*.java","context":1,"limit":1}`)
	hits := grepFiles(root, query, 300)
	for _, expected := range []string{"sample.java-1-before", "sample.java:2:alpha", "sample.java-3-after", "上限"} {
		if hits.Status != statusSuccess || !strings.Contains(hits.Payload, expected) {
			t.Fatalf("missing %q in %#v", expected, hits)
		}
	}
	noHits := grepFiles(root, json.RawMessage(`{"pattern":"alpha|beta","literal":true}`), 300)
	if noHits.Status != statusSuccess || noHits.Payload != "0 matches" {
		t.Fatalf("literal query: %#v", noHits)
	}
	for _, input := range []string{`{"pattern":"("}`, `{"pattern":"alpha","path":"absent"}`} {
		if result := grepFiles(root, json.RawMessage(input), 300); result.Status != statusInvalidArguments {
			t.Fatalf("invalid input %q: %#v", input, result)
		}
	}
}
