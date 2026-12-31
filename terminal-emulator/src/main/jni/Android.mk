LOCAL_PATH:= $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE:= libtermux
LOCAL_SRC_FILES:= termux.c
LOCAL_BRANCH_PROTECTION := standard
LOCAL_CFLAGS += -std=c23 -Wall -Wextra -Werror -Wpedantic -Wmissing-prototypes -Wundef \
    -Wswitch-enum -Wformat=2 -Wconversion -Wsign-conversion -Wshadow \
    -Os -ffunction-sections -fdata-sections -fvisibility=hidden
LOCAL_LDFLAGS += -Wl,--gc-sections
include $(BUILD_SHARED_LIBRARY)
