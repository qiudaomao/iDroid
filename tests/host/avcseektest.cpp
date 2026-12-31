// SPDX-License-Identifier: GPL-3.0-or-later

// Run the guest callbacks against a decoder that withholds every frame
// until a drain. No firmware, Android codec or display is involved.
#include "../../kernel/avc.cpp"

#include <cassert>
#include <cstdio>
#include <cstdlib>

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
    assert(push(after) == kFailed && opens == 0 && emitted == before + 1);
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

void invalidate_then_finish() {
  // Pending async frame left un-emitted when invalidate() runs before finish().
  emitted = 0;
  Video v{};
  v.fd = 1;
  v.codec = kAv1;
  v.format = &v;
  v.api.malloc = malloc;
  v.api.free = free;
  v.api.CFRelease = [](Ref) {};
  v.api.close = [](int) { return 0; };
  v.api.shutdown = [](int, int) { return 0; };
  v.api.send = [](int, const void*, Size n, int) { return static_cast<long>(n); };
  v.api.read = [](int, void*, Size) { return 0L; };
  v.api.VTDecoderSessionEmitDecodedFrame = [](Ref, Ref, int rc, unsigned flags, Ref) {
    assert(rc == kFailed && flags == kDropped);
    ++emitted;
    return 0;
  };
  v.submitted = 1;
  v.delivered = 0;
  v.pending[1] = {&v, 1, 0};
  assert(invalidate(&v) == 0);
  assert(finish(&v) == kFailed && emitted == 1);
  assert(finish(&v) == kFailed && emitted == 1);
  finalize(&v);

  // Pending async frame left when the socket was already closed (fd == -1).
  emitted = 0;
  Video d{};
  d.fd = -1;
  d.codec = kAv1;
  d.format = &d;
  d.api.malloc = malloc;
  d.api.free = free;
  d.api.CFRelease = [](Ref) {};
  d.api.close = [](int) { return 0; };
  d.api.shutdown = [](int, int) { return 0; };
  d.api.VTDecoderSessionEmitDecodedFrame = [](Ref, Ref, int rc, unsigned flags, Ref) {
    assert(rc == kFailed && flags == kDropped);
    ++emitted;
    return 0;
  };
  d.submitted = 1;
  d.delivered = 0;
  d.pending[1] = {&d, 1, 0};
  assert(finish(&d) == kFailed && emitted == 1);
  finalize(&d);
}

unsigned g_closes = 0, g_emit_count = 0, g_send_calls = 0, g_read_calls = 0;
int g_last_emit_rc = 0;
unsigned g_last_emit_flags = 0;
bool g_fail_send_on_fd1 = false, g_eof_read_on_fd1 = false, g_fail_open = false;
bool g_fail_after_first_emit = false;
int g_hevc_reply_tag = 0;
int g_fd1_sample_reads = 0;
Ref g_emit_frames[8]{};
int g_emit_rcs[8]{};

void reset_mock_io() {
  opens = g_closes = g_emit_count = g_send_calls = g_read_calls = 0;
  g_last_emit_rc = 0;
  g_last_emit_flags = 0;
  g_fail_send_on_fd1 = g_eof_read_on_fd1 = g_fail_open = false;
  g_fail_after_first_emit = false;
  g_hevc_reply_tag = 0;
  g_fd1_sample_reads = 0;
  g_mock_errno = 0;
  memset(g_emit_frames, 0, sizeof g_emit_frames);
  memset(g_emit_rcs, 0, sizeof g_emit_rcs);
}

struct BufSample {
  const uint8_t* data;
  Size len;
  Sample kind;
};

int mock_get_hevc_param(Ref, Size idx, const uint8_t** data, Size* size, Size* count, int* length) {
  static const uint8_t kVps[] = {0x40, 0x01};
  static const uint8_t kSps[] = {0x42, 0x01};
  static const uint8_t kPps[] = {0x44, 0x01};
  const uint8_t* sets[3] = {kVps, kSps, kPps};
  if (idx >= 3) return -1;
  *data = sets[idx];
  *size = 2;
  *count = 3;
  *length = 4;
  return 0;
}

Video make_mock_video(unsigned codec) {
  Video v{};
  v.fd = 1;
  v.codec = codec;
  v.format = &v;
  v.api.malloc = malloc;
  v.api.free = free;
  v.api.CFRelease = [](Ref) {};
  v.api.error = []() { return &g_mock_errno; };
  v.api.open = [](const char*, int) {
    if (g_fail_open) return -1;
    ++opens;
    return 2;
  };
  v.api.close = [](int) {
    ++g_closes;
    return 0;
  };
  v.api.shutdown = [](int, int) { return 0; };
  v.api.send = [](int fd, const void*, Size n, int) -> long {
    ++g_send_calls;
    if (fd == 1 && g_fail_send_on_fd1) {
      g_mock_errno = 32;  // Darwin EPIPE
      return -1;
    }
    return static_cast<long>(n);
  };
  v.api.read = [](int fd, void* dst, Size n) -> long {
    ++g_read_calls;
    if (fd == 1 && g_eof_read_on_fd1 && n == 4 && g_fd1_sample_reads++ >= 0) return 0;
    memset(dst, 0, n);
    if (n == 1) {
      static_cast<uint8_t*>(dst)[0] = 1;  // Ack IHF0 probe so configure() doesn't reconnect.
    } else if (n == 4 && g_hevc_reply_tag > 0) {
      static_cast<uint8_t*>(dst)[3] = static_cast<uint8_t>(g_hevc_reply_tag);
      g_hevc_reply_tag = 0;
    }
    return static_cast<long>(n);
  };
  v.api.CMVideoFormatDescriptionGetDimensions = [](Ref) { return Dimensions{2, 2}; };
  if (codec == kHevc) v.api.getParameterSet = mock_get_hevc_param;
  v.api.CMSampleBufferGetDataBuffer = [](Ref s) -> Ref {
    auto* bs = static_cast<BufSample*>(s);
    return bs->len ? s : nullptr;
  };
  v.api.CMBlockBufferGetDataLength = [](Ref s) { return static_cast<BufSample*>(s)->len; };
  v.api.CMBlockBufferCopyDataBytes = [](Ref s, Size, Size n, Ref b) {
    memcpy(b, static_cast<BufSample*>(s)->data, n);
    return 0;
  };
  v.api.VTDecoderSessionEmitDecodedFrame = [](Ref, Ref f, int rc, unsigned flags, Ref) {
    if (g_emit_count < 8) {
      g_emit_frames[g_emit_count] = f;
      g_emit_rcs[g_emit_count] = rc;
    }
    ++g_emit_count;
    g_last_emit_rc = rc;
    g_last_emit_flags = flags;
    return 0;
  };
  assert(v.configure());
  return v;
}

// Helper for packet codecs where resolve() reads Sample from the Ref passed to decode().
void idle_disconnect_reconnect_key() {
  // AV1 Key frame: test both EPIPE on send and EOF on read.
  for (bool eofOnRead : {false, true}) {
    reset_mock_io();
    Video v = make_mock_video(kAv1);
    v.api.CMSampleBufferGetDataBuffer = [](Ref s) { return s; };
    v.api.CMBlockBufferGetDataLength = [](Ref) { return 1UL; };
    v.api.CMBlockBufferCopyDataBytes = [](Ref s, Size, Size, Ref b) {
      *static_cast<uint8_t*>(b) = *static_cast<Sample*>(s);
      return 0;
    };
    v.submitted = v.delivered = 1;
    g_fail_send_on_fd1 = !eofOnRead;
    g_eof_read_on_fd1 = eofOnRead;
    Sample key = Key;
    int f = 1;
    unsigned info = 0;
    assert(decode(&v, &f, &key, kDoNotOutput, &info) == 0);
    assert(opens == 1 && g_closes == 1 && v.fd == 2 && v.submitted == 1 && v.delivered == 0);
    assert(g_emit_count == 0 && info == kAsynchronous);
    assert(!v.cancelled());
    finalize(&v);
  }

  // HEVC IDR and CRA frames: test both EPIPE on send and EOF on read.
  static const uint8_t kIdr[] = {0, 0, 0, 2, 0x26, 0x01};  // type 19
  static const uint8_t kCra[] = {0, 0, 0, 2, 0x2a, 0x01};  // type 21
  static const uint8_t kRasl[] = {0, 0, 0, 2, 0x10, 0x01};  // type 8 (RASL_N)
  for (bool isCra : {false, true}) {
    for (bool eofOnRead : {false, true}) {
      reset_mock_io();
      Video v = make_mock_video(kHevc);
      v.submitted = v.delivered = 5;
      g_fail_send_on_fd1 = !eofOnRead;
      g_eof_read_on_fd1 = eofOnRead;
      BufSample s{isCra ? kCra : kIdr, 6, Key};
      int f = 1;
      unsigned info = 0;
      assert(decode(&v, &f, &s, kDoNotOutput, &info) == 0);
      assert(opens == 1 && g_closes == 1 && v.fd == 2 && v.submitted == 1 && v.delivered == 0);
      assert(v.skipRasl == isCra);
      assert(g_emit_count == 0 && info == kAsynchronous);
      if (isCra) {
        // Following RASL on the new CRA chain must be skipped cleanly.
        BufSample rasl{kRasl, 6, Delta};
        int f2 = 2;
        assert(decode(&v, &f2, &rasl, 0, &info) == 0);
        assert(g_emit_count == 1 && g_last_emit_rc == 0 && g_last_emit_flags == kDropped);
      }
      finalize(&v);
    }
  }
  puts("ok avc idle disconnect reconnect on key");
}

void idle_disconnect_reconnect_preview_delta() {
  reset_mock_io();
  Video v = make_mock_video(kAv1);
  v.api.CMSampleBufferGetDataBuffer = [](Ref s) { return s; };
  v.api.CMBlockBufferGetDataLength = [](Ref) { return 1UL; };
  v.api.CMBlockBufferCopyDataBytes = [](Ref s, Size, Size, Ref b) {
    *static_cast<uint8_t*>(b) = *static_cast<Sample*>(s);
    return 0;
  };
  Sample prev = Unmarked, delta = Delta;
  int f1 = 1, f2 = 2;
  // Submit preview frame 1 (stores v.prime) and simulate synchronous delivery.
  assert(decode(&v, &f1, &prev, kDoNotOutput, nullptr) == 0);
  assert(v.prime != nullptr && v.submitted == 1);
  v.pending[1] = {};
  v.delivered = 1;

  // Peer closed idle socket; Delta frame must preserve v.prime, reconnect, replay preview, decode delta.
  g_fail_send_on_fd1 = true;
  assert(decode(&v, &f2, &delta, kDoNotOutput, nullptr) == 0);
  assert(opens == 1 && g_closes == 1 && v.fd == 2 && v.submitted == 2 && v.delivered == 0);
  assert(v.pending[1].frame == nullptr);  // replayed preview emits nothing
  assert(v.pending[2].frame == &f2);
  assert(g_emit_count == 0 && !v.cancelled());
  finalize(&v);
  puts("ok avc idle disconnect reconnect with preview delta");
}

void idle_disconnect_delta_no_prime_emits_error() {
  reset_mock_io();
  Video v = make_mock_video(kAv1);
  v.api.CMSampleBufferGetDataBuffer = [](Ref s) { return s; };
  v.api.CMBlockBufferGetDataLength = [](Ref) { return 1UL; };
  v.api.CMBlockBufferCopyDataBytes = [](Ref s, Size, Size, Ref b) {
    *static_cast<uint8_t*>(b) = *static_cast<Sample*>(s);
    return 0;
  };
  Sample s1 = Unmarked, s2 = Delta, s3 = Delta;
  int f1 = 1, f2 = 2, f3 = 3;
  // Frame 1 sets v.prime; frame 2 clears v.prime. Both delivered (idle).
  assert(decode(&v, &f1, &s1, kDoNotOutput, nullptr) == 0);
  v.pending[1] = {};
  v.delivered = 1;
  assert(decode(&v, &f2, &s2, kDoNotOutput, nullptr) == 0);
  v.pending[2] = {};
  v.delivered = 2;
  assert(v.prime == nullptr);

  // Idle peer closed; Delta without v.prime closes dead fd, fails, cancels, and emits f3 exactly once.
  g_fail_send_on_fd1 = true;
  assert(decode(&v, &f3, &s3, kDoNotOutput, nullptr) == kFailed);
  assert(g_closes == 1 && opens == 0 && v.fd == -1 && v.cancelled());
  assert(g_emit_count == 1 && g_emit_frames[0] == &f3 && g_emit_rcs[0] == kFailed &&
         g_last_emit_flags == kDropped);
  finalize(&v);
  puts("ok avc idle disconnect delta without prime emits once");
}

void decode_error_paths_emit_once() {
  static const uint8_t kGoodIdr[] = {0, 0, 0, 2, 0x26, 0x01};
  static const uint8_t kBadAnnexB[] = {0, 0, 0, 99, 0x26, 0x01};
  int f1 = 1, f2 = 2;

  // 1. cancelled() emits current frame once with kFailed.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.stop();
    BufSample s{kGoodIdr, 6, Key};
    assert(decode(&v, &f1, &s, 0, nullptr) == kFailed);
    assert(g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kFailed);
    finalize(&v);
  }

  // 2. !block emits once with kBadData.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.api.CMSampleBufferGetDataBuffer = [](Ref) -> Ref { return nullptr; };
    BufSample s{kGoodIdr, 6, Key};
    assert(decode(&v, &f1, &s, 0, nullptr) == kBadData);
    assert(g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kBadData);
    finalize(&v);
  }

  // 3. length == 0 emits once with kBadData.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.api.CMSampleBufferGetDataBuffer = [](Ref s) { return s; };
    v.api.CMBlockBufferGetDataLength = [](Ref) { return 0UL; };
    BufSample s{kGoodIdr, 0, Key};
    assert(decode(&v, &f1, &s, 0, nullptr) == kBadData);
    assert(g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kBadData);
    finalize(&v);
  }

  // 4. corrupt Annex B emits once with kBadData.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    BufSample s{kBadAnnexB, 6, Key};
    assert(decode(&v, &f1, &s, 0, nullptr) == kBadData);
    assert(g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kBadData);
    finalize(&v);
  }

  // 5. reconnect() failure emits once with kFailed.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.fd = -1;
    g_fail_open = true;
    BufSample s{kGoodIdr, 6, Key};
    assert(decode(&v, &f1, &s, 0, nullptr) == kFailed);
    assert(v.cancelled() && g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kFailed);
    finalize(&v);
  }

  // 6. pipelined (submitted > delivered) submit failure emits both prior async frame and current frame once.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.submitted = 1;
    v.delivered = 0;
    v.pending[1] = {&f1, 1, 0};
    g_fail_send_on_fd1 = true;
    BufSample s{kGoodIdr, 6, Key};
    assert(decode(&v, &f2, &s, 0, nullptr) == kFailed);
    assert(opens == 0 && v.cancelled());
    assert(g_emit_count == 2);
    assert((g_emit_frames[0] == &f1 && g_emit_frames[1] == &f2) ||
           (g_emit_frames[0] == &f2 && g_emit_frames[1] == &f1));
    assert(g_emit_rcs[0] == kFailed && g_emit_rcs[1] == kFailed);
    finalize(&v);
  }

  // 7. receive() failure after emitting current frame does NOT double-emit.
  reset_mock_io();
  {
    Video v = make_mock_video(kHevc);
    v.api.VTDecoderSessionGetPixelBufferPool = [](Ref) -> Ref { return nullptr; };
    v.api.read = [](int, void* dst, Size n) -> long {
      memset(dst, 0, n);
      if (n == 4 && g_hevc_reply_tag > 0) {
        static_cast<uint8_t*>(dst)[3] = static_cast<uint8_t>(g_hevc_reply_tag);
        g_hevc_reply_tag = 0;
      }
      return static_cast<long>(n);
    };
    g_hevc_reply_tag = 1;
    BufSample s{kGoodIdr, 6, Key};
    // pool is nullptr -> emit(p) emits f1 once with kFailed, returns kFailed; submit returns 0 (already emitted).
    assert(decode(&v, &f1, &s, 0, nullptr) == 0);
    assert(v.cancelled() && g_emit_count == 1 && g_emit_frames[0] == &f1 && g_emit_rcs[0] == kFailed);
    finalize(&v);
  }

  puts("ok avc decode error paths emit once");
}

int g_probe_acks = 0;
bool g_probe_seen_this_conn = false;
unsigned g_probe_sent = 0;
unsigned g_magic_sent = 0;
unsigned g_status_reply = 0;
int g_reconnect_count = 0;

void test_hevc_full_range_probe_and_reconnect() {
  auto setup = [](Video& v) {
    v = Video{};
    v.fd = 1;
    v.codec = kHevc;
    v.format = &v;
    v.api.malloc = malloc;
    v.api.free = free;
    v.api.CFRelease = [](Ref) {};
    v.api.CMVideoFormatDescriptionGetDimensions = [](Ref) { return Dimensions{16, 16}; };
    v.api.getParameterSet =
        [](Ref, Size idx, const uint8_t** out, Size* sz, Size* count, int* nal) {
          static const uint8_t vps[2] = {0x40, 0x01};
          static const uint8_t sps[2] = {0x42, 0x01};
          static const uint8_t pps[2] = {0x44, 0x01};
          static const uint8_t* const all[3] = {vps, sps, pps};
          if (count) *count = 3;
          if (nal) *nal = 4;
          if (out) *out = idx < 3 ? all[idx] : nullptr;
          if (sz) *sz = idx < 3 ? 2 : 0;
          return 0;
        };
    v.api.close = [](int) { return 0; };
    v.api.open = [](const char*, int) {
      ++g_reconnect_count;
      g_probe_seen_this_conn = false;
      return 2;
    };
    v.api.send = [](int, const void* src, Size n, int) -> long {
      if (n == 4) {
        const auto* b = static_cast<const uint8_t*>(src);
        unsigned word = (unsigned(b[0]) << 24) | (unsigned(b[1]) << 16) |
                        (unsigned(b[2]) << 8) | unsigned(b[3]);
        if (word == kFullRangeProbe) {
          ++g_probe_sent;
          g_probe_seen_this_conn = true;
        } else if (word == 0x49485631u || word == (0x49485631u | kFullRangeFlag)) {
          g_magic_sent = word;
        }
      }
      return static_cast<long>(n);
    };
    v.api.read = [](int, void* dst, Size n) -> long {
      if (n == 1) {
        if (g_probe_acks > 0) {
          static_cast<uint8_t*>(dst)[0] = 1;
          return 1;
        }
        return 0;  // Legacy listener closes on unknown IHF0 probe.
      }
      if (n == 4) {
        auto* b = static_cast<uint8_t*>(dst);
        b[0] = static_cast<uint8_t>(g_status_reply >> 24);
        b[1] = static_cast<uint8_t>(g_status_reply >> 16);
        b[2] = static_cast<uint8_t>(g_status_reply >> 8);
        b[3] = static_cast<uint8_t>(g_status_reply);
        return 4;
      }
      memset(dst, 0, n);
      return static_cast<long>(n);
    };
  };

  Video v{};
  // Case A: listener acknowledges IHF0 -> negotiates full-range xf20.
  setup(v);
  g_probe_acks = 1;
  g_probe_sent = g_magic_sent = g_reconnect_count = 0;
  g_status_reply = 11;
  assert(v.configure());
  assert(g_probe_sent == 1 && g_magic_sent == (0x49485631u | kFullRangeFlag));
  assert(v.pixelFormat == kXf20 && g_reconnect_count == 0);
  finalize(&v);

  // Case B: initial configure hits legacy listener -> reconnects on plain IHV1 -> x420.
  setup(v);
  g_probe_acks = 0;
  g_probe_sent = g_magic_sent = g_reconnect_count = 0;
  g_status_reply = 10;
  assert(v.configure());
  assert(g_probe_sent == 1 && g_reconnect_count == 1 && g_magic_sent == 0x49485631u);
  assert(v.pixelFormat == kX420);

  // Subsequent reconnect against a newer listener that acknowledges IHF0 must preserve kX420
  // without sending IHF0 again.
  g_probe_acks = 1;
  g_probe_sent = g_magic_sent = g_reconnect_count = 0;
  g_status_reply = 10;
  v.fd = 1;
  assert(v.configure());
  assert(g_probe_sent == 0 && g_reconnect_count == 0 && g_magic_sent == 0x49485631u);
  assert(v.pixelFormat == kX420);
  finalize(&v);
  puts("ok hevc full-range probe and reconnect");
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
  invalidate_then_finish();
  idle_disconnect_reconnect_key();
  idle_disconnect_reconnect_preview_delta();
  idle_disconnect_delta_no_prime_emits_error();
  decode_error_paths_emit_once();

  test_hevc_full_range_probe_and_reconnect();
  puts("ok packet seek after drain");
}
