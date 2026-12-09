# SPDX-License-Identifier: GPL-3.0-or-later
# libtcmirror.so (0.5.0 "Mirror screen") = the shared C colour conversion (native/yuv.c) + its JNI glue.
LOCAL_PATH := $(call my-dir)
NATIVE := $(LOCAL_PATH)/../../../../native

include $(CLEAR_VARS)
LOCAL_MODULE := tcmirror
LOCAL_SRC_FILES := mirror_jni.c $(NATIVE)/yuv.c
LOCAL_C_INCLUDES := $(NATIVE)
LOCAL_CFLAGS := -O3 -Wall -Wextra -Werror -std=c11
# The same .so (and build-id) from any checkout and NDK folder: the debug info names the sources relative to the
# repository and the NDK's headers under ndk/, not by where they happen to be on the build machine.
LOCAL_CFLAGS += -ffile-prefix-map=$(abspath $(LOCAL_PATH)/../../../..)=. -ffile-prefix-map=$(abspath $(NDK_ROOT))=ndk
LOCAL_ARM_MODE := arm
LOCAL_ARM_NEON := true
LOCAL_LDLIBS := -llog
include $(BUILD_SHARED_LIBRARY)
