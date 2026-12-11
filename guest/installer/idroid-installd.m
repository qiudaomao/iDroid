// SPDX-License-Identifier: GPL-3.0-or-later

// The app installer: puts the apps the Android side unpacked from IPA files into iOS.
//
// The app (app/src/.../Installer.java) unpacks an IPA's Payload/ into the inbox,
// /private/var/mobile/Media/iDroidInbox/NAME (as NAME.part, renamed when whole), then writes
// a byte to the FIFO .wake there. This daemon waits on that FIFO and installs every whole
// entry of the inbox, oldest first; also when it starts, for what came while iOS was not
// running. An entry is gone afterwards; an app that cannot be installed is said in an alert.
//
// How an app is installed: iOS 27's LaunchServices registers apps only for installd, and
// installd checks the signature an app came with (an IPA's own, or none, does not pass).
// What does: the bundle goes into a bundle container of containermanagerd's, the app gets
// its data container, and a rebuild of LaunchServices' database asks installd what is
// installed: it reports the bundles of its containers, ours too, and they are registered
// as user apps. Apps encrypted by the App Store (FairPlay) are refused: nothing here can
// decrypt them.
//
// It also tells the app when the Home Screen is up (SpringBoard has finished starting, its
// Apple logo boot screen gone): it writes kHomeReady, which the app watches (HomeReady.java)
// to end its boot animation. The app removes the file before it boots iOS.
#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <mach/mach.h>
#include <mach-o/fat.h>
#include <mach-o/loader.h>
#include <notify.h>
#include <pthread.h>
#include <sys/stat.h>
#include <unistd.h>

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)_LSPrivateRebuildApplicationDatabasesForSystemApps:(BOOL)system internal:(BOOL)internal user:(BOOL)user;
- (BOOL)applicationIsInstalled:(NSString*)bundleID;
@end

@interface MCMContainer : NSObject
+ (instancetype)containerWithIdentifier:(NSString*)ident createIfNecessary:(BOOL)create existed:(BOOL*)existed error:(NSError**)error;
@property(readonly) NSURL* url;
@end

// CFUserNotification is marked unavailable on iOS in the SDK's headers; iOS's CoreFoundation
// has it (SpringBoard shows the alerts): the same symbol under a name of our own.
extern SInt32 displayNotice(CFTimeInterval timeout, CFOptionFlags flags, CFURLRef iconURL,
                                                  CFURLRef soundURL, CFURLRef localizationURL, CFStringRef alertHeader,
                                                  CFStringRef alertMessage, CFStringRef defaultButtonTitle)
    __asm__("_CFUserNotificationDisplayNotice");

static NSString* const kInbox = @"/private/var/mobile/Media/iDroidInbox";
// (Not in /var/run, which the boot makes anew: the app watches the directory.)
static const char kIdroidDir[] = "/private/var/idroid";
static const char kOrientDir[] = "/private/var/idroid/orient";
static const char kHomeReady[] = "/private/var/idroid/home-ready";
static const char kDeviceOrientation[] = "/private/var/idroid/orient/device";
static const char kOrientationWake[] = "/private/var/idroid/orient/.wake";
static const char kUiOrientation[] = "/private/var/idroid/orient/ui";

typedef void (*SetDeviceOrientationFn)(int orientation);
typedef mach_port_t (*SpringBoardPortFn)(void);
typedef kern_return_t (*GetInterfaceOrientationFn)(mach_port_t port, int* outOrientation);

static SetDeviceOrientationFn gSetDeviceOrientation;
static SpringBoardPortFn gSpringBoardPort;
static GetInterfaceOrientationFn gGetInterfaceOrientation;
static dispatch_queue_t gOrientQueue;
static int gEffectiveOrientToken = -1;
static int gLastPublishedUiOrient = 0;
static uint64_t gOrientGen = 0;

static bool writeAtomicString(const char* path, const char* content) {
  mkdir(kIdroidDir, 0755);
  mkdir(kOrientDir, 0755);
  char part[256];
  snprintf(part, sizeof part, "%s.part", path);
  int fd = open(part, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
  size_t len = strlen(content);
  bool written = fd >= 0 && write(fd, content, len) == (ssize_t)len;
  if (fd >= 0 && close(fd) != 0) written = false;
  if (!written || rename(part, path) != 0) {
    NSLog(@"%s: %s", path, strerror(errno));
    return false;
  }
  return true;
}

// All orientation reads/writes and backboardd queries are serialized on gOrientQueue so
// overlapping notifications cannot race on gLastPublishedUiOrient or orient/ui.part.
static void publishUiOrientationOnQueue(bool force) {
  int ui = 0;
  kern_return_t kr = -1;
  if (gSpringBoardPort && gGetInterfaceOrientation) {
    mach_port_t port = gSpringBoardPort();
    if (port != MACH_PORT_NULL) kr = gGetInterfaceOrientation(port, &ui);
  }
  uint64_t eff = 0;
  if (gEffectiveOrientToken != -1) notify_get_state(gEffectiveOrientToken, &eff);
  int chosen = (kr == KERN_SUCCESS && ui >= 1 && ui <= 4) ? ui : (eff >= 1 && eff <= 4 ? (int)eff : 1);
  if (!force && chosen == gLastPublishedUiOrient) return;
  char buf[8];
  snprintf(buf, sizeof buf, "%d\n", chosen);
  if (writeAtomicString(kUiOrientation, buf)) {
    gLastPublishedUiOrient = chosen;
    NSLog(@"orientation: ui=%d (kr=%d) effective=%llu -> published=%d", ui, kr, (unsigned long long)eff, chosen);
  }
}

static void schedulePublishConfirmationOnQueue(uint64_t gen, int64_t delayMs) {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delayMs * NSEC_PER_MSEC), gOrientQueue, ^{
    if (gen == gOrientGen) publishUiOrientationOnQueue(false);
  });
}

static void applyDeviceOrientationOnQueue(void) {
  if (!gSetDeviceOrientation) return;
  int fd = open(kDeviceOrientation, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return;
  char buf[16] = {};
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n <= 0) return;
  int orient = atoi(buf);
  if (orient < 1 || orient > 4) return;
  gSetDeviceOrientation(orient);
  uint64_t gen = ++gOrientGen;
  NSLog(@"orientation: set device orientation %d (gen %llu)", orient, (unsigned long long)gen);
  // SpringBoard's rotation transition can finish after the initial backboardd notification;
  // re-query at 150 ms, 400 ms, and 900 ms (unless superseded by a newer orientation change).
  schedulePublishConfirmationOnQueue(gen, 150);
  schedulePublishConfirmationOnQueue(gen, 400);
  schedulePublishConfirmationOnQueue(gen, 900);
}

static void* orientationThreadMain(void* arg) {
  (void)arg;
  mkdir(kIdroidDir, 0755);
  mkdir(kOrientDir, 0755);
  struct stat st;
  if (lstat(kOrientationWake, &st) != 0 || !S_ISFIFO(st.st_mode)) {
    unlink(kOrientationWake);
    mkfifo(kOrientationWake, 0666);
  }
  int fd = open(kOrientationWake, O_RDWR | O_CLOEXEC);
  while (true) {
    dispatch_async(gOrientQueue, ^{
      applyDeviceOrientationOnQueue();
    });
    char buf[64];
    if (fd < 0) sleep(2);
    else if (read(fd, buf, sizeof buf) < 0 && errno != EINTR) sleep(1);
  }
  return NULL;
}

static void watchOrientation(void) {
  gOrientQueue = dispatch_queue_create("dev.idroid.orient", DISPATCH_QUEUE_SERIAL);
  void* bbs = dlopen("/System/Library/PrivateFrameworks/BackBoardServices.framework/BackBoardServices", RTLD_NOW);
  if (bbs) gSetDeviceOrientation = (SetDeviceOrientationFn)dlsym(bbs, "BKSHIDServicesSetDeviceOrientationForAutomation");
  void* sbs = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices", RTLD_NOW);
  if (sbs) {
    gSpringBoardPort = (SpringBoardPortFn)dlsym(sbs, "SBSSpringBoardServerPort");
    gGetInterfaceOrientation = (GetInterfaceOrientationFn)dlsym(sbs, "SBGetInterfaceOrientation");
  }
  NSLog(@"orientation: bridge ready (setDev=%p, sbPort=%p, getUI=%p)",
        gSetDeviceOrientation, gSpringBoardPort, gGetInterfaceOrientation);

  notify_register_dispatch("com.apple.backboardd.orientation", &gEffectiveOrientToken, gOrientQueue, ^(int t) {
    (void)t;
    publishUiOrientationOnQueue(false);
    schedulePublishConfirmationOnQueue(gOrientGen, 250);
  });
  static int uiToken;
  notify_register_dispatch("com.apple.backboardd.deviceinterfaceorientation", &uiToken, gOrientQueue, ^(int t) {
    (void)t;
    publishUiOrientationOnQueue(false);
    schedulePublishConfirmationOnQueue(gOrientGen, 250);
  });

  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  pthread_create(&t, &attr, orientationThreadMain, NULL);
  pthread_attr_destroy(&attr);
}

// kHomeReady once SpringBoard says it has finished starting (written whole: the app sees it
// appear by its name).
static void watchHome(void) {
  static int token;
  notify_register_dispatch("com.apple.springboard.finishedstartup", &token,
                           dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^(int t) {
    (void)t;
    writeAtomicString(kHomeReady, "1\n");
    NSLog(@"the Home Screen is up");
    dispatch_async(gOrientQueue, ^{
      gLastPublishedUiOrient = 0;
      applyDeviceOrientationOnQueue();
      publishUiOrientationOnQueue(true);
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(500 * NSEC_PER_MSEC)),
                   gOrientQueue, ^{
                     applyDeviceOrientationOnQueue();
                     publishUiOrientationOnQueue(false);
                   });
  });
}

// An alert on the iOS screen (it does not wait for the OK).
static void alert(NSString* title, NSString* message) {
  NSLog(@"%@: %@", title, message);
  displayNotice(0, 0 /* plain alert */, NULL, NULL, NULL, (__bridge CFStringRef)title,
                                  (__bridge CFStringRef)message, CFSTR("OK"));
}

// What is wrong with the app's executable, or nil: no 64-bit ARM code, or code the App
// Store encrypted (LC_ENCRYPTION_INFO_64 with a cryptid).
static NSString* executableProblem(NSString* path) {
  NSData* d = [NSData dataWithContentsOfFile:path options:NSDataReadingMappedIfSafe error:nil];
  if (d.length < sizeof(struct mach_header_64)) return @"Its executable is missing.";
  const uint8_t* base = (const uint8_t*)d.bytes;
  NSMutableArray<NSNumber*>* slices = [NSMutableArray array];  // offsets of arm64 Mach-Os
  uint32_t magic = *(const uint32_t*)base;
  if (magic == FAT_CIGAM) {
    uint32_t n = OSSwapBigToHostInt32(((const struct fat_header*)base)->nfat_arch);
    const struct fat_arch* a = (const struct fat_arch*)(base + sizeof(struct fat_header));
    for (uint32_t i = 0; i < n && (const uint8_t*)(a + i + 1) <= base + d.length; ++i)
      if ((cpu_type_t)OSSwapBigToHostInt32(a[i].cputype) == CPU_TYPE_ARM64) [slices addObject:@(OSSwapBigToHostInt32(a[i].offset))];
  } else if (magic == MH_MAGIC_64 && ((const struct mach_header_64*)base)->cputype == CPU_TYPE_ARM64) {
    [slices addObject:@0];
  }
  if (!slices.count) return @"It has no 64-bit ARM code.";
  for (NSNumber* o in slices) {
    uint64_t at = o.unsignedLongLongValue;
    if (at + sizeof(struct mach_header_64) > d.length) return @"Its executable is cut short.";
    const struct mach_header_64* mh = (const struct mach_header_64*)(base + at);
    uint64_t end = at + sizeof *mh + mh->sizeofcmds;
    if (end > d.length) return @"Its executable is cut short.";
    at += sizeof *mh;
    for (uint32_t i = 0; i < mh->ncmds && at + sizeof(struct encryption_info_command_64) <= end; ++i) {
      const struct load_command* lc = (const struct load_command*)(base + at);
      if (lc->cmdsize < sizeof *lc) break;
      if (lc->cmd == LC_ENCRYPTION_INFO_64 && ((const struct encryption_info_command_64*)lc)->cryptid)
        return @"It is encrypted by the App Store. Only decrypted IPA files can be installed.";
      at += lc->cmdsize;
    }
  }
  return nil;
}

static NSURL* container(NSString* cls, NSString* bundleID, NSError** err) {
  BOOL existed = NO;
  return [[NSClassFromString(cls) containerWithIdentifier:bundleID createIfNecessary:YES existed:&existed error:err] url];
}

// Installs the entry (a directory with Payload/X.app). Returns why not, or nil when it did.
static NSString* installEntry(NSString* entry, NSString** name) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSString* payload = [entry stringByAppendingPathComponent:@"Payload"];
  NSArray* apps = [[fm contentsOfDirectoryAtPath:payload error:nil]
      filteredArrayUsingPredicate:[NSPredicate predicateWithFormat:@"pathExtension == 'app'"]];
  if (apps.count != 1) return @"The IPA file does not have one app in it.";
  NSString* app = [payload stringByAppendingPathComponent:apps[0]];
  *name = [apps[0] stringByDeletingPathExtension];
  // Info.plist in either format, binary or XML (what some tools that decrypt an IPA write): the
  // file's bytes through the parser that takes both, and its own words where it takes neither.
  NSError* why = nil;
  NSData* plist = [NSData dataWithContentsOfFile:[app stringByAppendingPathComponent:@"Info.plist"] options:0 error:&why];
  NSDictionary* info = plist ? [NSPropertyListSerialization propertyListWithData:plist options:NSPropertyListImmutable
                                                                         format:NULL error:&why] : nil;
  if (![info isKindOfClass:NSDictionary.class])
    return [NSString stringWithFormat:@"Its Info.plist cannot be read (%@).",
                                      why.localizedDescription ?: @"it is not a dictionary"];
  NSString* bundleID = info[@"CFBundleIdentifier"], *exe = info[@"CFBundleExecutable"];
  if (![bundleID isKindOfClass:NSString.class] || ![exe isKindOfClass:NSString.class])
    return @"Its Info.plist has no bundle identifier or executable.";
  id shown = info[@"CFBundleDisplayName"] ?: info[@"CFBundleName"];
  if ([shown isKindOfClass:NSString.class]) *name = shown;
  NSString* problem = executableProblem([app stringByAppendingPathComponent:exe]);
  if (problem) return problem;
  // What the Android side wrote is rw for its owner only: as an install leaves it.
  chmod(app.fileSystemRepresentation, 0755);
  for (NSString* rel in [fm enumeratorAtPath:app]) chmod([app stringByAppendingPathComponent:rel].fileSystemRepresentation, 0755);

  NSError* err = nil;
  NSURL* bundle = container(@"MCMAppContainer", bundleID, &err);
  if (!bundle || !container(@"MCMAppDataContainer", bundleID, &err))
    return [NSString stringWithFormat:@"No container for it: %@", err.localizedDescription];
  for (NSString* old in [fm contentsOfDirectoryAtPath:bundle.path error:nil])  // an update: its data stays
    if ([old.pathExtension isEqualToString:@"app"]) [fm removeItemAtPath:[bundle.path stringByAppendingPathComponent:old] error:nil];
  if (![fm moveItemAtPath:app toPath:[bundle.path stringByAppendingPathComponent:apps[0]] error:&err])
    return err.localizedDescription;

  LSApplicationWorkspace* ws = [NSClassFromString(@"LSApplicationWorkspace") defaultWorkspace];
  NSDate* t0 = [NSDate date];
  [ws _LSPrivateRebuildApplicationDatabasesForSystemApps:YES internal:NO user:NO];
  NSLog(@"%@ installed, LaunchServices rebuilt in %.1f s", bundleID, -t0.timeIntervalSinceNow);
  return [ws applicationIsInstalled:bundleID] ? nil : @"LaunchServices did not register it.";
}

// Installs every whole entry of the inbox, oldest first (names start with the time).
static void scan(void) {
  NSFileManager* fm = NSFileManager.defaultManager;
  NSArray* names = [[fm contentsOfDirectoryAtPath:kInbox error:nil] sortedArrayUsingSelector:@selector(compare:)];
  for (NSString* n in names) {
    if ([n hasPrefix:@"."] || [n hasSuffix:@".part"]) continue;
    @autoreleasepool {
      NSString* entry = [kInbox stringByAppendingPathComponent:n], *name = n;
      NSString* why = installEntry(entry, &name);
      [fm removeItemAtPath:entry error:nil];
      if (why) alert([NSString stringWithFormat:@"Cannot install “%@”", name], why);
    }
  }
}

int main(void) {
  @autoreleasepool {
    watchOrientation();
    watchHome();  // first: SpringBoard may finish while the inbox is scanned
    dlopen("/System/Library/PrivateFrameworks/MobileContainerManager.framework/MobileContainerManager", RTLD_NOW);
    [NSFileManager.defaultManager createDirectoryAtPath:kInbox withIntermediateDirectories:YES attributes:nil error:nil];
    NSString* wake = [kInbox stringByAppendingPathComponent:@".wake"];
    struct stat st;
    if (lstat(wake.fileSystemRepresentation, &st) != 0 || !S_ISFIFO(st.st_mode)) {
      unlink(wake.fileSystemRepresentation);
      mkfifo(wake.fileSystemRepresentation, 0666);
    }
    // Read and write: there is always a writer (this), so a read waits instead of ending.
    int fd = open(wake.fileSystemRepresentation, O_RDWR | O_CLOEXEC);
    if (fd < 0) NSLog(@"%@: %s; looking every 10 s", wake, strerror(errno));
    while (true) {
      scan();
      char buf[64];
      if (fd < 0) sleep(10);
      else if (read(fd, buf, sizeof buf) < 0 && errno != EINTR) return 1;  // launchd starts it again
    }
  }
}
