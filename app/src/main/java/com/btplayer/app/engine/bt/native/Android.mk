LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := btpiececopy
LOCAL_SRC_FILES := PieceCopy.c
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := btmpv
LOCAL_SRC_FILES := ../../../../../../../cpp/mpv_bridge.cpp
LOCAL_CPPFLAGS := -std=c++17 -fno-exceptions -fno-rtti
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
LOCAL_LDLIBS := -landroid -ldl -llog
include $(BUILD_SHARED_LIBRARY)
