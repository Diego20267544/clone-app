#include <sys/system_properties.h>
#include <cstring>
#include <mutex>
#include <string>
#include <map>
#include <atomic>
#include "./xdl.h"
#include <android/log.h>
#include <dlfcn.h>
#include "Dobby/dobby.h"
#include "VirtualSpoof.h"


#define LOG_TAG "VirtualSpoof"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

static int (*orig_system_property_get)(const char *name, char *value) = nullptr;
static std::mutex g_spoof_mutex;
static std::string g_manufacturer = "Google";
static std::string g_brand = "google";
static std::string g_model = "Pixel 6";
static std::string g_device = "oriole";
static std::string g_product = "oriole";
static std::string g_fingerprint = "google/oriole/oriole:12/SP1A.210812.015/7679548:user/release-keys";
static std::string g_serial = "1A2B3C4D5E6F";

// Clone App: per-process property overrides (VPN country, time zone) for clones.
static std::mutex g_override_mutex;
static std::map<std::string, std::string> g_overrides;
static std::atomic<bool> g_has_overrides(false);

static bool lookup_override(const char *name, std::string &out) {
    if (!g_has_overrides.load() || name == nullptr) return false;
    std::lock_guard<std::mutex> lock(g_override_mutex);
    auto it = g_overrides.find(name);
    if (it == g_overrides.end()) return false;
    out = it->second;
    return true;
}

typedef void (*prop_read_cb_t)(void *cookie, const char *name, const char *value, uint32_t serial);
static void (*orig_read_callback)(const prop_info *pi, prop_read_cb_t cb, void *cookie) = nullptr;

struct ReadCbCtx {
    prop_read_cb_t cb;
    void *cookie;
};

static void override_read_cb(void *c, const char *name, const char *value, uint32_t serial) {
    ReadCbCtx *ctx = (ReadCbCtx *) c;
    std::string ov;
    if (lookup_override(name, ov)) {
        ctx->cb(ctx->cookie, name, ov.c_str(), serial);
    } else {
        ctx->cb(ctx->cookie, name, value, serial);
    }
}

static void my_read_callback(const prop_info *pi, prop_read_cb_t cb, void *cookie) {
    if (!g_has_overrides.load() || cb == nullptr) {
        orig_read_callback(pi, cb, cookie);
        return;
    }
    ReadCbCtx ctx{cb, cookie};
    orig_read_callback(pi, override_read_cb, &ctx);
}

static void install_read_callback_hook() {
    static std::atomic<bool> installed(false);
    if (installed.exchange(true)) return;
    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (!handle) return;
    void *target = xdl_dsym(handle, "__system_property_read_callback", nullptr);
    if (target) {
        if (DobbyHook(target, (void *) my_read_callback, (void **) &orig_read_callback) != 0) {
            LOGD("read_callback hook failed");
        }
    }
    xdl_close(handle);
}

void setPropOverrideValue(const char *name, const char *value) {
    if (name == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(g_override_mutex);
        if (value == nullptr) g_overrides.erase(name);
        else g_overrides[name] = value;
        g_has_overrides.store(!g_overrides.empty());
    }
    install_read_callback_hook();
}

static int copy_spoofed_value(const std::string &source, char *value) {
    strcpy(value, source.c_str());
    return static_cast<int>(source.size());
}

void setDeviceSpoofValues(
        const char *manufacturer,
        const char *brand,
        const char *model,
        const char *device,
        const char *product,
        const char *fingerprint,
        const char *serial) {
    std::lock_guard<std::mutex> lock(g_spoof_mutex);
    if (manufacturer != nullptr) g_manufacturer = manufacturer;
    if (brand != nullptr) g_brand = brand;
    if (model != nullptr) g_model = model;
    if (device != nullptr) g_device = device;
    if (product != nullptr) g_product = product;
    if (fingerprint != nullptr) g_fingerprint = fingerprint;
    if (serial != nullptr) g_serial = serial;
    LOGD("[spoof] Updated profile: %s %s", g_manufacturer.c_str(), g_model.c_str());
}


int my_system_property_get(const char *name, char *value) {
    {
        std::string ov;
        if (lookup_override(name, ov)) {
            if (ov.size() >= PROP_VALUE_MAX) ov.resize(PROP_VALUE_MAX - 1);
            strcpy(value, ov.c_str());
            return static_cast<int>(ov.size());
        }
    }
    std::lock_guard<std::mutex> lock(g_spoof_mutex);
    if (strcmp(name, "ro.product.model") == 0) {
        return copy_spoofed_value(g_model, value);
    }
    if (strcmp(name, "ro.product.brand") == 0) {
        return copy_spoofed_value(g_brand, value);
    }
    if (strcmp(name, "ro.product.manufacturer") == 0) {
        return copy_spoofed_value(g_manufacturer, value);
    }
    if (strcmp(name, "ro.product.device") == 0) {
        return copy_spoofed_value(g_device, value);
    }
    if (strcmp(name, "ro.product.name") == 0) {
        return copy_spoofed_value(g_product, value);
    }
    if (strcmp(name, "ro.build.fingerprint") == 0) {
        return copy_spoofed_value(g_fingerprint, value);
    }
    if (strcmp(name, "ro.serialno") == 0) {
        return copy_spoofed_value(g_serial, value);
    }
    if (orig_system_property_get) {
        return orig_system_property_get(name, value);
    }
    value[0] = '\0';
    return 0;
}

void install_property_get_hook() {
    void* handle = xdl_open("libc.so", XDL_DEFAULT);
    void* target = xdl_dsym(handle, "__system_property_get", nullptr);
    if (target) {
        if (DobbyHook(target, (void*)my_system_property_get, (void**)&orig_system_property_get) == 0) {
            LOGD("Spoof installed successfully");
        } else {
            LOGD("Spoof hook failed");
        }
        xdl_close(handle);
    } else{
        xdl_close(handle);
    }

}


__attribute__((constructor)) void init_virtual_spoof()
{
    install_property_get_hook();
    LOGD("VirtualSpoof: __system_property_get hook loaded");
}
