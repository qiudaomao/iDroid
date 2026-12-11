// SPDX-License-Identifier: GPL-3.0-or-later

// DNS-SD getaddrinfo requests from Network.framework (com.apple.dnssd.service XPC) and
// optionally POSIX getaddrinfo / libsystem_dnssd (--uds /var/run/mDNSResponder). The Android
// resolver uses the active network's DNS settings, including Private DNS and VPNs.
#include <arpa/inet.h>
#include <dispatch/dispatch.h>
#include <errno.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysctl.h>
#include <sys/un.h>
#include <unistd.h>
#include <xpc/xpc.h>

extern xpc_connection_t mach_listener(const char*, dispatch_queue_t, uint64_t)
    __asm__("_xpc_connection_create_mach_service");

static void answer(xpc_connection_t peer, xpc_object_t request);
static void start_uds_listener(const char* uds_path);

int main(int argc, char** argv) {
  signal(SIGPIPE, SIG_IGN);
  const char* uds_path = NULL;
  int xpc_enabled = 1;
  for (int i = 1; i < argc; ++i) {
    if (!strcmp(argv[i], "--uds") && i + 1 < argc) uds_path = argv[++i];
    else if (!strcmp(argv[i], "--uds-only")) xpc_enabled = 0;
  }
  if (uds_path) start_uds_listener(uds_path);
  if (xpc_enabled) {
    xpc_connection_t listener = mach_listener("com.apple.dnssd.service", NULL, XPC_CONNECTION_MACH_SERVICE_LISTENER);
    xpc_connection_set_event_handler(listener, ^(xpc_object_t peer) {
      if (xpc_get_type(peer) != XPC_TYPE_CONNECTION) return;
      xpc_connection_set_event_handler(peer, ^(xpc_object_t request) {
        xpc_type_t type = xpc_get_type(request);
        if (type == XPC_TYPE_DICTIONARY) answer(peer, request);
        else if (type == XPC_TYPE_ERROR) xpc_connection_cancel(peer);
      });
      xpc_connection_resume(peer);
    });
    xpc_connection_resume(listener);
  }
  dispatch_main();
}

static size_t resolve_ipv4(const char* host, size_t host_len, uint32_t addresses[16]) {
  while (host_len > 0 && host[host_len - 1] == '.') --host_len;
  if (!host_len || host_len > 254) return 0;
  size_t len = 16 * sizeof(uint32_t);
  if (sysctlbyname("net.idroid.resolve4", addresses, &len, (void*)host, host_len) || len < 4)
    return 0;
  return len / 4;
}

static void add_record(xpc_object_t results, const char* name, int type, const void* addr) {
  xpc_object_t rr = xpc_dictionary_create(NULL, NULL, 0);
  xpc_dictionary_set_uint64(rr, "flags", 2);
  xpc_dictionary_set_uint64(rr, "rclass", 1);
  xpc_dictionary_set_uint64(rr, "interface_index", 0);
  xpc_dictionary_set_int64(rr, "error", addr ? 0 : -65554);
  xpc_dictionary_set_data(rr, "rdata", addr ? addr : "", addr ? 4 : 0);
  xpc_dictionary_set_uint64(rr, "rtype", type);
  xpc_dictionary_set_string(rr, "rname", name);
  xpc_dictionary_set_uint64(rr, "rprotocol", 1);
  xpc_array_append_value(results, rr);
  xpc_release(rr);
}

struct LookupQuery {
  char host[256];
  char name[256];
  size_t host_len;
  uint64_t req_id;
  int want_svcb;
};

static void answer(xpc_connection_t peer, xpc_object_t request) {
  const char* command = xpc_dictionary_get_string(request, "command");
  xpc_object_t params = xpc_dictionary_get_value(request, "params");
  const char* host = params && xpc_get_type(params) == XPC_TYPE_DICTIONARY ?
      xpc_dictionary_get_string(params, "hostname") : NULL;
  size_t host_len = host ? strlen(host) : 0;
  int lookup = command && !strcmp(command, "getaddrinfo") && host_len && host_len <= 254;
  xpc_object_t reply = xpc_dictionary_create_reply(request);
  if (reply) {
    xpc_dictionary_set_int64(reply, "error", lookup || (command && !strcmp(command, "stop")) ? 0 : -65544);
    xpc_connection_send_message(peer, reply);
    xpc_release(reply);
  }
  if (!lookup) return;
  // Run the blocking Android resolver query concurrently so one slow lookup does not
  // head-of-line block other DNS requests on the same XPC connection.
  struct LookupQuery q;
  memcpy(q.host, host, host_len + 1);
  snprintf(q.name, sizeof q.name, "%s%s", q.host, q.host[host_len - 1] == '.' ? "" : ".");
  q.host_len = host_len;
  q.req_id = xpc_dictionary_get_uint64(request, "id");
  q.want_svcb = xpc_dictionary_get_value(params, "service_scheme") != NULL;
  xpc_retain(peer);
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    uint32_t addresses[16] = {0};
    size_t count = resolve_ipv4(q.host, q.host_len, addresses);
    xpc_object_t results = xpc_array_create(NULL, 0);
    if (q.want_svcb) add_record(results, q.name, 65, NULL);
    add_record(results, q.name, 28, NULL);
    if (!count) add_record(results, q.name, 1, NULL);
    for (size_t i = 0; i < count; ++i) add_record(results, q.name, 1, &addresses[i]);
    xpc_object_t event = xpc_dictionary_create(NULL, NULL, 0);
    xpc_dictionary_set_uint64(event, "id", q.req_id);
    xpc_dictionary_set_value(event, "results", results);
    xpc_connection_send_message(peer, event);
    xpc_release(results);
    xpc_release(event);
    xpc_release(peer);
  });
}

// ---- /var/run/mDNSResponder Unix-domain IPC (libsystem_dnssd / POSIX getaddrinfo) ----

enum {
  kIpcVersion = 1,
  kIpcFlagsNoReply = 1,
  kIpcFlagsReuseSocket = 2,
  kOpConnection = 1,
  kOpQuery = 8,
  kOpAddrInfo = 15,
  kOpCancel = 63,
  kOpQueryReply = 68,
  kOpAddrInfoReply = 72,
  kFlagMoreComing = 1,
  kFlagAdd = 2,
  kErrNoSuchRecord = -65554,
  kErrUnsupported = -65544,
};

struct UdsClient {
  int fd;
  dispatch_queue_t write_q;
  atomic_int refs;
  atomic_int closed;
};

static void uds_retain(struct UdsClient* cl) {
  atomic_fetch_add(&cl->refs, 1);
}

static void uds_release(struct UdsClient* cl) {
  if (atomic_fetch_sub(&cl->refs, 1) == 1) {
    close(cl->fd);
    dispatch_release(cl->write_q);
    free(cl);
  }
}

static int read_full_fd(int fd, void* dst, size_t n, int* out_fd) {
  uint8_t* p = (uint8_t*)dst;
  while (n > 0) {
    struct iovec iov = {p, n};
    union {
      struct cmsghdr hdr;
      uint8_t buf[CMSG_SPACE(sizeof(int) * 4)];
    } cbuf;
    memset(&cbuf, 0, sizeof cbuf);
    struct msghdr msg;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf.buf;
    msg.msg_controllen = sizeof cbuf.buf;
    ssize_t r = recvmsg(fd, &msg, 0);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    for (struct cmsghdr* cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
      if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
        size_t nfds = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        int* fds = (int*)CMSG_DATA(cm);
        for (size_t i = 0; i < nfds; ++i) {
          if (out_fd && *out_fd < 0) *out_fd = fds[i];
          else close(fds[i]);
        }
      }
    }
    p += r;
    n -= (size_t)r;
  }
  return 0;
}

static void write_full(int fd, const void* src, size_t n) {
  const uint8_t* p = (const uint8_t*)src;
  while (n > 0) {
    ssize_t w = write(fd, p, n);
    if (w < 0 && errno == EINTR) continue;
    if (w <= 0) return;
    p += w;
    n -= (size_t)w;
  }
}

static void send_err_on_fd(int errfd, int32_t err) {
  uint32_t net_err = htonl((uint32_t)err);
  write_full(errfd, &net_err, 4);
  close(errfd);
}

static uint32_t get_be32(const uint8_t* p) {
  return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

static uint16_t get_be16(const uint8_t* p) {
  return (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
}

static void put_be32(uint8_t** p, uint32_t v) {
  (*p)[0] = (uint8_t)(v >> 24);
  (*p)[1] = (uint8_t)(v >> 16);
  (*p)[2] = (uint8_t)(v >> 8);
  (*p)[3] = (uint8_t)v;
  *p += 4;
}

static void put_be16(uint8_t** p, uint16_t v) {
  (*p)[0] = (uint8_t)(v >> 8);
  (*p)[1] = (uint8_t)v;
  *p += 2;
}

static void uds_send_status(struct UdsClient* cl, int32_t err) {
  uint32_t net_err = htonl((uint32_t)err);
  uds_retain(cl);
  dispatch_async(cl->write_q, ^{
    if (!atomic_load(&cl->closed)) write_full(cl->fd, &net_err, 4);
    uds_release(cl);
  });
}

static void uds_send_rr_reply(struct UdsClient* cl, uint32_t reply_op, const uint8_t ctx[8],
                              uint32_t flags, uint32_t ifindex, int32_t err, const char* rname,
                              uint16_t rrtype, uint16_t rrclass, const void* rdata, uint16_t rdlen,
                              uint32_t ttl) {
  size_t nlen = strlen(rname) + 1;
  uint32_t body_len = (uint32_t)(12 + nlen + 6 + rdlen + 4);
  size_t total = 28 + body_len;
  uint8_t* msg = (uint8_t*)malloc(total);
  if (!msg) return;
  uint8_t* p = msg;
  put_be32(&p, kIpcVersion);
  put_be32(&p, body_len);
  put_be32(&p, 0);
  put_be32(&p, reply_op);
  memcpy(p, ctx, 8);
  p += 8;
  put_be32(&p, 0);
  put_be32(&p, flags);
  put_be32(&p, ifindex);
  put_be32(&p, (uint32_t)err);
  memcpy(p, rname, nlen);
  p += nlen;
  put_be16(&p, rrtype);
  put_be16(&p, rrclass);
  put_be16(&p, rdlen);
  if (rdlen && rdata) {
    memcpy(p, rdata, rdlen);
    p += rdlen;
  }
  put_be32(&p, ttl);
  uds_retain(cl);
  dispatch_async(cl->write_q, ^{
    if (!atomic_load(&cl->closed)) write_full(cl->fd, msg, total);
    free(msg);
    uds_release(cl);
  });
}

struct UdsQuery {
  uint8_t ctx[8];
  char host[256];
  char rname[256];
  size_t host_len;
  uint32_t reply_op;
  uint32_t proto;
  uint16_t rrtype;
  uint16_t rrclass;
};

static void uds_handle_client(int cfd) {
  struct UdsClient* cl = (struct UdsClient*)calloc(1, sizeof *cl);
  if (!cl) {
    close(cfd);
    return;
  }
  cl->fd = cfd;
  cl->write_q = dispatch_queue_create("dev.idroid.dns.uds", DISPATCH_QUEUE_SERIAL);
  atomic_init(&cl->refs, 1);
  atomic_init(&cl->closed, 0);

  uint8_t hdr[28];
  uint8_t body[4096];
  while (1) {
    int errfd = -1;
    if (read_full_fd(cfd, hdr, sizeof hdr, &errfd) != 0) {
      if (errfd >= 0) close(errfd);
      break;
    }
    uint32_t datalen = get_be32(hdr + 4);
    uint32_t ipc_flags = get_be32(hdr + 8);
    uint32_t op = get_be32(hdr + 12);
    if (datalen > sizeof body) {
      if (errfd >= 0) close(errfd);
      break;
    }
    if (datalen && read_full_fd(cfd, body, datalen, &errfd) != 0) {
      if (errfd >= 0) close(errfd);
      break;
    }
    int noreply = (ipc_flags & kIpcFlagsNoReply) != 0;
    void (^reply_status)(int32_t) = ^(int32_t err) {
      if (errfd >= 0) send_err_on_fd(errfd, err);
      else if (!noreply) uds_send_status(cl, err);
    };

    if (op == kOpConnection) {
      reply_status(0);
      continue;
    }
    if (op == kOpCancel) {
      if (errfd >= 0) close(errfd);
      continue;
    }

    if (op == kOpQuery || op == kOpAddrInfo) {
      // Skip NUL-terminated error-return socket path (empty for shared connections).
      size_t pos = 0;
      while (pos < datalen && body[pos] != 0) ++pos;
      if (pos >= datalen) {
        if (errfd >= 0) close(errfd);
        break;
      }
      ++pos;

      size_t hdr_fields = (op == kOpAddrInfo) ? 12 : 8;
      if (pos + hdr_fields >= datalen) {
        reply_status(kErrUnsupported);
        continue;
      }
      uint32_t proto = (op == kOpAddrInfo) ? get_be32(body + pos + 8) : 0;
      pos += hdr_fields;

      size_t name_start = pos;
      while (pos < datalen && body[pos] != 0) ++pos;
      if (pos >= datalen) {
        reply_status(kErrUnsupported);
        continue;
      }
      size_t hlen = pos - name_start;
      ++pos;

      uint16_t rrtype = 1, rrclass = 1;
      if (op == kOpQuery) {
        if (pos + 4 > datalen) {
          reply_status(kErrUnsupported);
          continue;
        }
        rrtype = get_be16(body + pos);
        rrclass = get_be16(body + pos + 2);
      }

      reply_status(0);
      if (!hlen || hlen > 254) continue;

      struct UdsQuery q;
      memset(&q, 0, sizeof q);
      memcpy(q.ctx, hdr + 16, 8);
      memcpy(q.host, body + name_start, hlen);
      q.host[hlen] = 0;
      q.host_len = hlen;
      snprintf(q.rname, sizeof q.rname, "%s%s", q.host, q.host[hlen - 1] == '.' ? "" : ".");
      q.reply_op = (op == kOpAddrInfo) ? kOpAddrInfoReply : kOpQueryReply;
      q.proto = proto;
      q.rrtype = rrtype;
      q.rrclass = rrclass;

      uds_retain(cl);
      dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        if (q.reply_op == kOpQueryReply) {
          if (q.rrtype == 1 && q.rrclass == 1) {
            uint32_t addrs[16] = {0};
            size_t count = resolve_ipv4(q.host, q.host_len, addrs);
            if (count) {
              for (size_t i = 0; i < count; ++i) {
                uint32_t fl = kFlagAdd | (i + 1 < count ? kFlagMoreComing : 0);
                uds_send_rr_reply(cl, kOpQueryReply, q.ctx, fl, 0, 0, q.rname, 1, 1, &addrs[i], 4, 60);
              }
            } else {
              uds_send_rr_reply(cl, kOpQueryReply, q.ctx, kFlagAdd, 0, kErrNoSuchRecord, q.rname, 1, 1, NULL, 0, 0);
            }
          } else {
            uds_send_rr_reply(cl, kOpQueryReply, q.ctx, kFlagAdd, 0, kErrNoSuchRecord, q.rname, q.rrtype, q.rrclass,
                              NULL, 0, 0);
          }
        } else {
          int want_v4 = (q.proto == 0) || (q.proto & 1);
          int want_v6 = (q.proto == 0) || (q.proto & 2);
          uint32_t addrs[16] = {0};
          size_t count = want_v4 ? resolve_ipv4(q.host, q.host_len, addrs) : 0;
          if (want_v6) {
            uint32_t fl = kFlagAdd | (want_v4 ? kFlagMoreComing : 0);
            uds_send_rr_reply(cl, kOpAddrInfoReply, q.ctx, fl, 0, kErrNoSuchRecord, q.rname, 28, 1, NULL, 0, 0);
          }
          if (want_v4) {
            if (count) {
              for (size_t i = 0; i < count; ++i) {
                uint32_t fl = kFlagAdd | (i + 1 < count ? kFlagMoreComing : 0);
                uds_send_rr_reply(cl, kOpAddrInfoReply, q.ctx, fl, 0, 0, q.rname, 1, 1, &addrs[i], 4, 60);
              }
            } else {
              uds_send_rr_reply(cl, kOpAddrInfoReply, q.ctx, kFlagAdd, 0, kErrNoSuchRecord, q.rname, 1, 1, NULL, 0, 0);
            }
          }
        }
        uds_release(cl);
      });
      continue;
    }

    reply_status(kErrUnsupported);
  }
  atomic_store(&cl->closed, 1);
  uds_release(cl);
}

static void start_uds_listener(const char* uds_path) {
  unlink(uds_path);
  int lfd = socket(AF_UNIX, SOCK_STREAM, 0);
  if (lfd < 0) return;
  struct sockaddr_un sa;
  memset(&sa, 0, sizeof sa);
  sa.sun_family = AF_UNIX;
  snprintf(sa.sun_path, sizeof sa.sun_path, "%s", uds_path);
  if (bind(lfd, (struct sockaddr*)&sa, sizeof sa) < 0) {
    close(lfd);
    return;
  }
  chmod(uds_path, 0666);
  if (listen(lfd, 64) < 0) {
    close(lfd);
    return;
  }
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    for (;;) {
      int cfd = accept(lfd, NULL, NULL);
      if (cfd < 0) {
        if (errno == EINTR) continue;
        usleep(10000);
        continue;
      }
      dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        uds_handle_client(cfd);
      });
    }
  });
}
