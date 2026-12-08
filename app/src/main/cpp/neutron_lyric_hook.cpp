#include <android/log.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <link.h>
#include <sys/mman.h>
#include <unistd.h>

#define TAG "NeutronLyricHookNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

JavaVM* g_jvm = nullptr;
jclass g_hook_entry_cls = nullptr;
jmethodID g_on_lyrics_state_mid = nullptr;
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

void notifyJavaLyricsState(bool open) {
    if (!g_jvm || !g_hook_entry_cls || !g_on_lyrics_state_mid) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
        attached = true;
    } else if (res != JNI_OK || !env) {
        return;
    }
    env->CallStaticVoidMethod(g_hook_entry_cls, g_on_lyrics_state_mid, open ? JNI_TRUE : JNI_FALSE);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (attached) {
        g_jvm->DetachCurrentThread();
    }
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
};

static constexpr OffsetSet kKnownVersions[] = {
    {"2.30.1", 0x4bb508, 0x4c91f0, 0x4c9268, 0x4d38a0, 0x0, 0x0},
    {"2.28.2", 0x4a4700, 0x4b13e8, 0x4b1460, 0x4bba98, 0x22a38f8, 0x25b0},
};

std::atomic<uintptr_t> g_lib_base{0};
const OffsetSet* g_matched_offsets = nullptr;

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
        g_lib_base.store(phdr.base, std::memory_order_release);
        g_matched_offsets = matched;
        g_installed.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_neutronlyrichook_HookEntry_nativeGetActiveContainer(JNIEnv* env, jclass, jlongArray out_arr) {
    if (!out_arr || env->GetArrayLength(out_arr) < 3) return JNI_FALSE;
    const OffsetSet* offs = g_matched_offsets;
    uintptr_t base = g_lib_base.load(std::memory_order_acquire);
    if (!offs || !base || !offs->engine_ptr_off || !offs->active_plist_off) {
        return JNI_FALSE;
    }
    uintptr_t engine = *reinterpret_cast<const uintptr_t*>(base + offs->engine_ptr_off);
    if (!engine) return JNI_FALSE;
    uintptr_t plist = *reinterpret_cast<const uintptr_t*>(engine + offs->active_plist_off);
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
