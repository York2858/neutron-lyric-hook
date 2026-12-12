#include <algorithm>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <dlfcn.h>
#include <jni.h>
#include <link.h>
#include <mutex>
#include <pthread.h>
#include <random>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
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
std::atomic<bool> g_installed{false};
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

    std::memcpy(reinterpret_cast<void*>(target), &jump_pair, sizeof(jump_pair));
    uintptr_t rep_addr = reinterpret_cast<uintptr_t>(replacement);
    std::memcpy(reinterpret_cast<void*>(target + 8), &rep_addr, sizeof(rep_addr));
    __builtin___clear_cache(reinterpret_cast<char*>(target), reinterpret_cast<char*>(target + 16));
    mprotect(reinterpret_cast<void*>(page_start), len, PROT_READ | PROT_EXEC);

    *out_orig = tramp;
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

// The host's float and double normalizers both publish min/max as floats
// after processing the last block. Copy only the statistics, before teardown.
void captureMetrics(const uint8_t* analyzer, const uint8_t* context) {
    auto job = *reinterpret_cast<const int64_t* const*>(context + 8);
    if (!job) return;
    std::lock_guard<std::mutex> guard(g_analysis_mutex);
    if (!g_analysis_mode || !g_analysis_guid || *job != g_analysis_guid) return;
    const auto base = g_lib_base.load(std::memory_order_acquire);
    if (!base) return;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + 0x194bde0);
    if (!engine) return;
    const float lo = *reinterpret_cast<const float*>(analyzer + 0x28);
    const float hi = *reinterpret_cast<const float*>(analyzer + 0x2c);
    g_metrics = {0, std::max(std::abs(lo), std::abs(hi)), *reinterpret_cast<float*>(engine + 0x990)};
    if (g_analysis_mode != 2) return;
    // Same non-histogram block list used by the player's integrated
    // loudness routine. An album needs one relative gate across all tracks.
    auto state = *reinterpret_cast<const uint8_t* const*>(analyzer + 0x48);
    if (!state || *reinterpret_cast<const int*>(state) != 5) return;
    auto data = *reinterpret_cast<const uint8_t* const*>(state + 0x10);
    if (!data || *reinterpret_cast<const int*>(data + 0x158)) return;
    struct Block { double energy; const Block* next; };
    auto block = *reinterpret_cast<const Block* const*>(data + 0x148);
    for (; block; block = block->next) {
        if (g_metrics.size() > 1000000 || !std::isfinite(block->energy) || block->energy <= 0) {
            g_metrics.resize(3);
            break;
        }
        g_metrics.push_back(block->energy);
    }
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
}

using RunSourceScanFn = void (*)(uint32_t, const void*, bool);
using ReportScanCountsFn = void (*)(uint32_t, uint32_t, uint32_t, const void*);
using RunSourceRefreshFn = bool (*)(uint32_t);
RunSourceScanFn g_orig_run_source_scan = nullptr;
RunSourceRefreshFn g_orig_run_source_refresh = nullptr;
ReportScanCountsFn g_orig_report_scan_counts = nullptr;
std::mutex g_scan_mutex;
std::unordered_set<uint32_t> g_pending_scan_sources;
bool g_incremental = false;
jint g_changed_sources = 0;
jint g_scan_total = 0;
jint g_scan_completed = 0;
jlong g_scan_audio_files = 0;
std::chrono::steady_clock::time_point g_last_scan_update;
thread_local uint32_t* g_active_source_audio_files = nullptr;

void publishScanProgress() {
    g_last_scan_update = std::chrono::steady_clock::now();
    notifyJava(g_on_scan_progress_mid, g_scan_completed, g_scan_total,
               !g_incremental && g_orig_report_scan_counts ? g_scan_audio_files : static_cast<jlong>(-1),
               g_changed_sources);
}

void hook_report_scan_counts(uint32_t source, uint32_t audio_files, uint32_t changed_dirs, const void* path) {
    g_orig_report_scan_counts(source, audio_files, changed_dirs, path);
    // Neutron reports a cumulative file count for the source, including a final
    // report with source == 0. Only count reports on a worker started by this batch.
    auto* last = g_active_source_audio_files;
    if (!last || audio_files <= *last) return;
    const uint32_t added = audio_files - *last;
    *last = audio_files;
    std::lock_guard<std::mutex> lock(g_scan_mutex);
    const bool first_audio_files = g_scan_audio_files == 0;
    g_scan_audio_files += added;
    if (first_audio_files ||
        std::chrono::steady_clock::now() - g_last_scan_update >= std::chrono::milliseconds(200)) {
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
    const bool changed = g_orig_run_source_refresh(source);
    if (tracked) {
        std::lock_guard<std::mutex> lock(g_scan_mutex);
        if (changed) ++g_changed_sources;
        ++g_scan_completed;
        LOGI("Music source refresh: %d/%d, changed: %d", g_scan_completed, g_scan_total, g_changed_sources);
        publishScanProgress();
    }
    return changed;
}

void hook_run_source_scan(uint32_t source, const void* paths, bool show_progress) {
    bool tracked = false;
    if (show_progress && !paths) {
        std::lock_guard<std::mutex> lock(g_scan_mutex);
        tracked = !g_incremental && g_pending_scan_sources.erase(source) != 0;
    }
    if (!tracked) {
        g_orig_run_source_scan(source, paths, show_progress);
        return;
    }
    uint32_t audio_files = 0;
    auto* previous = g_active_source_audio_files;
    g_active_source_audio_files = &audio_files;
    g_orig_run_source_scan(source, paths, show_progress);
    g_active_source_audio_files = previous;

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

    ListNode* curIter = *reinterpret_cast<ListNode**>(plist + 0x148);
    if (!curIter || curIter == shufSent) {
        void* curTrack = *reinterpret_cast<void**>(plist + 0xb0);
        if (!curTrack) curTrack = *reinterpret_cast<void**>(plist + 0xa8);
        ListNode* found = nullptr;
        walkListNodes(shufSent, [&](ListNode* n) {
            if (!found && curTrack && n->value == curTrack) {
                found = n;
            }
        });
        if (!found && shufSent->next != shufSent) {
            found = shufSent->next;
        }
        *reinterpret_cast<ListNode**>(plist + 0x148) = found;
    }
}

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
        g_matched_offsets = matched;
        g_lib_base.store(phdr.base, std::memory_order_release);
        g_installed.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

// Neutron 2.30.1 arm64. The analysis dialog uses distinct workers for BPM
// and normalization. Let the host own both queues and their SQLite updates.
namespace {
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
    for (jsize start = 0; start < size && !empty; start += 256) {
        NeutronMutexGuard lock(base, offsets);
        if (!lock.locked()) return nullptr;
        auto db = *reinterpret_cast<uint8_t* const*>(base + 0x194bf08);
        if (!db || !*reinterpret_cast<void* const*>(db + 0x5d8)) return nullptr;
        for (jsize i = start; i < std::min(size, start + 256); ++i) {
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
    NeutronMutexGuard lock(base, offsets);
    if (!lock.locked()) return -1;
    auto engine = *reinterpret_cast<uint8_t* const*>(base + offsets->engine_ptr_off);
    auto db = *reinterpret_cast<void* const*>(base + 0x194bf08);
    if (!engine || !db) return -1;
    if (mode && path && mode != gainMode(engine)) return -2;
    auto worker = *reinterpret_cast<uint8_t* const*>(engine + (mode ? 0x2820 : 0x2848));
    if (!worker && !path) return 0;
    if (!worker) worker = reinterpret_cast<uint8_t* (*)(void*)>(base + (mode ? 0x301040 : 0x3010c0))(engine);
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

bool supportsMetadataReload(uintptr_t base, const OffsetSet* offsets) {
    if (!supportsBpm(base, offsets)) return false;
    static constexpr struct { uintptr_t offset; uint32_t code; } checks[] = {
        {0x3ab3a0, 0xd104c3ff}, {0x3ab4e8, 0x97fffb9c}, {0x3d8fa0, 0x320003e8},
        {0x3a9c70, 0xd000ad08}, {0x160c68, 0xd10143ff}, {0x51b530, 0xa9be4ff4},
        {0x51b5c0, 0xa9be4ff4}, {0x51cb60, 0xd10143ff}, {0x14a7288, 0x17b133de},
        {0x522c30, 0xf900041f}, {0x522c38, 0xf81d0ff5}, {0x51afb8, 0xf81d0ff5},
        {0x14a04e0, 0xb40000a0}, {0x522d30, 0xa9bc5ff8}
    };
    for (const auto& check : checks) {
        if (*reinterpret_cast<const uint32_t*>(base + check.offset) != check.code) return false;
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
        struct stat info{};
        return stat(path.c_str(), &info) == 0 && S_ISREG(info.st_mode) && info.st_size == size &&
            info.st_mtim.tv_sec * 1000LL + info.st_mtim.tv_nsec / 1000000 == modified;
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

    if (force_fresh_shuffle) {
        ListNode* curNode = nullptr;
        std::vector<ListNode*> rest;
        rest.reserve(allUnique.size());
        for (ListNode* n : allUnique) {
            if (!curNode && (n == curIter ||
                (curTrackPtr && n->value == curTrackPtr) ||
                (targetCurGuid != 0 && trackGuid(n->value) == targetCurGuid))) {
                curNode = n;
            } else {
                rest.push_back(n);
            }
        }
        if (rest.size() > 1) {
            auto rng = makeSeededRng();
            std::shuffle(rest.begin(), rest.end(), rng);
        }
        if (curNode) {
            insertBefore(shufSent, curNode);
        }
        for (ListNode* n : rest) {
            insertBefore(shufSent, n);
        }
        *reinterpret_cast<ListNode**>(plist + 0x148) = curNode ? curNode : shufSent->next;
        return JNI_TRUE;
    }

    if (!ordered_guids) {
        spliceUnplayedIntoShuffleList(plist, true);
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

    ListNode* resolvedCur = nullptr;
    auto checkCur = [&](ListNode* n) {
        if (!resolvedCur &&
            ((targetCurGuid != 0 && trackGuid(n->value) == targetCurGuid) ||
             (curTrackPtr && n->value == curTrackPtr) ||
             n == curIter)) {
            resolvedCur = n;
        }
    };

    std::unordered_set<ListNode*> placed;
    placed.reserve(allUnique.size());
    for (jlong g : desired) {
        auto it = byGuid.find(static_cast<int64_t>(g));
        if (it == byGuid.end()) continue;
        for (ListNode* n : it->second) {
            if (placed.insert(n).second) {
                insertBefore(shufSent, n);
                checkCur(n);
                break;
            }
        }
    }
    for (ListNode* n : allUnique) {
        if (placed.insert(n).second) {
            insertBefore(shufSent, n);
            checkCur(n);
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
        walkListNodes(shufSent, [&](ListNode* n) {
            int64_t g = trackGuid(n->value);
            if (!src && g == fGuid) src = n;
            if (!dst && g == tGuid) dst = n;
        });
        if (!src || !dst || src == dst) return JNI_FALSE;
        unlinkNode(src);
        if (place_after) insertAfter(dst, src); else insertBefore(dst, src);
        return JNI_TRUE;
    }

    LinearTrackNodes source{};
    LinearTrackNodes target{};
    walkLinearTracks(plist, [&](int64_t guid, LinearTrackNodes track) {
        if (!source.track && guid == fGuid) source = track;
        if (!target.track && guid == tGuid) target = track;
    });
    if (!source.track || !target.track) return JNI_FALSE;
    moveLinearTrack(plist, fGuid, source, target, place_after);
    return JNI_TRUE;
}
