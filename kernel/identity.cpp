// SPDX-License-Identifier: GPL-3.0-or-later

#include "identity.h"

#include <fcntl.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "path.h"

namespace idroid::identity {
namespace {

Identity g_id;
bool g_loaded = false;

// CLI overrides (--panel, --device) preserved across lazy identity file load.
uint32_t g_cli_panel_w = 0, g_cli_panel_h = 0, g_cli_panel_ppi = 0;
char g_cli_machine[32] = {};
char g_cli_board[32] = {};
char g_cli_target_type[32] = {};
char g_cli_hostname[32] = {};
bool g_cli_macos = false;

void set(char* dst, size_t cap, const char* v) { snprintf(dst, cap, "%s", v); }

void apply_cli_overrides() {
  if (g_cli_macos) {
    if (!g_cli_machine[0] && strncmp(g_id.machine, "Mac", 3) != 0) {
      set(g_id.machine, sizeof g_id.machine, "Mac14,2");
      set(g_id.board, sizeof g_id.board, "J413AP");
      set(g_id.target_type, sizeof g_id.target_type, "J413");
      set(g_id.hostname, sizeof g_id.hostname, "Mac");
    }
    if (strcmp(g_id.os_build, "24B156") == 0) set(g_id.os_build, sizeof g_id.os_build, "26B131");
    if (strstr(g_id.kern_version, "RELEASE_ARM64_T8110"))
      set(g_id.kern_version, sizeof g_id.kern_version,
          "Darwin Kernel Version 27.2.0: Tue Oct 13 21:26:30 PDT 2026; root:xnu-13432.42.3~28/RELEASE_ARM64_T8112");
  }
  if (g_cli_machine[0]) set(g_id.machine, sizeof g_id.machine, g_cli_machine);
  if (g_cli_board[0]) set(g_id.board, sizeof g_id.board, g_cli_board);
  if (g_cli_target_type[0]) set(g_id.target_type, sizeof g_id.target_type, g_cli_target_type);
  if (g_cli_hostname[0]) set(g_id.hostname, sizeof g_id.hostname, g_cli_hostname);
  if (g_cli_panel_w && g_cli_panel_h) {
    g_id.panel_width = g_cli_panel_w;
    g_id.panel_height = g_cli_panel_h;
  }
  if (g_cli_panel_ppi) g_id.panel_ppi = g_cli_panel_ppi;
}

void apply(const char* k, const char* v) {
  if (!*v) return;
  if (!strcmp(k, "machine")) set(g_id.machine, sizeof g_id.machine, v);
  else if (!strcmp(k, "board")) set(g_id.board, sizeof g_id.board, v);
  else if (!strcmp(k, "target_type")) set(g_id.target_type, sizeof g_id.target_type, v);
  else if (!strcmp(k, "hostname")) set(g_id.hostname, sizeof g_id.hostname, v);
  else if (!strcmp(k, "os_build")) set(g_id.os_build, sizeof g_id.os_build, v);
  else if (!strcmp(k, "os_version")) set(g_id.os_version, sizeof g_id.os_version, v);
  else if (!strcmp(k, "kern_version")) set(g_id.kern_version, sizeof g_id.kern_version, v);
  else if (!strcmp(k, "panel_width")) g_id.panel_width = static_cast<uint32_t>(atoi(v));
  else if (!strcmp(k, "panel_height")) g_id.panel_height = static_cast<uint32_t>(atoi(v));
  else if (!strcmp(k, "panel_ppi")) g_id.panel_ppi = static_cast<uint32_t>(atoi(v));
}

}  // namespace

const Identity& get() {
  if (g_loaded) return g_id;
  g_loaded = true;
  char hp[path::kMax];
  if (path::resolve("/System/Library/Caches/idroid/identity", true, hp) == 0) {
    int fd = open(hp, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
      char buf[2048];
      ssize_t n = read(fd, buf, sizeof buf - 1);
      close(fd);
      if (n > 0) {
        buf[n] = 0;
        for (char* line = buf; line && *line;) {
          char* nl = strchr(line, '\n');
          if (nl) *nl = 0;
          if (char* eq = strchr(line, '=')) {
            *eq = 0;
            apply(line, eq + 1);
          }
          line = nl ? nl + 1 : nullptr;
        }
      }
    }
  }
  apply_cli_overrides();
  if (!g_id.panel_width || !g_id.panel_height || !g_id.panel_ppi) {
    Identity phone;
    g_id.panel_width = phone.panel_width, g_id.panel_height = phone.panel_height, g_id.panel_ppi = phone.panel_ppi;
  }
  return g_id;
}

bool phone() { return strncmp(get().machine, "iPhone", 6) == 0; }
bool ipad() { return strncmp(get().machine, "iPad", 4) == 0; }
bool watch() { return strncmp(get().machine, "Watch", 5) == 0; }
bool macos() { return g_cli_macos || strncmp(get().machine, "Mac", 3) == 0; }

void set_macos(bool on) {
  g_cli_macos = on;
  if (g_loaded) apply_cli_overrides();
}

void set_panel(uint32_t width, uint32_t height, uint32_t ppi) {
  if (width >= 200 && width <= 4096 && height >= 200 && height <= 4096) {
    g_cli_panel_w = width;
    g_cli_panel_h = height;
  }
  if (ppi >= 100 && ppi <= 1000) g_cli_panel_ppi = ppi;
  if (g_loaded) apply_cli_overrides();
}

void set_device(const char* product, const char* target) {
  if (product && product[0]) {
    set(g_cli_machine, sizeof g_cli_machine, product);
    const char* host = "iPhone";
    if (strncmp(product, "iPad", 4) == 0) host = "iPad";
    else if (strncmp(product, "Watch", 5) == 0) host = "Apple-Watch";
    else if (strncmp(product, "Mac", 3) == 0) host = "Mac";
    set(g_cli_hostname, sizeof g_cli_hostname, host);
  }
  if (target && target[0]) {
    set(g_cli_board, sizeof g_cli_board, target);
    size_t len = strlen(g_cli_board);
    if (len > 2 && strcmp(g_cli_board + len - 2, "AP") == 0) len -= 2;
    if (len >= sizeof g_cli_target_type) len = sizeof g_cli_target_type - 1;
    memcpy(g_cli_target_type, g_cli_board, len);
    g_cli_target_type[len] = 0;
  }
  if (g_loaded) apply_cli_overrides();
}

}  // namespace idroid::identity
