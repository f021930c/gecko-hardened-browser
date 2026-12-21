package logging

import (
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"runtime/debug"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	MaxDailyNormalBytes    = 10 * 1024 * 1024 // 10 MB per daily operational log file
	MaxMonthlyImportantB   = 50 * 1024 * 1024 // 50 MB per monthly crash/important log file
	DefaultNormalRetainDay = 30               // Keep normal logs 30 days
	DefaultImportRetainDay = 180              // Keep crash/important logs 180 days (6 months)
)

// Manager provides sensible, bounded rotating logs with two tiers:
// 1. Operational logs (logs/relay-YYYY-MM-DD.log) — auto-pruned after 30 days, capped at 10 MB/day.
// 2. Important/Crash logs (logs/important-YYYY-MM.log) — auto-pruned after 180 days, capped at 50 MB/month.
type Manager struct {
	mu             sync.Mutex
	logDir         string
	alsoStdout     bool
	normalDays     int
	importantDays  int
	curNormalKey   string
	curNormalFile  *os.File
	curNormalSize  int64
	curImportKey   string
	curImportFile  *os.File
	curImportSize  int64
	stopCh         chan struct{}
	InfoLogger     *log.Logger
	ImportantLog   *log.Logger
}

func NewManager(logDir string, normalRetentionDays, importantRetentionDays int, alsoStdout bool) (*Manager, error) {
	if normalRetentionDays <= 0 {
		normalRetentionDays = DefaultNormalRetainDay
	}
	if importantRetentionDays <= 0 {
		importantRetentionDays = DefaultImportRetainDay
	}
	if err := os.MkdirAll(logDir, 0o700); err != nil {
		return nil, fmt.Errorf("create log dir %s: %w", logDir, err)
	}

	m := &Manager{
		logDir:        logDir,
		alsoStdout:    alsoStdout,
		normalDays:    normalRetentionDays,
		importantDays: importantRetentionDays,
		stopCh:        make(chan struct{}),
	}
	m.InfoLogger = log.New(&tierWriter{mgr: m, important: false}, "", log.LstdFlags)
	m.ImportantLog = log.New(&tierWriter{mgr: m, important: true}, "[IMPORTANT] ", log.LstdFlags)

	m.pruneOldLogs()
	go m.maintenanceLoop()
	return m, nil
}

type tierWriter struct {
	mgr       *Manager
	important bool
}

func (tw *tierWriter) Write(p []byte) (int, error) {
	return tw.mgr.writeLine(p, tw.important)
}

func (m *Manager) writeLine(p []byte, important bool) (int, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	now := time.Now()
	if m.alsoStdout {
		_, _ = os.Stdout.Write(p)
	}

	// Always mirror IMPORTANT / CRASH lines into the long-retention file AND the daily log
	if important {
		if err := m.ensureImportantFileLocked(now); err == nil && m.curImportFile != nil {
			if m.curImportSize+int64(len(p)) <= MaxMonthlyImportantB {
				n, _ := m.curImportFile.Write(p)
				m.curImportSize += int64(n)
				_ = m.curImportFile.Sync()
			}
		}
	}

	if err := m.ensureNormalFileLocked(now); err != nil || m.curNormalFile == nil {
		return len(p), nil
	}
	if m.curNormalSize+int64(len(p)) > MaxDailyNormalBytes {
		// Hard daily cap reached — drop verbose normal log lines until tomorrow so disk never fills
		return len(p), nil
	}
	n, err := m.curNormalFile.Write(p)
	m.curNormalSize += int64(n)
	return len(p), err
}

func (m *Manager) ensureNormalFileLocked(now time.Time) error {
	key := now.Format("2006-01-02")
	if key == m.curNormalKey && m.curNormalFile != nil {
		return nil
	}
	if m.curNormalFile != nil {
		_ = m.curNormalFile.Close()
		m.curNormalFile = nil
	}
	path := filepath.Join(m.logDir, fmt.Sprintf("relay-%s.log", key))
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	st, _ := f.Stat()
	var sz int64
	if st != nil {
		sz = st.Size()
	}
	m.curNormalKey = key
	m.curNormalFile = f
	m.curNormalSize = sz
	return nil
}

func (m *Manager) ensureImportantFileLocked(now time.Time) error {
	key := now.Format("2006-01")
	if key == m.curImportKey && m.curImportFile != nil {
		return nil
	}
	if m.curImportFile != nil {
		_ = m.curImportFile.Close()
		m.curImportFile = nil
	}
	path := filepath.Join(m.logDir, fmt.Sprintf("important-%s.log", key))
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	st, _ := f.Stat()
	var sz int64
	if st != nil {
		sz = st.Size()
	}
	m.curImportKey = key
	m.curImportFile = f
	m.curImportSize = sz
	return nil
}

// LogPanicIfAny recovers any panic, records the stack trace to the 180-day important log, and prevents process death.
func (m *Manager) LogPanicIfAny(where string) {
	if r := recover(); r != nil {
		m.ImportantLog.Printf("PANIC RECOVERED in %s: %v\n%s", where, r, string(debug.Stack()))
	}
}

func (m *Manager) maintenanceLoop() {
	ticker := time.NewTicker(6 * time.Hour)
	defer ticker.Stop()
	for {
		select {
		case <-m.stopCh:
			return
		case <-ticker.C:
			m.pruneOldLogs()
		}
	}
}

func (m *Manager) pruneOldLogs() {
	entries, err := os.ReadDir(m.logDir)
	if err != nil {
		return
	}
	now := time.Now()
	normalCutoff := now.AddDate(0, 0, -m.normalDays)
	importCutoff := now.AddDate(0, 0, -m.importantDays)

	var normalFiles []os.DirEntry
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		info, iErr := e.Info()
		if iErr != nil {
			continue
		}
		switch {
		case strings.HasPrefix(name, "relay-") && strings.HasSuffix(name, ".log"):
			if info.ModTime().Before(normalCutoff) {
				_ = os.Remove(filepath.Join(m.logDir, name))
			} else {
				normalFiles = append(normalFiles, e)
			}
		case strings.HasPrefix(name, "important-") && strings.HasSuffix(name, ".log"):
			if info.ModTime().Before(importCutoff) {
				_ = os.Remove(filepath.Join(m.logDir, name))
			}
		}
	}

	// Extra safety cap: never keep more than 35 normal daily files even if mtimes were touched
	if len(normalFiles) > m.normalDays+5 {
		sort.Slice(normalFiles, func(i, j int) bool {
			return normalFiles[i].Name() < normalFiles[j].Name()
		})
		for _, old := range normalFiles[:len(normalFiles)-(m.normalDays+5)] {
			_ = os.Remove(filepath.Join(m.logDir, old.Name()))
		}
	}
}

func (m *Manager) Close() error {
	select {
	case <-m.stopCh:
	default:
		close(m.stopCh)
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	var err1, err2 error
	if m.curNormalFile != nil {
		err1 = m.curNormalFile.Close()
		m.curNormalFile = nil
	}
	if m.curImportFile != nil {
		err2 = m.curImportFile.Close()
		m.curImportFile = nil
	}
	if err1 != nil {
		return err1
	}
	return err2
}

var _ io.Closer = (*Manager)(nil)
