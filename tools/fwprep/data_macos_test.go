// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestPrepareMacOSData(t *testing.T) {
	root := t.TempDir()
	// Minimal macOS markers: firmlinks, template Data with admin/staff groups, launchd.plist.
	mustMkdir := func(rel string) {
		if err := os.MkdirAll(filepath.Join(root, rel), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	mustMkdir("usr/share")
	if err := os.WriteFile(filepath.Join(root, "usr/share/firmlinks"), []byte("/private\tprivate\n/Users\tUsers\n/System/Library/Caches\tSystem/Library/Caches\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	mustMkdir("usr/bin")
	if err := os.WriteFile(filepath.Join(root, "usr/bin/sudo"), []byte("ELF"), 0o755); err != nil {
		t.Fatal(err)
	}
	mustMkdir("usr/libexec")
	if err := os.WriteFile(filepath.Join(root, "usr/libexec/idroid-dns"), []byte("DNS"), 0o755); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/Templates/Data/private/etc")
	if err := os.WriteFile(filepath.Join(root, "System/Library/Templates/Data/private/etc/hosts"), []byte("127.0.0.1 localhost\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "System/Library/Templates/Data/private/etc/sudoers"), []byte("%admin ALL=(ALL) ALL\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/Templates/Data/private/var/db/dslocal/nodes/Default/groups")
	if err := writePlist(filepath.Join(root, "System/Library/Templates/Data/private/var/db/dslocal/nodes/Default/groups/admin.plist"), map[string]any{
		"name":  []any{"admin"},
		"users": []any{"root"},
	}); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/Caches/idroid")
	if err := os.WriteFile(filepath.Join(root, "System/Library/Caches/idroid/registry.bin"), []byte("REG"), 0o644); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/LaunchDaemons")
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.watchdogd.plist"), map[string]any{
		"Label":     "com.apple.watchdogd",
		"RunAtLoad": true,
	}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.audio.coreaudiod.plist"), map[string]any{
		"Label":        "com.apple.audio.coreaudiod",
		"MachServices": map[string]any{"com.apple.audio.audiohald": true},
	}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.UserEventAgent-System.plist"), map[string]any{
		"Label":     "com.apple.UserEventAgent-System",
		"KeepAlive": true,
	}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.mDNSResponder.plist"), map[string]any{
		"Label":        "com.apple.mDNSResponder.reloaded",
		"MachServices": map[string]any{"com.apple.dnssd.service": true, "com.apple.mDNSResponder.control": true},
		"Sockets":      map[string]any{"Listeners": map[string]any{"SockPathName": "/var/run/mDNSResponder"}},
	}); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/LaunchAgents")
	if err := writePlist(filepath.Join(root, "System/Library/LaunchAgents/com.apple.liveactivitiesd.plist"), map[string]any{
		"Label":        "com.apple.liveactivitiesd",
		"MachServices": map[string]any{"com.apple.sessionservices": true},
	}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, "System/Library/LaunchAgents/com.apple.MenuBarAgent.plist"), map[string]any{
		"Label":     "com.apple.MenuBarAgent",
		"RunAtLoad": true,
	}); err != nil {
		t.Fatal(err)
	}
	mustMkdir("System/Library/xpc")
	if err := writePlist(filepath.Join(root, "System/Library/xpc/launchd.plist"), map[string]any{
		"LaunchDaemons": map[string]any{
			"/System/Library/LaunchDaemons/com.apple.opendirectoryd.plist": map[string]any{
				"Label":     "com.apple.opendirectoryd",
				"KeepAlive": true,
			},
			"/System/Library/LaunchDaemons/com.apple.watchdogd.plist": map[string]any{
				"Label":     "com.apple.watchdogd",
				"RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.audio.coreaudiod.plist": map[string]any{
				"Label":        "com.apple.audio.coreaudiod",
				"MachServices": map[string]any{"com.apple.audio.audiohald": true},
			},
			"/System/Library/LaunchDaemons/com.apple.other.plist": map[string]any{
				"Label":        "com.apple.other",
				"RunAtLoad":    true,
				"MachServices": map[string]any{"com.apple.other": true},
			},
			"/System/Library/LaunchDaemons/com.apple.mDNSResponder.plist": map[string]any{
				"Label":        "com.apple.mDNSResponder.reloaded",
				"MachServices": map[string]any{"com.apple.dnssd.service": true, "com.apple.mDNSResponder.control": true},
				"Sockets":      map[string]any{"Listeners": map[string]any{"SockPathName": "/var/run/mDNSResponder"}},
			},
		},
	}); err != nil {
		t.Fatal(err)
	}

	if err := prepareData(root, "", false); err != nil {
		t.Fatalf("prepareData macOS: %v", err)
	}

	data := filepath.Join(root, "System/Volumes/Data")
	for _, want := range []string{
		"private/etc/hosts",
		"private/etc/kcpassword",
		"private/var/db/.AppleSetupDone",
		"Users/idroid/.skipbuddy",
		"Library/Preferences/com.apple.loginwindow.plist",
		"System/Library/Caches/idroid/registry.bin",
		"private/var/db/dslocal/nodes/Default/users/idroid.plist",
		"private/var/db/com.apple.xpc.launchd/disabled.plist",
	} {
		if _, err := os.Stat(filepath.Join(data, want)); err != nil {
			t.Errorf("expected %s: %v", want, err)
		}
	}

	// Verify admin group contains idroid.
	rawGrp, err := os.ReadFile(filepath.Join(data, "private/var/db/dslocal/nodes/Default/groups/admin.plist"))
	if err != nil {
		t.Fatal(err)
	}
	var grp map[string]any
	if _, err := plist.Unmarshal(rawGrp, &grp); err != nil {
		t.Fatal(err)
	}
	users, _ := grp["users"].([]any)
	foundAdmin := false
	for _, u := range users {
		if u == "idroid" {
			foundAdmin = true
		}
	}
	if !foundAdmin {
		t.Fatalf("admin group missing idroid: %v", users)
	}

	// Verify launchd.plist pruning: opendirectoryd kept with KeepAlive, watchdogd removed, other stripped of RunAtLoad.
	rawLD, err := os.ReadFile(filepath.Join(root, "System/Library/xpc/launchd.plist"))
	if err != nil {
		t.Fatal(err)
	}
	var ld map[string]any
	if _, err := plist.Unmarshal(rawLD, &ld); err != nil {
		t.Fatal(err)
	}
	lds := ld["LaunchDaemons"].(map[string]any)
	if _, ok := lds["/System/Library/LaunchDaemons/com.apple.watchdogd.plist"]; ok {
		t.Errorf("watchdogd should be pruned")
	}
	if _, ok := lds["/System/Library/LaunchDaemons/com.apple.audio.coreaudiod.plist"]; ok {
		t.Errorf("coreaudiod should be pruned")
	}
	od := lds["/System/Library/LaunchDaemons/com.apple.opendirectoryd.plist"].(map[string]any)
	if od["KeepAlive"] != true {
		t.Errorf("opendirectoryd should keep KeepAlive")
	}
	other := lds["/System/Library/LaunchDaemons/com.apple.other.plist"].(map[string]any)
	if _, hasRAL := other["RunAtLoad"]; hasRAL {
		t.Errorf("non-core daemon should have RunAtLoad stripped")
	}
	if other["MachServices"] == nil {
		t.Errorf("non-core daemon should preserve MachServices")
	}

	// Verify on-disk LaunchDaemons pruning mirrors launchd.plist and backs up originals.
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.watchdogd.plist")); !os.IsNotExist(err) {
		t.Errorf("watchdogd plist should be removed from LaunchDaemons")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.audio.coreaudiod.plist")); !os.IsNotExist(err) {
		t.Errorf("coreaudiod plist should be removed from LaunchDaemons")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons.orig/com.apple.watchdogd.plist")); err != nil {
		t.Errorf("watchdogd plist should be backed up in LaunchDaemons.orig: %v", err)
	}
	rawUEA, err := os.ReadFile(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.UserEventAgent-System.plist"))
	if err != nil {
		t.Fatal(err)
	}
	var uea map[string]any
	if _, err := plist.Unmarshal(rawUEA, &uea); err != nil {
		t.Fatal(err)
	}
	le, _ := uea["LaunchEvents"].(map[string]any)
	if le["com.apple.notifyd.matching"] == nil {
		t.Errorf("UserEventAgent-System should preserve com.apple.notifyd.matching subscriber")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchAgents/com.apple.liveactivitiesd.plist")); !os.IsNotExist(err) {
		t.Errorf("liveactivitiesd plist should be removed from LaunchAgents")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchAgents/com.apple.MenuBarAgent.plist")); err != nil {
		t.Errorf("MenuBarAgent plist should be kept in LaunchAgents: %v", err)
	}

	// Verify setuid bit restored on /usr/bin/sudo and DNS bridge wired in place of mDNSResponder.
	sudoInfo, err := os.Stat(filepath.Join(root, "usr/bin/sudo"))
	if err != nil {
		t.Fatal(err)
	}
	if sudoInfo.Mode()&os.ModeSetuid == 0 {
		t.Errorf("expected setuid bit on /usr/bin/sudo, got %v", sudoInfo.Mode())
	}
	dnsJob, ok := lds[dnsJobKey].(map[string]any)
	if !ok || dnsJob["Label"] != "dev.idroid.dns" {
		t.Fatalf("expected dev.idroid.dns in launchd.plist, got %#v", lds[dnsJobKey])
	}
	mdns := lds[mdnsJobKey].(map[string]any)
	if _, hasSock := mdns["Sockets"]; hasSock {
		t.Errorf("mDNSResponder should drop Sockets when idroid-dns is installed")
	}
	if ms, _ := mdns["MachServices"].(map[string]any); ms["com.apple.dnssd.service"] != nil {
		t.Errorf("mDNSResponder should yield com.apple.dnssd.service when idroid-dns is installed")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons/dev.idroid.dns.plist")); err != nil {
		t.Errorf("expected on-disk dev.idroid.dns.plist: %v", err)
	}
}
