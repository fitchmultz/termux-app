LOCAL_PATH:= $(call my-dir)
include $(CLEAR_VARS)
LOCAL_CPPFLAGS += -std=c++23 -fno-exceptions -fno-rtti -Wall -Wextra -Werror -Wshadow \
    -Wconversion -Wsign-conversion -Wundef -Wpedantic -Wswitch-enum -Wformat=2 \
    -Os -ffunction-sections -fdata-sections -fvisibility=hidden
LOCAL_BRANCH_PROTECTION := standard
LOCAL_LDLIBS := -llog
LOCAL_LDFLAGS += -Wl,--gc-sections -Wl,--version-script=$(LOCAL_PATH)/local-socket.map
LOCAL_MODULE := local-socket
LOCAL_SRC_FILES := local-socket-core.cpp local-socket.cpp
include $(BUILD_SHARED_LIBRARY)
