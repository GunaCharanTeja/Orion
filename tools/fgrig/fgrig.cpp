// Orion FG test rig for the PC: runs the frame generation engine (the same sources and shaders the phone builds) on any Vulkan
// GPU and scores what it makes against frames that were really rendered.
//
// A 60 fps clip is the ground truth. Every K-th frame is "rendered by the game"; the K-1 frames between each pair are made by
// the engine and compared with the real ones (K=2: one middle frame, K=3: two, K=4: three, as x2 / x3 / x4 do).
//
//   fgrig --raw clip.rgb --w 1280 --h 720 --n 120 --k 2 --mode quality [--save out.bin] [--ref out.bin] [--dump dir]
//
// clip.rgb is raw rgb24, frame after frame (ffmpeg -i clip.mp4 -pix_fmt rgb24 -f rawvideo clip.rgb).
// Scores (10-bit, 8 px border ignored): PSNR of the made frame against the real one, PSNR of a plain 50/50 blend (what a
// dumb interpolator gives), PSNR on the moving pixels only ("move"), and the made frame's mean absolute error in 10-bit levels.
// --save writes the made frames; --ref compares them to an earlier --save (to prove a shader rewrite changed nothing, or how much).
#include <vulkan/vulkan.h>
#include <zerofg/pass_timing.h>
#include <zerofg/zerofg.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <string>
#include <vector>

namespace {

struct Gpu {
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0;
    VkPhysicalDeviceMemoryProperties memory{};
    float timestampPeriod = 1;
    uint32_t api = VK_API_VERSION_1_0;
    bool sync2 = false;
    bool half = false;   // shaderFloat16 was enabled on the device
    char name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE] = {};
    VkPhysicalDeviceSubgroupProperties subgroup{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES};
};

struct Picture { VkImage image = VK_NULL_HANDLE; VkDeviceMemory memory = VK_NULL_HANDLE; VkImageView view = VK_NULL_HANDLE; };
struct Buffer { VkBuffer buffer = VK_NULL_HANDLE; VkDeviceMemory memory = VK_NULL_HANDLE; void *mapped = nullptr; };

constexpr VkFormat kFormat = VK_FORMAT_A2B10G10R10_UNORM_PACK32;   // what the phone's renderer hands the engine and takes back

int findMemory(const Gpu &gpu, uint32_t bits, VkMemoryPropertyFlags wanted) {
    for (uint32_t i = 0; i < gpu.memory.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (gpu.memory.memoryTypes[i].propertyFlags & wanted) == wanted) return (int) i;
    return -1;
}

bool makeBuffer(const Gpu &gpu, VkDeviceSize size, VkBufferUsageFlags usage, Buffer &b) {
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = size;
    info.usage = usage;
    if (vkCreateBuffer(gpu.device, &info, nullptr, &b.buffer) != VK_SUCCESS) return false;
    VkMemoryRequirements need;
    vkGetBufferMemoryRequirements(gpu.device, b.buffer, &need);
    int type = findMemory(gpu, need.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (type < 0) return false;
    VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    alloc.allocationSize = need.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    return vkAllocateMemory(gpu.device, &alloc, nullptr, &b.memory) == VK_SUCCESS && vkBindBufferMemory(gpu.device, b.buffer, b.memory, 0) == VK_SUCCESS &&
           vkMapMemory(gpu.device, b.memory, 0, VK_WHOLE_SIZE, 0, &b.mapped) == VK_SUCCESS;
}

bool makePicture(const Gpu &gpu, uint32_t w, uint32_t h, VkImageUsageFlags usage, Picture &p) {
    VkImageCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    info.imageType = VK_IMAGE_TYPE_2D;
    info.format = kFormat;
    info.extent = {w, h, 1};
    info.mipLevels = 1;
    info.arrayLayers = 1;
    info.samples = VK_SAMPLE_COUNT_1_BIT;
    info.tiling = VK_IMAGE_TILING_OPTIMAL;
    info.usage = usage;
    info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(gpu.device, &info, nullptr, &p.image) != VK_SUCCESS) return false;
    VkMemoryRequirements need;
    vkGetImageMemoryRequirements(gpu.device, p.image, &need);
    int type = findMemory(gpu, need.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (type < 0) return false;
    VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    alloc.allocationSize = need.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    if (vkAllocateMemory(gpu.device, &alloc, nullptr, &p.memory) != VK_SUCCESS || vkBindImageMemory(gpu.device, p.image, p.memory, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    view.image = p.image;
    view.viewType = VK_IMAGE_VIEW_TYPE_2D;
    view.format = kFormat;
    view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return vkCreateImageView(gpu.device, &view, nullptr, &p.view) == VK_SUCCESS;
}

void barrier(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to, VkAccessFlags src, VkAccessFlags dst, VkPipelineStageFlags srcStage, VkPipelineStageFlags dstStage) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = src;
    b.dstAccessMask = dst;
    b.oldLayout = from;
    b.newLayout = to;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = image;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &b);
}

bool openGpu(Gpu &gpu, int index, bool wantSync2, bool wantHalf) {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo = &app;
    if (vkCreateInstance(&info, nullptr, &gpu.instance) != VK_SUCCESS) return false;
    uint32_t count = 0;
    vkEnumeratePhysicalDevices(gpu.instance, &count, nullptr);
    std::vector<VkPhysicalDevice> all(count);
    vkEnumeratePhysicalDevices(gpu.instance, &count, all.data());
    if (index < 0 || (uint32_t) index >= count) return false;
    // prefer the discrete GPU unless one was named
    gpu.physical = all[index];
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu.physical, &props);
    snprintf(gpu.name, sizeof gpu.name, "%s", props.deviceName);
    gpu.timestampPeriod = props.limits.timestampPeriod;
    gpu.api = std::min<uint32_t>(app.apiVersion, props.apiVersion);
    vkGetPhysicalDeviceMemoryProperties(gpu.physical, &gpu.memory);

    uint32_t families = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu.physical, &families, nullptr);
    std::vector<VkQueueFamilyProperties> list(families);
    vkGetPhysicalDeviceQueueFamilyProperties(gpu.physical, &families, list.data());
    for (uint32_t i = 0; i < families; i++)
        if (list[i].queueFlags & VK_QUEUE_COMPUTE_BIT) { gpu.family = i; break; }

    uint32_t extensionCount = 0;
    vkEnumerateDeviceExtensionProperties(gpu.physical, nullptr, &extensionCount, nullptr);
    std::vector<VkExtensionProperties> extensions(extensionCount);
    vkEnumerateDeviceExtensionProperties(gpu.physical, nullptr, &extensionCount, extensions.data());
    bool hasSync2Extension = false;
    for (auto &e : extensions) if (!strcmp(e.extensionName, "VK_KHR_synchronization2")) hasSync2Extension = true;
    VkPhysicalDeviceSynchronization2Features sync2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES};
    VkPhysicalDeviceFeatures2 features{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    features.pNext = &sync2;
    auto getFeatures2 = (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(gpu.instance, "vkGetPhysicalDeviceFeatures2");
    if (hasSync2Extension && getFeatures2) getFeatures2(gpu.physical, &features);
    gpu.sync2 = wantSync2 && hasSync2Extension && sync2.synchronization2;
    // half precision arithmetic (the engine's half forms): the feature through its extension below Vulkan 1.2, from the core above it
    bool hasHalfExtension = false;
    for (auto &e : extensions) if (!strcmp(e.extensionName, "VK_KHR_shader_float16_int8")) hasHalfExtension = true;
    VkPhysicalDeviceShaderFloat16Int8Features half16{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
    if (wantHalf && (hasHalfExtension || gpu.api >= VK_API_VERSION_1_2)) {
        VkPhysicalDeviceFeatures2 q{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
        q.pNext = &half16;
        getFeatures2(gpu.physical, &q);
        gpu.half = half16.shaderFloat16 == VK_TRUE;
    }
    VkPhysicalDeviceShaderFloat16Int8Features halfEnable{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
    halfEnable.shaderFloat16 = VK_TRUE;
    VkPhysicalDeviceSynchronization2Features enable{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES};
    enable.synchronization2 = VK_TRUE;
    VkPhysicalDeviceFeatures2 enabled{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    enabled.features.shaderStorageImageExtendedFormats = VK_TRUE;
    void *chain = nullptr;
    if (gpu.sync2) { enable.pNext = chain; chain = &enable; }
    if (gpu.half) { halfEnable.pNext = chain; chain = &halfEnable; }
    enabled.pNext = chain;
    std::vector<const char *> names;
    if (gpu.sync2) names.push_back("VK_KHR_synchronization2");
    if (gpu.half && gpu.api < VK_API_VERSION_1_2) names.push_back("VK_KHR_shader_float16_int8");
    float priority = 1;
    VkDeviceQueueCreateInfo queue{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queue.queueFamilyIndex = gpu.family;
    queue.queueCount = 1;
    queue.pQueuePriorities = &priority;
    VkDeviceCreateInfo device{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    device.pNext = &enabled;
    device.queueCreateInfoCount = 1;
    device.pQueueCreateInfos = &queue;
    device.enabledExtensionCount = (uint32_t) names.size();
    device.ppEnabledExtensionNames = names.data();
    if (vkCreateDevice(gpu.physical, &device, nullptr, &gpu.device) != VK_SUCCESS) return false;
    vkGetDeviceQueue(gpu.device, gpu.family, 0, &gpu.queue);
    VkPhysicalDeviceProperties2 p2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
    p2.pNext = &gpu.subgroup;
    auto getProps2 = (PFN_vkGetPhysicalDeviceProperties2) vkGetInstanceProcAddr(gpu.instance, "vkGetPhysicalDeviceProperties2");
    if (getProps2) getProps2(gpu.physical, &p2);
    return true;
}

// 10-bit packed A2B10G10R10: r in bits 0-9, g 10-19, b 20-29
inline void unpack(uint32_t w, int &r, int &g, int &b) { r = w & 1023; g = (w >> 10) & 1023; b = (w >> 20) & 1023; }

struct Score {
    double se = 0, seBlend = 0, seMove = 0, seBlendMove = 0, abs = 0;
    uint64_t n = 0, nMove = 0;
};

double psnrOf(double se, uint64_t n) {
    if (!n) return 0;
    double mse = se / n / (1023.0 * 1023.0);
    return mse < 1e-12 ? 99.0 : 10.0 * std::log10(1.0 / mse);
}

}  // namespace

static const char *cacheFile = nullptr;      // --cache <file>: a pipeline cache kept in this file, to time the engine's start with and without it

int main(int argc, char **argv) {
    std::string rawPath, savePath, refPath, dumpDir, modeName = "quality", backendName = "compat", sceneSpv;
    int W = 1280, H = 720, N = 60, K = 2, gpuIndex = -1, warm = 3, scene = -1;
    float speed = 1.0f;
    bool sync2 = true, passes = false, half = false, trace = false;
    unsigned dfOptions = 0;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        auto next = [&]() -> const char * { return i + 1 < argc ? argv[++i] : ""; };
        if (a == "--raw") rawPath = next();
        else if (a == "--w") W = atoi(next());
        else if (a == "--h") H = atoi(next());
        else if (a == "--n") N = atoi(next());
        else if (a == "--k") K = atoi(next());
        else if (a == "--mode") modeName = next();
        else if (a == "--backend") backendName = next();
        else if (a == "--save") savePath = next();
        else if (a == "--ref") refPath = next();
        else if (a == "--dump") dumpDir = next();
        else if (a == "--gpu") gpuIndex = atoi(next());
        else if (a == "--scene") scene = atoi(next());
        else if (a == "--scene-spv") sceneSpv = next();
        else if (a == "--speed") speed = (float) atof(next());
        else if (a == "--no-sync2") sync2 = false;
        else if (a == "--passes") passes = true;
        else if (a == "--trace") passes = trace = true;      // each dispatch of a frame on its own, in order (microseconds, mean over the frames)
        else if (a == "--half") half = true;
        else if (a == "--cache" && i + 1 < argc) cacheFile = argv[++i];
        else if (a == "--df") dfOptions = (unsigned) atoi(argv[++i]);
        else { fprintf(stderr, "unknown option %s\n", a.c_str()); return 2; }
    }
    if ((rawPath.empty() && scene < 0) || K < 2 || K > 4) {
        fprintf(stderr, "usage: fgrig (--raw clip.rgb | --scene 0..3 --scene-spv scene.spv [--speed s]) --w W --h H --n frames --k 2|3|4 [--mode quality|economy] [--backend compat|modern]\n");
        return 2;
    }
    const size_t pixels = (size_t) W * H, rgbBytes = pixels * 3;
    std::vector<uint8_t> clip;
    if (!rawPath.empty()) {
        FILE *f = fopen(rawPath.c_str(), "rb");
        if (!f) { fprintf(stderr, "cannot open %s\n", rawPath.c_str()); return 2; }
        clip.resize(rgbBytes * N);
        size_t got = fread(clip.data(), rgbBytes, N, f);
        fclose(f);
        if ((int) got < N) { N = (int) got; clip.resize(rgbBytes * N); }
    }
    if (N < K + 1) { fprintf(stderr, "need at least %d frames, the file has %d\n", K + 1, N); return 2; }

    Gpu gpu;
    if (gpuIndex < 0) {   // the discrete GPU if there is one
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
        app.apiVersion = VK_API_VERSION_1_1;
        VkInstanceCreateInfo ii{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
        ii.pApplicationInfo = &app;
        VkInstance tmp;
        if (vkCreateInstance(&ii, nullptr, &tmp) != VK_SUCCESS) { fprintf(stderr, "no Vulkan\n"); return 1; }
        uint32_t c = 0;
        vkEnumeratePhysicalDevices(tmp, &c, nullptr);
        std::vector<VkPhysicalDevice> d(c);
        vkEnumeratePhysicalDevices(tmp, &c, d.data());
        gpuIndex = 0;
        for (uint32_t i = 0; i < c; i++) {
            VkPhysicalDeviceProperties p;
            vkGetPhysicalDeviceProperties(d[i], &p);
            if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) { gpuIndex = (int) i; break; }
        }
        vkDestroyInstance(tmp, nullptr);
    }
    if (!openGpu(gpu, gpuIndex, sync2, half)) { fprintf(stderr, "could not open GPU %d\n", gpuIndex); return 1; }
    printf("GPU: %s | Vulkan %u.%u | barriers: %s | subgroup %u | %dx%d, %d frames, x%d, engine %s/%s\n", gpu.name, VK_VERSION_MAJOR(gpu.api), VK_VERSION_MINOR(gpu.api),
           gpu.sync2 ? "sync2" : "1.1", gpu.subgroup.subgroupSize, W, H, N, K, modeName.c_str(), backendName.c_str());

    const VkDeviceSize frameBytes = (VkDeviceSize) pixels * 4;
    const int slots = 2;   // the two "real" frames of a pair
    Picture reals[slots], outs[3];
    Buffer upload, download;
    for (auto &p : reals)
        if (!makePicture(gpu, W, H, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_STORAGE_BIT, p)) { fprintf(stderr, "no image\n"); return 1; }
    for (auto &p : outs)
        if (!makePicture(gpu, W, H, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, p)) { fprintf(stderr, "no image\n"); return 1; }
    if (!makeBuffer(gpu, frameBytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, upload) || !makeBuffer(gpu, frameBytes * 3, VK_BUFFER_USAGE_TRANSFER_DST_BIT, download)) { fprintf(stderr, "no buffer\n"); return 1; }

    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = gpu.family;
    VkCommandPool pool;
    vkCreateCommandPool(gpu.device, &poolInfo, nullptr, &pool);
    VkCommandBufferAllocateInfo alloc{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    alloc.commandPool = pool;
    alloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    alloc.commandBufferCount = 1;
    VkCommandBuffer cmd;
    vkAllocateCommandBuffers(gpu.device, &alloc, &cmd);
    VkQueryPoolCreateInfo queryInfo{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
    queryInfo.queryType = VK_QUERY_TYPE_TIMESTAMP;
    queryInfo.queryCount = 2;
    VkQueryPool queries;
    vkCreateQueryPool(gpu.device, &queryInfo, nullptr, &queries);
    zerofg::PassTiming timing;
    std::vector<std::string> seqNames;
    std::vector<double> seqSum;
    int seqFrames = 0;
    std::map<std::string, std::pair<double, int>> passSums;   // pass name -> (total ms, times seen)
    if (passes) {
        VkQueryPoolCreateInfo pi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
        pi.queryType = VK_QUERY_TYPE_TIMESTAMP;
        pi.queryCount = 256;
        vkCreateQueryPool(gpu.device, &pi, nullptr, &timing.pool);
        timing.capacity = 256;
    }
    auto begin = [&]() {
        vkResetCommandBuffer(cmd, 0);
        VkCommandBufferBeginInfo b{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        b.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vkBeginCommandBuffer(cmd, &b);
    };
    auto submit = [&]() {
        vkEndCommandBuffer(cmd);
        VkSubmitInfo s{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        s.commandBufferCount = 1;
        s.pCommandBuffers = &cmd;
        vkQueueSubmit(gpu.queue, 1, &s, VK_NULL_HANDLE);
        vkQueueWaitIdle(gpu.queue);
    };

    zerofg::CreateInfo create;
    create.vulkan.instance = gpu.instance;
    create.vulkan.physical_device = gpu.physical;
    create.vulkan.device = gpu.device;
    create.vulkan.get_instance_proc_addr = vkGetInstanceProcAddr;
    create.mode = modeName == "economy" ? zerofg::Mode::kReallyZero : zerofg::Mode::kZero;
    create.backend = backendName == "modern" ? zerofg::Backend::kModern : zerofg::Backend::kCompat;
    create.frame_context_count = 4;
    create.capabilities.effective_api_version = gpu.api;
    create.capabilities.synchronization2_enabled = gpu.sync2;
    create.capabilities.shader_float16_enabled = gpu.half;
    create.df_options = dfOptions;
    create.capabilities.shader_storage_image_extended_formats_enabled = true;
    create.capabilities.subgroup_size = gpu.subgroup.subgroupSize;
    create.capabilities.subgroup_min_size = gpu.subgroup.subgroupSize;
    create.capabilities.subgroup_max_size = gpu.subgroup.subgroupSize;
    create.capabilities.subgroup_supported_operations = gpu.subgroup.supportedOperations;
    create.capabilities.subgroup_supported_stages = gpu.subgroup.supportedStages;
    VkPipelineCache cache = VK_NULL_HANDLE;
    std::vector<char> cacheData;
    if (cacheFile) {
        if (FILE *f = fopen(cacheFile, "rb")) { fseek(f, 0, SEEK_END); cacheData.resize((size_t) ftell(f)); fseek(f, 0, SEEK_SET); if (fread(cacheData.data(), 1, cacheData.size(), f) != cacheData.size()) cacheData.clear(); fclose(f); }
        VkPipelineCacheCreateInfo ci{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
        ci.initialDataSize = cacheData.size(); ci.pInitialData = cacheData.empty() ? nullptr : cacheData.data();
        vkCreatePipelineCache(gpu.device, &ci, nullptr, &cache);
        create.vulkan.pipeline_cache = cache;
    }
    zerofg::Status status = zerofg::Status::kSuccess;
    auto t0 = std::chrono::steady_clock::now();
    auto engine = zerofg::Interpolator::Create(create, &status);
    if (!engine) { fprintf(stderr, "engine could not be created (status %d)\n", (int) status); return 1; }
    status = engine->Resize(W, H, kFormat, kFormat);
    if (status != zerofg::Status::kSuccess) { fprintf(stderr, "Resize refused (status %d)\n", (int) status); return 1; }
    if (cacheFile) {
        double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        size_t n = 0; vkGetPipelineCacheData(gpu.device, cache, &n, nullptr);
        std::vector<char> out(n); vkGetPipelineCacheData(gpu.device, cache, &n, out.data());
        if (FILE *f = fopen(cacheFile, "wb")) { fwrite(out.data(), 1, n, f); fclose(f); }
        printf("pipeline cache: engine + resize %.1f ms, cache %zu bytes read, %zu written\n", ms, cacheData.size(), n);
    }
    printf("forms: %s precision\n", engine->HalfPrecision() ? "HALF" : "float");

    // ---- where frames come from: a clip on disk, or a scene drawn by the GPU at an exact time ----
    Picture sceneImg;
    VkPipeline scenePipe = VK_NULL_HANDLE;
    VkPipelineLayout sceneLayout = VK_NULL_HANDLE;
    VkDescriptorSet sceneSet = VK_NULL_HANDLE;
    Buffer sceneRead;
    if (scene >= 0) {
        FILE *sf = fopen(sceneSpv.c_str(), "rb");
        if (!sf) { fprintf(stderr, "cannot open scene shader %s\n", sceneSpv.c_str()); return 2; }
        fseek(sf, 0, SEEK_END);
        long sz = ftell(sf);
        fseek(sf, 0, SEEK_SET);
        std::vector<uint32_t> code(sz / 4);
        fread(code.data(), 4, code.size(), sf);
        fclose(sf);
        if (!makePicture(gpu, W, H, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, sceneImg) || !makeBuffer(gpu, frameBytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, sceneRead)) { fprintf(stderr, "no scene image\n"); return 1; }
        VkShaderModuleCreateInfo smi{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        smi.codeSize = code.size() * 4;
        smi.pCode = code.data();
        VkShaderModule module;
        vkCreateShaderModule(gpu.device, &smi, nullptr, &module);
        VkDescriptorSetLayoutBinding bind{0, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
        VkDescriptorSetLayoutCreateInfo dli{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
        dli.bindingCount = 1;
        dli.pBindings = &bind;
        VkDescriptorSetLayout dl;
        vkCreateDescriptorSetLayout(gpu.device, &dli, nullptr, &dl);
        VkPushConstantRange pcr{VK_SHADER_STAGE_COMPUTE_BIT, 0, 16};
        VkPipelineLayoutCreateInfo pli{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        pli.setLayoutCount = 1;
        pli.pSetLayouts = &dl;
        pli.pushConstantRangeCount = 1;
        pli.pPushConstantRanges = &pcr;
        vkCreatePipelineLayout(gpu.device, &pli, nullptr, &sceneLayout);
        VkComputePipelineCreateInfo cpi{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        cpi.stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0, VK_SHADER_STAGE_COMPUTE_BIT, module, "main", nullptr};
        cpi.layout = sceneLayout;
        vkCreateComputePipelines(gpu.device, VK_NULL_HANDLE, 1, &cpi, nullptr, &scenePipe);
        VkDescriptorPoolSize ps{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1};
        VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
        dpi.maxSets = 1;
        dpi.poolSizeCount = 1;
        dpi.pPoolSizes = &ps;
        VkDescriptorPool dp;
        vkCreateDescriptorPool(gpu.device, &dpi, nullptr, &dp);
        VkDescriptorSetAllocateInfo dai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
        dai.descriptorPool = dp;
        dai.descriptorSetCount = 1;
        dai.pSetLayouts = &dl;
        vkAllocateDescriptorSets(gpu.device, &dai, &sceneSet);
        VkDescriptorImageInfo dii{VK_NULL_HANDLE, sceneImg.view, VK_IMAGE_LAYOUT_GENERAL};
        VkWriteDescriptorSet wds{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        wds.dstSet = sceneSet;
        wds.descriptorCount = 1;
        wds.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        wds.pImageInfo = &dii;
        vkUpdateDescriptorSets(gpu.device, 1, &wds, 0, nullptr);
    }
    bool sceneFirst = true;
    std::vector<std::vector<uint32_t>> frameCache;   // frame index -> words, kept for the pair in use only
    std::vector<int> cacheIndex;
    auto frameWords = [&](int index) -> const std::vector<uint32_t> & {
        for (size_t i = 0; i < cacheIndex.size(); i++)
            if (cacheIndex[i] == index) return frameCache[i];
        if (cacheIndex.size() >= 8) { cacheIndex.erase(cacheIndex.begin()); frameCache.erase(frameCache.begin()); }
        std::vector<uint32_t> w(pixels);
        if (scene >= 0) {
            begin();
            barrier(cmd, sceneImg.image, sceneFirst ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, 0, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            sceneFirst = false;
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, scenePipe);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, sceneLayout, 0, 1, &sceneSet, 0, nullptr);
            struct { float t; int32_t scene, w, h; } push = {(float) index / 60.0f * speed, scene, W, H};
            vkCmdPushConstants(cmd, sceneLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, &push);
            vkCmdDispatch(cmd, (W + 15) / 16, (H + 15) / 16, 1);
            barrier(cmd, sceneImg.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy copy{};
            copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            copy.imageExtent = {(uint32_t) W, (uint32_t) H, 1};
            vkCmdCopyImageToBuffer(cmd, sceneImg.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, sceneRead.buffer, 1, &copy);
            submit();
            memcpy(w.data(), sceneRead.mapped, pixels * 4);
        } else {
            auto up = [](int v) { return (uint32_t) ((v * 1023 + 127) / 255); };
            for (size_t px = 0; px < pixels; px++) {
                const uint8_t *src = &clip[(size_t) index * rgbBytes + px * 3];
                w[px] = up(src[0]) | (up(src[1]) << 10) | (up(src[2]) << 20) | (3u << 30);
            }
        }
        cacheIndex.push_back(index);
        frameCache.push_back(std::move(w));
        return frameCache.back();
    };
    auto upload2 = [&](int frame, Picture &target, bool first) {
        memcpy(upload.mapped, frameWords(frame).data(), pixels * 4);
        begin();
        barrier(cmd, target.image, first ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy copy{};
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.imageExtent = {(uint32_t) W, (uint32_t) H, 1};
        vkCmdCopyBufferToImage(cmd, upload.buffer, target.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        barrier(cmd, target.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        submit();
    };
    bool firstUse[slots] = {true, true};
    bool outFirst[3] = {true, true, true};

    std::vector<uint16_t> saved, reference;
    if (!refPath.empty()) {
        FILE *r = fopen(refPath.c_str(), "rb");
        if (!r) { fprintf(stderr, "cannot open reference %s\n", refPath.c_str()); return 2; }
        fseek(r, 0, SEEK_END);
        long sz = ftell(r);
        fseek(r, 0, SEEK_SET);
        reference.resize(sz / 2);
        fread(reference.data(), 2, reference.size(), r);
        fclose(r);
    }

    std::vector<Score> perPhase(K - 1);
    std::vector<double> times;
    size_t refOffset = 0;
    double refMax = 0, refSum = 0;
    uint64_t refCount = 0;
    int slotOfPair[2] = {0, 1};
    int pairs = 0;
    for (int p = 0; (p + 1) * K < N; p++, pairs++) {
        // the pair: frame p*K (previous) and (p+1)*K (current). Frames alternate between the two slots as the renderer's ring does.
        Picture &prevPic = reals[slotOfPair[0]], &curPic = reals[slotOfPair[1]];
        if (p == 0) { upload2(p * K, prevPic, firstUse[slotOfPair[0]]); firstUse[slotOfPair[0]] = false; }
        upload2((p + 1) * K, curPic, firstUse[slotOfPair[1]]);
        firstUse[slotOfPair[1]] = false;

        for (int j = 1; j < K; j++) {
            Picture &o = outs[j - 1];
            begin();
            if (outFirst[j - 1]) barrier(cmd, o.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, 0, VK_ACCESS_SHADER_WRITE_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            outFirst[j - 1] = false;
            vkCmdResetQueryPool(cmd, queries, 0, 2);
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queries, 0);
            if (passes) {
                vkCmdResetQueryPool(cmd, timing.pool, 0, timing.capacity);
                timing.used = 1;
                timing.names.clear();
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timing.pool, 0);
                zerofg::ActivePassTiming() = &timing;
            }
            zerofg::Image in[2], target;
            Picture *pics[2] = {&prevPic, &curPic};
            for (int i = 0; i < 2; i++) {
                in[i].image = pics[i]->image;
                in[i].view = pics[i]->view;
                in[i].layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                in[i].format = kFormat;
                in[i].width = W;
                in[i].height = H;
                in[i].usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_STORAGE_BIT;
                in[i].tiling = VK_IMAGE_TILING_OPTIMAL;
                in[i].creation_facts_known = true;
                in[i].sequence = (uint64_t) (p + 1 + i);
            }
            target.image = o.image;
            target.view = o.view;
            target.layout = VK_IMAGE_LAYOUT_GENERAL;
            target.format = kFormat;
            target.width = W;
            target.height = H;
            target.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
            target.tiling = VK_IMAGE_TILING_OPTIMAL;
            target.creation_facts_known = true;
            status = engine->Interpolate(cmd, (uint32_t) (j - 1), in[0], in[1], (float) j / (float) K, target);
            zerofg::ActivePassTiming() = nullptr;
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, 1);
            if (status != zerofg::Status::kSuccess) { fprintf(stderr, "Interpolate refused (status %d) at pair %d phase %d\n", (int) status, p, j); return 1; }
            barrier(cmd, o.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy copy{};
            copy.bufferOffset = 0;
            copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            copy.imageExtent = {(uint32_t) W, (uint32_t) H, 1};
            vkCmdCopyImageToBuffer(cmd, o.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, download.buffer, 1, &copy);
            barrier(cmd, o.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            submit();
            uint64_t stamps[2] = {};
            vkGetQueryPoolResults(gpu.device, queries, 0, 2, sizeof stamps, stamps, sizeof(uint64_t), VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
            if (p >= warm) times.push_back((stamps[1] - stamps[0]) * gpu.timestampPeriod / 1e6);
            if (passes && p >= warm && timing.used > 1) {
                std::vector<uint64_t> st(timing.used);
                vkGetQueryPoolResults(gpu.device, timing.pool, 0, timing.used, st.size() * 8, st.data(), 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
                for (uint32_t i = 1; i < timing.used; i++) {
                    auto &e = passSums[timing.names[i - 1]];
                    e.first += (st[i] - st[i - 1]) * gpu.timestampPeriod / 1e6;
                    if (trace) {
                        if (seqNames.size() < i) { seqNames.push_back(timing.names[i - 1]); seqSum.push_back(0); }
                        seqSum[i - 1] += (st[i] - st[i - 1]) * gpu.timestampPeriod / 1e3;
                    }
                }
                seqFrames++;
                // a pass that runs several times a frame (per pyramid level) is summed per frame, so count frames, not dispatches
                for (auto &kv : passSums) if (kv.second.second < (int) times.size()) kv.second.second = (int) times.size();
            }

            // score against the real frame at this phase
            const uint32_t *made = (const uint32_t *) download.mapped;
            const int truthFrame = p * K + j;
            const int prevFrame = p * K, curFrame = (p + 1) * K;
            Score &s = perPhase[j - 1];
            const double wCur = (double) j / K;
            const std::vector<uint32_t> &truthW = frameWords(truthFrame), &prevW = frameWords(prevFrame), &curW = frameWords(curFrame);
            for (int y = 8; y < H - 8; y++)
                for (int x = 8; x < W - 8; x++) {
                    size_t px = (size_t) y * W + x;
                    int mr, mg, mb, tr, tg, tb, ar, ag, ab, br, bg, bb;
                    unpack(made[px], mr, mg, mb);
                    unpack(truthW[px], tr, tg, tb);
                    unpack(prevW[px], ar, ag, ab);
                    unpack(curW[px], br, bg, bb);
                    const int m[3] = {mr, mg, mb}, t[3] = {tr, tg, tb}, a[3] = {ar, ag, ab}, b[3] = {br, bg, bb};
                    // moving pixel: the two real frames differ by more than 8/255 in some channel
                    bool moving = false;
                    for (int c = 0; c < 3; c++) moving |= std::abs(a[c] - b[c]) > 32;
                    for (int c = 0; c < 3; c++) {
                        double d = m[c] - t[c];
                        double blend = a[c] * (1 - wCur) + b[c] * wCur - t[c];
                        s.se += d * d;
                        s.seBlend += blend * blend;
                        s.abs += std::fabs(d);
                        s.n++;
                        if (moving) { s.seMove += d * d; s.seBlendMove += blend * blend; s.nMove++; }
                    }
                }
            if (!savePath.empty() || !reference.empty()) {
                for (size_t i = 0; i < pixels; i++) {
                    int r, g, b;
                    unpack(made[i], r, g, b);
                    uint16_t v[3] = {(uint16_t) r, (uint16_t) g, (uint16_t) b};
                    if (!savePath.empty()) saved.insert(saved.end(), v, v + 3);
                    if (!reference.empty() && refOffset + 3 <= reference.size()) {
                        for (int c = 0; c < 3; c++) {
                            double d = std::abs((int) v[c] - (int) reference[refOffset + c]);
                            refMax = std::max(refMax, d);
                            refSum += d;
                            refCount++;
                        }
                    }
                    refOffset += 3;
                }
            }
            if (!dumpDir.empty() && p == 6) {
                char name[512];
                snprintf(name, sizeof name, "%s/made_p%d_j%d.ppm", dumpDir.c_str(), p, j);
                FILE *o2 = fopen(name, "wb");
                if (o2) {
                    fprintf(o2, "P6\n%d %d\n255\n", W, H);
                    for (size_t i = 0; i < pixels; i++) {
                        int r, g, b;
                        unpack(made[i], r, g, b);
                        uint8_t px[3] = {(uint8_t) (r >> 2), (uint8_t) (g >> 2), (uint8_t) (b >> 2)};
                        fwrite(px, 1, 3, o2);
                    }
                    fclose(o2);
                }
                snprintf(name, sizeof name, "%s/real_p%d_j%d.ppm", dumpDir.c_str(), p, j);
                o2 = fopen(name, "wb");
                if (o2) {
                    fprintf(o2, "P6\n%d %d\n255\n", W, H);
                    for (size_t i = 0; i < pixels; i++) {
                        int r, g, b;
                        unpack(truthW[i], r, g, b);
                        uint8_t px[3] = {(uint8_t) (r >> 2), (uint8_t) (g >> 2), (uint8_t) (b >> 2)};
                        fwrite(px, 1, 3, o2);
                    }
                    fclose(o2);
                }
            }
        }
        // the current frame becomes the previous one for the next pair
        std::swap(slotOfPair[0], slotOfPair[1]);
    }
    std::sort(times.begin(), times.end());
    Score total;
    for (size_t j = 0; j < perPhase.size(); j++) {
        const Score &s = perPhase[j];
        printf("  phase %zu/%d: engine %.2f dB | blend %.2f dB | moving pixels (%.1f%%): engine %.2f dB, blend %.2f dB | mean abs err %.2f / 1023\n", j + 1, K, psnrOf(s.se, s.n),
               psnrOf(s.seBlend, s.n), 100.0 * s.nMove / std::max<uint64_t>(1, s.n), psnrOf(s.seMove, s.nMove), psnrOf(s.seBlendMove, s.nMove), s.abs / std::max<uint64_t>(1, s.n));
        total.se += s.se; total.seBlend += s.seBlend; total.seMove += s.seMove; total.seBlendMove += s.seBlendMove; total.n += s.n; total.nMove += s.nMove; total.abs += s.abs;
    }
    printf("TOTAL %d pairs: engine %.2f dB | blend %.2f dB | moving: engine %.2f dB, blend %.2f dB | mean abs err %.3f", pairs, psnrOf(total.se, total.n), psnrOf(total.seBlend, total.n),
           psnrOf(total.seMove, total.nMove), psnrOf(total.seBlendMove, total.nMove), total.abs / std::max<uint64_t>(1, total.n));
    if (!times.empty()) printf(" | GPU ms/frame median %.2f (best %.2f worst %.2f)", times[times.size() / 2], times.front(), times.back());
    printf("\n");
    if (passes) {
        double sum = 0;
        for (auto &kv : passSums) sum += kv.second.first / std::max(1, kv.second.second);
        printf("PASSES (ms per generated frame, mean over %zu frames):", times.size());
        for (auto &kv : passSums) printf(" %s=%.3f", kv.first.c_str(), kv.second.first / std::max(1, kv.second.second));
        printf(" | sum %.3f\n", sum);
        if (trace) {
            printf("TRACE (microseconds each dispatch, in order, mean over %d frames):", seqFrames);
            for (size_t i = 0; i < seqNames.size(); i++) printf(" %s=%.0f", seqNames[i].c_str(), seqSum[i] / std::max(1, seqFrames));
            printf("\n");
        }
    }
    if (!reference.empty()) printf("VS REFERENCE: max difference %.0f levels, mean %.5f levels over %llu values%s\n", refMax, refCount ? refSum / refCount : 0.0, (unsigned long long) refCount,
                                   refMax == 0 ? "  (bit-identical)" : "");
    if (!savePath.empty()) {
        FILE *o = fopen(savePath.c_str(), "wb");
        if (o) { fwrite(saved.data(), 2, saved.size(), o); fclose(o); }
    }
    vkDeviceWaitIdle(gpu.device);
    return 0;
}
