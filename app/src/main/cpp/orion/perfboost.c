// Idle-priority spinner threads: they only ever run on a CPU that has nothing else to do, so they cannot slow the game,
// but they make that CPU (and the rest of its cluster) look busy, which keeps the kernel's clock governor at a high clock.
#define _GNU_SOURCE
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <android/log.h>

#define TAG "PerfBoost"
#define MAX_SPINNERS 8

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_t threads[MAX_SPINNERS];
static int spinning = 0;
static atomic_int stop_flag = 1;

static void *spin(void *arg) {
    int cpu = (int)(intptr_t)arg;

    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0)
        __android_log_print(ANDROID_LOG_WARN, TAG, "affinity to cpu%d failed", cpu);

    struct sched_param param;
    memset(&param, 0, sizeof(param));
    if (sched_setscheduler(0, SCHED_IDLE, &param) != 0)
        __android_log_print(ANDROID_LOG_WARN, TAG, "SCHED_IDLE failed on cpu%d", cpu);

    volatile unsigned long sink = 0;
    while (!atomic_load_explicit(&stop_flag, memory_order_relaxed)) {
        for (int i = 0; i < 100000; i++) sink += (unsigned long)i * 2654435761UL;
    }
    return NULL;
}

static void stop_locked(void) {
    if (spinning == 0) return;
    atomic_store(&stop_flag, 1);
    for (int i = 0; i < spinning; i++) pthread_join(threads[i], NULL);
    spinning = 0;
}

// An empty array stops the spinners; otherwise one spinner per listed CPU replaces the current set.
JNIEXPORT void JNICALL
Java_com_orion_emu_core_PerformanceBooster_nativeSetSpinners(JNIEnv *env, jclass clazz, jintArray cpus) {
    pthread_mutex_lock(&lock);
    stop_locked();

    jsize length = cpus ? (*env)->GetArrayLength(env, cpus) : 0;
    if (length > MAX_SPINNERS) length = MAX_SPINNERS;
    if (length > 0) {
        jint *list = (*env)->GetIntArrayElements(env, cpus, NULL);
        atomic_store(&stop_flag, 0);
        for (jsize i = 0; i < length; i++) {
            if (pthread_create(&threads[spinning], NULL, spin, (void *)(intptr_t)list[i]) == 0) spinning++;
        }
        (*env)->ReleaseIntArrayElements(env, cpus, list, JNI_ABORT);
        __android_log_print(ANDROID_LOG_DEBUG, TAG, "%d spinner(s) running", spinning);
    }
    pthread_mutex_unlock(&lock);
}
