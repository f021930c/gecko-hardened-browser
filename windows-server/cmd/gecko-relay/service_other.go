//go:build !windows

package main

import "errors"

var errWindowsOnly = errors.New("Windows Service management commands are only supported on Windows")

func maybeRunAsWindowsService() (bool, error) { return false, nil }
func installWindowsService(_ string) error    { return errWindowsOnly }
func uninstallWindowsService() error          { return errWindowsOnly }
func startWindowsService() error              { return errWindowsOnly }
func stopWindowsService() error               { return errWindowsOnly }
func queryWindowsServiceStatus() (string, error) {
	return "", errWindowsOnly
}
