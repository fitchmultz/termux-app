#ifndef TERMUX_JNI_H
#define TERMUX_JNI_H

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
    JNIEnv *env, jclass clazz, jstring cmd, jstring cwd, jobjectArray args, jobjectArray env_vars,
    jintArray process_id_array, jint rows, jint columns, jint cell_width, jint cell_height);

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv *env, jclass clazz,
                                                                     jint fd, jint rows, jint cols,
                                                                     jint cell_width,
                                                                     jint cell_height);

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(JNIEnv *env, jclass clazz, jint pid);

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(JNIEnv *env, jclass clazz,
                                                          jint file_descriptor);

#ifdef __cplusplus
}
#endif

#endif
