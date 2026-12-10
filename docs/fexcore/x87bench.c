// Build: i686-w64-mingw32-clang -O2 -nostartfiles -Wl,--entry=_start -Wl,--subsystem,console x87bench.c -lkernel32 -luser32
// Times the x87 paths FEX handles, and checks that 64-bit integers moved by FILD/FISTP keep their bits.
// Writes <its own name>.txt beside itself.
#include <windows.h>

#define N 4096
#define ROUNDS 4000
#define PASSES 7

static unsigned long long src[N], dst[N];
static int isrc[N], idst[N];
static double fa[N], fb[N];

__attribute__((noinline)) static void copy64(unsigned long long *d, const unsigned long long *s) {
    for (int i = 0; i < N; i++)
        __asm__ volatile("fildll (%1)\n\tfistpll (%0)" : : "r"(d + i), "r"(s + i) : "memory");
}

__attribute__((noinline)) static void copy32(int *d, const int *s) {
    for (int i = 0; i < N; i++)
        __asm__ volatile("fildl (%1)\n\tfistpl (%0)" : : "r"(d + i), "r"(s + i) : "memory");
}

// load a 64-bit integer, compute with it, store it back as an integer
__attribute__((noinline)) static void math64(unsigned long long *d, const unsigned long long *s) {
    for (int i = 0; i < N; i++)
        __asm__ volatile("fildll (%1)\n\tfld1\n\tfaddp\n\tfistpll (%0)" : : "r"(d + i), "r"(s + i) : "memory");
}

// ordinary x87 float work, which the change does not touch
__attribute__((noinline)) static void floats(double *d, const double *s) {
    for (int i = 0; i < N; i++)
        __asm__ volatile("fldl (%1)\n\tfld %%st(0)\n\tfmulp\n\tfld1\n\tfaddp\n\tfsqrt\n\tfstpl (%0)" : : "r"(d + i), "r"(s + i) : "memory");
}

static HANDLE out;
static void say(const char *fmt, ...) {
    char line[256];
    va_list args;
    va_start(args, fmt);
    int n = wvsprintfA(line, fmt, args);
    va_end(args);
    DWORD done;
    WriteFile(out, line, n, &done, 0);
    WriteFile(out, "\r\n", 2, &done, 0);
    FlushFileBuffers(out);
}

#define TIME(name, call)                                                              \
    do {                                                                              \
        unsigned best = ~0u;                                                          \
        for (int p = 0; p < PASSES; p++) {                                            \
            LARGE_INTEGER a, b;                                                       \
            QueryPerformanceCounter(&a);                                              \
            for (int r = 0; r < ROUNDS; r++) call;                                    \
            QueryPerformanceCounter(&b);                                              \
            unsigned us = (unsigned)((b.QuadPart - a.QuadPart) * 1000000 / f.QuadPart); \
            if (us < best) best = us;                                                 \
        }                                                                             \
        say("build %s best_us %u", name, best);                                       \
    } while (0)

void __cdecl start(void) {
    char path[MAX_PATH];
    int len = GetModuleFileNameA(0, path, MAX_PATH);
    lstrcpyA(path + len - 4, ".txt");
    out = CreateFileA(path, GENERIC_WRITE, FILE_SHARE_READ, 0, CREATE_ALWAYS, 0, 0);
    LARGE_INTEGER f;
    QueryPerformanceFrequency(&f);

    for (int i = 0; i < N; i++) {
        // values like the list header the game read: a pointer below, a counter above
        src[i] = 0x25e700ab06b8ffe8ULL + (unsigned long long)i * 8;
        isrc[i] = i * 2654435761u;
        fa[i] = 1.0 + i;
    }
    copy64(dst, src);
    int wrong = 0;
    for (int i = 0; i < N; i++) wrong += dst[i] != src[i];
    say("sum copy64_wrong %d of %d first %08x%08x became %08x%08x", wrong, N,
        (unsigned)(src[0] >> 32), (unsigned)src[0], (unsigned)(dst[0] >> 32), (unsigned)dst[0]);
    copy32(idst, isrc);
    wrong = 0;
    for (int i = 0; i < N; i++) wrong += idst[i] != isrc[i];
    say("sum copy32_wrong %d of %d", wrong, N);

    TIME("copy64", copy64(dst, src));
    TIME("copy32", copy32(idst, isrc));
    TIME("math64", math64(dst, src));
    TIME("floats", floats(fb, fa));
    say("done after frames 0");
    CloseHandle(out);
    ExitProcess(0);
}
