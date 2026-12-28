LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := termux
LOCAL_SRC_FILES := termux.c
LOCAL_CFLAGS := -O2 -Wall
include $(BUILD_SHARED_LIBRARY)
