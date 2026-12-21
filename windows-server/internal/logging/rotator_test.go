package logging

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestDualRetentionPruningAndPanicCapture(t *testing.T) {
	dir := t.TempDir()

	// Create synthetic old files:
	// 1. 45-day-old normal log -> MUST be deleted (> 30 days)
	oldNormal := filepath.Join(dir, "relay-2025-01-01.log")
	_ = os.WriteFile(oldNormal, []byte("old normal"), 0o600)
	oldTime45 := time.Now().AddDate(0, 0, -45)
	_ = os.Chtimes(oldNormal, oldTime45, oldTime45)

	// 2. 60-day-old important/crash log -> MUST be KEPT (< 180 days)
	midImportant := filepath.Join(dir, "important-2025-10.log")
	_ = os.WriteFile(midImportant, []byte("crash trace"), 0o600)
	oldTime60 := time.Now().AddDate(0, 0, -60)
	_ = os.Chtimes(midImportant, oldTime60, oldTime60)

	// 3. 200-day-old important/crash log -> MUST be deleted (> 180 days)
	ancientImportant := filepath.Join(dir, "important-2024-01.log")
	_ = os.WriteFile(ancientImportant, []byte("ancient"), 0o600)
	oldTime200 := time.Now().AddDate(0, 0, -200)
	_ = os.Chtimes(ancientImportant, oldTime200, oldTime200)

	mgr, err := NewManager(dir, 30, 180, false)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := os.Stat(oldNormal); !os.IsNotExist(err) {
		t.Fatalf("expected 45-day-old normal log to be pruned")
	}
	if _, err := os.Stat(midImportant); err != nil {
		t.Fatalf("expected 60-day-old important log to be preserved: %v", err)
	}
	if _, err := os.Stat(ancientImportant); !os.IsNotExist(err) {
		t.Fatalf("expected 200-day-old important log to be pruned")
	}

	// Verify panic capture writes stack trace into current month's important log
	func() {
		defer mgr.LogPanicIfAny("unitTest")
		panic("simulated crash")
	}()

	impFile := filepath.Join(dir, "important-"+time.Now().Format("2006-01")+".log")
	raw, err := os.ReadFile(impFile)
	if err != nil || !strings.Contains(string(raw), "simulated crash") {
		t.Fatalf("expected recovered panic in important log, got err=%v content=%q", err, string(raw))
	}
}
