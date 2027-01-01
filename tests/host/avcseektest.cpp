// SPDX-License-Identifier: GPL-3.0-or-later

// Run the guest callbacks against a decoder that withholds every frame
// until a drain. No firmware, Android codec or display is involved.
#include "../../kernel/avc.cpp"

#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <thread>

namespace {
using namespace idroid::avc;

enum Sample { Unmarked, Key, Delta, Partial, Dependent };
Ref notSync = &notSync, partial = &partial, depends = &depends, cfFalse = &cfFalse;
unsigned opens, emitted, nextTag, lastTag;

Ref resolve(Ref, const char* name) {
  if (!strcmp(name, "CMBaseObjectGetDerivedStorage"))
    return reinterpret_cast<Ref>(+[](Ref obj) { return static_cast<Video*>(obj); });
  if (!strcmp(name, "CMSampleBufferGetSampleAttachmentsArray"))
    return reinterpret_cast<Ref>(+[](Ref s, uint8_t create) -> Ref {
      assert(!create);
      return *static_cast<Sample*>(s) == Unmarked ? nullptr : s;
    });
  if (!strcmp(name, "CFArrayGetCount")) return reinterpret_cast<Ref>(+[](Ref) { return 1L; });
  if (!strcmp(name, "CFArrayGetValueAtIndex")) return reinterpret_cast<Ref>(+[](Ref s, long) { return s; });
  if (!strcmp(name, "kCMSampleAttachmentKey_NotSync")) return &notSync;
  if (!strcmp(name, "kCMSampleAttachmentKey_PartialSync")) return &partial;
  if (!strcmp(name, "kCMSampleAttachmentKey_DependsOnOthers")) return &depends;
  if (!strcmp(name, "kCFBooleanFalse")) return &cfFalse;
  if (!strcmp(name, "CFDictionaryGetValue"))
    return reinterpret_cast<Ref>(+[](Ref dict, Ref key) -> Ref {
      auto s = *static_cast<Sample*>(dict);
      if (s == Key && key == notSync) return cfFalse;
      if ((s == Delta && key == notSync) || (s == Partial && key == partial) ||
          (s == Dependent && key == depends)) return dict;
      return nullptr;
    });
  // No out-of-band codec configuration. sendRecord probes the remaining
  // symbols for availability but never calls them when there are no atoms.
  if (!strcmp(name, "CMFormatDescriptionGetExtension"))
    return reinterpret_cast<Ref>(+[](Ref, Ref) -> Ref { return nullptr; });
  return &cfFalse;
}

void seek(unsigned codec, bool preview, Sample after, unsigned expected) {
  opens = emitted = nextTag = lastTag = 0;
  Video v{};
  v.fd = 1;
  v.codec = codec;
  v.format = &v;
  v.api.malloc = malloc;
  v.api.free = free;
  v.api.CFRelease = [](Ref) {};
  v.api.open = [](const char*, int) { ++opens; return 2; };
  v.api.close = [](int) { return 0; };
  v.api.send = [](int, const void*, Size n, int) { return static_cast<long>(n); };
  v.api.read = [](int, void* dst, Size n) {
    // Configuration and ordinary replies return zero. A drain returns
    // the pending tags, each followed by a 2x2 NV12 image, then zero.
    memset(dst, 0, n);
    if (n == 4 && nextTag && nextTag <= lastTag)
      static_cast<uint8_t*>(dst)[3] = static_cast<uint8_t>(nextTag++);
    return static_cast<long>(n);
  };
  v.api.CMVideoFormatDescriptionGetDimensions = [](Ref) { return Dimensions{2, 2}; };
  v.api.CMSampleBufferGetDataBuffer = [](Ref s) { return s; };
  v.api.CMBlockBufferGetDataLength = [](Ref) { return 1UL; };
  v.api.CMBlockBufferCopyDataBytes = [](Ref s, Size, Size, Ref b) {
    *static_cast<uint8_t*>(b) = *static_cast<Sample*>(s);
    return 0;
  };
  v.api.VTDecoderSessionEmitDecodedFrame = [](Ref, Ref, int rc, unsigned, Ref) { ++emitted; return rc; };
  assert(v.configure());
  auto push = [&](Sample s) { return decode(&v, &v, &s, kDoNotOutput, nullptr); };
  auto drain = [&]() {
    nextTag = 1;
    lastTag = v.submitted;
    assert(finish(&v) == 0 && v.fd < 0);
  };
  assert(push(Unmarked) == 0);
  if (!preview) assert(push(Delta) == 0);
  unsigned before = v.submitted;
  drain();
  assert(emitted == before);
  if (expected) {
    assert(push(after) == 0 && opens == 1 && v.submitted == expected);
    drain();
    assert(emitted == before + 1);  // no callback for a replayed preview
  } else {
    assert(push(after) == kFailed && opens == 0);
  }
  finalize(&v);
}

int g_mock_errno = 0;
unsigned g_io_step = 0;
bool g_cancel_on_eintr = false;
Video* g_active_video = nullptr;
uint8_t g_tx_seen[12]{};
Size g_tx_pos = 0;
const uint8_t g_rx_src[12] = {10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21};
Size g_rx_pos = 0;

void test_eintr_and_short_io() {
  Video v{};
  g_active_video = &v;
  v.fd = 1;
  v.api.error = []() { return &g_mock_errno; };
  v.api.shutdown = [](int, int) { return 0; };

  // writeAll retries EINTR and advances across partial sends.
  g_mock_errno = 0;
  g_io_step = 0;
  g_cancel_on_eintr = false;
  g_tx_pos = 0;
  memset(g_tx_seen, 0, sizeof g_tx_seen);
  v.api.send = [](int, const void* src, Size n, int) -> long {
    switch (g_io_step++) {
      case 0: g_mock_errno = kEintr; return -1;
      case 1:
        assert(n == 8);
        memcpy(g_tx_seen + g_tx_pos, src, 3);
        g_tx_pos += 3;
        return 3;
      case 2: g_mock_errno = kEintr; return -1;
      default:
        memcpy(g_tx_seen + g_tx_pos, src, n);
        g_tx_pos += n;
        return static_cast<long>(n);
    }
  };
  const uint8_t payload[8] = {1, 2, 3, 4, 5, 6, 7, 8};
  assert(v.writeAll(payload, sizeof payload));
  assert(g_tx_pos == sizeof payload && memcmp(g_tx_seen, payload, sizeof payload) == 0);
  assert(g_io_step == 4);

  // readAll retries EINTR and advances across partial reads.
  g_mock_errno = 0;
  g_io_step = 0;
  g_rx_pos = 0;
  v.api.read = [](int, void* dst, Size n) -> long {
    switch (g_io_step++) {
      case 0: g_mock_errno = kEintr; return -1;
      case 1:
        assert(n == 8);
        memcpy(dst, g_rx_src + g_rx_pos, 5);
        g_rx_pos += 5;
        return 5;
      case 2: g_mock_errno = kEintr; return -1;
      default:
        memcpy(dst, g_rx_src + g_rx_pos, n);
        g_rx_pos += n;
        return static_cast<long>(n);
    }
  };
  uint8_t out[8]{};
  assert(v.readAll(out, sizeof out));
  assert(g_rx_pos == sizeof out && memcmp(out, g_rx_src, sizeof out) == 0);
  assert(g_io_step == 4);

  // Non-EINTR errors (e.g. Darwin EPIPE=32) and EOF fail immediately.
  g_io_step = 0;
  v.api.send = [](int, const void*, Size, int) -> long {
    ++g_io_step;
    g_mock_errno = 32;
    return -1;
  };
  assert(!v.writeAll(payload, sizeof payload) && g_io_step == 1);

  g_io_step = 0;
  v.api.read = [](int, void*, Size) -> long {
    ++g_io_step;
    return 0;
  };
  assert(!v.readAll(out, sizeof out) && g_io_step == 1);

  // EINTR stops immediately once the session has been cancelled.
  g_io_step = 0;
  g_cancel_on_eintr = true;
  v.stopped = false;
  v.api.read = [](int, void*, Size) -> long {
    ++g_io_step;
    g_mock_errno = kEintr;
    if (g_cancel_on_eintr) g_active_video->stop();
    return -1;
  };
  assert(!v.readAll(out, sizeof out) && g_io_step == 1);

  g_io_step = 0;
  v.stopped = false;
  v.api.send = [](int, const void*, Size, int) -> long {
    ++g_io_step;
    g_mock_errno = kEintr;
    if (g_cancel_on_eintr) g_active_video->stop();
    return -1;
  };
  assert(!v.writeAll(payload, sizeof payload) && g_io_step == 1);

  // A null __error symbol falls back safely to failing without retrying.
  g_io_step = 0;
  v.stopped = false;
  v.api.error = nullptr;
  v.api.read = [](int, void*, Size) -> long {
    ++g_io_step;
    return -1;
  };
  assert(!v.readAll(out, sizeof out) && g_io_step == 1);

  g_active_video = nullptr;
  puts("ok avc EINTR and short I/O");
}

const char* g_last_open_ptr = nullptr;
char g_last_open_path[32]{};
unsigned g_reg_probes = 0;
unsigned g_create_calls = 0;
unsigned g_is_hw_calls = 0;
unsigned g_is_hw_codec = 0;
bool g_reenter_in_resolve = false;
std::atomic<bool> g_pause_in_resolve{false};
std::atomic<bool> g_resolve_paused{false};
std::atomic<bool> g_release_resolve{false};
std::atomic<unsigned> g_create_calls_atomic{0};
std::atomic<bool> g_saw_done_in_callback{true};

void test_connect_stack_path() {
  Api api{};
  api.open = [](const char* path, int flags) {
    assert(flags == 2);
    g_last_open_ptr = path;
    snprintf(g_last_open_path, sizeof g_last_open_path, "%s", path);
    return 42;
  };
  const struct { unsigned codec; const char* lit; } cases[] = {
      {kAvc, kDevice}, {kHevc, kHevcDevice}, {kVp9, kVp9Device}, {kAv1, kAv1Device},
  };
  for (const auto& c : cases) {
    g_last_open_ptr = nullptr;
    g_last_open_path[0] = '\0';
    assert(api.connect(c.codec) == 42);
    assert(g_last_open_ptr != c.lit);
    assert(!strcmp(g_last_open_path, c.lit));
  }
  puts("ok avc connect stack path");
}

void test_mac_registration_orders() {
  auto mock_resolve = [](Ref, const char* name) -> Ref {
    if (name && !strcmp(name, "VTRegisterSupplementalVideoDecoderIfAvailable")) {
      ++g_reg_probes;
      if (g_reenter_in_resolve) {
        g_reenter_in_resolve = false;
        assert(mac_reg_state.load(std::memory_order_acquire) == 1);
        assert(mac_create_session(nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr) == 123);
      }
      if (g_pause_in_resolve.load(std::memory_order_acquire)) {
        g_resolve_paused.store(true, std::memory_order_release);
        while (!g_release_resolve.load(std::memory_order_acquire)) std::this_thread::yield();
      }
    }
    return nullptr;
  };
  auto mock_create = [](void*, void*, void*, void*, void*, void*, void*) -> int {
    if (!g_reenter_in_resolve && mac_reg_state.load(std::memory_order_acquire) != 2 &&
        mac_reg_owner.load(std::memory_order_acquire) == 0) {
      g_saw_done_in_callback.store(false, std::memory_order_release);
    }
    ++g_create_calls;
    g_create_calls_atomic.fetch_add(1, std::memory_order_release);
    return 123;
  };
  auto mock_is_hw = [](unsigned codec) -> bool {
    if (mac_reg_state.load(std::memory_order_acquire) != 2 || g_reg_probes != 1) {
      g_saw_done_in_callback.store(false, std::memory_order_release);
    }
    ++g_is_hw_calls;
    g_is_hw_codec = codec;
    return true;
  };

  const Target saved = active;
  for (int order = 0; order < 2; ++order) {
    mac_reg_state.store(0, std::memory_order_release);
    mac_reg_owner.store(0, std::memory_order_release);
    registered.store(0, std::memory_order_release);
    g_reg_probes = g_create_calls = g_is_hw_calls = g_is_hw_codec = 0;
    g_create_calls_atomic.store(0, std::memory_order_release);
    g_saw_done_in_callback.store(true, std::memory_order_release);
    g_reenter_in_resolve = false;
    g_pause_in_resolve.store(false, std::memory_order_release);
    active = {};
    active.mac = true;
    active.mac_codecs = kVp9 | kAv1;
    active.resolve = reinterpret_cast<uintptr_t>(+mock_resolve);
    active.create_session = reinterpret_cast<uintptr_t>(+mock_create);
    active.is_hw_supported = reinterpret_cast<uintptr_t>(+mock_is_hw);
    if (order == 0) {
      assert(mac_is_hw_supported(0x61763031u /*av01*/));
      assert(mac_create_session(nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr) == 123);
    } else {
      assert(mac_create_session(nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr) == 123);
      assert(mac_is_hw_supported(0x61763031u /*av01*/));
    }
    assert(g_saw_done_in_callback.load(std::memory_order_acquire));
    assert(mac_reg_state.load(std::memory_order_acquire) == 2);
    assert(g_reg_probes == 1);
    assert(g_create_calls == 1);
    assert(g_is_hw_calls == 1 && g_is_hw_codec == 0x61763031u);
  }

  // Same-thread re-entry during register_mac_decoders() must not deadlock.
  mac_reg_state.store(0, std::memory_order_release);
  mac_reg_owner.store(0, std::memory_order_release);
  g_reg_probes = g_create_calls = g_is_hw_calls = 0;
  g_reenter_in_resolve = true;
  assert(mac_is_hw_supported(0x61763031u /*av01*/));
  assert(mac_reg_state.load(std::memory_order_acquire) == 2);
  assert(g_reg_probes == 1 && g_create_calls == 1 && g_is_hw_calls == 1);

  // Concurrent second thread entering mac_create_session must wait until registration finishes.
  mac_reg_state.store(0, std::memory_order_release);
  mac_reg_owner.store(0, std::memory_order_release);
  g_reg_probes = g_create_calls = g_is_hw_calls = 0;
  g_create_calls_atomic.store(0, std::memory_order_release);
  g_saw_done_in_callback.store(true, std::memory_order_release);
  g_pause_in_resolve.store(true, std::memory_order_release);
  g_resolve_paused.store(false, std::memory_order_release);
  g_release_resolve.store(false, std::memory_order_release);
  std::thread t1([] { assert(mac_is_hw_supported(0x61763031u /*av01*/)); });
  while (!g_resolve_paused.load(std::memory_order_acquire)) std::this_thread::yield();
  std::thread t2([] {
    assert(mac_create_session(nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr) == 123);
  });
  std::this_thread::sleep_for(std::chrono::milliseconds(20));
  assert(g_create_calls_atomic.load(std::memory_order_acquire) == 0);
  g_release_resolve.store(true, std::memory_order_release);
  t1.join();
  t2.join();
  assert(g_saw_done_in_callback.load(std::memory_order_acquire));
  assert(mac_reg_state.load(std::memory_order_acquire) == 2);
  assert(g_reg_probes == 1 && g_create_calls_atomic.load(std::memory_order_acquire) == 1);
  active = saved;
  puts("ok mac registration orders");
}
}  // namespace

int main() {
  active.resolve = reinterpret_cast<uintptr_t>(resolve);
  for (unsigned codec : {kVp9, kAv1}) {
    seek(codec, false, Key, 1);
    seek(codec, false, Unmarked, 1);
    for (Sample s : {Delta, Partial, Dependent}) seek(codec, false, s, 0);
    seek(codec, true, Key, 1);
    seek(codec, true, Delta, 2);
    seek(codec, true, Unmarked, 2);
  }
  test_eintr_and_short_io();
  test_connect_stack_path();
  test_mac_registration_orders();
  puts("ok packet seek after drain");
}
