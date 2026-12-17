// Whole-GPU busy share on Adreno (kgsl) phones that hide the kgsl sysfs nodes from apps.
//
// kgsl lets every client map the device's "memstore" read-only (KGSL_PROP_DEVICE_SHADOW): a page of 10-word entries where the
// GPU's command processor writes the timestamp of each submission when it starts (word 0) and when it ends (word 2). An entry whose
// two stamps differ has work on the GPU right now. The ringbuffer entries (the last few of the page) are written by software-scheduled
// kernels; hardware-scheduled ones (Snapdragon 8 Elite, some 8 Gen 3) leave them at zero and the GMU writes each context's own entry
// below them instead. A thread looks at the entries once a millisecond while a reader is open, and counts how often the GPU was busy.
//
// Nothing is written and no command is given to the GPU. The mapping is first tried by a child process, so that a kernel whose page
// is not what this expects (and would fault) can only take the child down. Facts from the kgsl uapi (msm_kgsl.h) and its driver.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <atomic>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <android/log.h>

namespace {

constexpr uint32_t KGSL_IOC_TYPE = 0x09;
constexpr uint32_t KGSL_PROP_DEVICE_SHADOW = 0x2;
struct GetProperty { uint32_t type; void *value; size_t sizebytes; };
struct ShadowProp { unsigned long gpuaddr; size_t size; uint32_t flags; };
#define IOCTL_KGSL_DEVICE_GETPROPERTY _IOWR(KGSL_IOC_TYPE, 0x2, GetProperty)

constexpr int ENTRY_WORDS = 10, SOP = 0, EOP = 2;
constexpr int RING_SLOTS = 5;        // entries - 6 .. entries - 2 cover the ringbuffers with and without the LPAC slot
constexpr int MAX_LIVE = 64;
constexpr int SCAN_EVERY = 200;      // samples between looks at which context entries are in use
constexpr long SAMPLE_NS = 1000000;

enum Mode { RINGBUFFER = 1, CONTEXTS = 2 };

struct Reader {
    int fd = -1;
    uint8_t *map = nullptr;
    size_t bytes = 0;
    int first = 0;                    // the first ringbuffer entry
    int mode = 0;
    uint32_t last[RING_SLOTS] = {};
    uint32_t *seen = nullptr, *ctxLast = nullptr;
    int live[MAX_LIVE] = {};
    int liveCount = 0;
    pthread_t thread{};
    bool threadOn = false;
    pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
    std::atomic<int> run{0};
    std::atomic<uint64_t> busy{0}, samples{0}, moves{0};
};

inline const volatile uint32_t *entry(const Reader *r, int index) {
    return reinterpret_cast<const volatile uint32_t *>(r->map) + static_cast<size_t>(index) * ENTRY_WORDS;
}

// the entries of a context only count while its start stamp is not zero (kgsl zeroes an entry when its context is made or destroyed)
int scanContexts(Reader *r) {
    int n = 0, idle = 0;
    int idleIds[MAX_LIVE];
    for (int id = 1; id < r->first; id++) {
        const volatile uint32_t *e = entry(r, id);
        uint32_t sop = e[SOP], eop = e[EOP];
        bool changed = sop != r->seen[id];
        r->seen[id] = sop;
        if ((changed || sop != eop) && n < MAX_LIVE) r->live[n++] = id;
        else if (sop != 0 && idle < MAX_LIVE) idleIds[idle++] = id;
    }
    for (int i = 0; i < idle && n < MAX_LIVE; i++) r->live[n++] = idleIds[i];
    return n;
}

bool sampleOnce(Reader *r, bool *moved) {
    bool busy = false;
    if (r->mode == CONTEXTS) {
        for (int i = 0; i < r->liveCount; i++) {
            const volatile uint32_t *e = entry(r, r->live[i]);
            uint32_t sop = e[SOP], eop = e[EOP];
            if (sop != eop) busy = true;
            if (sop != r->ctxLast[r->live[i]]) { *moved = true; r->ctxLast[r->live[i]] = sop; }
        }
    } else {
        for (int i = 0; i < RING_SLOTS; i++) {
            const volatile uint32_t *e = entry(r, r->first + i);
            uint32_t sop = e[SOP], eop = e[EOP];
            if (sop != eop) busy = true;
            if (sop != r->last[i]) { *moved = true; r->last[i] = sop; }
        }
    }
    return busy;
}

void *sampleLoop(void *arg) {
    Reader *r = static_cast<Reader *>(arg);
    const timespec gap = {0, SAMPLE_NS};
    int untilScan = 0;
    while (r->run.load()) {
        if (r->mode == CONTEXTS && untilScan-- <= 0) {
            r->liveCount = scanContexts(r);
            untilScan = SCAN_EVERY;
        }
        bool moved = false;
        if (sampleOnce(r, &moved)) r->busy.fetch_add(1);
        if (moved) r->moves.fetch_add(1);
        r->samples.fetch_add(1);
        nanosleep(&gap, nullptr);
    }
    return nullptr;
}

void readerRun(Reader *r, bool on) {
    pthread_mutex_lock(&r->lock);
    if (on && !r->threadOn) {
        r->run.store(1);
        if (pthread_create(&r->thread, nullptr, sampleLoop, r) == 0) r->threadOn = true;
        else r->run.store(0);
    } else if (!on && r->threadOn) {
        r->run.store(0);
        pthread_join(r->thread, nullptr);
        r->threadOn = false;
    }
    pthread_mutex_unlock(&r->lock);
}

void readerClose(Reader *r) {
    if (!r) return;
    readerRun(r, false);
    if (r->map && r->map != MAP_FAILED) munmap(r->map, r->bytes);
    if (r->fd >= 0) close(r->fd);
    free(r->seen);
    free(r->ctxLast);
    pthread_mutex_destroy(&r->lock);
    delete r;
}

// Maps the page and reads all of it once. Only async-signal-safe calls, so that the probe may run in a forked child.
int mapPage(Reader *r) {
    r->fd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
    if (r->fd < 0) return -errno;
    ShadowProp shadow;
    memset(&shadow, 0, sizeof(shadow));
    GetProperty prop = {KGSL_PROP_DEVICE_SHADOW, &shadow, sizeof(shadow)};
    if (ioctl(r->fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &prop)) return -errno;
    r->bytes = shadow.size;
    size_t entries = r->bytes / (ENTRY_WORDS * sizeof(uint32_t));
    // a page of the size kgsl makes it (a few kilobytes at most): anything else is not the layout this knows
    if (entries < 8 || r->bytes > (1u << 20)) return -ERANGE;
    r->first = static_cast<int>(entries - 6);
    void *m = mmap(nullptr, r->bytes, PROT_READ, MAP_SHARED, r->fd, static_cast<off_t>(shadow.gpuaddr));
    if (m == MAP_FAILED) return -errno;
    r->map = static_cast<uint8_t *>(m);
    volatile uint32_t sink = 0;
    const volatile uint32_t *words = reinterpret_cast<const volatile uint32_t *>(r->map);
    for (size_t i = 0; i < r->bytes / sizeof(uint32_t); i += 64) sink += words[i];
    sink += words[r->bytes / sizeof(uint32_t) - 1];
    (void) sink;
    return 0;
}

// A child process tries the mapping and reads all of the page; a fault ends only the child.
bool probeInChild() {
    pid_t pid = fork();
    if (pid < 0) return false;
    if (pid == 0) {
        Reader r;
        _exit(mapPage(&r) == 0 ? 0 : 1);
    }
    for (int i = 0; i < 200; i++) {         // up to two seconds
        int status = 0;
        pid_t done = waitpid(pid, &status, WNOHANG);
        if (done == pid) return WIFEXITED(status) && WEXITSTATUS(status) == 0;
        if (done < 0) return false;
        timespec gap = {0, 10 * 1000000L};
        nanosleep(&gap, nullptr);
    }
    kill(pid, SIGKILL);
    waitpid(pid, nullptr, 0);
    return false;
}

int readerOpen(Reader **out) {
    if (access("/dev/kgsl-3d0", R_OK | W_OK) != 0) return -ENODEV;
    if (!probeInChild()) return -EFAULT;
    Reader *r = new Reader();
    int e = mapPage(r);
    if (e) { readerClose(r); return e; }
    bool moved = false;
    sampleOnce(r, &moved);
    bool started = false;
    for (int i = 0; i < RING_SLOTS; i++) started |= r->last[i] != 0;
    if (started) {
        r->mode = RINGBUFFER;
    } else {
        // a hardware-scheduled kernel: the contexts' own entries say what runs
        r->seen = static_cast<uint32_t *>(calloc(static_cast<size_t>(r->first), sizeof(uint32_t)));
        r->ctxLast = static_cast<uint32_t *>(calloc(static_cast<size_t>(r->first), sizeof(uint32_t)));
        if (!r->seen || !r->ctxLast) { readerClose(r); return -ENOMEM; }
        r->liveCount = scanContexts(r);
        r->mode = CONTEXTS;
    }
    *out = r;
    return 0;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_emu_hud_KgslBusy_nativeOpen(JNIEnv *, jclass) {
    Reader *r = nullptr;
    int e = readerOpen(&r);
    if (e) {
        __android_log_print(ANDROID_LOG_INFO, "OrionKgsl", "GPU busy reader not available (%d)", e);
        return 0;
    }
    __android_log_print(ANDROID_LOG_INFO, "OrionKgsl", "GPU busy reader open, %s mode, %zu bytes", r->mode == RINGBUFFER ? "ringbuffer" : "context", r->bytes);
    readerRun(r, true);
    return reinterpret_cast<jlong>(r);
}

// busy samples, all samples, and how often a start stamp moved, since the reader opened
extern "C" JNIEXPORT jboolean JNICALL
Java_com_orion_emu_hud_KgslBusy_nativeRead(JNIEnv *env, jclass, jlong handle, jlongArray out) {
    if (!handle || !out || env->GetArrayLength(out) < 3) return JNI_FALSE;
    Reader *r = reinterpret_cast<Reader *>(handle);
    jlong v[3] = {static_cast<jlong>(r->busy.load()), static_cast<jlong>(r->samples.load()), static_cast<jlong>(r->moves.load())};
    env->SetLongArrayRegion(out, 0, 3, v);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_emu_hud_KgslBusy_nativeClose(JNIEnv *, jclass, jlong handle) {
    readerClose(reinterpret_cast<Reader *>(handle));
}
