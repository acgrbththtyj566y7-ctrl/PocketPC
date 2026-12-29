#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <string.h>

#define LOG_TAG "PocketPC-QEMU"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
std::mutex g_mutex;
std::thread g_vm_thread;
std::atomic<int> g_state{0}; // 0 stopped, 1 starting/running, 2 stopping
void* g_qemu = nullptr;
std::string g_last_error;

using qemu_init_fn = void (*)(int, char**, char**);
using qemu_loop_fn = void (*)();
using qemu_cleanup_fn = void (*)();
using qemu_shutdown_fn = void (*)(int);

std::string jstring_to_string(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

void vm_worker(std::vector<std::string> args) {
    std::vector<char*> argv;
    argv.reserve(args.size() + 1);
    for (auto& arg : args) argv.push_back(arg.data());
    argv.push_back(nullptr);

    auto init = reinterpret_cast<qemu_init_fn>(dlsym(g_qemu, "qemu_init"));
    auto loop = reinterpret_cast<qemu_loop_fn>(dlsym(g_qemu, "qemu_main_loop"));
    auto cleanup = reinterpret_cast<qemu_cleanup_fn>(dlsym(g_qemu, "qemu_cleanup"));
    if (!init || !loop || !cleanup) {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_last_error = "QEMU symbols qemu_init/qemu_main_loop/qemu_cleanup are missing.";
        g_state = 0;
        return;
    }

    LOGI("Starting QEMU with %zu arguments", args.size());
    init(static_cast<int>(args.size()), argv.data(), nullptr);
    loop();
    cleanup();
    LOGI("QEMU main loop finished");
    g_state = 0;
}

void set_error(const std::string& message) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_last_error = message;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_pocketpc_app_MainActivity_nativeEngineStatus(JNIEnv* env, jobject) {
    std::string status;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        status = g_last_error;
    }
    if (status.empty()) {
        const int state = g_state.load();
        status = state == 0 ? "QEMU آماده است؛ ماشین مجازی خاموش است."
                 : state == 1 ? "QEMU در حال اجرا است."
                 : "درخواست خاموش‌سازی ارسال شد.";
    }
    return env->NewStringUTF(status.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_pocketpc_app_MainActivity_nativeStartVm(JNIEnv* env, jobject,
                                                  jobjectArray jargs,
                                                  jstring jromDir,
                                                  jstring jstorageDir) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_state.load() != 0) {
        g_last_error = "A virtual machine is already starting or running.";
        return JNI_FALSE;
    }

    if (g_vm_thread.joinable()) g_vm_thread.join();

    const std::string rom_dir = jstring_to_string(env, jromDir);
    const std::string storage_dir = jstring_to_string(env, jstorageDir);
    if (g_qemu == nullptr) {
        g_last_error = "QEMU library has not been loaded.";
        return JNI_FALSE;
    }

    // Limbo's compatibility layer reads these exported paths for BIOS and storage.
    void* compat = dlopen("libcompat-limbo.so", RTLD_NOW | RTLD_GLOBAL);
    if (compat) {
        auto base = reinterpret_cast<const char**>(dlsym(compat, "limbo_base_dir"));
        auto storage = reinterpret_cast<const char**>(dlsym(compat, "storage_base_dir"));
        if (base) *base = strdup(rom_dir.c_str());
        if (storage) *storage = strdup(storage_dir.c_str());
    }

    std::vector<std::string> args;
    const jsize count = env->GetArrayLength(jargs);
    args.reserve(static_cast<size_t>(count) + 1);
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        args.push_back(jstring_to_string(env, item));
        env->DeleteLocalRef(item);
    }
    if (args.empty()) {
        g_last_error = "No QEMU arguments were supplied.";
        return JNI_FALSE;
    }

    g_last_error.clear();
    g_state = 1;
    try {
        g_vm_thread = std::thread(vm_worker, std::move(args));
    } catch (const std::exception& error) {
        g_state = 0;
        g_last_error = std::string("Could not start QEMU worker thread: ") + error.what();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketpc_app_MainActivity_nativeStopVm(JNIEnv*, jobject) {
    if (!g_qemu) return;
    auto shutdown = reinterpret_cast<qemu_shutdown_fn>(dlsym(g_qemu, "qemu_system_shutdown_request"));
    if (!shutdown) {
        set_error("QEMU shutdown API is unavailable; the virtual machine is still running.");
        return;
    }
    int expected = 1;
    if (!g_state.compare_exchange_strong(expected, 2)) return;
    shutdown(3);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_pocketpc_app_MainActivity_nativeLoadEngine(JNIEnv* env, jobject, jstring jlibDir) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_qemu) return JNI_TRUE;
    const std::string dir = jstring_to_string(env, jlibDir);
    const std::string path = dir + "/libqemu-system-x86_64.so";
    g_qemu = dlopen("libqemu-system-x86_64.so", RTLD_NOW | RTLD_GLOBAL);
    if (!g_qemu) g_qemu = dlopen(path.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!g_qemu) {
        const char* error = dlerror();
        g_last_error = std::string("Could not load QEMU: ") + (error ? error : "unknown error");
        LOGE("%s", g_last_error.c_str());
        return JNI_FALSE;
    }
    g_last_error.clear();
    LOGI("QEMU engine loaded from %s", path.c_str());
    return JNI_TRUE;
}
