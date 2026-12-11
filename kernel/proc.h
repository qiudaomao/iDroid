// SPDX-License-Identifier: GPL-3.0-or-later

// Guest processes: one host process each. The process table lives in the shared arena;
// guest pids are this kernel's own (launchd is 1), mapped to host pids.
#pragma once
#include <cstddef>
#include <cstdint>

#include <atomic>

#include "trap.h"

namespace idroid::proc {

// Sets up the process table with the first process (pid 1, task 0).
void init_first(int32_t pid);
int32_t self_pid();

// A kernel object shared by every process, created in the first one (names are fixed in
// proc.cpp: "personas").
void* shared_slot(const char* name, size_t size);

// EVFILT_PROC: a shared word bumped (and futex-woken) on every exec, fork and exit, and a
// process's counters. False if there is no such process.
std::atomic<uint32_t>* events_word();
bool event_state(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status);

// Replaces this process's guest image with `path` and enters it (dyld). The strings are
// copied before the old image goes. Used by the first process, posix_spawn's child and
// execve.
[[noreturn]] void exec_image(const char* path, const char* const* argv, const char* const* envp);

// The guest process is ending (exit or a fatal signal): release its kernel objects.
void on_exit(int status);

trap::Sys posix_spawn(trap::Ctx& c, const uint64_t* a);
trap::Sys execve(trap::Ctx& c, const uint64_t* a);
trap::Sys fork();
trap::Sys wait4(trap::Ctx& c, const uint64_t* a);
trap::Sys kill(trap::Ctx& c, const uint64_t* a);
trap::Sys getppid();
// The guest path of a process's executable (false: no such process).
bool path_of(int32_t pid, char* out, size_t cap);
int32_t ppid_of(int32_t pid);
// iDroid currently runs all guest processes in launchd's process group.
inline constexpr int32_t kProcessGroup = 1;
// The task index of a live process (-1: none or exited).
int task_of_pid(int32_t pid);  // -1: no such process
int32_t host_pid_of(int32_t pid);  // -1: no such process
// Finds children of this process that died without saying so (see proc.cpp). Returns
// whether it has children that run.
bool poll_children();
// True if a child process is zombie/waitable on Linux right now (checked with WNOWAIT).
// When once_per_exit is true, each exited child is reported at most once (for SIGCHLD).
bool waitable_child(int32_t* pid_out, uint32_t* uid_out, int32_t* status_out, int32_t* code_out,
                    bool once_per_exit = false);
// The host pids of the guest processes that run (up to cap). Returns how many.
int host_pids(int32_t* out, int cap);

// This process's credentials (XNU keeps them per process, across fork and exec).
struct Cred {
  uint32_t ruid, euid, svuid, rgid, egid, svgid;
  uint32_t ngroups;
  uint32_t groups[16];
};
// The calling thread's: the process's, unless the thread has assumed another identity
// (settid, pthread_setugid_np), which then is what it acts as.
Cred& cred();
// P_SUGID: true after a setuid/setgid exec or credential change (issetugid()).
bool is_sugid();
void set_sugid(bool v);
// Session login name (setlogin/getlogin).
void set_login(const char* name);
void get_login(char* out, size_t cap);
inline constexpr uint32_t kAuthIdNone = UINT32_MAX - 100;  // Darwin KAUTH_UID_NONE / KAUTH_GID_NONE
// settid: the calling thread takes uid/gid as its identity, or goes back to the
// process's when uid is kAuthIdNone. Returns 0 or a Darwin errno.
int assume_identity(uint32_t uid, uint32_t gid);
// --guest-env KEY=VALUE: added to the environment of every program spawned or exec'd
// (debugging: OS_ACTIVITY_DT_MODE=1 sends os_log to stderr, which the trap log shows).
extern const char* g_guest_env[16];
extern int g_nguest_env;
// --refresh HZ, as the variable Core Animation reads its display's beat from (null: none):
// added to the environment of every program.
extern const char* g_panel_env;
// The persona a process runs in (kNoPersona: none, or no such process): the one it was
// spawned into, or its parent's. A process no spawn put into one is in none on the phone's
// root, as this kernel has always answered there, and in the system persona on any other
// (the watch's): its containermanagerd refuses a client that is in no persona. The one answer
// for every caller, persona(2) and the task's bank voucher alike.
inline constexpr uint32_t kNoPersona = 0xffffffffu;
inline constexpr uint32_t kSystemPersona = 99;  // PERSONA_SYSTEM_UID
uint32_t persona_of_pid(int32_t pid);
// Whether a sandbox profile has been applied to a process (at spawn, or by itself).
void set_sandboxed();
bool sandboxed(int32_t pid);
// The sandbox data container path of a process (empty if uncontainerized).
void set_container(int32_t pid, const char* path);
bool container_of_pid(int32_t pid, char* out, size_t cap);
// dyld_all_image_infos address & size registered via proc_info(SET_DYLD_IMAGES), for TASK_DYLD_INFO.
void set_dyld_info(int32_t pid, uint64_t addr, uint64_t size);
bool dyld_info_of_task(int task, uint64_t* addr, uint64_t* size);
// Another process's credentials (false: no such process).
bool cred_of_pid(int32_t pid, Cred* out);
// Look up a live process by host pid (false: none).
bool cred_of_host_pid(int32_t hpid, Cred* out, int32_t* gpid_out = nullptr);
// Shared coalition ID allocator (coalition CREATE) and per-process resource/jetsam coalition IDs.
uint64_t alloc_coalition();
bool coalitions_of_pid(int32_t pid, uint64_t out[2]);
// What sysctl's KERN_PROC_PID reports of a process, read at once (false: no such process).
// An exited one stays in the table until its parent reaps it.
struct Info {
  char comm[17];  // the executable's name (p_comm)
  int32_t ppid;
  Cred cred;
  bool exited;
};
bool info_of_pid(int32_t pid, Info* out);
// Per-process BSM auditinfo_addr_t (48 bytes on LP64: auid at +0, asid at +36, flags at +40).
void get_audit_addr(uint8_t out[48]);
void set_audit_addr(const uint8_t in[48]);
int32_t self_asid();
void set_self_asid(int32_t asid);
void audit_of_pid(int32_t pid, int32_t* auid, int32_t* asid);
bool get_audit_session_info(int32_t asid, uint8_t out[48]);
bool get_audit_pid_info(int32_t pid, uint8_t out[48]);
uint64_t get_audit_session_flags();
void set_audit_session_flags(uint64_t flags);
trap::Sys suspend_resume(int32_t pid, bool suspend);
// task_suspend/task_resume on a task port (MIG), by task index.
int task_suspend_resume(int task, bool suspend);

int darwin_signal_to_linux(int sig);
int linux_signal_to_darwin(int sig);

}  // namespace idroid::proc
