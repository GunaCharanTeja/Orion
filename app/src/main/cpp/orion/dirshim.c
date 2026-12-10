// libdirshim: a cache for directory reads on Android's shared storage (FUSE / sdcardfs), loaded with LD_PRELOAD into the Wine process.
//
// Wine looks a file up with another letter case (or probes for a file that is not there) by reading the whole directory: opendir, readdir until the name is found, closedir, every time. On
// Android shared storage every part of that is a round trip to the storage daemon: measured 62 ms per lookup in a directory of 1500 files (internal storage: 0.2 ms), and Unreal Engine games
// do it all the time while they stream. This library keeps the entries of a directory that was read completely, as long as the directory does not change (device, inode, mtime and ctime
// are looked at with one fstat for every open), and serves the next opendir/fdopendir from memory. Directories of other file systems are left alone.
//
// Two more round trips that Wine makes for every lookup are answered locally: fstatfs of a shared storage directory (the answer is kept for a few seconds) and fstatat(dir, ".ciopfs") (a probe for
// a case-folding file system that Android shared storage is not: the answer is always "no such file").
//
//   DIRSHIM_OFF=1      turns it off          DIRSHIM_LOG=1   prints the counters when the process ends
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <time.h>
#include <unistd.h>

#define SLOTS 96
#define MAX_ENTRIES 400000
#define REGISTRY_SIZE 4096

struct dd { dev_t dev; ino_t ino; struct timespec mtim, ctim; time_t scanned; int settled; unsigned n; struct dirent* e; int refs; int dead; unsigned stamp; };
struct sd { DIR* real; int fd; struct dd* dd; unsigned pos; };

static DIR* (*real_fdopendir)(int);
static struct dirent* (*real_readdir)(DIR*);
static int (*real_closedir)(DIR*);
static int (*real_dirfd)(DIR*);
static void (*real_rewinddir)(DIR*);
static long (*real_telldir)(DIR*);
static void (*real_seekdir)(DIR*, long);

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static struct dd* slots[SLOTS];
static struct sd* registry[REGISTRY_SIZE];            // the DIR* values that are ours (open addressing, linear probing; deleted entries stay as tombstones)
static unsigned clock_ticks;
static int enabled = 1, logging;
static struct { dev_t dev; int fuse; struct statfs sfs; time_t sfs_at; } fs_cache[16]; static unsigned fs_used, fs_next;
static int (*real_fstat)(int, struct stat*);
static int (*real_fstatfs)(int, struct statfs*);
static int (*real_fstatat)(int, const char*, struct stat*, int);
static unsigned long c_hit, c_miss, c_fallback, c_pass;
#define TOMB ((struct sd*)1)

static int is_fuse_dev(dev_t dev, int fd) {
  for (unsigned i = 0; i < fs_used; i++) if (fs_cache[i].dev == dev) return fs_cache[i].fuse;
  struct statfs fs; int fuse = 0;
  if (real_fstatfs(fd, &fs) == 0) fuse = fs.f_type == 0x65735546 /* FUSE_SUPER_MAGIC */ || fs.f_type == 0x5dca2df5 /* SDCARDFS_SUPER_MAGIC */;
  unsigned i = fs_used < 16 ? fs_used++ : (fs_next++ % 16);
  fs_cache[i].dev = dev; fs_cache[i].fuse = fuse;
  return fuse;
}

static unsigned hash_ptr(const void* p) { uintptr_t v = (uintptr_t)p; v ^= v >> 17; v *= 0x9E3779B97F4A7C15ull; return (unsigned)(v >> 40) & (REGISTRY_SIZE - 1); }
static void reg_add(struct sd* s) { unsigned i = hash_ptr(s); while (registry[i] && registry[i] != TOMB) i = (i + 1) & (REGISTRY_SIZE - 1); registry[i] = s; }
static int reg_has(const void* p) { unsigned i = hash_ptr(p), n = 0; while (registry[i] && n++ < REGISTRY_SIZE) { if (registry[i] == p) return 1; i = (i + 1) & (REGISTRY_SIZE - 1); } return 0; }
static void reg_del(const void* p) { unsigned i = hash_ptr(p), n = 0; while (registry[i] && n++ < REGISTRY_SIZE) { if (registry[i] == p) { registry[i] = TOMB; return; } i = (i + 1) & (REGISTRY_SIZE - 1); } }

static void dd_release(struct dd* d) { d->refs--; if (d->dead && d->refs <= 0) { free(d->e); free(d); } }

static int inited;
static void setup(void) {
  if (inited) return;
  inited = 1;
  real_fdopendir = dlsym(RTLD_NEXT, "fdopendir"); real_readdir = dlsym(RTLD_NEXT, "readdir"); real_closedir = dlsym(RTLD_NEXT, "closedir");
  real_fstat = dlsym(RTLD_NEXT, "fstat"); real_fstatfs = dlsym(RTLD_NEXT, "fstatfs"); real_fstatat = dlsym(RTLD_NEXT, "fstatat");
  real_dirfd = dlsym(RTLD_NEXT, "dirfd"); real_rewinddir = dlsym(RTLD_NEXT, "rewinddir"); real_telldir = dlsym(RTLD_NEXT, "telldir"); real_seekdir = dlsym(RTLD_NEXT, "seekdir");
  if (!real_fstat || !real_fstatfs || !real_fstatat || !real_fdopendir || !real_readdir || !real_closedir || !real_dirfd || !real_rewinddir) enabled = 0;
  if (getenv("DIRSHIM_OFF")) enabled = 0;
  logging = getenv("DIRSHIM_LOG") != NULL;
}
__attribute__((constructor)) static void init(void) { setup(); }
__attribute__((destructor)) static void done(void) { if (logging) dprintf(2, "dirshim: served from memory %lu, read %lu, passed on %lu, fell back %lu\n", c_hit, c_miss, c_pass, c_fallback); }

static struct sd* new_sd(DIR* real, int fd, struct dd* d) {
  struct sd* s = calloc(1, sizeof *s);
  if (!s) return NULL;
  s->real = real; s->fd = fd; s->dd = d;
  pthread_mutex_lock(&lock); reg_add(s); pthread_mutex_unlock(&lock);
  return s;
}

DIR* fdopendir(int fd) {
  setup();
  struct stat st;
  if (!enabled || fstat(fd, &st) || !S_ISDIR(st.st_mode)) return real_fdopendir(fd);
  pthread_mutex_lock(&lock);
  int fuse = is_fuse_dev(st.st_dev, fd);
  pthread_mutex_unlock(&lock);
  if (!fuse) { c_pass++; return real_fdopendir(fd); }

  struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
  pthread_mutex_lock(&lock);
  for (int i = 0; i < SLOTS; i++) {
    struct dd* d = slots[i];
    if (!d || d->dev != st.st_dev || d->ino != st.st_ino) continue;
    unsigned ttl = d->settled ? 600 : 1;
    if (!memcmp(&d->mtim, &st.st_mtim, sizeof d->mtim) && !memcmp(&d->ctim, &st.st_ctim, sizeof d->ctim) && now.tv_sec - d->scanned < (time_t)ttl) {
      d->refs++; d->stamp = ++clock_ticks; c_hit++;
      pthread_mutex_unlock(&lock);
      struct sd* s = new_sd(NULL, fd, d);
      if (s) return (DIR*)s;
      pthread_mutex_lock(&lock); dd_release(d); pthread_mutex_unlock(&lock);
      return real_fdopendir(fd);
    }
    break;                                              // there is an entry but it is old or the directory changed: read it again below
  }
  pthread_mutex_unlock(&lock);

  DIR* real = real_fdopendir(fd);
  if (!real) return NULL;
  struct timespec wall; clock_gettime(CLOCK_REALTIME, &wall);
  unsigned cap = 256, n = 0; struct dirent* e = malloc(cap * sizeof *e); struct dirent* de; int ok = e != NULL;
  errno = 0;
  while (ok && (de = real_readdir(real))) {
    if (n == cap) { cap *= 2; struct dirent* ne = cap <= MAX_ENTRIES * 2 ? realloc(e, cap * sizeof *e) : NULL; if (!ne) { ok = 0; break; } e = ne; }
    if (n >= MAX_ENTRIES) { ok = 0; break; }
    memcpy(&e[n++], de, sizeof *de);
  }
  if (ok && errno != 0) ok = 0;
  if (!ok) { free(e); real_rewinddir(real); c_fallback++; return real; }

  struct dd* d = calloc(1, sizeof *d);
  if (!d) { free(e); real_rewinddir(real); c_fallback++; return real; }
  d->dev = st.st_dev; d->ino = st.st_ino; d->mtim = st.st_mtim; d->ctim = st.st_ctim; d->scanned = now.tv_sec; d->n = n; d->e = e; d->refs = 2;                  /* one for the slot, one for the DIR* that is returned */
  d->settled = wall.tv_sec - st.st_mtim.tv_sec > 2 && wall.tv_sec - st.st_ctim.tv_sec > 2;
  pthread_mutex_lock(&lock);
  int at = -1, same = -1; unsigned oldest = ~0u;
  for (int i = 0; i < SLOTS; i++) {
    if (slots[i] && slots[i]->dev == st.st_dev && slots[i]->ino == st.st_ino) { same = i; break; }
    if (!slots[i]) { at = i; break; }
    if (slots[i]->stamp < oldest) { oldest = slots[i]->stamp; at = i; }
  }
  if (same >= 0) at = same;
  if (slots[at]) { slots[at]->dead = 1; dd_release(slots[at]); }
  d->stamp = ++clock_ticks; slots[at] = d; c_miss++;
  pthread_mutex_unlock(&lock);
  struct sd* s = new_sd(real, fd, d);
  if (!s) { pthread_mutex_lock(&lock); slots[at] = NULL; d->dead = 1; dd_release(d); dd_release(d); pthread_mutex_unlock(&lock); real_rewinddir(real); return real; }
  return (DIR*)s;
}

DIR* opendir(const char* path) {
  setup();
  int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  if (fd < 0) return NULL;
  DIR* d = fdopendir(fd);
  if (!d) { int e = errno; close(fd); errno = e; }
  return d;
}

static struct sd* ours(DIR* p) { setup(); if (!enabled || !p) return NULL; pthread_mutex_lock(&lock); int r = reg_has(p); pthread_mutex_unlock(&lock); return r ? (struct sd*)p : NULL; }

struct dirent* readdir(DIR* p) {
  struct sd* s = ours(p);
  if (!s) return real_readdir(p);
  return s->pos < s->dd->n ? &s->dd->e[s->pos++] : NULL;
}
struct dirent64* readdir64(DIR* p) { return (struct dirent64*)readdir(p); }                // (on LP64 they are the same structure)

int closedir(DIR* p) {
  struct sd* s = ours(p);
  if (!s) return real_closedir(p);
  pthread_mutex_lock(&lock); reg_del(s); dd_release(s->dd); pthread_mutex_unlock(&lock);
  int r = s->real ? real_closedir(s->real) : close(s->fd);
  free(s);
  return r;
}

int dirfd(DIR* p) { struct sd* s = ours(p); if (!s) return real_dirfd(p); return s->real ? real_dirfd(s->real) : s->fd; }
void rewinddir(DIR* p) { struct sd* s = ours(p); if (!s) { real_rewinddir(p); return; } s->pos = 0; }
long telldir(DIR* p) { struct sd* s = ours(p); if (!s) return real_telldir ? real_telldir(p) : -1; return (long)s->pos; }
void seekdir(DIR* p, long pos) { struct sd* s = ours(p); if (!s) { if (real_seekdir) real_seekdir(p, pos); return; } s->pos = pos < 0 ? 0 : (unsigned)pos; }

// fstatfs: the answer for a shared storage directory is remembered for 5 seconds (free space changes slowly; Wine asks on every lookup, 0.1 ms each through the storage daemon)
// (these two can be called by the dynamic linker before the constructor ran: the real functions are looked up on first use)
static void resolve_stat(void) {
  setup();
  if (!real_fstat) real_fstat = dlsym(RTLD_NEXT, "fstat");
  if (!real_fstatfs) real_fstatfs = dlsym(RTLD_NEXT, "fstatfs");
  if (!real_fstatat) real_fstatat = dlsym(RTLD_NEXT, "fstatat");
}

int fstatfs(int fd, struct statfs* out) {
  struct stat st; struct timespec now;
  resolve_stat();
  if (!enabled || real_fstat(fd, &st)) return real_fstatfs(fd, out);
  pthread_mutex_lock(&lock);
  unsigned i; for (i = 0; i < fs_used; i++) if (fs_cache[i].dev == st.st_dev) break;
  if (i < fs_used && fs_cache[i].fuse) {
    clock_gettime(CLOCK_MONOTONIC, &now);
    if (fs_cache[i].sfs_at && now.tv_sec - fs_cache[i].sfs_at < 5) { *out = fs_cache[i].sfs; pthread_mutex_unlock(&lock); return 0; }
  }
  pthread_mutex_unlock(&lock);
  int r = real_fstatfs(fd, out);
  if (r == 0 && (out->f_type == 0x65735546 || out->f_type == 0x5dca2df5)) {
    pthread_mutex_lock(&lock);
    for (i = 0; i < fs_used; i++) if (fs_cache[i].dev == st.st_dev) break;
    if (i == fs_used && fs_used < 16) { fs_cache[fs_used].dev = st.st_dev; fs_cache[fs_used].fuse = 1; fs_cache[fs_used].sfs_at = 0; fs_used++; }
    if (i < fs_used && fs_cache[i].fuse) { clock_gettime(CLOCK_MONOTONIC, &now); fs_cache[i].sfs = *out; fs_cache[i].sfs_at = now.tv_sec; }
    pthread_mutex_unlock(&lock);
  }
  return r;
}

int fstatat(int dirfd_, const char* path, struct stat* st, int flags) {
  resolve_stat();
  if (enabled && path && !strcmp(path, ".ciopfs") && dirfd_ >= 0) {
    struct stat d; unsigned i; int fuse = 0;
    if (!real_fstat(dirfd_, &d)) { pthread_mutex_lock(&lock); for (i = 0; i < fs_used; i++) if (fs_cache[i].dev == d.st_dev) { fuse = fs_cache[i].fuse; break; } pthread_mutex_unlock(&lock); }
    if (fuse) { errno = ENOENT; return -1; }
  }
  return real_fstatat(dirfd_, path, st, flags);
}
