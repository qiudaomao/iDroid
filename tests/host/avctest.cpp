// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of VideoToolbox bridge helpers (kernel/avc.h): reply admission bitmask
// validation, device node codec lookup, macOS client allowlist, service classification,
// and target table invariants.
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>

#include "../../kernel/avc.h"

using namespace idroid::avc;

namespace {

int g_failures = 0;

void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++g_failures;
  } else {
    printf("ok %s\n", what);
  }
}

void test_admitted() {
  check(admitted(0x80 | kAvc, kAvc), "admits AVC reply");
  check(admitted(0x80 | kHevc, kHevc), "admits HEVC reply");
  check(admitted(0x80 | kVp9, kVp9), "admits VP9 reply");
  check(admitted(0x80 | kAv1, kAv1), "admits AV1 reply");
  check(admitted(0x80 | kAvc | kHevc | kAerial | kSurfaces, kAvc),
        "admits reply with additional supported codecs, aerial, and surfaces");

  // Reject old unqualified ack (1) and replies missing 0x80 marker.
  check(!admitted(1, kAvc), "rejects legacy unqualified ack (1)");
  check(!admitted(kAvc, kAvc), "rejects reply without 0x80 flag");
  check(!admitted(0x80, kAvc), "rejects reply missing requested codec bit");
  check(!admitted(0x80 | kAvc, kHevc), "rejects reply with wrong codec bit");

  // Bit 5 (0x20) is the unfenced surface protocol and must be rejected.
  check(!admitted(0x80 | kAvc | 0x20, kAvc), "rejects unfenced surface bit (0x20)");

  // Non-video bits are not valid standalone codec requests.
  check(!admitted(0x80 | kAerial, kAerial), "rejects non-video codec kAerial");
  check(!admitted(0x80 | kSurfaces, kSurfaces), "rejects non-video codec kSurfaces");
  check(!admitted(0x80 | kVideo, 0), "rejects zero codec mask");
}

void test_device_codec() {
  check(device_codec("/dev/idroid-avc") == kAvc, "maps /dev/idroid-avc -> kAvc");
  check(device_codec("/dev/idroid-hevc") == kHevc, "maps /dev/idroid-hevc -> kHevc");
  check(device_codec("/dev/idroid-vp9") == kVp9, "maps /dev/idroid-vp9 -> kVp9");
  check(device_codec("/dev/idroid-av1") == kAv1, "maps /dev/idroid-av1 -> kAv1");
  check(device_codec("/dev/idroid-avc2") == 0, "rejects unknown device suffix");
  check(device_codec("/dev/null") == 0, "rejects unrelated device");
}

void test_mac_codecs_and_is_service() {
  check(mac_codecs(nullptr) == 0, "mac_codecs(nullptr) == 0");
  check(mac_codecs(kMacAerial) == kHevc, "WallpaperAerialsExtension gets HEVC only");
  check(mac_codecs("/System/Volumes/Preboot/Cryptexes/OS/System/Library/Frameworks/"
                   "WebKit.framework/Versions/A/XPCServices/com.apple.WebKit.GPU.xpc/"
                   "Contents/MacOS/com.apple.WebKit.GPU") == kVideo,
        "WebKit.GPU gets full video set");
  check(mac_codecs("/System/Applications/QuickTime Player.app/Contents/MacOS/QuickTime Player") == kVideo,
        "QuickTime Player gets full video set");
  check(mac_codecs("/System/Applications/Photos.app/Contents/MacOS/Photos") == kVideo,
        "Photos gets full video set");
  check(mac_codecs("/System/Library/Frameworks/QuickLookUI.framework/Versions/A/XPCServices/"
                   "QuickLookUIService.xpc/Contents/MacOS/QuickLookUIService") == kVideo,
        "QuickLookUIService gets full video set");
  check(mac_codecs("/usr/bin/true") == 0, "unrelated binary gets 0");

  check(ios_client(kService), "ios_client accepts videocodecd");
  check(ios_client("/private/var/containers/Bundle/Application/UUID/YouTube.app/YouTube"),
        "ios_client accepts container app");
  check(ios_client("/System/Library/Frameworks/WebKit.framework/XPCServices/com.apple.WebKit.GPU.xpc/"
                   "com.apple.WebKit.GPU"),
        "ios_client accepts WebKit.framework");
  check(!ios_client("/usr/libexec/notifyd"), "ios_client rejects notifyd");
  check(!ios_client("/System/Applications/Finder.app/Contents/MacOS/Finder"), "ios_client rejects Finder");
  check(!ios_client(nullptr), "ios_client rejects nullptr");

  check(is_service(kService), "videocodecd is a service");
  check(is_service("/private/var/containers/Bundle/Application/UUID/YouTube.app/YouTube"),
        "container app is a service");
  check(is_service("/System/Library/Frameworks/WebKit.framework/XPCServices/com.apple.WebKit.GPU.xpc/"
                   "com.apple.WebKit.GPU"),
        "WebKit.framework is a service");
  check(is_service(kMacAerial), "WallpaperAerialsExtension is a service");
  check(is_service("/System/Applications/Photos.app/Contents/MacOS/Photos"), "Photos is a service");
  check(!is_service(nullptr), "nullptr is not a service");
  check(!is_service("/usr/libexec/notifyd"), "notifyd is not a service");
  check(!is_service("/System/Applications/Finder.app/Contents/MacOS/Finder"), "Finder is not a service");
}

void test_targets() {
  check(sizeof(kTargets) / sizeof(kTargets[0]) == 4,
        "four built-in targets (iPhone, iPad Pro, tvOS and macOS)");
  check(!kTargets[0].mac && !kTargets[1].mac && !kTargets[2].mac && kTargets[3].mac,
        "targets 0..2 are iOS/iPadOS/tvOS, target 3 is macOS");
  check(kTargets[0].surfaces && kTargets[1].surfaces && kTargets[2].surfaces && kTargets[3].surfaces,
        "all targets enable direct surface writes");
  for (int i = 0; i < 4; ++i)
    for (int j = i + 1; j < 4; ++j)
      check(kTargets[i].cache_fingerprint != kTargets[j].cache_fingerprint,
            "target fingerprints are distinct");
  for (int i = 0; i < 3; ++i)
    check(kTargets[i].factory != 0 && kTargets[i].hevc_factory != 0 && kTargets[i].create_session == 0,
          "iOS/iPadOS/tvOS target provides built-in factories and no macOS hook");
  check(kTargets[3].factory == 0 && kTargets[3].hevc_factory == 0 && kTargets[3].create_session != 0,
        "macOS target provides create_session hook");
}

void test_full_range_negotiation() {
  check(header_magic(kHevc, false, false, true) == (0x49485631u | kFullRangeFlag),
        "HEVC full-range sets bit 23");
  check(header_magic(kHevc, false, true, true) == (0x49485631u | 0x80000000u | kFullRangeFlag),
        "HEVC full-range combines with surfaces bit");
  check(header_magic(kHevc, true, false, true) == 0x49485632u,
        "Aerial HEVC never sets full-range flag");
  check(header_magic(kAvc, false, false, true) == 0x49415631u,
        "AVC never sets full-range flag");
  check(header_magic(kVp9, false, false, true) == 0x49565039u,
        "VP9 never sets full-range flag");
  check(header_magic(kAv1, false, false, true) == 0x49414f31u,
        "AV1 never sets full-range flag");
  check(valid_status(kHevc, true, 1) && valid_status(kHevc, true, 11),
        "HEVC full-range accepts status 1 and 11");
  check(!valid_status(kHevc, false, 1) && !valid_status(kHevc, false, 11),
        "HEVC without probe rejects status 1 and 11");
  check(!valid_status(kAvc, true, 1) && !valid_status(kAvc, true, 10) && !valid_status(kAvc, true, 11),
        "AVC rejects status 1, 10, 11");
  check(pixel_format_for_status(0) == k420v && pixel_format_for_status(1) == k420f &&
            pixel_format_for_status(10) == kX420 && pixel_format_for_status(11) == kXf20,
        "status maps to expected CVPixelBuffer fourcc");
}

}  // namespace

int main() {
  test_admitted();
  test_device_codec();
  test_mac_codecs_and_is_service();
  test_targets();
  test_full_range_negotiation();
  if (g_failures) {
    fprintf(stderr, "%d failure(s)\n", g_failures);
    return 1;
  }
  puts("all avc tests passed");
  return 0;
}
