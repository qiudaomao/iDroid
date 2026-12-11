// SPDX-License-Identifier: GPL-3.0-or-later

// A send right keeps the pixels alive after the creator releases the surface, and
// bulk color/HDR attachments survive across lookup and clear on remove-all.
#include <CoreFoundation/CoreFoundation.h>
#include <IOSurface/IOSurfaceRef.h>
#include <mach/mach.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>

static int str_eq(CFTypeRef got, CFStringRef want) {
  return got && CFGetTypeID(got) == CFStringGetTypeID() && CFEqual(got, want);
}

static int data_eq(CFTypeRef got, const uint8_t* want, CFIndex len) {
  return got && CFGetTypeID(got) == CFDataGetTypeID() && CFDataGetLength((CFDataRef)got) == len &&
         memcmp(CFDataGetBytePtr((CFDataRef)got), want, (size_t)len) == 0;
}

int main(void) {
  int bytes = 4096;
  CFNumberRef size = CFNumberCreate(NULL, kCFNumberIntType, &bytes);
  const void* keys[] = {kIOSurfaceAllocSize};
  const void* values[] = {size};
  CFDictionaryRef props = CFDictionaryCreate(NULL, keys, values, 1, &kCFTypeDictionaryKeyCallBacks,
                                              &kCFTypeDictionaryValueCallBacks);
  IOSurfaceRef surface = IOSurfaceCreate(props);
  CFRelease(props);
  CFRelease(size);
  if (!surface) { puts("create failed"); return 1; }

  // Bulk HDR color attachments (selector 27 + kStBulkSeed).
  const uint8_t mdcv[24] = {1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24};
  const uint8_t clli[4] = {0x03, 0xe8, 0x01, 0x90};
  double edr_in = 2.0;
  CFDataRef mdcv_ref = CFDataCreate(NULL, mdcv, sizeof mdcv);
  CFDataRef clli_ref = CFDataCreate(NULL, clli, sizeof clli);
  CFNumberRef edr_ref = CFNumberCreate(NULL, kCFNumberDoubleType, &edr_in);
  const void* akeys[] = {
      CFSTR("IOSurfaceYCbCrMatrix"),
      CFSTR("IOSurfaceColorPrimaries"),
      CFSTR("IOSurfaceTransferFunction"),
      CFSTR("MasteringDisplayColorVolume"),
      CFSTR("ContentLightLevelInfo"),
      CFSTR("IOSurfaceEDRFactor"),
  };
  const void* avals[] = {
      CFSTR("ITU_R_2020"),
      CFSTR("ITU_R_2020"),
      CFSTR("SMPTE_ST_2084_PQ"),
      mdcv_ref,
      clli_ref,
      edr_ref,
  };
  CFDictionaryRef adict = CFDictionaryCreate(NULL, akeys, avals, 6, &kCFTypeDictionaryKeyCallBacks,
                                             &kCFTypeDictionaryValueCallBacks);
  IOSurfaceSetValues(surface, adict);
  CFRelease(adict);
  CFRelease(mdcv_ref);
  CFRelease(clli_ref);
  CFRelease(edr_ref);

  IOSurfaceID id = IOSurfaceGetID(surface);
  mach_port_t port = IOSurfaceCreateMachPort(surface);
  CFRelease(surface);
  surface = IOSurfaceLookupFromMachPort(port);
  if (!surface || IOSurfaceGetID(surface) != id) { puts("lookup failed"); return 1; }

  CFDictionaryRef all = IOSurfaceCopyAllValues(surface);
  if (!all) { puts("IOSurfaceCopyAllValues returned NULL"); return 1; }
  double edr_out = 0.0;
  CFTypeRef edr_got = CFDictionaryGetValue(all, CFSTR("IOSurfaceEDRFactor"));
  int ok_m = str_eq(CFDictionaryGetValue(all, CFSTR("IOSurfaceYCbCrMatrix")), CFSTR("ITU_R_2020"));
  int ok_p = str_eq(CFDictionaryGetValue(all, CFSTR("IOSurfaceColorPrimaries")), CFSTR("ITU_R_2020"));
  int ok_t = str_eq(CFDictionaryGetValue(all, CFSTR("IOSurfaceTransferFunction")), CFSTR("SMPTE_ST_2084_PQ"));
  int ok_mdcv = data_eq(CFDictionaryGetValue(all, CFSTR("MasteringDisplayColorVolume")), mdcv, sizeof mdcv);
  int ok_clli = data_eq(CFDictionaryGetValue(all, CFSTR("ContentLightLevelInfo")), clli, sizeof clli);
  int ok_edr = edr_got && CFGetTypeID(edr_got) == CFNumberGetTypeID() &&
               CFNumberGetValue((CFNumberRef)edr_got, kCFNumberDoubleType, &edr_out) && edr_out == edr_in;
  int ok = ok_m && ok_p && ok_t && ok_mdcv && ok_clli && ok_edr;
  if (!ok) {
    printf("bulk mismatch: m=%d p=%d t=%d mdcv=%d clli=%d edr=%d\n",
           ok_m, ok_p, ok_t, ok_mdcv, ok_clli, ok_edr);
  }
  CFRelease(all);
  if (!ok) return 1;

  IOSurfaceRemoveAllValues(surface);
  CFTypeRef gone = IOSurfaceCopyValue(surface, CFSTR("IOSurfaceYCbCrMatrix"));
  if (gone) { CFRelease(gone); puts("bulk attachment survived remove-all"); return 1; }

  CFRelease(surface);
  if (mach_port_deallocate(mach_task_self(), port)) return 1;
  if (IOSurfaceLookup(id)) { puts("surface still alive after last send right"); return 1; }
  puts("done");
  return 0;
}
