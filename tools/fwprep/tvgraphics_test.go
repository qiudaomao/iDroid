// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"crypto/sha256"
	"debug/macho"
	"encoding/binary"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

// signedMachO is a Mach-O of two pages for the platform, with an ad hoc signature.
func signedMachO(platform uint32, info []byte) []byte {
	const page = 4096
	le, be := binary.LittleEndian, binary.BigEndian
	b := make([]byte, 2*page)
	for i, v := range []uint32{macho.Magic64, uint32(macho.CpuArm64), 2, uint32(macho.TypeBundle), 2, 40, 0, 0,
		lcBuildVersion, 24, platform, 27 << 16, 27 << 16, 0,
		lcCodeSignature, 16, 2 * page, 12 + 2*8 + 44 + 4*32 + 8} {
		le.PutUint32(b[4*i:], v)
	}
	cd := make([]byte, 44+4*32) // two special slots, then two pages
	for at, v := range map[int]uint32{0: csCodeDirectory, 4: uint32(len(cd)), 8: 0x20100, 16: 44 + 2*32, 24: 2, 28: 2, 32: 2 * page} {
		be.PutUint32(cd[at:], v)
	}
	cd[36], cd[37], cd[39] = 32, 2, 12
	h := sha256.Sum256(info)
	copy(cd[44+32:], h[:])
	for n := range 2 {
		h = sha256.Sum256(b[n*page : (n+1)*page])
		copy(cd[44+(2+n)*32:], h[:])
	}
	cms := uint32(28 + len(cd)) // as codesign ends an ad hoc signature: with an empty one
	for _, v := range []uint32{csSuperBlob, cms + 8, 2, 0, 28, 0x10000, cms} {
		b = be.AppendUint32(b, v)
	}
	b = append(b, cd...)
	return be.AppendUint32(be.AppendUint32(b, 0xfade0b01), 8)
}

func TestTVGraphics(t *testing.T) {
	watch, tv := []byte("<plist><string>WatchOS</string></plist>"), []byte("<plist><string>AppleTVOS</string></plist>")
	dir := t.TempDir()
	from, to := filepath.Join(dir, "watch.bundle"), filepath.Join(dir, "tv.bundle")
	write := func(path string, b []byte) {
		t.Helper()
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, b, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(filepath.Join(from, "Info.plist"), watch)
	write(filepath.Join(from, "wire-version-4"), nil)
	write(filepath.Join(from, "_CodeSignature/CodeResources"), []byte("seal"))
	write(filepath.Join(from, "reims-graphics"), signedMachO(platformWatchOS, watch))
	write(filepath.Join(to, "wire-version-3"), nil)
	mask := syscall.Umask(0o077) // the app's
	err := tvGraphics(from, to)
	syscall.Umask(mask)
	if err != nil {
		t.Fatal(err)
	}
	for name, mode := range map[string]os.FileMode{"": 0o755, "_CodeSignature": 0o755, "Info.plist": 0o644, "reims-graphics": 0o755} {
		if st, err := os.Stat(filepath.Join(to, name)); err != nil || st.Mode().Perm() != mode {
			t.Errorf("%q: %v, %v", name, st.Mode(), err)
		}
	}
	// As one built and signed for tvOS from the start.
	client := filepath.Join(to, "reims-graphics")
	if b, _ := os.ReadFile(client); !bytes.Equal(b, signedMachO(platformTVOS, tv)) {
		t.Error("the client is not the one signed for tvOS")
	}
	if b, _ := os.ReadFile(filepath.Join(to, "Info.plist")); !bytes.Equal(b, tv) {
		t.Errorf("Info.plist: %s", b)
	}
	if _, err := os.Stat(filepath.Join(to, "wire-version-3")); !os.IsNotExist(err) {
		t.Errorf("an old file stayed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(to, "wire-version-4")); err != nil {
		t.Error(err)
	}

	// Again: nothing is written.
	before, _ := os.Stat(client)
	if err := tvGraphics(from, to); err != nil {
		t.Fatal(err)
	}
	if after, _ := os.Stat(client); !os.SameFile(before, after) || !after.ModTime().Equal(before.ModTime()) {
		t.Error("the client was written again")
	}

	write(filepath.Join(from, "reims-graphics"), signedMachO(platformTVOS, watch))
	if err := tvGraphics(from, to); err == nil {
		t.Error("a client of another platform was taken")
	}
}

func TestTVBinary(t *testing.T) {
	dir := t.TempDir()
	from := filepath.Join(dir, "iDroidAudio.ios")
	to := filepath.Join(dir, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver/iDroidAudio")
	// Standalone Mach-O with 0 special slots (no Info.plist hash in CodeDirectory).
	makeBin := func(platform uint32) []byte {
		const page = 4096
		le, be := binary.LittleEndian, binary.BigEndian
		b := make([]byte, 2*page)
		for i, v := range []uint32{macho.Magic64, uint32(macho.CpuArm64), 2, uint32(macho.TypeBundle), 2, 40, 0, 0,
			lcBuildVersion, 24, platform, 27 << 16, 27 << 16, 0,
			lcCodeSignature, 16, 2 * page, 12 + 2*8 + 44 + 2*32 + 8} {
			le.PutUint32(b[4*i:], v)
		}
		cd := make([]byte, 44+2*32)
		for at, v := range map[int]uint32{0: csCodeDirectory, 4: uint32(len(cd)), 8: 0x20100, 16: 44, 24: 0, 28: 2, 32: 2 * page} {
			be.PutUint32(cd[at:], v)
		}
		cd[36], cd[37], cd[39] = 32, 2, 12
		for n := range 2 {
			h := sha256.Sum256(b[n*page : (n+1)*page])
			copy(cd[44+n*32:], h[:])
		}
		cms := uint32(28 + len(cd))
		for _, v := range []uint32{csSuperBlob, cms + 8, 2, 0, 28, 0x10000, cms} {
			b = be.AppendUint32(b, v)
		}
		b = append(b, cd...)
		return be.AppendUint32(be.AppendUint32(b, 0xfade0b01), 8)
	}
	if err := os.WriteFile(from, makeBin(platformIOS), 0o600); err != nil {
		t.Fatal(err)
	}
	mask := syscall.Umask(0o077)
	err := tvBinary(from, to)
	syscall.Umask(mask)
	if err != nil {
		t.Fatal(err)
	}
	if st, err := os.Stat(to); err != nil || st.Mode().Perm() != 0o755 {
		t.Errorf("mode = %v, %v", st.Mode(), err)
	}
	if b, _ := os.ReadFile(to); !bytes.Equal(b, makeBin(platformTVOS)) {
		t.Error("retargeted binary does not match tvOS-signed binary")
	}
	before, _ := os.Stat(to)
	if err := tvBinary(from, to); err != nil {
		t.Fatal(err)
	}
	if after, _ := os.Stat(to); !os.SameFile(before, after) || !after.ModTime().Equal(before.ModTime()) {
		t.Error("binary was rewritten when unchanged")
	}
	if err := os.WriteFile(from, makeBin(platformTVOS), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := tvBinary(from, to); err == nil {
		t.Error("non-iOS binary was accepted")
	}

	// Malformed CodeDirectory with hashOffset inside the 44-byte header must be rejected
	// without touching the existing target; a subsequent valid upgrade must replace it.
	badBin := makeBin(platformIOS)
	const sigOff = 2 * 4096
	const cdOff = sigOff + 28
	binary.BigEndian.PutUint32(badBin[cdOff+16:], 20) // hashes < 44
	if err := os.WriteFile(from, badBin, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := tvBinary(from, to); err == nil {
		t.Error("malformed hashOffset < 44 was accepted")
	}
	if b, _ := os.ReadFile(to); !bytes.Equal(b, makeBin(platformTVOS)) {
		t.Error("failed conversion modified existing target")
	}
	upgraded := makeBin(platformIOS)
	upgraded[4096] = 0x42
	h1 := sha256.Sum256(upgraded[4096 : 2*4096])
	copy(upgraded[cdOff+44+32:], h1[:])
	if err := os.WriteFile(from, upgraded, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := tvBinary(from, to); err != nil {
		t.Fatalf("retry after failed upgrade: %v", err)
	}
	if b, _ := os.ReadFile(to); len(b) <= 4096 || b[4096] != 0x42 {
		t.Error("retry did not install upgraded binary")
	}
}
