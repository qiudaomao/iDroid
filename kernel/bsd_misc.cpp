// SPDX-License-Identifier: GPL-3.0-or-later

// Policy, accounting and diagnostics calls: jetsam (memorystatus), coalitions, personas,
// I/O policy, work intervals, ledgers, audit sessions, stackshots... They configure
// kernel subsystems that do not exist here; each answers what a system with the feature
// idle would answer.
#include <unistd.h>
#include <cerrno>
#include <cstdio>
#include <linux/futex.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <fcntl.h>

#include <atomic>
#include <cstring>

#include "darwin.h"
#include "identity.h"
#include "ipc.h"
#include "log.h"
#include "path.h"
#include "proc.h"
#include "shm.h"
#include "trap.h"
#include "vm.h"
#include "gen/trap_names.inc"

namespace idroid::trap {
namespace {

using namespace idroid::gen;
namespace d = idroid::darwin;

template <typename T>
T* gp(uint64_t addr) { return reinterpret_cast<T*>(addr); }

// Coalition IDs are allocated from shared memory in proc::alloc_coalition().

// Personas (usermanagerd registers them; others look them up). Kept in the shared arena so
// every process sees the same set; no process is ever in a persona (PIDINFO/GET: ESRCH).
struct PersonaTable {
  shm::Lock lock;
  uint32_t next_id;
  int n;
  uint8_t info[64][348];  // struct kpersona_info
};
PersonaTable* g_personas;
using proc::kSystemPersona;

void persona_fill(uint8_t* info, uint32_t id, int32_t type, uint32_t uid, const char* name) {
  memset(info, 0, 348);
  uint32_t v = 2;  // PERSONA_INFO_V2
  memcpy(info, &v, 4);
  memcpy(info + 4, &id, 4);
  memcpy(info + 8, &type, 4);
  memcpy(info + 12, &uid, 4);   // gid
  memcpy(info + 84, &uid, 4);   // gmuid
  snprintf(reinterpret_cast<char*>(info + 88), 256, "%s", name);
  memcpy(info + 344, &uid, 4);  // uid
}

PersonaTable* personas() {
  if (!g_personas) {
    g_personas = static_cast<PersonaTable*>(proc::shared_slot("personas", sizeof(PersonaTable)));
    // What a set-up device has before anything asks: the mobile user's personal persona
    // (every process runs in it here) and the system proxy persona launchd looks up.
    shm::Hold h(g_personas->lock);
    if (g_personas->n == 0) {
      persona_fill(g_personas->info[0], 1000, 5 /*PERSONA_DEFAULT*/, 501, "mobile");
      persona_fill(g_personas->info[1], 1001, 6 /*PERSONA_SYSTEM_PROXY*/, 0, "systemproxy");
      g_personas->n = 2;
      g_personas->next_id = 2;
      // A watch's launchd spawns nothing into a persona, and its daemons still ask for the
      // caller's (containermanagerd refuses a client without one): there every process is
      // in the kernel's system persona unless it was put in another.
      if (identity::watch()) {
        persona_fill(g_personas->info[2], kSystemPersona, 4 /*PERSONA_SYSTEM*/, 0, "system");
        g_personas->n = 3;
      }
    }
  }
  return g_personas;
}

// Fileports: a descriptor sent in a Mach message (xpc_fd_create). The sender keeps a
// duplicate at a high descriptor; another process takes it over with pidfd_getfd (or, if
// that is refused, reopens it through /proc, which works for files).
struct Fileport { int32_t host_pid; int32_t fd; };
struct FileportTable {
  shm::Lock lock;
  uint32_t n;
  Fileport f[4096];
};
FileportTable* fileports() {
  static FileportTable* t;
  if (!t) t = static_cast<FileportTable*>(proc::shared_slot("fileports", sizeof(FileportTable)));
  return t;
}

Sys fileport_makeport(int fd, uint64_t name_out) {
  FileportTable* t = fileports();
  if (!t) return Sys::fail(d::ENOMEM_);
  int keep = fcntl(fd, F_DUPFD_CLOEXEC, 2000);
  if (keep < 0) return Sys::fail(d::err(errno));
  uint32_t idx;
  {
    shm::Hold h(t->lock);
    idx = t->n++ % 4096;
    t->f[idx] = {static_cast<int32_t>(getpid()), keep};
  }
  uint32_t name = ipc::kobject_port(mig::Kobj::kFileport, idx);
  memcpy(gp<uint8_t>(name_out), &name, 4);
  return Sys::ok(0);
}

Sys fileport_makefd(uint32_t name) {
  uint64_t idx = 0;
  if (ipc::kobject_of(name, &idx) != mig::Kobj::kFileport) return Sys::fail(d::EINVAL_);
  FileportTable* t = fileports();
  Fileport fp;
  {
    shm::Hold h(t->lock);
    fp = t->f[idx % 4096];
  }
  int fd = -1;
  if (fp.host_pid == getpid()) {
    fd = fcntl(fp.fd, F_DUPFD, 0);
  } else {
    int pfd = static_cast<int>(syscall(SYS_pidfd_open, fp.host_pid, 0));
    if (pfd >= 0) {
      fd = static_cast<int>(syscall(SYS_pidfd_getfd, pfd, fp.fd, 0));
      close(pfd);
    }
    if (fd < 0) {
      char p[64];
      snprintf(p, sizeof p, "/proc/%d/fd/%d", fp.host_pid, fp.fd);
      fd = open(p, O_RDWR);
      if (fd < 0) fd = open(p, O_RDONLY);
    }
  }
  if (fd < 0) {
    ILOG(kMissing, "fileport_makefd: pid %d fd %d: %s", fp.host_pid, fp.fd, strerror(errno));
    return Sys::fail(d::err(errno));
  }
  return Sys::ok(static_cast<uint64_t>(fd));
}

Sys persona_call(const uint64_t* a) {
  // persona(operation, flags, kpersona_info* info, uid_t* id, size_t* idlen, char* path)
  uint32_t op = static_cast<uint32_t>(a[0]);
  PersonaTable* t = personas();
  if (!t) return Sys::fail(d::ENOMEM_);
  // The process an operation is about: the caller, a pid (PIDINFO) or an audit token's.
  int32_t about = proc::self_pid();
  if (op == 6 && a[3]) memcpy(&about, gp<uint8_t>(a[3]), 4);
  if (op == 10 && a[3]) memcpy(&about, gp<uint8_t>(a[3]) + 20, 4);
  uint32_t current = proc::persona_of_pid(about);
  shm::Hold h(t->lock);
  auto id_of = [&](int i) { uint32_t v; memcpy(&v, t->info[i] + 4, 4); return v; };
  auto type_of = [&](int i) { int32_t v; memcpy(&v, t->info[i] + 8, 4); return v; };
  switch (op) {
    case 1: case 2: {  // ALLOC, PALLOC
      if (!a[2] || t->n >= 64) return Sys::fail(d::EINVAL_);
      uint8_t info[348];
      memcpy(info, gp<uint8_t>(a[2]), sizeof info);
      uint32_t id;
      memcpy(&id, info + 4, 4);
      if (id == 0 || id == 0xffffffffu) id = 1000 + t->next_id++;  // PERSONA_ID_NONE: kernel picks
      memcpy(info + 4, &id, 4);
      memcpy(t->info[t->n++], info, sizeof info);
      if (a[3]) memcpy(gp<uint8_t>(a[3]), &id, 4);
      ILOG(kLoad, "persona alloc id %u type %d", id, type_of(t->n - 1));
      return Sys::ok(0);
    }
    case 3: {  // DEALLOC (id*)
      uint32_t id = 0;
      if (a[3]) memcpy(&id, gp<uint8_t>(a[3]), 4);
      for (int i = 0; i < t->n; ++i)
        if (id_of(i) == id) { memmove(t->info[i], t->info[i + 1], 348 * (t->n - i - 1)); --t->n; return Sys::ok(0); }
      return Sys::fail(d::ESRCH_);
    }
    case 4: case 6: case 10: {  // GET (own id), PIDINFO (pid*), PIDINFO by audit token
      for (int i = 0; i < t->n; ++i) {
        if (id_of(i) != current) continue;
        if (op == 4 && a[3]) memcpy(gp<uint8_t>(a[3]), &current, 4);
        if (op != 4 && a[2]) memcpy(gp<uint8_t>(a[2]), t->info[i], 348);
        return Sys::ok(0);
      }
      return Sys::fail(d::ESRCH_);  // no persona, or it is gone
    }
    case 5: {  // INFO (id*, 0: the caller's) -> info
      uint32_t id = 0;
      if (a[3]) memcpy(&id, gp<uint8_t>(a[3]), 4);
      if (!id) id = current;
      for (int i = 0; i < t->n; ++i)
        if (id_of(i) == id) { if (a[2]) memcpy(gp<uint8_t>(a[2]), t->info[i], 348); return Sys::ok(0); }
      return Sys::fail(d::ESRCH_);
    }
    case 7: case 9: {  // FIND (by name/uid in info), FIND_BY_TYPE (info->persona_type)
      int32_t want_type = -1;
      if (op == 9 && a[2]) memcpy(&want_type, gp<uint8_t>(a[2]) + 8, 4);
      uint64_t cap = 0;
      if (a[4]) memcpy(&cap, gp<uint8_t>(a[4]), 8);
      uint64_t found = 0;
      for (int i = 0; i < t->n; ++i) {
        if (op == 9 && type_of(i) != want_type) continue;
        if (a[3] && found < cap) { uint32_t id = id_of(i); memcpy(gp<uint8_t>(a[3]) + 4 * found, &id, 4); }
        ++found;
      }
      if (a[4]) memcpy(gp<uint8_t>(a[4]), &found, 8);
      return Sys::ok(0);
    }
    default:
      ILOG(kMissing, "persona op %u", op);
      return Sys::fail(d::ENOTSUP_);
  }
}



// System V shared memory and semaphores (macOS IPC; Android kernels omit CONFIG_SYSVIPC).
// Backed by shared arena metadata + files under path::shm_dir() mapped into guest VA.
struct SysVShmSeg {
  bool used;
  bool removed;
  int32_t key;
  uint32_t id;
  uint64_t size;
  uint32_t mode;
  int32_t cpid;
  int32_t nattch;
};
struct SysVSemSet {
  bool used;
  int32_t key;
  uint32_t id;
  int32_t nsems;
  uint32_t mode;
  int32_t vals[32];
};
struct SysVTable {
  shm::Lock lock;
  uint32_t next_id;
  std::atomic<uint32_t> sem_seq;
  SysVShmSeg shm[64];
  SysVSemSet sem[64];
};
static_assert(sizeof(SysVTable) <= 64 * 1024);

SysVTable* sysv_table() {
  static SysVTable* t;
  if (!t) {
    t = static_cast<SysVTable*>(proc::shared_slot("sysv", sizeof(SysVTable)));
    shm::Hold h(t->lock);
    if (t->next_id == 0) t->next_id = 1;
  }
  return t;
}

struct LocalShmAttach {
  uint64_t addr;
  uint64_t len;
  int slot;
};
LocalShmAttach g_local_shm[64];

void sysv_shm_file(uint32_t id, char* out, size_t cap) {
  const char* hdir = path::shm_dir();
  mkdir(hdir, 0777);
  snprintf(out, cap, "%s/sysv-shm-%u", hdir, id);
}

Sys do_shmget(int32_t key, uint64_t size, int32_t flags) {
  SysVTable* t = sysv_table();
  shm::Hold h(t->lock);
  constexpr int32_t kIpcPrivate = 0, kIpcCreat = 0x200, kIpcExcl = 0x400;
  if (key != kIpcPrivate) {
    for (int i = 0; i < 64; ++i) {
      if (t->shm[i].used && !t->shm[i].removed && t->shm[i].key == key) {
        if ((flags & (kIpcCreat | kIpcExcl)) == (kIpcCreat | kIpcExcl)) return Sys::fail(d::EEXIST_);
        if (size > t->shm[i].size) return Sys::fail(d::EINVAL_);
        return Sys::ok(t->shm[i].id);
      }
    }
    if (!(flags & kIpcCreat)) return Sys::fail(d::ENOENT_);
  }
  if (size == 0) return Sys::fail(d::EINVAL_);
  int free_i = -1;
  for (int i = 0; i < 64; ++i)
    if (!t->shm[i].used) { free_i = i; break; }
  if (free_i < 0) return Sys::fail(d::ENOSPC_);
  uint64_t rsize = vm::round_up(size);
  uint32_t id = (t->next_id++ << 6) | static_cast<uint32_t>(free_i);
  char path[path::kMax];
  sysv_shm_file(id, path, sizeof path);
  int fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
  if (fd < 0) return Sys::fail(d::err(errno));
  if (ftruncate(fd, static_cast<off_t>(rsize)) != 0) {
    int e = errno;
    close(fd);
    unlink(path);
    return Sys::fail(d::err(e));
  }
  close(fd);
  t->shm[free_i] = {true, false, key, id, rsize, static_cast<uint32_t>(flags & 0777), proc::self_pid(), 0};
  return Sys::ok(id);
}

Sys do_shmat(int32_t shmid, uint64_t addr, int32_t flags) {
  SysVTable* t = sysv_table();
  int slot = -1;
  uint64_t size = 0;
  uint32_t id = static_cast<uint32_t>(shmid);
  {
    shm::Hold h(t->lock);
    for (int i = 0; i < 64; ++i)
      if (t->shm[i].used && t->shm[i].id == id) { slot = i; size = t->shm[i].size; break; }
    if (slot < 0) return Sys::fail(d::EINVAL_);
    t->shm[slot].nattch++;
  }
  char path[path::kMax];
  sysv_shm_file(id, path, sizeof path);
  bool rdonly = (flags & 0x1000 /* SHM_RDONLY */) != 0;
  int fd = open(path, rdonly ? O_RDONLY | O_CLOEXEC : O_RDWR | O_CLOEXEC);
  if (fd < 0) {
    shm::Hold h(t->lock);
    t->shm[slot].nattch--;
    return Sys::fail(d::err(errno));
  }
  uint64_t target = addr;
  if (!target || (target & (vm::kPage - 1)) || !vm::is_free(target, size)) {
    target = vm::allocate(size, vm::alloc_hint());
  }
  if (!target) {
    close(fd);
    shm::Hold h(t->lock);
    t->shm[slot].nattch--;
    return Sys::fail(d::ENOMEM_);
  }
  void* r = mmap(reinterpret_cast<void*>(target), size, rdonly ? PROT_READ : (PROT_READ | PROT_WRITE),
                 MAP_SHARED | MAP_FIXED, fd, 0);
  close(fd);
  if (r == MAP_FAILED) {
    int e = errno;
    vm::release(target, size);
    shm::Hold h(t->lock);
    t->shm[slot].nattch--;
    return Sys::fail(d::err(e));
  }
  vm::mark(target, size, true);
  for (auto& a : g_local_shm) {
    if (!a.addr) { a = {target, size, slot}; break; }
  }
  return Sys::ok(target);
}

Sys do_shmdt(uint64_t addr) {
  for (auto& a : g_local_shm) {
    if (a.addr == addr && a.len) {
      vm::release(a.addr, a.len);
      SysVTable* t = sysv_table();
      shm::Hold h(t->lock);
      SysVShmSeg& seg = t->shm[a.slot];
      if (seg.nattch > 0) seg.nattch--;
      if (seg.removed && seg.nattch == 0) {
        char path[path::kMax];
        sysv_shm_file(seg.id, path, sizeof path);
        unlink(path);
        seg.used = false;
      }
      a = {};
      return Sys::ok(0);
    }
  }
  return Sys::fail(d::EINVAL_);
}

Sys do_shmctl(int32_t shmid, int32_t cmd, uint64_t buf) {
  SysVTable* t = sysv_table();
  shm::Hold h(t->lock);
  int slot = -1;
  for (int i = 0; i < 64; ++i)
    if (t->shm[i].used && t->shm[i].id == static_cast<uint32_t>(shmid)) { slot = i; break; }
  if (slot < 0) return Sys::fail(d::EINVAL_);
  SysVShmSeg& seg = t->shm[slot];
  if (cmd == 0 /* IPC_RMID */) {
    seg.removed = true;
    if (seg.nattch <= 0) {
      char path[path::kMax];
      sysv_shm_file(seg.id, path, sizeof path);
      unlink(path);
      seg.used = false;
    }
    return Sys::ok(0);
  }
  if (cmd == 2 /* IPC_STAT */) {
    if (!buf) return Sys::fail(d::EFAULT_);
    uint8_t ds[76] = {};
    uint32_t segsz = static_cast<uint32_t>(seg.size);
    uint16_t mode = static_cast<uint16_t>(seg.mode);
    uint16_t nattch = static_cast<uint16_t>(seg.nattch);
    memcpy(ds + 16, &mode, 2);       // shm_perm.mode
    memcpy(ds + 24, &segsz, 4);      // shm_segsz
    memcpy(ds + 36, &seg.cpid, 4);   // shm_cpid
    memcpy(ds + 40, &nattch, 2);     // shm_nattch
    memcpy(gp<uint8_t>(buf), ds, sizeof ds);
    return Sys::ok(0);
  }
  if (cmd == 1 /* IPC_SET */) return Sys::ok(0);
  return Sys::fail(d::EINVAL_);
}

Sys do_semget(int32_t key, int32_t nsems, int32_t flags) {
  SysVTable* t = sysv_table();
  shm::Hold h(t->lock);
  constexpr int32_t kIpcPrivate = 0, kIpcCreat = 0x200, kIpcExcl = 0x400;
  if (key != kIpcPrivate) {
    for (int i = 0; i < 64; ++i) {
      if (t->sem[i].used && t->sem[i].key == key) {
        if ((flags & (kIpcCreat | kIpcExcl)) == (kIpcCreat | kIpcExcl)) return Sys::fail(d::EEXIST_);
        if (nsems > t->sem[i].nsems) return Sys::fail(d::EINVAL_);
        return Sys::ok(t->sem[i].id);
      }
    }
    if (!(flags & kIpcCreat)) return Sys::fail(d::ENOENT_);
  }
  if (nsems <= 0 || nsems > 32) return Sys::fail(d::EINVAL_);
  int free_i = -1;
  for (int i = 0; i < 64; ++i)
    if (!t->sem[i].used) { free_i = i; break; }
  if (free_i < 0) return Sys::fail(d::ENOSPC_);
  uint32_t id = (t->next_id++ << 6) | static_cast<uint32_t>(free_i);
  t->sem[free_i] = {true, key, id, nsems, static_cast<uint32_t>(flags & 0777), {}};
  return Sys::ok(id);
}

Sys do_semop(int32_t semid, uint64_t sops_ptr, uint64_t nsops) {
  if (nsops == 0) return Sys::ok(0);
  if (!sops_ptr || nsops > 32) return Sys::fail(d::EINVAL_);
  struct Sembuf { uint16_t num; int16_t op; int16_t flg; };
  Sembuf ops[32];
  memcpy(ops, gp<uint8_t>(sops_ptr), nsops * sizeof(Sembuf));
  SysVTable* t = sysv_table();
  while (true) {
    uint32_t seq = t->sem_seq.load(std::memory_order_acquire);
    bool would_block = false;
    {
      shm::Hold h(t->lock);
      int slot = -1;
      for (int i = 0; i < 64; ++i)
        if (t->sem[i].used && t->sem[i].id == static_cast<uint32_t>(semid)) { slot = i; break; }
      if (slot < 0) return Sys::fail(d::EINVAL_);
      SysVSemSet& s = t->sem[slot];
      for (uint64_t i = 0; i < nsops; ++i) {
        if (ops[i].num >= s.nsems) return Sys::fail(27 /* EFBIG */);
        int32_t v = s.vals[ops[i].num];
        if ((ops[i].op < 0 && v + ops[i].op < 0) || (ops[i].op == 0 && v != 0)) {
          if (ops[i].flg & 0x800 /* IPC_NOWAIT */) return Sys::fail(d::EAGAIN_);
          would_block = true;
          break;
        }
      }
      if (!would_block) {
        for (uint64_t i = 0; i < nsops; ++i) s.vals[ops[i].num] += ops[i].op;
        t->sem_seq.fetch_add(1, std::memory_order_release);
        shm::wake_all(&t->sem_seq);
        return Sys::ok(0);
      }
    }
    shm::wait(&t->sem_seq, seq, 50);
  }
}

Sys do_semctl(int32_t semid, int32_t semnum, int32_t cmd, uint64_t arg) {
  SysVTable* t = sysv_table();
  shm::Hold h(t->lock);
  int slot = -1;
  for (int i = 0; i < 64; ++i)
    if (t->sem[i].used && t->sem[i].id == static_cast<uint32_t>(semid)) { slot = i; break; }
  if (slot < 0) return Sys::fail(d::EINVAL_);
  SysVSemSet& s = t->sem[slot];
  switch (cmd) {
    case 0:  // IPC_RMID
      s.used = false;
      t->sem_seq.fetch_add(1, std::memory_order_release);
      shm::wake_all(&t->sem_seq);
      return Sys::ok(0);
    case 5:  // GETVAL
      if (semnum < 0 || semnum >= s.nsems) return Sys::fail(d::EINVAL_);
      return Sys::ok(static_cast<uint64_t>(s.vals[semnum]));
    case 8:  // SETVAL
      if (semnum < 0 || semnum >= s.nsems) return Sys::fail(d::EINVAL_);
      s.vals[semnum] = static_cast<int32_t>(arg);
      t->sem_seq.fetch_add(1, std::memory_order_release);
      shm::wake_all(&t->sem_seq);
      return Sys::ok(0);
    case 6:  // GETALL
      if (!arg) return Sys::fail(d::EFAULT_);
      for (int i = 0; i < s.nsems; ++i) {
        uint16_t v = static_cast<uint16_t>(s.vals[i]);
        memcpy(gp<uint8_t>(arg) + i * 2, &v, 2);
      }
      return Sys::ok(0);
    case 9:  // SETALL
      if (!arg) return Sys::fail(d::EFAULT_);
      for (int i = 0; i < s.nsems; ++i) {
        uint16_t v = 0;
        memcpy(&v, gp<uint8_t>(arg) + i * 2, 2);
        s.vals[i] = v;
      }
      t->sem_seq.fetch_add(1, std::memory_order_release);
      shm::wake_all(&t->sem_seq);
      return Sys::ok(0);
    case 1: case 2:  // IPC_SET, IPC_STAT
      return Sys::ok(0);
    default:
      return Sys::fail(d::EINVAL_);
  }
}

}  // namespace

bool misc_call(Ctx& c, int n, const uint64_t* a, Sys* out) {
  switch (n) {
    case B_memorystatus_control: {
      // (command, pid, flags, buffer, buffersize)
      uint32_t cmd = static_cast<uint32_t>(a[0]);
      switch (cmd) {
        case 1:   // GET_PRIORITY_LIST: no entries
        case 3:   // GET_SNAPSHOT
          *out = Sys::ok(0);
          return true;
        case 2:   // SET_PRIORITY_PROPERTIES
        default:
          ILOG(kTrap, "  memorystatus_control cmd %u pid %d", cmd, static_cast<int>(a[1]));
          *out = Sys::ok(0);
          return true;
      }
    }
    case B_memorystatus_get_level:
      if (a[0]) { int32_t lvl = 80; memcpy(gp<uint8_t>(a[0]), &lvl, 4); }
      *out = Sys::ok();
      return true;
    case B_proc_rlimit_control:
    case B_process_policy:
    case B_proc_uuid_policy:
    case B_usrctl:
    case B_ledger:
    case B_vfs_purge:
    case B_sfi_ctl:
    case B_sfi_pidctl:
    case B_system_override:
    case B_telemetry:
    case B_log_data:
    case B_debug_syscall_reject:
    case B_debug_syscall_reject_config:
    case B_coalition_ledger:
    case B_objc_bp_assist_cfg_np:
    case B_pid_shutdown_sockets:
    case B_record_system_event:
    case B___disable_threadsignal:
      *out = Sys::ok(0);
      return true;
    case B_auditon: {
      // (int cmd, void* data, u_int length)
      uint32_t cmd = static_cast<uint32_t>(a[0]);
      uint64_t addr = a[1];
      uint32_t len = static_cast<uint32_t>(a[2]);
      if (is_macos() && addr) {
        if (cmd == 32 /* A_GETSINFO_ADDR */ && len >= 48) {
          uint8_t buf[48];
          memcpy(buf, gp<uint8_t>(addr), 48);
          int32_t asid = 0;
          memcpy(&asid, buf + 36, 4);
          if (!proc::get_audit_session_info(asid, buf)) {
            *out = Sys::fail(d::ENOENT_);
            return true;
          }
          memcpy(gp<uint8_t>(addr), buf, 48);
        } else if (cmd == 28 /* A_GETPINFO_ADDR */ && len >= 56) {
          int32_t pid = 0;
          memcpy(&pid, gp<uint8_t>(addr), 4);
          uint8_t info[48];
          if (!proc::get_audit_pid_info(pid ? pid : proc::self_pid(), info)) {
            *out = Sys::fail(d::ESRCH_);
            return true;
          }
          uint8_t out_buf[56] = {};
          memcpy(out_buf, &pid, 4);
          memcpy(out_buf + 4, info, 40);       // ap_auid..ap_asid
          memcpy(out_buf + 48, info + 40, 8);  // ap_flags (8-byte aligned)
          memcpy(gp<uint8_t>(addr), out_buf, 56);
        } else if (cmd == 39 /* A_GETSFLAGS */ && len >= 8) {
          uint64_t flags = proc::get_audit_session_flags();
          memcpy(gp<uint8_t>(addr), &flags, 8);
        } else if (cmd == 40 /* A_SETSFLAGS */ && len >= 8) {
          uint64_t flags = 0;
          memcpy(&flags, gp<uint8_t>(addr), 8);
          proc::set_audit_session_flags(flags);
        }
      }
      *out = Sys::ok(0);
      return true;
    }
    case B_work_interval_ctl: {
      // (operation, id, arg, len). Work intervals tell the scheduler about deadlines;
      // nothing is scheduled by them here. They exist as objects: a joinable one is a
      // port (libdispatch's workgroups are made of it and refuse a null one) that
      // remembers the flags it was created with.
      const uint32_t op = static_cast<uint32_t>(a[0]);
      struct CreateParams { uint64_t id; uint32_t port, flags; };
      switch (op) {
        case 4: {  // CREATE2: struct work_interval_create_params, in/out
          if (!a[2] || a[3] < sizeof(CreateParams)) { *out = Sys::fail(d::EINVAL_); return true; }
          CreateParams p;
          memcpy(&p, gp<uint8_t>(a[2]), sizeof p);
          static std::atomic<uint32_t> next{1};
          p.id = static_cast<uint64_t>(getpid()) << 32 | next.fetch_add(1);
          p.port = (p.flags & 0x1 /*JOINABLE*/) ? ipc::kobject_port(mig::Kobj::kWorkInterval, p.flags) : 0;
          memcpy(gp<uint8_t>(a[2]), &p, sizeof p);
          *out = Sys::ok(0);
          return true;
        }
        case 9: {  // GET_FLAGS: id is the port's name
          uint64_t flags = 0;
          if (!a[2] || a[3] < sizeof(CreateParams) ||
              ipc::kobject_of(static_cast<uint32_t>(a[1]), &flags) != mig::Kobj::kWorkInterval) {
            *out = Sys::fail(d::EINVAL_);
            return true;
          }
          CreateParams p{0, static_cast<uint32_t>(a[1]), static_cast<uint32_t>(flags)};
          memcpy(gp<uint8_t>(a[2]), &p, sizeof p);
          *out = Sys::ok(0);
          return true;
        }
        case 1: *out = Sys::fail(d::ENOTSUP_); return true;  // CREATE: removed from XNU
        default:  // DESTROY, NOTIFY, JOIN, SET_NAME, SET_WORKLOAD_ID (its parameters stay as given)
          *out = Sys::ok(0);
          return true;
      }
    }
    case B_iopolicysys: {
      // (cmd, struct _iopol_param_t* {iop_scope, iop_iotype, iop_policy}):
      // IOPOL_CMD_GET 1, IOPOL_CMD_SET 2.
      // Scope: IOPOL_SCOPE_PROCESS 0, IOPOL_SCOPE_THREAD 1, IOPOL_SCOPE_DARWIN_BG 2.
      static std::atomic<int32_t> g_iopol[3][32]{};
      thread_local int32_t t_iopol[32]{};
      if (!a[1]) { *out = Sys::fail(d::EFAULT_); return true; }
      int32_t p[3];
      memcpy(p, gp<uint8_t>(a[1]), sizeof p);
      int32_t scope = p[0], type = p[1], policy = p[2];
      if (scope < 0 || scope > 2 || type < 0 || type >= 32) { *out = Sys::fail(d::EINVAL_); return true; }
      if (a[0] == 2) {
        if (scope == 1) t_iopol[type] = policy;
        else g_iopol[scope][type].store(policy, std::memory_order_relaxed);
      } else if (a[0] == 1) {
        int32_t v = scope == 1 ? t_iopol[type] : g_iopol[scope][type].load(std::memory_order_relaxed);
        memcpy(gp<uint8_t>(a[1]) + 8, &v, 4);
      } else {
        *out = Sys::fail(d::EINVAL_);
        return true;
      }
      *out = Sys::ok(0);
      return true;
    }
    case B_coalition: {
      // (operation, uint64_t* cid, flags): CREATE 1 returns a new id
      if (a[0] == 1 && a[1]) {
        uint64_t id = proc::alloc_coalition();
        memcpy(gp<uint8_t>(a[1]), &id, 8);
      }
      *out = Sys::ok(0);
      return true;
    }
    case B_coalition_info:
      *out = Sys::fail(d::ENOTSUP_);
      return true;
    case B_persona:
      *out = persona_call(a);
      return true;
    case B_fileport_makeport:
      *out = fileport_makeport(static_cast<int>(a[0]), a[1]);
      return true;
    case B_fileport_makefd:
      *out = fileport_makefd(static_cast<uint32_t>(a[0]));
      return true;
    case B_csrctl:
      if (is_macos()) {
        uint32_t op = static_cast<uint32_t>(a[0]);
        if (op == 1 && a[1] && a[2] >= 4) {  // CSR_SYSCALL_GET_ACTIVE_CONFIG
          uint32_t cfg = 0;
          memcpy(gp<uint8_t>(a[1]), &cfg, 4);
          *out = Sys::ok(0);
          return true;
        }
        if (op == 0 && a[1] && a[2] >= 4) {  // CSR_SYSCALL_CHECK
          uint32_t mask = 0;
          memcpy(&mask, gp<uint8_t>(a[1]), 4);
          *out = mask == 0 ? Sys::ok(0) : Sys::fail(d::EPERM_);
          return true;
        }
      }
      *out = Sys::fail(d::EPERM_);    // all protections on
      return true;
    case B_pid_hibernate:
      *out = Sys::fail(d::ENOSYS_);
      return true;
    case B_audit_session_self:
      if (is_macos()) {
        uint32_t port = ipc::kobject_port(mig::Kobj::kAuditSession, static_cast<uint64_t>(proc::self_asid()));
        *out = Sys::ok(port);
        return true;
      }
      *out = Sys::ok(0);              // MACH_PORT_NULL: no audit sessions on iOS
      return true;
    case B_audit_session_join:
      if (is_macos()) {
        uint64_t asid = 0;
        if (ipc::kobject_of(static_cast<uint32_t>(a[0]), &asid) != mig::Kobj::kAuditSession) {
          *out = Sys::fail(d::EINVAL_);
          return true;
        }
        proc::set_self_asid(static_cast<int32_t>(asid));
        *out = Sys::ok(asid);
        return true;
      }
      *out = Sys::ok(0);
      return true;
    case B_audit_session_port: {
      // (au_asid_t asid, mach_port_name_t* portname_out)
      int32_t asid = static_cast<int32_t>(a[0]);
      if (asid == 0) asid = proc::self_asid();
      uint32_t port = is_macos() ? ipc::kobject_port(mig::Kobj::kAuditSession, static_cast<uint64_t>(asid)) : 0;
      if (a[1]) memcpy(gp<uint8_t>(a[1]), &port, 4);
      *out = Sys::ok(0);
      return true;
    }
    case B_getaudit_addr:
      if (a[0] && a[1]) {
        if (is_macos() && a[1] >= 48) {
          uint8_t buf[48];
          proc::get_audit_addr(buf);
          memcpy(gp<uint8_t>(a[0]), buf, 48);
        } else {
          memset(gp<uint8_t>(a[0]), 0, a[1]);
        }
      }
      *out = Sys::ok();
      return true;
    case B_setaudit_addr:
      if (is_macos() && a[0] && a[1] >= 48) {
        uint8_t buf[48];
        memcpy(buf, gp<uint8_t>(a[0]), 48);
        proc::set_audit_addr(buf);
      }
      *out = Sys::ok(0);
      return true;
    case B_identitysvc: {
      // KAUTH_EXTLOOKUP_REGISTER (0), RESULT (1), WORKER (2), DEREGISTER (4).
      // opendirectoryd spawns worker threads calling WORKER (2) to wait for kernel kauth
      // identity lookup requests; sleep cleanly so they do not busy-spin.
      uint32_t op = static_cast<uint32_t>(a[0]);
      if (op == 2) {
        static uint32_t idle = 0;
        while (true) syscall(SYS_futex, &idle, FUTEX_WAIT_PRIVATE, 0, nullptr, nullptr, 0);
      }
      *out = Sys::ok(0);
      return true;
    }
    case B_shmget:
      *out = do_shmget(static_cast<int32_t>(a[0]), a[1], static_cast<int32_t>(a[2]));
      return true;
    case B_shmat:
      *out = do_shmat(static_cast<int32_t>(a[0]), a[1], static_cast<int32_t>(a[2]));
      return true;
    case B_shmdt:
      *out = do_shmdt(a[0]);
      return true;
    case B_shmctl:
      *out = do_shmctl(static_cast<int32_t>(a[0]), static_cast<int32_t>(a[1]), a[2]);
      return true;
    case B_shmsys: {
      int which = static_cast<int>(a[0]);
      if (which == 0) *out = do_shmat(static_cast<int32_t>(a[1]), a[2], static_cast<int32_t>(a[3]));
      else if (which == 1) *out = do_shmctl(static_cast<int32_t>(a[1]), static_cast<int32_t>(a[2]), a[3]);
      else if (which == 2) *out = do_shmdt(a[1]);
      else if (which == 3) *out = do_shmget(static_cast<int32_t>(a[1]), a[2], static_cast<int32_t>(a[3]));
      else *out = Sys::fail(d::EINVAL_);
      return true;
    }
    case B_semget:
      *out = do_semget(static_cast<int32_t>(a[0]), static_cast<int32_t>(a[1]), static_cast<int32_t>(a[2]));
      return true;
    case B_semop:
      *out = do_semop(static_cast<int32_t>(a[0]), a[1], a[2]);
      return true;
    case B_semctl:
      *out = do_semctl(static_cast<int32_t>(a[0]), static_cast<int32_t>(a[1]), static_cast<int32_t>(a[2]), a[3]);
      return true;
    case B_semsys: {
      int which = static_cast<int>(a[0]);
      if (which == 0) *out = do_semctl(static_cast<int32_t>(a[1]), static_cast<int32_t>(a[2]), static_cast<int32_t>(a[3]), a[4]);
      else if (which == 1) *out = do_semget(static_cast<int32_t>(a[1]), static_cast<int32_t>(a[2]), static_cast<int32_t>(a[3]));
      else if (which == 2) *out = do_semop(static_cast<int32_t>(a[1]), a[2], a[3]);
      else *out = Sys::fail(d::EINVAL_);
      return true;
    }
    case B_msgsys:
    case B_msgget:
    case B_msgsnd:
    case B_msgsnd_nocancel:
    case B_msgrcv:
    case B_msgrcv_nocancel:
    case B_msgctl:
      *out = Sys::fail(d::ENOSYS_);
      return true;
    case B_kas_info:
      *out = Sys::fail(d::ENOTSUP_);
      return true;
    case B_stack_snapshot_with_config:
    case B_microstackshot:
    case B_grab_pgo_data:
      *out = Sys::fail(d::ENOTSUP_);
      return true;
    case B_ptrace:
      // PT_DENY_ATTACH (31): mark process non-debuggable (SecurityAgent requires this).
      if (static_cast<int>(a[0]) == 31) {
        *out = Sys::ok(0);
        return true;
      }
      *out = Sys::fail(d::EPERM_);
      return true;
    case B_thread_selfusage:
      *out = Sys::ok(0);
      return true;
    case B_thread_selfcounts:
      if (a[1] && a[2]) memset(gp<uint8_t>(a[1]), 0, a[2]);
      *out = Sys::ok();
      return true;
    case B_os_fault_with_payload:
      logf("ikernel: os_fault_with_payload ns %llu code %#llx: %s", (unsigned long long)a[0],
           (unsigned long long)a[1], a[4] ? reinterpret_cast<const char*>(a[4]) : "");
      *out = Sys::ok();
      return true;
    case B_gethostuuid: {
      // (uuid_t, timespec*): the platform UUID (IOPlatformUUID)
      static const uint8_t kUuid[16] = {0x6B, 0x0E, 0x3C, 0x9A, 0x1D, 0x27, 0x4F, 0x2A,
                                        0x9C, 0x11, 0xD2, 0x7A, 0x00, 0x00, 0x00, 0x01};
      memcpy(gp<uint8_t>(a[0]), kUuid, 16);
      *out = Sys::ok();
      return true;
    }
    case B_getrusage:
      if (a[1]) memset(gp<uint8_t>(a[1]), 0, 144);
      *out = Sys::ok();
      return true;
    case B_setrlimit:
      *out = Sys::ok();
      return true;
    case B_sigpending:
      if (a[0]) memset(gp<uint8_t>(a[0]), 0, 4);
      *out = Sys::ok();
      return true;
    case B_task_read_for_pid:
    case B_task_inspect_for_pid:
      *out = Sys::fail(d::EPERM_);
      return true;
    default:
      return false;
  }
}


}  // namespace idroid::trap
