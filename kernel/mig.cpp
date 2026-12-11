// SPDX-License-Identifier: GPL-3.0-or-later

#include "mig.h"

#include <cstdio>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/sysinfo.h>
#include <sys/uio.h>
#include <unistd.h>

#include <atomic>
#include <cstring>
#include <mutex>
#include <vector>

#include "log.h"
#include "vm.h"
#include "threads.h"
#include "ipc.h"
#include "proc.h"
#include "memobj.h"
#include "iokit.h"
#include "signals.h"
#include "trap.h"
#include "gen/mig_names.inc"

namespace idroid::mig {
namespace {


constexpr int32_t KERN_SUCCESS = 0;
constexpr int32_t KERN_INVALID_ARGUMENT = 4;
constexpr int32_t KERN_NOT_SUPPORTED = 46;
constexpr int32_t MIG_BAD_ID = -303;

constexpr uint32_t MACH_MSGH_BITS_COMPLEX = 0x80000000u;
constexpr uint32_t MACH_MSG_TYPE_MOVE_SEND = 17;
constexpr uint32_t MACH_MSG_TYPE_MOVE_SEND_ONCE = 18;
constexpr uint32_t MACH_MSG_TYPE_COPY_SEND = 19;
constexpr uint32_t MACH_MSG_PORT_DESCRIPTOR = 0;

// Per-process Mach VM deferred reclamation ring (libsystem_malloc xzm, MIG 4822/4823/4826/4828).
std::mutex g_reclaim_lock;
uint64_t g_reclaim_addr = 0;
uint64_t g_reclaim_size = 0;
uint32_t g_reclaim_max_len = 0;

// Reclaims up to `limit` entries from the process's deferred reclamation ring (0 = drain all).
// Uses the same Dekker handoff on `busy`/`tail` as libsystem_kernel's mach_vm_reclaim_try_cancel.
uint64_t reclaim_ring_flush(uint32_t limit) {
  std::lock_guard<std::mutex> hold(g_reclaim_lock);
  if (!g_reclaim_addr || !g_reclaim_max_len) return 0;
  uint8_t* base = reinterpret_cast<uint8_t*>(g_reclaim_addr);
  uint32_t len = 0;
  memcpy(&len, base + 0x10, 4);
  if (len == 0 || len > g_reclaim_max_len) return 0;

  auto* head_p = reinterpret_cast<uint64_t*>(base + 0x58);
  auto* busy_p = reinterpret_cast<uint64_t*>(base + 0x60);
  auto* tail_p = reinterpret_cast<uint64_t*>(base + 0x68);
  uint8_t* entries = base + 0x80;

  uint64_t reclaimed = 0;
  uint32_t count = 0;
  for (;;) {
    if (limit && count >= limit) break;
    uint64_t head = __atomic_load_n(head_p, __ATOMIC_ACQUIRE);
    uint64_t tail = __atomic_load_n(tail_p, __ATOMIC_ACQUIRE);
    if (head >= tail) break;
    __atomic_store_n(busy_p, head + 1, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    tail = __atomic_load_n(tail_p, __ATOMIC_ACQUIRE);
    if (head >= tail) {
      __atomic_store_n(busy_p, head, __ATOMIC_RELEASE);
      break;
    }
    uint64_t idx = head % len;
    uint8_t* ent = entries + idx * 16;
    uint64_t addr = 0;
    uint32_t sz = 0, behavior = 0;
    memcpy(&addr, ent, 8);
    memcpy(&sz, ent + 8, 4);
    memcpy(&behavior, ent + 12, 4);
    memset(ent, 0, 16);
    if (addr && sz) {
      if (behavior == 1) {  // VM_RECLAIM_DEALLOCATE
        vm::deallocate(addr, sz);
      } else if (behavior == 2 && vm::range_in_guest(addr, sz)) {  // VM_RECLAIM_FREE
        madvise(reinterpret_cast<void*>(addr), sz, MADV_DONTNEED);
      }
      reclaimed += sz;
    }
    __atomic_store_n(head_p, head + 1, __ATOMIC_RELEASE);
    ++count;
  }
  return reclaimed;
}

const char* routine_name(uint32_t id) {
  for (const auto& m : gen::kMigNames)
    if (m.id == id) return m.name;
  return "?";
}

template <typename T>
T arg(const Request& rq, uint32_t off) {  // offset into the inline data (after NDR)
  T v;
  memcpy(&v, rq.data + off, sizeof v);
  return v;
}

// Reply writer. Simple: header, NDR, RetCode, data. Complex: header, descriptor count,
// descriptors, NDR, data (no RetCode).
class Reply {
 public:
  Reply(const Request& rq, uint8_t* out, uint32_t cap) : rq_(rq), out_(out), cap_(cap) {}

  // Simple reply carrying ret and the given payload.
  uint32_t simple(int32_t ret, const void* data = nullptr, uint32_t len = 0) {
    header(false);
    put_ndr();
    put(&ret, 4);
    if (len) put(data, len);
    return finish();
  }

  // Complex reply with one OOL ports descriptor (names in this task, disposition) and
  // payload after the NDR record.
  uint32_t ool_ports(const uint32_t* names, uint32_t count, uint32_t disposition, const void* data,
                     uint32_t len) {
    header(true);
    uint32_t one = 1;
    put(&one, 4);
    uint64_t addr = reinterpret_cast<uint64_t>(names);
    uint8_t d[16] = {};
    memcpy(d, &addr, 8);
    d[8] = 0;            // deallocate
    d[9] = 1;            // copy: virtual copy
    d[10] = static_cast<uint8_t>(disposition);
    d[11] = 2;           // MACH_MSG_OOL_PORTS_DESCRIPTOR
    memcpy(d + 12, &count, 4);
    put(d, 16);
    put_ndr();
    if (len) put(data, len);
    return finish();
  }

  uint32_t spec(const ReplySpec& sp) {
    bool complex = sp.ret == 0 && (!sp.ports.empty() || sp.has_ool);
    if (!complex) return simple(sp.ret, sp.payload.data(), static_cast<uint32_t>(sp.payload.size()));
    header(true);
    uint32_t count = static_cast<uint32_t>(sp.ports.size()) + (sp.has_ool ? 1 : 0);
    put(&count, 4);
    for (uint32_t name : sp.ports) {
      uint32_t pad1 = 0, bits = (sp.port_disposition << 16);
      put(&name, 4);
      put(&pad1, 4);
      put(&bits, 4);
    }
    if (sp.has_ool) {
      uint64_t addr = reinterpret_cast<uint64_t>(sp.ool);
      uint8_t d[16] = {};
      memcpy(d, &addr, 8);
      d[9] = 0;   // physical copy
      d[11] = 1;  // MACH_MSG_OOL_DESCRIPTOR
      memcpy(d + 12, &sp.ool_len, 4);
      put(d, 16);
    }
    if (!sp.payload.empty()) {
      put_ndr();
      put(sp.payload.data(), static_cast<uint32_t>(sp.payload.size()));
    }
    return finish();
  }

  // Complex reply with port descriptors, then payload.
  uint32_t ports(const uint32_t* names, const uint32_t* dispositions, uint32_t n,
                 const void* data = nullptr, uint32_t len = 0) {
    header(true);
    put(&n, 4);
    for (uint32_t i = 0; i < n; ++i) {
      uint32_t name = names[i], pad1 = 0;
      uint32_t bits = (dispositions[i] << 16) | (MACH_MSG_PORT_DESCRIPTOR << 24);
      put(&name, 4);
      put(&pad1, 4);
      put(&bits, 4);
    }
    // MIG puts an NDR record after the descriptors only when inline data follows.
    if (len) {
      put_ndr();
      put(data, len);
    }
    return finish();
  }

 private:
  void header(bool complex) {
    size_ = 24;
    complex_ = complex;
  }
  void put(const void* p, uint32_t n) {
    if (size_ + n <= cap_) memcpy(out_ + size_, p, n);
    size_ += n;
  }
  void put_ndr() {
    static const uint8_t kNdr[8] = {0, 0, 0, 0, 1, 0, 0, 0};
    put(kNdr, 8);
  }
  uint32_t finish() {
    // Received header: remote = null, local = the reply port, id = request + 100.
    uint32_t bits = (MACH_MSG_TYPE_MOVE_SEND_ONCE << 8) | (complex_ ? MACH_MSGH_BITS_COMPLEX : 0);
    uint32_t h[6] = {bits, size_, 0, rq_.local, 0, rq_.id + 100};
    if (cap_ >= 24) memcpy(out_, h, 24);
    // Minimal trailer (format 0, size 8) after the message.
    uint32_t trailer[2] = {0, 8};
    if (size_ + 8 <= cap_) memcpy(out_ + size_, trailer, 8);
    return size_;
  }
  const Request& rq_;
  uint8_t* out_;
  uint32_t cap_;
  uint32_t size_ = 0;
  bool complex_ = false;
};

int ncpu() { return static_cast<int>(sysconf(_SC_NPROCESSORS_CONF)); }
uint64_t memsize() {
  struct sysinfo si;
  sysinfo(&si);
  return static_cast<uint64_t>(si.totalram) * si.mem_unit;
}

// host_info / host_statistics flavors, as integer_t arrays.
uint32_t host_info(int32_t flavor, int32_t* out, uint32_t cap) {
  switch (flavor) {
    case 1: {  // HOST_BASIC_INFO
      int32_t v[12] = {ncpu(), ncpu(), static_cast<int32_t>(memsize() > 0x80000000ull ? 0x80000000u : memsize()),
                       0x0100000C, 2, 0, ncpu(), ncpu(), ncpu(), ncpu(), 0, 0};
      uint64_t mm = memsize();
      memcpy(&v[10], &mm, 8);
      uint32_t n = cap < 12 ? cap : 12;
      memcpy(out, v, n * 4);
      return n;
    }
    case 3: {  // HOST_SCHED_INFO: min_timeout, min_quantum (ms)
      int32_t v[2] = {1, 1};
      uint32_t n = cap < 2 ? cap : 2;
      memcpy(out, v, n * 4);
      return n;
    }
    case 5: {  // HOST_PRIORITY_INFO
      int32_t v[8] = {31, 47, 31, 0, 4, 63, 80, 127};
      uint32_t n = cap < 8 ? cap : 8;
      memcpy(out, v, n * 4);
      return n;
    }
    case 11: {  // HOST_CAN_HAS_DEBUGGER
      if (!cap) return 0;
      out[0] = 0;
      return 1;
    }
    case 12: {  // HOST_PREFERRED_USER_ARCH
      int32_t v[2] = {0x0100000C, 2};
      uint32_t n = cap < 2 ? cap : 2;
      memcpy(out, v, n * 4);
      return n;
    }
    default: {
      // Statistics flavors: zeroes of the requested size.
      uint32_t n = cap > 64 ? 64 : cap;
      memset(out, 0, n * 4);
      ILOG(kMissing, "host_info flavor %d: zeroes", flavor);
      return n;
    }
  }
}

uint32_t task_info(int task, int32_t flavor, int32_t* out, uint32_t cap) {
  memset(out, 0, cap * 4);
  auto fixed = [cap](uint32_t words) { return cap < words ? cap : words; };
  switch (flavor) {
    case 1:   // TASK_ABSOLUTETIME_INFO (32 bytes)
    case 2:   // TASK_EVENTS_INFO (32 bytes)
    case 4:   // TASK_BASIC_INFO_32 (32 bytes)
    case 6:   // TASK_BASIC2_INFO_32 (32 bytes)
    case 7:   // TASK_KERNELMEMORY_INFO (32 bytes)
    case 25:  // TASK_WAIT_STATE_INFO (32 bytes)
      return fixed(8);
    case 3:   // TASK_THREAD_TIMES_INFO (16 bytes)
    case 16:  // TASK_AFFINITY_TAG_INFO (16 bytes)
      return fixed(4);
    case 5:   // TASK_BASIC_INFO_64 (40 bytes, packed 4-byte alignment)
    case 18: {  // TASK_BASIC_INFO_64_2 (40 bytes)
      uint8_t v[40] = {};
      uint64_t vs = memsize(), rs = 64ull << 20;
      int32_t policy = 1;
      memcpy(v + 4, &vs, 8);
      memcpy(v + 12, &rs, 8);
      memcpy(v + 36, &policy, 4);
      uint32_t n = fixed(10);
      memcpy(out, v, n * 4);
      return n;
    }
    case 13:  // TASK_SECURITY_TOKEN (8 bytes)
      return fixed(2);
    case 15: {  // TASK_AUDIT_TOKEN: auid euid egid ruid rgid pid asid pidversion
      int32_t pid = ipc::pid_of_task(task);
      proc::Cred cr{};
      if (pid < 0 || !proc::cred_of_pid(pid, &cr)) return 0;
      int32_t auid = -1, asid = pid;
      if (trap::is_macos()) proc::audit_of_pid(pid, &auid, &asid);
      int32_t v[8] = {auid, static_cast<int32_t>(cr.euid), static_cast<int32_t>(cr.egid), static_cast<int32_t>(cr.ruid),
                      static_cast<int32_t>(cr.rgid), pid, asid, 1};
      uint32_t n = fixed(8);
      memcpy(out, v, n * 4);
      return n;
    }
    case 17: {  // TASK_DYLD_INFO: all_image_info_addr, all_image_info_size, all_image_info_format
      uint64_t addr = 0, size = 0;
      if (!proc::dyld_info_of_task(task, &addr, &size)) return 0;
      uint32_t n = fixed(5);
      uint8_t v[20] = {};
      int32_t fmt = 1;  // TASK_DYLD_ALL_IMAGE_INFO_64
      memcpy(v, &addr, 8);
      memcpy(v + 8, &size, 8);
      memcpy(v + 16, &fmt, 4);
      memcpy(out, v, n * 4);
      return n;
    }
    case 19:  // TASK_EXTMOD_INFO (64 bytes)
      return fixed(16);
    case 20: {  // MACH_TASK_BASIC_INFO (48 bytes)
      uint8_t v[48] = {};
      uint64_t sz[3] = {memsize(), 64ull << 20, 64ull << 20};
      int32_t policy = 1;
      memcpy(v, sz, sizeof sz);
      memcpy(v + 40, &policy, 4);
      uint32_t n = fixed(12);
      memcpy(out, v, n * 4);
      return n;
    }
    case 21:  // TASK_POWER_INFO (48 bytes)
      return fixed(12);
    case 22:  // TASK_VM_INFO (versioned up to REV7 = 93 words)
    case 23:  // TASK_VM_INFO_PURGEABLE (up to 93 words)
      return fixed(93);
    case 24:  // TASK_TRACE_MEMORY_INFO (24 bytes)
      return fixed(6);
    case 26:  // TASK_POWER_INFO_V2 (versioned up to 26 words)
      return fixed(26);
    case 28:  // TASK_FLAGS_INFO (4 bytes)
    case 32:  // TASK_SECURITY_CONFIG_INFO (4 bytes)
    case 33:  // TASK_IPC_SPACE_POLICY_INFO (4 bytes)
    case 34:  // TASK_VM_SHARED_CACHE_INFO (4 bytes)
      return fixed(1);
    case 35:  // TASK_SHARED_REGION_INFO (60 bytes)
      return fixed(15);
    default:
      ILOG(kMissing, "task_info flavor %d: zeroes", flavor);
      return cap > 128 ? 128 : cap;
  }
}


}  // namespace

bool parse(Request& rq) {
  if (rq.size < 24) return false;
  const uint8_t* p = rq.body;
  const uint8_t* end = p + (rq.size - 24);
  if (rq.bits & MACH_MSGH_BITS_COMPLEX) {
    if (end - p < 4) return false;
    uint32_t count;
    memcpy(&count, p, 4);
    p += 4;
    if (count > 64) return false;
    for (uint32_t i = 0; i < count; ++i) {
      if (end - p < 12) return false;
      uint8_t type = p[11];
      if (type == 0 /*port*/) {
        if (rq.nports < 8) memcpy(&rq.ports[rq.nports++], p, 4);
        p += 12;
      } else {
        if (end - p < 16) return false;
        p += 16;  // OOL, OOL ports, guarded port
      }
    }
  }
  rq.data = end - p >= 8 ? p + 8 : end;  // Skip NDR when the request has inline data.
  rq.data_size = static_cast<uint32_t>(end - rq.data);
  return true;
}

Kobj kobject(uint32_t name) { return ipc::kobject_of(name); }

uint64_t serve(trap::Ctx& c, Kobj kind, const Request& rq, uint8_t* out, uint32_t cap,
               uint32_t* out_size, uint64_t* reply_notifier) {
  Reply r(rq, out, cap);
  uint32_t& n = *out_size;
  int32_t buf[128];
  switch (rq.id) {
    case gen::MIG_host_info: case gen::MIG_host_statistics64_from_user: case gen::MIG_host_statistics_from_user: {
      int32_t flavor = arg<int32_t>(rq, 0);
      uint32_t cnt = arg<uint32_t>(rq, 4);
      if (cnt > 128) cnt = 128;
      uint32_t got = host_info(flavor, buf, cnt);
      // reply: NDR, RetCode, count, data
      uint8_t payload[4 + 128 * 4];
      memcpy(payload, &got, 4);
      memcpy(payload + 4, buf, got * 4);
      n = r.simple(KERN_SUCCESS, payload, 4 + got * 4);
      return 0;
    }
    case gen::MIG_host_page_size: {
      uint64_t ps = 16384;
      n = r.simple(KERN_SUCCESS, &ps, 8);
      return 0;
    }
    case gen::MIG_host_get_clock_service: {
      uint32_t name = ipc::kClockName, disp = MACH_MSG_TYPE_COPY_SEND;
      n = r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_host_get_special_port_from_user: {
      // (node, which): a send right moved into the reply
      uint32_t name = 0, disp = MACH_MSG_TYPE_MOVE_SEND;
      int which = arg<int32_t>(rq, 4);
      int kr = 0;
      if (which == 3) name = ipc::kobject_port(Kobj::kIoMain, 0);  // HOST_IO_MAIN_PORT
      else kr = ipc::host_special_get(which, &name);
      n = kr ? r.simple(kr) : r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_task_get_special_port_from_user: {
      // A send right is inserted into the caller's space and moved into the reply.
      uint32_t name = 0, disp = MACH_MSG_TYPE_MOVE_SEND;
      int kr = ipc::special_port_get(static_cast<int>(rq.kobj_data), arg<int32_t>(rq, 0), &name);
      ILOG(kTrap, "  task_get_special_port task %llu which %d -> kr %d name %#x",
           (unsigned long long)rq.kobj_data, arg<int32_t>(rq, 0), kr, name);
      n = kr ? r.simple(kr) : r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_task_set_special_port_from_user: {
      // (which, special_port: port descriptor, COPY_SEND)
      uint32_t name = rq.nports ? rq.ports[0] : 0;
      ILOG(kLoad, "task_set_special_port task %llu which %d name %#x", (unsigned long long)rq.kobj_data,
           arg<int32_t>(rq, 0), name);
      n = r.simple(ipc::special_port_set(static_cast<int>(rq.kobj_data), arg<int32_t>(rq, 0), name));
      return 0;
    }
    case gen::MIG_task_policy_set:
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_task_policy_get: {
      // (flavor, policy_infoCnt, get_default) -> policy_info[cnt], get_default
      uint32_t cnt = arg<uint32_t>(rq, 4);
      if (cnt > 16) cnt = 16;
      uint32_t payload[2 + 16] = {};
      payload[0] = cnt;
      payload[1 + cnt] = arg<uint32_t>(rq, 8);
      n = r.simple(KERN_SUCCESS, payload, (2 + cnt) * 4);
      return 0;
    }
    case gen::MIG_task_info_from_user: {
      int32_t flavor = arg<int32_t>(rq, 0);
      uint32_t cnt = arg<uint32_t>(rq, 4);
      if (cnt > 128) cnt = 128;
      uint32_t got = task_info(static_cast<int>(rq.kobj_data), flavor, buf, cnt);
      if (!got) {  // the task is gone
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint8_t payload[4 + 128 * 4];
      memcpy(payload, &got, 4);
      memcpy(payload + 4, buf, got * 4);
      n = r.simple(KERN_SUCCESS, payload, 4 + got * 4);
      return 0;
    }
    case gen::MIG_task_threads_from_user: {
      // () -> act_list (OOL ports, COPY_SEND), act_listCnt
      if (kind != Kobj::kTask || static_cast<int>(rq.kobj_data) != ipc::current_task()) {
        ILOG(kMissing, "task_threads on task %llu", (unsigned long long)rq.kobj_data);
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      static thread_local uint32_t names[1024];
      uint32_t raw[1024];
      uint32_t got = thread_list_ports(raw, 1024);
      uint32_t count = 0;
      for (uint32_t i = 0; i < got; ++i)
        if (ipc::kobject_of(raw[i]) == Kobj::kThread) names[count++] = raw[i];
      n = r.ool_ports(names, count, MACH_MSG_TYPE_COPY_SEND, &count, 4);
      return 0;
    }
    case gen::MIG_mach_voucher_attr_command: {
      // (voucher) key, command, in_content[*], out_content size -> out_content[*].
      // The bank attribute's BANK_PERSONA_ID (3) returns the voucher's persona;
      // BANK_PERSONA_ADOPT_ANY (4) reports whether the caller may adopt arbitrary personas.
      if (kind != Kobj::kVoucher) break;
      uint32_t key = arg<uint32_t>(rq, 0), command = arg<uint32_t>(rq, 4), in_count = arg<uint32_t>(rq, 8);
      uint32_t out_cap = in_count <= 4096 ? arg<uint32_t>(rq, 12 + ((in_count + 3) & ~3u)) : 0;
      if (key != 3 || (command != 3 && command != 4) || out_cap < 4) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t val = command == 3 ? static_cast<uint32_t>(rq.kobj_data) : 1u;
      uint32_t payload[2] = {4, val};
      n = r.simple(KERN_SUCCESS, payload, 8);
      return 0;
    }
    case gen::MIG_semaphore_destroy:
      // (task) semaphore: a port descriptor
      n = r.simple(rq.nports ? static_cast<int>(ipc::semaphore_destroy(rq.ports[0])) : KERN_INVALID_ARGUMENT);
      return 0;
    case gen::MIG_semaphore_create: {
      // policy, value
      // The new right is the caller's only one: hand it over (MOVE_SEND).
      // The policies are FIFO (0), LIFO (2), prepost (4) and the two together.
      int32_t policy = arg<int32_t>(rq, 0), value = arg<int32_t>(rq, 4);
      if (value < 0 || (policy & ~6)) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t name = ipc::semaphore_create(value), disp = MACH_MSG_TYPE_MOVE_SEND;
      n = r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_mach_eventlink_create: {
      // (task) option -> the two ends, two port descriptors. MELC_OPTION_WITH_COPYIN (2),
      // counts kept at addresses in the caller, is not supported (by XNU either).
      if (kind != Kobj::kTask || (arg<uint32_t>(rq, 0) & 2)) {
        n = r.simple(KERN_NOT_SUPPORTED);
        return 0;
      }
      uint32_t names[2], disp[2] = {MACH_MSG_TYPE_MOVE_SEND, MACH_MSG_TYPE_MOVE_SEND};
      ipc::eventlink_create(names);
      n = r.ports(names, disp, 2);
      return 0;
    }
    case gen::MIG_task_create_identity_token: {
      // (task) -> a token naming the task, which another process can pass back for a port
      // of it (Core Audio's converters bill shared memory to their client this way). The
      // pid with the task's index: a token outlives its task, whose slot is reused.
      const int t = static_cast<int>(rq.kobj_data);
      const int32_t pid = ipc::pid_of_task(t);
      if (kind != Kobj::kTask || pid < 0) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t name = ipc::kobject_port(Kobj::kTaskIdentityToken, static_cast<uint64_t>(pid) << 32 | static_cast<uint32_t>(t)),
               disp = MACH_MSG_TYPE_MOVE_SEND;
      n = r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_task_identity_token_get_task_port: {
      // (token) flavor -> the task's port: every flavor is the task port here, as
      // task_get_special_port has it.
      if (kind != Kobj::kTaskIdentityToken) break;
      const int t = static_cast<int>(static_cast<uint32_t>(rq.kobj_data));
      uint32_t name = ipc::task_port_name(t, static_cast<int32_t>(rq.kobj_data >> 32)), disp = MACH_MSG_TYPE_MOVE_SEND;
      n = name ? r.ports(&name, &disp, 1) : r.simple(KERN_INVALID_ARGUMENT);
      return 0;
    }
    case gen::MIG_mach_eventlink_destroy:
      if (kind != Kobj::kEventlink) break;
      n = r.simple(static_cast<int>(ipc::eventlink_destroy(rq.remote)));
      return 0;
    case gen::MIG_mach_eventlink_associate:
      // (eventlink) thread, the copyin addresses and masks (unsupported, as above), option:
      // MELA_OPTION_ASSOCIATE_ON_WAIT (1) associates whichever thread waits. Which thread
      // was named is not kept (a thread's port here can be made again), only that one was.
      if (kind != Kobj::kEventlink) break;
      n = r.simple(static_cast<int>(ipc::eventlink_associate(
          rq.remote, rq.size >= 84 && (arg<uint32_t>(rq, 32) & 1) ? ipc::kEventlinkOnWait : ipc::kEventlinkThread)));
      return 0;
    case gen::MIG_mach_eventlink_disassociate:
      if (kind != Kobj::kEventlink) break;
      n = r.simple(static_cast<int>(ipc::eventlink_associate(rq.remote, ipc::kEventlinkNoThread)));
      return 0;
    case gen::MIG_mach_vm_allocate: {
      // address, size, flags
      uint64_t addr = arg<uint64_t>(rq, 0);
      int target = static_cast<int>(rq.kobj_data);
      int kr = target == ipc::current_task()
                   ? vm::map_anon(&addr, arg<uint64_t>(rq, 8), 0, arg<uint32_t>(rq, 16), 3)
                   : memobj::map_anon_remote(target, &addr, arg<uint64_t>(rq, 8), 0,
                                             arg<uint32_t>(rq, 16), 3);
      n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, &addr, 8);
      return 0;
    }
    case gen::MIG_mach_vm_deallocate: {
      int target = static_cast<int>(rq.kobj_data);
      int kr = target == ipc::current_task()
                   ? vm::deallocate(arg<uint64_t>(rq, 0), arg<uint64_t>(rq, 8))
                   : memobj::deallocate_remote(target, arg<uint64_t>(rq, 0), arg<uint64_t>(rq, 8));
      n = r.simple(kr);
      return 0;
    }
    case gen::MIG_mach_vm_protect: {
      // address, size, set_maximum, new_protection
      int target = static_cast<int>(rq.kobj_data);
      if (arg<int32_t>(rq, 16)) {
        n = r.simple(KERN_SUCCESS);
        return 0;
      }
      int prot = arg<int32_t>(rq, 20) & 7;
      int kr = target == ipc::current_task()
                   ? vm::protect(arg<uint64_t>(rq, 0), arg<uint64_t>(rq, 8), prot)
                   : memobj::protect_remote(target, arg<uint64_t>(rq, 0), arg<uint64_t>(rq, 8), prot);
      n = r.simple(kr);
      return 0;
    }
    case gen::MIG_mach_ports_lookup: {
      // _kernelrpc_mach_ports_lookup3 (same id): three port descriptors
      uint32_t names[3] = {0, 0, 0}, disp[3] = {MACH_MSG_TYPE_MOVE_SEND, MACH_MSG_TYPE_MOVE_SEND, MACH_MSG_TYPE_MOVE_SEND};
      for (int k = 0; k < 3; ++k) ipc::registered_get(static_cast<int>(rq.kobj_data), k, &names[k]);
      n = r.ports(names, disp, 3);
      return 0;
    }
    case gen::MIG_host_get_io_main: {
      // A new send right each time (names cached across fork would be stale).
      uint32_t name = ipc::kobject_port(Kobj::kIoMain, 0), disp = MACH_MSG_TYPE_MOVE_SEND;
      n = r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_host_get_exception_ports:
    case gen::MIG_task_get_exception_ports_from_user:
    case gen::MIG_thread_get_exception_ports_from_user: {
      // No handlers: 32 null port descriptors, then NDR, masksCnt 0 (the other arrays
      // share that count and take no space).
      uint32_t names[32] = {}, disp[32];
      for (auto& x : disp) x = MACH_MSG_TYPE_MOVE_SEND;
      uint32_t zero = 0;
      n = r.ports(names, disp, 32, &zero, 4);
      return 0;
    }
    case gen::MIG_host_set_special_port_from_user:
      // (which, port descriptor)
      n = r.simple(ipc::host_special_set(arg<int32_t>(rq, 0), rq.nports ? rq.ports[0] : 0));
      return 0;
    case gen::MIG_host_set_exception_ports:
    case gen::MIG_task_set_exception_ports:
    case gen::MIG_thread_set_exception_ports:
      // Exceptions become signals here (no exception messages are sent): accepted.
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_mach_ports_register:  // _kernelrpc_mach_ports_register3: three ports
      for (uint32_t k = 0; k < 3 && k < rq.nports; ++k)
        ipc::registered_set(static_cast<int>(rq.kobj_data), static_cast<int>(k), rq.ports[k]);
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_host_set_atm_diagnostic_flag:
      n = r.simple(KERN_SUCCESS);
      return 0;
    case 8000:  // task_restartable_ranges_register (objc_msgSend's ranges)
    case 8001:  // task_restartable_ranges_synchronize
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_mach_port_is_connection_for_service: {
      // (connection_port, service_port) -> filter_policy_id: an XPC listener checks that
      // a new peer's port belongs to its service. Every connection does; no filter policy.
      uint64_t policy = 0;
      n = r.simple(KERN_SUCCESS, &policy, 8);
      return 0;
    }
    case gen::MIG_task_suspend:
    case gen::MIG_task_resume:
      n = r.simple(proc::task_suspend_resume(static_cast<int>(rq.kobj_data), rq.id == gen::MIG_task_suspend));
      return 0;
    case gen::MIG__mach_make_memory_entry:
    case gen::MIG_mach_make_memory_entry_64: {
      // [parent port] size, offset, permission -> object_handle, size
      uint64_t size = arg<uint64_t>(rq, 0), offset = arg<uint64_t>(rq, 8);
      uint32_t perm = arg<uint32_t>(rq, 16), name = 0;
      int kr = memobj::make_entry(&size, offset, perm, rq.nports ? rq.ports[0] : 0, &name);
      if (kr) {
        n = r.simple(kr);
      } else {
        uint32_t disp = MACH_MSG_TYPE_MOVE_SEND;
        n = r.ports(&name, &disp, 1, &size, 8);
      }
      return 0;
    }
    default:
      break;
  }
  if (rq.id >= 2800 && rq.id < 2900) {
    ReplySpec sp;
    if (iokit::serve(kind, rq, sp)) {
      *reply_notifier = sp.reply_notifier;
      n = r.spec(sp);
      return 0;
    }
  }
  switch (rq.id) {
    case gen::MIG_mach_vm_range_create:
      // malloc's own ranges in the right hole: nothing to reserve in a flat allocator,
      // fixed mappings into them succeed as long as they are free.
      n = r.simple(KERN_SUCCESS);
      return 0;
    case 4822: {  // mach_vm_deferred_reclamation_buffer_allocate(len, max_len) -> addr, sampling_period
      if (kind != Kobj::kTask || static_cast<int>(rq.kobj_data) != ipc::current_task() || rq.data_size < 8) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t len = arg<uint32_t>(rq, 0), max_len = arg<uint32_t>(rq, 4);
      if (len == 0 || len > max_len || max_len > 0x7ffff8u) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      std::lock_guard<std::mutex> hold(g_reclaim_lock);
      if (g_reclaim_addr) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint64_t bytes = ((static_cast<uint64_t>(max_len) * 16ull + 0x80ull) + 0x3fffull) & ~0x3fffull;
      uint64_t addr = 0;
      int kr = vm::map_anon(&addr, bytes, 0, 1 /*VM_FLAGS_ANYWHERE*/, 3 /*RW*/);
      if (kr) {
        n = r.simple(kr);
        return 0;
      }
      g_reclaim_addr = addr;
      g_reclaim_size = bytes;
      g_reclaim_max_len = max_len;
      uint64_t out64[2] = {addr, 0};
      n = r.simple(KERN_SUCCESS, out64, sizeof out64);
      return 0;
    }
    case 4823: {  // mach_vm_deferred_reclamation_buffer_flush(num_entries) -> bytes_reclaimed, next_sample
      if (kind != Kobj::kTask || static_cast<int>(rq.kobj_data) != ipc::current_task() || rq.data_size < 4) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t num_entries = arg<uint32_t>(rq, 0);
      uint64_t out64[2] = {reclaim_ring_flush(num_entries), 0};
      n = r.simple(KERN_SUCCESS, out64, sizeof out64);
      return 0;
    }
    case 4826: {  // mach_vm_deferred_reclamation_buffer_resize(new_len) -> bytes_reclaimed, next_sample
      if (kind != Kobj::kTask || static_cast<int>(rq.kobj_data) != ipc::current_task() || rq.data_size < 4) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t new_len = arg<uint32_t>(rq, 0);
      if (!g_reclaim_addr || new_len == 0 || new_len > g_reclaim_max_len) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      // Drain the ring before userspace changes its modulo capacity `len`.
      uint64_t out64[2] = {reclaim_ring_flush(0), 0};
      n = r.simple(KERN_SUCCESS, out64, sizeof out64);
      return 0;
    }
    case 4828: {  // mach_vm_deferred_reclamation_buffer_query() -> addr, size
      if (kind != Kobj::kTask || static_cast<int>(rq.kobj_data) != ipc::current_task()) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      std::lock_guard<std::mutex> hold(g_reclaim_lock);
      uint64_t out64[2] = {g_reclaim_addr, g_reclaim_size};
      n = r.simple(KERN_SUCCESS, out64, sizeof out64);
      return 0;
    }
    case gen::MIG_vm_inherit:
    case gen::MIG_mach_vm_inherit:
    case gen::MIG_mach_vm_behavior_set:
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_mach_vm_map: {
      // [object port] address, size, mask, flags, offset, copy, cur, max, inheritance
      uint64_t addr = arg<uint64_t>(rq, 0);
      uint64_t size = arg<uint64_t>(rq, 8), mask = arg<uint64_t>(rq, 16);
      uint32_t flags = arg<uint32_t>(rq, 24);
      int32_t cur = arg<int32_t>(rq, 40);
      int target = static_cast<int>(rq.kobj_data);
      bool remote = target != ipc::current_task();
      if (rq.nports && rq.ports[0]) {
        uint64_t idx = 0;
        if (ipc::kobject_of(rq.ports[0], &idx) != Kobj::kMemEntry) {
          ILOG(kMissing, "mach_vm_map of object %#x (not a memory entry)", rq.ports[0]);
          n = r.simple(KERN_INVALID_ARGUMENT);
          return 0;
        }
        int kr = remote ? memobj::map_entry_remote(target, idx, &addr, size, mask, flags,
                                                   arg<uint64_t>(rq, 28), arg<int32_t>(rq, 36) != 0,
                                                   cur & 7)
                        : memobj::map_entry(idx, &addr, size, mask, flags, arg<uint64_t>(rq, 28),
                                            arg<int32_t>(rq, 36) != 0, cur & 7);
        n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, &addr, 8);
        return 0;
      }
      int kr = remote ? memobj::map_anon_remote(target, &addr, size, mask, flags, cur & 7)
                      : vm::map_anon(&addr, size, mask, flags, cur & 7);
      n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, &addr, 8);
      return 0;
    }
    case gen::MIG_mach_vm_remap: {
      // [src_task port] target_address, size, mask, flags, src_address, copy, inheritance
      // -> target_address, cur_protection, max_protection
      uint64_t addr = arg<uint64_t>(rq, 0), size = arg<uint64_t>(rq, 8), mask = arg<uint64_t>(rq, 16);
      uint32_t flags = arg<uint32_t>(rq, 24);
      uint64_t src = arg<uint64_t>(rq, 28);
      bool copy = arg<int32_t>(rq, 36) != 0;
      int cur = 0, max = 0;
      int kr = memobj::remap(&addr, size, mask, flags, src, copy, &cur, &max);
      if (kr) {
        n = r.simple(kr);
      } else {
        uint8_t out8[16];
        memcpy(out8, &addr, 8);
        memcpy(out8 + 8, &cur, 4);
        memcpy(out8 + 12, &max, 4);
        n = r.simple(KERN_SUCCESS, out8, 16);
      }
      return 0;
    }
    case gen::MIG_mach_vm_region: {
      // (address, flavor, infoCnt) -> address, size, info, object_name: the first mapped
      // region at or above address in the caller's space, from the host's map (a region
      // here is one host mapping; the PROT_NONE reservation counts as unmapped).
      uint64_t want = arg<uint64_t>(rq, 0);
      int32_t flavor = arg<int32_t>(rq, 8);
      uint32_t cnt = arg<uint32_t>(rq, 12);
      if (static_cast<int>(rq.kobj_data) != ipc::current_task() || (flavor != 9 && flavor != 10)) {
        ILOG(kMissing, "mach_vm_region task %llu flavor %d", (unsigned long long)rq.kobj_data, flavor);
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint64_t lo = 0, hi = 0, off = 0;
      int prot = 0;
      bool shared = false;
      int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
      if (fd >= 0) {
        static thread_local char text[1 << 16];
        static thread_local char line[512];
        size_t have = 0, ll = 0;
        bool found = false;
        while (!found) {
          ssize_t got = read(fd, text, sizeof text);
          if (got <= 0) break;
          have = static_cast<size_t>(got);
          for (size_t i = 0; i < have && !found; ++i) {
            if (text[i] != '\n') { if (ll < sizeof line - 1) line[ll++] = text[i]; continue; }
            line[ll] = 0;
            ll = 0;
            unsigned long long a = 0, b2 = 0, o = 0;
            char perm[8] = {};
            if (sscanf(line, "%llx-%llx %7s %llx", &a, &b2, perm, &o) != 4) continue;
            if (b2 <= want || b2 <= vm::kGuestLo || a >= vm::guest_hi()) continue;
            if (perm[0] == '-' && perm[1] == '-' && perm[2] == '-') continue;
            lo = a < vm::kGuestLo ? vm::kGuestLo : a;
            hi = b2;
            off = o;
            prot = (perm[0] == 'r' ? 1 : 0) | (perm[1] == 'w' ? 2 : 0) | (perm[2] == 'x' ? 4 : 0);
            prot = memobj::logical_prot(lo, prot);
            shared = perm[3] == 's';
            found = true;
          }
        }
        close(fd);
      }
      if (!hi) { n = r.simple(1); return 0; }  // KERN_INVALID_ADDRESS: nothing above
      ReplySpec sp;
      sp.ports.push_back(0);  // object_name: always null
      sp.u64(lo);
      sp.u64(hi - lo);
      // vm_region_basic_info_64 (packed, 36 bytes): protection, max_protection, inheritance,
      // shared, reserved, offset, behavior, user_wired_count. Flavor 10 is the 32-bit form.
      uint32_t words = flavor == 9 ? 9 : 8;
      if (cnt < words) words = cnt;
      uint8_t info[36] = {};
      int32_t v32[5] = {prot, 7, 1 /*VM_INHERIT_COPY*/, shared, 0};
      memcpy(info, v32, 20);
      if (flavor == 9) memcpy(info + 20, &off, 8);
      else { uint32_t o32 = static_cast<uint32_t>(off); memcpy(info + 20, &o32, 4); }
      sp.u32(words);
      sp.append(info, words * 4);
      n = r.spec(sp);
      return 0;
    }
    case gen::MIG_mach_vm_copy: {
      // (source_address, size, dest_address), in the caller's own address space
      uint64_t src = arg<uint64_t>(rq, 0), size = arg<uint64_t>(rq, 8), dst = arg<uint64_t>(rq, 16);
      if (static_cast<int>(rq.kobj_data) != ipc::current_task() || !vm::range_in_guest(src, size) ||
          !vm::range_in_guest(dst, size)) {
        ILOG(kMissing, "mach_vm_copy task %llu %#llx+%#llx -> %#llx: not this task's memory",
             (unsigned long long)rq.kobj_data, (unsigned long long)src, (unsigned long long)size,
             (unsigned long long)dst);
        n = r.simple(1);  // KERN_INVALID_ADDRESS
        return 0;
      }
      int kr = memobj::vm_copy(src, size, dst);
      n = r.simple(kr);
      return 0;
    }
    case gen::MIG_mach_port_get_refs: {
      if (kind != Kobj::kTask) {
        n = r.simple(KERN_INVALID_ARGUMENT);
        return 0;
      }
      uint32_t refs = 0;
      int kr = ipc::port_get_refs(static_cast<int>(rq.kobj_data), arg<uint32_t>(rq, 0),
                                  arg<uint32_t>(rq, 4), &refs);
      n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, &refs, sizeof refs);
      return 0;
    }
    case gen::MIG_mach_port_extract_right: {
      // (name, msgt_name) -> the right, taken from the caller's space as a message would
      // (MOVE_RECEIVE, MAKE_SEND, COPY_SEND, ...) and handed back in the reply.
      uint32_t name = arg<uint32_t>(rq, 0), disp = arg<uint32_t>(rq, 4);
      if (static_cast<int>(rq.kobj_data) != ipc::current_task()) { n = r.simple(KERN_INVALID_ARGUMENT); return 0; }
      n = r.ports(&name, &disp, 1);
      return 0;
    }
    case gen::MIG_mach_vm_read: {
      // (address, size) -> data (out-of-line copy), dataCnt; the target task's memory
      uint64_t addr = arg<uint64_t>(rq, 0), size = arg<uint64_t>(rq, 8);
      int32_t hp = proc::host_pid_of(ipc::pid_of_task(static_cast<int>(rq.kobj_data)));
      if (hp < 0 || !size || size > (64u << 20)) { n = r.simple(KERN_INVALID_ARGUMENT); return 0; }
      static thread_local std::vector<uint8_t> buf;
      buf.assign(size, 0);
      struct iovec l{buf.data(), size}, rm{reinterpret_cast<void*>(addr), size};
      if (process_vm_readv(hp, &l, 1, &rm, 1, 0) != static_cast<ssize_t>(size)) {
        n = r.simple(1);  // KERN_INVALID_ADDRESS
        return 0;
      }
      ReplySpec sp;
      sp.has_ool = true;
      sp.ool = buf.data();
      sp.ool_len = static_cast<uint32_t>(size);
      uint32_t cnt = static_cast<uint32_t>(size);
      sp.payload.assign(reinterpret_cast<uint8_t*>(&cnt), reinterpret_cast<uint8_t*>(&cnt) + 4);
      n = r.spec(sp);
      return 0;
    }
    case gen::MIG_mach_port_get_context_from_user: {
      // (name) -> context (this task's own ports)
      uint64_t ctx = 0;
      int kr = ipc::port_get_context(arg<uint32_t>(rq, 0), &ctx);
      n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, &ctx, 8);
      return 0;
    }
    case gen::MIG_mach_port_set_context: {
      // (name: u32, context: u64 at offset 4 after NDR)
      n = r.simple(ipc::port_set_context(arg<uint32_t>(rq, 0), arg<uint64_t>(rq, 4)));
      return 0;
    }
    case gen::MIG_host_request_notification:  // calendar changes: never sent here
      n = r.simple(KERN_SUCCESS);
      return 0;
    case gen::MIG_clock_get_time: {
      struct timespec ts;
      clock_gettime(CLOCK_MONOTONIC, &ts);
      uint32_t v[2] = {static_cast<uint32_t>(ts.tv_sec), static_cast<uint32_t>(ts.tv_nsec)};
      n = r.simple(KERN_SUCCESS, v, 8);
      return 0;
    }
    // A garbage collector stopping the world (Boehm GC in Unity's IL2CPP): the thread is the
    // one the message was sent to, named by the port in the sender's space (this process's).
    case gen::MIG_thread_suspend:
      n = r.simple(thread_suspend_port(rq.remote));
      return 0;
    case gen::MIG_thread_resume:
      n = r.simple(thread_resume_port(rq.remote));
      return 0;
    case gen::MIG_thread_get_state_to_user: {
      // (flavor, old_stateCnt) -> old_stateCnt, old_state[old_stateCnt]
      uint32_t flavor = arg<uint32_t>(rq, 0), count = arg<uint32_t>(rq, 4);
      uint32_t reply[1 + 70] = {};
      if (count > 70) count = 70;
      int kr = thread_get_state_port(rq.remote, flavor, reply + 1, &count);
      reply[0] = count;
      n = kr ? r.simple(kr) : r.simple(KERN_SUCCESS, reply, 4 * (1 + count));
      return 0;
    }
    case gen::MIG_thread_info: {
      // (flavor, thread_info_outCnt) -> thread_info_outCnt, thread_info_out[...]
      int32_t flavor = arg<int32_t>(rq, 0);
      uint32_t cnt = arg<uint32_t>(rq, 4);
      if (cnt > 32) cnt = 32;
      int32_t info[32];
      int kr = thread_info_port(rq.remote, flavor, info, &cnt);
      if (kr) {
        n = r.simple(kr);
      } else {
        uint8_t payload[4 + 32 * 4];
        memcpy(payload, &cnt, 4);
        memcpy(payload + 4, info, cnt * 4);
        n = r.simple(KERN_SUCCESS, payload, 4 + cnt * 4);
      }
      return 0;
    }
    case gen::MIG_thread_policy_get: {
      // (flavor, count, get_default) -> policy_info[count], get_default. Policies set
      // are not kept (thread_policy_set is a hint here), so every thread is a timeshare
      // thread with nothing set. get_default comes back true where XNU sets it: for a
      // policy the thread does not have (CoreAudio reads "this is a real-time thread"
      // from THREAD_EXTENDED_POLICY coming back as a default).
      uint32_t flavor = arg<uint32_t>(rq, 0), want = arg<uint32_t>(rq, 4), get_default = arg<uint32_t>(rq, 8);
      uint32_t info[5] = {};
      uint32_t cnt;
      switch (flavor) {
        case 1: cnt = 1; info[0] = 1; break;  // THREAD_EXTENDED_POLICY: timeshare
        case 2: case 10:  // THREAD_TIME_CONSTRAINT(_WITH_PRIORITY)_POLICY: not real-time, the defaults
          cnt = flavor == 2 ? 4 : 5;
          get_default = 1;
          info[1] = 120000;  // half a quantum (10 ms) of computation, in timebase units
          info[2] = 240000;
          info[3] = 1;  // preemptible
          info[4] = 97;  // BASEPRI_RTQUEUES
          break;
        case 3: case 4: case 5: case 7: case 8: cnt = 1; break;  // PRECEDENCE, AFFINITY, BACKGROUND, LATENCY_QOS, THROUGHPUT_QOS
        case 9: cnt = 2; break;  // THREAD_QOS_POLICY: unspecified
        default: cnt = 0; break;
      }
      if (!cnt || (want < cnt && flavor != 1)) {
        n = r.simple(4 /*KERN_INVALID_ARGUMENT*/);
        return 0;
      }
      if (want < cnt) cnt = want;
      uint32_t reply[7] = {cnt};
      memcpy(reply + 1, info, 4 * cnt);
      reply[1 + cnt] = get_default;
      n = r.simple(KERN_SUCCESS, reply, 4 * (cnt + 2));
      return 0;
    }
    default:
      break;
  }
  // Routines that only need success: set-calls and policy hints.
  switch (rq.id) {
    case gen::MIG_mach_port_assert_attributes:  // launchd checks its service ports' attributes
    case gen::MIG_thread_policy_set:
    case gen::MIG_thread_policy:
    case gen::MIG_mach_port_set_attributes:
      n = r.simple(KERN_SUCCESS);
      return 0;
    default:
      break;
  }
  ILOG(kMissing, "MIG %u %s on kobject %d", rq.id, routine_name(rq.id), static_cast<int>(kind));
  n = r.simple(MIG_BAD_ID);
  (void)c;
  (void)KERN_NOT_SUPPORTED;
  return 0;
}

void reset_after_fork() {
  new (&g_reclaim_lock) std::mutex();
  g_reclaim_addr = 0;
  g_reclaim_size = 0;
  g_reclaim_max_len = 0;
}

}  // namespace idroid::mig
