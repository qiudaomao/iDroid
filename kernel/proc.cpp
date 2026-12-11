// SPDX-License-Identifier: GPL-3.0-or-later

#include "proc.h"

#include "battery.h"
#include "gpu.h"
#include "hostlink.h"
#include "identity.h"
#include "iokit.h"
#include "iosurface.h"

#include <fcntl.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdlib>
#include <cstdio>
#include <cstring>

#include "commpage.h"
#include "darwin.h"
#include "ipc.h"
#include "kevent.h"
#include "loader.h"
#include "log.h"
#include "mig.h"
#include "path.h"
#include "shm.h"
#include "signals.h"
#include "threads.h"
#include "trap.h"
#include "vm.h"

namespace idroid {
extern char g_exe_path[1024];
}

namespace idroid::proc {
const char* g_guest_env[16];
int g_nguest_env = 0;
const char* g_panel_env = nullptr;
namespace {

namespace d = idroid::darwin;
constexpr int kMaxProcs = 512;

pid_t fork_guest() {
  battery::before_fork();
  hostlink::battery_before_fork();
  hostlink::volume_before_fork();
  pid_t child = ::fork();
  const int saved_errno = errno;
  hostlink::volume_after_fork(child == 0);
  hostlink::battery_after_fork(child == 0);
  battery::after_fork(child == 0);
  errno = saved_errno;
  return child;
}

struct Proc {
  bool used;
  bool exited;
  bool sigchld_sent;
  int32_t pid;
  int32_t ppid;
  int32_t host_pid;
  int32_t task;
  int32_t status;
  int32_t suspend_count;          // > 0: held before entering guest code
  std::atomic<uint32_t> suspend_seq;
  uint32_t execs;                 // EVFILT_PROC: images entered (NOTE_EXEC)
  uint32_t forks;                 // children created (NOTE_FORK)
  char path[256];
  char comm[17];                  // the executable's name (p_comm, MAXCOMLEN), from its full path
  Cred cred;                      // inherited by spawned children
  bool sugid;                     // P_SUGID: set by setuid/setgid exec or cred change
  char login[32];                 // session login name (setlogin/getlogin)
  uint32_t persona;               // kNoPersona, or the persona it was spawned into (inherited)
  bool task_gone;                 // its task (port space) has been destroyed
  bool sandboxed;                 // a sandbox profile was applied to it (inherited); see set_sandboxed
  char container[512];            // sandbox data container path, if containerized
  uint64_t dyld_info_addr;        // dyld_all_image_infos address (proc_info SET_DYLD_IMAGES)
  uint64_t dyld_info_size;        // dyld_all_image_infos size
  uint8_t audit_info[48];         // BSM auditinfo_addr_t (auid at +0, asid at +36)
  uint64_t coalitions[2];         // [0] resource coalition id, [1] jetsam coalition id
};

struct AuditSession {
  int32_t asid;
  uint8_t info[48];
};

constexpr int kMaxAuditSessions = 64;

struct Table {
  shm::Lock lock;
  std::atomic<uint32_t> events;  // bumped on every exec, fork and exit (EVFILT_PROC)
  void* slots[8];                // shared kernel objects other modules keep (by name below)
  int32_t next_pid;
  std::atomic<int32_t> next_asid;
  std::atomic<uint64_t> next_coalition;
  AuditSession sessions[kMaxAuditSessions];
  Proc procs[kMaxProcs];  // a slot stays taken until the process is reaped
};

Table* g;
int g_self = 0;  // slot (== task) of this process

Proc& self() { return g->procs[g_self]; }

// p_comm as XNU sets it at exec: the last component of the full path, before `path` may
// cut it off.
void set_comm(Proc& p, const char* full_path) {
  const char* base = strrchr(full_path, '/');
  snprintf(p.comm, sizeof p.comm, "%s", base ? base + 1 : full_path);
}

// An exec of a running process (not a spawned child's first image): NOTE_EXEC.
void note_exec() {
  {
    shm::Hold h(g->lock);
    self().execs++;
  }
  shm::wake_all(&g->events);
}

Proc* by_pid(int32_t pid) {
  for (auto& p : g->procs)
    if (p.used && p.pid == pid) return &p;
  return nullptr;
}

// posix_spawn's persona attributes (_posix_spawn_persona_info: id, flags, uid, gid): the
// process enters the persona, with the ids the flags name (POSIX_SPAWN_PERSONA_UID/GID).
void adopt_persona(Proc& p, const uint32_t* info) {
  p.persona = info[0];
  if (info[1] & 0x10000) p.cred.ruid = p.cred.euid = p.cred.svuid = info[2];
  if (info[1] & 0x20000) p.cred.rgid = p.cred.egid = p.cred.svgid = info[3];
}

Proc* by_host_pid(int32_t hp) {
  for (auto& p : g->procs)
    if (p.used && p.host_pid == hp) return &p;
  return nullptr;
}

// Copies a NULL-terminated guest string array into the host heap.
// True when --only names this program (or is not given).
bool only_matches(const char* gpath) {
  if (!g_log_only[0]) return true;
  const char* base = strrchr(gpath, '/');
  base = base ? base + 1 : gpath;
  size_t n = strlen(base);
  for (const char* p = g_log_only; *p;) {
    const char* e = strchr(p, ',');
    size_t len = e ? static_cast<size_t>(e - p) : strlen(p);
    if (len == n && strncmp(p, base, n) == 0) return true;
    p += len + (e ? 1 : 0);
  }
  return false;
}

// The strings added to a program's environment, into `out` (room for 17): the --guest-env
// ones, or none of them when --only names other programs (some daemons do not survive a
// changed environment), and the panel's, which every program gets. Returns how many.
int guest_env(const char* gpath, const char** out) {
  int n = 0;
  if (only_matches(gpath))
    for (int i = 0; i < g_nguest_env; ++i) {
      // A later --guest-env of the same name replaces this one (ikernel.args, which follows
      // the app's options, overrides them): a guest's getenv finds the first of a name.
      const char* eq = strchr(g_guest_env[i], '=');
      size_t len = eq ? static_cast<size_t>(eq - g_guest_env[i]) + 1 : strlen(g_guest_env[i]) + 1;
      bool replaced = false;
      for (int j = i + 1; j < g_nguest_env && !replaced; ++j)
        replaced = strncmp(g_guest_env[i], g_guest_env[j], len) == 0;
      if (!replaced) out[n++] = g_guest_env[i];
    }
  if (g_panel_env) out[n++] = g_panel_env;
  return n;
}

// `extra`: strings appended to the copy (--guest-env, for every program's environment).
char** copy_strings(uint64_t arr, const char* const* extra = nullptr, int nextra = 0) {
  const uint64_t* v = reinterpret_cast<const uint64_t*>(arr);
  size_t n = 0;
  while (v && v[n]) ++n;
  char** r = static_cast<char**>(calloc(n + nextra + 1, sizeof(char*)));
  for (size_t i = 0; i < n; ++i) r[i] = strdup(reinterpret_cast<const char*>(v[i]));
  for (int i = 0; i < nextra; ++i) r[n + i] = strdup(extra[i]);
  return r;
}

const int kSigMap[][2] = {  // Darwin, Linux (those that differ)
    {7, 0} /*SIGEMT*/, {10, SIGBUS}, {12, SIGSYS}, {16, SIGURG}, {17, SIGSTOP}, {18, SIGTSTP},
    {19, SIGCONT}, {20, SIGCHLD}, {23, SIGIO}, {29, 0} /*SIGINFO*/, {30, SIGUSR1}, {31, SIGUSR2},
    {21, SIGTTIN}, {22, SIGTTOU}, {24, SIGXCPU}, {25, SIGXFSZ}, {26, SIGVTALRM}, {27, SIGPROF},
    {28, SIGWINCH}};

int wait_status_to_darwin(int st) {
  if (WIFSIGNALED(st)) return (st & ~0x7f) | (linux_signal_to_darwin(WTERMSIG(st)) & 0x7f);
  if (WIFSTOPPED(st)) return (linux_signal_to_darwin(WSTOPSIG(st)) << 8) | 0x7f;
  return st;
}

}  // namespace

int darwin_signal_to_linux(int sig) {
  for (auto& m : kSigMap)
    if (m[0] == sig) return m[1];
  return sig;
}

int linux_signal_to_darwin(int sig) {
  for (auto& m : kSigMap)
    if (m[1] == sig && m[1]) return m[0];
  return sig;
}

namespace {
const char* const kSlotNames[8] = {"personas", "fileports", "sysv"};
}

void* shared_slot(const char* name, size_t size) {
  for (int i = 0; i < 8; ++i)
    if (kSlotNames[i] && strcmp(kSlotNames[i], name) == 0) {
      // Made by the first process (before any fork), so every process has the same pointer.
      if (!g->slots[i]) g->slots[i] = shm::alloc(size);
      return g->slots[i];
    }
  return nullptr;
}

void init_first(int32_t pid) {
  g = shm::make<Table>();
  g->next_pid = pid + 1;
  g->next_asid.store(100001, std::memory_order_relaxed);
  g->next_coalition.store(100, std::memory_order_relaxed);
  shared_slot("personas", 32 * 1024);
  shared_slot("fileports", 64 * 1024);
  shared_slot("sysv", 64 * 1024);
  Proc& p = g->procs[0];
  p.used = true;
  p.pid = pid;
  p.ppid = 0;
  p.host_pid = getpid();
  p.task = 0;
  snprintf(p.login, sizeof p.login, "%s", "root");
  p.persona = kNoPersona;
  p.coalitions[0] = 1;
  p.coalitions[1] = 2;
  int32_t auid = -1, asid = 100000;
  uint64_t aflags = 1;  // AU_SESSION_FLAG_IS_INITIAL
  memcpy(p.audit_info + 0, &auid, 4);
  memcpy(p.audit_info + 36, &asid, 4);
  memcpy(p.audit_info + 40, &aflags, 8);
  g->sessions[0].asid = asid;
  memcpy(g->sessions[0].info, p.audit_info, 48);
  g_self = 0;
}

int32_t self_pid() { return self().pid; }

std::atomic<uint32_t>* events_word() { return g ? &g->events : nullptr; }

bool event_state(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  *execs = p->execs;
  *forks = p->forks;
  *exited = p->exited;
  *status = p->status;
  return true;
}

int task_of_pid(int32_t pid) {
  Proc* p = by_pid(pid);
  return p && !p->exited ? p->task : -1;
}

void exec_image(const char* path_in, const char* const* argv_in, const char* const* envp_in) {
  // Copy everything that may live in the old image first.
  char path_buf[1024];
  snprintf(path_buf, sizeof path_buf, "%s", path_in);
  int argc = 0, nenv = 0;
  while (argv_in && argv_in[argc]) ++argc;
  while (envp_in && envp_in[nenv]) ++nenv;
  char** argv = static_cast<char**>(calloc(argc + 1, sizeof(char*)));
  char** envp = static_cast<char**>(calloc(nenv + 1, sizeof(char*)));
  for (int i = 0; i < argc; ++i) argv[i] = strdup(argv_in[i]);
  for (int i = 0; i < nenv; ++i) envp[i] = strdup(envp_in[i]);

  snprintf(g_exe_path, 1024, "%s", path_buf);
  snprintf(self().path, sizeof self().path, "%s", path_buf);
  set_comm(self(), path_buf);
  {
    // The host thread name shows the guest program in ps/top (15 characters).
    const char* base = strrchr(path_buf, '/');
    prctl(PR_SET_NAME, base ? base + 1 : path_buf, 0, 0, 0);
    log_program(base ? base + 1 : path_buf);
  }

  ILOG(kLoad, "exec %s: fd0 %s", path_buf, fcntl(0, F_GETFD) >= 0 ? "open" : "closed");
  {
    shm::Hold h(g->lock);
    self().dyld_info_addr = 0;
    self().dyld_info_size = 0;
  }
  iosurface::reset();
  gpu::reset();
  trap::reset_signals_on_exec();
  loader::reset_and_map_shared_cache(loader::shared_cache_dir());
  commpage::install();
  loader::Image exe;
  bool is_script = false;
  int load_err = loader::map_executable(path_buf, &exe);
  if (load_err == 8 /* ENOEXEC */) {
    // Support #! script interpreters (e.g. shell scripts invoked directly).
    char hscript[path::kMax];
    if (path::resolve(path_buf, true, hscript) == 0) {
      int sfd = open(hscript, O_RDONLY | O_CLOEXEC);
      if (sfd >= 0) {
        char line[512];
        ssize_t n = read(sfd, line, sizeof line - 1);
        close(sfd);
        if (n >= 3 && line[0] == '#' && line[1] == '!') {
          line[n] = 0;
          if (char* nl = strpbrk(line, "\r\n")) *nl = 0;
          char* p = line + 2;
          while (*p == ' ' || *p == '\t') ++p;
          char* interp = p;
          while (*p && *p != ' ' && *p != '\t') ++p;
          char* iarg = nullptr;
          if (*p) {
            *p++ = 0;
            while (*p == ' ' || *p == '\t') ++p;
            if (*p) {
              iarg = p;
              char* end = iarg + strlen(iarg);
              while (end > iarg && (end[-1] == ' ' || end[-1] == '\t')) *--end = 0;
            }
          }
          if (interp[0] == '/') {
            int extra = iarg ? 2 : 1;
            int nargc = extra + (argc > 0 ? argc : 1);
            char** nargv = static_cast<char**>(calloc(nargc + 1, sizeof(char*)));
            int k = 0;
            nargv[k++] = strdup(interp);
            if (iarg) nargv[k++] = strdup(iarg);
            nargv[k++] = strdup(path_buf);
            for (int j = 1; j < argc; ++j) nargv[k++] = argv[j];
            if (argc > 0) free(argv[0]);
            free(argv);
            argv = nargv;
            argc = k;
            snprintf(path_buf, sizeof path_buf, "%s", interp);
            snprintf(g_exe_path, 1024, "%s", path_buf);
            snprintf(self().path, sizeof self().path, "%s", path_buf);
            set_comm(self(), path_buf);
            is_script = true;
            load_err = loader::map_executable(path_buf, &exe);
          }
        }
      }
    }
  }
  if (load_err) {
    logf("ikernel: cannot load %s: errno %d", path_buf, load_err);
    on_exit(127 << 8);
    _exit(127);
  }
  // Honor S_ISUID / S_ISGID on Mach-O executables (never on #! scripts) and update saved ids
  // and P_SUGID, matching XNU's exec credential transition.
  {
    char hexec[path::kMax];
    struct stat est{};
    bool have_stat = !is_script && path::resolve(path_buf, true, hexec) == 0 &&
                     stat(hexec, &est) == 0 && S_ISREG(est.st_mode);
    if (have_stat) d::apply_guest_mode(est, hexec, -1, true);
    shm::Hold h(g->lock);
    Cred& cr = self().cred;
    bool changed = false;
    if (have_stat) {
      if ((est.st_mode & S_ISUID) && est.st_uid != cr.euid) {
        cr.euid = est.st_uid;
        changed = true;
      }
      if ((est.st_mode & S_ISGID) && est.st_gid != cr.egid) {
        cr.egid = est.st_gid;
        changed = true;
      }
    }
    cr.svuid = cr.euid;
    cr.svgid = cr.egid;
    self().sugid = changed || (cr.ruid != cr.euid) || (cr.rgid != cr.egid);
    if (changed) {
      ILOG(kLoad, "exec %s: sugid cred uid %u/%u/%u gid %u/%u/%u", path_buf,
           cr.ruid, cr.euid, cr.svuid, cr.rgid, cr.egid, cr.svgid);
    }
  }
  // The Sandbox policy puts a program into a sandbox as it is entered when its signature
  // names a profile, or when it is an app (those run in containers). "temporary-sandbox"
  // is the profile of daemons that have none of their own yet: it restricts nothing, and
  // such a process does not count as sandboxed (LaunchServices lets it map its database).
  static const char* const kProfileKeys[] = {"com.apple.private.sandbox.profile:embedded",
                                             "com.apple.private.sandbox.profile", "seatbelt-profiles"};
  bool profile = strstr(path_buf, "/var/containers/Bundle/Application/") != nullptr;
  char value[128];
  for (const char* key : kProfileKeys)
    if (trap::entitlement(path_buf, key, value, sizeof value) && strcmp(value, "temporary-sandbox")) profile = true;
  if (trap::entitlement(path_buf, "com.apple.private.security.container-required", value, sizeof value)) profile = true;
  if (profile) set_sandboxed();
  probes_enable(only_matches(path_buf));
  ThreadHost* th = current_thread();
  if (!th) th = thread_prepare();
  th->host_tid = static_cast<int32_t>(gettid());
  th->thread_port = ipc::kobject_port(mig::Kobj::kThread, 0);
  th->reply_port = 0;
  // An execve's call does not return to the old image: the thread is in no call.
  th->in_call = nullptr;
  th->call_state = 0;
  th->suspend_count = 0;
  th->stopped = 0;

  uint64_t lo, hi;
  uint64_t sp = loader::build_stack(exe, path_buf, argc, argv, envp, &lo, &hi, th->thread_port);
  loader::Image dyld;
  if (int e = loader::map_dylinker("/usr/lib/dyld", &dyld)) fatal("cannot load dyld: errno %d", e);

  // posix_spawn with START_SUSPENDED: hold until task_resume/pid_resume.
  while (true) {
    uint32_t seq = self().suspend_seq.load();
    if (__atomic_load_n(&self().suspend_count, __ATOMIC_ACQUIRE) <= 0) break;
    shm::wait(&self().suspend_seq, seq, -1);
  }

  ILOG(kLoad, "exec %s: dyld %#llx sp %#llx", path_buf, (unsigned long long)dyld.entry,
       (unsigned long long)sp);
  threads::GuestRegs r{};
  r.pc = dyld.entry;
  r.sp = sp;
  idroid_enter_guest_regs(&r.x[0]);
}

void on_exit(int status) {
  if (!g) return;
  if (self().pid == 1 || log_on(Log::kLoad))
    logf("ikernel: pid %d (%s) exits, status %#x", self().pid, self().path, status);
  {
    shm::Hold h(g->lock);
    self().status = status;
    self().exited = true;  // its task slot may be reused; the entry waits for the reaper
  }
  shm::wake_all(&g->events);
  ipc::task_destroy(self().task);
  self().task_gone = true;
}

// A process that is killed (SIGKILL from another guest, from Android, a crash inside the
// kernel) never gets to say so. Its parent finds out here: called from time to time in
// every process that has children, it marks those that have died exited (EVFILT_PROC
// then tells the guest, which reaps them) and ends their tasks. Returns whether this
// process has children that run.
bool poll_children() {
  struct Child { int slot; pid_t host; };
  static thread_local Child kids[kMaxProcs];
  int n = 0;
  {
    shm::Hold h(g->lock);
    for (int k = 0; k < kMaxProcs; ++k) {
      Proc& p = g->procs[k];
      if (!p.used || p.exited || p.ppid != self().pid || p.host_pid <= 0) continue;
      kids[n++] = {k, p.host_pid};
    }
  }
  bool running = false;
  for (int i = 0; i < n; ++i) {
    siginfo_t si{};
    // WNOWAIT: the guest's wait4 collects it.
    if (waitid(P_PID, static_cast<id_t>(kids[i].host), &si, WEXITED | WNOHANG | WNOWAIT) != 0 || si.si_pid == 0) {
      running = true;
      continue;
    }
    int task = -1;
    {
      shm::Hold h(g->lock);
      Proc& p = g->procs[kids[i].slot];
      if (!p.used || p.exited || p.host_pid != kids[i].host) continue;  // said so itself meanwhile
      // It ended without saying so: by a signal of the host's (the guest's own faults and
      // exits are reported by the process itself).
      logf("ikernel: pid %d (%s, host %d) ended without notice: %s %d", p.pid, p.path, kids[i].host,
           si.si_code == CLD_EXITED ? "exit status" : "host signal", si.si_status);
      p.status = si.si_code == CLD_EXITED ? (si.si_status & 0xff) << 8 : linux_signal_to_darwin(si.si_status) & 0x7f;
      p.exited = true;
      if (!p.task_gone) { task = p.task; p.task_gone = true; }
    }
    if (task >= 0) ipc::task_destroy(task);
    shm::wake_all(&g->events);
  }
  return running;
}

bool waitable_child(int32_t* pid_out, uint32_t* uid_out, int32_t* status_out, int32_t* code_out,
                    bool once_per_exit) {
  siginfo_t si{};
  if (once_per_exit) {
    struct Child { int slot; pid_t host; int32_t pid; uint32_t uid; };
    Child kids[64];
    int n = 0;
    {
      shm::Hold h(g->lock);
      for (int k = 0; k < kMaxProcs && n < 64; ++k) {
        Proc& p = g->procs[k];
        if (!p.used || p.ppid != self().pid || p.host_pid <= 0 || p.sigchld_sent) continue;
        kids[n++] = {k, p.host_pid, p.pid, p.cred.ruid};
      }
    }
    for (int i = 0; i < n; ++i) {
      si = {};
      if (waitid(P_PID, static_cast<id_t>(kids[i].host), &si, WEXITED | WNOHANG | WNOWAIT) == 0 &&
          si.si_pid == kids[i].host) {
        {
          shm::Hold h(g->lock);
          Proc& p = g->procs[kids[i].slot];
          if (!p.used || p.host_pid != kids[i].host || p.sigchld_sent) continue;
          p.sigchld_sent = true;
        }
        if (pid_out) *pid_out = kids[i].pid;
        if (uid_out) *uid_out = kids[i].uid;
        if (status_out)
          *status_out = si.si_code == CLD_EXITED ? (si.si_status & 0xff) : linux_signal_to_darwin(si.si_status);
        if (code_out) *code_out = si.si_code == CLD_EXITED ? 1 /*CLD_EXITED*/ : 2 /*CLD_KILLED*/;
        return true;
      }
    }
    return false;
  }
  if (waitid(P_ALL, 0, &si, WEXITED | WNOHANG | WNOWAIT) != 0 || si.si_pid == 0) return false;
  int32_t gpid = si.si_pid;
  uint32_t uid = 0;
  {
    shm::Hold h(g->lock);
    if (Proc* p = by_host_pid(si.si_pid)) {
      gpid = p->pid;
      uid = p->cred.ruid;
    }
  }
  if (pid_out) *pid_out = gpid;
  if (uid_out) *uid_out = uid;
  if (status_out) {
    *status_out = si.si_code == CLD_EXITED ? (si.si_status & 0xff) : linux_signal_to_darwin(si.si_status);
  }
  if (code_out) *code_out = si.si_code == CLD_EXITED ? 1 /*CLD_EXITED*/ : 2 /*CLD_KILLED*/;
  return true;
}

// posix_spawn(pid_t* pid, const char* path, struct _posix_spawn_args_desc* adesc,
//             char** argv, char** envp)
trap::Sys posix_spawn(trap::Ctx& c, const uint64_t* a) {
  char hpath[path::kMax];
  const char* gpath = reinterpret_cast<const char*>(a[1]);
  if (int e = path::resolve(gpath, true, hpath)) return trap::Sys::fail(e);
  if (access(hpath, X_OK) != 0) return trap::Sys::fail(d::err(errno));

  short flags = 0;
  uint64_t fa = 0, pa = 0;
  uint32_t sigmask = 0;
  uint32_t persona[4] = {};
  bool have_persona = false;
  uint64_t spawn_coalitions[2] = {};
  bool spawn_sandbox = false;
  char spawn_container[512] = {};
  if (a[2]) {
    const uint64_t* desc = reinterpret_cast<const uint64_t*>(a[2]);
    uint64_t attr = desc[1];
    fa = desc[3];
    pa = desc[5];
    if (desc[6] >= 8 && desc[7]) {
      // _posix_spawn_mac_policy_extensions: {alloc, count, {policy name[128], data, length}...}.
      // Data for the "Sandbox" policy is sandbox_spawnattrs_t: container length at +0x0c and
      // null-terminated container path at +0x50 (_sandbox_spawnattrs_setcontainer).
      const uint8_t* mx = reinterpret_cast<const uint8_t*>(desc[7]);
      int32_t count;
      memcpy(&count, mx + 4, 4);
      for (int32_t i = 0; i < count && 8 + (i + 1) * 144ull <= desc[6]; ++i) {
        const uint8_t* ent = mx + 8 + i * 144ull;
        if (!strncmp(reinterpret_cast<const char*>(ent), "Sandbox", 128)) {
          spawn_sandbox = true;
          uint64_t sdata = 0, slen = 0;
          memcpy(&sdata, ent + 128, 8);
          memcpy(&slen, ent + 136, 8);
          if (sdata && slen > 0x50 && vm::range_in_guest(sdata, 0x51)) {
            uint32_t clen = 0;
            memcpy(&clen, reinterpret_cast<const void*>(sdata + 0x0c), 4);
            if (clen > 0 && clen < sizeof(spawn_container) && 0x50ull + clen <= slen &&
                vm::range_in_guest(sdata + 0x50, clen)) {
              memcpy(spawn_container, reinterpret_cast<const void*>(sdata + 0x50), clen);
              spawn_container[clen] = 0;
            } else {
              const char* cp = reinterpret_cast<const char*>(sdata + 0x50);
              if (cp[0] == '/') {
                uint64_t maxn = slen - 0x50;
                if (maxn >= sizeof(spawn_container)) maxn = sizeof(spawn_container) - 1;
                size_t n = strnlen(cp, static_cast<size_t>(maxn));
                memcpy(spawn_container, cp, n);
                spawn_container[n] = 0;
              }
            }
          }
        }
      }
    }
    if (desc[8] >= 48 && desc[9]) {
      // _posix_spawn_coalition_info: two 24-byte entries (resource at +0, jetsam at +24),
      // each starting with uint64_t psci_id.
      const uint8_t* ci = reinterpret_cast<const uint8_t*>(desc[9]);
      memcpy(&spawn_coalitions[0], ci + 0, 8);
      memcpy(&spawn_coalitions[1], ci + 24, 8);
    }
    if (desc[10] >= 16 && desc[11]) {
      // _posix_spawn_persona_info: id, flags, uid, gid, ...
      memcpy(persona, reinterpret_cast<void*>(desc[11]), 16);
      have_persona = true;
      ILOG(kLoad, "posix_spawn %s: persona id %u flags %#x uid %u gid %u", gpath, persona[0], persona[1],
           persona[2], persona[3]);
    }
    if (attr) {
      memcpy(&flags, reinterpret_cast<void*>(attr), 2);
      memcpy(&sigmask, reinterpret_cast<uint8_t*>(attr) + 8, 4);
    }
  }
  (void)sigmask;
  bool setexec = flags & 0x40;
  char** argv = copy_strings(a[3]);
  const char* added[17];
  const int nadded = guest_env(gpath, added);
  char** envp = copy_strings(a[4], added, nadded);
  if (!spawn_container[0] && envp) {
    // Fallback when launchd/runningboardd passes the app's Data container via
    // CFFIXED_USER_HOME or HOME without sandbox_spawnattrs_setcontainer.
    auto is_container_home = [](const char* v) {
      return strncmp(v, "/private/var/mobile/Containers/Data/", 36) == 0 ||
             strncmp(v, "/var/mobile/Containers/Data/", 28) == 0 ||
             strncmp(v, "/private/var/containers/Data/", 29) == 0 ||
             strstr(v, "/Library/Containers/") != nullptr;
    };
    const char* found = nullptr;
    for (char** s = envp; *s; ++s) {
      if (strncmp(*s, "CFFIXED_USER_HOME=", 18) == 0 && is_container_home(*s + 18)) {
        found = *s + 18;
        break;
      }
      if (!found && strncmp(*s, "HOME=", 5) == 0 && is_container_home(*s + 5)) found = *s + 5;
    }
    if (found) snprintf(spawn_container, sizeof spawn_container, "%s", found);
  }

  int32_t pid;
  int slot;   // the child's task
  int pslot;  // its process table slot
  if (setexec) {
    pid = self().pid;
    slot = self().task;
    pslot = g_self;
    if (have_persona) {
      shm::Hold h(g->lock);
      adopt_persona(self(), persona);
    }
    if (spawn_coalitions[0] || spawn_coalitions[1]) {
      shm::Hold h(g->lock);
      if (spawn_coalitions[0]) self().coalitions[0] = spawn_coalitions[0];
      if (spawn_coalitions[1]) self().coalitions[1] = spawn_coalitions[1];
    }
    if (spawn_sandbox) self().sandboxed = true;
    if (spawn_container[0]) {
      shm::Hold h(g->lock);
      snprintf(self().container, sizeof self().container, "%s", spawn_container);
    }
  } else {
    shm::Hold h(g->lock);
    pslot = -1;
    for (int k = 0; k < kMaxProcs; ++k)
      if (!g->procs[k].used) { pslot = k; break; }
    if (pslot < 0) return trap::Sys::fail(d::EAGAIN_);
    pid = g->next_pid++;
    slot = ipc::task_create_for_spawn(pid, self().task);
    if (slot < 0) return trap::Sys::fail(d::EAGAIN_);
    Proc& p = g->procs[pslot];
    memset(static_cast<void*>(&p), 0, sizeof p);
    p.used = true;
    p.pid = pid;
    p.ppid = self().pid;
    p.cred = self().cred;
    p.sugid = self().sugid;
    memcpy(p.login, self().login, sizeof p.login);
    p.persona = self().persona;
    memcpy(p.audit_info, self().audit_info, sizeof p.audit_info);
    p.coalitions[0] = spawn_coalitions[0] ? spawn_coalitions[0] : self().coalitions[0];
    p.coalitions[1] = spawn_coalitions[1] ? spawn_coalitions[1] : self().coalitions[1];
    p.sandboxed = self().sandboxed || spawn_sandbox;
    if (spawn_container[0]) snprintf(p.container, sizeof p.container, "%s", spawn_container);
    else memcpy(p.container, self().container, sizeof p.container);
    if (have_persona) adopt_persona(p, persona);
    self().forks++;
    shm::wake_all(&g->events);
    p.task = slot;
    p.suspend_count = (flags & 0x80) ? 1 : 0;  // POSIX_SPAWN_START_SUSPENDED
    snprintf(p.path, sizeof p.path, "%s", gpath);
    set_comm(p, gpath);
  }

  // Port actions: special ports for the child (TASK_BOOTSTRAP_PORT, ...).
  if (pa) {
    int count;
    memcpy(&count, reinterpret_cast<uint8_t*>(pa) + 4, 4);
    for (int i = 0; i < count && i < 4096; ++i) {  // a job with many services has hundreds (watch ports)
      const uint8_t* act = reinterpret_cast<const uint8_t*>(pa) + 8 + i * 24;
      int type, which;
      uint32_t port;
      memcpy(&type, act, 4);
      memcpy(&port, act + 8, 4);
      memcpy(&which, act + 20, 4);
      ILOG(kLoad, "posix_spawn %s: port action type %d port %#x which %d", gpath, type, port, which);
      if (type == 0) ipc::special_port_set(slot, which, port);          // PSPA_SPECIAL
      else if (type == 2) {                                             // PSPA_AU_SESSION
        uint64_t asid = 0;
        if (ipc::kobject_of(port, &asid) == mig::Kobj::kAuditSession) {
          shm::Hold h(g->lock);
          Proc& target = setexec ? self() : g->procs[pslot];
          int32_t sid = static_cast<int32_t>(asid);
          bool found = false;
          for (int k = 0; k < kMaxAuditSessions; ++k) {
            if (g->sessions[k].asid == sid) {
              memcpy(target.audit_info, g->sessions[k].info, 48);
              found = true;
              break;
            }
          }
          if (!found) memcpy(target.audit_info + 36, &sid, 4);
        }
      } else if (type == 4) ipc::registered_set(slot, which, port);     // PSPA_REGISTERED_PORTS
      else ILOG(kMissing, "posix_spawn port action type %d", type);
    }
  }

  pid_t host = setexec ? 0 : fork_guest();
  if (host < 0) return trap::Sys::fail(d::err(errno));
  if (host > 0) {
    {
      shm::Hold h(g->lock);
      g->procs[pslot].host_pid = host;
    }
    if (a[0]) memcpy(reinterpret_cast<void*>(a[0]), &pid, 4);
    for (char** s = argv; *s; ++s) free(*s);
    for (char** s = envp; *s; ++s) free(*s);
    free(argv);
    free(envp);
    ILOG(kTrap, "  posix_spawn %s -> pid %d (host %d, task %d)", gpath, pid, host, slot);
    return trap::Sys::ok();
  }

  // Child (or exec in place).
  if (!setexec) {
    g_self = pslot;
    {
      shm::Hold h(g->lock);
      g->procs[pslot].host_pid = getpid();
    }
    ipc::become_task(slot);
    threads::reset_after_fork();
    kevent::reset_after_fork();
    gpu::reset_after_fork();
    iosurface::reset_after_fork();
    iokit::reset_after_fork();
    mig::reset_after_fork();
    trap::reset_sync_after_fork();
  }
  // File actions.
  bool keep[1025] = {};
  if (fa) {
    int count;
    memcpy(&count, reinterpret_cast<uint8_t*>(fa) + 4, 4);
    for (int i = 0; i < count && i < 256; ++i) {
      const uint8_t* act = reinterpret_cast<const uint8_t*>(fa) + 8 + i * 1040;
      int type, fd;
      memcpy(&type, act, 4);
      memcpy(&fd, act + 4, 4);
      if (type == 2) { int nfd; memcpy(&nfd, act + 8, 4); if (nfd >= 0 && nfd < 1024) keep[nfd] = true; }
      else if (fd >= 0 && fd < 1024 && type != 1) keep[fd] = true;
      switch (type) {
        case 0: {  // OPEN
          int oflag;
          uint16_t mode;
          memcpy(&oflag, act + 8, 4);
          memcpy(&mode, act + 12, 2);
          char hp[path::kMax];
          if (path::resolve(reinterpret_cast<const char*>(act + 14), !(oflag & d::O_NOFOLLOW_), hp) == 0) {
            int nfd = open(hp, d::open_flags_to_linux(oflag), mode);
            if (nfd >= 0 && nfd != fd) {
              dup2(nfd, fd);
              close(nfd);
            }
          }
          break;
        }
        case 1: close(fd); break;                                      // CLOSE
        case 2: { int nfd; memcpy(&nfd, act + 8, 4); dup2(fd, nfd); break; }  // DUP2
        case 3: { int fl = fcntl(fd, F_GETFD); if (fl >= 0) fcntl(fd, F_SETFD, fl & ~FD_CLOEXEC); break; }
        case 5: path::chdir(reinterpret_cast<const char*>(act + 8)); break;  // CHDIR
        default: ILOG(kMissing, "posix_spawn file action %d", type); break;
      }
    }
  }
  if (flags & 0x4000) {  // CLOEXEC_DEFAULT: descriptors no action named are closed
    for (int fd = 0; fd < 1024; ++fd)
      if (!keep[fd] && fd != kLogFd) close(fd);
  }
  if (flags & 0x400) setsid();  // SETSID
  if (setexec) note_exec();
  exec_image(gpath, argv, envp);
}

// fork(): the child is a copy of this process (the host's fork) with only the calling
// thread, as a new task with an empty port space that inherits the special ports.
// Returns the child's pid and 0 to the parent, and (anything, 1) to the child.
trap::Sys fork() {
  int32_t pid;
  int slot, pslot = -1;
  {
    shm::Hold h(g->lock);
    for (int k = 0; k < kMaxProcs; ++k)
      if (!g->procs[k].used) { pslot = k; break; }
    if (pslot < 0) return trap::Sys::fail(d::EAGAIN_);
    pid = g->next_pid++;
    slot = ipc::task_create_for_spawn(pid, self().task);
    if (slot < 0) return trap::Sys::fail(d::EAGAIN_);
    Proc& p = g->procs[pslot];
    memset(static_cast<void*>(&p), 0, sizeof p);
    p.used = true;
    p.pid = pid;
    p.ppid = self().pid;
    p.cred = self().cred;
    p.sugid = self().sugid;
    memcpy(p.login, self().login, sizeof p.login);
    p.persona = self().persona;
    memcpy(p.audit_info, self().audit_info, sizeof p.audit_info);
    p.coalitions[0] = self().coalitions[0];
    p.coalitions[1] = self().coalitions[1];
    p.sandboxed = self().sandboxed;
    memcpy(p.container, self().container, sizeof p.container);
    p.task = slot;
    snprintf(p.path, sizeof p.path, "%s", self().path);
    memcpy(p.comm, self().comm, sizeof p.comm);
    self().forks++;
    shm::wake_all(&g->events);
  }
  pid_t host = fork_guest();
  if (host < 0) {
    int e = errno;
    shm::Hold h(g->lock);
    g->procs[pslot].used = false;
    return trap::Sys::fail(d::err(e));
  }
  if (host > 0) {
    shm::Hold h(g->lock);
    g->procs[pslot].host_pid = host;
    ILOG(kTrap, "  fork -> pid %d (host %d, task %d)", pid, host, slot);
    return trap::Sys::ok(static_cast<uint64_t>(pid), 0);
  }
  g_self = pslot;
  {
    shm::Hold h(g->lock);
    g->procs[pslot].host_pid = getpid();
  }
  ipc::become_task(slot);
  threads::reset_after_fork();
  kevent::reset_after_fork();
  gpu::reset_after_fork();
  iosurface::reset_after_fork();
  iokit::reset_after_fork();
  mig::reset_after_fork();
  trap::reset_sync_after_fork();
  if (ThreadHost* th = current_thread()) {
    th->host_tid = static_cast<int32_t>(gettid());
    th->thread_port = ipc::kobject_port(mig::Kobj::kThread, 0);
    th->reply_port = 0;
  }
  return trap::Sys::ok(static_cast<uint64_t>(pid), 1);
}

// execve(path, argv, envp)
trap::Sys execve(trap::Ctx& c, const uint64_t* a) {
  char hpath[path::kMax];
  const char* gpath = reinterpret_cast<const char*>(a[0]);
  if (int e = path::resolve(gpath, true, hpath)) return trap::Sys::fail(e);
  if (access(hpath, X_OK) != 0) return trap::Sys::fail(d::err(errno));
  char path_copy[1024];
  snprintf(path_copy, sizeof path_copy, "%s", gpath);
  char** argv = copy_strings(a[1]);
  const char* added[17];
  const int nadded = guest_env(gpath, added);
  char** envp = copy_strings(a[2], added, nadded);
  // Other threads of the old image end with it (exec keeps only the calling thread).
  threads::kill_others();
  threads::reset_after_fork();
  kevent::reset_after_fork();
  gpu::reset_after_fork();
  iosurface::reset_after_fork();
  iokit::reset_after_fork();
  mig::reset_after_fork();
  trap::reset_sync_after_fork();
  note_exec();
  exec_image(path_copy, argv, envp);
}

// The identity the calling thread has assumed (settid), if any: that of the process whose
// pid is t_assumed_by. A fork's child (another pid) acts as its process again: XNU takes
// the child's credentials from the process, not from the forking thread.
static thread_local int32_t t_assumed_by;  // 0: none
static thread_local Cred t_cred;

static bool assumed() { return t_assumed_by && t_assumed_by == self().pid; }

Cred& cred() { return assumed() ? t_cred : self().cred; }

bool is_sugid() { return self().sugid; }

void set_sugid(bool v) { self().sugid = v; }

void set_login(const char* name) {
  shm::Hold h(g->lock);
  snprintf(self().login, sizeof self().login, "%s", name && name[0] ? name : "root");
}

void get_login(char* out, size_t cap) {
  if (!out || !cap) return;
  shm::Hold h(g->lock);
  const char* src = self().login[0] ? self().login : "root";
  snprintf(out, cap, "%s", src);
}

int assume_identity(uint32_t uid, uint32_t gid) {
  if (self().cred.euid != 0) return d::EPERM_;
  if (uid == kAuthIdNone) {
    if (!assumed()) return d::EPERM_;
    t_assumed_by = 0;
    return 0;
  }
  if (assumed()) return d::EPERM_;
  t_cred = {uid, uid, uid, gid, gid, gid, 0, {}};
  t_assumed_by = self().pid;
  return 0;
}

// The Sandbox policy. Profiles are not evaluated here, so nothing is ever denied; what is
// kept is whether a process has had one applied, which programs ask about themselves
// (sandbox_check with no operation) and some insist on.
void set_sandboxed() { self().sandboxed = true; }

bool sandboxed(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p && p->sandboxed;
}

void set_container(int32_t pid, const char* path) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  if (!p) return;
  if (path && path[0]) snprintf(p->container, sizeof p->container, "%s", path);
  else p->container[0] = 0;
}

bool container_of_pid(int32_t pid, char* out, size_t cap) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  if (!p || !p->container[0]) return false;
  snprintf(out, cap, "%s", p->container);
  return true;
}

uint32_t persona_of_pid(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return kNoPersona;
  if (p->persona == kNoPersona && identity::watch()) return kSystemPersona;
  return p->persona;
}

bool cred_of_pid(int32_t pid, Cred* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  *out = p->cred;
  return true;
}

bool cred_of_host_pid(int32_t hpid, Cred* out, int32_t* gpid_out) {
  shm::Hold h(g->lock);
  Proc* p = by_host_pid(hpid);
  if (!p) return false;
  if (out) *out = p->cred;
  if (gpid_out) *gpid_out = p->pid;
  return true;
}

uint64_t alloc_coalition() {
  return g ? g->next_coalition.fetch_add(1, std::memory_order_relaxed) : 100;
}

bool coalitions_of_pid(int32_t pid, uint64_t out[2]) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  if (!p) return false;
  out[0] = p->coalitions[0] ? p->coalitions[0] : 1;
  out[1] = p->coalitions[1] ? p->coalitions[1] : 2;
  return true;
}

int host_pids(int32_t* out, int cap) {
  shm::Hold h(g->lock);
  int n = 0;
  for (auto& p : g->procs)
    if (p.used && !p.exited && p.host_pid > 0 && n < cap) out[n++] = p.host_pid;
  return n;
}

int32_t host_pid_of(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p ? p->host_pid : -1;
}

// wait4(pid, status*, options, rusage*)
trap::Sys wait4(trap::Ctx& c, const uint64_t* a) {
  int32_t gpid = static_cast<int32_t>(a[0]);
  pid_t hpid = -1;
  if (gpid > 0) {
    shm::Hold h(g->lock);
    Proc* p = by_pid(gpid);
    if (!p || p->ppid != self().pid) return trap::Sys::fail(d::ECHILD_);
    hpid = p->host_pid;
  }
  int options = static_cast<int>(a[2]) & (WNOHANG | WUNTRACED);
  int st = 0;
  pid_t r;
  do {
    r = waitpid(hpid, &st, options);
  } while (r < 0 && errno == EINTR);
  if (r < 0) return trap::Sys::fail(d::err(errno));
  if (r == 0) return trap::Sys::ok(0);
  int32_t out_pid = 0;
  int reap_task = -1;
  {
    shm::Hold h(g->lock);
    Proc* p = by_host_pid(r);
    if (p) {
      out_pid = p->pid;
      if (WIFEXITED(st) || WIFSIGNALED(st)) {
        p->exited = true;
        p->used = false;
        if (!p->task_gone) reap_task = p->task;  // (its slot may be another process's by now)
        p->task_gone = true;
      }
    }
  }
  if (reap_task >= 0) ipc::task_destroy(reap_task);  // when the child could not (killed)
  int dst = wait_status_to_darwin(st);
  if (a[1]) memcpy(reinterpret_cast<void*>(a[1]), &dst, 4);
  if (a[3]) memset(reinterpret_cast<void*>(a[3]), 0, 144);
  return trap::Sys::ok(static_cast<uint64_t>(out_pid));
}

// kill(pid, signum, posix)
trap::Sys kill(trap::Ctx& c, const uint64_t* a) {
  int32_t gpid = static_cast<int32_t>(a[0]);
  int sig = darwin_signal_to_linux(static_cast<int>(a[1]));
  pid_t hpid;
  {
    shm::Hold h(g->lock);
    if (gpid <= 0) {
      ILOG(kMissing, "kill to group %d", gpid);
      return trap::Sys::ok();
    }
    Proc* p = by_pid(gpid);
    if (!p) return trap::Sys::fail(d::ESRCH_);
    hpid = p->host_pid;
  }
  if (sig == 0) return trap::Sys::ok();
  if (sig == SIGCONT) {
    // Also releases a child held by POSIX_SPAWN_START_SUSPENDED.
    Proc* p;
    {
      shm::Hold h(g->lock);
      p = by_pid(gpid);
    }
    if (p && p->suspend_count > 0) {
      __atomic_store_n(&p->suspend_count, 0, __ATOMIC_RELEASE);
      shm::wake_all(&p->suspend_seq);
    }
  }
  if (gpid == self().pid && sig != SIGKILL && sig != SIGSTOP && sig != SIGCONT) {
    trap::post_self_signal(static_cast<int>(a[1]));
    return trap::Sys::ok();
  }
  if (::kill(hpid, sig) != 0) return trap::Sys::fail(d::err(errno));
  if (sig == SIGKILL) {
    // Its parent looks for dead children when the process events change: tell it once
    // the process is gone (a moment; not waited for longer).
    for (int i = 0; i < 50; ++i) {
      char path[40], buf[128];
      snprintf(path, sizeof path, "/proc/%d/stat", hpid);
      int fd = open(path, O_RDONLY | O_CLOEXEC);
      if (fd < 0) break;
      ssize_t n = read(fd, buf, sizeof buf - 1);
      close(fd);
      if (n <= 0) break;
      buf[n] = 0;
      const char* paren = strrchr(buf, ')');
      if (paren && (paren[2] == 'Z' || paren[2] == 'X')) break;
      usleep(2000);
    }
    shm::wake_all(&g->events);
  }
  return trap::Sys::ok();
}

bool path_of(int32_t pid, char* out, size_t cap) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  if (out && cap) snprintf(out, cap, "%s", p->path);
  return true;
}

int32_t ppid_of(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p ? p->ppid : -1;
}

bool info_of_pid(int32_t pid, Info* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  memcpy(out->comm, p->comm, sizeof out->comm);
  out->ppid = p->ppid;
  out->cred = p->cred;
  out->exited = p->exited;
  return true;
}

static AuditSession* find_or_alloc_session(int32_t asid, bool create) {
  AuditSession* empty = nullptr;
  for (int i = 0; i < kMaxAuditSessions; ++i) {
    if (g->sessions[i].asid == asid) return &g->sessions[i];
    if (!empty && g->sessions[i].asid == 0) empty = &g->sessions[i];
  }
  if (!create) return nullptr;
  AuditSession* slot = empty ? empty : &g->sessions[kMaxAuditSessions - 1];
  slot->asid = asid;
  memset(slot->info, 0, sizeof slot->info);
  return slot;
}

void get_audit_addr(uint8_t out[48]) {
  shm::Hold h(g->lock);
  int32_t asid = 0;
  memcpy(&asid, self().audit_info + 36, 4);
  if (AuditSession* s = find_or_alloc_session(asid, false)) {
    memcpy(out, s->info, 48);
    return;
  }
  memcpy(out, self().audit_info, 48);
}

void set_audit_addr(const uint8_t in[48]) {
  uint8_t copy[48];
  memcpy(copy, in, 48);
  int32_t asid = 0;
  memcpy(&asid, copy + 36, 4);
  if (asid == -1 /* AU_ASSIGN_ASID */) {
    asid = g->next_asid.fetch_add(1, std::memory_order_relaxed);
    memcpy(copy + 36, &asid, 4);
  }
  shm::Hold h(g->lock);
  if (asid == 0) {
    memcpy(&asid, self().audit_info + 36, 4);
    memcpy(copy + 36, &asid, 4);
  }
  uint64_t in_flags = 0;
  memcpy(&in_flags, copy + 40, 8);
  if (AuditSession* s = find_or_alloc_session(asid, true)) {
    if (in_flags == 0) {
      // Updating auid/mask on an existing session without explicitly clearing flags: preserve them.
      uint64_t prev_flags = 0;
      memcpy(&prev_flags, s->info + 40, 8);
      if (prev_flags != 0) memcpy(copy + 40, &prev_flags, 8);
    }
    memcpy(s->info, copy, 48);
  }
  memcpy(self().audit_info, copy, 48);
}

int32_t self_asid() {
  shm::Hold h(g->lock);
  int32_t asid = 100000;
  memcpy(&asid, self().audit_info + 36, 4);
  return asid;
}

void set_self_asid(int32_t asid) {
  shm::Hold h(g->lock);
  if (AuditSession* s = find_or_alloc_session(asid, false)) {
    memcpy(self().audit_info, s->info, 48);
  } else {
    memcpy(self().audit_info + 36, &asid, 4);
  }
}

void audit_of_pid(int32_t pid, int32_t* auid, int32_t* asid) {
  int32_t ua = -1, sa = 100000;
  {
    shm::Hold h(g->lock);
    if (Proc* p = by_pid(pid)) {
      memcpy(&sa, p->audit_info + 36, 4);
      if (AuditSession* s = find_or_alloc_session(sa, false)) {
        memcpy(&ua, s->info + 0, 4);
      } else {
        memcpy(&ua, p->audit_info + 0, 4);
      }
    }
  }
  if (auid) *auid = ua;
  if (asid) *asid = sa;
}

bool get_audit_session_info(int32_t asid, uint8_t out[48]) {
  shm::Hold h(g->lock);
  if (AuditSession* s = find_or_alloc_session(asid, false)) {
    memcpy(out, s->info, 48);
    return true;
  }
  for (int i = 0; i < kMaxProcs; ++i) {
    if (!g->procs[i].used) continue;
    int32_t pasid = 0;
    memcpy(&pasid, g->procs[i].audit_info + 36, 4);
    if (pasid == asid) {
      memcpy(out, g->procs[i].audit_info, 48);
      return true;
    }
  }
  return false;
}

bool get_audit_pid_info(int32_t pid, uint8_t out[48]) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  int32_t sa = 0;
  memcpy(&sa, p->audit_info + 36, 4);
  if (AuditSession* s = find_or_alloc_session(sa, false)) {
    memcpy(out, s->info, 48);
    return true;
  }
  memcpy(out, p->audit_info, 48);
  return true;
}

uint64_t get_audit_session_flags() {
  shm::Hold h(g->lock);
  int32_t asid = 0;
  memcpy(&asid, self().audit_info + 36, 4);
  uint64_t flags = 0;
  if (AuditSession* s = find_or_alloc_session(asid, false)) {
    memcpy(&flags, s->info + 40, 8);
    return flags;
  }
  memcpy(&flags, self().audit_info + 40, 8);
  return flags;
}

void set_audit_session_flags(uint64_t flags) {
  shm::Hold h(g->lock);
  int32_t asid = 0;
  memcpy(&asid, self().audit_info + 36, 4);
  if (AuditSession* s = find_or_alloc_session(asid, true)) {
    memcpy(s->info + 40, &flags, 8);
    memcpy(self().audit_info, s->info, 48);
  } else {
    memcpy(self().audit_info + 40, &flags, 8);
  }
}

trap::Sys getppid() { return trap::Sys::ok(static_cast<uint64_t>(self().ppid)); }

trap::Sys suspend_resume(int32_t pid, bool suspend) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return trap::Sys::fail(d::ESRCH_);
  if (suspend) {
    __atomic_add_fetch(&p->suspend_count, 1, __ATOMIC_RELEASE);
  } else if (p->suspend_count > 0) {
    __atomic_sub_fetch(&p->suspend_count, 1, __ATOMIC_RELEASE);
    shm::wake_all(&p->suspend_seq);
  }
  return trap::Sys::ok();
}

int task_suspend_resume(int task, bool suspend) {
  int32_t pid = -1;
  {
    shm::Hold h(g->lock);
    for (auto& p : g->procs)
      if (p.used && !p.exited && p.task == task) pid = p.pid;
    if (pid < 0) return 4;
  }
  trap::Sys r = suspend_resume(pid, suspend);
  return r.err ? 4 : 0;
}

void set_dyld_info(int32_t pid, uint64_t addr, uint64_t size) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  if (!p) return;
  p->dyld_info_addr = addr;
  p->dyld_info_size = size;
}

bool dyld_info_of_task(int task, uint64_t* addr, uint64_t* size) {
  shm::Hold h(g->lock);
  for (auto& p : g->procs) {
    if (p.used && !p.exited && p.task == task) {
      if (addr) *addr = p.dyld_info_addr;
      if (size) *size = p.dyld_info_size;
      return true;
    }
  }
  return false;
}

}  // namespace idroid::proc
