package client

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
)

// FindChromiumBrowser locates Chrome, Edge, Brave, or Chromium on Windows, macOS, or Linux.
func FindChromiumBrowser() (string, string, error) {
	type candidate struct {
		name string
		path string
	}
	var candidates []candidate

	switch runtime.GOOS {
	case "darwin":
		candidates = []candidate{
			{"Google Chrome", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"},
			{"Brave Browser", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"},
			{"Microsoft Edge", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"},
			{"Chromium", "/Applications/Chromium.app/Contents/MacOS/Chromium"},
		}
	case "windows":
		pf := os.Getenv("ProgramFiles")
		pf86 := os.Getenv("ProgramFiles(x86)")
		local := os.Getenv("LocalAppData")
		candidates = []candidate{
			{"Google Chrome", filepath.Join(pf, "Google", "Chrome", "Application", "chrome.exe")},
			{"Google Chrome", filepath.Join(pf86, "Google", "Chrome", "Application", "chrome.exe")},
			{"Google Chrome", filepath.Join(local, "Google", "Chrome", "Application", "chrome.exe")},
			{"Microsoft Edge", filepath.Join(pf86, "Microsoft", "Edge", "Application", "msedge.exe")},
			{"Microsoft Edge", filepath.Join(pf, "Microsoft", "Edge", "Application", "msedge.exe")},
			{"Brave Browser", filepath.Join(pf, "BraveSoftware", "Brave-Browser", "Application", "brave.exe")},
			{"Brave Browser", filepath.Join(local, "BraveSoftware", "Brave-Browser", "Application", "brave.exe")},
		}
	default:
		for _, bin := range []string{"google-chrome", "chromium", "chromium-browser", "brave-browser", "microsoft-edge"} {
			if p, err := exec.LookPath(bin); err == nil {
				return bin, p, nil
			}
		}
	}

	for _, c := range candidates {
		if c.path != "" {
			if info, err := os.Stat(c.path); err == nil && !info.IsDir() {
				return c.name, c.path, nil
			}
		}
	}
	return "", "", errors.New("no Chrome, Edge, or Brave browser found — install Google Chrome or use the SOCKS5 proxy address manually")
}

// LaunchHardenedBrowser starts an isolated Chromium profile forced fail-closed through
// ZeroHop's local SOCKS5 relay with remote DNS, WebRTC UDP block, and QUIC disabled.
func LaunchHardenedBrowser(socksPort int, startURL string) (string, error) {
	name, binPath, err := FindChromiumBrowser()
	if err != nil {
		return "", err
	}
	if startURL == "" {
		startURL = "https://www.hotstar.com/in"
	}
	profileDir := filepath.Join(DefaultConfigDir(), "browser-profile")
	_ = os.MkdirAll(profileDir, 0o700)

	args := []string{
		"--user-data-dir=" + profileDir,
		fmt.Sprintf("--proxy-server=socks5://127.0.0.1:%d", socksPort),
		"--host-resolver-rules=MAP * ~NOTFOUND , EXCLUDE 127.0.0.1",
		"--disable-quic",
		"--force-webrtc-ip-handling-policy=disable_non_proxied_udp",
		"--no-first-run",
		"--no-default-browser-check",
		startURL,
	}
	cmd := exec.Command(binPath, args...)
	if err := cmd.Start(); err != nil {
		return "", fmt.Errorf("failed launching %s: %w", name, err)
	}
	return name, nil
}

// OpenDefaultURL opens the local ZeroHop Dashboard URL in the user's normal OS browser.
func OpenDefaultURL(targetURL string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "darwin":
		cmd = exec.Command("open", targetURL)
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", targetURL)
	default:
		cmd = exec.Command("xdg-open", targetURL)
	}
	_ = cmd.Start()
}
