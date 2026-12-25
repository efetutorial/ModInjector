#pragma once

#include <cstddef>
#include <jni.h>

void ShowMessage(const char *message);
[[noreturn]] void ExitLibraryThread();
void *JvmSymbol(const char *name);
bool ReadSafely(const char *address, void *result, size_t size);
bool IsWritable(const void *address);
void NotifyLoaded();
