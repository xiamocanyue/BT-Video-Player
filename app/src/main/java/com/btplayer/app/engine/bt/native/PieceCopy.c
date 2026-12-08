#include <jni.h>
#include <stdint.h>

JNIEXPORT jboolean JNICALL
Java_com_btplayer_app_engine_bt_NativePieceCopy_copy(
    JNIEnv *env, jobject self, jlong address, jbyteArray destination, jint length
) {
    (void) self;
    if (address == 0 || destination == NULL || length <= 0 ||
        length > (*env)->GetArrayLength(env, destination)) {
        return JNI_FALSE;
    }
    const jbyte *source = (const jbyte *)(uintptr_t)address;
    (*env)->SetByteArrayRegion(env, destination, 0, length, source);
    return (*env)->ExceptionCheck(env) ? JNI_FALSE : JNI_TRUE;
}
