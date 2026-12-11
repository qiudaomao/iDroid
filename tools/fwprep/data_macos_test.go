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
	mustMkdir("System/Library/Templates/Data/private/etc")
	if err := os.WriteFile(filepath.Join(root, "System/Library/Templates/Data/private/etc/hosts"), []byte("127.0.0.1 localhost\n"), 0o644); err != nil {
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
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.WindowServer.plist"), map[string]any{
		"Label":     "com.apple.WindowServer",
		"RunAtLoad": true,
	}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.UserEventAgent-System.plist"), map[string]any{
		"Label":     "com.apple.UserEventAgent-System",
		"KeepAlive": true,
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
			"/System/Library/LaunchDaemons/com.apple.WindowServer.plist": map[string]any{
				"Label":     "com.apple.WindowServer",
				"RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.other.plist": map[string]any{
				"Label":        "com.apple.other",
				"RunAtLoad":    true,
				"MachServices": map[string]any{"com.apple.other": true},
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

	// Verify launchd.plist pruning: opendirectoryd kept with KeepAlive, WindowServer removed, other stripped of RunAtLoad.
	rawLD, err := os.ReadFile(filepath.Join(root, "System/Library/xpc/launchd.plist"))
	if err != nil {
		t.Fatal(err)
	}
	var ld map[string]any
	if _, err := plist.Unmarshal(rawLD, &ld); err != nil {
		t.Fatal(err)
	}
	lds := ld["LaunchDaemons"].(map[string]any)
	if _, ok := lds["/System/Library/LaunchDaemons/com.apple.WindowServer.plist"]; ok {
		t.Errorf("WindowServer should be pruned in Gate 2")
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
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons/com.apple.WindowServer.plist")); !os.IsNotExist(err) {
		t.Errorf("WindowServer plist should be removed from LaunchDaemons")
	}
	if _, err := os.Stat(filepath.Join(root, "System/Library/LaunchDaemons.orig/com.apple.WindowServer.plist")); err != nil {
		t.Errorf("WindowServer plist should be backed up in LaunchDaemons.orig: %v", err)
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
}
