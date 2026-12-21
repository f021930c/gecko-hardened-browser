//go:build !windows && !linux

package main

import "errors"

var errServiceUnsupported = errors.New("native service installation is supported on Windows and Linux (use Docker or 'run' on this OS)")

func resolveActiveConfigPath(fallback string) string  { return fallback }
func maybeRunAsWindowsService() (bool, error)         { return false, nil }
func ensurePermanentService(_, _ string) error        { return errServiceUnsupported }
func uninstallService() error                         { return errServiceUnsupported }
func startService() error                             { return errServiceUnsupported }
func stopService() error                              { return errServiceUnsupported }
func queryServiceStatus() (string, error)             { return "", errServiceUnsupported }
