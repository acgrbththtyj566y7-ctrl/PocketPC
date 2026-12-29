#include <jni.h>

// Deliberately a stub: this is not QEMU and cannot boot guest operating systems.
extern "C" JNIEXPORT jstring JNICALL
Java_com_pocketpc_app_MainActivity_nativeEngineStatus(JNIEnv* env, jobject) {
    return env->NewStringUTF("QEMU engine is not integrated in this build.");
}
