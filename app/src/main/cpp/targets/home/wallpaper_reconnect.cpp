/* SPDX-License-Identifier: AGPL-3.0-or-later */
/*
 * Ported from KeiHome wallpaper_reconnect_{profile,hooks}.cpp (Apache-2.0),
 * re-based onto HyperCeiler's own launcher native runtime: images come from
 * dl_iterate_phdr with /proc/self/maps verification, hooks go through the
 * LSPosed native entries handed to us by hyperceiler_home.cpp, and every
 * resolution step still fails closed (no partial hooks, no silent patch).
 */
#include "wallpaper_reconnect.h"

#include <android/log.h>
#include <link.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <atomic>

namespace wallpaper_reconnect {
namespace {

constexpr char kLogTag[] = "HyperCeilerWallpaper";
constexpr char kTargetLibrary[] = "libapp_launcher.so";
constexpr size_t kMaxImageSpan = 128u * 1024u * 1024u;

constexpr char kStrServiceNotBound[] = "Service is not bound";
constexpr char kStrInterfaceDesc[] = "com.miui.miwallpaper.IMiuiWallpaperManagerService";
constexpr char kStrTriggeringReconnect[] = "MiuiWallpaperManager: Triggering reconnect, reason=";
constexpr char kStrBindingService[] = "MiuiWallpaperManager: Binding service, reason=";
constexpr char kStrReconnectFailed[] = "MiuiWallpaperManager: Reconnect failed: ";

constexpr size_t kMaxAdrpLookahead = 4u;
constexpr size_t kBindPrologueBack = 0x140u;
constexpr size_t kTriggerPrologueBack = 0x180u;
constexpr size_t kGetServicePrologueBack = 0x280u;
constexpr size_t kMaxFieldOffset = 0x400u;

constexpr char kReconnectPrefix[] = "reconnect";
constexpr size_t kReconnectPrefixLen = sizeof(kReconnectPrefix) - 1u;
constexpr char kLazyReason[] = "reconnect_lazy";
constexpr size_t kLazyReasonLen = sizeof(kLazyReason) - 1u;

struct ServiceResult {
    void *data;
    void *error;
};

using DoBindServiceFn = void *(*)(void **, void **, const char *, size_t);
using TriggerReconnectFn = void (*)(void **, const char *, size_t);
using GetServiceFn = void (*)(ServiceResult *, void *);
using DropErrorFn = void (*)(void *);

std::atomic<unsigned> g_installed{0u};
Profile g_profile{};
Config g_config{};
std::atomic<int64_t> g_last_lazy_trigger_ms{0};
DoBindServiceFn g_orig_do_bind = nullptr;
GetServiceFn g_orig_get_service = nullptr;
thread_local bool g_in_get_service_recovery = false;

bool Fail(const char **rejection, const char *why) {
    if (rejection != nullptr) *rejection = why;
    return false;
}

bool Contains(const Image &im, size_t offset, size_t length, bool executable = false) {
    if (im.base == nullptr || offset > im.size || length > im.size - offset) return false;
    for (size_t i = 0u; i < im.segment_count; ++i) {
        const Segment &s = im.segments[i];
        if ((!executable || s.executable) && offset >= s.begin && offset <= s.end &&
                length <= s.end - offset) {
            return true;
        }
    }
    return false;
}

bool Executable(const Image &im, size_t offset, size_t length) {
    return Contains(im, offset, length, true);
}

uint32_t Word(const Image &im, size_t offset) {
    uint32_t value = 0u;
    memcpy(&value, im.base + offset, sizeof(value));
    return value;
}

bool FindUniqueString(const Image &im, const char *needle, size_t needle_len,
                      size_t *out_offset) {
    if (im.base == nullptr || needle_len == 0u || out_offset == nullptr) return false;
    size_t found = 0u;
    size_t count = 0u;
    for (size_t i = 0u; i < im.segment_count; ++i) {
        const Segment &s = im.segments[i];
        if (s.executable || s.end <= s.begin || s.end > im.size) continue;
        const size_t seg_len = s.end - s.begin;
        if (seg_len < needle_len) continue;
        const uint8_t *seg = im.base + s.begin;
        size_t pos = 0u;
        while (pos <= seg_len - needle_len) {
            const void *match = memchr(seg + pos, needle[0], seg_len - needle_len - pos + 1u);
            if (match == nullptr) break;
            const size_t rel = static_cast<const uint8_t *>(match) - seg;
            if (memcmp(seg + rel, needle, needle_len) == 0) {
                found = s.begin + rel;
                ++count;
                if (count > 1u) return false;
            }
            pos = rel + 1u;
        }
    }
    if (count != 1u) return false;
    *out_offset = found;
    return true;
}

struct AdrpRefTracker {
    size_t target;
    bool allow_prev_byte;
    size_t first_pc;
    size_t count;

    bool Matches(size_t addr) const {
        return addr == target || (allow_prev_byte && target > 0u && addr == target - 1u);
    }

    void Record(size_t pc) {
        if (count == 0u) first_pc = pc;
        ++count;
    }
};

struct IfaceRefList {
    size_t target;
    size_t pcs[8];
    size_t count;

    void Record(size_t pc) {
        if (count < 8u) pcs[count] = pc;
        ++count;
    }
};

void ScanAdrpAddRefs(const Image &im, AdrpRefTracker *trackers, size_t tracker_count,
                     IfaceRefList *iface_refs) {
    for (size_t i = 0u; i < im.segment_count; ++i) {
        const Segment &s = im.segments[i];
        if (!s.executable || s.end <= s.begin || s.end > im.size) continue;
        const size_t begin = (s.begin + 3u) & ~size_t{3u};
        const size_t end = s.end & ~size_t{3u};
        if (end < begin + 8u) continue;
        for (size_t pc = begin; pc + 8u <= end; pc += 4u) {
            const uint32_t w0 = Word(im, pc);
            if ((w0 & 0x9f000000u) != 0x90000000u) continue;  // ADRP Xd, #imm
            const uint32_t rd = w0 & 0x1fu;
            const uint32_t encoded = (((w0 >> 5) & 0x7ffffu) << 2) | ((w0 >> 29) & 3u);
            const int64_t pages = (encoded & 0x100000u) != 0u
                ? static_cast<int64_t>(encoded) - 0x200000
                : static_cast<int64_t>(encoded);
            const int64_t page = static_cast<int64_t>(pc & ~size_t{0xfffu}) + pages * int64_t{4096};
            if (page < 0) continue;
            for (size_t step = 1u; step <= kMaxAdrpLookahead && pc + step * 4u + 4u <= end; ++step) {
                const uint32_t w1 = Word(im, pc + step * 4u);
                if ((w1 & 0xffc00000u) == 0x91000000u && ((w1 >> 5) & 0x1fu) == rd) {
                    const size_t addr = static_cast<size_t>(page) + ((w1 >> 10) & 0xfffu);
                    for (size_t t = 0u; t < tracker_count; ++t) {
                        if (trackers[t].Matches(addr)) trackers[t].Record(pc);
                    }
                    if (iface_refs != nullptr && addr == iface_refs->target) iface_refs->Record(pc);
                    break;
                }
            }
        }
    }
}

size_t FindFunctionPrologue(const Image &im, size_t ref_pc, size_t max_back) {
    if (ref_pc < 8u) return 0u;
    const size_t limit = ref_pc > max_back ? ref_pc - max_back : 0u;
    for (size_t pc = ref_pc - 4u; pc >= limit; pc -= 4u) {
        if (!Executable(im, pc, 8u)) break;
        const uint32_t w0 = Word(im, pc);
        const uint32_t w1 = Word(im, pc + 4u);
        if ((w0 & 0xffc003ffu) == 0xd10003ffu && (w1 & 0xffc07fffu) == 0xa9007bfdu) return pc;
        if (pc < 4u) break;
    }
    return 0u;
}

bool ResolveBranchTarget(const Image &im, size_t pc, size_t *target) {
    if (!Executable(im, pc, 4u)) return false;
    const uint32_t w = Word(im, pc);
    if ((w >> 26) != 0x25u) return false;  // BL
    const int32_t delta = static_cast<int32_t>(w << 6) >> 4;
    const int64_t dest = static_cast<int64_t>(pc) + delta;
    if (dest < 0 || !Executable(im, static_cast<size_t>(dest), 4u)) return false;
    *target = static_cast<size_t>(dest);
    return true;
}

bool VerifyDoBindService(const Image &im, size_t entry, size_t *destroyed_off,
                         size_t *service_mutex_off, size_t *is_bound_rel) {
    if (!Executable(im, entry, 0x120u)) return false;
    uint32_t arc_reg = 32u;
    bool has_destroyed = false;
    bool has_svc_mutex = false;
    bool has_is_bound = false;
    for (size_t pc = entry; pc + 8u <= entry + 0x120u; pc += 4u) {
        const uint32_t w = Word(im, pc);
        if (arc_reg == 32u) {
            if (pc >= entry + 0x30u) return false;
            if ((w & 0xffffffe0u) == 0xf9400000u) arc_reg = w & 0x1fu;  // ldr xR, [x0]
            continue;
        }
        if (!has_destroyed && (w & 0xffc003e0u) == (0x91000000u | (arc_reg << 5))) {
            const uint32_t rd = w & 0x1fu;
            const uint32_t wn = Word(im, pc + 4u);
            if (wn == (0x08dffc00u | (rd << 5) | rd)) {  // ldarb wD, [xD]
                *destroyed_off = (w >> 10) & 0xfffu;
                has_destroyed = true;
            }
        }
        if (!has_svc_mutex && (w & 0xffc003ffu) == (0x91000001u | (arc_reg << 5)) &&
                (Word(im, pc + 4u) >> 26) == 0x25u) {
            *service_mutex_off = (w >> 10) & 0xfffu;
            has_svc_mutex = true;
        }
        if (!has_is_bound && (w & 0xffc0001fu) == 0x3900001fu) {
            *is_bound_rel = (w >> 10) & 0xfffu;
            has_is_bound = true;
        }
    }
    return has_destroyed && has_svc_mutex && has_is_bound &&
           *destroyed_off < kMaxFieldOffset && *service_mutex_off < kMaxFieldOffset &&
           *is_bound_rel > 0u && *is_bound_rel < 0x40u;
}

bool VerifyTriggerReconnect(const Image &im, size_t entry, size_t expected_destroyed_off,
                            size_t *is_reconnecting_off) {
    if (!Executable(im, entry, 0x200u)) return false;
    uint32_t arc_reg = 32u;
    bool has_reconnecting = false;
    bool has_destroyed = false;
    for (size_t pc = entry; pc + 12u <= entry + 0x200u; pc += 4u) {
        const uint32_t w = Word(im, pc);
        if (arc_reg == 32u) {
            if (pc >= entry + 0x30u) return false;
            if ((w & 0xffffffe0u) == 0xf9400000u) arc_reg = w & 0x1fu;
            continue;
        }
        if (!has_reconnecting && (w & 0xffc003e0u) == (0x91000000u | (arc_reg << 5))) {
            const uint32_t rd = w & 0x1fu;
            const uint32_t wn = Word(im, pc + 4u);
            const uint32_t wn2 = Word(im, pc + 8u);
            if ((wn & 0xfffffbe0u) == (0x085ff800u | (rd << 5)) &&
                    (wn2 & 0xffe0fbe0u) == (0x0800f800u | (rd << 5))) {
                *is_reconnecting_off = (w >> 10) & 0xfffu;
                has_reconnecting = true;
            }
        }
        if (!has_destroyed && (w & 0xffc003e0u) == (0x91000000u | (arc_reg << 5))) {
            const uint32_t rd = w & 0x1fu;
            const uint32_t wn = Word(im, pc + 4u);
            if (wn == (0x08dffc00u | (rd << 5) | rd) &&
                    ((w >> 10) & 0xfffu) == expected_destroyed_off) {
                has_destroyed = true;
            }
        }
    }
    return has_reconnecting && has_destroyed && *is_reconnecting_off < kMaxFieldOffset;
}

bool VerifyGetService(const Image &im, size_t entry, size_t unbound_ref,
                      const IfaceRefList &iface_refs, size_t *inner_mutex_off) {
    if (!Executable(im, entry, 0x30u) || !Executable(im, unbound_ref, 0x30u)) return false;
    bool has_mov_x19 = false;
    bool has_inner_mutex = false;
    for (size_t pc = entry; pc + 4u <= entry + 0x30u; pc += 4u) {
        const uint32_t w = Word(im, pc);
        if (w == 0xaa0003f3u) has_mov_x19 = true;  // mov x19, x0 (sret pointer)
        if (!has_inner_mutex && (w & 0xffc003ffu) == 0x91000021u) {
            *inner_mutex_off = (w >> 10) & 0xfffu;
            has_inner_mutex = true;
        }
    }
    if (!has_mov_x19 || !has_inner_mutex) return false;

    bool has_iface_in_fn = false;
    const size_t iface_checked = iface_refs.count < 8u ? iface_refs.count : 8u;
    for (size_t i = 0u; i < iface_checked; ++i) {
        if (iface_refs.pcs[i] >= entry && iface_refs.pcs[i] < entry + 0x180u) {
            has_iface_in_fn = true;
            break;
        }
    }
    if (!has_iface_in_fn) return false;

    for (size_t pc = unbound_ref; pc + 4u <= unbound_ref + 0x30u; pc += 4u) {
        if ((Word(im, pc) & 0xffff83ffu) == 0xa900027fu) return true;  // stp xzr, xN, [x19]
    }
    return false;
}

bool VerifyAnyhowErrorDrop(const Image &im, size_t fail_ref, size_t do_bind_entry) {
    if (fail_ref < 0x60u || !Executable(im, fail_ref - 0x60u, 0xb0u)) return false;
    bool calls_do_bind = false;
    for (size_t pc = fail_ref - 0x60u; pc < fail_ref; pc += 4u) {
        size_t dest = 0u;
        if (ResolveBranchTarget(im, pc, &dest) && dest == do_bind_entry) {
            calls_do_bind = true;
            break;
        }
    }
    if (!calls_do_bind) return false;
    for (size_t pc = fail_ref; pc + 12u <= fail_ref + 0x50u; pc += 4u) {
        if (Word(im, pc) == 0xf9400008u && Word(im, pc + 4u) == 0xf9400108u &&
                Word(im, pc + 8u) == 0xd63f0100u) {
            return true;
        }
    }
    return false;
}

bool ResolveProfile(const Image &image, Profile *out, const char **rejection) {
    if (out == nullptr) return Fail(rejection, "null output");
    *out = Profile{};
    if (image.base == nullptr || image.segment_count == 0u || image.size < 64u) {
        return Fail(rejection, "invalid libapp_launcher image");
    }

    size_t s_unbound = 0u, s_iface = 0u, s_trig = 0u, s_bind = 0u, s_fail = 0u;
    if (!FindUniqueString(image, kStrServiceNotBound, sizeof(kStrServiceNotBound) - 1u, &s_unbound) ||
            !FindUniqueString(image, kStrInterfaceDesc, sizeof(kStrInterfaceDesc) - 1u, &s_iface) ||
            !FindUniqueString(image, kStrTriggeringReconnect, sizeof(kStrTriggeringReconnect) - 1u, &s_trig) ||
            !FindUniqueString(image, kStrBindingService, sizeof(kStrBindingService) - 1u, &s_bind) ||
            !FindUniqueString(image, kStrReconnectFailed, sizeof(kStrReconnectFailed) - 1u, &s_fail)) {
        return Fail(rejection, "missing or duplicate mi_wallpaper_manager strings");
    }

    AdrpRefTracker trackers[4] = {
        {s_bind, true, 0u, 0u},
        {s_trig, true, 0u, 0u},
        {s_unbound, false, 0u, 0u},
        {s_fail, true, 0u, 0u},
    };
    IfaceRefList iface_refs{s_iface, {}, 0u};
    ScanAdrpAddRefs(image, trackers, 4u, &iface_refs);

    if (trackers[0].count != 1u || trackers[1].count != 1u || trackers[2].count != 1u ||
            trackers[3].count != 1u) {
        return Fail(rejection, "ambiguous or missing mi_wallpaper_manager code refs");
    }

    const size_t bind_entry = FindFunctionPrologue(image, trackers[0].first_pc, kBindPrologueBack);
    const size_t trig_entry = FindFunctionPrologue(image, trackers[1].first_pc, kTriggerPrologueBack);
    const size_t gs_entry = FindFunctionPrologue(image, trackers[2].first_pc, kGetServicePrologueBack);
    if (bind_entry == 0u || trig_entry == 0u || gs_entry == 0u || bind_entry == trig_entry ||
            bind_entry == gs_entry || trig_entry == gs_entry) {
        return Fail(rejection, "mi_wallpaper_manager prologue mismatch");
    }

    size_t destroyed_off = 0u, service_mutex_off = 0u, is_bound_rel = 0u;
    if (!VerifyDoBindService(image, bind_entry, &destroyed_off, &service_mutex_off, &is_bound_rel)) {
        return Fail(rejection, "do_bind_service ABI mismatch");
    }

    size_t is_reconnecting_off = 0u;
    if (!VerifyTriggerReconnect(image, trig_entry, destroyed_off, &is_reconnecting_off)) {
        return Fail(rejection, "trigger_reconnect ABI mismatch");
    }

    size_t inner_mutex_off = 0u;
    if (!VerifyGetService(image, gs_entry, trackers[2].first_pc, iface_refs, &inner_mutex_off)) {
        return Fail(rejection, "get_service ABI mismatch");
    }

    if (service_mutex_off <= inner_mutex_off ||
            service_mutex_off - inner_mutex_off != 2u * sizeof(uintptr_t)) {
        return Fail(rejection, "ArcInner header size mismatch");
    }

    if (!VerifyAnyhowErrorDrop(image, trackers[3].first_pc, bind_entry)) {
        return Fail(rejection, "anyhow::Error drop ABI mismatch");
    }

    const uintptr_t base = reinterpret_cast<uintptr_t>(image.base);
    out->do_bind_service = base + bind_entry;
    out->trigger_reconnect = base + trig_entry;
    out->get_service = base + gs_entry;
    out->arc_header_size = service_mutex_off - inner_mutex_off;
    out->destroyed_offset = destroyed_off;
    out->is_reconnecting_offset = is_reconnecting_off;
    out->is_bound_offset = service_mutex_off + is_bound_rel;
    return true;
}

/* ---- runtime helpers ---- */

bool IsReconnectReason(const char *reason, size_t reason_len) {
    return reason != nullptr && reason_len >= kReconnectPrefixLen &&
           memcmp(reason, kReconnectPrefix, kReconnectPrefixLen) == 0;
}

void SleepMs(uint32_t ms) {
    struct timespec req{};
    req.tv_sec = static_cast<time_t>(ms / 1000u);
    req.tv_nsec = static_cast<long>((ms % 1000u) * 1000000u);
    nanosleep(&req, nullptr);
}

int64_t NowMonotonicMs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

bool IsUiThread() {
    char name[16]{};
    if (pthread_getname_np(pthread_self(), name, sizeof(name)) != 0) return false;
    const size_t n = strlen(name);
    return n > 3u && strcmp(name + n - 3u, ".ui") == 0;
}

void DropAnyhowError(void *err) {
    if (err == nullptr) return;
    auto **vtable = *reinterpret_cast<DropErrorFn **>(err);
    if (vtable == nullptr || vtable[0] == nullptr) return;
    vtable[0](err);
}

bool LoadFlagAt(const void *arc_inner, size_t offset) {
    const auto *byte = static_cast<const uint8_t *>(arc_inner) + offset;
    return __atomic_load_n(byte, __ATOMIC_ACQUIRE) != 0u;
}

bool IsDestroyed(const void *arc_inner) { return LoadFlagAt(arc_inner, g_profile.destroyed_offset); }
bool IsReconnecting(const void *arc_inner) {
    return LoadFlagAt(arc_inner, g_profile.is_reconnecting_offset);
}
bool IsBound(const void *arc_inner) { return LoadFlagAt(arc_inner, g_profile.is_bound_offset); }

void LogEvent(const char *event, size_t arg) {
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "event=%s arg=%zu", event, arg);
}

bool SleepCancellable(const void *arc_inner, uint32_t total_ms, uint32_t slice_ms) {
    const uint32_t step = slice_ms > 0u ? slice_ms : 250u;
    uint32_t remaining = total_ms;
    while (remaining > 0u) {
        if (IsDestroyed(arc_inner)) return false;
        const uint32_t chunk = remaining < step ? remaining : step;
        SleepMs(chunk);
        remaining -= chunk;
    }
    return !IsDestroyed(arc_inner);
}

void *DoBindWithRetry(void **arc_ref, void **runtime_ref, const char *reason, size_t reason_len) {
    void *err = g_orig_do_bind(arc_ref, runtime_ref, reason, reason_len);
    if (err == nullptr || arc_ref == nullptr || *arc_ref == nullptr ||
            !IsReconnectReason(reason, reason_len)) {
        return err;
    }

    const void *arc_inner = *arc_ref;
    size_t steps = g_config.backoff_steps;
    if (steps > 6u) steps = 6u;
    for (size_t i = 0u; i < steps; ++i) {
        if (!SleepCancellable(arc_inner, g_config.backoff_ms[i], g_config.sleep_slice_ms)) {
            LogEvent("retry_cancelled", i + 1u);
            return err;
        }
        DropAnyhowError(err);
        err = g_orig_do_bind(arc_ref, runtime_ref, reason, reason_len);
        if (err == nullptr) {
            LogEvent("retry_succeeded", i + 1u);
            return nullptr;
        }
    }
    LogEvent("retry_exhausted", steps);
    return err;
}

void GetServiceWithRecovery(ServiceResult *out, void *inner) {
    g_orig_get_service(out, inner);
    if (out == nullptr || out->data != nullptr || inner == nullptr || g_in_get_service_recovery) return;

    const uintptr_t inner_addr = reinterpret_cast<uintptr_t>(inner);
    if (inner_addr <= g_profile.arc_header_size) return;
    void *arc_inner = reinterpret_cast<void *>(inner_addr - g_profile.arc_header_size);

    // Only recover a genuine "Service is not bound" state; never touch poisoned
    // mutexes, destroyed managers, or association errors on a bound service.
    if (IsDestroyed(arc_inner) || IsBound(arc_inner)) return;

    g_in_get_service_recovery = true;

    if (!IsReconnecting(arc_inner)) {
        const int64_t now = NowMonotonicMs();
        int64_t prev = g_last_lazy_trigger_ms.load(std::memory_order_acquire);
        if (prev == 0 || now - prev >= static_cast<int64_t>(g_config.lazy_throttle_ms)) {
            if (g_last_lazy_trigger_ms.compare_exchange_strong(prev, now,
                    std::memory_order_acq_rel, std::memory_order_acquire)) {
                void *arc_ptr = arc_inner;
                LogEvent("lazy_trigger", 0u);
                reinterpret_cast<TriggerReconnectFn>(g_profile.trigger_reconnect)(
                    &arc_ptr, kLazyReason, kLazyReasonLen);
            }
        }
    }

    // Worker threads (app-frb-pool / provider binder) wait briefly so a running
    // MiuiWallPaperControllerService can finish reconnecting inline instead of
    // throwing "Service is not bound" into Droiddesk's wallpaper controller.
    if (!IsUiThread() && g_config.inline_wait_ms > 0u) {
        const uint32_t poll = g_config.inline_poll_ms > 0u ? g_config.inline_poll_ms : 15u;
        uint32_t waited = 0u;
        while (waited < g_config.inline_wait_ms) {
            if (IsDestroyed(arc_inner)) break;
            if (IsBound(arc_inner)) {
                void *stale_err = out->error;
                ServiceResult retry{nullptr, nullptr};
                g_orig_get_service(&retry, inner);
                if (retry.data != nullptr) {
                    if (stale_err != nullptr) DropAnyhowError(stale_err);
                    *out = retry;
                    LogEvent("inline_recovered", waited);
                    break;
                }
                if (retry.error != nullptr) DropAnyhowError(retry.error);
                break;
            }
            const uint32_t left = g_config.inline_wait_ms - waited;
            const uint32_t chunk = left < poll ? left : poll;
            SleepMs(chunk);
            waited += chunk;
        }
    }

    g_in_get_service_recovery = false;
}

void *HookedDoBindService(void **arc_ref, void **runtime_ref, const char *reason, size_t reason_len) {
    if (g_orig_do_bind == nullptr) return nullptr;
    return DoBindWithRetry(arc_ref, runtime_ref, reason, reason_len);
}

void HookedGetService(ServiceResult *out, void *inner) {
    if (g_orig_get_service == nullptr) {
        if (out != nullptr) {
            out->data = nullptr;
            out->error = nullptr;
        }
        return;
    }
    GetServiceWithRecovery(out, inner);
}

/* ---- image discovery ---- */

struct MappedRange {
    uintptr_t begin;
    uintptr_t end;
    uintptr_t cursor;
    bool executable;
};

struct LauncherImage {
    Image image{};
    MappedRange mapped[kMaxSegments]{};
    size_t matches = 0u;
    bool overflow = false;
};

int FindLauncherImage(dl_phdr_info *info, size_t, void *opaque) {
    const char *path = info->dlpi_name;
    const char *slash = path != nullptr ? strrchr(path, '/') : nullptr;
    const char *base_name = slash != nullptr ? slash + 1 : path;
    if (base_name == nullptr || strcmp(base_name, kTargetLibrary) != 0) return 0;

    auto &out = *static_cast<LauncherImage *>(opaque);
    ++out.matches;
    if (out.matches != 1u) return 0;

    const uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);
    out.image.base = reinterpret_cast<const uint8_t *>(base);
    for (size_t i = 0u; i < info->dlpi_phnum; ++i) {
        const auto &p = info->dlpi_phdr[i];
        if (p.p_type != PT_LOAD || (p.p_flags & PF_R) == 0u || p.p_memsz == 0u) continue;
        if (out.image.segment_count == kMaxSegments || p.p_vaddr > kMaxImageSpan ||
                p.p_memsz > kMaxImageSpan - p.p_vaddr || p.p_vaddr > UINTPTR_MAX - base ||
                p.p_memsz > UINTPTR_MAX - (base + p.p_vaddr)) {
            out.overflow = true;
            return 1;
        }
        const size_t end = static_cast<size_t>(p.p_vaddr + p.p_memsz);
        const bool exec = (p.p_flags & PF_X) != 0u;
        const size_t idx = out.image.segment_count++;
        out.image.segments[idx] = {static_cast<size_t>(p.p_vaddr), end, exec};
        out.mapped[idx] = {base + p.p_vaddr, base + end, base + p.p_vaddr, exec};
        if (end > out.image.size) out.image.size = end;
    }
    return 0;
}

bool VerifySegmentsMapped(MappedRange *segments, size_t count) {
    if (count == 0u) return false;
    FILE *maps = fopen("/proc/self/maps", "re");
    if (maps == nullptr) return false;
    char line[768];
    while (fgets(line, sizeof(line), maps) != nullptr) {
        if (strchr(line, '\n') == nullptr) {
            int ch;
            while ((ch = fgetc(maps)) != '\n' && ch != EOF) {}
        }
        unsigned long long begin = 0u;
        unsigned long long finish = 0u;
        char perms[5]{};
        if (sscanf(line, "%llx-%llx %4s", &begin, &finish, perms) != 3) continue;
        const bool readable = perms[0] == 'r';
        const bool executable = perms[2] == 'x';
        bool all_done = true;
        for (size_t i = 0u; i < count; ++i) {
            MappedRange &seg = segments[i];
            if (seg.cursor >= seg.end) continue;
            if (finish > seg.cursor && begin <= seg.cursor) {
                if (readable && (!seg.executable || executable)) {
                    seg.cursor = finish < seg.end ? static_cast<uintptr_t>(finish) : seg.end;
                }
            }
            if (seg.cursor < seg.end) all_done = false;
        }
        if (all_done) break;
    }
    fclose(maps);
    for (size_t i = 0u; i < count; ++i) {
        if (segments[i].cursor != segments[i].end) return false;
    }
    return true;
}

}  // namespace

bool Resolve(const Image &image, Profile *out, const char **rejection) {
    return ResolveProfile(image, out, rejection);
}

void Start(int (*hook_func)(void *, void *, void **), int (*unhook_func)(void *)) {
    unsigned expected = 0u;
    if (!g_installed.compare_exchange_strong(expected, 1u, std::memory_order_acq_rel,
                                             std::memory_order_acquire)) {
        return;
    }
    if (hook_func == nullptr || unhook_func == nullptr) {
        g_installed.store(3u, std::memory_order_release);
        return;
    }

    LauncherImage loaded{};
    dl_iterate_phdr(FindLauncherImage, &loaded);
    if (loaded.matches == 0u) {
        // Not mapped yet; on_library_loaded retries when the library arrives.
        g_installed.store(0u, std::memory_order_release);
        return;
    }

    const char *why = "missing or duplicate libapp_launcher.so";
    Profile resolved{};
    if (loaded.matches != 1u || loaded.overflow ||
            !VerifySegmentsMapped(loaded.mapped, loaded.image.segment_count) ||
            !ResolveProfile(loaded.image, &resolved, &why)) {
        g_installed.store(3u, std::memory_order_release);
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "wallpaper reconnect disabled: %s", why);
        return;
    }

    g_profile = resolved;
    g_config = Config{};
    g_config.backoff_steps = 6u;

    if (hook_func(reinterpret_cast<void *>(resolved.do_bind_service),
                  reinterpret_cast<void *>(HookedDoBindService),
                  reinterpret_cast<void **>(&g_orig_do_bind)) != 0) {
        g_orig_do_bind = nullptr;
        g_installed.store(3u, std::memory_order_release);
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "do_bind_service hook failed");
        return;
    }

    if (hook_func(reinterpret_cast<void *>(resolved.get_service),
                  reinterpret_cast<void *>(HookedGetService),
                  reinterpret_cast<void **>(&g_orig_get_service)) != 0) {
        unhook_func(reinterpret_cast<void *>(resolved.do_bind_service));
        g_orig_do_bind = nullptr;
        g_orig_get_service = nullptr;
        g_installed.store(3u, std::memory_order_release);
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "get_service hook failed; rolled back");
        return;
    }

    g_installed.store(2u, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "wallpaper reconnect installed: bind=%p trig=%p get=%p "
                        "hdr=0x%zx dest=0x%zx reconn=0x%zx bound=0x%zx",
                        reinterpret_cast<void *>(resolved.do_bind_service),
                        reinterpret_cast<void *>(resolved.trigger_reconnect),
                        reinterpret_cast<void *>(resolved.get_service),
                        resolved.arc_header_size, resolved.destroyed_offset,
                        resolved.is_reconnecting_offset, resolved.is_bound_offset);
}

uint32_t State() { return g_installed.load(std::memory_order_acquire); }

}  // namespace wallpaper_reconnect
