// The Mac build of the headset's native sources (build.sh): logcat becomes stderr.
#pragma once
#include <cstdio>
enum { ANDROID_LOG_VERBOSE = 2, ANDROID_LOG_INFO = 4, ANDROID_LOG_WARN = 5, ANDROID_LOG_ERROR = 6 };
#define __android_log_print(level, tag, ...) (fprintf(stderr, "%s: ", tag), fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
