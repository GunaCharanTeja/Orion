#include <vulkan/vulkan.h>

#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <android/api-level.h>
#include "../adrenotools/include/adrenotools/driver.h"

#define LOG_TAG "System.out"
#define printf(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

typedef struct {
    void *handle;
    VkInstance instance;
    VkPhysicalDevice physicalDevice;
    PFN_vkGetPhysicalDeviceProperties getPhysicalDeviceProperties;
    PFN_vkEnumerateDeviceExtensionProperties enumerateDeviceExtensionProperties;
    PFN_vkEnumeratePhysicalDevices enumeratePhysicalDevices;
    PFN_vkDestroyInstance destroyInstance;
} VkProbe;

/*
 * All Vulkan probes share a mutex, stack-local handles, and one long-lived system
 * instance: concurrent calls and repeated dlclose("/system/lib64/libvulkan.so") /
 * vkDestroyInstance calls crashed on MediaTek Mali drivers (pthread_mutex_destroy
 * on a destroyed mutex and binder SharedRefBase double-destruction).
 */
static pthread_mutex_t g_vulkan_mutex = PTHREAD_MUTEX_INITIALIZER;
static int g_system_probed = 0; /* 0: untested, 1: ok, -1: failed */
static VkProbe g_system_probe = {0};
static VkPhysicalDeviceProperties g_system_props = {0};
static char g_system_version[64] = "Unknown";

static char *get_native_library_dir(JNIEnv *env, jobject context) {
    char *native_libdir = NULL;

    if (context != NULL) {
        jclass class_ = (*env)->FindClass(env, "com/orion/emu/core/AppUtils");
        jmethodID getNativeLibraryDir = class_ ? (*env)->GetStaticMethodID(env, class_, "getNativeLibDir",
                                                               "(Landroid/content/Context;)Ljava/lang/String;") : NULL;
        jstring nativeLibDir = getNativeLibraryDir ? (jstring)(*env)->CallStaticObjectMethod(env, class_,
                                                                     getNativeLibraryDir,
                                                                     context) : NULL;
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (nativeLibDir) {
            const char *utf = (*env)->GetStringUTFChars(env, nativeLibDir, NULL);
            if (utf) {
                native_libdir = strdup(utf);
                (*env)->ReleaseStringUTFChars(env, nativeLibDir, utf);
            }
            (*env)->DeleteLocalRef(env, nativeLibDir);
        }
        if (class_) (*env)->DeleteLocalRef(env, class_);
    }

    return native_libdir;
}

static char *get_driver_path(JNIEnv *env, jobject context, const char *driver_name) {
    char *driver_path = NULL;
    if (context == NULL || driver_name == NULL) return NULL;

    jclass contextWrapperClass = (*env)->FindClass(env, "android/content/ContextWrapper");
    jmethodID getFilesDir = contextWrapperClass ? (*env)->GetMethodID(env, contextWrapperClass, "getFilesDir", "()Ljava/io/File;") : NULL;
    jobject filesDirObj = getFilesDir ? (*env)->CallObjectMethod(env, context, getFilesDir) : NULL;
    jclass fileClass = filesDirObj ? (*env)->GetObjectClass(env, filesDirObj) : NULL;
    jmethodID getAbsolutePath = fileClass ? (*env)->GetMethodID(env, fileClass, "getAbsolutePath", "()Ljava/lang/String;") : NULL;
    jstring absolutePath = getAbsolutePath ? (jstring)(*env)->CallObjectMethod(env, filesDirObj, getAbsolutePath) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);

    if (absolutePath) {
        const char *absolute_path = (*env)->GetStringUTFChars(env, absolutePath, NULL);
        if (absolute_path) {
            if (asprintf(&driver_path, "%s/contents/adrenotools/%s/", absolute_path, driver_name) < 0)
                driver_path = NULL;
            (*env)->ReleaseStringUTFChars(env, absolutePath, absolute_path);
        }
        (*env)->DeleteLocalRef(env, absolutePath);
    }
    if (fileClass) (*env)->DeleteLocalRef(env, fileClass);
    if (filesDirObj) (*env)->DeleteLocalRef(env, filesDirObj);
    if (contextWrapperClass) (*env)->DeleteLocalRef(env, contextWrapperClass);

    return driver_path;
}

static char *get_library_name(JNIEnv *env, jobject context, const char *driver_name) {
    char *library_name = NULL;
    if (context == NULL || driver_name == NULL) return NULL;

    jclass adrenotoolsManager = (*env)->FindClass(env, "com/orion/emu/contents/AdrenotoolsManager");
    jmethodID constructor = adrenotoolsManager ? (*env)->GetMethodID(env, adrenotoolsManager, "<init>", "(Landroid/content/Context;)V") : NULL;
    jobject adrenotoolsManagerObj = constructor ? (*env)->NewObject(env, adrenotoolsManager, constructor, context) : NULL;
    jmethodID getLibraryName = adrenotoolsManagerObj ? (*env)->GetMethodID(env, adrenotoolsManager, "getLibraryName", "(Ljava/lang/String;)Ljava/lang/String;") : NULL;
    jstring driverNameObj = getLibraryName ? (*env)->NewStringUTF(env, driver_name) : NULL;
    jstring libraryName = driverNameObj ? (jstring)(*env)->CallObjectMethod(env, adrenotoolsManagerObj, getLibraryName, driverNameObj) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);

    if (libraryName) {
        const char *utf = (*env)->GetStringUTFChars(env, libraryName, NULL);
        if (utf) {
            library_name = strdup(utf);
            (*env)->ReleaseStringUTFChars(env, libraryName, utf);
        }
        (*env)->DeleteLocalRef(env, libraryName);
    }
    if (driverNameObj) (*env)->DeleteLocalRef(env, driverNameObj);
    if (adrenotoolsManagerObj) (*env)->DeleteLocalRef(env, adrenotoolsManagerObj);
    if (adrenotoolsManager) (*env)->DeleteLocalRef(env, adrenotoolsManager);

    return library_name;
}

static void *open_system_vulkan(void) {
    void *h = dlopen("/system/lib64/libvulkan.so", RTLD_NOLOAD | RTLD_LOCAL);
    if (!h) h = dlopen("/system/lib64/libvulkan.so", RTLD_LOCAL | RTLD_NOW);
    return h;
}

static void *open_custom_vulkan(JNIEnv *env, jobject context, const char *driver_name) {
    char *tmpdir = NULL;
    char *library_name = NULL;
    char *native_library_dir = NULL;
    char *driver_path = get_driver_path(env, context, driver_name);

    if (driver_path && (access(driver_path, F_OK) == 0)) {
        library_name = get_library_name(env, context, driver_name);
        native_library_dir = get_native_library_dir(env, context);
        if (asprintf(&tmpdir, "%s%s", driver_path, "temp") >= 0 && tmpdir) {
            mkdir(tmpdir, S_IRWXU | S_IRWXG);
        } else {
            tmpdir = NULL;
        }
    }

    void *handle = adrenotools_open_libvulkan(
        RTLD_LOCAL | RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, tmpdir, native_library_dir, driver_path, library_name, NULL, NULL
    );

    free(tmpdir);
    free(driver_path);
    free(library_name);
    free(native_library_dir);
    return handle;
}

static int is_system_driver(JNIEnv *env, jstring driverName) {
    if (driverName == NULL) return 1;
    const char *utf = (*env)->GetStringUTFChars(env, driverName, NULL);
    if (!utf) return 1;
    int sys = (strcmp(utf, "System") == 0);
    (*env)->ReleaseStringUTFChars(env, driverName, utf);
    return sys;
}

static VkResult create_probe(VkProbe *probe, int is_system, jstring driverName, JNIEnv *env, jobject context) {
    memset(probe, 0, sizeof(*probe));

    if (is_system) {
        probe->handle = open_system_vulkan();
    } else {
        const char *driver_name = (*env)->GetStringUTFChars(env, driverName, NULL);
        if (!driver_name) return VK_ERROR_INITIALIZATION_FAILED;
        probe->handle = open_custom_vulkan(env, context, driver_name);
        (*env)->ReleaseStringUTFChars(env, driverName, driver_name);
    }

    if (!probe->handle)
        return VK_ERROR_INITIALIZATION_FAILED;

    PFN_vkGetInstanceProcAddr gip = (PFN_vkGetInstanceProcAddr)dlsym(probe->handle, "vkGetInstanceProcAddr");
    PFN_vkCreateInstance createInstance = (PFN_vkCreateInstance)dlsym(probe->handle, "vkCreateInstance");
    PFN_vkEnumerateInstanceVersion enumerateInstanceVersion = (PFN_vkEnumerateInstanceVersion)dlsym(probe->handle, "vkEnumerateInstanceVersion");

    if (!gip || !createInstance || !enumerateInstanceVersion)
        return VK_ERROR_INITIALIZATION_FAILED;

    int apiLevel = android_get_device_api_level();

    VkApplicationInfo app_info = {};
    app_info.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app_info.pApplicationName = "Orion";
    app_info.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    app_info.pEngineName = "Orion";
    app_info.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    if (apiLevel > 32)
        app_info.apiVersion = VK_API_VERSION_1_0;
    else
        enumerateInstanceVersion(&app_info.apiVersion);

    VkInstanceCreateInfo create_info = {};
    create_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create_info.pNext = NULL;
    create_info.flags = 0;
    create_info.pApplicationInfo = &app_info;
    create_info.enabledLayerCount = 0;
    create_info.enabledExtensionCount = 0;

    VkResult result = createInstance(&create_info, NULL, &probe->instance);
    if (result != VK_SUCCESS)
        return result;

    probe->getPhysicalDeviceProperties = (PFN_vkGetPhysicalDeviceProperties)gip(probe->instance, "vkGetPhysicalDeviceProperties");
    probe->destroyInstance = (PFN_vkDestroyInstance)gip(probe->instance, "vkDestroyInstance");
    probe->enumerateDeviceExtensionProperties = (PFN_vkEnumerateDeviceExtensionProperties)gip(probe->instance, "vkEnumerateDeviceExtensionProperties");
    probe->enumeratePhysicalDevices = (PFN_vkEnumeratePhysicalDevices)gip(probe->instance, "vkEnumeratePhysicalDevices");

    if (!probe->getPhysicalDeviceProperties || !probe->destroyInstance || !probe->enumerateDeviceExtensionProperties || !probe->enumeratePhysicalDevices)
        return VK_ERROR_INITIALIZATION_FAILED;

    uint32_t deviceCount = 0;
    result = probe->enumeratePhysicalDevices(probe->instance, &deviceCount, NULL);
    if (result != VK_SUCCESS || deviceCount < 1)
        return VK_ERROR_INITIALIZATION_FAILED;

    VkPhysicalDevice *pdevices = malloc(sizeof(VkPhysicalDevice) * deviceCount);
    if (!pdevices)
        return VK_ERROR_OUT_OF_HOST_MEMORY;

    result = probe->enumeratePhysicalDevices(probe->instance, &deviceCount, pdevices);
    if (result == VK_SUCCESS && deviceCount >= 1)
        probe->physicalDevice = pdevices[0];
    free(pdevices);

    if (result != VK_SUCCESS || probe->physicalDevice == VK_NULL_HANDLE)
        return VK_ERROR_INITIALIZATION_FAILED;

    return VK_SUCCESS;
}

static void destroy_custom_probe(VkProbe *probe) {
    if (probe->instance != VK_NULL_HANDLE && probe->destroyInstance)
        probe->destroyInstance(probe->instance, NULL);
    if (probe->handle)
        dlclose(probe->handle);
    memset(probe, 0, sizeof(*probe));
}

static int ensure_system_probed(JNIEnv *env, jobject context) {
    if (g_system_probed != 0)
        return g_system_probed > 0;
    if (create_probe(&g_system_probe, 1, NULL, env, context) != VK_SUCCESS) {
        g_system_probed = -1;
        return 0;
    }
    g_system_probe.getPhysicalDeviceProperties(g_system_probe.physicalDevice, &g_system_props);
    snprintf(
        g_system_version, sizeof(g_system_version), "%d.%d.%d",
        VK_VERSION_MAJOR(g_system_props.apiVersion),
        VK_VERSION_MINOR(g_system_props.apiVersion),
        VK_VERSION_PATCH(g_system_props.apiVersion)
    );
    g_system_probed = 1;
    return 1;
}

JNIEXPORT jstring JNICALL
Java_com_orion_emu_core_GPUInformation_getVulkanVersion(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    pthread_mutex_lock(&g_vulkan_mutex);
    if (is_system_driver(env, driverName)) {
        const char *out = ensure_system_probed(env, context) ? g_system_version : "Unknown";
        jstring res = (*env)->NewStringUTF(env, out);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return res;
    }

    VkProbe probe;
    if (create_probe(&probe, 0, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to query custom Vulkan version");
        destroy_custom_probe(&probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return (*env)->NewStringUTF(env, "Unknown");
    }

    VkPhysicalDeviceProperties props = {};
    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    char versionBuf[64];
    snprintf(
        versionBuf, sizeof(versionBuf), "%d.%d.%d",
        VK_VERSION_MAJOR(props.apiVersion),
        VK_VERSION_MINOR(props.apiVersion),
        VK_VERSION_PATCH(props.apiVersion)
    );
    destroy_custom_probe(&probe);
    pthread_mutex_unlock(&g_vulkan_mutex);
    return (*env)->NewStringUTF(env, versionBuf);
}

JNIEXPORT jint JNICALL
Java_com_orion_emu_core_GPUInformation_getVendorID(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    pthread_mutex_lock(&g_vulkan_mutex);
    if (is_system_driver(env, driverName)) {
        jint vendor = ensure_system_probed(env, context) ? (jint)g_system_props.vendorID : 0;
        pthread_mutex_unlock(&g_vulkan_mutex);
        return vendor;
    }

    VkProbe probe;
    if (create_probe(&probe, 0, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to query custom vendorID");
        destroy_custom_probe(&probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return 0;
    }

    VkPhysicalDeviceProperties props = {};
    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    uint32_t vendorID = props.vendorID;
    destroy_custom_probe(&probe);
    pthread_mutex_unlock(&g_vulkan_mutex);
    return (jint)vendorID;
}

JNIEXPORT jstring JNICALL
Java_com_orion_emu_core_GPUInformation_getRenderer(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    pthread_mutex_lock(&g_vulkan_mutex);
    if (is_system_driver(env, driverName)) {
        const char *out = ensure_system_probed(env, context) ? g_system_props.deviceName : "Unknown";
        jstring res = (*env)->NewStringUTF(env, out);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return res;
    }

    VkProbe probe;
    if (create_probe(&probe, 0, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to query custom renderer");
        destroy_custom_probe(&probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return (*env)->NewStringUTF(env, "Unknown");
    }

    VkPhysicalDeviceProperties props = {};
    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    char deviceName[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE];
    memcpy(deviceName, props.deviceName, sizeof(deviceName));
    deviceName[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE - 1] = '\0';
    destroy_custom_probe(&probe);
    pthread_mutex_unlock(&g_vulkan_mutex);
    return (*env)->NewStringUTF(env, deviceName);
}

JNIEXPORT jobjectArray JNICALL
Java_com_orion_emu_core_GPUInformation_enumerateExtensions(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    pthread_mutex_lock(&g_vulkan_mutex);
    int isSys = is_system_driver(env, driverName);
    VkProbe customProbe;
    VkProbe *probe = NULL;

    if (isSys) {
        if (!ensure_system_probed(env, context)) {
            pthread_mutex_unlock(&g_vulkan_mutex);
            return (*env)->NewObjectArray(env, 0, (*env)->FindClass(env, "java/lang/String"), NULL);
        }
        probe = &g_system_probe;
    } else {
        if (create_probe(&customProbe, 0, driverName, env, context) != VK_SUCCESS) {
            destroy_custom_probe(&customProbe);
            pthread_mutex_unlock(&g_vulkan_mutex);
            return (*env)->NewObjectArray(env, 0, (*env)->FindClass(env, "java/lang/String"), NULL);
        }
        probe = &customProbe;
    }

    uint32_t extensionCount = 0;
    VkResult result = probe->enumerateDeviceExtensionProperties(probe->physicalDevice, NULL, &extensionCount, NULL);
    if (result != VK_SUCCESS || extensionCount < 1) {
        printf("Failed to query extension count");
        if (!isSys) destroy_custom_probe(probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return (*env)->NewObjectArray(env, 0, (*env)->FindClass(env, "java/lang/String"), NULL);
    }

    VkExtensionProperties *extensionProperties = malloc(sizeof(VkExtensionProperties) * extensionCount);
    if (!extensionProperties) {
        if (!isSys) destroy_custom_probe(probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return (*env)->NewObjectArray(env, 0, (*env)->FindClass(env, "java/lang/String"), NULL);
    }

    result = probe->enumerateDeviceExtensionProperties(probe->physicalDevice, NULL, &extensionCount, extensionProperties);
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    if (result != VK_SUCCESS) {
        free(extensionProperties);
        if (!isSys) destroy_custom_probe(probe);
        pthread_mutex_unlock(&g_vulkan_mutex);
        return (*env)->NewObjectArray(env, 0, strClass, NULL);
    }

    jobjectArray extensions = (*env)->NewObjectArray(env, extensionCount, strClass, NULL);
    for (uint32_t i = 0; i < extensionCount; i++) {
        jstring s = (*env)->NewStringUTF(env, extensionProperties[i].extensionName);
        (*env)->SetObjectArrayElement(env, extensions, (jsize)i, s);
        (*env)->DeleteLocalRef(env, s);
    }

    free(extensionProperties);
    if (!isSys) destroy_custom_probe(probe);
    pthread_mutex_unlock(&g_vulkan_mutex);
    return extensions;
}
