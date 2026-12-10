/* SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright 2026 125hz
 * Madeira Converter Exception: see LICENSE-EXCEPTION.md
 * ml1820: launch through Valve's real app manager after authenticated
 * entitlement checks. The installed game, API DLLs and DRM remain unchanged.
 */
#include "launch.h"
#include "friends.h"
#include "scm.h"
#include "validation.h"
#include <stdio.h>
#include <string.h>
#include <wchar.h>
#include <tlhelp32.h>
#include <wctype.h>

/* ml1970: an interrupted or stalled client update eventually fails closed. */
#define SH_CONTENT_WAIT_MS (6ULL * 60 * 60 * 1000)
#define SH_CONFIG_WAIT_MS (2ULL * 60 * 1000)   /* ml2011 */
#define SH_CONFIG_RETRY_MS 5000
#define SH_SESSION_WAIT_MS (3ULL * 60 * 1000)  /* ml2015 */
#define SH_SESSION_RETRY_MS 15000

#ifdef _WIN64
typedef void *(__thiscall *get_manager_fn)(void *, int32_t, int32_t);
typedef int32_t (__thiscall *install_dir_fn)(void *, uint32_t, char *, int32_t);
typedef uint64_t (__thiscall *launch_fn)(void *, const uint64_t *, uint32_t, int32_t, const char *);
typedef bool (__thiscall *running_fn)(void *, const uint64_t *);
typedef bool (__thiscall *call_result_fn)(void *, int32_t, uint64_t, void *, int32_t, int32_t, bool *);

static bool method_is(HMODULE module, void *object, unsigned slot, uintptr_t rva)
{
    return dock_method_is((uintptr_t)module, object, slot, rva);
}

struct saved_value { HKEY key; const wchar_t *name; DWORD previous, written; bool existed, changed; };
static bool publish(struct saved_value *v, DWORD value)
{
    DWORD type = 0, size = sizeof(DWORD);
    LSTATUS status = RegQueryValueExW(v->key, v->name, NULL, &type, (BYTE *)&v->previous, &size);
    v->existed = status == ERROR_SUCCESS;
    if ((v->existed && (type != REG_DWORD || size != sizeof(DWORD))) ||
        (!v->existed && status != ERROR_FILE_NOT_FOUND)) return false;
    v->written = value;
    if (RegSetValueExW(v->key, v->name, 0, REG_DWORD, (BYTE *)&value, sizeof(value)) != ERROR_SUCCESS) return false;
    v->changed = true;
    return true;
}

static bool restore(struct saved_value *v)
{
    if (!v->changed) return true;
    DWORD current = 0, size = sizeof(current), type = 0;
    if (RegQueryValueExW(v->key, v->name, NULL, &type, (BYTE *)&current, &size) != ERROR_SUCCESS ||
        type != REG_DWORD || current != v->written) return false;
    LSTATUS status = v->existed ?
        RegSetValueExW(v->key, v->name, 0, REG_DWORD, (BYTE *)&v->previous, sizeof(DWORD)) :
        RegDeleteValueW(v->key, v->name);
    return status == ERROR_SUCCESS;
}

/* madeira-bcd: launch-discovery-readback (round 624, Steam 113; tools/patch-dock-steam-readback.py). The three values
 * publish() wrote, read back: bit 0 pid, bit 1 ActiveUser, bit 2 SteamPID equal to what was written, bit 3 a read failed. */
static int32_t dock_readback(const struct saved_value *values)
{
    int32_t mask = 0;
    for (int i = 0; i < 3; ++i) {
        DWORD current = 0, size = sizeof(current), type = 0;
        if (!values[i].key ||
            RegQueryValueExW(values[i].key, values[i].name, NULL, &type, (BYTE *)&current, &size) != ERROR_SUCCESS ||
            type != REG_DWORD)
            mask |= 8;
        else if (current == values[i].written) mask |= 1 << i;
    }
    return mask;
}

/* env.MADEIRA_DOCK_REASSERT = 1: a published value found changed is written again; returns the writes. */
static int32_t dock_reassert(struct saved_value *values)
{
    int32_t writes = 0;
    for (int i = 0; i < 3; ++i) {
        DWORD current = 0, size = sizeof(current), type = 0;
        if (!values[i].changed) continue;
        if (RegQueryValueExW(values[i].key, values[i].name, NULL, &type, (BYTE *)&current, &size) == ERROR_SUCCESS &&
            type == REG_DWORD && current == values[i].written) continue;
        if (RegSetValueExW(values[i].key, values[i].name, 0, REG_DWORD, (const BYTE *)&values[i].written,
                           sizeof(DWORD)) == ERROR_SUCCESS) ++writes;
    }
    return writes;
}

static bool dock_reassert_wanted(void)
{
    wchar_t text[4] = {0};
    return GetEnvironmentVariableW(L"MADEIRA_DOCK_REASSERT", text, 4) == 1 && text[0] == L'1';
}

/* env.MADEIRA_DOCK_PUMP_MS = 1..50: the wait loop's sleep for 20 s after the launch request (else 50 ms, as always). */
static uint32_t dock_sleep_ms(const struct sh_observer *o, uint64_t since)
{
    static int read;
    static uint32_t ms;
    if (!read) {
        wchar_t text[8] = {0};
        read = 1;
        if (GetEnvironmentVariableW(L"MADEIRA_DOCK_PUMP_MS", text, 8) && text[0]) {
            long v = wcstol(text, NULL, 10);
            if (v >= 1 && v <= 50) ms = (uint32_t)v;
        }
    }
    return ms && o->now_ms() - since < 20000 ? ms : 50;
}

/* madeira-bcd: steam-views-v1 (tools/patch-dock-steam-views.py, night round 2026-11-11; K7QKB6, 25C9NT, 9HEY99, NR2WGS, KQMTVT). steam_api64.dll reads
 * HKCU Software\Valve\Steam\ActiveProcess with KEY_WOW64_32KEY and a 32-bit game with its default view; with a Software\Wow6432Node key in HKCU both
 * reach a tree this host never wrote. Without the node the 32-bit view is the plain key: the writes below repeat what is there. */
struct view_dword { DWORD previous; bool existed, changed; };
struct view_mirror { HKEY active32; bool recorded; struct view_dword pid, user; };
static bool view_read_dword(HKEY key, const wchar_t *name, DWORD *out)
{
    DWORD type = 0, size = sizeof(DWORD);
    return RegQueryValueExW(key, name, NULL, &type, (BYTE *)out, &size) == ERROR_SUCCESS && type == REG_DWORD && size == sizeof(DWORD);
}
static bool view_write_dword(HKEY key, const wchar_t *name, DWORD value)
{
    return RegSetValueExW(key, name, 0, REG_DWORD, (const BYTE *)&value, sizeof(DWORD)) == ERROR_SUCCESS;
}
/* a static string is copied only when the other view lacks it or names something that is not on the drive */
static bool view_copy_sz(HKEY from, HKEY to, const wchar_t *name)
{
    wchar_t src[520], dst[520];
    DWORD src_type = 0, src_size = sizeof(src) - 2, dst_type = 0, dst_size = sizeof(dst) - 2;
    memset(src, 0, sizeof(src));
    memset(dst, 0, sizeof(dst));
    if (RegQueryValueExW(from, name, NULL, &src_type, (BYTE *)src, &src_size) != ERROR_SUCCESS || src_type != REG_SZ || !src[0]) return false;
    if (RegQueryValueExW(to, name, NULL, &dst_type, (BYTE *)dst, &dst_size) == ERROR_SUCCESS && dst_type == REG_SZ &&
        (!wcscmp(src, dst) || GetFileAttributesW(dst) != INVALID_FILE_ATTRIBUTES)) return false;
    return RegSetValueExW(to, name, 0, REG_SZ, (const BYTE *)src, (DWORD)((wcslen(src) + 1) * sizeof(wchar_t))) == ERROR_SUCCESS;
}
/* Returns the launch-view-mirror mask, or -1 when the 32-bit view's ActiveProcess key does not open (GetLastError is not meaningful: see the event). */
static int32_t view_mirror_publish(struct view_mirror *m, HKEY active64, DWORD pid, DWORD user, LSTATUS *error)
{
    int32_t bits = 0;
    DWORD now = 0;
    if (!m->active32) {
        *error = RegCreateKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam\\ActiveProcess", 0, NULL, 0,
                                 KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_32KEY, NULL, &m->active32, NULL);
        if (*error != ERROR_SUCCESS) { m->active32 = NULL; return -1; }
    }
    bits |= 1;
    if (!view_read_dword(m->active32, L"pid", &now) || now != pid) bits |= 2;
    if (!m->recorded) {
        m->recorded = true;
        m->pid.existed = view_read_dword(m->active32, L"pid", &m->pid.previous);
        m->user.existed = view_read_dword(m->active32, L"ActiveUser", &m->user.previous);
    }
    if (view_write_dword(m->active32, L"pid", pid)) { m->pid.changed = true; bits |= 4; }
    if (view_write_dword(m->active32, L"ActiveUser", user)) { m->user.changed = true; bits |= 8; }
    {   /* the static strings: only where missing or dead (the same key: nothing to do) */
        HKEY steam64 = NULL, steam32 = NULL;
        view_copy_sz(active64, m->active32, L"SteamClientDll");
        view_copy_sz(active64, m->active32, L"SteamClientDll64");
        if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam", 0, KEY_QUERY_VALUE, &steam64) == ERROR_SUCCESS &&
            RegCreateKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam", 0, NULL, 0, KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_32KEY,
                            NULL, &steam32, NULL) == ERROR_SUCCESS) {
            view_copy_sz(steam64, steam32, L"SteamPath");
            view_copy_sz(steam64, steam32, L"SteamExe");
            bits |= 16;
        }
        if (steam64) RegCloseKey(steam64);
        if (steam32) RegCloseKey(steam32);
    }
    return bits;
}
/* only the two dynamic values go back; the static strings stay like the seeded ones. Runs before the 64-bit restore: with no Wow6432Node the two keys are one. */
static void view_mirror_restore(struct view_mirror *m)
{
    if (!m->active32) return;
    if (m->pid.changed) {
        if (m->pid.existed) view_write_dword(m->active32, L"pid", m->pid.previous); else RegDeleteValueW(m->active32, L"pid");
    }
    if (m->user.changed) {
        if (m->user.existed) view_write_dword(m->active32, L"ActiveUser", m->user.previous); else RegDeleteValueW(m->active32, L"ActiveUser");
    }
    RegCloseKey(m->active32);
    m->active32 = NULL;
}
static bool view_mirror_wanted(void)
{
    wchar_t text[4] = {0};
    return !(GetEnvironmentVariableW(L"MADEIRA_DOCK_STEAM_VIEWS", text, 4) == 1 && text[0] == L'0');
}
/* The calls of steam_api64.dll (SteamAPI_GetSteamInstallPath's key read and SteamAPI_IsSteamRunning): bit 1 RegOpenKeyExW(HKCU, ActiveProcess, 0, 0x20219) ok,
 * 2 SteamClientDll64 read (REG_SZ, not empty), 4 pid read, 8 pid is host_pid, 16 OpenProcess(0x400, pid) ok, 32 the process is still active. 63: the game finds Steam. */
static int32_t dock_steamapi_probe(DWORD host_pid)
{
    int32_t bits = 0;
    HKEY key = NULL;
    DWORD type = 0, size = sizeof(DWORD), pid = 0, dll_size = 1038;
    wchar_t dll[520];
    memset(dll, 0, sizeof(dll));
    if (RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam\\ActiveProcess", 0, 0x20219, &key) != ERROR_SUCCESS) return bits;
    bits |= 1;
    if (RegQueryValueExW(key, L"SteamClientDll64", NULL, &type, (BYTE *)dll, &dll_size) == ERROR_SUCCESS && type == REG_SZ && dll[0]) bits |= 2;
    if (RegQueryValueExW(key, L"pid", NULL, &type, (BYTE *)&pid, &size) == ERROR_SUCCESS) {
        bits |= 4;
        if (pid == host_pid) bits |= 8;
    }
    RegCloseKey(key);
    HANDLE process = OpenProcess(0x400, FALSE, pid);
    if (process) {
        DWORD code = 0;
        bits |= 16;
        if (GetExitCodeProcess(process, &code) && code == 259) bits |= 32;
        CloseHandle(process);
    }
    return bits;
}

static volatile LONG interrupted;
static BOOL WINAPI on_control(DWORD control)
{
    if (control != CTRL_C_EVENT && control != CTRL_BREAK_EVENT) return FALSE;
    InterlockedExchange(&interrupted, 1);
    return TRUE;
}

/* ml1990: ask Valve's client to prepare the user's licensed custom
 * executables (CEG) before LaunchApp, as desktop Steam does. Valve's client
 * reads the files to prepare from the app manifest, extracts their DRM
 * identifiers, and requests the per-user binaries from Valve with this
 * account's own licence. Dock never creates, alters or bypasses them.
 *
 * IClientUserMap slot 71 (both pinned builds): EResult(uint32 AppID,
 * bool bForce, bool bFailFastWhenBusy, uint32 *pJobsStarted). The wrapper
 * sends the pointer's value to the in-process engine, which writes the job
 * count before the call returns; it is never NULL. bForce=false keeps
 * Valve's own identifier extraction (true skips it and reports success
 * without preparing anything). bFailFastWhenBusy=false keeps Valve's own
 * server retry policy; this host bounds the total wait instead.
 */
#define SH_CEG_WAIT_MS (5ULL * 60 * 1000)
#define SH_CEG_BUSY_RETRY_MS 10000
#define SH_CEG_REMOTE_CALL_FAILED 55
#define SH_CEG_REMOTE_RETRIES 3
#define SH_CEG_REMOTE_RETRY_MS 1500
typedef int32_t (__thiscall *ceg_request_fn)(void *, uint32_t, bool, bool, uint32_t *);

static bool wide_flag(const wchar_t *name, wchar_t expected)
{
    wchar_t value[4] = {0};
    return GetEnvironmentVariableW(name, value, 4) == 1 && value[0] == expected;
}

/* Returns 0 once every started job reported success, or at once when the
 * first request started none (already prepared), otherwise 49 (or 12 for a
 * malformed callback). Only numeric results are reported: no paths.
 */
static int prepare_custom_binaries(HMODULE module, void *client_user,
                                   const struct sh_api *api, const struct sh_observer *o,
                                   int32_t pipe, uint32_t appid,
                                   const struct dock_client_layout *layout)
{
    if (!layout->ceg_request || !method_is(module, client_user, 71, layout->ceg_request)) {
        o->event("ceg-unsupported-client", 1);
        o->event("ceg-result", -2);
        return 49;
    }
    struct sh_ceg_progress progress = {0};
    uint64_t begin = o->now_ms(), retry_at = begin;
    bool waiting = false;
    unsigned busy = 0, logged_jobs = 0, remote_retries = 0;
    int32_t logged_reply = INT32_MIN;
    while (!InterlockedCompareExchange(&interrupted, 0, 0)) {
        uint64_t now = o->now_ms();
        if (now - begin >= SH_CEG_WAIT_MS) {
            o->event("ceg-finished-jobs", (int32_t)progress.finished);
            o->event("ceg-result", -1);
            return 49;
        }
        if (!waiting && now >= retry_at) {
            uint32_t jobs = UINT32_MAX;
            int32_t status = ((ceg_request_fn)(*(void ***)client_user)[71])(
                client_user, appid, false, false, &jobs);
            enum sh_ceg_step step = sh_ceg_request_step(status, jobs, &progress);
            if (step == SH_CEG_RETRY) {
                if (busy++ == 0) o->event("ceg-request-busy", status);
                retry_at = now + SH_CEG_BUSY_RETRY_MS;
            } else {
                o->event("ceg-request-result", status);
                o->event("ceg-request", jobs == UINT32_MAX ? -1 : (int32_t)jobs);
                /* madeira-bcd: ceg-already-prepared-v1 (tools/patch-dock-ceg-already-prepared.py, Madeira
                 * build/dock-patches/0003). Already prepared (OK, no job started). Trusted only from a
                 * first request: after a failed job (the retry below) the
                 * files were not prepared, so no job then still fails. */
                if (step == SH_CEG_DONE && !remote_retries) {
                    o->event("ceg-already-prepared", 1);
                    o->event("ceg-result", 1);
                    return 0;
                }
                if (step != SH_CEG_WAIT) {
                    o->event("ceg-result", progress.failure);
                    return 49;
                }
                waiting = true;
            }
        }
        for (unsigned batch = 0; batch < 64; ++batch) {
            struct sh_callback cb = {0};
            if (!api->get_callback(pipe, &cb)) break;
            bool valid = cb.id > 0 && cb.size >= 0 && (!cb.size || cb.data);
            enum sh_ceg_step step = SH_CEG_WAIT;
            int32_t value = 0;
            if (valid && cb.id == SH_CEG_JOB_FINISHED &&
                sh_decode_ceg_job(cb.data, (size_t)cb.size, appid, &value)) {
                /* A finish before any accepted request cannot be counted. */
                if (waiting) step = sh_ceg_record_job(&progress, value);
                if (waiting && (value != 1 || logged_jobs++ < 8)) o->event("ceg-job-result", value);
            } else if (valid && cb.id == SH_CEG_SERVER_REPLY &&
                       sh_decode_ceg_reply(cb.data, (size_t)cb.size, appid, &value) &&
                       value != logged_reply) {
                o->event("ceg-server-result", value);
                logged_reply = value;
            }
            api->free_callback(pipe);
            if (!valid) return SH_CALLBACK_INVALID;
            if (step == SH_CEG_DONE) {
                o->event("ceg-result", 1);
                return 0;
            }
            if (step == SH_CEG_FAIL && progress.failure == SH_CEG_REMOTE_CALL_FAILED &&
                remote_retries < SH_CEG_REMOTE_RETRIES) {
                /* madeira-bcd: ceg-retry-v1 (tools/patch-dock-ceg-retry.py, Madeira build/dock-patches/0002).
                 * 55 (RemoteCallFailed): Valve's client found no running
                 * service, demand-started it and failed this request before
                 * the emulated service was up; the service may also have
                 * ended between an earlier start and the request. Its next
                 * request finds it running. */
                o->event("ceg-request-retry", ++remote_retries);
                progress = (struct sh_ceg_progress){0};
                waiting = false;
                retry_at = o->now_ms() + SH_CEG_REMOTE_RETRY_MS;
                continue;
            }
            if (step == SH_CEG_FAIL) {
                o->event("ceg-finished-jobs", (int32_t)progress.finished);
                o->event("ceg-result", progress.failure);
                return 49;
            }
        }
        o->sleep_ms(50);
    }
    o->event("ceg-result", -3);
    return 49;
}

/* madeira-bcd: see tools/patch-dock-game-scm.py. */
#define SH_GAME_SCM_STEP_MS 20000
static volatile int32_t game_scm_outcome;

static DWORD WINAPI game_scm_worker(void *observer)
{
    game_scm_outcome = sh_install_scm_start((const struct sh_observer *)observer);
    return 0;
}

/* madeira-bcd: keep-alive-tree-v1 (tools/patch-dock-keep-alive-tree.py, night round 2026-11-11, G2CRAR): MADEIRA_DOCK_KEEP_ALIVE = * holds the session while a
 * program of the game's install folder runs. A resident service, crash reporter, anti-cheat or installer of the folder must not hold the host for ever. */
static bool keep_alive_name_denied(const wchar_t *exe)
{
    static const wchar_t *const words[] = { L"service", L"crash", L"report", L"easyanticheat", L"unins", L"setup", L"redist" };
    wchar_t low[260];
    size_t i;
    for (i = 0; exe[i] && i < 259; ++i) low[i] = (wchar_t)towlower(exe[i]);
    low[i] = 0;
    for (i = 0; i < sizeof(words) / sizeof(words[0]); ++i) if (wcsstr(low, words[i])) return true;
    return false;
}
static bool install_tree_running(void)
{
    static wchar_t root[1024];
    DWORD length = GetEnvironmentVariableW(L"MADEIRA_STEAM_HOST_EXPECTED_INSTALL", root, 1022);
    if (!length || length >= 1022) return false;
    if (root[length - 1] != L'\\') { root[length++] = L'\\'; root[length] = 0; }
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) return false;
    PROCESSENTRY32W entry;
    memset(&entry, 0, sizeof(entry));
    entry.dwSize = sizeof(entry);
    bool found = false;
    for (BOOL ok = Process32FirstW(snap, &entry); ok && !found; ok = Process32NextW(snap, &entry)) {
        if (entry.th32ProcessID == GetCurrentProcessId() || keep_alive_name_denied(entry.szExeFile)) continue;
        HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ProcessID);
        wchar_t image[1024];
        DWORD size = 1024;
        if (process && QueryFullProcessImageNameW(process, 0, image, &size) && size > length && !_wcsnicmp(image, root, length)) found = true;
        if (process) CloseHandle(process);
    }
    CloseHandle(snap);
    return found;
}

/* madeira-bcd: MADEIRA_DOCK_KEEP_ALIVE, see tools/patch-dock-keep-alive.py. */
static bool keep_alive_running(void)
{
    static wchar_t list[1024];
    DWORD n = GetEnvironmentVariableW(L"MADEIRA_DOCK_KEEP_ALIVE", list, 1024);
    if (!n || n >= 1024) return false;
    if (list[0] == L'*' && !list[1]) return install_tree_running();   /* madeira-bcd: keep-alive-tree-v1 */
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) return false;
    PROCESSENTRY32W entry;
    memset(&entry, 0, sizeof(entry));
    entry.dwSize = sizeof(entry);
    bool found = false;
    for (BOOL ok = Process32FirstW(snap, &entry); ok && !found; ok = Process32NextW(snap, &entry)) {
        const wchar_t *p = list;
        while (*p && !found) {
            const wchar_t *end = wcschr(p, L';');
            size_t len = end ? (size_t)(end - p) : wcslen(p);
            if (len && wcslen(entry.szExeFile) == len && !_wcsnicmp(entry.szExeFile, p, len)) found = true;
            p += len + (end ? 1 : 0);
        }
    }
    CloseHandle(snap);
    return found;
}

int sh_launch(HMODULE module, void *engine, void *client_user,
              const struct sh_api *api, const struct sh_observer *o,
              int32_t pipe, int32_t user, uint64_t steamid, uint32_t appid,
              const struct dock_client_layout *layout)
{
    if (!layout || !method_is(module, engine, 43, layout->engine_manager) ||
        !method_is(module, engine, 33, layout->engine_result) ||
        !method_is(module, client_user, 67, layout->running)) return 40;
    void *manager = ((get_manager_fn)(*(void ***)engine)[43])(engine, user, pipe);
    if (!method_is(module, manager, 2, layout->launch) ||
        !method_is(module, manager, 5, layout->install_dir)) return 40;
    char option_text[16] = {0};
    uint32_t launch_option = 0;
    SetLastError(ERROR_SUCCESS);
    DWORD option_length = GetEnvironmentVariableA("MADEIRA_STEAM_HOST_LAUNCH_OPTION", option_text, sizeof(option_text));
    if ((!option_length && GetLastError() != ERROR_ENVVAR_NOT_FOUND) || option_length >= sizeof(option_text) ||
        (option_length && !sh_parse_launch_option(option_text, &launch_option))) {
        o->event("launch-option-invalid", 1);
        return 45;
    }
    o->event("launch-option-index", (int32_t)launch_option);
    /* madeira-bcd: user-args-v1 (tools/patch-dock-user-args.py): the game's Launch arguments, Valve's pszUserArgs;
     * no variable: "" as before. */
    static char user_args[4096];
    user_args[0] = 0;
    {
        DWORD args_length = GetEnvironmentVariableA("MADEIRA_STEAM_HOST_ARGUMENTS", user_args, sizeof(user_args));
        if (args_length >= sizeof(user_args)) { user_args[0] = 0; o->event("launch-user-args-length", -1); }
        else if (args_length) o->event("launch-user-args-length", (int32_t)args_length);
    }
    static char actual_utf8[32768];
    static wchar_t actual[32768], expected[32768], normalized[32768];
    DWORD length = GetEnvironmentVariableW(L"MADEIRA_STEAM_HOST_EXPECTED_INSTALL", expected, 32768);
    if (!length || length >= 32768) {
        /* madeira-bcd: install-dir-events-v1 (tools/patch-dock-install-dir-events.py, round 630, N14Q6D): which check failed. */
        o->event("launch-install-directory-expected-length", (int32_t)length);
        return 41;
    }
    int32_t got = ((install_dir_fn)(*(void ***)manager)[5])(manager, appid, actual_utf8, sizeof(actual_utf8));
    if (got <= 0 || got >= (int32_t)sizeof(actual_utf8) ||
        !memchr(actual_utf8, 0, sizeof(actual_utf8)) ||
        !MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, actual_utf8, -1, actual, 32768)) {
        o->event("launch-install-directory-got", got);   /* madeira-bcd: install-dir-events-v1 */
        return 41;
    }
    length = GetFullPathNameW(actual, 32768, normalized, NULL);
    if (!length || length >= 32768 || _wcsicmp(normalized, expected)) {
        o->event("launch-install-directory-mismatch", 1);
        return 41;
    }
    o->event("launch-install-directory-verified", 1);
    /* madeira-bcd: MADEIRA_DOCK_GAME_SCM=1, see tools/patch-dock-game-scm.py. */
    if (wide_flag(L"MADEIRA_DOCK_GAME_SCM", L'1')) {
        HANDLE worker = CreateThread(NULL, 0, game_scm_worker, (void *)o, 0, NULL);
        if (!worker) o->event("game-scm", sh_install_scm_start(o));
        else {
            if (WaitForSingleObject(worker, SH_GAME_SCM_STEP_MS) == WAIT_OBJECT_0) o->event("game-scm", game_scm_outcome);
            else o->event("game-scm-timeout", 1);
            CloseHandle(worker);
        }
    }
    HKEY active = NULL, machine = NULL;
    int result = 42;
    struct saved_value values[3] = {0};
    /* madeira-bcd: launch-discovery-readback state; declared here so every `goto done` finds it set. */
    uint64_t dock_last_turn = 0, dock_max_gap = 0, dock_last_readback = 0, dock_running_at = 0;
    int32_t dock_readbacks = 0, dock_reasserted = 0;
    bool dock_running_readback = false, dock_reassert_on = dock_reassert_wanted();
    /* madeira-bcd: steam-views-v1 state; declared here so every `goto done` finds it set. */
    struct view_mirror dock_view = {0};
    int32_t dock_view_bits = INT32_MIN, dock_probe_last = INT32_MIN;
    bool dock_views_on = view_mirror_wanted();
    struct sh_friends friends;
    bool friends_started = false;
    /* ml1990: the public app sets MADEIRA_STEAM_HOST_CEG=1 only for an app
     * whose depot manifests flag CustomExecutable files, and records them in
     * the manifest's CheckGuid block. Failure never launches the game.
     * MADEIRA_DOCK_CEG=0 restores the previous direct LaunchApp.
     */
    if (wide_flag(L"MADEIRA_STEAM_HOST_CEG", L'1')) {
        if (wide_flag(L"MADEIRA_DOCK_CEG", L'0')) o->event("ceg-disabled", 1);
        else {
            /* ml2000: Valve's client reaches its own client service through
             * the service manager; start Wine's if this session lacks one.
             * It stays up for the game run and is ended at host exit.
             * MADEIRA_DOCK_CEG_SCM=0 restores the ml1990 behaviour.
             */
            int32_t scm = wide_flag(L"MADEIRA_DOCK_CEG_SCM", L'0') ? 0 : sh_ceg_scm_prepare(o, module);
            if (scm) {
                o->event("ceg-result", scm);
                result = 49;
                goto done;
            }
            result = prepare_custom_binaries(module, client_user, api, o, pipe, appid, layout);
            if (result) goto done;
            result = 42;
        }
    }
    /* madeira-bcd: registry-events-v1 (tools/patch-dock-registry-events.py, round 630, BN3SXW): which open failed, and one more try of
     * a failed open after 1 s (an open changes nothing). MADEIRA_DOCK_REGISTRY_RETRY=0: no second try. */
    int registry_step = 0;
    LSTATUS registry_error = ERROR_SUCCESS;
    for (int registry_try = 0; registry_try < 2; ++registry_try) {
        registry_step = 0;
        if (!active && (registry_error = RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam\\ActiveProcess", 0,
                                                       KEY_QUERY_VALUE | KEY_SET_VALUE, &active)) != ERROR_SUCCESS) {
            active = NULL;
            registry_step = 1;
        } else if (!machine && (registry_error = RegOpenKeyExW(HKEY_LOCAL_MACHINE, L"Software\\Valve\\Steam", 0,
                                                              KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_32KEY, &machine)) != ERROR_SUCCESS) {
            machine = NULL;
            registry_step = 2;
        }
        if (!registry_step || registry_try || wide_flag(L"MADEIRA_DOCK_REGISTRY_RETRY", L'0')) break;
        o->event("launch-registry-retry", registry_step);
        o->sleep_ms(1000);
    }
    /* madeira-bcd: registry-create-v1 (tools/patch-dock-registry-create.py, night round 2026-11-11; ZB8E97, RAC3KD, GNWWRT, GWX5H2, DP9TVR):
     * a key that does not exist (2 or 3 after the retry) is created, so the launch goes on; the app also puts the sections back
     * before the start. MADEIRA_DOCK_REGISTRY_CREATE=0 leaves the failure as it was. */
    if (registry_step && (registry_error == ERROR_FILE_NOT_FOUND || registry_error == ERROR_PATH_NOT_FOUND) &&
        !wide_flag(L"MADEIRA_DOCK_REGISTRY_CREATE", L'0')) {
        LSTATUS created = ERROR_SUCCESS;
        DWORD disposition = 0;   /* REG_CREATED_NEW_KEY (1) or REG_OPENED_EXISTING_KEY (2): only a key that was not there is reported */
        if (!active) {
            created = RegCreateKeyExW(HKEY_CURRENT_USER, L"Software\\Valve\\Steam\\ActiveProcess", 0, NULL, 0,
                                      KEY_QUERY_VALUE | KEY_SET_VALUE, NULL, &active, &disposition);
            if (created != ERROR_SUCCESS) active = NULL;
            else if (disposition == REG_CREATED_NEW_KEY) o->event("launch-registry-created", 1);
        }
        if (created == ERROR_SUCCESS && !machine) {
            created = RegCreateKeyExW(HKEY_LOCAL_MACHINE, L"Software\\Valve\\Steam", 0, NULL, 0,
                                      KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_32KEY, NULL, &machine, &disposition);
            if (created != ERROR_SUCCESS) machine = NULL;
            else if (disposition == REG_CREATED_NEW_KEY) o->event("launch-registry-created", 2);
        }
        if (created == ERROR_SUCCESS) registry_step = 0;
        else o->event("launch-registry-create-error", (int32_t)created);
    }
    if (registry_step) {
        {   /* which keys the host can see: bit 0 HKLM Software\Valve\Steam (no view flag), 1 HKLM Software\Wow6432Node\Valve\Steam
             * (64-bit view), 2 HKLM Software, 3 HKLM Software\Wow6432Node (64-bit view), 4 HKCU Software\Valve\Steam\ActiveProcess */
            struct { HKEY root; const wchar_t *path; REGSAM view; } probes[5] = {
                {HKEY_LOCAL_MACHINE, L"Software\\Valve\\Steam", 0},
                {HKEY_LOCAL_MACHINE, L"Software\\Wow6432Node\\Valve\\Steam", KEY_WOW64_64KEY},
                {HKEY_LOCAL_MACHINE, L"Software", 0},
                {HKEY_LOCAL_MACHINE, L"Software\\Wow6432Node", KEY_WOW64_64KEY},
                {HKEY_CURRENT_USER, L"Software\\Valve\\Steam\\ActiveProcess", 0}};
            int32_t seen = 0;
            for (int probe = 0; probe < 5; ++probe) {
                HKEY key = NULL;
                if (RegOpenKeyExW(probes[probe].root, probes[probe].path, 0, KEY_QUERY_VALUE | probes[probe].view, &key) == ERROR_SUCCESS) {
                    seen |= 1 << probe;
                    RegCloseKey(key);
                }
            }
            o->event("launch-registry-probe", seen);
        }
        o->event("launch-registry-step", registry_step);
        o->event("launch-registry-error", (int32_t)registry_error);
        goto done;
    }
    values[0] = (struct saved_value){.key=active, .name=L"pid"};
    values[1] = (struct saved_value){.key=active, .name=L"ActiveUser"};
    values[2] = (struct saved_value){.key=machine, .name=L"SteamPID"};
    if (!publish(&values[0], GetCurrentProcessId())) { o->event("launch-registry-step", 3); goto done; }   /* madeira-bcd: registry-events-v1 */
    if (!publish(&values[1], (DWORD)steamid)) { o->event("launch-registry-step", 4); goto done; }
    if (!publish(&values[2], GetCurrentProcessId())) { o->event("launch-registry-step", 5); goto done; }
    o->event("launch-client-discovery-published", 1);
    o->event("launch-discovery-readback", dock_readback(values));
    {   /* madeira-bcd: steam-views-v1: what the game would see before the mirror, the mirror, and what it sees after it */
        LSTATUS view_error = ERROR_SUCCESS;
        o->event("launch-host-pid", (int32_t)GetCurrentProcessId());   /* the pid the game should read (G6 S10: LEGO Marvel found 260) */
        o->event("launch-steamapi-probe-pre", dock_steamapi_probe(GetCurrentProcessId()));
        if (dock_views_on) {
            dock_view_bits = view_mirror_publish(&dock_view, active, GetCurrentProcessId(), (DWORD)steamid, &view_error);
            o->event(dock_view_bits < 0 ? "launch-view-error" : "launch-view-mirror", dock_view_bits < 0 ? (int32_t)view_error : dock_view_bits);
        }
        dock_probe_last = dock_steamapi_probe(GetCurrentProcessId());
        o->event("launch-steamapi-probe", dock_probe_last);
    }
    SetConsoleCtrlHandler(on_control, TRUE);
    uint64_t gameid = appid;
    uint64_t call = ((launch_fn)(*(void ***)manager)[2])(manager, &gameid, launch_option, 0, user_args);
    o->event("launch-request-submitted", call != 0);
    dock_last_readback = o->now_ms();
    o->event("launch-discovery-readback", dock_readback(values));
    if (!call) { result = 43; goto done; }
    sh_friends_init(&friends, module, engine, user, pipe, steamid, appid, layout, o);
    friends_started = true;
    uint64_t begin = o->now_ms(), stopped_at = 0;
    bool seen_running = false, result_received = false, result_rejected = false;
    /* ml1970: a content refusal keeps Valve's client alive while it installs
     * what the launch needs, then asks it again. It never turns a refusal
     * into a launch: only Valve's own later success starts the game.
     * MADEIRA_DOCK_CONTENT_WAIT=0 restores the immediate failure.
     */
    wchar_t wait_flag[4] = {0};
    bool content_wait = !(GetEnvironmentVariableW(L"MADEIRA_DOCK_CONTENT_WAIT", wait_flag, 4) == 1 &&
                          wait_flag[0] == L'0');
    /* ml2011: a configuration refusal right after sign-in waits for Valve's client to
     * receive the app's configuration. MADEIRA_DOCK_CONFIG_WAIT=0 fails immediately.
     */
    wchar_t config_flag[4] = {0};
    bool config_wait = !(GetEnvironmentVariableW(L"MADEIRA_DOCK_CONFIG_WAIT", config_flag, 4) == 1 &&
                         config_flag[0] == L'0');
    uint64_t config_began = 0;
    /* ml2015: "another session is playing" also comes back for a session that
     * ended without telling Steam (the app was closed under a running game):
     * Steam's servers keep it until that connection times out. The host asks
     * again for a bounded time; a session that is really playing elsewhere
     * still fails once the bound passes. MADEIRA_DOCK_SESSION_WAIT=0 fails
     * immediately.
     */
    wchar_t session_flag[4] = {0};
    bool session_wait = !(GetEnvironmentVariableW(L"MADEIRA_DOCK_SESSION_WAIT", session_flag, 4) == 1 &&
                          session_flag[0] == L'0');
    uint64_t session_began = 0;
    uint64_t wait_began = 0, retry_at = 0;
    unsigned retries = 0;
    int32_t logged_error = INT32_MIN;
    result = 44;
    while (!InterlockedCompareExchange(&interrupted, 0, 0)) {
        {   /* madeira-bcd: launch-discovery-readback, the loop gap and the experiments */
            uint64_t now = o->now_ms();
            if (dock_last_turn && now - dock_last_turn > dock_max_gap) dock_max_gap = now - dock_last_turn;
            dock_last_turn = now;
            if (seen_running && !dock_running_at) dock_running_at = now;
            if (!seen_running && dock_readbacks < 40 && now - dock_last_readback >= 1000) {
                dock_last_readback = now;
                ++dock_readbacks;
                o->event("launch-discovery-readback", dock_readback(values));
                o->event("launch-loop-gap-ms", (int32_t)(dock_max_gap > 600000 ? 600000 : dock_max_gap));
                dock_max_gap = 0;
                {   /* madeira-bcd: steam-views-v1: a node that appears while the game starts is covered; an event only when a mask changes */
                    LSTATUS view_error = ERROR_SUCCESS;
                    int32_t view_bits = dock_views_on ? view_mirror_publish(&dock_view, active, GetCurrentProcessId(), (DWORD)steamid, &view_error) : dock_view_bits;
                    int32_t probe_bits = dock_steamapi_probe(GetCurrentProcessId());
                    if (view_bits != dock_view_bits) {
                        dock_view_bits = view_bits;
                        o->event(view_bits < 0 ? "launch-view-error" : "launch-view-mirror", view_bits < 0 ? (int32_t)view_error : view_bits);
                    }
                    if (probe_bits != dock_probe_last) {
                        dock_probe_last = probe_bits;
                        o->event("launch-steamapi-probe-t", probe_bits);
                    }
                }
            }
            if (dock_running_at && !dock_running_readback && now - dock_running_at >= 5000) {
                dock_running_readback = true;
                o->event("launch-discovery-readback-running", dock_readback(values));
                o->event("launch-steamapi-probe-running", dock_steamapi_probe(GetCurrentProcessId()));   /* madeira-bcd: steam-views-v1 */
            }
            if (dock_reassert_on && !seen_running) dock_reasserted += dock_reassert(values);
        }
        for (unsigned batch = 0; batch < 64; ++batch) {
            struct sh_callback cb = {0};
            if (!api->get_callback(pipe, &cb)) break;
            bool valid = cb.id > 0 && cb.size >= 0 && (!cb.size || cb.data);
            if (valid && friends_started) sh_friends_callback(&friends, cb.id, cb.data, cb.size);
            if (valid && cb.id == 703 && cb.size >= 16) {
                uint64_t finished; int32_t kind; uint32_t size;
                memcpy(&finished, cb.data, 8);
                memcpy(&kind, (char *)cb.data+8, 4);
                memcpy(&size, (char *)cb.data+12, 4);
                if (finished == call) {
                    /* Do not print the error-detail string: it can contain
                     * private paths. Only decode the fixed numeric result.
                     */
                    /* This client reports 524 bytes: 8-byte GameID, 4-byte
                     * EAppError and 512 detail bytes, without tail padding.
                     */
                    unsigned char payload[524] = {0};
                    bool failed = false;
                    bool read = kind == 1270027 && size == sizeof(payload) &&
                        ((call_result_fn)(*(void ***)engine)[33])(
                            engine, pipe, call, payload, sizeof(payload), kind, &failed);
                    int32_t error = -1;
                    bool decoded = read && !failed && sh_decode_launch_result(payload, size, gameid, &error);
                    bool missing_option = decoded && error == 22 && sh_launch_option_missing(payload, size, launch_option);
                    if (missing_option) o->event("launch-option-missing", (int32_t)launch_option);
                    /* Repeated requests while waiting report only changes,
                     * keeping the bounded report file small.
                     */
                    if (error != logged_error || !decoded) {
                        o->event("launch-result-kind", kind);
                        o->event("launch-result-size", (int32_t)size);
                        o->event("launch-client-error", error);
                        logged_error = error;
                    }
                    result_received = decoded && error == 0;
                    result_rejected = !result_received;
                    if (result_received && wait_began) o->event("launch-update-ready", (int32_t)retries);
                    if (!result_received && decoded && content_wait && !seen_running &&
                        sh_launch_error_waits_for_content(error) &&
                        (!wait_began || o->now_ms() - wait_began < SH_CONTENT_WAIT_MS)) {
                        if (!wait_began) {
                            wait_began = o->now_ms();
                            o->event("launch-update-wait", error);
                        }
                        retry_at = o->now_ms() + sh_launch_retry_delay_ms(retries);
                        result_rejected = false;
                    }
                    else if (!result_received && decoded && config_wait && !seen_running && !missing_option &&
                             sh_launch_error_waits_for_config(error) &&
                             (!config_began || o->now_ms() - config_began < SH_CONFIG_WAIT_MS)) {
                        if (!config_began) {
                            config_began = o->now_ms();
                            o->event("launch-config-wait", error);
                        }
                        retry_at = o->now_ms() + SH_CONFIG_RETRY_MS;
                        result_rejected = false;
                    }
                    else if (!result_received && decoded && session_wait && !seen_running &&
                             sh_launch_error_waits_for_session(error) &&
                             (!session_began || o->now_ms() - session_began < SH_SESSION_WAIT_MS)) {
                        if (!session_began) {
                            session_began = o->now_ms();
                            o->event("launch-session-wait", error);
                        }
                        retry_at = o->now_ms() + SH_SESSION_RETRY_MS;
                        result_rejected = false;
                    }
                    /* A game can start before this callback is decoded. Keep
                     * serving it until exit even if a result is rejected.
                     */
                }
            }
            api->free_callback(pipe);
            if (!valid) { result = SH_CALLBACK_INVALID; goto done; }
        }
        bool running = ((running_fn)(*(void ***)client_user)[67])(client_user, &gameid);
        if (running && !seen_running) {
            o->event("launch-game-running", 1);
            seen_running = true;
            retry_at = 0;
        }
        if (running) stopped_at = 0;
        else if (seen_running) {
            if (!stopped_at) stopped_at = o->now_ms();
            if (o->now_ms() - stopped_at >= 3000 && keep_alive_running()) {
                /* madeira-bcd: MADEIRA_DOCK_KEEP_ALIVE -- a named helper (a
                 * self-updating launcher) still runs: hold the session. */
                static bool kept;
                if (!kept) { kept = true; o->event("launch-keep-alive", 1); }
                stopped_at = o->now_ms();
            }
            if (o->now_ms() - stopped_at >= 3000) {
                o->event("launch-game-ended", 1);
                result = result_received && !result_rejected ? 0 : 46;
                break;
            }
        }
        sh_friends_poll(&friends, running);
        if (retry_at && !seen_running && o->now_ms() >= retry_at) {
            retry_at = 0;
            call = ((launch_fn)(*(void ***)manager)[2])(manager, &gameid, launch_option, 0, user_args);
            ++retries;
            if (retries <= 3 || retries % 60 == 0) o->event("launch-update-retry", (int32_t)retries);
            if (!call) { result = 43; goto done; }
            begin = o->now_ms();
        }
        if (retry_at) { o->sleep_ms(dock_sleep_ms(o, begin)); continue; }
        if (!seen_running && result_rejected && o->now_ms() - begin > 5000) {
            if (config_began) o->event("launch-config-gave-up", (int32_t)retries);
            if (session_began) o->event("launch-session-gave-up", (int32_t)retries);
            result = wait_began ? 48 : 45;
            break;
        }
        if (!seen_running && o->now_ms() - begin > 90000) break;
        o->sleep_ms(dock_sleep_ms(o, begin));
    }
done:
    SetConsoleCtrlHandler(on_control, FALSE);
    view_mirror_restore(&dock_view);   /* madeira-bcd: steam-views-v1: before the 64-bit restore below (the same key without Wow6432Node) */
    if (friends_started) sh_friends_end(&friends);
    bool restored = true;
    /* Another Steam process may have claimed registration while this host was
     * alive. Never restore account metadata over a different current PID.
     */
    if (values[0].changed) {
        DWORD current = 0, bytes = sizeof(current), type = 0;
        if (RegQueryValueExW(active, L"pid", NULL, &type, (BYTE *)&current, &bytes) != ERROR_SUCCESS ||
            type != REG_DWORD || current != GetCurrentProcessId()) restored = false;
    }
    if (restored)
        for (int i = 2; i >= 0; --i) if (!restore(&values[i])) restored = false;
    if (dock_reassert_on) o->event("launch-discovery-reasserted", dock_reasserted);
    o->event("launch-discovery-restored", restored);
    if (machine) RegCloseKey(machine);
    if (active) RegCloseKey(active);
    if (!restored) result = 47;
    o->event("launch-host-result", result);
    return result;
}
#else
int sh_launch(HMODULE module, void *engine, void *client_user,
              const struct sh_api *api, const struct sh_observer *o,
              int32_t pipe, int32_t user, uint64_t steamid, uint32_t appid,
              const struct dock_client_layout *layout)
{
    (void)module; (void)engine; (void)client_user; (void)api; (void)o;
    (void)pipe; (void)user; (void)steamid; (void)appid; (void)layout;
    return 40;
}
#endif
