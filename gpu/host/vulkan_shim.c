// SPDX-License-Identifier: GPL-3.0-or-later

// libidroid_vulkan.so: the Vulkan loader of a gpu-host given --driver DIR (gpu-host.cpp,
// use_driver), where the device's own driver is below metal2vulkan's floor (Adreno 740's
// Qualcomm driver has no shaderInt64) and DIR holds one that is not (Mesa's Turnip).
//
// Its soname is libvulkan.so.1, the first name metal2vulkan's runtime opens the loader by, so
// once gpu-host has loaded it (and the library's compile helpers have it preloaded, LD_PRELOAD)
// it is the loader the runtime finds. Its one function, vkGetInstanceProcAddr, opens at its first
// call the system's own loader through libadrenotools, which has that loader take the driver in
// IDROID_VULKAN_DRIVER_DIR (libvulkan_freedreno.so, or IDROID_VULKAN_DRIVER_NAME) in place of the
// vendor's, with its hooks from IDROID_VULKAN_HOOK_DIR (the package's native library directory),
// and hands every call to it. The system's loader stays the one that presents: Android's
// swapchain is the loader's, over the driver's VK_ANDROID_native_buffer. Where adrenotools opens
// nothing, the system's loader with the vendor's driver, as without --driver.
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <adrenotools/driver.h>

typedef void (*VoidFunction)(void);
typedef VoidFunction (*GetInstanceProcAddr)(void* instance, const char* name);

static GetInstanceProcAddr target;
static pthread_once_t once = PTHREAD_ONCE_INIT;

static void open_loader(void) {
    const char* dir = getenv("IDROID_VULKAN_DRIVER_DIR");
    const char* hooks = getenv("IDROID_VULKAN_HOOK_DIR");
    const char* name = getenv("IDROID_VULKAN_DRIVER_NAME");
    if (!name) name = "libvulkan_freedreno.so";
    void* loader = NULL;
    if (dir && hooks)
        loader = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, NULL, hooks, dir,
                                            name, NULL, NULL);
    if (loader) {
        fprintf(stderr, "libidroid_vulkan: the driver %s%s\n", dir, name);
    } else {
        fprintf(stderr, "libidroid_vulkan: no driver %s%s: the system's\n", dir ? dir : "", name);
        loader = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (loader) target = (GetInstanceProcAddr)dlsym(loader, "vkGetInstanceProcAddr");
}

// IDROID_VULKAN_HIDE_EXTENSIONS: device extensions, separated by commas, that the library is
// not told of (vkEnumerateDeviceExtensionProperties leaves them out), so that it takes the form
// it takes on a device without them; each one hidden is said once. Gpu.java hides Turnip's
// VK_EXT_attachment_feedback_loop_layout (docs/gpu/adreno-740-turnip.md, the own-inputs form).
typedef struct {
    char name[256];
    uint32_t spec_version;
} ExtensionProperties;
typedef int32_t (*EnumerateDeviceExtensions)(void* device, const char* layer, uint32_t* count,
                                             ExtensionProperties* properties);
static EnumerateDeviceExtensions enumerate_device_extensions;

static int hidden(const char* name) {
    const char* list = getenv("IDROID_VULKAN_HIDE_EXTENSIONS");
    size_t len = strlen(name);
    for (const char* at = list; at && *at;) {
        const char* end = strchr(at, ',');
        size_t n = end ? (size_t)(end - at) : strlen(at);
        if (n == len && strncmp(at, name, n) == 0) return 1;
        at = end ? end + 1 : NULL;
    }
    return 0;
}

static int32_t enumerate_shown(void* device, const char* layer, uint32_t* count,
                               ExtensionProperties* properties) {
    uint32_t n = 0;
    int32_t r = enumerate_device_extensions(device, layer, &n, NULL);
    if (r < 0) return r;
    ExtensionProperties* all = calloc(n ? n : 1, sizeof *all);
    if (!all) return -1;  // VK_ERROR_OUT_OF_HOST_MEMORY
    r = enumerate_device_extensions(device, layer, &n, all);
    if (r < 0) {
        free(all);
        return r;
    }
    uint32_t shown = 0;
    static int said;
    for (uint32_t i = 0; i < n; i++) {
        if (!hidden(all[i].name)) {
            all[shown++] = all[i];
        } else if (properties && !said) {
            fprintf(stderr, "libidroid_vulkan: %s hidden\n", all[i].name);
        }
    }
    if (properties) said = 1;
    int32_t result = 0;
    if (!properties) {
        *count = shown;
    } else {
        uint32_t copied = *count < shown ? *count : shown;
        memcpy(properties, all, copied * sizeof *all);
        *count = copied;
        if (copied < shown) result = 5;  // VK_INCOMPLETE
    }
    free(all);
    return result;
}

__attribute__((visibility("default"))) VoidFunction vkGetInstanceProcAddr(void* instance,
                                                                          const char* name) {
    pthread_once(&once, open_loader);
    if (!target) return NULL;
    VoidFunction f = target(instance, name);
    if (f && getenv("IDROID_VULKAN_HIDE_EXTENSIONS") &&
        strcmp(name, "vkEnumerateDeviceExtensionProperties") == 0) {
        enumerate_device_extensions = (EnumerateDeviceExtensions)f;
        return (VoidFunction)enumerate_shown;
    }
    return f;
}
