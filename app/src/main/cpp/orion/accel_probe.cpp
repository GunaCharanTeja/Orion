// Frame generation, phase 1: what can an ordinary app (no root) reach on this phone? Reports, as text:
//   - which NPU/DSP/OpenCL libraries load by their plain name, and which entry points they have,
//   - the Android neural networks devices,
//   - what the Vulkan driver gives a compute engine (formats, 16-bit maths, subgroup sizes).
// Only reachable from the debug build's probe screen; it changes nothing on the phone.
#include <jni.h>
#include <android/NeuralNetworks.h>
#include <time.h>
#include <algorithm>
#include <dlfcn.h>
#include <android/api-level.h>
#include <android/log.h>
#include <vulkan/vulkan.h>
#include <sys/system_properties.h>
#include <string>
#include <vector>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace {

void line(std::string &out, const char *format, ...) __attribute__((format(printf, 2, 3)));
void line(std::string &out, const char *format, ...) {
    char buffer[512];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof buffer, format, args);
    va_end(args);
    out += buffer;
    out += '\n';
    __android_log_print(ANDROID_LOG_INFO, "AccelProbe", "%s", buffer);
}

std::string property(const char *name) {
    char value[PROP_VALUE_MAX] = {};
    __system_property_get(name, value);
    return value;
}

void libraries(std::string &out) {
    struct Wanted { const char *library; std::vector<const char *> symbols; };
    const std::vector<Wanted> wanted = {
        // MediaTek APU
        {"libneuron_adapter_mgvi.so", {"NeuronModel_create", "NeuronCompilation_create", "NeuronExecution_create", "NeuronMemory_createFromAHardwareBuffer", "Neuron_getVersion"}},
        {"libneuron_adapter.so", {"NeuronModel_create", "NeuronCompilation_create"}},
        {"libneuronusdk_adapter.mtk.so", {"NeuronModel_create"}},
        {"libneuron_runtime.7.so", {}},
        {"libneuron_runtime.so", {}},
        // Qualcomm Hexagon
        {"libcdsprpc.so", {"remote_handle64_open", "remote_handle64_invoke", "rpcmem_alloc", "fastrpc_mmap", "remote_session_control"}},
        {"libadsprpc.so", {"remote_handle64_open"}},
        {"libQnnHtp.so", {"QnnInterface_getProviders"}},
        {"libQnnSystem.so", {}},
        // generic
        {"libneuralnetworks.so", {"ANeuralNetworks_getDeviceCount", "ANeuralNetworksDevice_getName", "ANeuralNetworksCompilation_createForDevices", "ANeuralNetworksMemory_createFromAHardwareBuffer"}},
        {"libOpenCL.so", {"clGetPlatformIDs", "clCreateImage"}},
        {"libvulkan.so", {"vkCreateInstance"}},
    };
    line(out, "== Libraries, loaded by their plain name (what an app may do)");
    for (const Wanted &item : wanted) {
        void *handle = dlopen(item.library, RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            const char *why = dlerror();
            line(out, "  %-30s NO   %.110s", item.library, why ? why : "");
            continue;
        }
        std::string found;
        for (const char *symbol : item.symbols) {
            found += dlsym(handle, symbol) ? " +" : " -";
            found += symbol;
        }
        line(out, "  %-30s YES %s", item.library, found.c_str());
        // not dlclose: a neural networks driver may be stopped by it, and the probe is short-lived
    }
}

void neuralNetworks(std::string &out) {
    line(out, "== Android neural networks devices");
    void *handle = dlopen("libneuralnetworks.so", RTLD_NOW | RTLD_LOCAL);
    if (!handle) { line(out, "  libneuralnetworks.so does not load"); return; }
    using Count = int (*)(uint32_t *);
    using Get = int (*)(uint32_t, void **);
    using Name = int (*)(const void *, const char **);
    using Type = int (*)(const void *, int32_t *);
    using Version = int (*)(const void *, const char **);
    auto count = (Count) dlsym(handle, "ANeuralNetworks_getDeviceCount");
    auto get = (Get) dlsym(handle, "ANeuralNetworks_getDevice");
    auto name = (Name) dlsym(handle, "ANeuralNetworksDevice_getName");
    auto type = (Type) dlsym(handle, "ANeuralNetworksDevice_getType");
    auto version = (Version) dlsym(handle, "ANeuralNetworksDevice_getVersion");
    uint32_t devices = 0;
    if (!count || !get || !name || count(&devices) != 0) { line(out, "  device list not available"); return; }
    line(out, "  %u device(s)", devices);
    for (uint32_t i = 0; i < devices; i++) {
        void *device = nullptr;
        if (get(i, &device) != 0) continue;
        const char *deviceName = "?", *deviceVersion = "?";
        int32_t kind = 0;
        name(device, &deviceName);
        if (type) type(device, &kind);   // 1 other, 2 cpu, 3 gpu, 4 accelerator
        if (version) version(device, &deviceVersion);
        line(out, "  [%u] %s  type=%d  version=%s", i, deviceName, kind, deviceVersion);
    }
}

const char *yes(bool value) { return value ? "yes" : "no"; }

void vulkan(std::string &out) {
    line(out, "== Vulkan, as a compute engine sees it");
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo = &app;
    VkInstance instance = VK_NULL_HANDLE;
    VkResult made = vkCreateInstance(&info, nullptr, &instance);
    if (made != VK_SUCCESS) {
        app.apiVersion = VK_API_VERSION_1_1;
        made = vkCreateInstance(&info, nullptr, &instance);
    }
    if (made != VK_SUCCESS) { line(out, "  no instance (%d)", made); return; }
    uint32_t count = 0;
    vkEnumeratePhysicalDevices(instance, &count, nullptr);
    std::vector<VkPhysicalDevice> devices(count);
    vkEnumeratePhysicalDevices(instance, &count, devices.data());
    for (VkPhysicalDevice device : devices) {
        VkPhysicalDeviceProperties properties;
        vkGetPhysicalDeviceProperties(device, &properties);
        line(out, "  %s  api %u.%u.%u  driver 0x%x  vendor 0x%x", properties.deviceName,
             VK_VERSION_MAJOR(properties.apiVersion), VK_VERSION_MINOR(properties.apiVersion), VK_VERSION_PATCH(properties.apiVersion),
             properties.driverVersion, properties.vendorID);

        uint32_t extensionCount = 0;
        vkEnumerateDeviceExtensionProperties(device, nullptr, &extensionCount, nullptr);
        std::vector<VkExtensionProperties> extensions(extensionCount);
        vkEnumerateDeviceExtensionProperties(device, nullptr, &extensionCount, extensions.data());
        auto has = [&](const char *wanted) {
            for (const VkExtensionProperties &e : extensions) if (!strcmp(e.extensionName, wanted)) return true;
            return false;
        };
        line(out, "  extensions: sync2=%s  external_memory_ahb=%s  subgroup_size_control=%s  float16_int8=%s  qcom_image_processing=%s  cubic_filter=%s",
             yes(has("VK_KHR_synchronization2")), yes(has("VK_ANDROID_external_memory_android_hardware_buffer")),
             yes(has("VK_EXT_subgroup_size_control")), yes(has("VK_KHR_shader_float16_int8")),
             yes(has("VK_QCOM_image_processing")), yes(has("VK_EXT_filter_cubic") || has("VK_IMG_filter_cubic")));

        // 16-bit float arithmetic and subgroup facts
        VkPhysicalDeviceVulkan11Properties p11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_PROPERTIES};
        VkPhysicalDeviceVulkan12Features f12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
        VkPhysicalDeviceVulkan11Features f11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
        VkPhysicalDeviceFeatures2 features{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        VkPhysicalDeviceProperties2 props2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        if (properties.apiVersion >= VK_API_VERSION_1_2) {
            f11.pNext = &f12;
            features.pNext = &f11;
            props2.pNext = &p11;
            auto getFeatures = (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2");
            auto getProps = (PFN_vkGetPhysicalDeviceProperties2) vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceProperties2");
            if (getFeatures && getProps) {
                getFeatures(device, &features);
                getProps(device, &props2);
                line(out, "  shaderFloat16=%s  storage16=%s  shaderInt16=%s  subgroup size=%u  subgroup ops=0x%x",
                     yes(f12.shaderFloat16), yes(f11.storageBuffer16BitAccess), yes(features.features.shaderInt16),
                     p11.subgroupSize, p11.subgroupSupportedOperations);
            }
        }

        struct Format { VkFormat format; const char *name; };
        const Format formats[] = {
            {VK_FORMAT_A2B10G10R10_UNORM_PACK32, "A2B10G10R10_UNORM (storage)"},
            {VK_FORMAT_R8G8B8A8_UNORM, "R8G8B8A8_UNORM (storage)"},
            {VK_FORMAT_R16G16_SFLOAT, "R16G16_SFLOAT (storage)"},
            {VK_FORMAT_R16G16B16A16_SFLOAT, "R16G16B16A16_SFLOAT (storage)"},
            {VK_FORMAT_R32_SFLOAT, "R32_SFLOAT (storage)"},
            {VK_FORMAT_R8_UNORM, "R8_UNORM (storage)"},
        };
        std::string formatText;
        for (const Format &f : formats) {
            VkFormatProperties support;
            vkGetPhysicalDeviceFormatProperties(device, f.format, &support);
            bool storage = support.optimalTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT;
            bool sampled = support.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            char piece[160];
            snprintf(piece, sizeof piece, "    %-30s storage=%s linear=%s\n", f.name, yes(storage), yes(sampled));
            formatText += piece;
        }
        out += formatText;
    }
    vkDestroyInstance(instance, nullptr);
}


// ---- How fast is the NPU for the kind of network a frame generator would use? A stack of 3x3 convolutions at low
// resolution, as quantised 8-bit and as 16-bit float, on every accelerator Android names. Android's own neural networks
// interface is used because both vendors sit behind it; it says nothing about their own, faster, interfaces.
#pragma clang diagnostic ignored "-Wunguarded-availability"
#pragma clang diagnostic ignored "-Wunguarded-availability-new"

struct Nn {
    void *handle = nullptr;
    // declared here, by hand: the header offers some of these only from Android 10, and Orion starts at 9
    int (*ANeuralNetworksModel_create)(ANeuralNetworksModel **) = nullptr;
    void (*ANeuralNetworksModel_free)(ANeuralNetworksModel *) = nullptr;
    int (*ANeuralNetworksModel_addOperand)(ANeuralNetworksModel *, const ANeuralNetworksOperandType *) = nullptr;
    int (*ANeuralNetworksModel_setOperandValue)(ANeuralNetworksModel *, int32_t, const void *, size_t) = nullptr;
    int (*ANeuralNetworksModel_addOperation)(ANeuralNetworksModel *, ANeuralNetworksOperationType, uint32_t, const uint32_t *, uint32_t, const uint32_t *) = nullptr;
    int (*ANeuralNetworksModel_identifyInputsAndOutputs)(ANeuralNetworksModel *, uint32_t, const uint32_t *, uint32_t, const uint32_t *) = nullptr;
    int (*ANeuralNetworksModel_finish)(ANeuralNetworksModel *) = nullptr;
    int (*ANeuralNetworksModel_getSupportedOperationsForDevices)(const ANeuralNetworksModel *, const ANeuralNetworksDevice *const *, uint32_t, bool *) = nullptr;
    int (*ANeuralNetworksCompilation_createForDevices)(ANeuralNetworksModel *, const ANeuralNetworksDevice *const *, uint32_t, ANeuralNetworksCompilation **) = nullptr;
    int (*ANeuralNetworksCompilation_setPreference)(ANeuralNetworksCompilation *, int32_t) = nullptr;
    int (*ANeuralNetworksCompilation_finish)(ANeuralNetworksCompilation *) = nullptr;
    void (*ANeuralNetworksCompilation_free)(ANeuralNetworksCompilation *) = nullptr;
    int (*ANeuralNetworksExecution_create)(ANeuralNetworksCompilation *, ANeuralNetworksExecution **) = nullptr;
    int (*ANeuralNetworksExecution_setInput)(ANeuralNetworksExecution *, int32_t, const ANeuralNetworksOperandType *, const void *, size_t) = nullptr;
    int (*ANeuralNetworksExecution_setOutput)(ANeuralNetworksExecution *, int32_t, const ANeuralNetworksOperandType *, void *, size_t) = nullptr;
    int (*ANeuralNetworksExecution_compute)(ANeuralNetworksExecution *) = nullptr;
    void (*ANeuralNetworksExecution_free)(ANeuralNetworksExecution *) = nullptr;
    int (*ANeuralNetworks_getDeviceCount)(uint32_t *) = nullptr;
    int (*ANeuralNetworks_getDevice)(uint32_t, ANeuralNetworksDevice **) = nullptr;
    int (*ANeuralNetworksDevice_getName)(const ANeuralNetworksDevice *, const char **) = nullptr;
    int (*ANeuralNetworksDevice_getType)(const ANeuralNetworksDevice *, int32_t *) = nullptr;

    bool load() {
        handle = dlopen("libneuralnetworks.so", RTLD_NOW | RTLD_LOCAL);
        if (!handle) return false;
        bool all = true;
#define NN_LOAD(fn) fn = (decltype(fn)) dlsym(handle, #fn); all = all && fn
        NN_LOAD(ANeuralNetworksModel_create); NN_LOAD(ANeuralNetworksModel_free); NN_LOAD(ANeuralNetworksModel_addOperand);
        NN_LOAD(ANeuralNetworksModel_setOperandValue); NN_LOAD(ANeuralNetworksModel_addOperation);
        NN_LOAD(ANeuralNetworksModel_identifyInputsAndOutputs); NN_LOAD(ANeuralNetworksModel_finish);
        NN_LOAD(ANeuralNetworksModel_getSupportedOperationsForDevices); NN_LOAD(ANeuralNetworksCompilation_createForDevices);
        NN_LOAD(ANeuralNetworksCompilation_setPreference); NN_LOAD(ANeuralNetworksCompilation_finish); NN_LOAD(ANeuralNetworksCompilation_free);
        NN_LOAD(ANeuralNetworksExecution_create); NN_LOAD(ANeuralNetworksExecution_setInput); NN_LOAD(ANeuralNetworksExecution_setOutput);
        NN_LOAD(ANeuralNetworksExecution_compute); NN_LOAD(ANeuralNetworksExecution_free); NN_LOAD(ANeuralNetworks_getDeviceCount);
        NN_LOAD(ANeuralNetworks_getDevice); NN_LOAD(ANeuralNetworksDevice_getName); NN_LOAD(ANeuralNetworksDevice_getType);
        return all;
    }
};

double now() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000.0 + t.tv_nsec / 1e6;
}

// the stack: 6 channels in (two frames), 5 layers of 3x3, 4 channels out (flow and a mask)
struct Shape { int height, width; };

bool buildStack(Nn &nn, ANeuralNetworksModel *model, Shape shape, bool quant, int &hidden, std::string &why) {
    uint32_t next = 0;
    std::vector<std::vector<uint8_t>> keep;
    auto add = [&](int type, std::vector<uint32_t> dims, float scale, int32_t zero) {
        ANeuralNetworksOperandType t{type, (uint32_t) dims.size(), dims.data(), scale, zero};
        if (nn.ANeuralNetworksModel_addOperand(model, &t) != 0) { why = "addOperand"; return -1; }
        return (int) next++;
    };
    auto constant = [&](int index, const void *data, size_t length) {
        keep.emplace_back((const uint8_t *) data, (const uint8_t *) data + length);
        return nn.ANeuralNetworksModel_setOperandValue(model, index, keep.back().data(), length) == 0;
    };
    auto scalar = [&](int32_t value) {
        int index = add(ANEURALNETWORKS_INT32, {}, 0, 0);
        return index >= 0 && constant(index, &value, sizeof value) ? index : -1;
    };
    const int channels[] = {6, hidden, hidden, hidden, hidden, 4};
    const int type = quant ? ANEURALNETWORKS_TENSOR_QUANT8_ASYMM : ANEURALNETWORKS_TENSOR_FLOAT16;
    int current = add(type, {1, (uint32_t) shape.height, (uint32_t) shape.width, 6}, quant ? 0.0078f : 0, quant ? 128 : 0);
    if (current < 0) return false;
    int firstInput = current;
    for (int layer = 0; layer < 5; layer++) {
        int in = channels[layer], out = channels[layer + 1];
        size_t weights = (size_t) out * 3 * 3 * in;
        int filter = add(type, {(uint32_t) out, 3, 3, (uint32_t) in}, quant ? 0.02f : 0, quant ? 128 : 0);
        int bias = add(quant ? ANEURALNETWORKS_TENSOR_INT32 : ANEURALNETWORKS_TENSOR_FLOAT16, {(uint32_t) out}, quant ? (layer ? 0.05f : 0.0078f) * 0.02f : 0, 0);
        if (filter < 0 || bias < 0) return false;
        if (quant) {
            std::vector<uint8_t> w(weights);
            for (size_t i = 0; i < weights; i++) w[i] = 128 + (int) ((i * 2654435761u >> 24) % 9) - 4;
            std::vector<int32_t> b(out, 0);
            if (!constant(filter, w.data(), w.size()) || !constant(bias, b.data(), b.size() * 4)) { why = "weights"; return false; }
        } else {
            std::vector<__fp16> w(weights);
            for (size_t i = 0; i < weights; i++) w[i] = (__fp16) (((int) ((i * 2654435761u >> 24) % 9) - 4) * 0.01f);
            std::vector<__fp16> b(out, (__fp16) 0);
            if (!constant(filter, w.data(), w.size() * 2) || !constant(bias, b.data(), b.size() * 2)) { why = "weights"; return false; }
        }
        int pads[4], stride[2], activation;
        for (int &p : pads) p = scalar(1);
        for (int &s : stride) s = scalar(1);
        activation = scalar(layer == 4 ? 0 : 1);   // 1 = ReLU
        int result = add(type, {1, (uint32_t) shape.height, (uint32_t) shape.width, (uint32_t) out}, quant ? 0.05f : 0, 0);
        uint32_t inputs[] = {(uint32_t) current, (uint32_t) filter, (uint32_t) bias, (uint32_t) pads[0], (uint32_t) pads[1], (uint32_t) pads[2],
                             (uint32_t) pads[3], (uint32_t) stride[0], (uint32_t) stride[1], (uint32_t) activation};
        uint32_t outputs[] = {(uint32_t) result};
        if (result < 0 || nn.ANeuralNetworksModel_addOperation(model, ANEURALNETWORKS_CONV_2D, 10, inputs, 1, outputs) != 0) { why = "addOperation"; return false; }
        current = result;
    }
    uint32_t in[] = {(uint32_t) firstInput}, out[] = {(uint32_t) current};
    if (nn.ANeuralNetworksModel_identifyInputsAndOutputs(model, 1, in, 1, out) != 0) { why = "identify"; return false; }
    if (nn.ANeuralNetworksModel_finish(model) != 0) { why = "finish"; return false; }
    return true;
}

void benchmark(std::string &out) {
    line(out, "== NPU speed through Android's neural networks interface: 5 layers of 3x3 conv, 6 -> 24 -> 4 channels");
    line(out, "   (a frame generator's flow network at low resolution; 'median' is one whole run, with its hand-over)");
    Nn nn;
    if (!nn.load()) { line(out, "  the interface is not complete on this phone"); return; }
    uint32_t count = 0;
    nn.ANeuralNetworks_getDeviceCount(&count);
    const Shape shapes[] = {{96, 160}, {180, 320}};
    for (uint32_t d = 0; d < count; d++) {
        ANeuralNetworksDevice *device = nullptr;
        if (nn.ANeuralNetworks_getDevice(d, &device) != 0) continue;
        const char *name = "?";
        int32_t kind = 0;
        nn.ANeuralNetworksDevice_getName(device, &name);
        nn.ANeuralNetworksDevice_getType(device, &kind);
        if (kind == ANEURALNETWORKS_DEVICE_CPU) continue;   // the reference implementation: slow, and not what is asked
        for (Shape shape : shapes) for (int quant = 1; quant >= 0; quant--) {
            const char *label = quant ? "int8" : "fp16";
            int hidden = 24;
            ANeuralNetworksModel *model = nullptr;
            std::string why;
            nn.ANeuralNetworksModel_create(&model);
            if (!buildStack(nn, model, shape, quant, hidden, why)) {
                line(out, "  %-18s %3dx%-3d %s  model refused (%s)", name, shape.width, shape.height, label, why.c_str());
                nn.ANeuralNetworksModel_free(model);
                continue;
            }
            bool supported[5] = {};
            int all = 0;
            if (nn.ANeuralNetworksModel_getSupportedOperationsForDevices(model, (const ANeuralNetworksDevice *const *) &device, 1, supported) == 0)
                for (bool s : supported) all += s;
            ANeuralNetworksCompilation *compilation = nullptr;
            double began = now();
            const ANeuralNetworksDevice *devices[] = {device};
            int made = nn.ANeuralNetworksCompilation_createForDevices(model, devices, 1, &compilation);
            if (made == 0) {
                nn.ANeuralNetworksCompilation_setPreference(compilation, ANEURALNETWORKS_PREFER_SUSTAINED_SPEED);
                made = nn.ANeuralNetworksCompilation_finish(compilation);
            }
            double compileMs = now() - began;
            if (made != 0) {
                line(out, "  %-18s %3dx%-3d %s  ops on it %d/5  compile failed (%d)", name, shape.width, shape.height, label, all, made);
                if (compilation) nn.ANeuralNetworksCompilation_free(compilation);
                nn.ANeuralNetworksModel_free(model);
                continue;
            }
            size_t inBytes = (size_t) shape.width * shape.height * 6 * (quant ? 1 : 2);
            size_t outBytes = (size_t) shape.width * shape.height * 4 * (quant ? 1 : 2);
            std::vector<uint8_t> input(inBytes, 100), output(outBytes);
            std::vector<double> times;
            int status = 0;
            for (int run = 0; run < 33 && status == 0; run++) {
                ANeuralNetworksExecution *execution = nullptr;
                nn.ANeuralNetworksExecution_create(compilation, &execution);
                nn.ANeuralNetworksExecution_setInput(execution, 0, nullptr, input.data(), inBytes);
                nn.ANeuralNetworksExecution_setOutput(execution, 0, nullptr, output.data(), outBytes);
                double start = now();
                status = nn.ANeuralNetworksExecution_compute(execution);
                double took = now() - start;
                nn.ANeuralNetworksExecution_free(execution);
                if (run >= 3) times.push_back(took);
            }
            if (status != 0) line(out, "  %-18s %3dx%-3d %s  ops on it %d/5  compile %.0f ms  run failed (%d)", name, shape.width, shape.height, label, all, compileMs, status);
            else {
                std::sort(times.begin(), times.end());
                line(out, "  %-18s %3dx%-3d %s  ops on it %d/5  compile %4.0f ms  median %6.2f ms  best %6.2f ms  worst %6.2f ms", name, shape.width, shape.height, label,
                     all, compileMs, times[times.size() / 2], times.front(), times.back());
            }
            nn.ANeuralNetworksCompilation_free(compilation);
            nn.ANeuralNetworksModel_free(model);
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_orion_emu_debug_AccelProbe_run(JNIEnv *env, jclass) {
    std::string out;
    line(out, "Phone: %s %s  (%s)  SoC %s %s  Android %s (API %s)", property("ro.product.manufacturer").c_str(), property("ro.product.model").c_str(),
         property("ro.hardware").c_str(), property("ro.soc.manufacturer").c_str(), property("ro.soc.model").c_str(),
         property("ro.build.version.release").c_str(), property("ro.build.version.sdk").c_str());
    line(out, "Board: %s  ABI %s", property("ro.board.platform").c_str(), property("ro.product.cpu.abi").c_str());
    libraries(out);
    neuralNetworks(out);
    vulkan(out);
    benchmark(out);
    __android_log_print(ANDROID_LOG_INFO, "AccelProbe", "%s", out.c_str());
    return env->NewStringUTF(out.c_str());
}
