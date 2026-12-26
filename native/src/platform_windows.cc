module;

#include <cstddef>
#include <jni.h>
#include <windows.h>

module modinjector.platform;

import modinjector.injector;

static HMODULE library = nullptr;

void ShowMessage(const char *message) {
    MessageBoxA(nullptr, message, "ModInjector", MB_OK | MB_ICONINFORMATION);
}

void ExitLibraryThread() {
    FreeLibraryAndExitThread(library, 1);
}

void *JvmSymbol(const char *name) {
    return reinterpret_cast<void *>(GetProcAddress(GetModuleHandleW(L"jvm.dll"), name));
}

bool ReadSafely(const char *address, void *result, size_t size) {
    return ReadProcessMemory(GetCurrentProcess(), address, result, size, nullptr);
}

bool IsWritable(const void *address) {
    MEMORY_BASIC_INFORMATION memory = {};
    return VirtualQuery(address, &memory, sizeof(memory))
           && (memory.Protect & (PAGE_READWRITE | PAGE_WRITECOPY | PAGE_EXECUTE_READWRITE));
}

void NotifyLoaded() {
    constexpr DWORD frequency = 750, duration = 160; // Hz and ms, a short beep
    Beep(frequency, duration);
}

static DWORD WINAPI RunInjectorThread(LPVOID) {
    RunInjector();
    return 0;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        library = instance;
        HANDLE thread = CreateThread(nullptr, 0, &RunInjectorThread, nullptr, 0, nullptr);
        if (!thread) return FALSE;
        CloseHandle(thread); // the thread keeps running
    }
    return TRUE;
}
