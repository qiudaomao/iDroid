// SPDX-License-Identifier: GPL-3.0-or-later

#include "path.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sys/stat.h>
#include <unistd.h>

#include "darwin.h"
#include "log.h"

namespace idroid::path {
namespace {

char g_root[kMax];
char g_shm[kMax + 32];
size_t g_root_len;
char g_cwd[kMax] = "/";

struct Firmlink {
  char sys[256];
  size_t sys_len;
  char data[256];
  size_t data_len;
};
Firmlink g_firmlinks[32];
int g_nfirmlinks = 0;

// Appends component c (length n) to the guest path buffer p (length *len).
bool append(char* p, size_t* len, const char* c, size_t n) {
  if (*len + 1 + n + 1 > kMax) return false;
  if (*len == 0 || p[*len - 1] != '/') p[(*len)++] = '/';
  memcpy(p + *len, c, n);
  *len += n;
  p[*len] = 0;
  return true;
}

void pop(char* p, size_t* len) {
  while (*len > 1 && p[*len - 1] != '/') --*len;
  if (*len > 1) --*len;
  p[*len] = 0;
}

bool to_host(const char* guest, char* host) {
  for (int i = 0; i < g_nfirmlinks; ++i) {
    const Firmlink& f = g_firmlinks[i];
    if (strncmp(guest, f.sys, f.sys_len) == 0 && (guest[f.sys_len] == 0 || guest[f.sys_len] == '/')) {
      int n = snprintf(host, kMax, "%s/System/Volumes/Data/%s%s", g_root, f.data, guest + f.sys_len);
      return n > 0 && static_cast<size_t>(n) < kMax;
    }
  }
  size_t n = strlen(guest);
  if (g_root_len + n + 1 > kMax) return false;
  memcpy(host, g_root, g_root_len);
  memcpy(host + g_root_len, guest, n + 1);
  return true;
}

}  // namespace

void set_root(const char* r_in) {
  // Absolute: host paths read back from /proc/self/fd are matched against it.
  char abs[kMax];
  const char* r = realpath(r_in, abs) ? abs : r_in;
  g_root_len = strlen(r);
  while (g_root_len > 1 && r[g_root_len - 1] == '/') --g_root_len;
  memcpy(g_root, r, g_root_len);
  g_root[g_root_len] = 0;
  if (!g_shm[0]) snprintf(g_shm, sizeof g_shm, "%s/../.ikernel-shm", g_root);
}

void load_firmlinks() {
  g_nfirmlinks = 0;
  char fpath[kMax];
  if (snprintf(fpath, sizeof fpath, "%s/usr/share/firmlinks", g_root) >= static_cast<int>(sizeof fpath)) return;
  FILE* fp = fopen(fpath, "r");
  if (!fp) return;
  char line[512];
  while (g_nfirmlinks < 32 && fgets(line, sizeof line, fp)) {
    if (char* nl = strpbrk(line, "\r\n")) *nl = 0;
    if (!line[0] || line[0] == '#') continue;
    char* tab = strchr(line, '\t');
    if (!tab) continue;
    *tab = 0;
    const char* sys = line;
    const char* data = tab + 1;
    while (*data == '\t' || *data == ' ') ++data;
    if (sys[0] != '/' || !data[0]) continue;
    char target[kMax];
    if (snprintf(target, sizeof target, "%s/System/Volumes/Data/%s", g_root, data) >= static_cast<int>(sizeof target))
      continue;
    struct stat st;
    if (stat(target, &st) != 0) continue;
    Firmlink& f = g_firmlinks[g_nfirmlinks++];
    snprintf(f.sys, sizeof f.sys, "%s", sys);
    f.sys_len = strlen(f.sys);
    while (f.sys_len > 1 && f.sys[f.sys_len - 1] == '/') f.sys[--f.sys_len] = 0;
    snprintf(f.data, sizeof f.data, "%s", data);
    f.data_len = strlen(f.data);
    while (f.data_len > 1 && f.data[f.data_len - 1] == '/') f.data[--f.data_len] = 0;
  }
  fclose(fp);
  // Longest prefix first so nested firmlinks win over shallower ones.
  std::sort(g_firmlinks, g_firmlinks + g_nfirmlinks,
            [](const Firmlink& a, const Firmlink& b) { return a.sys_len > b.sys_len; });
  ILOG(kLoad, "loaded %d macOS firmlinks", g_nfirmlinks);
}

const char* root() { return g_root; }
size_t root_len() { return g_root_len; }

bool from_host(const char* host, char* guest_out, bool unmap_firmlinks) {
  if (!host || !guest_out) return false;
  if (strncmp(host, "/dev/pts/", 9) == 0 && host[9] >= '0' && host[9] <= '9') {
    char* end = nullptr;
    unsigned long n = strtoul(host + 9, &end, 10);
    if (end && *end == 0) {
      int r = snprintf(guest_out, kMax, "/dev/ttys%03lu", n);
      return r > 0 && static_cast<size_t>(r) < kMax;
    }
  }
  if (strncmp(host, "/dev/", 5) == 0) {
    size_t n = strlen(host);
    if (n >= kMax) return false;
    memcpy(guest_out, host, n + 1);
    return true;
  }
  if (strncmp(host, g_root, g_root_len) != 0) return false;
  if (host[g_root_len] != 0 && host[g_root_len] != '/') return false;
  const char* rel = host[g_root_len] ? host + g_root_len : "/";
  constexpr const char* kDataPrefix = "/System/Volumes/Data/";
  constexpr size_t kDataPrefixLen = 21;
  if (unmap_firmlinks && g_nfirmlinks > 0 && strncmp(rel, kDataPrefix, kDataPrefixLen) == 0) {
    const char* after = rel + kDataPrefixLen;
    const Firmlink* best = nullptr;
    for (int i = 0; i < g_nfirmlinks; ++i) {
      const Firmlink& f = g_firmlinks[i];
      if (strncmp(after, f.data, f.data_len) == 0 && (after[f.data_len] == 0 || after[f.data_len] == '/')) {
        if (!best || f.data_len > best->data_len) best = &f;
      }
    }
    if (best) {
      int n = snprintf(guest_out, kMax, "%s%s", best->sys, after + best->data_len);
      return n > 0 && static_cast<size_t>(n) < kMax;
    }
  }
  size_t n = strlen(rel);
  if (n >= kMax) return false;
  memcpy(guest_out, rel, n + 1);
  return true;
}

void set_shm_parent(const char* dir) {
  char abs[kMax];
  snprintf(g_shm, sizeof g_shm, "%s/.ikernel-shm", realpath(dir, abs) ? abs : dir);
}

const char* shm_dir() { return g_shm; }
const char* cwd() { return g_cwd; }

int chdir(const char* guest) {
  char host[kMax], resolved[kMax];
  if (int e = resolve(guest, true, host, resolved)) return e;
  struct stat st;
  if (stat(host, &st) != 0) return darwin::err(errno);
  if (!S_ISDIR(st.st_mode)) return darwin::ENOTDIR_;
  strcpy(g_cwd, resolved);
  return 0;
}

int resolve(const char* guest, bool follow_last, char* host_out, char* guest_out,
            const char* base) {
  if (!guest) return darwin::EFAULT_;
  // pending: the rest of the path still to walk; out: the resolved guest prefix.
  char pending[kMax], out[kMax], link[kMax], tmp[kMax];
  size_t plen = strlen(guest);
  if (plen >= kMax) return darwin::ENAMETOOLONG_;
  if (plen == 0) return darwin::ENOENT_;
  // macOS APFS root-resolver prefix (/.resolve/<id>/<rest>) resolves <rest> from /.
  if (g_nfirmlinks > 0 && strncmp(guest, "/.resolve/", 10) == 0) {
    const char* p = guest + 10;
    while (*p >= '0' && *p <= '9') ++p;
    if (p > guest + 10 && (*p == '/' || *p == 0)) {
      guest = *p ? p : "/";
      plen = strlen(guest);
    }
  }
  memcpy(pending, guest, plen + 1);
  size_t olen;
  if (guest[0] == '/') {
    out[0] = '/'; out[1] = 0; olen = 1;
  } else {
    const char* b = base ? base : g_cwd;
    olen = strlen(b);
    memcpy(out, b, olen + 1);
  }
  int links = 0;
  size_t pos = 0;
  while (true) {
    while (pending[pos] == '/') ++pos;
    if (!pending[pos]) break;
    size_t end = pos;
    while (pending[end] && pending[end] != '/') ++end;
    size_t n = end - pos;
    bool last = true;
    for (size_t k = end; pending[k]; ++k)
      if (pending[k] != '/') { last = false; break; }
    // "." and ".." are entries of a directory: what they follow has to be one. A file
    // before them is ENOTDIR, as XNU's namei answers, and one that is not there ENOENT.
    if ((n == 1 && pending[pos] == '.') || (n == 2 && pending[pos] == '.' && pending[pos + 1] == '.')) {
      if (!to_host(out, tmp)) return darwin::ENAMETOOLONG_;
      struct stat st;
      if (lstat(tmp, &st) != 0) return darwin::err(errno);
      if (!S_ISDIR(st.st_mode)) return darwin::ENOTDIR_;
      if (n == 2) pop(out, &olen);
      pos = end;
      continue;
    }
    size_t saved = olen;
    if (!append(out, &olen, pending + pos, n)) return darwin::ENAMETOOLONG_;
    pos = end;
    if (last && !follow_last) break;
    if (!to_host(out, tmp)) return darwin::ENAMETOOLONG_;
    struct stat st;
    if (lstat(tmp, &st) != 0 || !S_ISLNK(st.st_mode)) continue;
    if (++links > 32) return darwin::ELOOP_;
    ssize_t ln = readlink(tmp, link, sizeof link - 1);
    if (ln <= 0) continue;
    link[ln] = 0;
    // New pending = link target + rest of the old pending.
    size_t rest = strlen(pending + pos);
    if (static_cast<size_t>(ln) + rest + 1 >= kMax) return darwin::ENAMETOOLONG_;
    memmove(pending + ln, pending + pos, rest + 1);
    memcpy(pending, link, ln);
    pos = 0;
    if (link[0] == '/') { out[0] = '/'; out[1] = 0; olen = 1; }
    else { olen = saved; out[olen] = 0; if (olen == 0) { out[0] = '/'; out[1] = 0; olen = 1; } }
  }
  if (guest_out) memcpy(guest_out, out, olen + 1);
  // Device nodes are the host's (null, zero, random, urandom, tty, ptmx, ...).
  // Map Darwin PTY slave names (/dev/ttysNNN) to Linux devpts (/dev/pts/N).
  if (strncmp(out, "/dev/", 5) == 0 && olen < kMax) {
    if (strncmp(out, "/dev/ttys", 9) == 0 && out[9] >= '0' && out[9] <= '9') {
      char* end = nullptr;
      unsigned long n = strtoul(out + 9, &end, 10);
      if (end && *end == 0) {
        snprintf(host_out, kMax, "/dev/pts/%lu", n);
        return 0;
      }
    }
    memcpy(host_out, out, olen + 1);
    return 0;
  }
  if (!to_host(out, host_out)) return darwin::ENAMETOOLONG_;
  ILOG(kPath, "path %s -> %s", guest, host_out);
  return 0;
}

}  // namespace idroid::path
