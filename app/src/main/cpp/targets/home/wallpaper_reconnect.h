/* SPDX-License-Identifier: AGPL-3.0-or-later */
/*
 * Wallpaper service self-healing for HyperOS 4 launcher.
 *
 * HyperOS 4 moved the desktop wallpaper client into the launcher's Rust module
 * (`mi_wallpaper_manager`, shipped inside libapp_launcher.so). When the binder
 * binding drops, `do_bind_service("...")` returns an anyhow::Error and every
 * later `get_service()` reports "Service is not bound", so the desktop keeps a
 * black / missing wallpaper until the launcher restarts.
 *
 * The fix has to live at that Rust boundary: remember the failing bind and
 * retry it with bounded backoff, and (for worker threads only) give an
 * in-flight reconnect a short chance to finish instead of throwing into Dart.
 * There is no Java-level seam for this, so everything is done here.
 *
 * Resolution is symbol-free and verification-first: unique strings from the
 * Rust module locate the two functions, then the ABI (Arc inner header size,
 * destroyed / is_reconnecting / is_bound field offsets) is re-derived from the
 * instruction stream and rejected unless every check passes. Anything
 * unexpected leaves the launcher untouched.
 *
 * The pattern-recognition approach is derived from KeiHome
 * (app/src/main/cpp/wallpaper_reconnect_profile.cpp, Apache-2.0); see
 * nativehook/THIRD_PARTY_NOTICES.md.
 */
#pragma once

#include <cstddef>
#include <cstdint>

namespace wallpaper_reconnect {

constexpr size_t kMaxSegments = 16;

struct Segment {
    size_t begin = 0;
    size_t end = 0;
    bool executable = false;
};

/** Virtual-address view of libapp_launcher.so: segments[].begin is an RVA. */
struct Image {
    const uint8_t *base = nullptr;
    size_t size = 0;
    Segment segments[kMaxSegments]{};
    size_t segment_count = 0;
};

struct Profile {
    uintptr_t do_bind_service = 0;
    uintptr_t trigger_reconnect = 0;
    uintptr_t get_service = 0;
    size_t arc_header_size = 0;
    size_t destroyed_offset = 0;
    size_t is_reconnecting_offset = 0;
    size_t is_bound_offset = 0;
};

/** Resolves the mi_wallpaper_manager entry points; never installs anything. */
bool Resolve(const Image &image, Profile *out, const char **rejection);

struct Config {
    uint32_t backoff_ms[6] = {2000u, 4000u, 8000u, 15000u, 20000u, 30000u};
    size_t backoff_steps = 6u;
    uint32_t sleep_slice_ms = 250u;
    uint32_t inline_wait_ms = 3000u;
    uint32_t inline_poll_ms = 15u;
    uint32_t lazy_throttle_ms = 15u;
};

/**
 * Installs the two hooks on the launcher's libapp_launcher.so image. Safe to
 * call repeatedly; installs at most once per process and only while the
 * launcher is the current process.
 */
void Start(int (*hook_func)(void *, void *, void **),
           int (*unhook_func)(void *));

/** Bit 0 = resolved, bit 1 = hooks installed, bit 2 = refused/failed. */
uint32_t State();

}  // namespace wallpaper_reconnect
