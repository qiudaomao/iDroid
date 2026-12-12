// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/sha512"
	"encoding/binary"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
	"golang.org/x/crypto/pbkdf2"
	"golang.org/x/sys/unix"
)

const macOSLaunchdPruneVersion = "macos-g3-v11\n"

// isMacOSRoot reports whether root holds a macOS system layout (firmlinks or macOS dyld cache).
func isMacOSRoot(root string) bool {
	for _, rel := range []string{
		"System/Volumes/Preboot/Cryptexes/OS/System/Library/dyld/dyld_shared_cache_arm64e",
		"System/Cryptexes/OS/System/Library/dyld/dyld_shared_cache_arm64e",
		"usr/share/firmlinks",
	} {
		if _, err := os.Stat(filepath.Join(root, rel)); err == nil {
			return true
		}
	}
	return false
}

// setOwnerXattr records Darwin uid/gid in user.idroid.owner (matching kernel/darwin.cpp).
func setOwnerXattr(path string, uid, gid uint32) {
	var buf [8]byte
	binary.LittleEndian.PutUint32(buf[0:4], uid)
	binary.LittleEndian.PutUint32(buf[4:8], gid)
	_ = unix.Setxattr(path, "user.idroid.owner", buf[:], 0)
}

// setModeXattr records restricted Darwin permission bits in user.idroid.mode (matching kernel/darwin.cpp).
func setModeXattr(path string, mode uint16) {
	var buf [2]byte
	binary.LittleEndian.PutUint16(buf[:], mode&0o7777)
	_ = unix.Setxattr(path, "user.idroid.mode", buf[:], 0)
}

// copyTreeMissing copies files, directories, and symlinks from src into dst without
// overwriting entries that already exist in dst.
func copyTreeMissing(src, dst string) error {
	return filepath.WalkDir(src, func(p string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(src, p)
		if err != nil {
			return err
		}
		target := dst
		if rel != "." {
			target = filepath.Join(dst, rel)
		}
		info, err := os.Lstat(p)
		if err != nil {
			return err
		}
		mode := info.Mode()
		switch {
		case mode.IsDir():
			if err := os.MkdirAll(target, mode.Perm()|0o700); err != nil {
				return err
			}
			if perm := mode.Perm() | (mode & os.ModeSticky); perm != (perm | 0o700) {
				setModeXattr(target, uint16(perm))
			}
		case mode&os.ModeSymlink != 0:
			if _, err := os.Lstat(target); err == nil {
				return nil
			}
			link, err := os.Readlink(p)
			if err != nil {
				return err
			}
			if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
				return err
			}
			return os.Symlink(link, target)
		case mode.IsRegular():
			if _, err := os.Lstat(target); err == nil {
				return nil
			}
			if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
				return err
			}
			in, err := os.Open(p)
			if err != nil {
				return err
			}
			out, err := os.OpenFile(target, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, mode.Perm()|0o600)
			if err != nil {
				in.Close()
				return err
			}
			_, copyErr := io.Copy(out, in)
			in.Close()
			closeErr := out.Close()
			if copyErr != nil {
				return copyErr
			}
			if closeErr != nil {
				return closeErr
			}
			if perm := mode.Perm(); perm != (perm | 0o600) {
				setModeXattr(target, uint16(perm))
			}
		}
		return nil
	})
}

// macOSDataDir ensures firmlink target directories and template data exist under
// /System/Volumes/Data, seeds the local admin user (uid 501, "idroid"), skips Setup
// Assistant, and prunes launchd.plist for headless Gate 2 boot.
func prepareMacOSData(root, ikernel string) error {
	dataRoot := filepath.Join(root, "System/Volumes/Data")
	for _, vol := range []string{"Data", "Preboot", "VM", "Update", "iSCPreboot", "xarts", "Hardware"} {
		if err := os.MkdirAll(filepath.Join(root, "System/Volumes", vol), 0o755); err != nil {
			return err
		}
	}
	if appCryptex := filepath.Join(root, "System/Volumes/Preboot/Cryptexes/App"); func() bool {
		fi, err := os.Stat(appCryptex)
		return err == nil && fi.IsDir()
	}() {
		_ = os.Chmod(appCryptex, 0o755)
	}
	if ikernel != "" {
		if err := makeDisk(root, ikernel); err != nil {
			return err
		}
	}

	// 1. Seed /System/Volumes/Data from /System/Library/Templates/Data when present.
	tmpl := filepath.Join(root, "System/Library/Templates/Data")
	if info, err := os.Stat(tmpl); err == nil && info.IsDir() {
		if err := copyTreeMissing(tmpl, dataRoot); err != nil {
			return fmt.Errorf("copy Data template: %w", err)
		}
	}

	// 2. Ensure every firmlink destination listed in /usr/share/firmlinks exists in Data
	// so ikernel's path::load_firmlinks() activates them consistently.
	if raw, err := os.ReadFile(filepath.Join(root, "usr/share/firmlinks")); err == nil {
		for _, line := range strings.Split(string(raw), "\n") {
			line = strings.TrimSpace(line)
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			parts := strings.SplitN(line, "\t", 2)
			if len(parts) != 2 {
				continue
			}
			rel := strings.TrimSpace(parts[1])
			if rel != "" {
				if err := os.MkdirAll(filepath.Join(dataRoot, rel), 0o755); err != nil {
					return err
				}
			}
		}
	}

	// 3. Core runtime directories on the Data volume.
	for _, rel := range []string{
		"Applications",
		"Library/Preferences",
		"Library/LaunchDaemons",
		"Library/LaunchAgents",
		"Library/Caches",
		"Library/Caches/ColorSync",
		"Library/ColorSync/Profiles/Displays",
		"Library/Logs",
		"System/Library/Caches/idroid",
		"Users/Shared",
		"Users/idroid/Desktop",
		"Users/idroid/Documents",
		"Users/idroid/Downloads",
		"Users/idroid/Library/Preferences",
		"Users/idroid/Library/Caches",
		"private/etc",
		"private/tmp",
		"private/var/tmp",
		"private/var/run",
		"private/var/empty",
		"private/var/folders",
		"private/var/log",
		"private/var/audit",
		"private/var/vm",
		"private/var/root/Library/Preferences",
		"private/var/root/Library/Caches",
		"private/var/db/com.apple.xpc.launchd",
		"private/var/db/timezone",
		"private/var/db/dslocal/nodes/Default/users",
		"private/var/db/dslocal/nodes/Default/groups",
	} {
		if err := os.MkdirAll(filepath.Join(dataRoot, rel), 0o755); err != nil {
			return err
		}
	}

	// Always mirror registry.bin into Data's /System/Library/Caches/idroid so firmlinked
	// /System/Library/Caches stays in sync after `fwprep registry` updates.
	sysReg := filepath.Join(root, "System/Library/Caches/idroid/registry.bin")
	dataReg := filepath.Join(dataRoot, "System/Library/Caches/idroid/registry.bin")
	if _, err := os.Stat(sysReg); err == nil {
		if err := copyFile(sysReg, dataReg); err != nil {
			return fmt.Errorf("mirror registry.bin: %w", err)
		}
	}

	// Permissions & Darwin guest owners for special Data directories.
	for _, sticky := range []string{"private/tmp", "private/var/tmp", "Users/Shared"} {
		_ = os.Chmod(filepath.Join(dataRoot, sticky), 0o777|os.ModeSticky)
	}
	setModeXattr(filepath.Join(dataRoot, "private/var/empty"), 0o555)
	setOwnerXattr(filepath.Join(dataRoot, "private/var/empty"), 0, 0)
	setModeXattr(filepath.Join(dataRoot, "private/var/db/dslocal"), 0o700)
	setModeXattr(filepath.Join(dataRoot, "private/var/audit"), 0o700)
	setModeXattr(filepath.Join(dataRoot, "private/var/root"), 0o750)
	setOwnerXattr(filepath.Join(dataRoot, "private/var/run"), 0, 1)

	// Restore set-user-ID bits on standard macOS setuid tools (e.g. sudo/su/login) and
	// enforce strict permissions on sudoers so uid 501 admins can elevate with sudo.
	for _, rel := range []string{
		"usr/bin/sudo",
		"usr/bin/su",
		"usr/bin/login",
		"usr/bin/passwd",
		"usr/bin/crontab",
		"usr/bin/newgrp",
		"usr/bin/top",
		"sbin/ping",
		"sbin/ping6",
		"usr/sbin/traceroute",
		"usr/sbin/traceroute6",
	} {
		p := filepath.Join(root, rel)
		if _, err := os.Stat(p); err == nil {
			_ = os.Chmod(p, 0o755|os.ModeSetuid)
		}
	}
	sudoers := filepath.Join(dataRoot, "private/etc/sudoers")
	if _, err := os.Stat(sudoers); err == nil {
		_ = os.Chmod(sudoers, 0o640)
		setModeXattr(sudoers, 0o440)
		setOwnerXattr(sudoers, 0, 0)
	}
	sudoersD := filepath.Join(dataRoot, "private/etc/sudoers.d")
	if _, err := os.Stat(sudoersD); err == nil {
		setModeXattr(sudoersD, 0o750)
		setOwnerXattr(sudoersD, 0, 0)
	}
	sudoTS := filepath.Join(dataRoot, "private/var/db/sudo/ts")
	if err := os.MkdirAll(sudoTS, 0o700); err == nil {
		setModeXattr(filepath.Join(dataRoot, "private/var/db/sudo"), 0o711)
		setOwnerXattr(filepath.Join(dataRoot, "private/var/db/sudo"), 0, 0)
		setModeXattr(sudoTS, 0o700)
		setOwnerXattr(sudoTS, 0, 0)
	}

	// 4. Local user home ownership (501:20) and Setup Assistant skip markers.
	userHome := filepath.Join(dataRoot, "Users/idroid")
	if err := touch(filepath.Join(userHome, ".skipbuddy")); err != nil {
		return err
	}
	if err := writePlist(filepath.Join(userHome, "Library/Preferences/com.apple.SetupAssistant.plist"), map[string]any{
		"DidSeeCloudSetup":              true,
		"DidSeeSiriSetup":               true,
		"DidSeePrivacy":                 true,
		"DidSeeTouchIDSetup":            true,
		"DidSeeTrueTonePrivacy":         true,
		"DidSeeActivationLock":          true,
		"DidSeeAppearanceSetup":         true,
		"DidSeeScreenTime":              true,
		"LastSeenCloudProductVersion":   "27.2.1",
		"LastSeenBuddyBuildVersion":     "26B131",
	}); err != nil {
		return err
	}
	_ = filepath.WalkDir(userHome, func(p string, d os.DirEntry, err error) error {
		if err == nil {
			setOwnerXattr(p, 501, 20)
		}
		return nil
	})

	if err := touch(filepath.Join(dataRoot, "private/var/db/.AppleSetupDone")); err != nil {
		return err
	}

	// 5. Seed dslocal admin account ("idroid", uid 501, gid 20) and auto-login settings.
	if err := seedMacOSAdminUser(dataRoot); err != nil {
		return err
	}
	if err := writePlist(filepath.Join(dataRoot, "Library/Preferences/com.apple.loginwindow.plist"), map[string]any{
		"autoLoginUser":                 "idroid",
		"DisableScreenLock":             true,
		"DisableScreenLockImmediate":    true,
		"TALLogoutSavesState":           false,
		"LoginwindowLaunchesRelaunchApps": false,
	}); err != nil {
		return err
	}
	screenSaverPrefs := map[string]any{
		"askForPassword":      0,
		"askForPasswordDelay": 0,
		"idleTime":            0,
	}
	if err := writePlist(filepath.Join(dataRoot, "Library/Preferences/com.apple.screensaver.plist"), screenSaverPrefs); err != nil {
		return err
	}
	userSS := filepath.Join(userHome, "Library/Preferences/com.apple.screensaver.plist")
	if err := writePlist(userSS, screenSaverPrefs); err != nil {
		return err
	}
	setOwnerXattr(userSS, 501, 20)
	// Composite the pointer cursor into the main framebuffer layer instead of a separate
	// IOMFB hardware cursor overlay plane (which IOMobileFramebufferShim does not scan out).
	// QuartzCore reads CAUseSWCursor via CFPreferencesGetAppBooleanValue(CurrentApplication)
	// in WindowServer (bundle id com.apple.WindowServer) with fallback to .GlobalPreferences.
	for _, prefRel := range []string{
		"Library/Preferences/com.apple.WindowServer.plist",
		"Library/Preferences/.GlobalPreferences.plist",
	} {
		prefPath := filepath.Join(dataRoot, prefRel)
		doc := map[string]any{}
		if raw, err := os.ReadFile(prefPath); err == nil {
			_, _ = plist.Unmarshal(raw, &doc)
			if doc == nil {
				doc = map[string]any{}
			}
		}
		doc["CAUseSWCursor"] = true
		if err := writePlist(prefPath, doc); err != nil {
			return err
		}
		_ = os.Chmod(prefPath, 0o644)
	}
	kcPath := filepath.Join(dataRoot, "private/etc/kcpassword")
	if err := os.WriteFile(kcPath, encodeKCPassword("idroid"), 0o600); err != nil {
		return err
	}
	setModeXattr(kcPath, 0o600)

	// 6. Timezone link (UTC default).
	for _, zlink := range []string{"private/var/db/timezone/localtime", "private/etc/localtime"} {
		dst := filepath.Join(dataRoot, zlink)
		os.Remove(dst)
		_ = os.Symlink("/usr/share/zoneinfo/UTC", dst)
	}

	// 7. Prune launchd.plist and write disabled.plist for headless macOS Gate 2 boot.
	if err := pruneMacOSLaunchdCache(root); err != nil {
		return err
	}
	return writeMacOSDisabledDaemons(filepath.Join(dataRoot, "private/var/db/com.apple.xpc.launchd"))
}

const (
	macOSAdminName = "idroid"
	macOSAdminUUID = "D1D2D3D4-1111-2222-3333-444455550501"
)

func encodeKCPassword(pw string) []byte {
	key := []byte{0x7D, 0x89, 0x52, 0x23, 0xD2, 0xBC, 0xDD, 0xEA, 0xA3, 0xB9, 0x1F}
	n := ((len(pw) + 1 + 11) / 12) * 12
	if n < 12 {
		n = 12
	}
	buf := make([]byte, n)
	copy(buf, []byte(pw))
	for i := range buf {
		buf[i] ^= key[i%len(key)]
	}
	return buf
}

func seedMacOSAdminUser(dataRoot string) error {
	dslocal := filepath.Join(dataRoot, "private/var/db/dslocal/nodes/Default")
	userPath := filepath.Join(dslocal, "users", macOSAdminName+".plist")
	if _, err := os.Lstat(userPath); os.IsNotExist(err) {
		salt := []byte{
			0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88,
			0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x01,
			0x23, 0x45, 0x67, 0x89, 0xab, 0xcd, 0xef, 0x10,
			0x32, 0x54, 0x76, 0x98, 0xba, 0xdc, 0xfe, 0x05,
		}
		const iters = 35000
		entropy := pbkdf2.Key([]byte("idroid"), salt, iters, 128, sha512.New)
		shadowBlob, err := plist.Marshal(map[string]any{
			"SALTED-SHA512-PBKDF2": map[string]any{
				"entropy":    entropy,
				"iterations": iters,
				"salt":       salt,
			},
		}, plist.BinaryFormat)
		if err != nil {
			return err
		}
		userDoc := map[string]any{
			"name":                     []any{macOSAdminName},
			"realname":                 []any{"iDroid User"},
			"uid":                      []any{"501"},
			"gid":                      []any{"20"},
			"home":                     []any{"/Users/" + macOSAdminName},
			"shell":                    []any{"/bin/zsh"},
			"generateduid":             []any{macOSAdminUUID},
			"passwd":                   []any{"********"},
			"authentication_authority": []any{";ShadowHash;HASHLIST:<SALTED-SHA512-PBKDF2>"},
			"ShadowHashData":           []any{shadowBlob},
		}
		if err := writePlist(userPath, userDoc); err != nil {
			return err
		}
		_ = os.Chmod(userPath, 0o600)
		setModeXattr(userPath, 0o600)
	}

	for _, grp := range []string{"admin", "staff"} {
		grpPath := filepath.Join(dslocal, "groups", grp+".plist")
		raw, err := os.ReadFile(grpPath)
		if err != nil {
			continue
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil || doc == nil {
			continue
		}
		changed := appendUniqueString(&doc, "users", macOSAdminName)
		changed = appendUniqueString(&doc, "groupmembers", macOSAdminUUID) || changed
		if changed {
			if err := writePlist(grpPath, doc); err != nil {
				return err
			}
			_ = os.Chmod(grpPath, 0o600)
			setModeXattr(grpPath, 0o600)
		}
	}
	return nil
}

func appendUniqueString(doc *map[string]any, key, val string) bool {
	arr, _ := (*doc)[key].([]any)
	for _, item := range arr {
		if s, ok := item.(string); ok && s == val {
			return false
		}
	}
	(*doc)[key] = append(arr, val)
	return true
}

// Core macOS daemons and Aqua agents that keep their original RunAtLoad/KeepAlive attributes.
var macOSLaunchdCoreKeepLabels = map[string]bool{
	"com.apple.opendirectoryd":                true,
	"com.apple.notifyd":                       true,
	"com.apple.syslogd":                       true,
	"com.apple.logd":                          true,
	"com.apple.cfprefsd.xpc.daemon":           true,
	"com.apple.cfprefsd.xpc.agent":            true,
	"com.apple.distnoted.xpc.daemon":          true,
	"com.apple.distnoted.xpc.agent":           true,
	"com.apple.bsd.dirhelper":                 true,
	"com.apple.configd":                       true,
	"com.apple.diskarbitrationd":              true,
	"com.apple.fseventsd":                     true,
	"com.apple.securityd":                     true,
	"com.apple.trustd":                        true,
	"com.apple.UserEventAgent-System":         true,
	"com.apple.WindowServer":                  true,
	"com.apple.logind":                        true,
	"com.apple.loginwindow":                   true,
	"com.apple.coreservices.launchservicesd":  true,
	"com.apple.coreservicesd":                 true,
	"com.apple.Dock.agent":                    true,
	"com.apple.Finder":                        true,
	"com.apple.SystemUIServer.agent":          true,
	"com.apple.WindowManager.agent":           true,
	"com.apple.controlcenter":                 true,
	"com.apple.MenuBarAgent":                  true,
	"com.apple.wallpaper.agent":               true,
	"com.apple.pboard":                        true,
	"com.apple.pbs":                           true,
	"com.apple.xtyped":                        true,
	"com.apple.tccd":                          true,
	"com.apple.tccd.system":                   true,
	"com.apple.UserEventAgent-Aqua":           true,
	"com.apple.talagent":                      true,
	"com.apple.notificationcenterui.agent":    true,
	"com.apple.iconservices.iconservicesagent": true,
	"com.apple.coreservices.sharedfilelistd":  true,
	"com.apple.colorsync.useragent":           true,
	"com.apple.systemsettingsagent":           true,
	"com.apple.ContextStoreAgent":             true,
	"com.apple.backgroundtaskmanagement.agent": true,
	"com.apple.pluginkit.pkd":                 true,
}

// Daemons disabled for macOS boot on Android/Linux (hardware drivers, SEP/cryptex/watchdog,
// telemetry, and companion services absent on Android/Linux).
var macOSLaunchdDisabledLabels = []string{
	// Non-essential GUI helpers kept disabled during Aqua bring-up.
	"com.apple.Spotlight",
	"com.apple.InstallerProgress",
	"com.apple.storagekitd",
	"com.apple.Siri.agent",
	"com.apple.liveactivitiesd",
	"com.apple.chronod",

	// Absent hardware / SEP / firmware / watchdog / exclaves daemons.
	"com.apple.watchdogd",
	"com.apple.DumpPanic",
	"com.apple.DumpPanic.Accessory",
	"com.apple.DumpPanicRecoveryOS",
	"com.apple.DumpGPURestart",
	"com.apple.ReportGPURestart",
	"com.apple.iomfb_bics_daemon",
	"com.apple.iomfb_fdr_loader",
	"com.apple.corebrightnessd",
	"com.apple.centaurid",
	"com.apple.corerepaird",
	"com.apple.coreduetd",
	"com.apple.dasd",
	"com.apple.racoon",
	"com.apple.XProtect.daemon.scan",
	"com.apple.XProtect.daemon.scan.startup",
	"org.cups.cupsd",
	"org.cups.cups-lpd",
	"com.apple.msrpc.wkssvc",
	"com.apple.msrpc.netlogon",
	"com.apple.msrpc.srvsvc",
	"com.apple.msrpc.echosvc",
	"com.apple.msrpc.lsarpc",
	"com.apple.msrpc.mdssvc",
	"com.apple.alwaysonexclavesd",
	"com.apple.xartstorageremoted",
	"com.apple.AppleCredentialManagerDaemon",
	"com.apple.mobile.keybagd",
	"com.apple.security.cryptexd",
	"com.apple.MobileFileIntegrity",
	"com.apple.sandboxd",
	"com.apple.thermalmonitord",
	"com.apple.thermaltrap",
	"com.apple.powerd",
	"com.apple.powerd.swd",
	"com.apple.peakpowermanagerd",
	"com.apple.PerfPowerServices",
	"com.apple.PerfPowerServicesExtended",
	"com.apple.bluetoothd",
	"com.apple.BTServer.le",
	"com.apple.BTServer.cloudpairing",
	"com.apple.airportd",
	"com.apple.wifiFirmwareLoader",
	"com.apple.accessoryupdaterd",
	"com.apple.KernelEventAgent",
	"com.apple.CSCSupportd",
	"com.apple.IFCStart",
	"com.apple.ExpansionSlotNotification",
	"com.apple.MemorySlotNotification",
	"com.apple.scsid",
	"com.apple.avbdeviced",
	"com.apple.alf",
	"com.apple.pfctl",
	"com.apple.autofsd",
	"com.apple.nfsd",
	"com.apple.nfsconf",
	"com.apple.rpcbind",
	"com.apple.auditd",
	"com.apple.remoted",
	"com.apple.usbmuxd",
	"com.apple.xsan",

	// Heavy background / iCloud / Siri / software update / Spotlight indexers.
	"com.apple.metadata.mds",
	"com.apple.mobile.softwareupdated",
	"com.apple.mobile.usermanagerd",
	"com.apple.mobileassetd",
	"com.apple.mobilerepaird",
	"com.apple.appstored",
	"com.apple.apsd",
	"com.apple.CommCenter",
	"com.apple.nearbyd",
	"com.apple.replicatord",
	"com.apple.revisiond",
	"com.apple.security.xprotectd",
	"com.apple.systemstats.analysis",
	"com.apple.timed",
	"com.apple.clocksyncd",
	"com.apple.sntpd",
	"com.apple.warmd",
	"com.apple.vsdbutil",
	"com.apple.postupgraded",
	"com.apple.mdmclient.daemon.runatboot",
	"com.apple.dmd",
	"com.apple.locationd",
	"com.apple.icloud.findmydevice.findmydevice-user-agent",
	"com.apple.ManagedClient.startup",
	"com.apple.UpdateSettings",
	"com.apple.appleseed.seedusaged.postinstall",
	"com.apple.appplaceholdersyncd",
	"com.apple.amsaccountsd",
	"com.apple.askpermissiond",
	"com.apple.parentalcontrols.check",
	"com.apple.routined",
	"com.apple.sharingd",
	"com.apple.universalaccessd",
	"com.apple.usernoted",
	"com.apple.security.FDERecoveryAgent",
	"com.apple.smb.preferences",
	"com.apple.postfix.master",
	"com.apple.postfix.newaliases",
	"com.apple.vix.cron",

	// Heavy Apple Intelligence / Siri / iCloud / ScreenTime / Analytics / Telemetry / Backup
	// agents that burn multiple GB of RAM and CPU without Apple cloud/hardware backing.
	"com.apple.sysextd",
	"com.apple.analyticsd",
	"com.apple.analyticsagent",
	"com.apple.audioanalyticsd",
	"com.apple.audiomxd",
	// macOS has no CoreAudio HAL backend yet; coreaudiod deadlocks connecting to its own
	// com.apple.audio.audiohald service, which hangs com.apple.WebKit.GPU until Safari
	// terminates all WebContent processes.
	"com.apple.audio.coreaudiod",
	"com.apple.audio.systemsoundserverd",
	"com.apple.usbaudiod",
	"com.apple.bluetoothaudiod",
	"com.apple.ecosystemanalyticsd",
	"com.apple.geoanalyticsd",
	"com.apple.inputanalyticsd",
	"com.apple.wifianalyticsd",
	"com.apple.osanalytics.osanalyticshelper",
	"com.apple.SubmitDiagInfo",
	"com.apple.spindump",
	"com.apple.spindump_agent",
	"com.apple.metadata.mds.spindump",
	"com.apple.Siri.agent",
	"com.apple.SiriTTSTrainingAgent",
	"com.apple.assistantd",
	"com.apple.assistant_cdmd",
	"com.apple.assistant_service",
	"com.apple.siriactionsd",
	"com.apple.siriappintentsd",
	"com.apple.siriinferenced",
	"com.apple.siriknowledged",
	"com.apple.sirittsd",
	"com.apple.intelligencecontextd",
	"com.apple.intelligenceflowd",
	"com.apple.intelligenceplatformd",
	"com.apple.intelligencetasksd",
	"com.apple.intelligentroutingd",
	"com.apple.generativeexperiencesd",
	"com.apple.GenerativeFunctions.agentstored",
	"com.apple.modelcatalogd",
	"com.apple.ModelCatalogAgent",
	"com.apple.textunderstandingd",
	"com.apple.visualintelligenced",
	"com.apple.callintelligenced",
	"com.apple.ScreenTimeAgent",
	"com.apple.ScreenTimeSettingsAgent",
	"com.apple.UsageTrackingAgent",
	"com.apple.knowledge-agent",
	"com.apple.knowledgeconstructiond",
	"com.apple.spotlightknowledged",
	"com.apple.spotlightknowledged.importer",
	"com.apple.spotlightknowledged.updater",
	"com.apple.suggestd",
	"com.apple.parsecd",
	"com.apple.parsec-fbf",
	"com.apple.triald",
	"com.apple.triald.system",
	"com.apple.softwareupdated",
	"com.apple.SoftwareUpdateNotificationManager",
	"com.apple.cloudd",
	"com.apple.bird",
	"com.apple.photolibraryd",
	"com.apple.itunescloudd",
	"com.apple.amsengagementd",
	"com.apple.findmy.findmybeaconingd",
	"com.apple.findmy.findmylocateagent",
	"com.apple.findmymac",
	"com.apple.findmymacmessenger",
	"com.apple.icloud.findmydeviced",
	"com.apple.icloud.findmydeviced.findmydevice-user-agent",
	"com.apple.icloud.searchpartyd",
	"com.apple.icloud.searchpartyuseragent",
	"com.apple.rapportd",
	"com.apple.rapportd-user",
	"com.apple.RapportUIAgent",
	"com.apple.replayd",
	"com.apple.imagent",
	"com.apple.backupd",
	"com.apple.backupd-helper",
	"com.apple.SecureBackupDaemon",
}

func macOSJobProgram(job map[string]any) string {
	if p, ok := job["Program"].(string); ok && p != "" {
		return p
	}
	if args, ok := job["ProgramArguments"].([]any); ok && len(args) > 0 {
		if p, ok := args[0].(string); ok && p != "" {
			return p
		}
	}
	return ""
}

func macOSProgramExists(root, prog string) bool {
	if prog == "" {
		return true
	}
	rel := strings.TrimPrefix(prog, "/")
	if _, err := os.Lstat(filepath.Join(root, rel)); err == nil {
		return true
	}
	if _, err := os.Lstat(filepath.Join(root, "System/Volumes/Data", rel)); err == nil {
		return true
	}
	return false
}

func macOSHasDNSBridge(root string) bool {
	_, err := os.Stat(filepath.Join(root, "usr/libexec/idroid-dns"))
	return err == nil
}

func macOSDNSJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.dns",
		"ProgramArguments": []any{"/usr/libexec/idroid-dns", "--uds", "/var/run/mDNSResponder"},
		"UserName":         "root",
		"RunAtLoad":        true,
		"KeepAlive":        true,
		"MachServices":     map[string]any{"com.apple.dnssd.service": true},
	}
}

func stripMDNSForBridge(job map[string]any) {
	if ms, ok := job["MachServices"].(map[string]any); ok {
		delete(ms, "com.apple.dnssd.service")
	}
	delete(job, "Sockets")
}

// pruneMacOSJob decides whether to keep a macOS LaunchDaemon job and strips boot-storm
// triggers from non-core jobs. Returning false drops the job completely so launchd does
// not publish black-hole MachServices ports for disabled or absent daemons.
func pruneMacOSJob(job map[string]any, disabled map[string]bool, root string, checkBins bool) bool {
	label, _ := job["Label"].(string)
	if strings.HasPrefix(label, "dev.idroid.") {
		return true
	}
	if disabled[label] {
		return false
	}
	if checkBins && !macOSProgramExists(root, macOSJobProgram(job)) {
		return false
	}
	if label == "com.apple.mDNSResponder.reloaded" && macOSHasDNSBridge(root) {
		stripMDNSForBridge(job)
	}
	if macOSLaunchdCoreKeepLabels[label] {
		if label == "com.apple.UserEventAgent-System" {
			// Keep the com.apple.notifyd.matching LaunchEvents stream registered so
			// notifyd's XPC stream check-in succeeds instead of returning ESRCH.
			le, _ := job["LaunchEvents"].(map[string]any)
			if le == nil {
				le = map[string]any{}
			}
			if _, has := le["com.apple.notifyd.matching"]; !has {
				le["com.apple.notifyd.matching"] = map[string]any{
					"dev.idroid.keepstream": map[string]any{
						"Notification": "dev.idroid.noop",
					},
				}
			}
			job["LaunchEvents"] = le
		}
		return true
	}
	// Non-core services stay registered on demand via MachServices without boot storms.
	delete(job, "RunAtLoad")
	delete(job, "KeepAlive")
	delete(job, "LaunchEvents")
	return true
}

func pruneMacOSLaunchdCache(root string) error {
	xpcDir := filepath.Join(root, "System/Library/xpc")
	cachePath := filepath.Join(xpcDir, "launchd.plist")
	origPath := filepath.Join(xpcDir, "launchd.plist.orig")
	stampPath := filepath.Join(xpcDir, ".idroid-pruned")

	if _, err := os.Stat(cachePath); os.IsNotExist(err) {
		return nil
	}
	if _, err := os.Stat(origPath); err == nil {
		if b, err := os.ReadFile(stampPath); err == nil && string(b) == macOSLaunchdPruneVersion {
			return nil
		}
	} else if os.IsNotExist(err) {
		origBytes, err := os.ReadFile(cachePath)
		if err != nil {
			return fmt.Errorf("read launchd.plist: %w", err)
		}
		tmp := origPath + ".tmp"
		if err := os.WriteFile(tmp, origBytes, 0o644); err != nil {
			return err
		}
		if err := os.Rename(tmp, origPath); err != nil {
			os.Remove(tmp)
			return err
		}
	} else {
		return err
	}

	disabled := make(map[string]bool, len(macOSLaunchdDisabledLabels))
	for _, l := range macOSLaunchdDisabledLabels {
		disabled[l] = true
	}
	_, errLaunchd := os.Lstat(filepath.Join(root, "sbin/launchd"))
	checkBins := errLaunchd == nil

	raw, err := os.ReadFile(origPath)
	if err != nil {
		return fmt.Errorf("read launchd.plist.orig: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}
	if lds, ok := doc["LaunchDaemons"].(map[string]any); ok {
		for key, rawJob := range lds {
			job, ok := rawJob.(map[string]any)
			if !ok {
				continue
			}
			if !pruneMacOSJob(job, disabled, root, checkBins) {
				delete(lds, key)
			}
		}
		if macOSHasDNSBridge(root) {
			lds[dnsJobKey] = macOSDNSJob()
		} else {
			delete(lds, dnsJobKey)
		}
	}

	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return err
	}
	tmp := cachePath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmp, cachePath); err != nil {
		os.Remove(tmp)
		return err
	}

	// macOS launchd also scans /System/Library/LaunchDaemons/*.plist and
	// /System/Library/LaunchAgents/*.plist directly on disk. Back up originals once and prune
	// disabled or absent-binary jobs so launchd does not publish black-hole MachServices ports.
	// Non-core LaunchAgents also have RunAtLoad/KeepAlive stripped so all ~450 system agents
	// remain registered on demand via MachServices without causing a login boot storm.
	if err := pruneMacOSLaunchDir(root, "System/Library/LaunchDaemons", disabled, checkBins, false); err != nil {
		return err
	}
	dnsPlist := filepath.Join(root, "System/Library/LaunchDaemons/dev.idroid.dns.plist")
	if macOSHasDNSBridge(root) {
		if err := writePlist(dnsPlist, macOSDNSJob()); err != nil {
			return err
		}
	} else {
		_ = os.Remove(dnsPlist)
	}
	if err := pruneMacOSLaunchDir(root, "System/Library/LaunchAgents", disabled, checkBins, false); err != nil {
		return err
	}
	return os.WriteFile(stampPath, []byte(macOSLaunchdPruneVersion), 0o644)
}

func pruneMacOSLaunchDir(root, relDir string, disabled map[string]bool, checkBins, keepTriggers bool) error {
	ldDir := filepath.Join(root, relDir)
	origDir := ldDir + ".orig"
	if _, err := os.Stat(ldDir); os.IsNotExist(err) {
		return nil
	}
	if _, err := os.Stat(origDir); os.IsNotExist(err) {
		if err := os.MkdirAll(origDir, 0o755); err != nil {
			return err
		}
		entries, err := os.ReadDir(ldDir)
		if err != nil {
			return err
		}
		for _, e := range entries {
			if e.IsDir() || !strings.HasSuffix(e.Name(), ".plist") || strings.HasPrefix(e.Name(), "dev.idroid.") {
				continue
			}
			b, err := os.ReadFile(filepath.Join(ldDir, e.Name()))
			if err != nil {
				if os.IsNotExist(err) {
					// Dangling symlink into an unextracted bundle: drop from active dir.
					_ = os.Remove(filepath.Join(ldDir, e.Name()))
					continue
				}
				return err
			}
			if err := os.WriteFile(filepath.Join(origDir, e.Name()), b, 0o644); err != nil {
				return err
			}
		}
	}
	entries, err := os.ReadDir(origDir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		name := e.Name()
		if e.IsDir() || !strings.HasSuffix(name, ".plist") {
			continue
		}
		dst := filepath.Join(ldDir, name)
		raw, err := os.ReadFile(filepath.Join(origDir, name))
		if err != nil {
			return err
		}
		if strings.HasPrefix(name, "com.apple.jetsamproperties") {
			if err := os.WriteFile(dst, raw, 0o644); err != nil {
				return err
			}
			continue
		}
		var job map[string]any
		if _, err := plist.Unmarshal(raw, &job); err != nil || job == nil {
			continue
		}
		if keepTriggers {
			label, _ := job["Label"].(string)
			if disabled[label] || (checkBins && !macOSProgramExists(root, macOSJobProgram(job))) {
				_ = os.Remove(dst)
				continue
			}
			if err := os.WriteFile(dst, raw, 0o644); err != nil {
				return err
			}
			continue
		}
		if !pruneMacOSJob(job, disabled, root, checkBins) {
			_ = os.Remove(dst)
			continue
		}
		out, err := plist.Marshal(job, plist.BinaryFormat)
		if err != nil {
			return err
		}
		if err := os.WriteFile(dst, out, 0o644); err != nil {
			return err
		}
	}
	return nil
}

func writeMacOSDisabledDaemons(dir string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	path := filepath.Join(dir, "disabled.plist")
	disabled := map[string]any{}
	if b, err := os.ReadFile(path); err == nil {
		if _, err := plist.Unmarshal(b, &disabled); err != nil || disabled == nil {
			disabled = map[string]any{}
		}
	}
	for label := range macOSLaunchdCoreKeepLabels {
		delete(disabled, label)
	}
	for _, label := range macOSLaunchdDisabledLabels {
		disabled[label] = true
	}
	b, err := plist.MarshalIndent(disabled, plist.XMLFormat, "\t")
	if err != nil {
		return err
	}
	if err := os.WriteFile(path, b, 0o644); err != nil {
		return err
	}
	return touch(filepath.Join(dir, "disabled.migrated"))
}
