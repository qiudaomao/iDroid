// SPDX-License-Identifier: GPL-3.0-or-later

// sysctl: the values an iPhone 14 (iPhone14,7, D27AP, A15) on iOS 27.2.1 (24B156) reports,
// with host counts for CPUs and memory, and the device and system of the root (identity.h).
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <sys/socket.h>
#include <sys/sysinfo.h>
#include <sys/uio.h>
#include <unistd.h>

#include <cstring>
#include <ctime>
#include <string>
#include <vector>

#include "commpage.h"
#include "darwin.h"
#include "identity.h"
#include "log.h"
#include "memobj.h"
#include "proc.h"
#include "trap.h"
#include "vm.h"

namespace idroid { extern char g_exe_path[1024]; }

namespace idroid::trap {
Sys resolve4(const uint64_t* a);
namespace {

namespace d = idroid::darwin;

enum class T { kStr, kI32, kI64, kOpaque };

struct Value {
  T type;
  const char* s = nullptr;
  int64_t i = 0;
  const void* p = nullptr;
  size_t len = 0;
};

using Getter = Value (*)();

struct Entry {
  const char* name;
  int oid[4];  // CTL_* numbers for the classic MIBs; {0} -> synthetic OID from the index
  Getter get;
};

int ncpu() { return static_cast<int>(sysconf(_SC_NPROCESSORS_CONF)); }
int64_t memsize() {
  struct sysinfo si;
  sysinfo(&si);
  return static_cast<int64_t>(si.totalram) * si.mem_unit;
}

Value str(const char* s) { return {T::kStr, s}; }
Value i32(int64_t v) { return {T::kI32, nullptr, v}; }
Value i64(int64_t v) { return {T::kI64, nullptr, v}; }

struct timeval32x { int64_t sec; int32_t usec; int32_t pad; };
timeval32x g_boottime;
const timeval32x kZeroTimeval{};

bool g_macos = false;
const Entry kEntries[] = {
    {"kern.ostype", {1, 1}, [] { return str("Darwin"); }},
    {"kern.osrelease", {1, 2}, [] { return str("27.2.0"); }},
    {"kern.osrevision", {1, 3}, [] { return i32(199506); }},
    {"kern.version", {1, 4}, [] { return str(identity::get().kern_version); }},
    {"kern.maxvnodes", {1, 5}, [] { return i32(150000); }},
    {"kern.maxproc", {1, 6}, [] { return i32(2000); }},
    {"kern.maxfiles", {1, 7}, [] { return i32(150000); }},
    {"kern.argmax", {1, 8}, [] { return i32(1048576); }},
    {"kern.securelevel", {1, 9}, [] { return i32(0); }},
    {"kern.hostname", {1, 10}, [] { return str(identity::get().hostname); }},
    {"kern.hostid", {1, 11}, [] { return i32(0); }},
    {"kern.wq_max_threads", {0}, [] { return i32(512); }},
    {"kern.wq_max_constrained_threads", {0}, [] { return i32(64); }},
    {"kern.boottime", {1, 21}, [] { return Value{T::kOpaque, nullptr, 0, &g_boottime, 16}; }},
    {"kern.waketime", {0}, [] { return Value{T::kOpaque, nullptr, 0, &kZeroTimeval, 16}; }},
    {"kern.maxfilesperproc", {1, 29}, [] { return i32(10240); }},
    {"kern.maxprocperuid", {1, 30}, [] { return i32(1000); }},
    {"kern.usrstack64", {1, 59}, [] { return i64(0x170000000); }},
    {"kern.osversion", {1, 65}, [] { return str(identity::get().os_build); }},
    {"kern.safeboot", {1, 66}, [] { return i32(0); }},
    {"kern.netboot", {0}, [] { return i32(0); }},
    {"kern.serverperfmode", {0}, [] { return i32(0); }},
    {"kern.bootuuid", {0}, [] { return str("6B0E3C9A-1D27-4F2A-9C11-D27A00000002"); }},
    {"hw.optional.x86_64", {0}, [] { return i32(0); }},
    {"hw.use_kernelmanagerd", {0}, [] { return i32(0); }},
    {"kern.osproductversion", {0}, [] { return str(identity::get().os_version); }},
    {"kern.osproductversioncompat", {0}, [] { return str(g_macos ? "10.16" : identity::get().os_version); }},
    {"kern.iossupportversion", {0}, [] { return str(identity::get().os_version); }},
    {"kern.osreleasetype", {0}, [] { return str("User"); }},
    {"kern.secure_kernel", {0}, [] { return i32(1); }},
    // Report a virtualized environment on macOS (so SkyLight / QuartzCore select 8-bit BGRA /
    // RGBA16Float rather than 2-plane RGB10A8_2P_XR10) and for bluetoothd (so it selects its
    // built-in APPLE_VIRTUAL controller paired with transport-encoding 0x0a in kernel/iokit.cpp).
    {"kern.hv_vmm_present", {0}, [] {
       return i32(g_macos || strcmp(idroid::g_exe_path, "/usr/sbin/bluetoothd") == 0 ? 1 : 0);
     }},
    {"kern.willshutdown", {0}, [] { return i32(0); }},
    {"kern.development", {0}, [] { return i32(0); }},
    {"kern.num_tasks", {0}, [] { return i32(4096); }},
    {"kern.num_threads", {0}, [] { return i32(20480); }},
    {"kern.uuid", {0}, [] { return str("2E2AB47B-9C29-3D5B-9F11-2F6E6C2C1A27"); }},
    {"kern.bootsessionuuid", {0}, [] { return str("6F1B2B7C-34A4-4E0C-9B0A-1D4D8E2A9C10"); }},
    {"kern.osvariant_status", {0}, [] { return i64(0); }},
    {"kern.dyld_system_flags", {0}, [] { return i64(0); }},
    {"kern.monotonicclock", {0}, [] { return i32(1); }},
    // The RTC's clock, as CoreTime reads it: microseconds, and its resolution.
    {"kern.monotonicclock_usecs", {0}, [] {
       struct timespec ts;
       clock_gettime(CLOCK_REALTIME, &ts);
       return i64(int64_t{ts.tv_sec} * 1000000 + ts.tv_nsec / 1000);
     }},
    {"kern.monotonicclock_rate_usecs", {0}, [] { return i32(1); }},
    {"kern.tcsm_available", {0}, [] { return i32(0); }},
    {"kern.exclaves_status", {0}, [] { return i32(0xFF); }},  // EXCLAVES_STATUS_NOT_SUPPORTED
    {"kern.exclaves_relaxed_requirements", {0}, [] { return i32(1); }},
    {"kern.initproc_spawned", {0}, [] { return i32(1); }},
    {"kern.minimalboot", {0}, [] { return i32(0); }},
    {"kern.bootargs", {0}, [] { return str(""); }},
    {"kern.osbuildconfig", {0}, [] { return str("user"); }},
    {"kern.dyld_flags", {0}, [] { return i64(0); }},
    {"hw.osenvironment", {0}, [] { return str(""); }},
    {"hw.target", {0}, [] { return str(identity::get().board); }},
    {"hw.jetsam_properties_product_type", {0}, [] { return str(identity::get().target_type); }},
    {"hw.ephemeral_storage", {0}, [] { return i32(0); }},
    {"hw.features.allows_security_research", {0}, [] { return i32(0); }},
    {"security.mac.lockdown_mode_state", {0}, [] { return i32(0); }},
    {"security.mac.lockdown_mode_state_public", {0}, [] { return i32(0); }},
    {"kern.prng.user_reseed_count", {0}, [] { return i64(0); }},
    {"vm.ecc.enabled", {0}, [] { return i32(0); }},
    {"kern.bootobjectspath", {0}, [] { return str(""); }},
    {"kern.memorystatus_level", {0}, [] { return i32(80); }},
    {"hw.machine", {6, 1}, [] { return str(g_macos ? "arm64" : identity::get().machine); }},
    {"hw.model", {6, 2}, [] { return str(g_macos ? identity::get().machine : identity::get().board); }},
    {"hw.ncpu", {6, 3}, [] { return i32(ncpu()); }},
    {"hw.byteorder", {6, 4}, [] { return i32(1234); }},
    {"hw.physmem", {6, 5}, [] { return i32(memsize() > 0x7fffffff ? 0x7fffffff : memsize()); }},
    {"hw.usermem", {6, 6}, [] { return i32(memsize() > 0x7fffffff ? 0x7fffffff : memsize()); }},
    {"hw.pagesize", {6, 7}, [] { return i64(16384); }},
    {"hw.memsize", {6, 24}, [] { return i64(memsize()); }},
    {"hw.availcpu", {6, 25}, [] { return i32(ncpu()); }},
    {"hw.activecpu", {0}, [] { return i32(ncpu()); }},
    {"hw.physicalcpu", {0}, [] { return i32(ncpu()); }},
    {"hw.physicalcpu_max", {0}, [] { return i32(ncpu()); }},
    {"hw.logicalcpu", {0}, [] { return i32(ncpu()); }},
    {"hw.logicalcpu_max", {0}, [] { return i32(ncpu()); }},
    {"hw.cputype", {0}, [] { return i32(0x0100000C); }},
    {"hw.cpusubtype", {0}, [] { return i32(2); }},
    {"hw.cpu64bit_capable", {0}, [] { return i32(1); }},
    {"hw.cpufamily", {0}, [] { return i32(static_cast<int32_t>(0xda33d83du)); }},
    {"hw.cpusubfamily", {0}, [] { return i32(2); }},
    {"hw.cachelinesize", {0}, [] { return i64(128); }},
    {"hw.l1icachesize", {0}, [] { return i64(131072); }},
    {"hw.l1dcachesize", {0}, [] { return i64(65536); }},
    {"hw.l2cachesize", {0}, [] { return i64(4194304); }},
    {"hw.tbfrequency", {0}, [] { return i64(commpage::kFrequency); }},
    {"hw.pagesize32", {0}, [] { return i64(16384); }},
    {"hw.targettype", {0}, [] { return str(identity::get().target_type); }},
    {"hw.product", {0}, [] { return str(identity::get().machine); }},
    {"hw.nperflevels", {0}, [] { return i32(1); }},
    {"hw.perflevel0.physicalcpu", {0}, [] { return i32(ncpu()); }},
    {"hw.perflevel0.logicalcpu", {0}, [] { return i32(ncpu()); }},
    {"hw.perflevel0.physicalcpu_max", {0}, [] { return i32(ncpu()); }},
    {"hw.perflevel0.logicalcpu_max", {0}, [] { return i32(ncpu()); }},
    {"hw.optional.arm64", {0}, [] { return i32(1); }},
    {"hw.optional.neon", {0}, [] { return i32(1); }},
    {"hw.optional.floatingpoint", {0}, [] { return i32(1); }},
    {"hw.optional.armv8_crc32", {0}, [] { return i32(1); }},
    {"hw.optional.arm.FEAT_LSE", {0}, [] { return i32(1); }},
    {"hw.optional.arm.FEAT_SME", {0}, [] { return i32(0); }},
    {"hw.optional.arm.FEAT_SME2", {0}, [] { return i32(0); }},
    {"hw.optional.arm.FEAT_PAuth", {0}, [] { return i32(1); }},
    {"hw.optional.amx_version", {0}, [] { return i32(0); }},
    {"vm.memory_pressure", {0}, [] { return i32(0); }},
    {"vm.page_free_count", {0}, [] { return i32(100000); }},
    {"vm.vm_page_free_target", {0}, [] { return i32(4000); }},
    {"vm.shared_region_pager_reclaimed", {0}, [] { return i32(0); }},
    {"vm.malloc_ranges", {0}, [] { return str("0x400000000:0x500000000 0x780000000:0xfc0000000"); }},
    {"machdep.wake_abstime", {0}, [] { return i64(0); }},
    {"machdep.wake_conttime", {0}, [] { return i64(0); }},
    {"security.mac.amfi.developer_mode_status", {0}, [] { return i32(1); }},
    {"security.mac.sandbox.sentinel", {0}, [] { return str(".sb-00000000"); }},
};
constexpr int kCount = sizeof kEntries / sizeof kEntries[0];
constexpr int kSyntheticBase = 0x1000;  // OIDs {kSyntheticBase + index}

const Entry* by_name(const char* n, size_t len) {
  // On macOS, returning ENOENT for vm.malloc_ranges makes libmalloc run without
  // VM user-range voids (same as macOS-DroidVM's malloc-ranges-off=1).
  if (g_macos && len == 16 && memcmp(n, "vm.malloc_ranges", 16) == 0) return nullptr;
  if (!g_macos && len == 22 && memcmp(n, "kern.iossupportversion", 22) == 0) return nullptr;
  for (const auto& e : kEntries)
    if (strlen(e.name) == len && memcmp(e.name, n, len) == 0) return &e;
  return nullptr;
}

const Entry* by_oid(const int* oid, unsigned n) {
  if (n == 1 && oid[0] >= kSyntheticBase && oid[0] < kSyntheticBase + kCount)
    return &kEntries[oid[0] - kSyntheticBase];
  if (n != 2) return nullptr;
  for (const auto& e : kEntries)
    if (e.oid[0] == oid[0] && e.oid[1] == oid[1]) return &e;
  return nullptr;
}

Sys read_value(const Entry& e, uint64_t oldp, uint64_t oldlenp) {
  Value v = e.get();
  int32_t i32v = static_cast<int32_t>(v.i);
  const void* src;
  size_t len;
  switch (v.type) {
    case T::kStr: src = v.s; len = strlen(v.s) + 1; break;
    case T::kI32: src = &i32v; len = 4; break;
    case T::kI64: src = &v.i; len = 8; break;
    default: src = v.p; len = v.len; break;
  }
  if (!oldlenp) return Sys::ok();
  uint64_t cap;
  memcpy(&cap, reinterpret_cast<void*>(oldlenp), 8);
  // XNU's sysctl_io_number: a 64-bit number read into an int when it fits in one
  // (getpagesize reads hw.pagesize that way).
  if (v.type == T::kI64 && oldp && cap == 4 && v.i == static_cast<int64_t>(i32v)) {
    src = &i32v;
    len = 4;
  }
  if (oldp) {
    if (cap < len && v.type != T::kStr) return Sys::fail(d::ENOMEM_);
    size_t n = cap < len ? cap : len;
    memcpy(reinterpret_cast<void*>(oldp), src, n);
    if (cap < len) {
      memcpy(reinterpret_cast<void*>(oldlenp), &n, 8);
      return Sys::fail(d::ENOMEM_);
    }
  }
  uint64_t l = len;
  memcpy(reinterpret_cast<void*>(oldlenp), &l, 8);
  return Sys::ok();
}

// Values the guest sets for names this table does not know (hw.mempath, ...): kept so
// that a later read returns them.
struct Dyn { char name[96]; uint8_t val[256]; uint32_t len; bool set; };
constexpr int kDynBase = 0x2000;  // OIDs {kDynBase + index} for these
constexpr int kResolve4Oid = 0x1fff;  // net.idroid.resolve4 (bypassing g_dyn)
constexpr char kResolve4Name[] = "net.idroid.resolve4";
Dyn g_dyn[64];
int g_ndyn;

Dyn* dyn_find(const char* n, size_t len) {
  for (int i = 0; i < g_ndyn; ++i)
    if (strlen(g_dyn[i].name) == len && memcmp(g_dyn[i].name, n, len) == 0) return &g_dyn[i];
  return nullptr;
}

Sys dyn_read(const Dyn& dv, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return Sys::ok();
  uint64_t cap;
  memcpy(&cap, reinterpret_cast<void*>(oldlenp), 8);
  if (oldp) {
    if (cap < dv.len) return Sys::fail(d::ENOMEM_);
    memcpy(reinterpret_cast<void*>(oldp), dv.val, dv.len);
  }
  uint64_t l = dv.len;
  memcpy(reinterpret_cast<void*>(oldlenp), &l, 8);
  return Sys::ok();
}

}  // namespace

// The guest's memory as XNU's copyin/copyout reach it: an address not mapped (writable, for
// a write) is EFAULT for the caller, not a fault in ikernel. A copy-on-write snapshot is
// write-protected until written (memobj::prepare_write).
// Only the guest's range counts: ikernel's own memory is mapped in the same process.
bool copy_in(void* dst, uint64_t src, size_t n) {
  if (!vm::range_in_guest(src, n)) return false;
  iovec local{dst, n}, remote{reinterpret_cast<void*>(src), n};
  return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(n);
}

bool copy_out(uint64_t dst, const void* src, size_t n) {
  if (!vm::range_in_guest(dst, n)) return false;
  iovec local{const_cast<void*>(src), n}, remote{reinterpret_cast<void*>(dst), n};
  auto write = [&] { return process_vm_writev(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(n); };
  return write() || (memobj::prepare_write(dst, n) && write());
}

namespace {

// KERN_PROC_PID: struct kinfo_proc (LP64, 648 bytes on arm64).
// Layout: XNU bsd/sys/sysctl.h (kinfo_proc, eproc) and bsd/sys/proc.h (extern_proc),
// as used by the Darwin 27.2 (xnu-13432.42.3) guest. Fill the fields programs read:
// the pid, the name (powerlogd runs only if its parent's is launchd's), the parent, the ids.
// A pid not in the table reads as no process: length 0.
Sys kern_proc_pid(int32_t pid, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  constexpr size_t kSize = 648;
  proc::Info info;
  uint64_t len = proc::info_of_pid(pid, &info) ? kSize : 0;
  if (oldp && len) {
    uint64_t cap;
    if (!copy_in(&cap, oldlenp, sizeof cap)) return Sys::fail(d::EFAULT_);
    if (cap < kSize) {
      len = 0;
      if (!copy_out(oldlenp, &len, sizeof len)) return Sys::fail(d::EFAULT_);
      return Sys::fail(d::ENOMEM_);
    }
    uint8_t b[kSize] = {};
    auto put = [&](size_t off, uint32_t v) { memcpy(b + off, &v, 4); };
    put(32, 0x4);                   // p_flag: P_LP64
    b[36] = info.exited ? 5 : 2;    // p_stat: SZOMB until its parent reaps it, else SRUN
    put(40, static_cast<uint32_t>(pid));
    memcpy(b + 243, info.comm, sizeof info.comm);  // p_comm
    const proc::Cred& cr = info.cred;
    put(392, cr.ruid);  // e_pcred
    put(396, cr.svuid);
    put(400, cr.rgid);
    put(404, cr.svgid);
    put(420, cr.euid);  // e_ucred.cr_uid
    const uint16_t group_count = 1;
    memcpy(b + 424, &group_count, sizeof group_count);  // e_ucred.cr_ngroups
    put(428, cr.egid);  // e_ucred.cr_groups[0]
    put(560, static_cast<uint32_t>(info.ppid));  // e_ppid
    put(564, proc::kProcessGroup);              // e_pgid
    if (!copy_out(oldp, b, kSize)) return Sys::fail(d::EFAULT_);
  }
  if (!copy_out(oldlenp, &len, sizeof len)) return Sys::fail(d::EFAULT_);
  return Sys::ok();
}

// CTL_NET (4), PF_ROUTE (17), 0, af, NET_RT_IFLIST (3) / NET_RT_IFLIST2 (6), flags.
// Feeds Darwin's getifaddrs() with the host's network interfaces formatted as XNU routing
// messages (RTM_IFINFO/RTM_IFINFO2 + RTM_NEWADDR, 4-byte sockaddr alignment).
uint32_t linux_to_darwin_ifflags(unsigned f) {
  uint32_t out = 0;
  if (f & IFF_UP) out |= 0x1;            // IFF_UP
  if (f & IFF_BROADCAST) out |= 0x2;     // IFF_BROADCAST
  if (f & IFF_LOOPBACK) out |= 0x8;      // IFF_LOOPBACK
  if (f & IFF_POINTOPOINT) out |= 0x10;  // IFF_POINTOPOINT
  if (f & IFF_RUNNING) out |= 0x40;      // IFF_RUNNING
  if (f & IFF_MULTICAST) out |= 0x8000;  // IFF_MULTICAST
  return out;
}

std::string darwin_ifname(const char* name) {
  if (!name || !name[0]) return "en0";
  if (strcmp(name, "lo") == 0) return "lo0";
  if (strncmp(name, "wlan", 4) == 0) return std::string("en") + (name + 4);
  if (strncmp(name, "rmnet_data", 10) == 0) return std::string("pdp_ip") + (name + 10);
  if (strncmp(name, "rmnet", 5) == 0) return std::string("pdp_ip") + (name + 5);
  return name;
}

struct HostIfAddr {
  uint8_t family;  // Darwin AF_INET (2) or AF_INET6 (30)
  uint8_t addr[16];
  uint8_t mask[16];
  uint8_t brd[16];
  bool has_mask = false;
  bool has_brd = false;
  uint32_t scope_id = 0;
};

struct HostIface {
  std::string name;
  uint32_t flags = 0;
  uint16_t index = 0;
  std::vector<HostIfAddr> addrs;
};

void append_bytes(std::vector<uint8_t>& out, const void* p, size_t n) {
  const auto* b = static_cast<const uint8_t*>(p);
  out.insert(out.end(), b, b + n);
}

void append_darwin_sa(std::vector<uint8_t>& out, uint8_t family, const uint8_t* addr, uint32_t scope) {
  if (family == 2) {  // AF_INET (16 bytes)
    uint8_t sa[16] = {};
    sa[0] = 16;
    sa[1] = 2;
    memcpy(sa + 4, addr, 4);
    append_bytes(out, sa, sizeof sa);
  } else {  // AF_INET6 (28 bytes)
    uint8_t sa[28] = {};
    sa[0] = 28;
    sa[1] = 30;  // Darwin AF_INET6
    memcpy(sa + 8, addr, 16);
    memcpy(sa + 24, &scope, 4);
    append_bytes(out, sa, sizeof sa);
  }
}

Sys net_rt_iflist(int af, int op, uint64_t oldp, uint64_t oldlenp) {
  if (!oldlenp) return oldp ? Sys::fail(d::EFAULT_) : Sys::ok();
  std::vector<HostIface> ifaces;
  auto find_or_add = [&](const std::string& name, uint32_t flags) -> HostIface& {
    for (auto& iface : ifaces)
      if (iface.name == name) { iface.flags |= flags; return iface; }
    HostIface h;
    h.name = name;
    h.flags = flags;
    h.index = static_cast<uint16_t>(ifaces.size() + 1);
    ifaces.push_back(std::move(h));
    return ifaces.back();
  };

  struct ifaddrs* head = nullptr;
  if (::getifaddrs(&head) == 0 && head) {
    for (struct ifaddrs* cur = head; cur; cur = cur->ifa_next) {
      if (!cur->ifa_name) continue;
      std::string name = darwin_ifname(cur->ifa_name);
      uint32_t flags = linux_to_darwin_ifflags(cur->ifa_flags);
      HostIface& iface = find_or_add(name, flags);
      if (!cur->ifa_addr) continue;
      if (cur->ifa_addr->sa_family == AF_INET) {
        HostIfAddr a{};
        a.family = 2;
        memcpy(a.addr, &reinterpret_cast<const sockaddr_in*>(cur->ifa_addr)->sin_addr, 4);
        if (cur->ifa_netmask && cur->ifa_netmask->sa_family == AF_INET) {
          memcpy(a.mask, &reinterpret_cast<const sockaddr_in*>(cur->ifa_netmask)->sin_addr, 4);
        } else if (flags & 0x8) {
          a.mask[0] = 255;
        } else {
          a.mask[0] = 255; a.mask[1] = 255; a.mask[2] = 255; a.mask[3] = 0;
        }
        a.has_mask = true;
        if ((flags & 0x2) && cur->ifa_broadaddr && cur->ifa_broadaddr->sa_family == AF_INET) {
          memcpy(a.brd, &reinterpret_cast<const sockaddr_in*>(cur->ifa_broadaddr)->sin_addr, 4);
        } else if ((flags & 0x10) && cur->ifa_dstaddr && cur->ifa_dstaddr->sa_family == AF_INET) {
          memcpy(a.brd, &reinterpret_cast<const sockaddr_in*>(cur->ifa_dstaddr)->sin_addr, 4);
        } else if (flags & (0x8 | 0x10)) {
          memcpy(a.brd, a.addr, 4);
        } else {
          for (int k = 0; k < 4; ++k) a.brd[k] = static_cast<uint8_t>((a.addr[k] & a.mask[k]) | ~a.mask[k]);
        }
        a.has_brd = true;
        iface.addrs.push_back(a);
      } else if (cur->ifa_addr->sa_family == AF_INET6) {
        const auto* s6 = reinterpret_cast<const sockaddr_in6*>(cur->ifa_addr);
        HostIfAddr a{};
        a.family = 30;  // Darwin AF_INET6
        memcpy(a.addr, &s6->sin6_addr, 16);
        a.scope_id = s6->sin6_scope_id ? iface.index : 0;
        if (cur->ifa_netmask && cur->ifa_netmask->sa_family == AF_INET6) {
          memcpy(a.mask, &reinterpret_cast<const sockaddr_in6*>(cur->ifa_netmask)->sin6_addr, 16);
          a.has_mask = true;
        }
        iface.addrs.push_back(a);
      }
    }
    ::freeifaddrs(head);
  }

  // Fallback if Android SELinux restricted getifaddrs(): always provide lo0 + active en0.
  bool has_non_loopback_v4 = false;
  for (const auto& iface : ifaces)
    if (!(iface.flags & 0x8))
      for (const auto& a : iface.addrs)
        if (a.family == 2) has_non_loopback_v4 = true;
  if (ifaces.empty()) {
    HostIface& lo = find_or_add("lo0", 0x1 | 0x8 | 0x40 | 0x8000);
    HostIfAddr a{};
    a.family = 2;
    a.addr[0] = 127; a.addr[3] = 1;
    a.mask[0] = 255;
    a.has_mask = true;
    memcpy(a.brd, a.addr, 4);
    a.has_brd = true;
    lo.addrs.push_back(a);
  }
  if (!has_non_loopback_v4) {
    int s = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (s >= 0) {
      sockaddr_in dst{};
      dst.sin_family = AF_INET;
      dst.sin_port = htons(53);
      dst.sin_addr.s_addr = htonl(0x08080808u);
      sockaddr_in local{};
      socklen_t slen = sizeof local;
      if (::connect(s, reinterpret_cast<sockaddr*>(&dst), sizeof dst) == 0 &&
          ::getsockname(s, reinterpret_cast<sockaddr*>(&local), &slen) == 0 &&
          local.sin_addr.s_addr != 0 && local.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) {
        HostIface& en0 = find_or_add("en0", 0x1 | 0x2 | 0x40 | 0x8000);
        HostIfAddr a{};
        a.family = 2;
        memcpy(a.addr, &local.sin_addr, 4);
        a.mask[0] = 255; a.mask[1] = 255; a.mask[2] = 255; a.mask[3] = 0;
        a.has_mask = true;
        memcpy(a.brd, a.addr, 3); a.brd[3] = 255;
        a.has_brd = true;
        en0.addrs.push_back(a);
      }
      ::close(s);
    }
  }

  const bool list2 = (op == 6);  // NET_RT_IFLIST2 -> RTM_IFINFO2 (18), header 160 B; else RTM_IFINFO (14), 112 B
  const size_t ifm_hdr_sz = list2 ? 160 : 112;
  std::vector<uint8_t> out;
  out.reserve(4096);

  for (const auto& iface : ifaces) {
    // RTM_IFINFO / RTM_IFINFO2 + sockaddr_dl
    size_t nlen = iface.name.size() > 15 ? 15 : iface.name.size();
    size_t sdl_len = (8 + nlen + 3) & ~size_t{3};
    if (sdl_len < 20) sdl_len = 20;
    uint16_t msglen = static_cast<uint16_t>(ifm_hdr_sz + sdl_len);
    uint8_t hdr[160] = {};
    memcpy(hdr + 0, &msglen, 2);
    hdr[2] = 5;                       // RTM_VERSION
    hdr[3] = list2 ? 18 : 14;         // RTM_IFINFO2 / RTM_IFINFO
    uint32_t addrs_mask = 0x10;       // RTA_IFP
    memcpy(hdr + 4, &addrs_mask, 4);
    memcpy(hdr + 8, &iface.flags, 4);
    memcpy(hdr + 12, &iface.index, 2);
    // ifi_type inside if_data (offset 16 for if_msghdr, offset 32 for if_msghdr2)
    hdr[list2 ? 32 : 16] = (iface.flags & 0x8) ? 0x18 /* IFT_LOOP */ : 0x06 /* IFT_ETHER */;
    append_bytes(out, hdr, ifm_hdr_sz);

    uint8_t sdl[32] = {};
    sdl[0] = static_cast<uint8_t>(sdl_len);
    sdl[1] = 18;  // AF_LINK
    memcpy(sdl + 2, &iface.index, 2);
    sdl[4] = (iface.flags & 0x8) ? 0x18 : 0x06;
    sdl[5] = static_cast<uint8_t>(nlen);
    memcpy(sdl + 8, iface.name.data(), nlen);
    append_bytes(out, sdl, sdl_len);

    for (const auto& a : iface.addrs) {
      if (af != 0 && af != a.family) continue;
      std::vector<uint8_t> sas;
      uint32_t mask = 0;
      if (a.has_mask) {
        mask |= 0x4;  // RTA_NETMASK
        append_darwin_sa(sas, a.family, a.mask, 0);
      }
      mask |= 0x20;  // RTA_IFA
      append_darwin_sa(sas, a.family, a.addr, a.scope_id);
      if (a.has_brd) {
        mask |= 0x80;  // RTA_BRD
        append_darwin_sa(sas, a.family, a.brd, 0);
      }
      uint16_t amsglen = static_cast<uint16_t>(20 + sas.size());
      uint8_t ahdr[20] = {};
      memcpy(ahdr + 0, &amsglen, 2);
      ahdr[2] = 5;   // RTM_VERSION
      ahdr[3] = 12;  // RTM_NEWADDR
      memcpy(ahdr + 4, &mask, 4);
      memcpy(ahdr + 8, &iface.flags, 4);
      memcpy(ahdr + 12, &iface.index, 2);
      append_bytes(out, ahdr, sizeof ahdr);
      append_bytes(out, sas.data(), sas.size());
    }
  }

  uint64_t len = out.size();
  if (oldp) {
    uint64_t cap = 0;
    if (!copy_in(&cap, oldlenp, sizeof cap)) return Sys::fail(d::EFAULT_);
    if (cap < len) {
      if (!copy_out(oldlenp, &len, sizeof len)) return Sys::fail(d::EFAULT_);
      return Sys::fail(d::ENOMEM_);
    }
    if (len && !copy_out(oldp, out.data(), len)) return Sys::fail(d::EFAULT_);
  }
  if (!copy_out(oldlenp, &len, sizeof len)) return Sys::fail(d::EFAULT_);
  return Sys::ok();
}

}  // namespace

// sysctl(int* name, u_int namelen, void* oldp, size_t* oldlenp, void* newp, size_t newlen)
Sys sysctl(Ctx&, const uint64_t* a) {
  if (!g_boottime.sec) g_boottime.sec = time(nullptr) - 60;
  const int* name = reinterpret_cast<const int*>(a[0]);
  unsigned n = static_cast<unsigned>(a[1]);
  if (n >= 3 && name[0] == 0 && name[1] == 1) {
    // CTL_SYSCTL_NAME: {0, 1, oid...} -> name string
    const Entry* e = by_oid(name + 2, n - 2);
    if (!e) return Sys::fail(d::ENOENT_);
    uint64_t len = strlen(e->name) + 1;
    if (a[2] && a[3]) {
      uint64_t cap = 0;
      memcpy(&cap, reinterpret_cast<void*>(a[3]), 8);
      if (cap < len) return Sys::fail(d::ENOMEM_);
      memcpy(reinterpret_cast<void*>(a[2]), e->name, len);
    }
    if (a[3]) memcpy(reinterpret_cast<void*>(a[3]), &len, 8);
    return Sys::ok();
  }
  if (n >= 3 && name[0] == 0 && name[1] == 4) {
    // CTL_SYSCTL_OIDFMT: {0, 4, oid...} -> {uint32_t kind, char fmt[]}
    const Entry* e = by_oid(name + 2, n - 2);
    if (!e) return Sys::fail(d::ENOENT_);
    Value v = e->get();
    uint32_t kind = 0x80000000u;  // CTLFLAG_RD
    const char* fmt = "S";
    switch (v.type) {
      case T::kStr: kind |= 3u; fmt = "A"; break;      // CTLTYPE_STRING
      case T::kI32: kind |= 2u; fmt = "I"; break;      // CTLTYPE_INT
      case T::kI64: kind |= 5u; fmt = "Q"; break;      // CTLTYPE_QUAD
      case T::kOpaque:
        kind |= 4u;                                    // CTLTYPE_OPAQUE
        if (strcmp(e->name, "kern.boottime") == 0 || strcmp(e->name, "kern.waketime") == 0) fmt = "S,timeval";
        break;
    }
    uint8_t out[32];
    memcpy(out, &kind, 4);
    size_t flen = strlen(fmt) + 1;
    memcpy(out + 4, fmt, flen);
    uint64_t len = 4 + flen;
    if (a[2] && a[3]) {
      uint64_t cap = 0;
      memcpy(&cap, reinterpret_cast<void*>(a[3]), 8);
      if (cap < len) return Sys::fail(d::ENOMEM_);
      memcpy(reinterpret_cast<void*>(a[2]), out, len);
    }
    if (a[3]) memcpy(reinterpret_cast<void*>(a[3]), &len, 8);
    return Sys::ok();
  }
  if (n >= 2 && name[0] == 0 && name[1] == 3) {
    // sysctl.name2oid: newp = name, oldp = int[]
    const char* nm = reinterpret_cast<const char*>(a[4]);
    size_t nl = a[5];
    while (nl && nm[nl - 1] == 0) --nl;
    if (nl == sizeof(kResolve4Name) - 1 && !memcmp(nm, kResolve4Name, nl)) {
      int oid = kResolve4Oid;
      memcpy(reinterpret_cast<void*>(a[2]), &oid, 4);
      uint64_t l = 4;
      memcpy(reinterpret_cast<void*>(a[3]), &l, 8);
      return Sys::ok();
    }
    const Entry* e = by_name(nm, nl);
    ILOG(kTrap, "  name2oid %.*s", static_cast<int>(nl), nm);
    if (!e && nl < sizeof g_dyn[0].name) {
      // Unknown: an OID that reads ENOENT until the guest writes a value.
      Dyn* dv = dyn_find(nm, nl);
      if (!dv && g_ndyn < 64) {
        dv = &g_dyn[g_ndyn++];
        memcpy(dv->name, nm, nl);
        dv->name[nl] = 0;
      }
      if (dv) {
        int oid = kDynBase + static_cast<int>(dv - g_dyn);
        memcpy(reinterpret_cast<void*>(a[2]), &oid, 4);
        uint64_t l = 4;
        memcpy(reinterpret_cast<void*>(a[3]), &l, 8);
        ILOG(kMissing, "sysctl name2oid %.*s (unknown: settable)", static_cast<int>(nl), nm);
        return Sys::ok();
      }
    }
    if (!e) {
      ILOG(kMissing, "sysctl name2oid %.*s", static_cast<int>(nl), nm);
      return Sys::fail(d::ENOENT_);
    }
    int oid[2];
    unsigned on = e->oid[0] ? 2 : 1;
    if (e->oid[0]) { oid[0] = e->oid[0]; oid[1] = e->oid[1]; }
    else oid[0] = kSyntheticBase + static_cast<int>(e - kEntries);
    memcpy(reinterpret_cast<void*>(a[2]), oid, on * 4);
    uint64_t l = on * 4;
    memcpy(reinterpret_cast<void*>(a[3]), &l, 8);
    return Sys::ok();
  }
  if (n == 1 && name[0] == kResolve4Oid) return resolve4(a);
  if (n == 1 && name[0] >= kDynBase && name[0] < kDynBase + g_ndyn) {
    Dyn& dv = g_dyn[name[0] - kDynBase];
    if (a[4]) {
      dv.len = static_cast<uint32_t>(a[5] < sizeof dv.val ? a[5] : sizeof dv.val);
      memcpy(dv.val, reinterpret_cast<void*>(a[4]), dv.len);
      dv.set = true;
      return Sys::ok();
    }
    if (!dv.set) return Sys::fail(d::ENOENT_);
    return dyn_read(dv, a[2], a[3]);
  }
  const Entry* e = by_oid(name, n);
  if (!e) {
    if (n == 6 && name[0] == 4 && name[1] == 17 && (name[4] == 3 || name[4] == 6))  // CTL_NET, PF_ROUTE, NET_RT_IFLIST(2)
      return net_rt_iflist(name[3], name[4], a[2], a[3]);
    if (n == 4 && name[0] == 1 && name[1] == 14 && name[2] == 1)  // KERN_PROC, KERN_PROC_PID
      return kern_proc_pid(name[3], a[2], a[3]);
    if (n >= 2 && name[0] == 1 && name[1] == 14) {  // KERN_PROC: no process list yet
      ILOG(kMissing, "sysctl kern.proc %d", n > 2 ? name[2] : -1);
      if (a[3]) { uint64_t z = 0; memcpy(reinterpret_cast<void*>(a[3]), &z, 8); }
      return Sys::ok();
    }
    ILOG(kMissing, "sysctl oid %d.%d (%u)", n > 0 ? name[0] : -1, n > 1 ? name[1] : -1, n);
    return Sys::fail(d::ENOENT_);
  }
  if (a[4]) return Sys::ok();  // writes are accepted and ignored
  return read_value(*e, a[2], a[3]);
}

// sysctlbyname(const char* name, size_t namelen, void* oldp, size_t* oldlenp, void* newp, size_t newlen)
Sys sysctlbyname(Ctx&, const uint64_t* a) {
  if (!g_boottime.sec) g_boottime.sec = time(nullptr) - 60;
  const char* nm = reinterpret_cast<const char*>(a[0]);
  if (a[1] == sizeof(kResolve4Name) - 1 && !memcmp(nm, kResolve4Name, a[1])) return resolve4(a);
  const Entry* e = by_name(nm, a[1]);
  if (!e) {
    Dyn* dv = dyn_find(nm, a[1]);
    if (a[4] && a[1] < sizeof g_dyn[0].name) {  // a write: remember it
      if (!dv && g_ndyn < 64) {
        dv = &g_dyn[g_ndyn++];
        memcpy(dv->name, nm, a[1]);
        dv->name[a[1]] = 0;
      }
      if (dv) {
        dv->len = static_cast<uint32_t>(a[5] < sizeof dv->val ? a[5] : sizeof dv->val);
        memcpy(dv->val, reinterpret_cast<void*>(a[4]), dv->len);
        dv->set = true;
      }
      ILOG(kMissing, "sysctlbyname %.*s set (kept)", static_cast<int>(a[1]), nm);
      return Sys::ok();
    }
    if (dv && dv->set) return dyn_read(*dv, a[2], a[3]);
    ILOG(kMissing, "sysctlbyname %.*s", static_cast<int>(a[1]), nm);
    return Sys::fail(d::ENOENT_);
  }
  if (a[4]) return Sys::ok();
  return read_value(*e, a[2], a[3]);
}

void set_macos(bool on) {
  g_macos = on;
  identity::set_macos(on);
}

bool is_macos() { return g_macos; }
}  // namespace idroid::trap
