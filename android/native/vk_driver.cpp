// Custom Vulkan driver loader via libadrenotools (BSD-2-Clause) with safe dlopen fallback.
// Supports:
//   - HP_VK_DRIVER=custom (+ HP_VK_DRIVER_DIR, HP_VK_DRIVER_LIB, optional HP_VK_DRIVER_NAME)
//   - HP_VK_DRIVER=turnip (bundled libvulkan_turnip.so if present)
//   - HP_VK_DRIVER=system (stock Android libvulkan.so)
//   - HP_VK_DRIVER=auto   (System Vulkan by default; custom env overrides if explicitly set)
// Any custom driver load or adapter-probe failure falls back safely to System Vulkan.
#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vulkan/vulkan.h>
#ifdef HP_ADRENOTOOLS
#include <adrenotools/driver.h>
#endif

static PFN_vkGetInstanceProcAddr g_custom_gipa = nullptr;
static char g_vk_summary[384] = "Vulkan driver: System (default, path=libvulkan.so)";

extern "C" PFN_vkGetInstanceProcAddr hp_vk_get_instance_proc_addr(void) {
    return g_custom_gipa;
}

extern "C" const char* hp_vk_driver_summary(void) {
    return g_vk_summary;
}

static void setSummary(const char* fmt, const char* a = "", const char* b = "", const char* c = "", const char* d = "") {
    std::snprintf(g_vk_summary, sizeof(g_vk_summary), fmt,
        a ? a : "", b ? b : "", c ? c : "", d ? d : "");
    __android_log_print(ANDROID_LOG_INFO, "theforest", "[vulkan] %s", g_vk_summary);
}

static bool probeVulkanDriverHasAdapter(void* gipaRaw, std::string* outName = nullptr) {
    auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipaRaw);
    if (!gipa) return false;
    auto createInst = reinterpret_cast<PFN_vkCreateInstance>(gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!createInst) return false;
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance inst = VK_NULL_HANDLE;
    if (createInst(&ici, nullptr, &inst) != VK_SUCCESS || !inst) return false;
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(gipa(inst, "vkEnumeratePhysicalDevices"));
    auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(gipa(inst, "vkGetPhysicalDeviceProperties"));
    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(gipa(inst, "vkDestroyInstance"));
    uint32_t count = 0;
    bool ok = enumDevs && enumDevs(inst, &count, nullptr) == VK_SUCCESS && count > 0;
    if (ok && outName && getProps) {
        VkPhysicalDevice dev = VK_NULL_HANDLE;
        uint32_t one = 1;
        if (enumDevs(inst, &one, &dev) == VK_SUCCESS && dev != VK_NULL_HANDLE) {
            VkPhysicalDeviceProperties props{};
            getProps(dev, &props);
            *outName = props.deviceName;
        }
    }
    if (destroyInst) destroyInst(inst, nullptr);
    return ok;
}

static std::string querySystemVulkanGpu() {
    void* sysVk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!sysVk) return {};
    void* fn = dlsym(sysVk, "vkGetInstanceProcAddr");
    std::string name;
    if (fn) probeVulkanDriverHasAdapter(fn, &name);
    dlclose(sysVk);
    return name;
}

static void* openCustomVulkanLib(const char* tempDir, const std::string& hooks,
                                 const std::string& drvDir, const std::string& drvLib,
                                 const std::string& fullPath, std::string* outLoader) {
    void* h = nullptr;
#ifdef HP_ADRENOTOOLS
    if (!hooks.empty()) {
        h = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM,
            tempDir && *tempDir ? tempDir : nullptr, hooks.c_str(),
            drvDir.c_str(), drvLib.c_str(), nullptr, nullptr);
        if (h) {
            if (outLoader) *outLoader = "libadrenotools";
            return h;
        }
    }
#else
    (void)tempDir;
    (void)hooks;
    (void)drvDir;
    (void)drvLib;
#endif
    h = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (h && outLoader) *outLoader = "dlopen";
    return h;
}

static void* resolveInstanceProcAddr(void* h) {
    void* fn = dlsym(h, "vkGetInstanceProcAddr");
    if (!fn) fn = dlsym(h, "vk_icdGetInstanceProcAddr");
    return fn;
}

extern "C" void hp_load_custom_vulkan_driver(const char* tempDir) {
    g_custom_gipa = nullptr;

    Dl_info dli{};
    std::string hooks;
    if (dladdr(reinterpret_cast<const void*>(&hp_load_custom_vulkan_driver), &dli) && dli.dli_fname) {
        hooks = dli.dli_fname;
        auto slash = hooks.rfind('/');
        if (slash != std::string::npos) hooks.resize(slash + 1);
        else hooks.clear();
    }

    const char* mode = std::getenv("HP_VK_DRIVER");
    if (!mode || !*mode) mode = "auto";
    const char* extDir = std::getenv("HP_VK_DRIVER_DIR");
    const char* extLib = std::getenv("HP_VK_DRIVER_LIB");
    const char* extName = std::getenv("HP_VK_DRIVER_NAME");

    if (std::strcmp(mode, "system") == 0) {
        std::string gpu = querySystemVulkanGpu();
        setSummary("Vulkan driver: System (selected, gpu='%s', path=libvulkan.so)", gpu.c_str());
        return;
    }

    std::string drvDir, drvLib, label;
    if (std::strcmp(mode, "custom") == 0) {
        if (!extDir || !*extDir || !extLib || !*extLib) {
            setSummary("Vulkan driver: System fallback (custom mode selected but no driver imported)");
            return;
        }
        drvDir = extDir;
        drvLib = extLib;
        label = (extName && *extName) ? extName : drvLib;
    } else if (std::strcmp(mode, "turnip") == 0) {
        std::string bundled = hooks + "libvulkan_turnip.so";
        if (hooks.empty() || access(bundled.c_str(), R_OK) != 0) {
            setSummary("Vulkan driver: System fallback (no bundled Turnip, path=libvulkan.so)");
            return;
        }
        drvDir = hooks;
        drvLib = "libvulkan_turnip.so";
        label = "Mesa Turnip (bundled)";
    } else {
        if (extDir && *extDir && extLib && *extLib) {
            drvDir = extDir;
            drvLib = extLib;
            label = (extName && *extName) ? extName : drvLib;
        } else {
            std::string gpu = querySystemVulkanGpu();
            setSummary("Vulkan driver: System (auto, gpu='%s', path=libvulkan.so)", gpu.c_str());
            return;
        }
    }

    if (!drvDir.empty() && drvDir.back() != '/') drvDir += '/';
    std::string fullPath = drvDir + drvLib;
    if (access(fullPath.c_str(), R_OK) != 0) {
        setSummary("Vulkan driver: System fallback (driver file missing: %s)", fullPath.c_str());
        return;
    }

    std::string loader;
    void* h = openCustomVulkanLib(tempDir, hooks, drvDir, drvLib, fullPath, &loader);
    if (h) {
        void* fn = resolveInstanceProcAddr(h);
        std::string adapterName;
        if (fn && probeVulkanDriverHasAdapter(fn, &adapterName)) {
            g_custom_gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(fn);
            setSummary("Vulkan driver: Custom '%s' (adapter='%s', loader=%s, path='%s')",
                label.c_str(),
                adapterName.empty() ? drvLib.c_str() : adapterName.c_str(),
                loader.c_str(),
                fullPath.c_str());
        } else {
            dlclose(h);
            setSummary("Vulkan driver: System fallback (custom '%s' yielded 0 adapters, path='%s')",
                label.c_str(), fullPath.c_str());
        }
    } else {
        const char* err = dlerror();
        setSummary("Vulkan driver: System fallback (custom '%s' load failed: %s, path='%s')",
            label.c_str(), err ? err : "unknown", fullPath.c_str());
    }
}
