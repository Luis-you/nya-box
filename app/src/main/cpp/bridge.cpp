#include <jni.h>
#include <dobby.h>
#include <elf.h>
#include <link.h>
#include <fstream>
#include <vector>
#include <cstring>
#include <string>
#include <android/log.h>
#include <cstdarg>
#include <cstdio>
#include <cinttypes>
#include <mutex>
#include <unistd.h>
import lsplant;

static std::mutex diagnostic_mutex;
static std::string diagnostic = "LSPlant d8b5d1d; ";
static void note(std::string_view message) {
    std::lock_guard lock(diagnostic_mutex);
    if (diagnostic.size() < 24000) { diagnostic.append(message); diagnostic += '\n'; }
}
// Capture this statically linked LSPlant's warnings/errors without replacing global liblog behavior.
extern "C" int kuangjia_art_log(int priority, const char* tag, const char* format, ...) {
    va_list args; va_start(args, format);
    char text[2048]; vsnprintf(text, sizeof(text), format, args); va_end(args);
    if (priority >= ANDROID_LOG_WARN) note(std::string(tag) + ": " + text);
    return __android_log_write(priority, tag, text);
}

// Advisory only: the first call reads this path once, the way every process inspects its own
// runtime. Nothing is mapped or written here; the actual proof comes from LSPlant::Init.
[[maybe_unused]] static std::string runtimeImage() {
    std::string path;
    dl_iterate_phdr([](dl_phdr_info* i, size_t, void* p) {
        std::string name(i->dlpi_name);
        if (name.ends_with("/libart.so")) { *static_cast<std::string*>(p) = name; return 1; }
        return 0;
    }, &path);
    if (!path.empty()) return path;
    std::ifstream maps("/proc/self/maps"); std::string row;
    while (std::getline(maps, row)) {
        auto pos = row.find('/');
        if (pos != std::string::npos && std::string_view(row).substr(pos).ends_with("/libart.so")) return row.substr(pos);
    }
    return {};
}

// Read the loaded ART file's symbol tables; dlsym alone omits hidden ART symbols.
class ArtSymbols {
    uintptr_t base = 0;
    std::vector<char> file;
public:
    ArtSymbols() {
        struct Image { uintptr_t base; std::string path; } image{};
        dl_iterate_phdr([](dl_phdr_info* i, size_t, void* p) {
            std::string name(i->dlpi_name);
            if (name.ends_with("/libart.so")) {
                auto* out = static_cast<Image*>(p);
                out->base = i->dlpi_addr; out->path = name; return 1;
            }
            return 0;
        }, &image);
        // Some linker namespaces omit ART from dl_iterate_phdr. Resolve the actual mapping,
        // rather than guessing a system/APEX location or a load address.
        if (image.path.empty()) {
            std::ifstream maps("/proc/self/maps"); std::string row;
            while (std::getline(maps, row)) {
                auto pos = row.find('/');
                if (pos == std::string::npos || !std::string_view(row).substr(pos).ends_with("/libart.so")) continue;
                uintptr_t start = 0, end = 0, offset = 0; char permissions[5]{};
                if (sscanf(row.c_str(), "%" SCNxPTR "-%" SCNxPTR " %4s %" SCNxPTR, &start, &end, permissions, &offset) == 4 && offset == 0) {
                    image.base = start; image.path = row.substr(pos); break;
                }
            }
        }
        base = image.base;
        std::ifstream in(image.path, std::ios::binary);
        file.assign(std::istreambuf_iterator<char>(in), {});
        note("ART=" + image.path + "; bytes=" + std::to_string(file.size()) + "; page=" + std::to_string(getpagesize()));
        if (!base) note("ART_MAPPING_NOT_FOUND");
        if (file.empty()) note("ART_FILE_NOT_READABLE");
    }
    bool loaded() const { return base != 0 && !file.empty(); }
    void* find(std::string_view name, bool prefix = false) const {        if (!base || file.size() < sizeof(Elf64_Ehdr)) return nullptr;
        auto* e = reinterpret_cast<const Elf64_Ehdr*>(file.data());
        if (memcmp(e->e_ident, ELFMAG, SELFMAG) || e->e_ident[EI_CLASS] != ELFCLASS64 ||
            e->e_shentsize != sizeof(Elf64_Shdr) || e->e_shoff > file.size() ||
            e->e_shnum > (file.size() - e->e_shoff) / sizeof(Elf64_Shdr)) return nullptr;
        auto* sections = reinterpret_cast<const Elf64_Shdr*>(file.data() + e->e_shoff);
        for (int i = 0; i < e->e_shnum; ++i) {
            auto& s = sections[i];
            if ((s.sh_type != SHT_SYMTAB && s.sh_type != SHT_DYNSYM) || s.sh_link >= e->e_shnum) continue;
            auto& strings = sections[s.sh_link];
            if (s.sh_offset > file.size() || s.sh_size > file.size() - s.sh_offset ||
                strings.sh_offset > file.size() || strings.sh_size > file.size() - strings.sh_offset) continue;
            auto* symbols = reinterpret_cast<const Elf64_Sym*>(file.data() + s.sh_offset);
            for (size_t j = 0; j < s.sh_size / sizeof(Elf64_Sym); ++j) {
                auto& symbol = symbols[j];
                if (!symbol.st_value || symbol.st_shndx == SHN_UNDEF || symbol.st_name >= strings.sh_size) continue;
                const char* text = file.data() + strings.sh_offset + symbol.st_name;
                size_t max = strings.sh_size - symbol.st_name;
                size_t len = strnlen(text, max);
                if (len == max) continue;
                std::string_view candidate(text, len);
                if (prefix ? candidate.starts_with(name) : candidate == name)
                    return reinterpret_cast<void*>(base + symbol.st_value);
            }
        }
        return nullptr;
    }
};
static bool ready = false;
// ART hooks are installed only on first use, and only after the guest runtime proved that an
// enabled, in-scope module requires them. Guests that run no module never reach this path.
static bool hiddenApiExemptions(JNIEnv* env) {
    jclass runtime = env->FindClass("dalvik/system/VMRuntime");
    if (!runtime || env->ExceptionCheck()) { env->ExceptionClear(); note("VMRuntime class unavailable"); return false; }
    jmethodID get = env->GetStaticMethodID(runtime, "getRuntime", "()Ldalvik/system/VMRuntime;");
    if (!get || env->ExceptionCheck()) { env->ExceptionClear(); note("VMRuntime.getRuntime unavailable"); return false; }
    jmethodID exempt = env->GetMethodID(runtime, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
    if (!exempt || env->ExceptionCheck()) { env->ExceptionClear(); note("VMRuntime.setHiddenApiExemptions unavailable"); return false; }
    // JNI_OnLoad is the supported unrestricted reflection entry point for this runtime.
    jobjectArray prefixes = env->NewObjectArray(1, env->FindClass("java/lang/String"), env->NewStringUTF("L"));
    env->CallVoidMethod(env->CallStaticObjectMethod(runtime, get), exempt, prefixes);
    if (env->ExceptionCheck()) { env->ExceptionClear(); note("Hidden API exemption call failed"); return false; }
    note("Hidden API exemption call completed");
    return true;
}
static bool exempted = false;
static bool ensureExemptions(JNIEnv* env) {
    if (exempted) return true;
    return exempted = hiddenApiExemptions(env);
}
static bool initialize(JNIEnv* env) {
    if (!ensureExemptions(env)) return false;
    note("ART=" + runtimeImage());
    static ArtSymbols art;
    if (!art.loaded()) note("ART_IMAGE_NOT_READABLE");
    lsplant::InitInfo info{
        .inline_hooker = [](void* target, void* replacement) -> void* {
            dobby_dummy_func_t original = nullptr;
            int result = DobbyHook(target, reinterpret_cast<dobby_dummy_func_t>(replacement), &original);
            if (result != 0) note("DobbyHook failed: code=" + std::to_string(result));
            return result == 0 ? reinterpret_cast<void*>(original) : nullptr;
        },
        .inline_unhooker = [](void* target) { return DobbyDestroy(target) == 0; },
        .art_symbol_resolver = [](std::string_view n) { return art.find(n); },
        .art_symbol_prefix_resolver = [](std::string_view n) { return art.find(n, true); }
    };
    ready = lsplant::Init(env, info);
    if (env->ExceptionCheck()) { env->ExceptionClear(); note("LSPlant left a pending JNI exception"); ready = false; }
    note(ready ? "LSPLANT_READY (requested)" : "LSPLANT_INIT_FAILED");
    return ready;
}
static bool ensureReady(JNIEnv* env) {
    static std::mutex init_mutex;
    std::lock_guard lock(init_mutex);
    return ready || initialize(env);
}
// Hidden API exemptions serve the container's own reflection (which runs with no module at all),
// not the ART hooks. Installing them must not depend on the module scope. They do not modify ART.
// ART hooks stay in initialize() and are installed only on first hook use.
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    hiddenApiExemptions(env);
    return JNI_VERSION_1_6;
}
extern "C" JNIEXPORT jstring JNICALL Java_dev_kuangjia_container_hook_NativeBridge_diagnostics(JNIEnv* env, jclass) {
    std::lock_guard lock(diagnostic_mutex); return env->NewStringUTF(diagnostic.c_str());
}
extern "C" JNIEXPORT jstring JNICALL Java_dev_kuangjia_container_hook_NativeBridge_runtimeImage(JNIEnv* env, jclass) {
    return env->NewStringUTF(runtimeImage().c_str());
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_kuangjia_container_hook_NativeBridge_ensureHiddenApiExemptions(JNIEnv* env, jclass) {
    return ensureExemptions(env);
}
extern "C" JNIEXPORT jstring JNICALL Java_dev_kuangjia_container_hook_NativeBridge_processAbi(JNIEnv* env, jclass) {
#if defined(__aarch64__)
    return env->NewStringUTF("arm64-v8a");
#elif defined(__x86_64__)
    return env->NewStringUTF("x86_64");
#else
    return env->NewStringUTF("unsupported");
#endif
}
extern "C" JNIEXPORT jobject JNICALL Java_dev_kuangjia_container_hook_NativeBridge_hook(JNIEnv* e, jclass, jobject target, jobject owner, jobject callback) {
    return ensureReady(e) ? lsplant::Hook(e, target, owner, callback) : nullptr;
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_kuangjia_container_hook_NativeBridge_deoptimize(JNIEnv* e, jclass, jobject target) {
    return ensureReady(e) && lsplant::Deoptimize(e, target);
}
