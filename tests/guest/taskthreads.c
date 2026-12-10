// SPDX-License-Identifier: GPL-3.0-or-later

// Checks task_threads (MIG 3402) and thread_info (MIG 3612): every live guest thread
// appears in act_list with a valid send right that maps back to its pthread and answers
// THREAD_BASIC_INFO / THREAD_IDENTIFIER_INFO / THREAD_EXTENDED_INFO.
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <mach-o/dyld_images.h>
#include <mach/mach.h>
#include <netinet/in.h>
#include <sys/mman.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static atomic_int g_ready = 0;
static atomic_int g_done = 0;

static void* worker(void* arg) {
  (void)arg;
  pthread_setname_np("TestWorkerThread");
  atomic_store(&g_ready, 1);
  while (!atomic_load(&g_done)) usleep(5000);
  return NULL;
}

int main(void) {
  pthread_t t;
  if (pthread_create(&t, NULL, worker, NULL) != 0) {
    printf("FAIL: pthread_create\n");
    return 1;
  }
  while (!atomic_load(&g_ready)) usleep(1000);

  mach_port_t self_th = mach_thread_self();
  mach_port_t worker_th = pthread_mach_thread_np(t);

  thread_act_array_t list = NULL;
  mach_msg_type_number_t count = 0;
  kern_return_t kr = task_threads(mach_task_self(), &list, &count);
  if (kr != KERN_SUCCESS || !list || count < 2) {
    printf("FAIL: task_threads kr=%d list=%p count=%u\n", kr, (void*)list, count);
    atomic_store(&g_done, 1);
    pthread_join(t, NULL);
    return 1;
  }

  int found_self = 0, found_worker = 0, found_name = 0;
  for (mach_msg_type_number_t i = 0; i < count; ++i) {
    if (list[i] == self_th) found_self = 1;
    if (list[i] == worker_th) found_worker = 1;

    pthread_t pt = pthread_from_mach_thread_np(list[i]);
    if (pt) {
      char name[64] = {};
      if (pthread_getname_np(pt, name, sizeof name) == 0 && strcmp(name, "TestWorkerThread") == 0)
        found_name = 1;
    }

    thread_basic_info_data_t bi;
    mach_msg_type_number_t bcnt = THREAD_BASIC_INFO_COUNT;
    kr = thread_info(list[i], THREAD_BASIC_INFO, (thread_info_t)&bi, &bcnt);
    if (kr != KERN_SUCCESS || bcnt != THREAD_BASIC_INFO_COUNT || bi.run_state != TH_STATE_RUNNING) {
      printf("FAIL: THREAD_BASIC_INFO i=%u kr=%d cnt=%u state=%d\n", i, kr, bcnt, bi.run_state);
      return 1;
    }

    thread_identifier_info_data_t ii;
    mach_msg_type_number_t icnt = THREAD_IDENTIFIER_INFO_COUNT;
    kr = thread_info(list[i], THREAD_IDENTIFIER_INFO, (thread_info_t)&ii, &icnt);
    if (kr != KERN_SUCCESS || icnt != THREAD_IDENTIFIER_INFO_COUNT || ii.thread_id == 0) {
      printf("FAIL: THREAD_IDENTIFIER_INFO i=%u kr=%d cnt=%u tid=%llu\n", i, kr, icnt,
             (unsigned long long)ii.thread_id);
      return 1;
    }

    thread_extended_info_data_t ei;
    mach_msg_type_number_t ecnt = THREAD_EXTENDED_INFO_COUNT;
    kr = thread_info(list[i], THREAD_EXTENDED_INFO, (thread_info_t)&ei, &ecnt);
    if (kr != KERN_SUCCESS || ecnt != THREAD_EXTENDED_INFO_COUNT) {
      printf("FAIL: THREAD_EXTENDED_INFO i=%u kr=%d cnt=%u\n", i, kr, ecnt);
      return 1;
    }

    mach_port_deallocate(mach_task_self(), list[i]);
  }
  vm_deallocate(mach_task_self(), (vm_address_t)list, count * sizeof(thread_act_t));
  mach_port_deallocate(mach_task_self(), self_th);

  atomic_store(&g_done, 1);
  pthread_join(t, NULL);

  if (!found_self || !found_worker || !found_name) {
    printf("FAIL: found_self=%d found_worker=%d found_name=%d (count=%u)\n",
           found_self, found_worker, found_name, count);
    return 1;
  }

  struct task_dyld_info dyld_info = {};
  mach_msg_type_number_t dcnt = TASK_DYLD_INFO_COUNT;
  kr = task_info(mach_task_self(), TASK_DYLD_INFO, (task_info_t)&dyld_info, &dcnt);
  if (kr != KERN_SUCCESS || dcnt != TASK_DYLD_INFO_COUNT || dyld_info.all_image_info_addr == 0 ||
      dyld_info.all_image_info_format != TASK_DYLD_ALL_IMAGE_INFO_64) {
    printf("FAIL: TASK_DYLD_INFO kr=%d cnt=%u addr=%#llx sz=%#llx fmt=%d\n", kr, dcnt,
           (unsigned long long)dyld_info.all_image_info_addr,
           (unsigned long long)dyld_info.all_image_info_size, dyld_info.all_image_info_format);
    return 1;
  }
  const struct dyld_all_image_infos* infos =
      (const struct dyld_all_image_infos*)(uintptr_t)dyld_info.all_image_info_addr;
  if (infos->version < 15 || infos->infoArrayCount == 0 || infos->infoArray == NULL) {
    printf("FAIL: dyld_all_image_infos version=%u count=%u array=%p\n",
           infos->version, infos->infoArrayCount, (const void*)infos->infoArray);
    return 1;
  }

  struct ifaddrs* ifa = NULL;
  if (getifaddrs(&ifa) != 0 || !ifa) {
    printf("FAIL: getifaddrs\n");
    return 1;
  }
  int nif = 0, has_v4 = 0;
  for (struct ifaddrs* cur = ifa; cur; cur = cur->ifa_next) {
    ++nif;
    if (cur->ifa_addr && cur->ifa_addr->sa_family == AF_INET) {
      if (!cur->ifa_netmask || !cur->ifa_broadaddr) {
        printf("FAIL: getifaddrs %s missing netmask=%p broadaddr=%p\n",
               cur->ifa_name ? cur->ifa_name : "?", (void*)cur->ifa_netmask, (void*)cur->ifa_broadaddr);
        freeifaddrs(ifa);
        return 1;
      }
      char buf[64] = {};
      inet_ntop(AF_INET, &((struct sockaddr_in*)cur->ifa_addr)->sin_addr, buf, sizeof buf);
      printf("  if %s flags=%#x ipv4=%s\n", cur->ifa_name ? cur->ifa_name : "?", cur->ifa_flags, buf);
      has_v4 = 1;
    }
  }
  freeifaddrs(ifa);
  if (!has_v4) {
    printf("FAIL: getifaddrs returned %d entries but no IPv4\n", nif);
    return 1;
  }

  // madvise(MADV_ZERO) on a PROT_NONE mapping must not host-fault ikernel.
  void* guard = mmap(NULL, 16384, PROT_NONE, MAP_PRIVATE | MAP_ANON, -1, 0);
  if (guard == MAP_FAILED) {
    printf("FAIL: mmap PROT_NONE\n");
    return 1;
  }
  if (madvise(guard, 16384, MADV_ZERO) != 0) {
    printf("FAIL: madvise(MADV_ZERO) on PROT_NONE\n");
    munmap(guard, 16384);
    return 1;
  }
  munmap(guard, 16384);

  printf("PASS: task_threads (%u threads) + thread_info + TASK_DYLD_INFO (v%u, %u images) + getifaddrs (%d entries) + madvise\n",
         count, infos->version, infos->infoArrayCount, nif);
  return 0;
}
