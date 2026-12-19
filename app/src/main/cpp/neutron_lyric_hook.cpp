#include <algorithm>
#include <android/log.h>
#include <atomic>
#include <string_view>
#include <cctype>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <deque>
#include <dirent.h>
#include <dlfcn.h>
#include <functional>
#include <jni.h>
#include <link.h>
#include <memory>
#include <mutex>
#include <pthread.h>
#include <random>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#define TAG "NeutronLyricHookNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

JavaVM* g_jvm = nullptr;
jclass g_hook_entry_cls = nullptr;
jmethodID g_on_lyrics_state_mid = nullptr;
jmethodID g_on_scan_progress_mid = nullptr;
jmethodID g_on_meta_progress_mid = nullptr;
std::atomic<bool> g_installed{false};
std::atomic<bool> g_perf_hooks_ready{false};
std::atomic<void*> g_active_widget{nullptr};

using CtorFn = void (*)(void*, void*, void*);
using DtorFn = void (*)(void*);
using LyricsBtnFn = void (*)(int, void*);

CtorFn g_orig_ctor = nullptr;
DtorFn g_orig_dtor_base = nullptr;
DtorFn g_orig_dtor_del = nullptr;
LyricsBtnFn g_orig_lyrics_btn = nullptr;

uint8_t* g_tramp_page = nullptr;
size_t g_tramp_off = 0;

struct PhdrResult {
    uintptr_t base = 0;
};

int phdrCb(struct dl_phdr_info* info, size_t, void* data) {
    if (!info || !info->dlpi_name) return 0;
    if (strstr(info->dlpi_name, "libneutronmp.so") != nullptr) {
        static_cast<PhdrResult*>(data)->base = static_cast<uintptr_t>(info->dlpi_addr);
        return 1;
    }
    return 0;
}

template <typename... Args>
void notifyJava(jmethodID method, Args... args) {
    if (!g_jvm || !g_hook_entry_cls || !method) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
        attached = true;
    } else if (res != JNI_OK || !env) {
        return;
    }
    env->CallStaticVoidMethod(g_hook_entry_cls, method, args...);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (attached) {
        g_jvm->DetachCurrentThread();
    }
}

void notifyJavaLyricsState(bool open) {
    notifyJava(g_on_lyrics_state_mid, open ? JNI_TRUE : JNI_FALSE);
}

void hook_ctor(void* thiz, void* arg1, void* arg2) {
    if (g_orig_ctor) {
        g_orig_ctor(thiz, arg1, arg2);
    }
    g_active_widget.store(thiz, std::memory_order_release);
    LOGI("LyricsWidget opened: %p", thiz);
    notifyJavaLyricsState(true);
}

void hook_dtor_base(void* thiz) {
    if (g_orig_dtor_base) {
        g_orig_dtor_base(thiz);
    }
    void* expected = thiz;
    if (g_active_widget.compare_exchange_strong(expected, nullptr, std::memory_order_acq_rel)) {
        LOGI("LyricsWidget closed (base): %p", thiz);
        notifyJavaLyricsState(false);
    }
}

void hook_dtor_del(void* thiz) {
    if (g_orig_dtor_del) {
        g_orig_dtor_del(thiz);
    }
    void* expected = thiz;
    if (g_active_widget.compare_exchange_strong(expected, nullptr, std::memory_order_acq_rel)) {
        LOGI("LyricsWidget closed (del): %p", thiz);
        notifyJavaLyricsState(false);
    }
}

void hook_lyrics_btn(int mode, void* btn) {
    void* before_widget = g_active_widget.load(std::memory_order_acquire);
    if (mode == 1 && before_widget == nullptr) {
        // Track has no native Neutron lyrics: do not open Neutron's Settings dialog; open our Lyrics UI directly.
        LOGI("LyricsBtn bypassed Settings (no native lyrics): mode=%d", mode);
        notifyJavaLyricsState(true);
        return;
    }
    if (g_orig_lyrics_btn) {
        g_orig_lyrics_btn(mode, btn);
    }
    void* after_widget = g_active_widget.load(std::memory_order_acquire);
    LOGI("LyricsBtn invoked: mode=%d before=%p after=%p", mode, before_widget, after_widget);
    if (after_widget == nullptr && before_widget == nullptr) {
        notifyJavaLyricsState(true);
    }
}

bool installHook16(uintptr_t target, void* replacement, void** out_orig, uint32_t expected_prologue) {
    auto* code = reinterpret_cast<uint32_t*>(target);
    uint32_t first_insn = *code;
    if (first_insn != expected_prologue) {
        LOGE("Prologue mismatch at 0x%lx: got 0x%08x expected 0x%08x",
             static_cast<unsigned long>(target), first_insn, expected_prologue);
        return false;
    }

    if (!g_tramp_page) {
        void* p = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) {
            LOGE("mmap trampoline failed");
            return false;
        }
        g_tramp_page = static_cast<uint8_t*>(p);
        g_tramp_off = 0;
    } else {
        mprotect(g_tramp_page, 4096, PROT_READ | PROT_WRITE);
    }

    if (g_tramp_off + 32 > 4096) {
        mprotect(g_tramp_page, 4096, PROT_READ | PROT_EXEC);
        return false;
    }

    uint8_t* tramp = g_tramp_page + g_tramp_off;
    g_tramp_off += 32;

    // Copy original 4 instructions (16 bytes), then LDR X16, #8; BR X16; .quad target+16
    std::memcpy(tramp, reinterpret_cast<const void*>(target), 16);
    static constexpr uint32_t ldr_x16_8 = 0x58000050; // ldr x16, #8
    static constexpr uint32_t br_x16 = 0xd61f0200;    // br x16
    uint64_t jump_pair = (static_cast<uint64_t>(br_x16) << 32) | ldr_x16_8;
    std::memcpy(tramp + 16, &jump_pair, sizeof(jump_pair));
    uintptr_t resume_addr = target + 16;
    std::memcpy(tramp + 24, &resume_addr, sizeof(resume_addr));
    __builtin___clear_cache(reinterpret_cast<char*>(tramp), reinterpret_cast<char*>(tramp + 32));
    mprotect(g_tramp_page, 4096, PROT_READ | PROT_EXEC);

    long page_size = sysconf(_SC_PAGESIZE);
    uintptr_t page_start = target & ~(static_cast<uintptr_t>(page_size) - 1);
    uintptr_t page_end = (target + 16 + page_size - 1) & ~(static_cast<uintptr_t>(page_size) - 1);
    size_t len = static_cast<size_t>(page_end - page_start);
    if (mprotect(reinterpret_cast<void*>(page_start), len, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        LOGE("mprotect RWX failed at 0x%lx", static_cast<unsigned long>(target));
        return false;
    }

    *out_orig = tramp;
    std::atomic_thread_fence(std::memory_order_release);

    std::memcpy(reinterpret_cast<void*>(target), &jump_pair, sizeof(jump_pair));
    uintptr_t rep_addr = reinterpret_cast<uintptr_t>(replacement);
    std::memcpy(reinterpret_cast<void*>(target + 8), &rep_addr, sizeof(rep_addr));
    __builtin___clear_cache(reinterpret_cast<char*>(target), reinterpret_cast<char*>(target + 16));
    mprotect(reinterpret_cast<void*>(page_start), len, PROT_READ | PROT_EXEC);

    return true;
}

struct OffsetSet {
    const char* version_label;
    uintptr_t ctor;
    uintptr_t dtor_base;
    uintptr_t dtor_del;
    uintptr_t lyrics_btn;
    uintptr_t engine_ptr_off;
    uintptr_t active_plist_off;
    uintptr_t global_mutex_off;
    uintptr_t scan_source;
    uintptr_t run_source_scan;
    uintptr_t scan_worker_ptr_off;
    uintptr_t report_scan_counts;
    uintptr_t run_source_refresh;
};

static constexpr OffsetSet kKnownVersions[] = {
    {"2.30.1", 0x4bb508, 0x4c91f0, 0x4c9268, 0x4d38a0, 0x194bde0, 0x25c0, 0x194b700,
     0x3b5170, 0x3b5420, 0x194c408, 0x33bc50, 0x3b5c50},
    {"2.28.2", 0x4a4700, 0x4b13e8, 0x4b1460, 0x4bba98, 0x22a38f8, 0x25b0, 0x22a3210,
     0, 0, 0, 0, 0},
};

std::atomic<uintptr_t> g_lib_base{0};
const OffsetSet* g_matched_offsets = nullptr;

// Only accept a fresh result from the analysis worker, never a previous DSP
// value or a manual change made in Neutron's gain editor.
using SaveDspFn = bool (*)(void*, int64_t, float, float, bool);
SaveDspFn g_orig_save_dsp = nullptr;
std::mutex g_analysis_mutex;
int64_t g_analysis_guid = 0;
int g_analysis_mode = -1;
float g_analysis_result = 0;
// [gain or BPM, sample peak, reference LUFS, ...absolute-gated R128 energies]
std::vector<double> g_metrics;
using FinishFn = void (*)(uint8_t*, const uint8_t*);
FinishFn g_finish32 = nullptr;
FinishFn g_finish64 = nullptr;

struct ParallelMetricsSlot {
    int64_t guid = 0;
    int mode = -1;
    std::vector<double> metrics;
};
thread_local ParallelMetricsSlot* g_tls_metrics = nullptr;

void collectMetrics(const uint8_t* analyzer, int mode, std::vector<double>& metrics) {
    const auto base = g_lib_base.load(std::memory_order_acquire);
    if (!base) return;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + 0x194bde0);
    if (!engine) return;
    const float lo = *reinterpret_cast<const float*>(analyzer + 0x28);
    const float hi = *reinterpret_cast<const float*>(analyzer + 0x2c);
    metrics = {0, std::max(std::abs(lo), std::abs(hi)), *reinterpret_cast<float*>(engine + 0x990)};
    if (mode != 2) return;
    // Same non-histogram block list used by the player's integrated
    // loudness routine. An album needs one relative gate across all tracks.
    auto state = *reinterpret_cast<const uint8_t* const*>(analyzer + 0x48);
    if (!state || *reinterpret_cast<const int*>(state) != 5) return;
    auto data = *reinterpret_cast<const uint8_t* const*>(state + 0x10);
    if (!data || *reinterpret_cast<const int*>(data + 0x158)) return;
    struct Block { double energy; const Block* next; };
    auto block = *reinterpret_cast<const Block* const*>(data + 0x148);
    for (; block; block = block->next) {
        if (metrics.size() > 1000000 || !std::isfinite(block->energy) || block->energy <= 0) {
            metrics.resize(3);
            break;
        }
        metrics.push_back(block->energy);
    }
}

// Copy the float extrema and optional R128 blocks before host analyzer teardown.
void captureMetrics(const uint8_t* analyzer, const uint8_t* context) {
    auto job = *reinterpret_cast<const int64_t* const*>(context + 8);
    if (auto slot = g_tls_metrics) {
        if (job && *job == slot->guid && slot->mode > 0) collectMetrics(analyzer, slot->mode, slot->metrics);
        return;
    }
    if (!job) return;
    std::lock_guard<std::mutex> guard(g_analysis_mutex);
    if (!g_analysis_mode || !g_analysis_guid || *job != g_analysis_guid) return;
    collectMetrics(analyzer, g_analysis_mode, g_metrics);
}

void finish32(uint8_t* analyzer, const uint8_t* context) {
    g_finish32(analyzer, context);
    captureMetrics(analyzer, context);
}

void finish64(uint8_t* analyzer, const uint8_t* context) {
    g_finish64(analyzer, context);
    captureMetrics(analyzer, context);
}

bool hook_save_dsp(void* db, int64_t guid, float gain, float dc, bool r128) {
    const auto caller = reinterpret_cast<uintptr_t>(__builtin_return_address(0));
    const bool saved = g_orig_save_dsp(db, guid, gain, dc, r128);
    if (saved && caller == g_lib_base.load(std::memory_order_acquire) + 0x2c30e0) {
        std::lock_guard<std::mutex> lock(g_analysis_mutex);
        if (guid == g_analysis_guid && g_analysis_mode == (r128 ? 2 : 1)) g_analysis_result = gain;
    }
    return saved;
}

using SaveBpmFn = bool (*)(void*, int64_t, int);
SaveBpmFn g_orig_save_bpm = nullptr;

bool hook_save_bpm(void* db, int64_t guid, int bpm) {
    const auto caller = reinterpret_cast<uintptr_t>(__builtin_return_address(0));
    const bool saved = g_orig_save_bpm(db, guid, bpm);
    if (saved && caller == g_lib_base.load(std::memory_order_acquire) + 0x2c3160) {
        std::lock_guard<std::mutex> lock(g_analysis_mutex);
        if (guid == g_analysis_guid && g_analysis_mode == 0) g_analysis_result = static_cast<float>(bpm);
    }
    return saved;
}

bool supportsBpm(uintptr_t base, const OffsetSet* offsets);

// Playback gain switch: when off, report 0 dB so Neutron applies no gain.
std::atomic<bool> g_playback_gain_enabled asm("nlh_gain_enabled"){true};
#if defined(__aarch64__)
// The cached DSP path bypasses the resolver. Its next four instructions
// copy v8 to v0 and load the setter. Leave DC correction and the DB intact.
void* cachedGainTrampoline asm("nlh_cached_gain_trampoline") = nullptr;
static_assert(sizeof(g_playback_gain_enabled) == 1);
__attribute__((naked)) void hookCachedGain() {
    asm volatile(
        "adrp x16, nlh_gain_enabled\n"
        "add x16, x16, :lo12:nlh_gain_enabled\n"
        "ldarb w16, [x16]\n"
        "cbnz w16, 1f\n"
        "fmov s8, wzr\n"
        "1: adrp x16, nlh_cached_gain_trampoline\n"
        "ldr x16, [x16, :lo12:nlh_cached_gain_trampoline]\n"
        "br x16\n");
}
#endif
using ResolvePlaybackGainFn = float (*)(void*, void*, void*, void*);
ResolvePlaybackGainFn g_orig_resolve_playback_gain = nullptr;

float hook_resolve_playback_gain(void* engine, void* track, void* arg2, void* arg3) {
    if (!g_orig_resolve_playback_gain) return 0.0f;
    const float gain = g_orig_resolve_playback_gain(engine, track, arg2, arg3);
    const float output = g_playback_gain_enabled.load(std::memory_order_acquire) ? gain : 0.0f;
    LOGI("Playback gain: %.2f -> %.2f dB", gain, output);
    return output;
}

void installAnalysisObservers(uintptr_t base, const OffsetSet* offsets) {
    if (!supportsBpm(base, offsets)) return;
    static constexpr uint32_t bpmCode[] = {0xd10103ff, 0xf9000bf5, 0xa9024ff4, 0xa9037bfd};
    if (!std::memcmp(reinterpret_cast<const void*>(base + 0x1961c0), bpmCode, sizeof(bpmCode)) &&
        *reinterpret_cast<const uint32_t*>(base + 0x2c315c) == 0x97fb4c19) {
        installHook16(base + 0x1961c0, reinterpret_cast<void*>(hook_save_bpm),
                      reinterpret_cast<void**>(&g_orig_save_bpm), bpmCode[0]);
    }
    static constexpr struct { uintptr_t offset; uint32_t code[4]; } checks[] = {
        {0x301050, {0xf9541260, 0xb5000240, 0x321d13e0, 0x97f7d011}},
        {0x238374, {0x39663509, 0x7100013f, 0x1a9f07e5, 0x39663906}},
        {0x238390, {0xb90003ff, 0x320003e7, 0x2a1603e4, 0x94022677}},
        {0x1d1f40, {0xb40002e1, 0xf943bc09, 0xf943b80a, 0x9ac90828}},
        {0x2c30d0, {0x2d4487e0, 0x394083e2, 0xf9478500, 0x97fba159}},
        {0x1ab640, {0xd10183ff, 0x6d0223e9, 0xf9001bf5, 0xa9044ff4}},
        {0x2c4818, {0xf81d0ff5, 0xa9014ff4, 0xa9027bfd, 0x910083fd}},
        {0x2c4ce0, {0xf81d0ff5, 0xa9014ff4, 0xa9027bfd, 0x910083fd}},
        {0x2c4950, {0x1e624000, 0xbd499101, 0xb00090e8, 0x1e203820}},
        {0x1179dc0, {0xf940a58c, 0xb400020c, 0x4ea21c41, 0xaa1f03eb}},
    };
    for (const auto& check : checks) {
        if (std::memcmp(reinterpret_cast<const void*>(base + check.offset),
                        check.code, sizeof(check.code))) return;
    }
    if (!installHook16(base + 0x2c4818, reinterpret_cast<void*>(finish32),
                       reinterpret_cast<void**>(&g_finish32), 0xf81d0ff5) ||
        !installHook16(base + 0x2c4ce0, reinterpret_cast<void*>(finish64),
                       reinterpret_cast<void**>(&g_finish64), 0xf81d0ff5)) return;
    installHook16(base + 0x1ab640, reinterpret_cast<void*>(hook_save_dsp),
                  reinterpret_cast<void**>(&g_orig_save_dsp), 0xd10183ff);
    static constexpr uint32_t playbackGainCode[] = {0xa9bd57f6u, 0xa9014ff4u, 0xa9027bfdu, 0x910083fdu};
    const uintptr_t playbackGain = base + 0x334df8;
    if (std::memcmp(reinterpret_cast<const void*>(playbackGain), playbackGainCode, sizeof(playbackGainCode)) == 0) {
        installHook16(playbackGain, reinterpret_cast<void*>(hook_resolve_playback_gain),
                      reinterpret_cast<void**>(&g_orig_resolve_playback_gain), playbackGainCode[0]);
#if defined(__aarch64__)
        constexpr uint32_t cached[] = {0xf94002e0, 0x4ea81d00, 0xf9400008, 0xf940ed08, 0xd63f0100};
        const uintptr_t site = base + 0x2f8cbc;
        if (g_orig_resolve_playback_gain && !std::memcmp(reinterpret_cast<void*>(site), cached, sizeof(cached))) {
            installHook16(site, reinterpret_cast<void*>(hookCachedGain), &cachedGainTrampoline, cached[0]);
        }
        LOGI("Playback gain hooks: resolver=%d cached=%d", !!g_orig_resolve_playback_gain, !!cachedGainTrampoline);
#endif
    }
}

using RunSourceScanFn = void (*)(uint32_t, const void*, uint32_t);
using ReportScanCountsFn = void (*)(uint32_t, uint32_t, uint32_t, const void*);
using RunSourceRefreshFn = bool (*)(uint32_t);
RunSourceScanFn g_orig_run_source_scan = nullptr;
RunSourceRefreshFn g_orig_run_source_refresh = nullptr;
ReportScanCountsFn g_orig_report_scan_counts = nullptr;
std::mutex g_scan_mutex;
std::unordered_set<uint32_t> g_pending_scan_sources;
std::mutex g_pan115_sources_mutex;
std::unordered_set<uint32_t> g_pan115_sources;
bool g_incremental = false;
jint g_changed_sources = 0;
jint g_scan_total = 0;
jint g_scan_completed = 0;
jlong g_scan_audio_files = 0;
std::chrono::steady_clock::time_point g_last_scan_update;
thread_local uint32_t* g_active_source_audio_files = nullptr;
thread_local std::chrono::steady_clock::time_point g_last_host_report{};

// ---- Performance acceleration hooks for Neutron 2.30.1 arm64 ----
struct NString {
    const char* data;
    uint32_t size;
};

struct PairHash {
    template <typename A, typename B>
    size_t operator()(const std::pair<A, B>& p) const noexcept {
        uint64_t a = static_cast<uint64_t>(p.first);
        uint64_t b = static_cast<uint64_t>(p.second);
        a ^= b + 0x9e3779b97f4a7c15ULL + (a << 6) + (a >> 2);
        return static_cast<size_t>(a);
    }
};

struct AlbumUpsertVal {
    int64_t artist = 0;
    std::string name;
    std::string data;
    bool operator==(const AlbumUpsertVal& o) const {
        return artist == o.artist && name == o.name && data == o.data;
    }
};

struct DirEntryNode {
    DirEntryNode* next;
    DirEntryNode* prev;
    uint32_t flags;
    const char* name;
};

struct OrphanTrackNode {
    int64_t guid;
    uint32_t refcount;
    uint32_t pad;
    int64_t cue_guid;
    OrphanTrackNode* next;
};

struct OrphanExtNode {
    int64_t guid;
    uint32_t refcount;
    uint32_t pad;
    int64_t extra;
    OrphanExtNode* next;
};

using OrphanCleanupFn = int (*)(void*, uint32_t, uint32_t);
using HasEntity64Fn = bool (*)(void*, int64_t);
using HasGenreFn = bool (*)(void*, uint32_t);
using RemoveOrphansFn = int (*)(void*, uint32_t);
using DeleteMusicDetailsFn = void (*)(void*, int64_t, uint32_t, uint32_t);
using DeletePlistMusicFn = void (*)(void*, uint32_t, int64_t);
using UpsertNamed64Fn = bool (*)(void*, int64_t, const NString*);
using UpsertPair64Fn = bool (*)(void*, int64_t, int64_t);
using UpsertAlbumFn = bool (*)(void*, int64_t, const NString*, int64_t, const NString*);
using UpsertGenreFn = bool (*)(void*, uint32_t, const NString*);
using ReadDirFn = int (*)(void*, const char* const*, uint32_t, int32_t);
using OpenDecoderFn = void* (*)(const char* const*, uint32_t);

OrphanCleanupFn g_orig_orphan_cleanup = nullptr;
HasEntity64Fn g_orig_has_artist = nullptr;
HasEntity64Fn g_orig_has_composer = nullptr;
HasEntity64Fn g_orig_has_album = nullptr;
HasGenreFn g_orig_has_genre = nullptr;
RemoveOrphansFn g_orig_remove_orphans = nullptr;
DeleteMusicDetailsFn g_orig_delete_music_details = nullptr;
DeletePlistMusicFn g_orig_delete_plist_music = nullptr;
UpsertNamed64Fn g_orig_upsert_artist = nullptr;
UpsertPair64Fn g_orig_upsert_album_artist = nullptr;
UpsertNamed64Fn g_orig_upsert_composer = nullptr;
UpsertPair64Fn g_orig_upsert_album_composer = nullptr;
UpsertAlbumFn g_orig_upsert_album = nullptr;
UpsertGenreFn g_orig_upsert_genre = nullptr;
ReadDirFn g_orig_read_dir = nullptr;
OpenDecoderFn g_orig_open_decoder = nullptr;
std::atomic<bool> g_sqlite_api_verified{false};
std::atomic<bool> g_dir_helpers_verified{false};
std::atomic<bool> g_sqlite_tuned{false};

inline std::string readNString(const NString* s) {
    if (!s || !s->data || s->size <= 1) return std::string();
    return std::string(s->data, static_cast<size_t>(s->size - 1));
}

void closeAndDestroyDecoder(void* dec) {
    if (!dec) return;
    auto** vtbl = *reinterpret_cast<void***>(dec);
    if (!vtbl) return;
    reinterpret_cast<void (*)(void*)>(vtbl[0x68 / sizeof(void*)])(dec);
    reinterpret_cast<void (*)(void*)>(vtbl[0x18 / sizeof(void*)])(dec);
}

bool execHostSql(uintptr_t base, void* handle, const char* sql, bool use_write) {
    if (!base || !handle || !sql || !g_sqlite_api_verified.load(std::memory_order_acquire)) return false;
    using ExecSqlFn = bool (*)(void*, const char*, bool, int*, void*);
    return reinterpret_cast<ExecSqlFn>(base + 0x51aed0)(handle, sql, use_write, nullptr, nullptr);
}

template <typename Fn>
bool queryHostSql(uintptr_t base, void* connection, const char* sql, Fn&& onRow) {
    if (!base || !connection || !sql || !g_sqlite_api_verified.load(std::memory_order_acquire)) return false;
    using QueryFn = void* (*)(void*, const char*);
    using RowValidFn = bool (*)(void*);
    using RowColFn = void* (*)(void*, uint32_t);
    void* cursor = reinterpret_cast<QueryFn>(base + 0x51d240)(connection, sql);
    if (!cursor) return false;
    auto** vtbl = *reinterpret_cast<void***>(cursor);
    auto isEof = reinterpret_cast<bool (*)(void*)>(vtbl[0x30 / sizeof(void*)]);
    auto nextRow = reinterpret_cast<void* (*)(void*)>(vtbl[0x38 / sizeof(void*)]);
    auto destroyCursor = reinterpret_cast<void (*)(void*)>(vtbl[0x18 / sizeof(void*)]);
    auto rowValid = reinterpret_cast<RowValidFn>(base + 0x522548);
    auto rowCol = reinterpret_cast<RowColFn>(base + 0x522568);
    if (!isEof(cursor)) {
        for (;;) {
            void* row = nextRow(cursor);
            if (!row || !rowValid(row)) break;
            onRow(row, rowCol);
        }
    }
    destroyCursor(cursor);
    return true;
}

inline int64_t hostFieldInt64(uintptr_t base, void* field) {
    return reinterpret_cast<int64_t (*)(void*)>(base + 0x51ef68)(field);
}

inline int32_t hostFieldInt32(uintptr_t base, void* field) {
    return reinterpret_cast<int32_t (*)(void*)>(base + 0x51ef38)(field);
}

inline const char* hostFieldCStr(uintptr_t base, void* field) {
    return reinterpret_cast<const char* (*)(void*)>(base + 0x51ef80)(field);
}

constexpr const char* kPan115PathPattern = "'http://127.0.0.1:[0-9]*/p115/*/r/*'";

void* pan115Connection(uintptr_t base, void* db = nullptr) {
    if (!base || !g_sqlite_api_verified.load(std::memory_order_acquire)) return nullptr;
    if (!db) db = *reinterpret_cast<void* const*>(base + 0x194bf08);
    auto handle = db ? *reinterpret_cast<uint8_t* const*>(static_cast<uint8_t*>(db) + 0x5d8) : nullptr;
    return handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
}

bool isPan115Source(uintptr_t base, uint32_t source, void* db = nullptr) {
    {
        std::lock_guard<std::mutex> lock(g_pan115_sources_mutex);
        if (g_pan115_sources.count(source)) return true;
    }
    auto connection = pan115Connection(base, db);
    if (!connection) return false;
    const std::string sql = "SELECT 1 FROM plist_directory_top_level WHERE plist=" + std::to_string(source) +
        " AND path GLOB " + kPan115PathPattern + " LIMIT 1";
    bool found = false;
    queryHostSql(base, connection, sql.c_str(), [&](void*, auto) { found = true; });
    return found;
}

bool isPan115Track(uintptr_t base, void* db, int64_t guid) {
    auto connection = pan115Connection(base, db);
    if (!connection) return false;
    const std::string sql = "SELECT 1 FROM plist_music_details m JOIN plist_directory d ON d.guid=m.loc"
        " WHERE m.guid=" + std::to_string(guid) + " AND d.path GLOB " + kPan115PathPattern + " LIMIT 1";
    bool found = false;
    queryHostSql(base, connection, sql.c_str(), [&](void*, auto) { found = true; });
    return found;
}

void tuneSqliteForBulkOp(uintptr_t base) {
    if (!base || !g_sqlite_api_verified.load(std::memory_order_acquire)) return;
    if (g_sqlite_tuned.load(std::memory_order_acquire)) return;
    auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
    auto handle = db ? *reinterpret_cast<void* const*>(db + 0x5d8) : nullptr;
    auto connection = handle ? *reinterpret_cast<void* const*>(reinterpret_cast<uint8_t*>(handle) + 0x18) : nullptr;
    if (!connection) return;
    auto thread = reinterpret_cast<uintptr_t (*)()>(base + 0x14a7288)();
    auto batch = reinterpret_cast<uint8_t* (*)(void*, uintptr_t)>(base + 0x51cb60)(connection, thread);
    if (batch && *reinterpret_cast<int*>(batch + 8) != 0) return; // avoid queuing PRAGMA inside an open batch
    execHostSql(base, handle, "PRAGMA cache_size = -16384", true);
    execHostSql(base, handle, "PRAGMA temp_store = MEMORY", true);
    execHostSql(base, handle, "PRAGMA cache_size = -16384", false);
    execHostSql(base, handle, "PRAGMA temp_store = MEMORY", false);
    g_sqlite_tuned.store(true, std::memory_order_release);
}

// Persistent lazy native worker pool for parallel stat and audio file decoding.
class NativeWorkerPool {
public:
    static NativeWorkerPool& instance() {
        static NativeWorkerPool pool;
        return pool;
    }

    void submit(std::function<void()> task) {
        {
            std::lock_guard<std::mutex> lk(mu_);
            ensureStartedLocked();
            queue_.push_back(std::move(task));
        }
        cv_.notify_one();
    }

    size_t threadCount() const { return kThreads; }

private:
    static constexpr size_t kThreads = 6;

    void ensureStartedLocked() {
        if (started_) return;
        started_ = true;
        workers_.reserve(kThreads);
        for (size_t i = 0; i < kThreads; ++i) {
            workers_.emplace_back([this]() { run(); });
            workers_.back().detach();
        }
    }

    void run() {
        for (;;) {
            std::function<void()> task;
            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_.wait(lk, [&]() { return !queue_.empty(); });
                task = std::move(queue_.front());
                queue_.pop_front();
            }
            if (task) task();
        }
    }

    std::mutex mu_;
    std::condition_variable cv_;
    std::deque<std::function<void()>> queue_;
    std::vector<std::thread> workers_;
    bool started_ = false;
};

struct OrphanLookupCache {
    bool loaded = false;
    bool valid = false;
    void* db = nullptr;
    std::unordered_set<int64_t> artists;
    std::unordered_set<int64_t> composers;
    std::unordered_set<int64_t> albums;
    std::unordered_set<int32_t> genres;
};

struct ScanWriteContext {
    uint32_t source = 0;
    bool skip_missing_deletes = false;
    bool dedup_entities = true;
    bool existing_loaded = false;
    bool existing_valid = false;
    std::unordered_set<int64_t> existing_details;
    std::unordered_set<int64_t> existing_plist_music;
    std::unordered_map<int64_t, std::string> seen_artists;
    std::unordered_map<int64_t, std::string> seen_composers;
    std::unordered_map<uint32_t, std::string> seen_genres;
    std::unordered_set<std::pair<int64_t, int64_t>, PairHash> seen_album_artists;
    std::unordered_set<std::pair<int64_t, int64_t>, PairHash> seen_album_composers;
    std::unordered_map<int64_t, AlbumUpsertVal> seen_albums;
};

struct PrefetchEntry {
    std::mutex mu;
    std::condition_variable cv;
    bool done = false;
    uint32_t flags = 0;
    void* decoder = nullptr;
};

struct ScanPrefetchContext {
    static constexpr size_t kMaxInFlight = 20;
    uintptr_t base = 0;
    bool incremental = false;
    std::atomic<bool> cancelled{false};
    std::atomic<uint32_t> observed_flags{0x0au};
    std::unordered_set<int64_t> existing_guids;
    std::mutex mu;
    std::condition_variable drain_cv;
    std::deque<std::string> pending_paths;
    std::unordered_map<std::string, std::shared_ptr<PrefetchEntry>> entries;
    size_t active_workers = 0;

    void enqueueBatch(std::vector<std::string>&& paths) {
        std::lock_guard<std::mutex> lk(mu);
        for (auto& p : paths) {
            if (entries.find(p) == entries.end()) {
                pending_paths.push_back(std::move(p));
            }
        }
        pumpLocked();
    }

    void pumpLocked() {
        if (cancelled.load(std::memory_order_acquire) || !g_orig_open_decoder) return;
        while (entries.size() < kMaxInFlight && !pending_paths.empty()) {
            std::string path = std::move(pending_paths.front());
            pending_paths.pop_front();
            if (entries.find(path) != entries.end()) continue;
            auto entry = std::make_shared<PrefetchEntry>();
            uint32_t flags = observed_flags.load(std::memory_order_acquire);
            entry->flags = flags;
            entries.emplace(path, entry);
            ++active_workers;
            uintptr_t b = base;
            NativeWorkerPool::instance().submit([this, b, path = std::move(path), flags, entry]() {
                void* dec = nullptr;
                if (!cancelled.load(std::memory_order_acquire)) {
                    const char* empty = *reinterpret_cast<const char* const*>(b + 0x193dde8) + 24;
                    const char* cow = empty;
                    auto assign = reinterpret_cast<void* (*)(const char**, const char*, size_t)>(b + 0x12f4344);
                    auto release = reinterpret_cast<void* (*)(const char**, const char* const*)>(b + 0x12f4b5c);
                    assign(&cow, path.data(), path.size());
                    dec = g_orig_open_decoder(&cow, flags);
                    release(&cow, &empty);
                }
                {
                    std::lock_guard<std::mutex> elk(entry->mu);
                    entry->decoder = dec;
                    entry->done = true;
                }
                entry->cv.notify_all();
                {
                    std::lock_guard<std::mutex> lk(mu);
                    --active_workers;
                    if (active_workers == 0) drain_cv.notify_all();
                }
            });
        }
    }

    bool tryTake(const std::string& path, uint32_t flags, void** out_decoder) {
        observed_flags.store(flags, std::memory_order_release);
        std::shared_ptr<PrefetchEntry> entry;
        {
            std::lock_guard<std::mutex> lk(mu);
            auto it = entries.find(path);
            if (it == entries.end()) {
                pumpLocked();
                return false;
            }
            entry = std::move(it->second);
            entries.erase(it);
            pumpLocked();
        }
        void* dec = nullptr;
        uint32_t entry_flags = 0;
        {
            std::unique_lock<std::mutex> elk(entry->mu);
            entry->cv.wait(elk, [&]() { return entry->done; });
            dec = entry->decoder;
            entry_flags = entry->flags;
            entry->decoder = nullptr;
        }
        if (entry_flags != flags) {
            closeAndDestroyDecoder(dec);
            return false;
        }
        *out_decoder = dec;
        return true;
    }

    ~ScanPrefetchContext() {
        cancelled.store(true, std::memory_order_release);
        std::unordered_map<std::string, std::shared_ptr<PrefetchEntry>> leftovers;
        {
            std::unique_lock<std::mutex> lk(mu);
            pending_paths.clear();
            drain_cv.wait(lk, [&]() { return active_workers == 0; });
            leftovers.swap(entries);
        }
        for (auto& kv : leftovers) {
            if (kv.second && kv.second->decoder) {
                closeAndDestroyDecoder(kv.second->decoder);
                kv.second->decoder = nullptr;
            }
        }
    }
};

struct CachedDirEntry {
    std::string name;
    uint32_t flags = 0;
};

struct CachedDir {
    bool open_failed = false;
    bool has_nomedia = false;
    std::vector<CachedDirEntry> entries;
};

struct DirTreeCache {
    static constexpr size_t kMaxDirs = 60000;
    static constexpr int kMaxDepth = 48;

    bool valid = false;
    std::unordered_map<std::string, CachedDir> dirs;

    static std::string normalizeDir(const char* raw, size_t len) {
        while (len > 1 && raw[len - 1] == '/') --len;
        return std::string(raw, len);
    }

    static void scanOneDir(
            const std::string& dir_path,
            CachedDir& out_dir,
            std::vector<std::pair<std::string, bool>>& out_subdirs,
            std::vector<std::pair<uint64_t, uint64_t>>& out_special_dev_ino) {
        DIR* d = opendir(dir_path.c_str());
        if (!d) {
            out_dir.open_failed = true;
            return;
        }
        const bool is_root = (dir_path.size() == 1 && dir_path[0] == '/');
        while (struct dirent* e = readdir(d)) {
            const char* name = e->d_name;
            if (!name || !*name) continue;
            uint32_t flags = 0;
            bool is_dir = false;
            bool via_stat = false;
            uint64_t dev = 0;
            uint64_t ino = 0;
            if (e->d_type == DT_DIR) {
                flags = 0x10u;
                is_dir = true;
            } else if (e->d_type == DT_REG) {
                flags = 0x08u;
                is_dir = false;
            } else {
                std::string full;
                full.reserve(dir_path.size() + 1 + std::strlen(name));
                full.append(dir_path);
                if (!is_root) full.push_back('/');
                full.append(name);
                struct stat st{};
                if (stat(full.c_str(), &st) != 0) continue;
                is_dir = S_ISDIR(st.st_mode);
                flags = (is_dir ? 0x10u : 0x08u) | (((st.st_mode & 0x180u) == 0x100u) ? 1u : 0u);
                via_stat = true;
                dev = static_cast<uint64_t>(st.st_dev);
                ino = static_cast<uint64_t>(st.st_ino);
            }
            if (std::strcmp(name, ".nomedia") == 0) {
                out_dir.has_nomedia = true;
            }
            out_dir.entries.push_back(CachedDirEntry{std::string(name), flags});
            if (is_dir &&
                !(name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0')))) {
                std::string child;
                child.reserve(dir_path.size() + 1 + std::strlen(name));
                child.append(dir_path);
                if (!is_root) child.push_back('/');
                child.append(name);
                out_subdirs.emplace_back(std::move(child), via_stat);
                out_special_dev_ino.emplace_back(dev, ino);
            }
        }
        closedir(d);
    }

    void buildForSource(uintptr_t base, uint32_t source) {
        if (!base || !source || !g_sqlite_api_verified.load(std::memory_order_acquire) ||
            !g_dir_helpers_verified.load(std::memory_order_acquire)) {
            return;
        }
        auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
        auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
        auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
        if (!connection) return;

        std::vector<std::string> roots;
        std::string q = "SELECT path FROM plist_directory_top_level WHERE plist = " + std::to_string(source);
        queryHostSql(base, connection, q.c_str(),
                     [&](void* row, void* (*getCol)(void*, uint32_t)) {
                         const char* p = hostFieldCStr(base, getCol(row, 0));
                         if (p && p[0] == '/') {
                             roots.push_back(normalizeDir(p, std::strlen(p)));
                         }
                     });
        if (roots.empty()) return;

        const auto t0 = std::chrono::steady_clock::now();
        std::mutex mu;
        std::condition_variable cv;
        std::deque<std::pair<std::string, int>> queue;
        std::unordered_set<std::string> queued;
        std::unordered_set<std::pair<uint64_t, uint64_t>, PairHash> visited_symlink_dirs;

        auto enqueueSubdirsLocked = [&](const std::vector<std::pair<std::string, bool>>& subdirs,
                                        const std::vector<std::pair<uint64_t, uint64_t>>& dev_inos,
                                        int next_depth) {
            if (next_depth > kMaxDepth) return;
            for (size_t i = 0; i < subdirs.size(); ++i) {
                if (queued.size() >= kMaxDirs) break;
                if (subdirs[i].second && !visited_symlink_dirs.insert(dev_inos[i]).second) {
                    continue;
                }
                if (queued.insert(subdirs[i].first).second) {
                    queue.emplace_back(subdirs[i].first, next_depth);
                }
            }
        };

        // Fast path: scan roots synchronously first; only wake worker pool if subdirs exist.
        for (const auto& r : roots) {
            if (!queued.insert(r).second) continue;
            CachedDir cd;
            std::vector<std::pair<std::string, bool>> subdirs;
            std::vector<std::pair<uint64_t, uint64_t>> dev_inos;
            scanOneDir(r, cd, subdirs, dev_inos);
            const bool has_nomedia = cd.has_nomedia;
            dirs.emplace(r, std::move(cd));
            if (!has_nomedia) {
                enqueueSubdirsLocked(subdirs, dev_inos, 1);
            }
        }

        if (!queue.empty()) {
            const size_t nthreads = std::min(queue.size(), NativeWorkerPool::instance().threadCount());
            size_t active = 0;
            bool done = false;
            size_t workers_left = nthreads;

            for (size_t t = 0; t < nthreads; ++t) {
                NativeWorkerPool::instance().submit([&]() {
                    for (;;) {
                        std::string cur_path;
                        int cur_depth = 0;
                        {
                            std::unique_lock<std::mutex> lk(mu);
                            cv.wait(lk, [&]() { return !queue.empty() || done; });
                            if (queue.empty()) break;
                            auto item = std::move(queue.front());
                            queue.pop_front();
                            cur_path = std::move(item.first);
                            cur_depth = item.second;
                            ++active;
                        }
                        CachedDir cd;
                        std::vector<std::pair<std::string, bool>> subdirs;
                        std::vector<std::pair<uint64_t, uint64_t>> dev_inos;
                        scanOneDir(cur_path, cd, subdirs, dev_inos);
                        const bool has_nomedia = cd.has_nomedia;
                        {
                            std::lock_guard<std::mutex> lk(mu);
                            dirs.emplace(std::move(cur_path), std::move(cd));
                            if (!has_nomedia && !subdirs.empty()) {
                                enqueueSubdirsLocked(subdirs, dev_inos, cur_depth + 1);
                            }
                            --active;
                            if (queue.empty() && active == 0) {
                                done = true;
                                cv.notify_all();
                            } else if (!queue.empty()) {
                                cv.notify_all();
                            }
                        }
                    }
                    std::lock_guard<std::mutex> lk(mu);
                    if (--workers_left == 0) cv.notify_all();
                });
            }
            std::unique_lock<std::mutex> lk(mu);
            cv.wait(lk, [&]() { return workers_left == 0; });
        }

        valid = !dirs.empty();
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - t0).count();
        if (dirs.size() >= 8) {
            LOGI("DirTreeCache built for src=%u: %zu dirs in %lldms",
                 source, dirs.size(), static_cast<long long>(ms));
        }
    }
};

thread_local OrphanLookupCache* g_orphan_cache = nullptr;
thread_local ScanWriteContext* g_write_ctx = nullptr;
thread_local ScanPrefetchContext* g_prefetch_ctx = nullptr;
thread_local DirTreeCache* g_dir_cache = nullptr;
thread_local void* g_single_shot_decoder = nullptr;
thread_local const char* g_single_shot_path = nullptr;
thread_local uint32_t g_single_shot_flags = 0;

bool isPrefetchAudioExt(const char* name, size_t len) {
    if (!name || len < 4) return false;
    const char* dot = nullptr;
    for (size_t i = len; i > 0; --i) {
        if (name[i - 1] == '.') {
            dot = name + i;
            break;
        }
    }
    if (!dot || *dot == '\0') return false;
    char ext[8];
    size_t elen = 0;
    while (dot[elen] && elen < sizeof(ext) - 1) {
        ext[elen] = static_cast<char>(std::tolower(static_cast<unsigned char>(dot[elen])));
        ++elen;
    }
    if (dot[elen] != '\0') return false;
    ext[elen] = '\0';
    static const char* const kExts[] = {
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "aif", "aiff",
        "wv", "ape", "alac", "wma", "dsf", "dff", "mp4", "m4b", "mpc", "tta", "mka"
    };
    for (const char* e : kExts) {
        if (std::strcmp(ext, e) == 0) return true;
    }
    return false;
}

bool ensureOrphanCacheLoaded(OrphanLookupCache* cache, void* db) {
    if (!cache || !db) return false;
    if (cache->loaded) return cache->valid && cache->db == db;
    cache->loaded = true;
    cache->db = db;
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    auto handle = *reinterpret_cast<uint8_t* const*>(reinterpret_cast<uint8_t*>(db) + 0x5d8);
    auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
    if (!base || !connection) return false;
    cache->artists.reserve(4096);
    cache->composers.reserve(2048);
    cache->albums.reserve(8192);
    cache->genres.reserve(128);
    const bool ok = queryHostSql(
        base, connection,
        "SELECT artist, composer, album, genre FROM plist_music_details",
        [&](void* row, void* (*getCol)(void*, uint32_t)) {
            cache->artists.insert(hostFieldInt64(base, getCol(row, 0)));
            cache->composers.insert(hostFieldInt64(base, getCol(row, 1)));
            cache->albums.insert(hostFieldInt64(base, getCol(row, 2)));
            cache->genres.insert(hostFieldInt32(base, getCol(row, 3)));
        });
    cache->valid = ok;
    return ok;
}

int hook_orphan_cleanup(void* db, uint32_t arg1, uint32_t arg2) {
    if (!g_perf_hooks_ready.load(std::memory_order_acquire)) {
        return g_orig_orphan_cleanup(db, arg1, arg2);
    }
    const auto t0 = std::chrono::steady_clock::now();
    OrphanLookupCache cache;
    auto* prev = g_orphan_cache;
    g_orphan_cache = &cache;
    bool prev_skip = false;
    if (g_write_ctx) {
        prev_skip = g_write_ctx->skip_missing_deletes;
        g_write_ctx->skip_missing_deletes = false;
    }
    int res = g_orig_orphan_cleanup(db, arg1, arg2);
    if (g_write_ctx) {
        g_write_ctx->skip_missing_deletes = prev_skip;
        g_write_ctx->existing_loaded = false;
    }
    g_orphan_cache = prev;
    if (cache.valid) {
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - t0).count();
        LOGI("Orphan cleanup completed in %lldms (cached sets: a=%zu alb=%zu c=%zu g=%zu)",
             static_cast<long long>(ms), cache.artists.size(), cache.albums.size(),
             cache.composers.size(), cache.genres.size());
    }
    return res;
}

bool hook_has_artist(void* db, int64_t guid) {
    if (auto* c = g_orphan_cache; c && ensureOrphanCacheLoaded(c, db)) {
        return c->artists.find(guid) != c->artists.end();
    }
    return g_orig_has_artist(db, guid);
}

bool hook_has_composer(void* db, int64_t guid) {
    if (auto* c = g_orphan_cache; c && ensureOrphanCacheLoaded(c, db)) {
        return c->composers.find(guid) != c->composers.end();
    }
    return g_orig_has_composer(db, guid);
}

bool hook_has_album(void* db, int64_t guid) {
    if (auto* c = g_orphan_cache; c && ensureOrphanCacheLoaded(c, db)) {
        return c->albums.find(guid) != c->albums.end();
    }
    return g_orig_has_album(db, guid);
}

bool hook_has_genre(void* db, uint32_t guid) {
    if (auto* c = g_orphan_cache; c && ensureOrphanCacheLoaded(c, db)) {
        return c->genres.find(static_cast<int32_t>(guid)) != c->genres.end();
    }
    return g_orig_has_genre(db, guid);
}

int hook_remove_orphans(void* tracker, uint32_t include_ext_raw) {
    const bool include_ext = (include_ext_raw & 1u) != 0;
    if (!g_perf_hooks_ready.load(std::memory_order_acquire) || !tracker) {
        return g_orig_remove_orphans(tracker, include_ext_raw);
    }
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    auto db = base ? *reinterpret_cast<uint8_t* const*>(base + 0x194bf08) : nullptr;
    auto handle = db ? *reinterpret_cast<void* const*>(db + 0x5d8) : nullptr;
    if (!handle || !g_sqlite_api_verified.load(std::memory_order_acquire)) {
        return g_orig_remove_orphans(tracker, include_ext_raw);
    }
    auto** buckets = *reinterpret_cast<OrphanTrackNode***>(reinterpret_cast<uint8_t*>(tracker) + 0x8);
    size_t bcount = *reinterpret_cast<size_t*>(reinterpret_cast<uint8_t*>(tracker) + 0x10);
    if (!buckets || bcount == 0 || bcount > 4000000) {
        return g_orig_remove_orphans(tracker, include_ext_raw);
    }
    OrphanTrackNode* end_node = buckets[bcount];
    std::vector<int64_t> guids;
    bool has_cue = false;
    for (size_t b = 0; b < bcount; ++b) {
        for (OrphanTrackNode* n = buckets[b]; n && n != end_node; n = n->next) {
            if (n->refcount == 0) {
                if (n->cue_guid != 0) {
                    has_cue = true;
                    break;
                }
                guids.push_back(n->guid);
            }
        }
        if (has_cue) break;
    }
    bool has_ext_orphans = false;
    if (include_ext && !has_cue) {
        auto** ebuckets = *reinterpret_cast<OrphanExtNode***>(reinterpret_cast<uint8_t*>(tracker) + 0x38);
        size_t ebcount = *reinterpret_cast<size_t*>(reinterpret_cast<uint8_t*>(tracker) + 0x40);
        if (ebuckets && ebcount > 0 && ebcount <= 4000000) {
            OrphanExtNode* eend = ebuckets[ebcount];
            for (size_t b = 0; b < ebcount; ++b) {
                for (OrphanExtNode* n = ebuckets[b]; n && n != eend; n = n->next) {
                    if (n->refcount == 0) {
                        has_ext_orphans = true;
                        break;
                    }
                }
                if (has_ext_orphans) break;
            }
        }
    }
    if (has_cue || has_ext_orphans || guids.size() < 16) {
        bool prev_skip = false;
        if (g_write_ctx) {
            prev_skip = g_write_ctx->skip_missing_deletes;
            g_write_ctx->skip_missing_deletes = false;
        }
        int res = g_orig_remove_orphans(tracker, include_ext_raw);
        if (g_write_ctx) {
            g_write_ctx->skip_missing_deletes = prev_skip;
            g_write_ctx->existing_loaded = false;
        }
        return res;
    }

    // The bulk path bypasses the individual delete hooks.
    if (auto connection = pan115Connection(base, db)) {
        std::unordered_set<int64_t> protected_guids;
        const std::string sql = std::string("SELECT m.guid FROM plist_music_details m JOIN plist_directory d ON d.guid=m.loc"
            " WHERE d.path GLOB ") + kPan115PathPattern;
        if (!queryHostSql(base, connection, sql.c_str(), [&](void* row, auto getCol) {
                protected_guids.insert(hostFieldInt64(base, getCol(row, 0)));
            })) {
            return g_orig_remove_orphans(tracker, include_ext_raw);
        }
        guids.erase(std::remove_if(guids.begin(), guids.end(), [&](int64_t guid) {
            return protected_guids.count(guid) != 0;
        }), guids.end());
    }

    const auto t0 = std::chrono::steady_clock::now();
    static constexpr size_t kChunk = 500;
    std::string in_list;
    in_list.reserve(kChunk * 22);
    std::string sql;
    sql.reserve(kChunk * 22 + 80);

    static const char* const kBaseDeletes[] = {
        "DELETE FROM plist_music_details WHERE guid IN (",
        "DELETE FROM plist_music_cue WHERE music IN (",
        "DELETE FROM plist_music_details_performer WHERE guid IN ("
    };
    static const char* const kExtDeletes[] = {
        "DELETE FROM plist_queue_music_v2 WHERE music IN (",
        "DELETE FROM plist_music_dsp WHERE guid IN (",
        "DELETE FROM plist_music_bpm WHERE guid IN (",
        "DELETE FROM rating_music WHERE guid IN (",
        "DELETE FROM plist_recently_added WHERE guid IN (",
        "DELETE FROM plist_recently_played_v2 WHERE guid IN (",
        "DELETE FROM plist_most_played WHERE guid IN (",
        "DELETE FROM plist_music_ignore_v2 WHERE guid IN ("
    };

    for (size_t start = 0; start < guids.size(); start += kChunk) {
        size_t end = std::min(guids.size(), start + kChunk);
        in_list.clear();
        for (size_t i = start; i < end; ++i) {
            if (i > start) in_list.push_back(',');
            in_list.append(std::to_string(guids[i]));
        }
        in_list.push_back(')');
        for (const char* prefix : kBaseDeletes) {
            sql.assign(prefix);
            sql.append(in_list);
            execHostSql(base, handle, sql.c_str(), true);
        }
        if (include_ext) {
            for (const char* prefix : kExtDeletes) {
                sql.assign(prefix);
                sql.append(in_list);
                execHostSql(base, handle, sql.c_str(), true);
            }
        }
    }
    if (include_ext) {
        auto get_dsp = reinterpret_cast<void* (*)()>(base + 0x3020c0);
        auto get_bpm = reinterpret_cast<void* (*)()>(base + 0x3020d0);
        auto cancel_job = reinterpret_cast<void (*)(void*, int64_t)>(base + 0x2c2c08);
        auto evict_dsp = reinterpret_cast<void (*)(void*, int64_t)>(base + 0x1c8cc8);
        auto evict_bpm = reinterpret_cast<void (*)(void*, int64_t)>(base + 0x1c95f8);
        void* dsp_mgr = get_dsp();
        void* bpm_mgr = get_bpm();
        for (int64_t g : guids) {
            if (dsp_mgr) cancel_job(dsp_mgr, g);
            evict_dsp(db, g);
            if (bpm_mgr) cancel_job(bpm_mgr, g);
            evict_bpm(db, g);
        }
    }
    if (g_write_ctx) g_write_ctx->existing_loaded = false;
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0).count();
    LOGI("Bulk orphan wipe: %zu tracks in %lldms (include_ext=%d)",
         guids.size(), static_cast<long long>(ms), include_ext ? 1 : 0);
    return include_ext ? static_cast<int>(guids.size()) : 0;
}

void ensureExistingGuidsLoaded(ScanWriteContext* ctx, void* db) {
    if (!ctx || ctx->existing_loaded) return;
    ctx->existing_loaded = true;
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    auto handle = db ? *reinterpret_cast<uint8_t* const*>(reinterpret_cast<uint8_t*>(db) + 0x5d8) : nullptr;
    auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
    if (!base || !connection) return;
    ctx->existing_details.clear();
    ctx->existing_plist_music.clear();
    bool ok1 = queryHostSql(base, connection, "SELECT guid FROM plist_music_details",
                            [&](void* row, void* (*getCol)(void*, uint32_t)) {
                                ctx->existing_details.insert(hostFieldInt64(base, getCol(row, 0)));
                            });
    std::string q2 = "SELECT guid FROM plist_music WHERE plist = " + std::to_string(ctx->source);
    bool ok2 = queryHostSql(base, connection, q2.c_str(),
                            [&](void* row, void* (*getCol)(void*, uint32_t)) {
                                ctx->existing_plist_music.insert(hostFieldInt64(base, getCol(row, 0)));
                            });
    ctx->existing_valid = ok1 && ok2;
}

void hook_delete_music_details(void* db, int64_t guid, uint32_t delete_stats, uint32_t preserve_ignore) {
    if (isPan115Track(g_lib_base.load(std::memory_order_acquire), db, guid)) return;
    if (auto* ctx = g_write_ctx;
        ctx && ctx->skip_missing_deletes && (delete_stats & 1u) == 0 && (preserve_ignore & 1u) == 0) {
        ensureExistingGuidsLoaded(ctx, db);
        if (ctx->existing_valid && ctx->existing_details.insert(guid).second) {
            return;
        }
    }
    g_orig_delete_music_details(db, guid, delete_stats, preserve_ignore);
}

void hook_delete_plist_music(void* db, uint32_t plist, int64_t guid) {
    if (isPan115Source(g_lib_base.load(std::memory_order_acquire), plist, db)) return;
    if (auto* ctx = g_write_ctx; ctx && ctx->skip_missing_deletes && plist == ctx->source) {
        ensureExistingGuidsLoaded(ctx, db);
        if (ctx->existing_valid && ctx->existing_plist_music.insert(guid).second) {
            return;
        }
    }
    g_orig_delete_plist_music(db, plist, guid);
}

bool hook_upsert_artist(void* db, int64_t guid, const NString* name) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities && name && name->data) {
        std::string s = readNString(name);
        auto it = ctx->seen_artists.find(guid);
        if (it != ctx->seen_artists.end() && it->second == s) return true;
        bool ok = g_orig_upsert_artist(db, guid, name);
        if (ok) ctx->seen_artists[guid] = std::move(s);
        return ok;
    }
    return g_orig_upsert_artist(db, guid, name);
}

bool hook_upsert_album_artist(void* db, int64_t album, int64_t artist) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities) {
        std::pair<int64_t, int64_t> key{album, artist};
        if (ctx->seen_album_artists.find(key) != ctx->seen_album_artists.end()) return true;
        bool ok = g_orig_upsert_album_artist(db, album, artist);
        if (ok) ctx->seen_album_artists.insert(key);
        return ok;
    }
    return g_orig_upsert_album_artist(db, album, artist);
}

bool hook_upsert_composer(void* db, int64_t guid, const NString* name) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities && name && name->data) {
        std::string s = readNString(name);
        auto it = ctx->seen_composers.find(guid);
        if (it != ctx->seen_composers.end() && it->second == s) return true;
        bool ok = g_orig_upsert_composer(db, guid, name);
        if (ok) ctx->seen_composers[guid] = std::move(s);
        return ok;
    }
    return g_orig_upsert_composer(db, guid, name);
}

bool hook_upsert_album_composer(void* db, int64_t album, int64_t composer) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities) {
        std::pair<int64_t, int64_t> key{album, composer};
        if (ctx->seen_album_composers.find(key) != ctx->seen_album_composers.end()) return true;
        bool ok = g_orig_upsert_album_composer(db, album, composer);
        if (ok) ctx->seen_album_composers.insert(key);
        return ok;
    }
    return g_orig_upsert_album_composer(db, album, composer);
}

bool hook_upsert_album(void* db, int64_t guid, const NString* name, int64_t artist, const NString* data) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities && name && name->data) {
        AlbumUpsertVal val{artist, readNString(name), readNString(data)};
        auto it = ctx->seen_albums.find(guid);
        if (it != ctx->seen_albums.end() && it->second == val) return true;
        bool ok = g_orig_upsert_album(db, guid, name, artist, data);
        if (ok) ctx->seen_albums[guid] = std::move(val);
        return ok;
    }
    return g_orig_upsert_album(db, guid, name, artist, data);
}

bool hook_upsert_genre(void* db, uint32_t guid, const NString* name) {
    auto* ctx = g_write_ctx;
    if (ctx && ctx->dedup_entities && name && name->data) {
        std::string s = readNString(name);
        auto it = ctx->seen_genres.find(guid);
        if (it != ctx->seen_genres.end() && it->second == s) return true;
        bool ok = g_orig_upsert_genre(db, guid, name);
        if (ok) ctx->seen_genres[guid] = std::move(s);
        return ok;
    }
    return g_orig_upsert_genre(db, guid, name);
}

int hook_read_dir(void* out_list, const char* const* dir_path_ptr, uint32_t excl, int32_t incl) {
    auto* dcache = g_dir_cache;
    auto* pctx = g_prefetch_ctx;
    if (dcache && dcache->valid && out_list && dir_path_ptr && *dir_path_ptr && (*dir_path_ptr)[0] == '/') {
        const char* dir = *dir_path_ptr;
        const size_t raw_len = std::strlen(dir);
        std::string norm = DirTreeCache::normalizeDir(dir, raw_len);
        auto it = dcache->dirs.find(norm);
        if (it != dcache->dirs.end() && !it->second.open_failed) {
            const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
            auto clear_list = reinterpret_cast<void (*)(void*)>(base + 0x149e858);
            auto insert_entry = reinterpret_cast<uint32_t* (*)(void*, const char**)>(base + 0x149e660);
            auto assign = reinterpret_cast<void* (*)(const char**, const char*, size_t)>(base + 0x12f4344);
            auto release = reinterpret_cast<void* (*)(const char**, const char* const*)>(base + 0x12f4b5c);
            const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;

            clear_list(out_list);
            const char* cow = empty;
            const auto& cached = it->second;
            for (const auto& item : cached.entries) {
                if (excl != 0 && (item.flags & excl) != 0) continue;
                if (incl != 0 && (item.flags & static_cast<uint32_t>(incl)) == 0) continue;
                assign(&cow, item.name.data(), item.name.size());
                uint32_t* slot = insert_entry(out_list, &cow);
                *slot = item.flags;
            }
            release(&cow, &empty);

            auto* sentinel = reinterpret_cast<DirEntryNode*>(reinterpret_cast<uint8_t*>(out_list) + 8);
            int count = 0;
            for (DirEntryNode* n = sentinel->next; n && n != sentinel && count < 200000; n = n->next) {
                ++count;
            }

            if (pctx && excl == 6 && count > 0 && !cached.has_nomedia) {
                const bool is_root = (norm.size() == 1 && norm[0] == '/');
                std::vector<std::string> audio_paths;
                audio_paths.reserve(cached.entries.size());
                auto hash_fn = reinterpret_cast<int64_t (*)(const char*, int, const char*, int)>(pctx->base + 0x160c68);
                for (const auto& item : cached.entries) {
                    if ((item.flags & 0x8u) == 0) continue;
                    if (!isPrefetchAudioExt(item.name.data(), item.name.size())) continue;
                    std::string full;
                    full.reserve(norm.size() + 1 + item.name.size());
                    full.append(norm);
                    if (!is_root) full.push_back('/');
                    full.append(item.name);
                    if (pctx->incremental && !pctx->existing_guids.empty()) {
                        int64_t g = hash_fn(full.data(), static_cast<int>(full.size()), nullptr, 0);
                        if (pctx->existing_guids.find(g) != pctx->existing_guids.end()) continue;
                    }
                    audio_paths.push_back(std::move(full));
                }
                if (!audio_paths.empty()) {
                    pctx->enqueueBatch(std::move(audio_paths));
                }
            }
            return count;
        }
    }

    int count = g_orig_read_dir(out_list, dir_path_ptr, excl, incl);
    if (!pctx || count <= 0 || excl != 6 || !out_list || !dir_path_ptr || !*dir_path_ptr) {
        return count;
    }
    const char* dir = *dir_path_ptr;
    if (dir[0] != '/') return count;
    size_t dlen = std::strlen(dir);
    while (dlen > 1 && dir[dlen - 1] == '/') --dlen;

    auto* sentinel = reinterpret_cast<DirEntryNode*>(reinterpret_cast<uint8_t*>(out_list) + 8);
    std::vector<std::string> audio_paths;
    audio_paths.reserve(static_cast<size_t>(count));
    auto hash_fn = reinterpret_cast<int64_t (*)(const char*, int, const char*, int)>(pctx->base + 0x160c68);
    size_t walked = 0;
    for (DirEntryNode* n = sentinel->next; n && n != sentinel && walked < 200000; n = n->next, ++walked) {
        const char* fname = n->name;
        if (!fname || !*fname) continue;
        if (std::strcmp(fname, ".nomedia") == 0) {
            return count;
        }
        if ((n->flags & 0x8u) == 0) continue;
        size_t flen = std::strlen(fname);
        if (!isPrefetchAudioExt(fname, flen)) continue;
        std::string full;
        full.reserve(dlen + 1 + flen);
        full.append(dir, dlen);
        full.push_back('/');
        full.append(fname, flen);
        if (pctx->incremental && !pctx->existing_guids.empty()) {
            int64_t g = hash_fn(full.data(), static_cast<int>(full.size()), nullptr, 0);
            if (pctx->existing_guids.find(g) != pctx->existing_guids.end()) continue;
        }
        audio_paths.push_back(std::move(full));
    }
    if (!audio_paths.empty()) {
        pctx->enqueueBatch(std::move(audio_paths));
    }
    return count;
}

void* hook_open_decoder(const char* const* path_ptr, uint32_t flags) {
    if (g_single_shot_decoder && path_ptr && *path_ptr && g_single_shot_path &&
        flags == g_single_shot_flags && std::strcmp(*path_ptr, g_single_shot_path) == 0) {
        void* dec = g_single_shot_decoder;
        g_single_shot_decoder = nullptr;
        g_single_shot_path = nullptr;
        return dec;
    }
    if (auto* pctx = g_prefetch_ctx; pctx && path_ptr && *path_ptr && (*path_ptr)[0] == '/') {
        void* dec = nullptr;
        if (pctx->tryTake(std::string(*path_ptr), flags, &dec)) {
            return dec;
        }
    }
    return g_orig_open_decoder(path_ptr, flags);
}

void publishScanProgress() {
    g_last_scan_update = std::chrono::steady_clock::now();
    notifyJava(g_on_scan_progress_mid, g_scan_completed, g_scan_total,
               !g_incremental && g_orig_report_scan_counts ? g_scan_audio_files : static_cast<jlong>(-1),
               g_changed_sources);
}

void hook_report_scan_counts(uint32_t source, uint32_t audio_files, uint32_t changed_dirs, const void* path) {
    auto* last = g_active_source_audio_files;
    if (!last) {
        g_orig_report_scan_counts(source, audio_files, changed_dirs, path);
        return;
    }
    // Throttle Neutron's hidden GL progress spinner updates during our tracked scan.
    const auto now = std::chrono::steady_clock::now();
    if (source == 0 || *last == 0 ||
        now - g_last_host_report >= std::chrono::milliseconds(200)) {
        g_last_host_report = now;
        g_orig_report_scan_counts(source, audio_files, changed_dirs, path);
    }
    if (audio_files <= *last) return;
    const uint32_t added = audio_files - *last;
    *last = audio_files;
    std::lock_guard<std::mutex> lock(g_scan_mutex);
    const bool first_audio_files = g_scan_audio_files == 0;
    g_scan_audio_files += added;
    if (first_audio_files ||
        now - g_last_scan_update >= std::chrono::milliseconds(200)) {
        publishScanProgress();
    }
}

// Refresh is a different worker. It reports whether anything changed,
// but does not report a reliable track count. Only claim matching requests.
bool hook_run_source_refresh(uint32_t source) {
    bool tracked;
    {
        std::lock_guard<std::mutex> lock(g_scan_mutex);
        tracked = g_incremental && g_pending_scan_sources.erase(source) != 0;
    }
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (isPan115Source(base, source)) {
        if (tracked) {
            std::lock_guard<std::mutex> lock(g_scan_mutex);
            ++g_scan_completed;
            publishScanProgress();
        }
        return false;
    }
    tuneSqliteForBulkOp(base);

    ScanWriteContext write_ctx;
    write_ctx.source = source;
    write_ctx.skip_missing_deletes = false;
    write_ctx.dedup_entities = true;
    auto* prev_write = g_write_ctx;

    std::unique_ptr<ScanPrefetchContext> prefetch;
    std::unique_ptr<DirTreeCache> dir_cache;
    auto* prev_prefetch = g_prefetch_ctx;
    auto* prev_dir_cache = g_dir_cache;
    if (g_perf_hooks_ready.load(std::memory_order_acquire) && g_orig_read_dir && g_orig_open_decoder) {
        g_write_ctx = &write_ctx;
        dir_cache = std::make_unique<DirTreeCache>();
        dir_cache->buildForSource(base, source);
        if (dir_cache->valid) {
            g_dir_cache = dir_cache.get();
        }
        prefetch = std::make_unique<ScanPrefetchContext>();
        prefetch->base = base;
        prefetch->incremental = true;
        auto db = base ? *reinterpret_cast<uint8_t* const*>(base + 0x194bf08) : nullptr;
        auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
        auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
        if (connection) {
            std::string q = "SELECT guid FROM plist_music WHERE plist = " + std::to_string(source);
            queryHostSql(base, connection, q.c_str(),
                         [&](void* row, void* (*getCol)(void*, uint32_t)) {
                             prefetch->existing_guids.insert(hostFieldInt64(base, getCol(row, 0)));
                         });
        }
        g_prefetch_ctx = prefetch.get();
    }

    const bool changed = g_orig_run_source_refresh(source);

    g_prefetch_ctx = prev_prefetch;
    g_dir_cache = prev_dir_cache;
    prefetch.reset();
    dir_cache.reset();
    g_write_ctx = prev_write;

    if (tracked) {
        std::lock_guard<std::mutex> lock(g_scan_mutex);
        if (changed) ++g_changed_sources;
        ++g_scan_completed;
        LOGI("Music source refresh: %d/%d, changed: %d", g_scan_completed, g_scan_total, g_changed_sources);
        publishScanProgress();
    }
    return changed;
}

void hook_run_source_scan(uint32_t source, const void* paths, uint32_t show_progress_raw) {
    const bool show_progress = (show_progress_raw & 1u) != 0;
    bool tracked = false;
    if (show_progress && !paths) {
        std::lock_guard<std::mutex> lock(g_scan_mutex);
        tracked = !g_incremental && g_pending_scan_sources.erase(source) != 0;
    }
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (isPan115Source(base, source)) {
        if (tracked) {
            std::lock_guard<std::mutex> lock(g_scan_mutex);
            ++g_scan_completed;
            publishScanProgress();
        }
        return;
    }
    tuneSqliteForBulkOp(base);

    ScanWriteContext write_ctx;
    write_ctx.source = source;
    write_ctx.skip_missing_deletes = (paths == nullptr);
    write_ctx.dedup_entities = true;
    auto* prev_write = g_write_ctx;

    std::unique_ptr<ScanPrefetchContext> prefetch;
    std::unique_ptr<DirTreeCache> dir_cache;
    auto* prev_prefetch = g_prefetch_ctx;
    auto* prev_dir_cache = g_dir_cache;
    if (g_perf_hooks_ready.load(std::memory_order_acquire) && g_orig_read_dir && g_orig_open_decoder) {
        g_write_ctx = &write_ctx;
        if (!paths) {
            dir_cache = std::make_unique<DirTreeCache>();
            dir_cache->buildForSource(base, source);
            if (dir_cache->valid) {
                g_dir_cache = dir_cache.get();
            }
        }
        prefetch = std::make_unique<ScanPrefetchContext>();
        prefetch->base = base;
        prefetch->incremental = false;
        g_prefetch_ctx = prefetch.get();
    }

    if (!tracked) {
        g_orig_run_source_scan(source, paths, show_progress_raw);
        g_prefetch_ctx = prev_prefetch;
        g_dir_cache = prev_dir_cache;
        prefetch.reset();
        dir_cache.reset();
        g_write_ctx = prev_write;
        return;
    }
    uint32_t audio_files = 0;
    auto* previous = g_active_source_audio_files;
    g_active_source_audio_files = &audio_files;
    g_last_host_report = std::chrono::steady_clock::time_point{};
    g_orig_run_source_scan(source, paths, show_progress_raw);
    g_active_source_audio_files = previous;

    g_prefetch_ctx = prev_prefetch;
    g_dir_cache = prev_dir_cache;
    prefetch.reset();
    dir_cache.reset();
    g_write_ctx = prev_write;

    std::lock_guard<std::mutex> lock(g_scan_mutex);
    ++g_scan_completed;
    LOGI("Music source rescan progress: %d/%d, audio files: %lld",
         g_scan_completed, g_scan_total, static_cast<long long>(g_scan_audio_files));
    publishScanProgress();
}

struct ListNode {
    ListNode* next;
    ListNode* prev;
    void* value;
};

struct SubgroupHashEntry {
    int64_t guid;
    ListNode* subgroup_node;
    ListNode* track_node;
    SubgroupHashEntry* next;
};

static constexpr size_t kMaxListWalk = 200000;

class NeutronMutexGuard {
public:
    NeutronMutexGuard(uintptr_t base, const OffsetSet* offs) {
        if (!base || !offs || !offs->global_mutex_off) return;
        uintptr_t wrapper = base + offs->global_mutex_off;
        pthread_mutex_t* mtx = *reinterpret_cast<pthread_mutex_t* const*>(wrapper + 0x8);
        if (!mtx) return;
        if (pthread_mutex_lock(mtx) == 0) {
            mtx_ = mtx;
        }
    }

    ~NeutronMutexGuard() {
        if (mtx_) {
            pthread_mutex_unlock(mtx_);
        }
    }

    bool locked() const { return mtx_ != nullptr; }

    NeutronMutexGuard(const NeutronMutexGuard&) = delete;
    NeutronMutexGuard& operator=(const NeutronMutexGuard&) = delete;

private:
    pthread_mutex_t* mtx_ = nullptr;
};

uintptr_t getActivePlaylistPtr() {
    const OffsetSet* offs = g_matched_offsets;
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (!offs || !base || !offs->engine_ptr_off || !offs->active_plist_off) return 0;
    uintptr_t engine = *reinterpret_cast<const uintptr_t*>(base + offs->engine_ptr_off);
    if (!engine) return 0;
    return *reinterpret_cast<const uintptr_t*>(engine + offs->active_plist_off);
}

int64_t trackGuid(const void* track) {
    if (!track) return 0;
    return *reinterpret_cast<const int64_t*>(reinterpret_cast<const uint8_t*>(track) + 0x10);
}

void unlinkNode(ListNode* n) {
    if (!n || !n->prev || !n->next) return;
    n->prev->next = n->next;
    n->next->prev = n->prev;
    n->next = n;
    n->prev = n;
}

void insertBefore(ListNode* pos, ListNode* n) {
    if (!pos || !n || pos == n) return;
    ListNode* prev = pos->prev;
    n->next = pos;
    n->prev = prev;
    prev->next = n;
    pos->prev = n;
}

void insertAfter(ListNode* pos, ListNode* n) {
    if (!pos || !n || pos == n) return;
    ListNode* next = pos->next;
    n->prev = pos;
    n->next = next;
    next->prev = n;
    pos->next = n;
}

std::mt19937_64 makeSeededRng() {
    struct timespec mono{};
    struct timespec real{};
    clock_gettime(CLOCK_MONOTONIC, &mono);
    clock_gettime(CLOCK_REALTIME, &real);
    uint64_t seed = (static_cast<uint64_t>(mono.tv_nsec) << 32) ^
        static_cast<uint64_t>(mono.tv_sec) ^
        (static_cast<uint64_t>(real.tv_nsec) * 0x9e3779b97f4a7c15ULL);
    return std::mt19937_64(seed);
}

template <typename Fn>
void walkListNodes(ListNode* sentinel, Fn&& cb) {
    if (!sentinel) return;
    ListNode* cur = sentinel->next;
    size_t count = 0;
    while (cur && cur != sentinel && count < kMaxListWalk) {
        ListNode* next = cur->next;
        cb(cur);
        cur = next;
        ++count;
    }
}

using QueueTrackIdentities = std::unordered_map<void*, int64_t>;

uintptr_t laterPlaylist = 0;
int64_t laterPlaylistGuid = 0;
int laterPlaylistType = 0;
QueueTrackIdentities laterTracks;

ListNode* playLaterAnchor(ListNode* current, const ListNode* sentinel,
                              const QueueTrackIdentities& scheduled, QueueTrackIdentities* pending) {
    auto* anchor = current;
    while (anchor->next != sentinel) {
        auto* next = anchor->next;
        auto it = scheduled.find(next->value);
        if (it == scheduled.end() || it->second != trackGuid(next->value)) break;
        anchor = next;
        if (pending) pending->insert(*it);
    }
    return anchor;
}

ListNode* placeQueueEntryAfter(ListNode* anchor, ListNode* entry) {
    if (anchor->next != entry) {
        unlinkNode(entry);
        insertAfter(anchor, entry);
    }
    return entry;
}
ListNode* subgroupTracks(const ListNode* subgroup) {
    return reinterpret_cast<ListNode*>(reinterpret_cast<uintptr_t>(subgroup->value) + 0x20);
}

struct QueueCursor {
    ListNode* group = nullptr;
    ListNode* node = nullptr;
};

QueueCursor resolveLinearCursor(uintptr_t plist, const void* track) {
    QueueCursor result;
    if (!track) return result;
    auto* groups = reinterpret_cast<ListNode*>(plist + 0x70);
    auto* hostCursor = *reinterpret_cast<ListNode* const*>(plist + 0x88);
    walkListNodes(groups, [&](ListNode* group) {
        if (!group->value) return;
        walkListNodes(subgroupTracks(group), [&](ListNode* node) {
            if (node->value == track && (!result.node || node == hostCursor)) result = {group, node};
        });
    });
    return result;
}

bool isLaterQueue(uintptr_t plist) {
    return laterPlaylist == plist &&
        laterPlaylistGuid == *reinterpret_cast<const int64_t*>(plist + 0x28) &&
        laterPlaylistType == *reinterpret_cast<const int*>(plist + 0x38);
}

ListNode* appendedQueueTail(ListNode* sentinel, ListNode* previousTail, int64_t guid) {
    auto* tail = sentinel->prev;
    if (tail == sentinel || tail == previousTail || previousTail->next != tail ||
        tail->prev != previousTail || tail->next != sentinel) return nullptr;
    return trackGuid(tail->value) == guid ? tail : nullptr;
}

void pinPendingShuffleTracks(uintptr_t plist, ListNode* sentinel, ListNode* current) {
    if (!current || current == sentinel || !isLaterQueue(plist) || laterTracks.empty()) return;
    const auto linear = resolveLinearCursor(plist, current->value);
    if (!linear.node) return;
    auto* end = subgroupTracks(linear.group);
    auto* last = playLaterAnchor(linear.node, end, laterTracks, nullptr);
    if (last == linear.node) return;

    std::unordered_map<void*, ListNode*> shuffled;
    walkListNodes(sentinel, [&](ListNode* node) { shuffled.emplace(node->value, node); });
    auto* anchor = current;
    for (auto* node = linear.node; node != last;) {
        node = node->next;
        auto found = shuffled.find(node->value);
        if (found != shuffled.end()) anchor = placeQueueEntryAfter(anchor, found->second);
    }
}

void spliceUnplayedIntoShuffleList(uintptr_t plist, bool shuffleUnplayed) {
    ListNode* poolSent = reinterpret_cast<ListNode*>(plist + 0x98);
    ListNode* shufSent = reinterpret_cast<ListNode*>(plist + 0x138);
    if (poolSent->next == poolSent) return;

    std::unordered_set<void*> seenTracks;
    walkListNodes(shufSent, [&](ListNode* n) {
        if (n->value) seenTracks.insert(n->value);
    });

    std::vector<ListNode*> toAppend;
    walkListNodes(poolSent, [&](ListNode* n) {
        if (!n->value) return;
        if (seenTracks.insert(n->value).second) {
            unlinkNode(n);
            toAppend.push_back(n);
        }
    });

    if (shuffleUnplayed && toAppend.size() > 1) {
        auto rng = makeSeededRng();
        std::shuffle(toAppend.begin(), toAppend.end(), rng);
    }

    for (ListNode* n : toAppend) {
        insertBefore(shufSent, n);
    }

    auto** cursor = reinterpret_cast<ListNode**>(plist + 0x148);
    void* currentTrack = *reinterpret_cast<void* const*>(plist + 0xb0);
    if (!currentTrack) currentTrack = *reinterpret_cast<void* const*>(plist + 0xa8);
    ListNode* actual = nullptr;
    walkListNodes(shufSent, [&](ListNode* node) {
        if (node->value == currentTrack && (!actual || node == *cursor)) actual = node;
    });
    if (actual) {
        const bool establishedCursor = actual != *cursor;
        *cursor = actual;
        if (establishedCursor) pinPendingShuffleTracks(plist, shufSent, actual);
    } else if (!*cursor || *cursor == shufSent) {
        *cursor = shufSent->next;
    }
}

void installScanPerfHooks(uintptr_t base, const OffsetSet* offsets) {
    if (!supportsBpm(base, offsets)) return;
    static constexpr struct { uintptr_t offset; uint32_t code[4]; } sqlite_checks[] = {
        {0x51d240, {0xa9bd57f6u, 0xa9014ff4u, 0xa9027bfdu, 0x910083fdu}}, // query_cursor
        {0x522548, {0xf9400408u, 0x39400100u, 0xd65f03c0u, 0x00000000u}}, // row_is_valid
        {0x522568, {0xf9400408u, 0xb9400509u, 0x6b01013fu, 0x54000089u}}, // row_get_col
        {0x51ef68, {0xf9400408u, 0xf9400500u, 0xb4000040u, 0x143dea3fu}}, // field_int64
        {0x51ef38, {0xf9400408u, 0xf9400500u, 0xb4000040u, 0x143dec07u}}, // field_int32
        {0x51ef80, {0xf9400408u, 0xf9400500u, 0xd65f03c0u, 0x00000000u}}, // field_cstr
        {0x51aed0, {0xf81c0ff7u, 0xa90157f6u, 0xa9024ff4u, 0xa9037bfdu}}, // exec_sql
        {0x1c8cc8, {0xf81c0ff7u, 0xa90157f6u, 0xa9024ff4u, 0xa9037bfdu}}, // evict_dsp
        {0x1c95f8, {0xf81b0ff9u, 0xa9015ff8u, 0xa90257f6u, 0xa9034ff4u}}, // evict_bpm
        {0x3020c0, {0xb000b248u, 0xf946f108u, 0xf9541100u, 0xd65f03c0u}}, // get_dsp_mgr
        {0x3020d0, {0xb000b248u, 0xf946f108u, 0xf9542500u, 0xd65f03c0u}}, // get_bpm_mgr
        {0x2c2c08, {0xd10183ffu, 0xf9000bf9u, 0xa9025ff8u, 0xa90357f6u}}, // cancel_analysis
        {0x160c68, {0xd10143ffu, 0xf90013f7u, 0xa90257f6u, 0xa9034ff4u}}, // hash_path (first word check below)
    };
    bool sqlite_ok = true;
    for (size_t i = 0; i + 1 < sizeof(sqlite_checks) / sizeof(sqlite_checks[0]); ++i) {
        if (std::memcmp(reinterpret_cast<const void*>(base + sqlite_checks[i].offset),
                        sqlite_checks[i].code, sizeof(sqlite_checks[i].code)) != 0) {
            sqlite_ok = false;
            break;
        }
    }
    if (!sqlite_ok || *reinterpret_cast<const uint32_t*>(base + 0x160c68) != 0xd10143ffu) {
        LOGE("Scan perf hooks skipped: SQLite ABI mismatch");
        return;
    }
    g_sqlite_api_verified.store(true, std::memory_order_release);

    static constexpr uint32_t kClearDirList[4] = {0xd10143ffu, 0xa9015ff8u, 0xa90257f6u, 0xa9034ff4u};
    static constexpr uint32_t kInsertDirEntry[4] = {0xd10183ffu, 0xf90013f7u, 0xa90357f6u, 0xa9044ff4u};
    if (std::memcmp(reinterpret_cast<const void*>(base + 0x149e858), kClearDirList, 16) == 0 &&
        std::memcmp(reinterpret_cast<const void*>(base + 0x149e660), kInsertDirEntry, 16) == 0) {
        g_dir_helpers_verified.store(true, std::memory_order_release);
    }

    auto tryHook = [&](uintptr_t off, const uint32_t expected[4], void* rep, void** orig) -> bool {
        if (std::memcmp(reinterpret_cast<const void*>(base + off), expected, 16) != 0) {
            return false;
        }
        return installHook16(base + off, rep, orig, expected[0]);
    };

    static constexpr uint32_t kOrphanCleanup[4] = {0xd104c3ffu, 0xfd0063e8u, 0xa90d6ffcu, 0xa90e67fau};
    static constexpr uint32_t kHasEntity[4] = {0xd10103ffu, 0xa9024ff4u, 0xa9037bfdu, 0x9100c3fdu};
    static constexpr uint32_t kRemoveOrphans[4] = {0xd10203ffu, 0xa9026ffcu, 0xa90367fau, 0xa9045ff8u};
    static constexpr uint32_t kDeleteMusic[4] = {0xd10143ffu, 0xa90257f6u, 0xa9034ff4u, 0xa9047bfdu};
    static constexpr uint32_t kUpsertStd[4] = {0xd10103ffu, 0xf9000bf5u, 0xa9024ff4u, 0xa9037bfdu};
    static constexpr uint32_t kUpsertAlbum[4] = {0xd10143ffu, 0xf9000bf7u, 0xa90257f6u, 0xa9034ff4u};
    static constexpr uint32_t kReadDir[4] = {0xd10103ffu, 0xa90157f6u, 0xa9024ff4u, 0xa9037bfdu};
    static constexpr uint32_t kOpenDecoder[4] = {0xd10283ffu, 0xa90567fau, 0xa9065ff8u, 0xa90757f6u};

    bool ok_orphan =
        tryHook(0x19a7d8, kHasEntity, reinterpret_cast<void*>(hook_has_artist), reinterpret_cast<void**>(&g_orig_has_artist)) &&
        tryHook(0x199b18, kHasEntity, reinterpret_cast<void*>(hook_has_composer), reinterpret_cast<void**>(&g_orig_has_composer)) &&
        tryHook(0x19c4c0, kHasEntity, reinterpret_cast<void*>(hook_has_album), reinterpret_cast<void**>(&g_orig_has_album)) &&
        tryHook(0x199690, kHasEntity, reinterpret_cast<void*>(hook_has_genre), reinterpret_cast<void**>(&g_orig_has_genre)) &&
        tryHook(0x1a1960, kOrphanCleanup, reinterpret_cast<void*>(hook_orphan_cleanup), reinterpret_cast<void**>(&g_orig_orphan_cleanup));

    bool ok_wipe = tryHook(0x1a1420, kRemoveOrphans, reinterpret_cast<void*>(hook_remove_orphans),
                           reinterpret_cast<void**>(&g_orig_remove_orphans));

    bool ok_dedup =
        tryHook(0x195668, kDeleteMusic, reinterpret_cast<void*>(hook_delete_music_details), reinterpret_cast<void**>(&g_orig_delete_music_details)) &&
        tryHook(0x193b88, kUpsertStd, reinterpret_cast<void*>(hook_delete_plist_music), reinterpret_cast<void**>(&g_orig_delete_plist_music)) &&
        tryHook(0x1957a8, kUpsertStd, reinterpret_cast<void*>(hook_upsert_artist), reinterpret_cast<void**>(&g_orig_upsert_artist)) &&
        tryHook(0x1958d0, kUpsertStd, reinterpret_cast<void*>(hook_upsert_album_artist), reinterpret_cast<void**>(&g_orig_upsert_album_artist)) &&
        tryHook(0x195bc0, kUpsertStd, reinterpret_cast<void*>(hook_upsert_composer), reinterpret_cast<void**>(&g_orig_upsert_composer)) &&
        tryHook(0x195cf0, kUpsertStd, reinterpret_cast<void*>(hook_upsert_album_composer), reinterpret_cast<void**>(&g_orig_upsert_album_composer)) &&
        tryHook(0x195db0, kUpsertAlbum, reinterpret_cast<void*>(hook_upsert_album), reinterpret_cast<void**>(&g_orig_upsert_album)) &&
        tryHook(0x195ef8, kUpsertStd, reinterpret_cast<void*>(hook_upsert_genre), reinterpret_cast<void**>(&g_orig_upsert_genre));

    bool ok_prefetch =
        tryHook(0x150138, kOpenDecoder, reinterpret_cast<void*>(hook_open_decoder), reinterpret_cast<void**>(&g_orig_open_decoder)) &&
        tryHook(0x49d0e8, kReadDir, reinterpret_cast<void*>(hook_read_dir), reinterpret_cast<void**>(&g_orig_read_dir));

    LOGI("Scan perf hooks installed: orphan=%d wipe=%d dedup=%d prefetch=%d dircache=%d",
         ok_orphan ? 1 : 0, ok_wipe ? 1 : 0, ok_dedup ? 1 : 0, ok_prefetch ? 1 : 0,
         g_dir_helpers_verified.load(std::memory_order_acquire) ? 1 : 0);
}

void installQueueRestoration(uintptr_t base);

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeInstall(JNIEnv* env, jclass clazz) {
    if (g_installed.load(std::memory_order_acquire)) {
        return JNI_TRUE;
    }
    if (!g_jvm) {
        env->GetJavaVM(&g_jvm);
    }
    if (!g_hook_entry_cls) {
        g_hook_entry_cls = static_cast<jclass>(env->NewGlobalRef(clazz));
    }
    if (!g_on_lyrics_state_mid) {
        g_on_lyrics_state_mid = env->GetStaticMethodID(g_hook_entry_cls, "onNativeLyricsOpenChanged", "(Z)V");
        if (!g_on_lyrics_state_mid) {
            LOGE("Failed to resolve onNativeLyricsOpenChanged(Z)V");
            return JNI_FALSE;
        }
    }

    PhdrResult phdr;
    dl_iterate_phdr(phdrCb, &phdr);
    if (!phdr.base) {
        LOGE("libneutronmp.so not loaded yet");
        return JNI_FALSE;
    }

    const OffsetSet* matched = nullptr;
    for (const auto& cand : kKnownVersions) {
        uint32_t p0 = *reinterpret_cast<const uint32_t*>(phdr.base + cand.ctor);
        uint32_t p1 = *reinterpret_cast<const uint32_t*>(phdr.base + cand.dtor_base);
        uint32_t p2 = *reinterpret_cast<const uint32_t*>(phdr.base + cand.dtor_del);
        if (p0 == 0xa9bd57f6 && p1 == 0xf81d0ff5 && p2 == 0xf81d0ff5) {
            matched = &cand;
            break;
        }
    }
    if (!matched) {
        LOGE("Unsupported libneutronmp.so version at base 0x%lx", static_cast<unsigned long>(phdr.base));
        return JNI_FALSE;
    }

    bool ok_ctor = installHook16(
        phdr.base + matched->ctor,
        reinterpret_cast<void*>(hook_ctor),
        reinterpret_cast<void**>(&g_orig_ctor),
        0xa9bd57f6
    );
    bool ok_base = installHook16(
        phdr.base + matched->dtor_base,
        reinterpret_cast<void*>(hook_dtor_base),
        reinterpret_cast<void**>(&g_orig_dtor_base),
        0xf81d0ff5
    );
    bool ok_del = installHook16(
        phdr.base + matched->dtor_del,
        reinterpret_cast<void*>(hook_dtor_del),
        reinterpret_cast<void**>(&g_orig_dtor_del),
        0xf81d0ff5
    );
    bool ok_btn = false;
    if (matched->lyrics_btn != 0) {
        ok_btn = installHook16(
            phdr.base + matched->lyrics_btn,
            reinterpret_cast<void*>(hook_lyrics_btn),
            reinterpret_cast<void**>(&g_orig_lyrics_btn),
            0xa9bf7bfd
        );
    }
    LOGI("Hooks installed (%s) at base 0x%lx: ctor=%d dtor_base=%d dtor_del=%d lyrics_btn=%d",
         matched->version_label, static_cast<unsigned long>(phdr.base),
         ok_ctor ? 1 : 0, ok_base ? 1 : 0, ok_del ? 1 : 0, ok_btn ? 1 : 0);

    if (ok_ctor && ok_base && ok_del) {
        if (matched->run_source_scan) {
            g_on_scan_progress_mid = env->GetStaticMethodID(g_hook_entry_cls, "onNativeLibraryScanProgress", "(IIJI)V");
            if (!g_on_scan_progress_mid && env->ExceptionCheck()) env->ExceptionClear();
            g_on_meta_progress_mid = env->GetStaticMethodID(g_hook_entry_cls, "onNativeMetadataRefreshProgress", "(III)V");
            if (!g_on_meta_progress_mid && env->ExceptionCheck()) env->ExceptionClear();
            static constexpr uint32_t refresh_entry[] = {0xfc190fe8u, 0xa9016ffcu, 0xa90267fau, 0xa9035ff8u};
            const uintptr_t refresh = phdr.base + matched->run_source_refresh;
            if (g_on_scan_progress_mid && matched->run_source_refresh &&
                std::memcmp(reinterpret_cast<const void*>(refresh), refresh_entry, sizeof(refresh_entry)) == 0) {
                installHook16(refresh, reinterpret_cast<void*>(hook_run_source_refresh),
                              reinterpret_cast<void**>(&g_orig_run_source_refresh), refresh_entry[0]);
            }
            static constexpr uint32_t expected[] = {0xd10683ffu, 0xfd009be8u, 0xa9146ffcu, 0xa91567fau};
            const uintptr_t target = phdr.base + matched->run_source_scan;
            if (g_on_scan_progress_mid &&
                std::memcmp(reinterpret_cast<const void*>(target), expected, sizeof(expected)) == 0) {
                static constexpr uint32_t expected_counts[] = {0xf81a0ffbu, 0xa90167fau, 0xa9025ff8u, 0xa90357f6u};
                const uintptr_t report = phdr.base + matched->report_scan_counts;
                if (matched->report_scan_counts &&
                    std::memcmp(reinterpret_cast<const void*>(report), expected_counts, sizeof(expected_counts)) == 0) {
                    installHook16(report, reinterpret_cast<void*>(hook_report_scan_counts),
                                  reinterpret_cast<void**>(&g_orig_report_scan_counts), expected_counts[0]);
                }
                installHook16(target, reinterpret_cast<void*>(hook_run_source_scan),
                              reinterpret_cast<void**>(&g_orig_run_source_scan), expected[0]);
            }
        }
        installAnalysisObservers(phdr.base, matched);
        installScanPerfHooks(phdr.base, matched);
        g_matched_offsets = matched;
        g_lib_base.store(phdr.base, std::memory_order_release);
        installQueueRestoration(phdr.base);
        g_perf_hooks_ready.store(true, std::memory_order_release);
        g_installed.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

// Neutron 2.30.1 arm64. The analysis dialog uses distinct workers for BPM
// and normalization. Let the host own both queues and their SQLite updates.
namespace {
std::mutex g_loopback_net_mu;
unsigned g_loopback_net_refcount[2] = {};
bool g_loopback_net_forced[2] = {};

bool supportsLoopbackNetworkAnalysis(uintptr_t base) {
    static constexpr uint32_t code[] = {0x9103c313u, 0xb9400268u, 0x885ffe69u, 0x350000c9u};
    return std::memcmp(reinterpret_cast<const void*>(base + 0x2c0d78), code, sizeof(code)) == 0;
}

std::atomic<uint32_t>& workerNetworkFlag(uint8_t* worker) {
    static_assert(sizeof(std::atomic<uint32_t>) == 4 && std::atomic<uint32_t>::is_always_lock_free);
    return *reinterpret_cast<std::atomic<uint32_t>*>(worker + 0xf0);
}

uint8_t* analysisWorker(uintptr_t base, uint8_t* engine, int slot, bool create) {
    auto worker = *reinterpret_cast<uint8_t* const*>(engine + (slot ? 0x2820 : 0x2848));
    if (!worker && create) {
        worker = reinterpret_cast<uint8_t* (*)(void*)>(base + (slot ? 0x301040 : 0x3010c0))(engine);
    }
    return worker;
}

bool supportsBpm(uintptr_t base, const OffsetSet* offsets) {
    if (!base || !offsets || std::strcmp(offsets->version_label, "2.30.1") != 0) return false;
    static constexpr struct { uintptr_t offset; uint32_t code[4]; } checks[] = {
        {0x3010c8, {0x910043fd, 0xaa0003f3, 0xf9542660, 0xb5000240}}, // engine + 0x2848
        {0x2385f8, {0x9100a3e3, 0x320003e7, 0x2a1f03e6, 0x940225dd}}, // BPM call site
        {0x2c1d78, {0xd10283ff, 0xa9046ffc, 0xa90567fa, 0xa9065ff8}},
        {0x2c0c40, {0x910043fd, 0xaa0003f3, 0x91014274, 0xb9400288}},
        {0x2c28d0, {0xa9027bfd, 0x910083fd, 0xaa0003f3, 0x91021274}},
        {0x1c9098, {0xaa0103f4, 0x97ffff79, 0xaa0003f5, 0x910022b3}},
        {0x12f4344, {0xa9bd7bfd, 0x910003fd, 0xa90153f3, 0xaa0003f4}},
        {0x12f4b5c, {0xa9bd7bfd, 0x910003fd, 0xa90153f3, 0xf9400002}},
    };
    for (const auto& check : checks) {
        if (std::memcmp(reinterpret_cast<const void*>(base + check.offset),
                        check.code, sizeof(check.code))) return false;
    }
    return true;
}
}

// Read through the same getter as the dialog (0x238fb4), without waiting for
// the native writer to commit its asynchronous database updates.
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeReadBpms(JNIEnv* env, jclass, jlongArray ids) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsBpm(base, offsets) || !ids) return nullptr;
    const jsize size = env->GetArrayLength(ids);
    if (size < 1) return nullptr;
    std::vector<jlong> guids(size);
    std::vector<jint> values(size);
    env->GetLongArrayRegion(ids, 0, size, guids.data());
    if (env->ExceptionCheck()) return nullptr;
    using Lookup = const int* (*)(void*, int64_t);
    auto lookup = reinterpret_cast<Lookup>(base + 0x1c9088);
    bool empty = false;
    for (jsize start = 0; start < size && !empty; start += 2048) {
        NeutronMutexGuard lock(base, offsets);
        if (!lock.locked()) return nullptr;
        auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
        if (!db || !*reinterpret_cast<void* const*>(db + 0x5d8)) return nullptr;
        for (jsize i = start; i < std::min(size, start + 2048); ++i) {
            const int* value = lookup(db, guids[i]);
            if (value && *value > 0) values[i] = *value;
            // An empty host map causes every lookup to reload the whole table.
            if (!i && !value && !*reinterpret_cast<const size_t*>(db + 0x438)) {
                empty = true;
                break;
            }
        }
    }
    auto result = env->NewIntArray(size);
    if (result) env->SetIntArrayRegion(result, 0, size, values.data());
    return result;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeTakeAnalysis(JNIEnv* env, jclass, jlong guid) {
    std::lock_guard<std::mutex> lock(g_analysis_mutex);
    if (!guid || guid != g_analysis_guid) return nullptr;
    g_analysis_guid = 0;
    if (g_analysis_mode == 0) g_metrics.resize(1);
    if (g_metrics.empty() || !(g_analysis_result > 0)) return nullptr;
    g_metrics[0] = g_analysis_result;
    auto result = env->NewDoubleArray(g_metrics.size());
    if (result) env->SetDoubleArrayRegion(result, 0, g_metrics.size(), g_metrics.data());
    return result;
}

static int gainMode(const uint8_t* engine) {
    return engine[0x98d] ? 2 : (engine[0x98c] ? 1 : 0);
}

namespace {
struct alignas(16) ShadowCancelEvent {
    uint8_t padding[0x30]{};
    pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
    uint8_t active = 1;

    ~ShadowCancelEvent() { pthread_mutex_destroy(&mutex); }

    void cancel() {
        pthread_mutex_lock(&mutex);
        active = 0;
        pthread_mutex_unlock(&mutex);
    }
};
static_assert(offsetof(ShadowCancelEvent, mutex) == 0x30);
static_assert(offsetof(ShadowCancelEvent, active) == 0x58);

struct alignas(16) ShadowWorker {
    uint8_t before_event[0x48]{};
    ShadowCancelEvent* cancel_event;
    uint8_t before_progress[0x10]{};
    int64_t progress[4]{};
    std::atomic<uint32_t> spinlock{0};
    uint8_t before_flags[0x6c]{};
    std::atomic<uint32_t> allow_network{0};
    std::atomic<uint32_t> cancel_is_delete{1};
};
static_assert(sizeof(ShadowWorker) == 0x100);
static_assert(offsetof(ShadowWorker, cancel_event) == 0x48);
static_assert(offsetof(ShadowWorker, progress) == 0x60);
static_assert(offsetof(ShadowWorker, spinlock) == 0x80);
static_assert(offsetof(ShadowWorker, allow_network) == 0xf0);
static_assert(offsetof(ShadowWorker, cancel_is_delete) == 0xf4);

// The host allocates 0xa78 bytes. Align the instance separately since aligning
// the type to 16 would round its size up to 0xa80.
struct ShadowJob {
    int64_t guid;
    uint8_t before_flags[0xa68]{};
    uint8_t ngain = 0;
    uint8_t dcoff = 0;
};
static_assert(sizeof(ShadowJob) == 0xa78);
static_assert(offsetof(ShadowJob, guid) == 0);
static_assert(offsetof(ShadowJob, ngain) == 0xa70);
static_assert(offsetof(ShadowJob, dcoff) == 0xa71);

struct alignas(8) GainCallbackCtx {
    uintptr_t vtable;
    const ShadowJob* job;
    uint8_t r128;
    float out_gain = 1.0f;
    float out_dc = 0.0f;
};
static_assert(offsetof(GainCallbackCtx, vtable) == 0);
static_assert(offsetof(GainCallbackCtx, job) == 8);
static_assert(offsetof(GainCallbackCtx, r128) == 0x10);
static_assert(offsetof(GainCallbackCtx, out_gain) == 0x14);
static_assert(offsetof(GainCallbackCtx, out_dc) == 0x18);

struct alignas(8) BpmCallbackCtx {
    uintptr_t vtable;
    const ShadowJob* job;
    int32_t out_bpm = 0;
};
static_assert(offsetof(BpmCallbackCtx, vtable) == 0);
static_assert(offsetof(BpmCallbackCtx, job) == 8);
static_assert(offsetof(BpmCallbackCtx, out_bpm) == 0x10);

bool supportsParallelAnalysis(uintptr_t base, const OffsetSet* offsets) {
    if (!base || !offsets || !g_orig_save_dsp || !g_orig_save_bpm || !g_finish32 || !g_finish64) {
        return false;
    }
    static std::atomic<int> cached{-1};
    const int result = cached.load(std::memory_order_acquire);
    if (result >= 0) return result == 1;
    static constexpr struct { uintptr_t offset; uint32_t code[4]; } checks[] = {
        {0x2c0d18, {0xa9ba6ffcu, 0xa90167fau, 0xa9025ff8u, 0xa90357f6u}},
        {0x2c0d78, {0x9103c313u, 0xb9400268u, 0x885ffe69u, 0x350000c9u}},
        {0x2c1464, {0xf9402be8u, 0xf9402516u, 0x9100c2c0u, 0xf9000be0u}},
        {0x2c1718, {0xf9402be8u, 0x9103d108u, 0xb9400109u, 0x885ffd0au}},
        {0x2c1c68, {0xb8438ec8u, 0x7100011fu, 0xaa1303e0u, 0xaa1503e4u}},
        {0x2c3b90, {0xa9be4ff4u, 0xa9017bfdu, 0x910043fdu, 0xaa0103f4u}},
        {0x2c3d60, {0xa9bd57f6u, 0xa9014ff4u, 0xa9027bfdu, 0x910083fdu}},
        {0x3335a8, {0x3100043fu, 0x540001c0u, 0xf954400au, 0x2a0103e9u}},
        {0x111ec0, {0xd10143ffu, 0xa9015ff8u, 0xa90257f6u, 0xa9034ff4u}},
        {0x352850, {0xa9bc5ff8u, 0xa90157f6u, 0xa9024ff4u, 0xa9037bfdu}},
    };
    const bool supported = supportsBpm(base, offsets) &&
        std::all_of(std::begin(checks), std::end(checks), [base](const auto& check) {
            return !std::memcmp(reinterpret_cast<const void*>(base + check.offset),
                                check.code, sizeof(check.code));
        }) &&
        *reinterpret_cast<const uintptr_t*>(base + 0x18d3da0) == base + 0x2c3b90 &&
        *reinterpret_cast<const uintptr_t*>(base + 0x18d3dc8) == base + 0x2c3d60;
    cached.store(supported, std::memory_order_release);
    return supported;
}

struct EqPresetRef {
    void* ptr = nullptr;
    ~EqPresetRef() noexcept {}
};

[[gnu::noinline]] bool lookupEqPresetLocked(uintptr_t base, uint8_t* engine, int preset,
                                           uint8_t (&eq_data)[0xa38]) {
    using Lookup = EqPresetRef (*)(void*, int);
    EqPresetRef holder = reinterpret_cast<Lookup>(base + 0x3335a8)(engine, preset);
    if (!holder.ptr) return false;
    const auto data = *reinterpret_cast<const uint8_t* const*>(holder.ptr);
    if (data) std::memcpy(eq_data, data + 0x30, sizeof(eq_data));
    // 0x2c2090 loads the returned pointer into x0 before calling 0x111ec0.
    reinterpret_cast<void (*)(void*)>(base + 0x111ec0)(holder.ptr);
    return data != nullptr;
}

std::mutex g_parallel_cancel_mutex;
std::unordered_set<ShadowCancelEvent*> g_active_shadow_events;
std::atomic<uint64_t> g_parallel_cancel_gen{0};
std::mutex g_db_commit_mutex;

class ShadowEventRegistration {
public:
    ShadowEventRegistration(ShadowCancelEvent& event, uint64_t generation) : event_(event) {
        std::lock_guard<std::mutex> lock(g_parallel_cancel_mutex);
        registered_ = g_parallel_cancel_gen.load(std::memory_order_acquire) == generation;
        if (registered_) g_active_shadow_events.insert(&event_);
        else event_.cancel();
    }

    ~ShadowEventRegistration() {
        if (!registered_) return;
        std::lock_guard<std::mutex> lock(g_parallel_cancel_mutex);
        g_active_shadow_events.erase(&event_);
    }

    bool registered() const { return registered_; }

private:
    ShadowCancelEvent& event_;
    bool registered_;
};

class ParallelMetricsBinding {
public:
    explicit ParallelMetricsBinding(ParallelMetricsSlot& slot) { g_tls_metrics = &slot; }
    ~ParallelMetricsBinding() { g_tls_metrics = nullptr; }
};

int analyzeTrackParallel(uintptr_t base, const OffsetSet* offsets, uint64_t start_gen,
                         int64_t guid, const std::vector<char>& path, int mode, int64_t album,
                         int genre, int64_t directory, bool allow_network, ParallelMetricsSlot& slot) {
    const auto cancelled = [start_gen] {
        return g_parallel_cancel_gen.load(std::memory_order_acquire) != start_gen;
    };
    alignas(16) uint8_t eq_data[0xa38];
    bool has_eq = false;
    alignas(16) ShadowJob job{};
    job.guid = guid;
    {
        NeutronMutexGuard lock(base, offsets);
        if (!lock.locked()) return -1;
        auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
        auto db = *reinterpret_cast<void* const*>(base + 0x194bf08);
        if (!engine || !db) return -1;
        if (cancelled()) return 1;
        if (mode) {
            if (mode != gainMode(engine)) return -2;
            job.ngain = 1;
            job.dcoff = engine[0x98e];
            struct Binding { int type; int64_t guid; int preset; } binding{0, 0, -1};
            using Resolve = bool (*)(void*, int64_t, uint64_t, int64_t, Binding*);
            if (reinterpret_cast<Resolve>(base + 0x1d1f40)(
                    db, album, static_cast<uint32_t>(genre), directory, &binding) && binding.preset >= 0) {
                has_eq = lookupEqPresetLocked(base, engine, binding.preset, eq_data);
            }
        }
    }

    GainCallbackCtx gain{base + 0x18d3d90, &job, static_cast<uint8_t>(mode == 2)};
    BpmCallbackCtx bpm{base + 0x18d3db8, &job};
    int reason = 0;
    bool ok;
    {
        ShadowCancelEvent event;
        ShadowEventRegistration registration(event, start_gen);
        if (!registration.registered()) return 1;
        ShadowWorker worker{};
        worker.cancel_event = &event;
        worker.allow_network.store(allow_network ? 1 : 0, std::memory_order_relaxed);
        const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;
        const char* name = empty;
        using AssignBytes = void* (*)(const char**, const char*, size_t);
        using AssignString = void* (*)(const char**, const char* const*);
        reinterpret_cast<AssignBytes>(base + 0x12f4344)(&name, path.data(), path.size());
        const int64_t region[3]{};
        using Decode = bool (*)(ShadowWorker*, const char* const*, const int64_t*,
                                const uint8_t*, void*, int*);
        {
            ParallelMetricsBinding binding(slot);
            ok = reinterpret_cast<Decode>(base + 0x2c0d18)(
                &worker, &name, region, has_eq ? eq_data : nullptr,
                mode ? static_cast<void*>(&gain) : static_cast<void*>(&bpm), &reason);
        }
        reinterpret_cast<AssignString>(base + 0x12f4b5c)(&name, &empty);
    }
    if (reason == 4 || reason == 1 || cancelled()) return 1;
    if (reason == 2) return -4;
    if (!ok) return -1;
    if (mode) {
        if (!(gain.out_gain > 0) || !std::isfinite(gain.out_gain) || slot.metrics.size() < 3) return -1;
    } else if (bpm.out_bpm <= 0 || bpm.out_bpm > 65535) {
        return -1;
    }

    std::lock_guard<std::mutex> commit(g_db_commit_mutex);
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return -1;
    if (cancelled()) return 1;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    auto db = *reinterpret_cast<void* const*>(base + 0x194bf08);
    if (!engine || !db) return -1;
    using Notify = void (*)(void*, int64_t, int, int, int);
    auto notify = reinterpret_cast<Notify>(base + 0x352850);
    if (mode) {
        if (mode != gainMode(engine)) return -2;
        if (!g_orig_save_dsp(db, guid, gain.out_gain, gain.out_dc, mode == 2)) return -1;
        notify(engine, guid, 1, 1, 0);
        slot.metrics[0] = gain.out_gain;
    } else {
        if (!g_orig_save_bpm(db, guid, bpm.out_bpm)) return -1;
        notify(engine, guid, 0, 1, bpm.out_bpm);
        slot.metrics = {static_cast<double>(bpm.out_bpm)};
    }
    return 0;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeSupportsParallelAnalysis(JNIEnv*, jclass) {
    const auto base = g_lib_base.load(std::memory_order_acquire);
    return base && supportsParallelAnalysis(base, g_matched_offsets) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeCancelParallelAnalysis(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_parallel_cancel_mutex);
    g_parallel_cancel_gen.fetch_add(1, std::memory_order_acq_rel);
    for (auto event : g_active_shadow_events) event->cancel();
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeAnalyzeTrackParallel(
        JNIEnv* env, jclass, jlong guid, jbyteArray path, jint mode, jlong album,
        jint genre, jlong directory, jboolean allow_network, jintArray out_status) {
    const auto start_gen = g_parallel_cancel_gen.load(std::memory_order_acquire);
    if (!out_status || env->GetArrayLength(out_status) < 1) return nullptr;
    jint status = -1;
    env->SetIntArrayRegion(out_status, 0, 1, &status);
    const auto base = g_lib_base.load(std::memory_order_acquire);
    if (!base || !guid || !path || mode < 0 || mode > 2) return nullptr;
    const auto offsets = g_matched_offsets;
    if (!supportsParallelAnalysis(base, offsets)) return nullptr;
    const auto size = env->GetArrayLength(path);
    if (size <= 0 || size >= 4096) return nullptr;
    std::vector<char> utf8(size);
    env->GetByteArrayRegion(path, 0, size, reinterpret_cast<jbyte*>(utf8.data()));
    if (env->ExceptionCheck() || std::memchr(utf8.data(), 0, size)) return nullptr;
    const std::string_view name(utf8.data(), utf8.size());
    const bool loopback = name.find("http://127.0.0.1:") == 0 && name.find("/p115/") != name.npos;
    ParallelMetricsSlot slot{guid, mode, {}};
    status = analyzeTrackParallel(base, offsets, start_gen, guid, utf8, mode, album, genre,
                                  directory, allow_network == JNI_TRUE && loopback, slot);
    env->SetIntArrayRegion(out_status, 0, 1, &status);
    if (status != 0) return nullptr;
    const auto length = static_cast<jsize>(slot.metrics.size());
    auto result = env->NewDoubleArray(length);
    if (result) env->SetDoubleArrayRegion(result, 0, length, slot.metrics.data());
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeGainMode(JNIEnv*, jclass) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!base || !g_orig_save_dsp) return -1;
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return -1;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    return engine ? gainMode(engine) : -1;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeSetPlaybackGainEnabled(JNIEnv*, jclass, jboolean enabled) {
    const bool value = enabled == JNI_TRUE;
    if (g_playback_gain_enabled.exchange(value, std::memory_order_acq_rel) == value) return;
    LOGI("Playback gain enabled=%d", value);
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!base || !offsets || !g_orig_resolve_playback_gain) return;
    static constexpr uint32_t applyCode[] = {0x12000028u, 0x39229008u};
    const uintptr_t apply = base + 0x30ff28;
    if (std::memcmp(reinterpret_cast<const void*>(apply), applyCode, sizeof(applyCode)) != 0) return;
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    if (!engine) return;
    using ApplyReplayGainFn = void (*)(uint8_t*, int);
    reinterpret_cast<ApplyReplayGainFn>(apply)(engine, engine[0x8a4] ? 1 : 0);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeSetLoopbackNetworkAnalysis(
        JNIEnv*, jclass, jint mode, jboolean enable) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsBpm(base, offsets) || !supportsLoopbackNetworkAnalysis(base)) return JNI_FALSE;
    const int slot = mode == 0 ? 0 : 1;
    std::lock_guard<std::mutex> guard(g_loopback_net_mu);
    auto& refs = g_loopback_net_refcount[slot];
    auto& forced = g_loopback_net_forced[slot];
    if (enable != JNI_TRUE) {
        if (refs == 0 || --refs != 0 || !forced) return JNI_TRUE;
        forced = false;
    }
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return JNI_FALSE;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    auto worker = engine ? analysisWorker(base, engine, slot, enable == JNI_TRUE) : nullptr;
    if (enable == JNI_TRUE) {
        if (!worker || *reinterpret_cast<const int*>(worker + 0x40) != (slot ? 0 : 1)) return JNI_FALSE;
        auto& flag = workerNetworkFlag(worker);
        const bool first = ++refs == 1;
        const bool disabled = flag.load(std::memory_order_acquire) == 0;
        if (first) forced = disabled;
        if (disabled) flag.store(1, std::memory_order_release);
    } else {
        if (worker) workerNetworkFlag(worker).store(0, std::memory_order_release);
    }
    return JNI_TRUE;
}

// With a null path just read the remaining count (including the active job).
extern "C" JNIEXPORT jint JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeAnalysis(JNIEnv* env, jclass, jlong guid, jbyteArray path,
        jint mode, jlong album, jint genre, jlong directory) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsBpm(base, offsets) || mode < 0 || mode > 2 || (mode ? !g_orig_save_dsp : !g_orig_save_bpm)) return -1;
    std::vector<char> utf8;
    if (path) {
        const jsize size = env->GetArrayLength(path);
        if (!guid || size <= 0 || size >= 4096) return -1;
        utf8.resize(size);
        env->GetByteArrayRegion(path, 0, size, reinterpret_cast<jbyte*>(utf8.data()));
        if (env->ExceptionCheck() || std::memchr(utf8.data(), 0, size)) return -1;
    }
    const int slot = mode == 0 ? 0 : 1;
    std::unique_lock<std::mutex> loopbackLock(g_loopback_net_mu, std::defer_lock);
    if (!utf8.empty()) {
        constexpr std::string_view prefix = "http://127.0.0.1:";
        const std::string_view name(utf8.data(), utf8.size());
        if (name.compare(0, prefix.size(), prefix) == 0 && name.find("/p115/") != name.npos &&
            supportsLoopbackNetworkAnalysis(base)) loopbackLock.lock();
    }
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return -1;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    auto db = *reinterpret_cast<void* const*>(base + 0x194bf08);
    if (!engine || !db) return -1;
    if (mode && path && mode != gainMode(engine)) return -2;
    auto worker = analysisWorker(base, engine, slot, path != nullptr);
    if (!worker && !path) return 0;
    if (!worker || *reinterpret_cast<const int*>(worker + 0x40) != (mode ? 0 : 1)) return -1;
    auto remaining = reinterpret_cast<int (*)(void*)>(base + 0x2c28c8);
    if (path) {
        int preset = -1;
        if (remaining(worker) != 0) return -3;
        if (mode) {
            // Follow the dialog's album / genre / directory bindings. Without
            // a binding -1 selects the engine's flat preset, without binding an EQ.
            struct Binding { int type; int64_t guid; int preset; } binding{0, 0, -1};
            using Resolve = bool (*)(void*, int64_t, uint64_t, int64_t, Binding*);
            if (reinterpret_cast<Resolve>(base + 0x1d1f40)(
                    db, album, static_cast<uint32_t>(genre), directory, &binding)) {
                preset = binding.preset;
            }
        }
        {
            std::lock_guard<std::mutex> guard(g_analysis_mutex);
            g_analysis_guid = guid;
            g_analysis_mode = mode;
            g_analysis_result = 0;
            g_metrics.clear();
        }
        // The host uses the old GNU COW string ABI. Use its assign operations
        // both to build the path and to release our reference after enqueue.
        const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;
        const char* name = empty;
        using AssignBytes = void* (*)(const char**, const char*, size_t);
        using AssignString = void* (*)(const char**, const char* const*);
        reinterpret_cast<AssignBytes>(base + 0x12f4344)(&name, utf8.data(), utf8.size());
        const int64_t wholeTrack[3] = {};
        using Enqueue = void (*)(void*, int64_t, const char* const*, const int64_t*,
                                 int, bool, bool, bool, int, void*);
        if (loopbackLock.owns_lock() && g_loopback_net_refcount[slot] > 0) {
            workerNetworkFlag(worker).store(1, std::memory_order_release);
        }
        reinterpret_cast<Enqueue>(base + 0x2c1d78)(
            worker, guid, &name, wholeTrack, preset, mode != 0, mode && engine[0x98e], true, 0, nullptr);
        reinterpret_cast<AssignString>(base + 0x12f4b5c)(&name, &empty);
        reinterpret_cast<void (*)(void*)>(base + 0x2c0c38)(worker);
    }
    return remaining(worker);
}

namespace {
struct PendingStatement {
    PendingStatement* next;
    PendingStatement* previous;
    const char** sql;
};

struct MetadataBatch {
    void* connection;
    int state;
    int depth;
    PendingStatement entries;
};

std::atomic<int> g_supports_metadata_reload_cache{-1};

bool supportsMetadataReload(uintptr_t base, const OffsetSet* offsets) {
    if (!base || !offsets) return false;
    int cached = g_supports_metadata_reload_cache.load(std::memory_order_acquire);
    if (cached >= 0) return cached == 1;
    if (!supportsBpm(base, offsets)) {
        g_supports_metadata_reload_cache.store(0, std::memory_order_release);
        return false;
    }
    static constexpr struct { uintptr_t offset; uint32_t code; } checks[] = {
        {0x3ab3a0, 0xd104c3ff}, {0x3ab4e8, 0x97fffb9c}, {0x3d8fa0, 0x320003e8},
        {0x3a9c70, 0xd000ad08}, {0x160c68, 0xd10143ff}, {0x51b530, 0xa9be4ff4},
        {0x51b5c0, 0xa9be4ff4}, {0x51cb60, 0xd10143ff}, {0x14a7288, 0x17b133de},
        {0x522c30, 0xf900041f}, {0x522c38, 0xf81d0ff5}, {0x51afb8, 0xf81d0ff5},
        {0x14a04e0, 0xb40000a0}, {0x522d30, 0xa9bc5ff8}
    };
    for (const auto& check : checks) {
        if (*reinterpret_cast<const uint32_t*>(base + check.offset) != check.code) {
            g_supports_metadata_reload_cache.store(0, std::memory_order_release);
            return false;
        }
    }
    g_supports_metadata_reload_cache.store(1, std::memory_order_release);
    return true;
}

inline bool fileStampMatches(const char* path, int64_t size, int64_t modified_ms) {
    struct stat info{};
    if (stat(path, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size != size) return false;
    const int64_t exact_ms = info.st_mtim.tv_sec * 1000LL + info.st_mtim.tv_nsec / 1000000LL;
    if (exact_ms == modified_ms) return true;
    // Compatibility for callers whose Files.readAttributes truncates mtime to whole seconds.
    return (modified_ms % 1000LL == 0LL) && (info.st_mtim.tv_sec * 1000LL == modified_ms);
}

bool extractTrackMetadataSql(
        MetadataBatch* batch,
        int64_t guid,
        std::vector<std::string>& out_sql,
        std::unordered_set<std::string>& emitted_entities) {
    if (batch->state != 1 || batch->depth != 1) return false;
    std::vector<std::string> retained;
    retained.reserve(16);
    const std::string guid_str = std::to_string(guid);
    const std::string expected_del = "DELETE FROM plist_music_details WHERE guid = " + guid_str;
    const std::string expected_ins = "VALUES (" + guid_str + ", ";
    bool matched = false;
    bool inserted = false;
    for (auto* node = batch->entries.next; node != &batch->entries; node = node->next) {
        if (!node || !node->sql || !*node->sql || retained.size() >= 4096) return false;
        const std::string sql(*node->sql);
        if (sql.compare(0, 30, "DELETE FROM plist_music WHERE ") == 0 ||
            sql.compare(0, 25, "INSERT INTO plist_music (") == 0) {
            continue;
        }
        if (sql.compare(0, 38, "DELETE FROM plist_music_details WHERE ") == 0) {
            if (matched || sql != expected_del) return false;
            matched = true;
        } else if (sql.compare(0, 33, "INSERT INTO plist_music_details (") == 0) {
            if (inserted || sql.find(expected_ins) == std::string::npos) return false;
            inserted = true;
        }
        retained.push_back(sql);
    }
    if (!matched || !inserted) return false;

    // Deduplicate repeated entity DELETE+INSERT / REPLACE pairs across tracks in the same batch.
    auto isEntityDelete = [](const std::string& s) {
        return s.compare(0, 31, "DELETE FROM plist_artist WHERE ") == 0 ||
               s.compare(0, 33, "DELETE FROM plist_composer WHERE ") == 0 ||
               s.compare(0, 30, "DELETE FROM plist_genre WHERE ") == 0 ||
               s.compare(0, 37, "DELETE FROM plist_album_artist WHERE ") == 0 ||
               s.compare(0, 39, "DELETE FROM plist_album_composer WHERE ") == 0;
    };
    auto isEntityInsert = [](const std::string& s) {
        return s.compare(0, 26, "INSERT INTO plist_artist (") == 0 ||
               s.compare(0, 28, "INSERT INTO plist_composer (") == 0 ||
               s.compare(0, 25, "INSERT INTO plist_genre (") == 0 ||
               s.compare(0, 32, "INSERT INTO plist_album_artist (") == 0 ||
               s.compare(0, 34, "INSERT INTO plist_album_composer (") == 0 ||
               s.compare(0, 26, "REPLACE INTO plist_album (") == 0;
    };

    for (size_t i = 0; i < retained.size(); ++i) {
        const std::string& cur = retained[i];
        if (isEntityDelete(cur) && i + 1 < retained.size() && isEntityInsert(retained[i + 1])) {
            const std::string& ins = retained[i + 1];
            if (emitted_entities.insert(ins).second) {
                out_sql.push_back(cur);
                out_sql.push_back(ins);
            }
            ++i;
        } else if (cur.compare(0, 26, "REPLACE INTO plist_album (") == 0) {
            if (emitted_entities.insert(cur).second) {
                out_sql.push_back(cur);
            }
        } else {
            out_sql.push_back(cur);
        }
    }
    return true;
}

bool readSingleTrack(uintptr_t base, uint32_t source, const std::string& path) {
    const auto split = path.rfind('/');
    const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;
    const char* directory = empty;
    const char* filename = empty;
    auto assign = reinterpret_cast<void* (*)(const char**, const char*, size_t)>(base + 0x12f4344);
    auto release = reinterpret_cast<void* (*)(const char**, const char* const*)>(base + 0x12f4b5c);
    assign(&directory, path.data(), split);
    assign(&filename, path.data() + split + 1, path.size() - split - 1);
    alignas(16) uint8_t state[0x90]{};
    reinterpret_cast<void (*)(void*)>(base + 0x3a9c70)(state);
    std::memcpy(state + 0x18, &source, sizeof(source));
    state[0x31] = 1;
    using Reimport = bool (*)(void*, const char* const*, const char* const*);
    const bool read = reinterpret_cast<Reimport>(base + 0x3ab3a0)(state, &directory, &filename);
    auto* head = reinterpret_cast<void**>(state + 0x80);
    for (void* node = *head; node != head;) {
        void* next = *static_cast<void**>(node);
        reinterpret_cast<void (*)(void*)>(base + 0x14a04e0)(node);
        node = next;
    }
    release(&filename, &empty);
    release(&directory, &empty);
    return read;
}

bool retainTrackMetadata(uintptr_t base, MetadataBatch* batch, int64_t guid) {
    if (batch->state != 1 || batch->depth != 1) return false;
    std::vector<std::string> retained;
    const std::string expected = "DELETE FROM plist_music_details WHERE guid = " + std::to_string(guid);
    bool matched = false;
    bool inserted = false;
    for (auto* node = batch->entries.next; node != &batch->entries; node = node->next) {
        if (!node || !node->sql || !*node->sql || retained.size() >= 4096) return false;
        const std::string sql(*node->sql);
        if (sql.find("DELETE FROM plist_music WHERE ") == 0 || sql.find("INSERT INTO plist_music (") == 0) continue;
        if (sql.find("DELETE FROM plist_music_details WHERE ") == 0) {
            if (matched || sql != expected) return false;
            matched = true;
        }
        if (sql.find("INSERT INTO plist_music_details (") == 0) {
            if (inserted || sql.find("VALUES (" + std::to_string(guid) + ", ") == std::string::npos) return false;
            inserted = true;
        }
        retained.push_back(sql);
    }
    if (!matched || !inserted) return false;
    reinterpret_cast<void (*)(MetadataBatch*)>(base + 0x522c38)(batch);
    auto enqueue = reinterpret_cast<void (*)(MetadataBatch*, const char*)>(base + 0x51afb8);
    for (const auto& sql : retained) enqueue(batch, sql.c_str());
    return true;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeReloadHostLibrary(JNIEnv*, jclass) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsMetadataReload(base, offsets) || std::strcmp(offsets->version_label, "2.30.1") != 0) {
        return JNI_FALSE;
    }
    static constexpr uint32_t reloadCode[] = {0xa9bc5ff8u, 0xa90157f6u, 0xa9024ff4u, 0xa9037bfdu};
    static constexpr uint32_t notifyCode[] = {0xa9bd57f6u, 0xa9014ff4u, 0xa9027bfdu, 0x910083fdu};
    static constexpr char event[] = "DB_SOURCE_UPDATED";
    const auto eventName = reinterpret_cast<const char*>(base + 0x150dc91);
    if (std::memcmp(reinterpret_cast<const void*>(base + 0x328748), reloadCode, sizeof(reloadCode)) ||
        std::memcmp(reinterpret_cast<const void*>(base + 0x33ee28), notifyCode, sizeof(notifyCode)) ||
        std::memcmp(eventName, event, sizeof(event))) return JNI_FALSE;
    void* engine;
    {
        NeutronMutexGuard lock(base, offsets);
        if (!lock.locked()) return JNI_FALSE;
        engine = *reinterpret_cast<void* const*>(base + offsets->engine_ptr_off);
    }
    if (!engine) return JNI_FALSE;
    reinterpret_cast<void (*)(void*, int, int)>(base + 0x328748)(engine, 1, 1);
    reinterpret_cast<void (*)(void*, const char*, int)>(base + 0x33ee28)(engine, eventName, 0);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeExecHostSqlBatch(JNIEnv* env, jclass, jobjectArray statements) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!statements || !supportsMetadataReload(base, offsets) ||
        !g_orig_run_source_refresh || !g_orig_run_source_scan ||
        !g_orig_delete_plist_music || !g_orig_delete_music_details ||
        !g_sqlite_api_verified.load(std::memory_order_acquire)) return JNI_FALSE;
    const jsize count = env->GetArrayLength(statements);
    if (count < 1 || count > 4096) return JNI_FALSE;
    std::vector<std::string> sql;
    sql.reserve(count);
    for (jsize i = 0; i < count; ++i) {
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(statements, i));
        if (!bytes) return JNI_FALSE;
        const jsize length = env->GetArrayLength(bytes);
        if (length < 1 || length > 128 * 1024) {
            env->DeleteLocalRef(bytes);
            return JNI_FALSE;
        }
        std::string& statement = sql.emplace_back(static_cast<size_t>(length), '\0');
        env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(statement.data()));
        env->DeleteLocalRef(bytes);
        if (env->ExceptionCheck() || statement.find('\0') != std::string::npos) return JNI_FALSE;
    }

    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return JNI_FALSE;
    auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
    auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
    auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
    if (!connection) return JNI_FALSE;
    auto thread = reinterpret_cast<uintptr_t (*)()>(base + 0x14a7288)();
    auto batch = reinterpret_cast<MetadataBatch* (*)(void*, uintptr_t)>(base + 0x51cb60)(connection, thread);
    using Transaction = int (*)(void*, bool);
    auto cancel_batch = reinterpret_cast<void (*)(MetadataBatch*)>(base + 0x522c30);
    if (!batch || batch->state || batch->depth ||
        reinterpret_cast<Transaction>(base + 0x51b530)(handle, true) != 0) return JNI_FALSE;
    auto enqueue = reinterpret_cast<void (*)(MetadataBatch*, const char*)>(base + 0x51afb8);
    for (const auto& statement : sql) enqueue(batch, statement.c_str());
    if (reinterpret_cast<Transaction>(base + 0x51b5c0)(handle, true) == 0) return JNI_TRUE;
    cancel_batch(batch);
    return JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeHashPath(JNIEnv* env, jclass, jbyteArray bytes) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (!bytes || !supportsMetadataReload(base, g_matched_offsets)) return 0;
    const jsize length = env->GetArrayLength(bytes);
    if (length <= 0 || length > 128 * 1024) return 0;
    std::string path(static_cast<size_t>(length), '\0');
    env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(path.data()));
    if (env->ExceptionCheck() || path.find('\0') != std::string::npos) return 0;
    auto hash = reinterpret_cast<int64_t (*)(const char*, int, const char*, int)>(base + 0x160c68);
    return hash(path.data(), length, nullptr, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeSetPan115Sources(JNIEnv* env, jclass, jintArray sources) {
    if (!sources) return;
    const jsize length = env->GetArrayLength(sources);
    std::vector<jint> ids(static_cast<size_t>(length));
    if (length > 0) env->GetIntArrayRegion(sources, 0, length, ids.data());
    if (env->ExceptionCheck()) return;
    std::unordered_set<uint32_t> next;
    for (jint id : ids) if (id > 0) next.insert(static_cast<uint32_t>(id));
    std::lock_guard<std::mutex> lock(g_pan115_sources_mutex);
    g_pan115_sources.swap(next);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeReloadMetadata(
        JNIEnv* env, jclass, jint source, jlong guid, jbyteArray bytes, jlong size, jlong modified) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsMetadataReload(base, offsets) || !source || !guid || !bytes) return JNI_FALSE;
    const jsize length = env->GetArrayLength(bytes);
    if (length < 3 || length >= 4096) return JNI_FALSE;
    std::string path(length, '\0');
    env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(path.data()));
    if (env->ExceptionCheck() || path.front() != '/' || path.rfind('/') == 0 ||
        path.back() == '/' || path.find('\0') != std::string::npos) return JNI_FALSE;
    auto hash = reinterpret_cast<int64_t (*)(const char*, int, const char*, int)>(base + 0x160c68);
    if (hash(path.data(), length, nullptr, 0) != guid) return JNI_FALSE;
    auto unchanged = [&]() {
        return fileStampMatches(path.c_str(), size, modified);
    };
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked() || !unchanged()) return JNI_FALSE;
    auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
    auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
    auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
    if (!connection) return JNI_FALSE;
    auto thread = reinterpret_cast<uintptr_t (*)()>(base + 0x14a7288)();
    auto batch = reinterpret_cast<MetadataBatch* (*)(void*, uintptr_t)>(base + 0x51cb60)(connection, thread);
    using Transaction = int (*)(void*, bool);
    if (!batch || batch->state || batch->depth ||
        reinterpret_cast<Transaction>(base + 0x51b530)(handle, true) != 0) return JNI_FALSE;
    if (!readSingleTrack(base, static_cast<uint32_t>(source), path) ||
        !unchanged() || !retainTrackMetadata(base, batch, guid)) {
        reinterpret_cast<void (*)(MetadataBatch*)>(base + 0x522c30)(batch);
        return JNI_FALSE;
    }
    return reinterpret_cast<Transaction>(base + 0x51b5c0)(handle, true) == 0;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeRefreshSourceMetadata(
        JNIEnv* env,
        jclass,
        jint source,
        jobjectArray jroots,
        jlongArray jprev_guids,
        jlongArray jprev_sizes,
        jlongArray jprev_mods,
        jboolean prev_whole_sec_only,
        jlongArray jskip_guids,
        jintArray jout_counts) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!supportsMetadataReload(base, offsets) || !g_sqlite_api_verified.load(std::memory_order_acquire) ||
        !source || !jroots || !jout_counts || env->GetArrayLength(jout_counts) < 4) {
        return nullptr;
    }

    const auto t_start = std::chrono::steady_clock::now();
    std::vector<std::string> roots;
    const jsize root_count = env->GetArrayLength(jroots);
    roots.reserve(static_cast<size_t>(root_count));
    for (jsize i = 0; i < root_count; ++i) {
        auto arr = static_cast<jbyteArray>(env->GetObjectArrayElement(jroots, i));
        if (!arr) continue;
        jsize len = env->GetArrayLength(arr);
        if (len > 0 && len < 4096) {
            std::string r(static_cast<size_t>(len), '\0');
            env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(r.data()));
            roots.push_back(std::move(r));
        }
        env->DeleteLocalRef(arr);
    }
    if (env->ExceptionCheck() || roots.empty()) return nullptr;

    struct StampPair {
        int64_t size = 0;
        int64_t modified = 0;
    };
    std::unordered_map<int64_t, StampPair> prev_map;
    if (jprev_guids && jprev_sizes && jprev_mods) {
        jsize n = env->GetArrayLength(jprev_guids);
        if (n > 0 && n == env->GetArrayLength(jprev_sizes) && n == env->GetArrayLength(jprev_mods)) {
            std::vector<jlong> g(n), s(n), m(n);
            env->GetLongArrayRegion(jprev_guids, 0, n, g.data());
            env->GetLongArrayRegion(jprev_sizes, 0, n, s.data());
            env->GetLongArrayRegion(jprev_mods, 0, n, m.data());
            if (env->ExceptionCheck()) return nullptr;
            prev_map.reserve(static_cast<size_t>(n) * 2);
            for (jsize i = 0; i < n; ++i) {
                prev_map[g[i]] = StampPair{s[i], m[i]};
            }
        }
    }

    std::unordered_set<int64_t> skip_set;
    if (jskip_guids) {
        jsize n = env->GetArrayLength(jskip_guids);
        if (n > 0) {
            std::vector<jlong> sk(n);
            env->GetLongArrayRegion(jskip_guids, 0, n, sk.data());
            if (env->ExceptionCheck()) return nullptr;
            skip_set.reserve(static_cast<size_t>(n) * 2);
            for (jlong v : sk) skip_set.insert(v);
        }
    }

    // Step 1: Query source tracks directly from Neutron's live SQLite connection (zero DB file copy).
    struct TrackRow {
        int64_t guid = 0;
        int64_t catalog_sec = 0;
        std::string path;
        bool has_prev = false;
        StampPair prev{};
        bool stat_ok = false;
        StampPair cur{};
        bool needs_reload = false;
    };
    std::vector<TrackRow> rows;
    {
        auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
        auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
        auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
        if (!connection) return nullptr;
        std::string sql =
            "SELECT m.guid, d.path, m.filename, m.filetime "
            "FROM plist_music p JOIN plist_music_details m ON m.guid = p.guid "
            "JOIN plist_directory d ON d.guid = m.loc "
            "WHERE p.plist = " + std::to_string(source) +
            " AND COALESCE(m.cue, 0) = 0 AND m.guid != 0 ORDER BY m.loc";
        rows.reserve(std::max<size_t>(prev_map.size(), 256));
        const bool ok = queryHostSql(base, connection, sql.c_str(),
                                     [&](void* row, void* (*getCol)(void*, uint32_t)) {
            int64_t guid = hostFieldInt64(base, getCol(row, 0));
            const char* dir = hostFieldCStr(base, getCol(row, 1));
            const char* name = hostFieldCStr(base, getCol(row, 2));
            int64_t ftime = hostFieldInt64(base, getCol(row, 3));
            if (!guid || !dir || !name || dir[0] != '/') return;
            size_t nlen = std::strlen(name);
            if (nlen == 0 || std::strchr(name, '/') != nullptr) return;
            bool blank = true;
            for (size_t i = 0; i < nlen; ++i) {
                if (!std::isspace(static_cast<unsigned char>(name[i]))) { blank = false; break; }
            }
            if (blank || (nlen == 1 && name[0] == '.') || (nlen == 2 && name[0] == '.' && name[1] == '.')) return;
            size_t dlen = std::strlen(dir);
            while (dlen > 1 && dir[dlen - 1] == '/') --dlen;
            std::string dir_check;
            dir_check.reserve(dlen + 1);
            dir_check.append(dir, dlen);
            dir_check.push_back('/');
            if (dir_check.find("/../") != std::string::npos) return;
            std::string full;
            full.reserve(dlen + 1 + nlen);
            full.append(dir, dlen);
            full.push_back('/');
            full.append(name, nlen);
            if (full.size() < 3 || full.size() >= 4096) return;
            bool in_root = false;
            for (const auto& r : roots) {
                if (full.size() >= r.size() && full.compare(0, r.size(), r) == 0) {
                    in_root = true;
                    break;
                }
            }
            if (!in_root) return;
            TrackRow tr;
            tr.guid = guid;
            tr.catalog_sec = ftime;
            tr.path = std::move(full);
            auto pit = prev_map.find(guid);
            if (pit != prev_map.end()) {
                tr.has_prev = true;
                tr.prev = pit->second;
            }
            rows.push_back(std::move(tr));
        });
        if (!ok) return nullptr;
    }

    // Step 2: Parallel stat() across native worker pool (grouped by m.loc directory order!).
    const size_t total_rows = rows.size();
    const bool whole_sec = (prev_whole_sec_only == JNI_TRUE);
    auto hash_fn = reinterpret_cast<int64_t (*)(const char*, int, const char*, int)>(base + 0x160c68);

    auto statSlice = [&](size_t begin, size_t end) {
        for (size_t i = begin; i < end; ++i) {
            TrackRow& tr = rows[i];
            struct stat st{};
            if (stat(tr.path.c_str(), &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0) {
                tr.stat_ok = true;
                tr.cur.size = static_cast<int64_t>(st.st_size);
                tr.cur.modified = st.st_mtim.tv_sec * 1000LL + st.st_mtim.tv_nsec / 1000000LL;
                if (tr.has_prev) {
                    if (whole_sec) {
                        tr.needs_reload = (tr.cur.size != tr.prev.size) ||
                                          (st.st_mtim.tv_sec * 1000LL != tr.prev.modified);
                    } else {
                        tr.needs_reload = (tr.cur.size != tr.prev.size) ||
                                          (tr.cur.modified != tr.prev.modified);
                    }
                } else {
                    tr.needs_reload = (st.st_mtim.tv_sec != tr.catalog_sec);
                }
            }
        }
    };

    if (total_rows >= 64) {
        const size_t nthreads = NativeWorkerPool::instance().threadCount();
        const size_t slice = (total_rows + nthreads - 1) / nthreads;
        std::mutex done_mu;
        std::condition_variable done_cv;
        size_t remaining = 0;
        for (size_t t = 0; t < nthreads; ++t) {
            size_t b = t * slice;
            if (b >= total_rows) break;
            size_t e = std::min(total_rows, b + slice);
            ++remaining;
            NativeWorkerPool::instance().submit([&, b, e]() {
                statSlice(b, e);
                std::lock_guard<std::mutex> lk(done_mu);
                if (--remaining == 0) done_cv.notify_one();
            });
        }
        std::unique_lock<std::mutex> lk(done_mu);
        done_cv.wait(lk, [&]() { return remaining == 0; });
    } else if (total_rows > 0) {
        statSlice(0, total_rows);
    }

    int32_t checked = static_cast<int32_t>(total_rows);
    int32_t updated = 0;
    int32_t failed = 0;
    std::vector<size_t> reload_indices;
    std::unordered_map<int64_t, StampPair> next_map;
    next_map.reserve(total_rows * 2 + 16);
    std::unordered_set<int64_t> queued_guids;

    for (size_t i = 0; i < total_rows; ++i) {
        TrackRow& tr = rows[i];
        if (!tr.stat_ok) {
            ++failed;
            if (tr.has_prev) next_map[tr.guid] = tr.prev;
            continue;
        }
        if (tr.needs_reload && skip_set.find(tr.guid) == skip_set.end() &&
            queued_guids.insert(tr.guid).second) {
            if (hash_fn(tr.path.data(), static_cast<int>(tr.path.size()), nullptr, 0) != tr.guid) {
                ++failed;
                if (tr.has_prev) next_map[tr.guid] = tr.prev;
            } else {
                reload_indices.push_back(i);
            }
        } else {
            next_map[tr.guid] = tr.cur;
        }
    }

    const auto t_stat = std::chrono::steady_clock::now();
    if (g_on_meta_progress_mid && total_rows > 0) {
        notifyJava(g_on_meta_progress_mid, checked, updated, failed);
    }

    // Step 3: Parallel audio decode + chunked SQLite transaction commits for changed tracks.
    if (!reload_indices.empty()) {
        tuneSqliteForBulkOp(base);
        static constexpr size_t kReloadChunk = 64;
        std::unordered_set<std::string> source_emitted_entities;
        source_emitted_entities.reserve(1024);

        auto assign = reinterpret_cast<void* (*)(const char**, const char*, size_t)>(base + 0x12f4344);
        auto release = reinterpret_cast<void* (*)(const char**, const char* const*)>(base + 0x12f4b5c);
        auto open_dec = g_orig_open_decoder
            ? g_orig_open_decoder
            : reinterpret_cast<OpenDecoderFn>(base + 0x150138);
        using Transaction = int (*)(void*, bool);
        auto begin_tx = reinterpret_cast<Transaction>(base + 0x51b530);
        auto commit_tx = reinterpret_cast<Transaction>(base + 0x51b5c0);
        auto clear_batch = reinterpret_cast<void (*)(MetadataBatch*)>(base + 0x522c38);
        auto cancel_batch = reinterpret_cast<void (*)(MetadataBatch*)>(base + 0x522c30);
        auto enqueue_sql = reinterpret_cast<void (*)(MetadataBatch*, const char*)>(base + 0x51afb8);

        for (size_t cstart = 0; cstart < reload_indices.size(); cstart += kReloadChunk) {
            const size_t cend = std::min(reload_indices.size(), cstart + kReloadChunk);
            const size_t csize = cend - cstart;

            // Phase A: Pre-open decoders in parallel OUTSIDE NeutronMutexGuard!
            std::vector<void*> decoders(csize, nullptr);
            if (g_orig_open_decoder && csize >= 2) {
                const size_t nthreads = std::min(csize, NativeWorkerPool::instance().threadCount());
                std::atomic<size_t> next_slot{0};
                std::mutex done_mu;
                std::condition_variable done_cv;
                size_t remaining = nthreads;
                for (size_t t = 0; t < nthreads; ++t) {
                    NativeWorkerPool::instance().submit([&]() {
                        const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;
                        for (;;) {
                            size_t slot = next_slot.fetch_add(1, std::memory_order_relaxed);
                            if (slot >= csize) break;
                            const TrackRow& tr = rows[reload_indices[cstart + slot]];
                            if (!fileStampMatches(tr.path.c_str(), tr.cur.size, tr.cur.modified)) continue;
                            const char* cow = empty;
                            assign(&cow, tr.path.data(), tr.path.size());
                            decoders[slot] = open_dec(&cow, 0x0au);
                            release(&cow, &empty);
                        }
                        std::lock_guard<std::mutex> lk(done_mu);
                        if (--remaining == 0) done_cv.notify_one();
                    });
                }
                std::unique_lock<std::mutex> lk(done_mu);
                done_cv.wait(lk, [&]() { return remaining == 0; });
            } else {
                const char* empty = *reinterpret_cast<const char* const*>(base + 0x193dde8) + 24;
                for (size_t slot = 0; slot < csize; ++slot) {
                    const TrackRow& tr = rows[reload_indices[cstart + slot]];
                    if (!fileStampMatches(tr.path.c_str(), tr.cur.size, tr.cur.modified)) continue;
                    const char* cow = empty;
                    assign(&cow, tr.path.data(), tr.path.size());
                    decoders[slot] = open_dec(&cow, 0x0au);
                    release(&cow, &empty);
                }
            }

            // Phase B: Extract SQL & commit the whole 64-track chunk in ONE SQLite transaction.
            std::vector<size_t> chunk_ok_indices;
            chunk_ok_indices.reserve(csize);
            std::vector<std::string> chunk_sql;
            chunk_sql.reserve(csize * 12);
            std::unordered_set<std::string> chunk_entities = source_emitted_entities;
            bool committed = false;

            {
                NeutronMutexGuard lock(base, offsets);
                auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
                auto handle = db ? *reinterpret_cast<uint8_t* const*>(db + 0x5d8) : nullptr;
                auto connection = handle ? *reinterpret_cast<void* const*>(handle + 0x18) : nullptr;
                auto thread = reinterpret_cast<uintptr_t (*)()>(base + 0x14a7288)();
                auto batch = connection
                    ? reinterpret_cast<MetadataBatch* (*)(void*, uintptr_t)>(base + 0x51cb60)(connection, thread)
                    : nullptr;
                if (lock.locked() && batch && !batch->state && !batch->depth && begin_tx(handle, true) == 0) {
                    for (size_t slot = 0; slot < csize; ++slot) {
                        const size_t row_idx = reload_indices[cstart + slot];
                        const TrackRow& tr = rows[row_idx];
                        void* dec = decoders[slot];
                        decoders[slot] = nullptr;
                        if (!dec) {
                            ++failed;
                            if (tr.has_prev) next_map[tr.guid] = tr.prev;
                            continue;
                        }
                        if (!fileStampMatches(tr.path.c_str(), tr.cur.size, tr.cur.modified)) {
                            closeAndDestroyDecoder(dec);
                            ++failed;
                            if (tr.has_prev) next_map[tr.guid] = tr.prev;
                            continue;
                        }
                        if (g_orig_open_decoder) {
                            g_single_shot_decoder = dec;
                            g_single_shot_path = tr.path.c_str();
                            g_single_shot_flags = 0x0au;
                        } else {
                            closeAndDestroyDecoder(dec);
                        }
                        const bool read_ok = readSingleTrack(base, static_cast<uint32_t>(source), tr.path);
                        if (g_single_shot_decoder) {
                            closeAndDestroyDecoder(g_single_shot_decoder);
                            g_single_shot_decoder = nullptr;
                            g_single_shot_path = nullptr;
                        }
                        const size_t sql_before = chunk_sql.size();
                        bool track_ok = read_ok &&
                            fileStampMatches(tr.path.c_str(), tr.cur.size, tr.cur.modified) &&
                            extractTrackMetadataSql(batch, tr.guid, chunk_sql, chunk_entities);
                        clear_batch(batch);
                        if (track_ok) {
                            chunk_ok_indices.push_back(row_idx);
                        } else {
                            chunk_sql.resize(sql_before);
                            ++failed;
                            if (tr.has_prev) next_map[tr.guid] = tr.prev;
                        }
                    }
                    if (!chunk_sql.empty()) {
                        for (const auto& s : chunk_sql) enqueue_sql(batch, s.c_str());
                        if (commit_tx(handle, true) == 0) {
                            committed = true;
                        } else {
                            cancel_batch(batch);
                        }
                    } else {
                        cancel_batch(batch);
                    }
                }
            }

            // Close any leftover pre-opened decoders if lock/tx failed.
            for (void* dec : decoders) {
                if (dec) closeAndDestroyDecoder(dec);
            }

            if (committed) {
                source_emitted_entities.swap(chunk_entities);
                for (size_t row_idx : chunk_ok_indices) {
                    const TrackRow& tr = rows[row_idx];
                    next_map[tr.guid] = tr.cur;
                    ++updated;
                }
            } else {
                for (size_t row_idx : chunk_ok_indices) {
                    const TrackRow& tr = rows[row_idx];
                    ++failed;
                    if (tr.has_prev) next_map[tr.guid] = tr.prev;
                }
            }

            if (g_on_meta_progress_mid) {
                notifyJava(g_on_meta_progress_mid, checked, updated, failed);
            }
        }
    }

    const auto t_end = std::chrono::steady_clock::now();
    const auto stat_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_stat - t_start).count();
    const auto total_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_end - t_start).count();
    LOGI("Native metadata refresh src=%d: checked=%d candidates=%zu updated=%d failed=%d (stat=%lldms total=%lldms)",
         source, checked, reload_indices.size(), updated, failed,
         static_cast<long long>(stat_ms), static_cast<long long>(total_ms));

    // Check if stamp cache changed (or needs upgrade from v1 whole-second format).
    bool cache_changed = whole_sec || (next_map.size() != prev_map.size());
    if (!cache_changed) {
        for (const auto& kv : next_map) {
            auto pit = prev_map.find(kv.first);
            if (pit == prev_map.end() || pit->second.size != kv.second.size ||
                pit->second.modified != kv.second.modified) {
                cache_changed = true;
                break;
            }
        }
    }

    jint counts[4] = {checked, updated, failed, cache_changed ? 1 : 0};
    env->SetIntArrayRegion(jout_counts, 0, 4, counts);

    const jsize out_len = cache_changed ? static_cast<jsize>(next_map.size() * 3) : 0;
    jlongArray out_arr = env->NewLongArray(out_len);
    if (!out_arr) return nullptr;
    if (out_len > 0) {
        std::vector<jlong> packed;
        packed.reserve(static_cast<size_t>(out_len));
        for (const auto& kv : next_map) {
            packed.push_back(kv.first);
            packed.push_back(kv.second.size);
            packed.push_back(kv.second.modified);
        }
        env->SetLongArrayRegion(out_arr, 0, out_len, packed.data());
    }
    return out_arr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeRequestLibraryUpdate(JNIEnv* env, jclass, jintArray source_ids, jboolean incremental) {
    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    const OffsetSet* offsets = g_matched_offsets;
    if (!base || !offsets || !offsets->scan_source || !source_ids) return JNI_FALSE;
    if (incremental ? !g_orig_run_source_refresh : !g_orig_run_source_scan) return JNI_FALSE;
    const uintptr_t target = base + offsets->scan_source;
    static constexpr uint32_t expected[] = {0xd10143ffu, 0xa9015ff8u, 0xa90257f6u, 0xa9034ff4u};
    if (std::memcmp(reinterpret_cast<const void*>(target), expected, sizeof(expected)) != 0) {
        return JNI_FALSE;
    }

    const jsize count = env->GetArrayLength(source_ids);
    if (count <= 0) return JNI_FALSE;
    std::vector<jint> sources(count);
    env->GetIntArrayRegion(source_ids, 0, count, sources.data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return JNI_FALSE;
    if (!*reinterpret_cast<void* const*>(base + offsets->engine_ptr_off) ||
        !*reinterpret_cast<void* const*>(base + offsets->scan_worker_ptr_off)) return JNI_FALSE;

    {
        std::lock_guard<std::mutex> progress_lock(g_scan_mutex);
        if (g_scan_completed < g_scan_total) return JNI_FALSE;
        g_incremental = incremental;
        g_changed_sources = 0;
        g_pending_scan_sources.insert(sources.begin(), sources.end());
        g_scan_total = static_cast<jint>(g_pending_scan_sources.size());
        g_scan_completed = 0;
        g_scan_audio_files = 0;
        publishScanProgress();
    }

    // 2.30.1 queues event 5 for refresh and event 4 for a full scan.
    // Refresh uses no path vector and no native progress dialog.
    using ScanSourceFn = void (*)(uint32_t, bool, const void*, bool, int32_t);
    auto scan = reinterpret_cast<ScanSourceFn>(target);
    for (jint source : sources) {
        scan(static_cast<uint32_t>(source), incremental, nullptr, !incremental, 0);
    }
    LOGI("Music source %s requested (%d sources)", incremental ? "refresh" : "rescan", count);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeGetActiveContainer(JNIEnv* env, jclass, jlongArray out_arr) {
    if (!out_arr || env->GetArrayLength(out_arr) < 3) return JNI_FALSE;
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return JNI_FALSE;
    uintptr_t plist = getActivePlaylistPtr();
    if (!plist) return JNI_FALSE;

    int64_t pguid = *reinterpret_cast<const int64_t*>(plist + 0x28);
    int32_t ptype = *reinterpret_cast<const int32_t*>(plist + 0x38);
    uint8_t shuffled = *reinterpret_cast<const uint8_t*>(plist + 0x91);
    if (ptype <= 0 || ptype > 64) return JNI_FALSE;

    jlong vals[3] = {
        static_cast<jlong>(pguid),
        static_cast<jlong>(ptype),
        static_cast<jlong>(shuffled ? 1 : 0)
    };
    env->SetLongArrayRegion(out_arr, 0, 3, vals);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeIsLyricsWidgetOpen(JNIEnv*, jclass) {
    return g_active_widget.load(std::memory_order_acquire) != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeGetActiveQueueGuids(JNIEnv* env, jclass, jlongArray out_meta) {
    if (!out_meta || env->GetArrayLength(out_meta) < 5) return nullptr;
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return nullptr;
    uintptr_t plist = getActivePlaylistPtr();
    if (!plist) return nullptr;

    int64_t pguid = *reinterpret_cast<const int64_t*>(plist + 0x28);
    int32_t ptype = *reinterpret_cast<const int32_t*>(plist + 0x38);
    uint8_t shuffled = *reinterpret_cast<const uint8_t*>(plist + 0x91);
    if (ptype <= 0 || ptype > 64) return nullptr;

    std::vector<jlong> guids;
    int64_t curIndex = -1;
    bool effectiveShuffled = (shuffled != 0);
    void* curTrack = effectiveShuffled
        ? *reinterpret_cast<void* const*>(plist + 0xb0)
        : *reinterpret_cast<void* const*>(plist + 0xa8);
    if (!curTrack) curTrack = *reinterpret_cast<void* const*>(plist + 0xa8);
    int64_t curGuid = trackGuid(curTrack);

    auto walkSubgroups = [&]() {
        ListNode* sgSent = reinterpret_cast<ListNode*>(plist + 0x70);
        ListNode* curTrIter = *reinterpret_cast<ListNode* const*>(plist + 0x88);
        walkListNodes(sgSent, [&](ListNode* sgNode) {
            uintptr_t sg = reinterpret_cast<uintptr_t>(sgNode->value);
            if (!sg) return;
            ListNode* trSent = reinterpret_cast<ListNode*>(sg + 0x20);
            walkListNodes(trSent, [&](ListNode* trNode) {
                int64_t g = trackGuid(trNode->value);
                if (g != 0) {
                    if (trNode == curTrIter || (curIndex < 0 && curGuid != 0 && g == curGuid)) {
                        curIndex = static_cast<int64_t>(guids.size());
                    }
                    guids.push_back(static_cast<jlong>(g));
                }
            });
        });
    };

    if (effectiveShuffled) {
        spliceUnplayedIntoShuffleList(plist, true);
        ListNode* shufSent = reinterpret_cast<ListNode*>(plist + 0x138);
        ListNode* curIter = *reinterpret_cast<ListNode* const*>(plist + 0x148);
        walkListNodes(shufSent, [&](ListNode* n) {
            int64_t g = trackGuid(n->value);
            if (g != 0) {
                if (n == curIter || (curIndex < 0 && curGuid != 0 && g == curGuid)) {
                    curIndex = static_cast<int64_t>(guids.size());
                }
                guids.push_back(static_cast<jlong>(g));
            }
        });
        if (guids.empty()) {
            effectiveShuffled = false;
            curTrack = *reinterpret_cast<void* const*>(plist + 0xa8);
            curGuid = trackGuid(curTrack);
            curIndex = -1;
            walkSubgroups();
        }
    } else {
        walkSubgroups();
    }

    if (guids.empty()) return nullptr;

    jlong meta[5] = {
        static_cast<jlong>(pguid),
        static_cast<jlong>(ptype),
        static_cast<jlong>(effectiveShuffled ? 1 : 0),
        static_cast<jlong>(curGuid),
        static_cast<jlong>(curIndex)
    };
    env->SetLongArrayRegion(out_meta, 0, 5, meta);

    jlongArray arr = env->NewLongArray(static_cast<jsize>(guids.size()));
    if (arr) {
        env->SetLongArrayRegion(arr, 0, static_cast<jsize>(guids.size()), guids.data());
    }
    return arr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeApplyShuffleOrder(
    JNIEnv* env,
    jclass,
    jlongArray ordered_guids,
    jlong current_guid,
    jboolean force_fresh_shuffle
) {
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return JNI_FALSE;
    uintptr_t plist = getActivePlaylistPtr();
    if (!plist) return JNI_FALSE;
    uint8_t shuffled = *reinterpret_cast<const uint8_t*>(plist + 0x91);
    if (!shuffled) return JNI_FALSE;

    ListNode* poolSent = reinterpret_cast<ListNode*>(plist + 0x98);
    ListNode* shufSent = reinterpret_cast<ListNode*>(plist + 0x138);
    ListNode* curIter = *reinterpret_cast<ListNode**>(plist + 0x148);
    void* curTrackPtr = *reinterpret_cast<void* const*>(plist + 0xb0);
    if (!curTrackPtr) curTrackPtr = *reinterpret_cast<void* const*>(plist + 0xa8);
    int64_t targetCurGuid = current_guid != 0 ? static_cast<int64_t>(current_guid) : trackGuid(curTrackPtr);

    if (!ordered_guids && !force_fresh_shuffle) {
        spliceUnplayedIntoShuffleList(plist, true);
        return JNI_TRUE;
    }

    std::unordered_set<void*> seenTracks;
    std::vector<ListNode*> allUnique;
    auto collectFrom = [&](ListNode* sent) {
        walkListNodes(sent, [&](ListNode* n) {
            if (!n->value) return;
            if (seenTracks.insert(n->value).second) {
                unlinkNode(n);
                allUnique.push_back(n);
            }
        });
    };
    collectFrom(shufSent);
    collectFrom(poolSent);
    if (allUnique.empty()) return JNI_FALSE;

    // A GUID can occur more than once. Prefer the host's exact cursor or track object.
    ListNode* resolvedCur = nullptr;
    for (ListNode* node : allUnique) {
        if (node == curIter && (!curTrackPtr || node->value == curTrackPtr)) {
            resolvedCur = node;
            break;
        }
        if (curTrackPtr && node->value == curTrackPtr) resolvedCur = node;
    }
    if (!resolvedCur && targetCurGuid) {
        auto it = std::find_if(allUnique.begin(), allUnique.end(), [&](ListNode* node) {
            return trackGuid(node->value) == targetCurGuid;
        });
        if (it != allUnique.end()) resolvedCur = *it;
    }

    if (force_fresh_shuffle) {
        std::vector<ListNode*> rest;
        rest.reserve(allUnique.size());
        for (ListNode* node : allUnique) {
            if (node != resolvedCur) rest.push_back(node);
        }
        if (rest.size() > 1) {
            auto rng = makeSeededRng();
            std::shuffle(rest.begin(), rest.end(), rng);
        }
        if (resolvedCur) {
            insertBefore(shufSent, resolvedCur);
        }
        for (ListNode* n : rest) {
            insertBefore(shufSent, n);
        }
        if (resolvedCur && resolvedCur->value == curTrackPtr) {
            pinPendingShuffleTracks(plist, shufSent, resolvedCur);
        }
        *reinterpret_cast<ListNode**>(plist + 0x148) = resolvedCur ? resolvedCur : shufSent->next;
        return JNI_TRUE;
    }

    jsize len = env->GetArrayLength(ordered_guids);
    std::vector<jlong> desired(static_cast<size_t>(len));
    if (len > 0) {
        env->GetLongArrayRegion(ordered_guids, 0, len, desired.data());
    }

    std::unordered_map<int64_t, std::vector<ListNode*>> byGuid;
    byGuid.reserve(allUnique.size());
    for (ListNode* n : allUnique) {
        byGuid[trackGuid(n->value)].push_back(n);
    }

    std::unordered_set<ListNode*> placed;
    placed.reserve(allUnique.size());
    for (jlong g : desired) {
        auto it = byGuid.find(static_cast<int64_t>(g));
        if (it == byGuid.end()) continue;
        for (ListNode* n : it->second) {
            if (placed.insert(n).second) {
                insertBefore(shufSent, n);
                break;
            }
        }
    }
    for (ListNode* n : allUnique) {
        if (placed.insert(n).second) {
            insertBefore(shufSent, n);
        }
    }
    *reinterpret_cast<ListNode**>(plist + 0x148) =
        resolvedCur ? resolvedCur : (shufSent->next != shufSent ? shufSent->next : nullptr);
    return JNI_TRUE;
}

namespace {

struct LinearTrackNodes {
    ListNode* subgroup;
    ListNode* track;
};

template <typename Fn>
void walkLinearTracks(uintptr_t plist, Fn&& visit) {
    auto* sentinel = reinterpret_cast<ListNode*>(plist + 0x70);
    walkListNodes(sentinel, [&](ListNode* subgroup) {
        uintptr_t value = reinterpret_cast<uintptr_t>(subgroup->value);
        if (!value) return;
        auto* tracks = reinterpret_cast<ListNode*>(value + 0x20);
        walkListNodes(tracks, [&](ListNode* track) {
            visit(trackGuid(track->value), LinearTrackNodes{subgroup, track});
        });
    });
}

void moveLinearTrack(
    uintptr_t plist,
    int64_t fGuid,
    LinearTrackNodes& source,
    const LinearTrackNodes& target,
    bool place_after
) {
    ListNode* srcSgNode = source.subgroup;
    ListNode* srcNode = source.track;
    ListNode* dstSgNode = target.subgroup;
    ListNode* dstNode = target.track;
    if (srcSgNode == dstSgNode) {
        unlinkNode(srcNode);
        if (place_after) insertAfter(dstNode, srcNode); else insertBefore(dstNode, srcNode);
        return;
    }

    uintptr_t srcSg = reinterpret_cast<uintptr_t>(srcSgNode->value);
    ListNode* srcTrSent = reinterpret_cast<ListNode*>(srcSg + 0x20);
    bool srcHasMultiple = srcTrSent->next != srcTrSent && srcTrSent->next->next != srcTrSent;
    if (srcHasMultiple) {
        unlinkNode(srcNode);
        if (place_after) insertAfter(dstNode, srcNode); else insertBefore(dstNode, srcNode);

        SubgroupHashEntry** buckets = *reinterpret_cast<SubgroupHashEntry** const*>(plist + 0xf0);
        size_t bucketCount = *reinterpret_cast<const size_t*>(plist + 0xf8);
        if (buckets && bucketCount > 0) {
            size_t bIdx = static_cast<uint64_t>(fGuid) % bucketCount;
            SubgroupHashEntry* e = buckets[bIdx];
            size_t safety = 0;
            while (e && safety++ < 256) {
                if (e->guid == fGuid && e->track_node == srcNode) {
                    e->subgroup_node = dstSgNode;
                    break;
                }
                e = e->next;
            }
        }
        source.subgroup = dstSgNode;
        if (*reinterpret_cast<ListNode* const*>(plist + 0x88) == srcNode) {
            *reinterpret_cast<ListNode**>(plist + 0x80) = dstSgNode;
        }
    } else {
        // Keep subgroup non-empty by moving the single-track subgroup node alongside dstSgNode.
        unlinkNode(srcSgNode);
        if (place_after) insertAfter(dstSgNode, srcSgNode); else insertBefore(dstSgNode, srcSgNode);
    }
}

bool applyLinearQueueMoves(
    uintptr_t plist,
    const std::vector<jlong>& expected,
    const std::vector<jlong>& moves
) {
    std::unordered_map<int64_t, LinearTrackNodes> nodes;
    nodes.reserve(expected.size());
    size_t index = 0;
    bool unchanged = true;
    walkLinearTracks(plist, [&](int64_t guid, LinearTrackNodes track) {
        if (!unchanged || !guid) return;
        if (index == expected.size() || expected[index++] != guid || !nodes.emplace(guid, track).second) {
            unchanged = false;
        }
    });
    if (!unchanged || index != expected.size()) return false;

    // Resolve and validate all moves before changing any host nodes.
    for (size_t i = 0; i < moves.size(); i += 3) {
        if (moves[i] == moves[i + 1] || nodes.find(moves[i]) == nodes.end() ||
            nodes.find(moves[i + 1]) == nodes.end()) return false;
    }
    for (size_t i = 0; i < moves.size(); i += 3) {
        int64_t from = moves[i];
        moveLinearTrack(plist, from, nodes.at(from), nodes.at(moves[i + 1]), moves[i + 2] != 0);
    }
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeApplyLinearQueueMoves(
    JNIEnv* env,
    jclass,
    jint expected_type,
    jlong expected_guid,
    jlong expected_current_guid,
    jlongArray expected_order,
    jlongArray packed_moves
) {
    if (!expected_order || !packed_moves) return JNI_FALSE;
    jsize count = env->GetArrayLength(expected_order);
    jsize moveFields = env->GetArrayLength(packed_moves);
    if (count < 2 || moveFields < 3 || moveFields % 3 != 0 || moveFields / 3 >= count) return JNI_FALSE;
    std::vector<jlong> expected(count);
    std::vector<jlong> moves(moveFields);
    env->GetLongArrayRegion(expected_order, 0, count, expected.data());
    env->GetLongArrayRegion(packed_moves, 0, moveFields, moves.data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return JNI_FALSE;
    uintptr_t plist = getActivePlaylistPtr();
    if (!plist ||
        *reinterpret_cast<const int32_t*>(plist + 0x38) != expected_type ||
        *reinterpret_cast<const int64_t*>(plist + 0x28) != expected_guid ||
        *reinterpret_cast<const uint8_t*>(plist + 0x91) ||
        trackGuid(*reinterpret_cast<void* const*>(plist + 0xa8)) != expected_current_guid) {
        return JNI_FALSE;
    }

    // Hold the host lock across validation and the batch so another queue cannot receive these moves.
    return applyLinearQueueMoves(plist, expected, moves) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeMoveActiveQueueTrack(
    JNIEnv*,
    jclass,
    jlong from_guid,
    jlong to_guid,
    jboolean place_after
) {
    if (from_guid == 0 || to_guid == 0 || from_guid == to_guid) return JNI_FALSE;
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return JNI_FALSE;
    uintptr_t plist = getActivePlaylistPtr();
    if (!plist) return JNI_FALSE;

    uint8_t shuffled = *reinterpret_cast<const uint8_t*>(plist + 0x91);
    int64_t fGuid = static_cast<int64_t>(from_guid);
    int64_t tGuid = static_cast<int64_t>(to_guid);

    if (shuffled) {
        spliceUnplayedIntoShuffleList(plist, true);
        ListNode* shufSent = reinterpret_cast<ListNode*>(plist + 0x138);
        ListNode* src = nullptr;
        ListNode* dst = nullptr;
        int sources = 0, targets = 0;
        walkListNodes(shufSent, [&](ListNode* n) {
            int64_t g = trackGuid(n->value);
            if (g == fGuid) { src = n; ++sources; }
            if (g == tGuid) { dst = n; ++targets; }
        });
        if (sources != 1 || targets != 1) return JNI_FALSE;
        unlinkNode(src);
        if (place_after) insertAfter(dst, src); else insertBefore(dst, src);
        return JNI_TRUE;
    }

    LinearTrackNodes source{};
    LinearTrackNodes target{};
    int sources = 0, targets = 0;
    walkLinearTracks(plist, [&](int64_t guid, LinearTrackNodes track) {
        if (guid == fGuid) { source = track; ++sources; }
        if (guid == tGuid) { target = track; ++targets; }
    });
    if (sources != 1 || targets != 1) return JNI_FALSE;
    moveLinearTrack(plist, fGuid, source, target, place_after);
    return JNI_TRUE;
}


namespace {
struct HostTrackLoad {
    int type = 20;
    int reserved = 0;
    const char* albumName;
    int64_t album = 0;
    int64_t directory = 0;
    void* albumGroup = nullptr;
    int source = -1;
    bool skipDuplicates = false;
    uint8_t padding[3] = {};
    // GNU red-black tree header and size used by the host to cache source lookups.
    uintptr_t tree[6] = {};
};
static_assert(offsetof(HostTrackLoad, tree) == 0x30 && sizeof(HostTrackLoad) == 0x60);

constexpr uintptr_t kQueueEmptyStringSlot = 0x193dde8;
constexpr uintptr_t kQueueEmptyStringRep = 0x1994c40;

bool inHostLoadSegment(const dl_phdr_info& info, uintptr_t offset, size_t bytes, unsigned flags) {
    for (size_t i = 0; i < info.dlpi_phnum; ++i) {
        const auto& segment = info.dlpi_phdr[i];
        if (segment.p_type != PT_LOAD || (segment.p_flags & flags) != flags ||
            offset < segment.p_vaddr || bytes > segment.p_memsz) continue;
        if (offset - segment.p_vaddr <= segment.p_memsz - bytes) return true;
    }
    return false;
}

bool supportsQueueInsertion(uintptr_t base) {
    if (!base || !g_matched_offsets || std::strcmp(g_matched_offsets->version_label, "2.30.1")) return false;
    // Fingerprint the audited routines and the helpers that establish node ownership.
    static constexpr struct { uintptr_t offset; size_t size; uint64_t hash; } code[] = {
        {0x14a02f0, 0x60, 0x33bca26b24a80a40ULL}, // allocator
        {0x3a6928, 0x16c, 0x6576911d8890b37cULL}, // playlist constructor
        {0x3a6cd0, 0x59c, 0xc317f470fccfa2aaULL}, // playlist destructor and deleting destructor
        {0x3b1718, 0xc8, 0x6c9671c88b92997aULL}, // first subgroup
        {0x3b18f0, 0xac, 0xa607f185ad7af158ULL}, // Track lookup
        {0x3b1a80, 0x53c, 0xc5d76fd81c4192b4ULL}, // Track load and ownership
        {0x365918, 0x50, 0xd03aaed728d69f7cULL}, // load context tree cleanup
        {0x12f4b5c, 0xf0, 0x5453331350ee51dcULL}, // GNU string assignment
        {0x3b9018, 0x1fc, 0xf82da234a5dba274ULL}, // Track clone and append
        {0x12cd9c4, 0x1c, 0x6b0179bcfee6487eULL}, // host list append primitive
        {0x23d6e8, 0x158, 0xb53220f8de8c4f42ULL}, // host owner unlink
        {0xf6548, 0x54, 0x3b2087ca9216b244ULL}, // global lock construction
        {0x14a72e0, 0x5c, 0xf792b53cc8878097ULL}, // recursive mutex setup
        {0xf5200, 0x10, 0x62b59942f59544b8ULL}, // linear and tree node deallocation
        {0x12e19d8, 0x60, 0x5081d1faf40f9941ULL}, // tree successor
        {0x12e1d38, 0x180, 0x89c6156789999e22ULL}, // tree erase
        {0x3b2088, 0x12c, 0xdafe9c2e744e1fc6ULL}, // clone and album reference
        {0x3b94c0, 0x138, 0xf939191840fb6b5fULL}, // subgroup hash and track index rebuild
    };
    return dl_iterate_phdr([](dl_phdr_info* info, size_t, void* data) {
        const auto base = *static_cast<const uintptr_t*>(data);
        if (info->dlpi_addr != base) return 0;
        const auto& offsets = *g_matched_offsets;
        if (offsets.engine_ptr_off != 0x194bde0 || offsets.global_mutex_off != 0x194b700 ||
            offsets.active_plist_off != 0x25c0 ||
            !inHostLoadSegment(*info, offsets.engine_ptr_off, sizeof(void*), PF_R | PF_W) ||
            !inHostLoadSegment(*info, offsets.global_mutex_off, 2 * sizeof(void*), PF_R | PF_W) ||
            !inHostLoadSegment(*info, kQueueEmptyStringSlot, sizeof(void*), PF_R) ||
            !inHostLoadSegment(*info, kQueueEmptyStringRep, 25, PF_R)) return -1;
        for (const auto& range : code) {
            if (!inHostLoadSegment(*info, range.offset, range.size, PF_R | PF_X)) return -1;
            const auto* bytes = reinterpret_cast<const uint8_t*>(base + range.offset);
            uint64_t hash = 0xcbf29ce484222325ULL;
            for (size_t i = 0; i < range.size; ++i) hash = (hash ^ bytes[i]) * 0x100000001b3ULL;
            if (hash != range.hash) return -1;
        }
        const auto rep = *reinterpret_cast<const uintptr_t*>(base + kQueueEmptyStringSlot);
        if (rep != base + kQueueEmptyStringRep || *reinterpret_cast<const size_t*>(rep) ||
            *reinterpret_cast<const char*>(rep + 24)) return -1;
        return 1;
    }, &base) == 1;
}

using HostOwnerUnlink = void (*)(void*, void*);
HostOwnerUnlink originalQueueOwnerUnlink = nullptr;
bool queueRestorationInstalled = false;
std::atomic<uintptr_t> queueEngineOwner{0};
uintptr_t modifiedQueue = 0;
std::unordered_set<void*> insertedQueueTracks;
std::unordered_set<void*> insertedAlbumGroups;

void retainQueueObject(void* object) {
    auto* count = reinterpret_cast<uint32_t*>(static_cast<uint8_t*>(object) + 8);
    __atomic_add_fetch(count, 1, __ATOMIC_ACQ_REL);
}

void releaseQueueObject(void* object) {
    auto* count = reinterpret_cast<uint32_t*>(static_cast<uint8_t*>(object) + 8);
    if (__atomic_sub_fetch(count, 1, __ATOMIC_ACQ_REL) != 0) return;
    auto** vtable = *reinterpret_cast<void***>(object);
    if (reinterpret_cast<bool (*)(void*)>(vtable[2])(object)) {
        reinterpret_cast<void (*)(void*)>(vtable[1])(object);
    }
}

template <typename Visit>
void walkQueueAlbumTree(uintptr_t base, uintptr_t plist, Visit visit) {
    using Successor = uintptr_t (*)(uintptr_t);
    auto successor = reinterpret_cast<Successor>(base + 0x12e19d8);
    const uintptr_t header = plist + 0x48;
    auto entry = *reinterpret_cast<const uintptr_t*>(plist + 0x58);
    while (entry != header) {
        const auto next = successor(entry);
        visit(entry, *reinterpret_cast<void* const*>(entry + 0x28));
        entry = next;
    }
}

void* queueTrackAlbum(const void* track) {
    return *reinterpret_cast<void* const*>(static_cast<const uint8_t*>(track) + 0xa8);
}

// The linear nodes own their tracks. Shuffle nodes borrow the same objects.
// Move a cursor off a removed entry before freeing it, including when the
// host has moved the entry between subgroups or regenerated the shuffle list.
template <typename Remove>
void removeInsertedListEntries(ListNode* sentinel, ListNode*& cursor,
                               const std::unordered_set<void*>& inserted, Remove remove) {
    walkListNodes(sentinel, [&](ListNode* node) {
        if (!inserted.count(node->value)) return;
        if (cursor == node) cursor = node->prev;
        unlinkNode(node);
        remove(node);
    });
}

void restoreQueueSource(uintptr_t base, uintptr_t plist) {
    using FreeNode = void (*)(void*);
    auto freeLinearNode = reinterpret_cast<FreeNode>(base + 0xf5200);
    auto freeShuffleNode = reinterpret_cast<FreeNode>(base + 0x14a04e0);
    auto* groups = reinterpret_cast<ListNode*>(plist + 0x70);
    auto& linearGroup = *reinterpret_cast<ListNode**>(plist + 0x80);
    auto& linearCursor = *reinterpret_cast<ListNode**>(plist + 0x88);
    auto& linearTrack = *reinterpret_cast<void**>(plist + 0xa8);
    auto& shuffleTrack = *reinterpret_cast<void**>(plist + 0xb0);
    auto& shuffleCursor = *reinterpret_cast<ListNode**>(plist + 0x148);

    // Clear the session before calling any host cleanup helpers.
    queueEngineOwner.store(0, std::memory_order_release);
    modifiedQueue = 0;
    auto inserted = std::move(insertedQueueTracks);
    insertedQueueTracks.clear();
    auto albums = std::move(insertedAlbumGroups);
    auto unusedAlbums = albums;
    insertedAlbumGroups.clear();
    laterPlaylist = 0;
    laterTracks.clear();

    auto* shuffle = reinterpret_cast<ListNode*>(plist + 0x138);
    auto* pool = reinterpret_cast<ListNode*>(plist + 0x98);
    ListNode* unusedCursor = nullptr;
    removeInsertedListEntries(shuffle, shuffleCursor, inserted, freeShuffleNode);
    removeInsertedListEntries(pool, unusedCursor, inserted, freeShuffleNode);
    if (inserted.count(shuffleTrack)) {
        shuffleTrack = shuffleCursor && shuffleCursor != shuffle ? shuffleCursor->value : nullptr;
    }

    walkListNodes(groups, [&](ListNode* group) {
        auto* tracks = subgroupTracks(group);
        removeInsertedListEntries(tracks, linearCursor, inserted, [&](ListNode* node) {
            releaseQueueObject(node->value);
            freeLinearNode(node);
        });
        walkListNodes(tracks, [&](ListNode* node) { unusedAlbums.erase(queueTrackAlbum(node->value)); });
    });
    if (inserted.count(linearTrack)) {
        linearTrack = linearCursor && linearGroup && linearGroup != groups &&
            linearCursor != subgroupTracks(linearGroup) ? linearCursor->value : nullptr;
    }

    // Drop only album-map references introduced by our appends and no longer
    // used by a surviving track. The tree has a separate owning reference.
    if (!unusedAlbums.empty()) {
        using Erase = void* (*)(uintptr_t, uintptr_t);
        auto erase = reinterpret_cast<Erase>(base + 0x12e1d38);
        walkQueueAlbumTree(base, plist, [&](uintptr_t entry, void* album) {
            if (!unusedAlbums.count(album)) return;
            freeLinearNode(erase(entry, plist + 0x48));
            --*reinterpret_cast<size_t*>(plist + 0x68);
            releaseQueueObject(album);
        });
    }

    reinterpret_cast<void (*)(void*)>(base + 0x3b94c0)(reinterpret_cast<void*>(plist));
    // Keeping one reference per clone until cleanup prevents address reuse
    // when the host removes a track or reloads the contents of a playlist.
    for (auto* track : inserted) releaseQueueObject(track);
    for (auto* album : albums) releaseQueueObject(album);
}

void unlinkQueueOwner(void* playlist, void* owner) {
    const auto ownerAddress = reinterpret_cast<uintptr_t>(owner);
    if (ownerAddress && queueEngineOwner.load(std::memory_order_acquire) == ownerAddress) {
        const auto base = g_lib_base.load(std::memory_order_acquire);
        NeutronMutexGuard lock(base, g_matched_offsets);
        const auto plist = reinterpret_cast<uintptr_t>(playlist);
        if (lock.locked() && plist == modifiedQueue && plist == getActivePlaylistPtr()) {
            restoreQueueSource(base, plist);
        }
        originalQueueOwnerUnlink(playlist, owner);
        return;
    }
    originalQueueOwnerUnlink(playlist, owner);
}

void installQueueRestoration(uintptr_t base) {
    if (!supportsQueueInsertion(base)) return;
    queueRestorationInstalled = installHook16(base + 0x23d6e8, reinterpret_cast<void*>(unlinkQueueOwner),
        reinterpret_cast<void**>(&originalQueueOwnerUnlink), 0xd10183ff);
}

}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeInsertActiveQueueTracks(
    JNIEnv* env, jclass, jlongArray requested, jboolean playLater,
    jint expectedType, jlong expectedGuid, jlong expectedCurrent
) {
    if (!requested) return 0;
    const jsize count = env->GetArrayLength(requested);
    if (count <= 0 || count > static_cast<jsize>(kMaxListWalk)) return 0;
    std::vector<jlong> guids(count);
    env->GetLongArrayRegion(requested, 0, count, guids.data());
    if (env->ExceptionCheck()) return 0;

    const uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (!queueRestorationInstalled) return -1;
    NeutronMutexGuard lock(base, g_matched_offsets);
    if (!lock.locked()) return -1;
    const uintptr_t plist = getActivePlaylistPtr();
    if (!plist || !expectedType) return -2;
    if (modifiedQueue && modifiedQueue != plist) return -3;
    if (*reinterpret_cast<const int*>(plist + 0x38) != expectedType ||
        *reinterpret_cast<const int64_t*>(plist + 0x28) != expectedGuid) return -3;

    auto* groups = reinterpret_cast<ListNode*>(plist + 0x70);
    auto* firstGroup = groups->next;
    if (firstGroup == groups) return -2;
    if (!firstGroup->value) return -4;
    auto* firstTracks = subgroupTracks(firstGroup);
    if (firstTracks->next == firstTracks) return -4;

    auto* shuffleList = reinterpret_cast<ListNode*>(plist + 0x138);
    auto* shufflePool = reinterpret_cast<ListNode*>(plist + 0x98);
    const bool shuffled = *reinterpret_cast<const uint8_t*>(plist + 0x91);
    void* currentTrack = *reinterpret_cast<void* const*>(plist + (shuffled ? 0xb0 : 0xa8));
    if (!currentTrack && shuffled) currentTrack = *reinterpret_cast<void* const*>(plist + 0xa8);
    if (expectedCurrent && trackGuid(currentTrack) != expectedCurrent) return -3;

    QueueCursor linearCursor;
    if (playLater) {
        linearCursor = resolveLinearCursor(plist, currentTrack);
        if (!linearCursor.node) return -4;
    }

    auto* linearGroup = playLater ? linearCursor.group : groups->prev;
    if (!linearGroup->value) return -4;
    auto* linearEnd = subgroupTracks(linearGroup);
    auto* linearAnchor = playLater ? linearCursor.node : linearEnd->prev;
    if (linearAnchor == linearEnd) return -4;

    if (shuffled) spliceUnplayedIntoShuffleList(plist, true);
    auto* shuffleAnchor = shuffleList->prev;
    if (shuffled && playLater) {
        shuffleAnchor = nullptr;
        auto* hostCursor = *reinterpret_cast<ListNode* const*>(plist + 0x148);
        walkListNodes(shuffleList, [&](ListNode* node) {
            if (node->value == currentTrack && (!shuffleAnchor || node == hostCursor)) shuffleAnchor = node;
        });
        if (!shuffleAnchor) return -4;
        *reinterpret_cast<ListNode**>(plist + 0x148) = shuffleAnchor;
    }

    if (!isLaterQueue(plist)) {
        laterPlaylist = plist;
        laterPlaylistType = expectedType;
        laterPlaylistGuid = expectedGuid;
        laterTracks.clear();
    }

    if (playLater) {
        QueueTrackIdentities pending;
        if (shuffled) shuffleAnchor = playLaterAnchor(shuffleAnchor, shuffleList, laterTracks, &pending);
        linearAnchor = playLaterAnchor(linearAnchor, linearEnd, laterTracks, shuffled ? nullptr : &pending);
        laterTracks = std::move(pending);
    }

    using Allocate = void* (*)(size_t, size_t);
    using PlaylistFn = void (*)(void*);
    using EnsureFirstGroup = void* (*)(void*);
    using LoadTrack = void* (*)(void*, HostTrackLoad*, void*, const int64_t*);
    using AppendTrack = bool (*)(void*, void*, bool);
    auto* temporary = reinterpret_cast<Allocate>(base + 0x14a02f0)(0x150, 16);
    if (!temporary) return 0;
    reinterpret_cast<PlaylistFn>(base + 0x3a6928)(temporary);
    std::unique_ptr<void, PlaylistFn> cleanup(temporary, reinterpret_cast<PlaylistFn>(base + 0x3a7240));
    auto* subgroup = reinterpret_cast<EnsureFirstGroup>(base + 0x3b1718)(temporary);
    if (!subgroup) return 0;
    const char* empty = *reinterpret_cast<const char* const*>(base + kQueueEmptyStringSlot) + 24;
    using Assign = void* (*)(const char**, const char* const*);
    // The host's add-by-GUID path at 0x3529f0 initializes this context and
    // calls the tree cleanup at 0x352aac before releasing its GNU string.
    std::vector<void*> tracks;
    tracks.reserve(count);
    for (jlong guid : guids) {
        if (!guid) continue;
        HostTrackLoad load{};
        load.albumName = empty;
        load.tree[3] = load.tree[4] = reinterpret_cast<uintptr_t>(&load.tree[1]);
        const int64_t key[2] = {guid, 0};
        auto* track = reinterpret_cast<LoadTrack>(base + 0x3b18f0)(temporary, &load, subgroup, key);
        using DestroyTree = void (*)(void*, uintptr_t);
        reinterpret_cast<DestroyTree>(base + 0x365918)(load.tree, load.tree[2]);
        reinterpret_cast<Assign>(base + 0x12f4b5c)(&load.albumName, &empty);
        if (trackGuid(track) != guid) continue;
        tracks.push_back(track);
    }

    if (tracks.empty()) return 0;
    std::unordered_set<void*> previousAlbums;
    walkQueueAlbumTree(base, plist, [&](uintptr_t, void* album) { previousAlbums.insert(album); });
    auto* active = reinterpret_cast<void*>(plist);
    auto append = reinterpret_cast<AppendTrack>(base + 0x3b9018);
    auto* unique = reinterpret_cast<uint8_t*>(plist + 0x93);
    const uint8_t savedUnique = *unique;
    *unique = 0;
    jint added = 0;
    for (void* track : tracks) {
        const auto guid = trackGuid(track);
        auto* oldLinearTail = firstTracks->prev;
        auto* oldPoolTail = shufflePool->prev;
        if (!append(active, track, true)) continue;
        ++added;

        // 0x3b909c selects the first subgroup, 0x3b919c appends the clone there,
        // and 0x3b91c8 appends a second node for the same clone to the shuffle pool.
        auto* node = appendedQueueTail(firstTracks, oldLinearTail, guid);
        auto* shuffleNode = shuffled ? appendedQueueTail(shufflePool, oldPoolTail, guid) : nullptr;
        if (node && node->value != track && insertedQueueTracks.insert(node->value).second) {
            retainQueueObject(node->value);
            modifiedQueue = plist;
            const auto engine = *reinterpret_cast<const uintptr_t*>(base + g_matched_offsets->engine_ptr_off);
            queueEngineOwner.store(engine + 0x25a8, std::memory_order_release);
        }
        if (!node || node->value == track ||
            (shuffled && (!shuffleNode || shuffleNode->value != node->value))) {
            LOGE("Unexpected host append result; stopping after %d additions", added);
            break;
        }
        linearAnchor = placeQueueEntryAfter(linearAnchor, node);
        if (shuffled) shuffleAnchor = placeQueueEntryAfter(shuffleAnchor, shuffleNode);
        if (playLater) laterTracks.emplace(node->value, guid);
    }
    *unique = savedUnique;
    // Rebuild the host's GUID index from the final subgroup/node pairs and refresh
    // track indices. The source subgroup retains all of its original nodes.
    if (added) {
        walkQueueAlbumTree(base, plist, [&](uintptr_t, void* album) {
            if (album && !previousAlbums.count(album) && insertedAlbumGroups.insert(album).second) {
                retainQueueObject(album);
            }
        });
        reinterpret_cast<PlaylistFn>(base + 0x3b94c0)(active);
    }
    return added;
}
