// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstdint>
#include <cstring>
#include <string_view>

namespace idroid::avc {
// Bit 5 was the unfenced surface protocol. Reject it on mixed-version boots.
inline constexpr unsigned kAvc = 1, kHevc = 2, kAerial = 4, kVp9 = 8, kAv1 = 16, kSurfaces = 64;
inline constexpr unsigned kVideo = kAvc | kHevc | kVp9 | kAv1;
inline constexpr uint32_t kFullRangeProbe = 0x49484630u;  // IHF0
inline constexpr uint32_t kFullRangeFlag = 0x00800000u;
inline constexpr uint32_t k420v = 0x34323076u, k420f = 0x34323066u;
inline constexpr uint32_t kX420 = 0x78343230u, kXf20 = 0x78663230u;
// Reject the old unqualified acknowledgement (1) on a mixed-version reattach.
constexpr bool admitted(uint8_t reply, unsigned codec) {
  return (codec & kVideo) && (reply & ~(kVideo | kAerial | kSurfaces)) == 0x80 &&
         (reply & codec) == codec;
}
constexpr uint32_t header_magic(unsigned codec, bool aerial, bool surfaces, bool full_range) {
  uint32_t magic = aerial ? 0x49485632u : codec == kHevc ? 0x49485631u : codec == kVp9 ? 0x49565039u
                   : codec == kAv1 ? 0x49414f31u : 0x49415631u;
  if (surfaces) magic |= 0x80000000u;
  if (codec == kHevc && !aerial && full_range) magic |= kFullRangeFlag;
  return magic;
}
constexpr bool valid_status(unsigned codec, bool full_range, uint32_t status) {
  if (status == 0) return true;
  if (status == 10) return codec != kAvc;
  if (status == 1 || status == 11) return codec == kHevc && full_range;
  return false;
}
constexpr uint32_t pixel_format_for_status(uint32_t status) {
  return status == 11 ? kXf20 : status == 10 ? kX420 : status == 1 ? k420f : k420v;
}
inline unsigned requested = 0;
inline std::atomic<unsigned> registered{0};
inline std::atomic<int> mac_reg_state{0};  // 0 = uninit, 1 = registering, 2 = done
inline std::atomic<bool> ios_avc_hooked{false};
inline std::atomic<bool> ios_hevc_hooked{false};
inline std::atomic<bool> ios_extra_hooked{false};
inline constexpr char kService[] = "/usr/libexec/videocodecd";
inline constexpr char kMacWebKitGpuSuffix[] =
    "/WebKit.framework/Versions/A/XPCServices/com.apple.WebKit.GPU.xpc/Contents/MacOS/com.apple.WebKit.GPU";
inline constexpr char kMacAerial[] =
    "/System/Library/ExtensionKit/Extensions/WallpaperAerialsExtension.appex/Contents/MacOS/WallpaperAerialsExtension";
inline constexpr char kDevice[] = "/dev/idroid-avc";
inline constexpr char kHevcDevice[] = "/dev/idroid-hevc";
inline constexpr char kVp9Device[] = "/dev/idroid-vp9";
inline constexpr char kAv1Device[] = "/dev/idroid-av1";

inline unsigned device_codec(const char* path) {
  if (!strcmp(path, kDevice)) return kAvc;
  if (!strcmp(path, kHevcDevice)) return kHevc;
  if (!strcmp(path, kVp9Device)) return kVp9;
  if (!strcmp(path, kAv1Device)) return kAv1;
  return 0;
}

// Private request on the decoder device. Translate a locked, contiguous
// pool buffer to a range of the GPU's surface RAM. No host pointer or
// file descriptor is returned to the guest.
struct VideoSurface {
  uint64_t y, uv;
  uint32_t id, luma;
};
inline constexpr uint32_t kVideoSurface = 0x80185601;  // _IOW('V', 1, VideoSurface)

inline unsigned mac_codecs(const char* exe) {
  if (!exe) return 0;
  std::string_view path(exe);
  if (path == kMacAerial) return kHevc;
  // VideoToolbox selects a factory in the client before it creates a
  // remote decoder. Keep the hook out of unrelated system processes.
  if (path.ends_with(kMacWebKitGpuSuffix) ||
      path == "/System/Applications/QuickTime Player.app/Contents/MacOS/QuickTime Player" ||
      path == "/System/Applications/Photos.app/Contents/MacOS/Photos" ||
      path == "/System/Library/Frameworks/QuickLookUI.framework/Versions/A/XPCServices/"
              "QuickLookUIService.xpc/Contents/MacOS/QuickLookUIService")
    return kVideo;
  return 0;
}

inline bool ios_client(const char* exe) {
  if (!exe) return false;
  std::string_view path(exe);
  return path == kService ||
         path.starts_with("/private/var/containers/Bundle/Application/") ||
         path.starts_with("/var/containers/Bundle/Application/") ||
         path.starts_with("/Applications/") ||
         path.starts_with("/System/Library/Frameworks/WebKit.framework/") ||
         path == "/usr/sbin/mediaserverd" || path == "/usr/libexec/mediaserverd" ||
         path.starts_with("/usr/local/bin/");
}

inline bool is_service(const char* exe) {
  return ios_client(exe) || mac_codecs(exe) != 0;
}

struct Target {
  bool mac;
  bool surfaces;
  uint64_t cache_fingerprint;  // FNV-1a of the release cache UUID
  uintptr_t registration;      // VTRegisterVideoDecoderWithInfo
  uintptr_t resolve;           // dlsym
  uintptr_t factory;           // iOS built-in avc1 factory (0 on macOS: bundle fallback)
  uintptr_t hevc_factory;      // iOS built-in hvc1 factory (0 on macOS: bundle fallback)
  uintptr_t create_session;    // macOS VTDecompressionSessionCreateWithOptions (0 on iOS)
  unsigned mac_codecs = 0;
  bool aerial = false;
  unsigned panel_width = 0, panel_height = 0;
};

// iPhone14,7 24B156, iPad16,3 24B156, AppleTV14,1 24K312 and MacBookAir10,1 26B131.
// VTRegisterVideoDecoderWithInfo, VTDecompressionSessionCreateWithOptions and dlsym
// are guest exports. Never assume the same entry points or decoder ABI on another
// release or device.
inline constexpr Target kTargets[] = {
    {false, true, 0x8f9fb4f80a791a26ull, 0x18e93db08, 0x18046058c, 0x245fc5234, 0x246181c98, 0},
    {false, true, 0xc3e4a636962a9426ull, 0x18e93db08, 0x18046058c, 0x245d70234, 0x245f2cc98, 0},
    {false, true, 0xac809657bd52b3bbull, 0x1c41abb08, 0x18045f9d8, 0x246a09b08, 0x246bcbc98, 0},
    {true, true, 0x26908b8edcb12448ull, 0x196e24f9c, 0x180461bcc, 0, 0, 0x196c23444},
};

// Active target selected by signals.cpp once the release cache UUID and code ranges match.
inline Target active{};

// Called in guest context, with the VideoToolbox decoder factory ABI.
int create(unsigned codec, void* allocator, void** decoder);
int create_hevc(unsigned codec, void* allocator, void** decoder);
// Called in guest context once when iOS/tvOS videocodecd registers its built-in avc1/hvc1 factory:
// keeps the built-in decoder registered for fallback and adds our factory alongside it at a higher
// VTRating with VTIsHardwareAccelerated=true so VideoToolbox clients (including FFmpeg/mpv) pick it.
int register_ios_avc(unsigned codec, void* info, void* original_factory);
int register_ios_hevc(unsigned codec, void* info, void* original_factory);
// Called in guest context once on the first VTDecompressionSessionCreateWithOptions in macOS.
int mac_create_session(void* a0, void* a1, void* a2, void* a3, void* a4, void* a5, void* a6);
}  // namespace idroid::avc
