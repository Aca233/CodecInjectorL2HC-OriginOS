#pragma once

#include <stddef.h>

namespace l2hc {

// Copies a regular ELF shared object at `path` into an anonymous memfd and loads it via
// android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD). This works around SELinux Enforcing policies
// (such as OriginOS 7 / Android 17 `bluetooth` domain) that allow reading `bluetooth_data_file`
// and executing `memfd_file`, while denying `bluetooth_data_file:execute`.
// Falls back to direct dlopen(path, flags) if memfd loading fails.
void* dlopen_external_via_memfd(
    const char* path,
    const char* soname,
    int flags,
    char* err_out,
    size_t err_cap);

}  // namespace l2hc
