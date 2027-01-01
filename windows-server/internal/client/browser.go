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
	return "", "", errors.New("no Chrome, Edge, or Brave browser found — install Google Chrome or Microsoft Edge")
}

// LaunchHardenedBrowserCmd starts ONE isolated Chromium browser window directly to Gecko Browser's
// built-in Home/Settings/OTT page, forcing all external traffic fail-closed through the local SOCKS5 relay.
// Returns the running *exec.Cmd so main() can wait for the browser to close and exit cleanly.
func LaunchHardenedBrowserCmd(socksPort int, startURL string) (*exec.Cmd, string, error) {
	name, binPath, err := FindChromiumBrowser()
	if err != nil {
		return nil, "", err
	}
	if startURL == "" {
		startURL = "https://www.hotstar.com/in"
	}
	profileDir := filepath.Join(DefaultConfigDir(), "ZeroHopBrowserProfile")
	_ = os.MkdirAll(profileDir, 0o700)

	args := []string{
		"--user-data-dir=" + profileDir,
		fmt.Sprintf("--proxy-server=socks5://127.0.0.1:%d", socksPort),
		// Allow only the built-in local Gecko Browser Home/Settings page to load directly;
		// every external domain goes 100% fail-closed through the encrypted SOCKS5 tunnel.
		"--proxy-bypass-list=127.0.0.1;localhost",
		"--host-resolver-rules=MAP * ~NOTFOUND , EXCLUDE 127.0.0.1",
		"--disable-quic",
		"--force-webrtc-ip-handling-policy=disable_non_proxied_udp",
		"--no-first-run",
		"--no-default-browser-check",
		"--homepage=" + startURL,
		startURL,
	}
	cmd := exec.Command(binPath, args...)
	if err := cmd.Start(); err != nil {
		return nil, "", fmt.Errorf("failed launching %s: %w", name, err)
	}
	return cmd, name, nil
}

// OpenDefaultURL is used only as a fallback if no Chromium browser is installed.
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
