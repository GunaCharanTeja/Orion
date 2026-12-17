// Frame generation self-test: does the engine run, and is its picture right, on this phone's GPU?
// Two synthetic frames of a textured picture that moves by a known amount go in; the engine makes the middle; the result is
// compared with the true middle (what the picture looks like half way) and with a plain 50/50 blend of the two frames.
// Runs each of the engine's two modes, with synchronization2 where the driver has it and with the Vulkan 1.1 barriers
// without it. Reached only from the debug build's probe screen.
#include <jni.h>
#include <android/log.h>
#include <vulkan/vulkan.h>
#include <zerofg/pass_timing.h>
#include <zerofg/zerofg.h>
#include <algorithm>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <map>
#include <string>
#include <vector>

namespace {

void say(std::string &out, const char *format, ...) __attribute__((format(printf, 2, 3)));
void say(std::string &out, const char *format, ...) {
    char buffer[1200];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof buffer, format, args);
    va_end(args);
    out += buffer;
    out += '\n';
    __android_log_print(ANDROID_LOG_INFO, "AccelProbe", "%s", buffer);
}

constexpr uint32_t kWidth = 960, kHeight = 540;
constexpr int kShiftX = 12, kShiftY = 4;   // how far the picture moves between the two frames; the true middle is half of it

// a picture with detail at several sizes: smooth value noise on 3 lattices plus a fine grain, as 0..1 per channel
float lattice(int x, int y, int seed) {
    uint32_t h = (uint32_t) x * 374761393u + (uint32_t) y * 668265263u + (uint32_t) seed * 2246822519u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return (float) ((h ^ (h >> 16)) & 0xFFFF) / 65535.0f;
}
float smooth(float x, float y, int cell, int seed) {
    float fx = x / cell, fy = y / cell;
    int ix = (int) std::floor(fx), iy = (int) std::floor(fy);
    float tx = fx - ix, ty = fy - iy;
    tx = tx * tx * (3 - 2 * tx);
    ty = ty * ty * (3 - 2 * ty);
    float a = lattice(ix, iy, seed), b = lattice(ix + 1, iy, seed), c = lattice(ix, iy + 1, seed), d = lattice(ix + 1, iy + 1, seed);
    return (a * (1 - tx) + b * tx) * (1 - ty) + (c * (1 - tx) + d * tx) * ty;
}
void texture(int x, int y, float rgb[3]) {
    for (int c = 0; c < 3; c++) {
        float v = 0.5f * smooth((float) x, (float) y, 64, c) + 0.3f * smooth((float) x, (float) y, 16, c + 3) + 0.15f * smooth((float) x, (float) y, 5, c + 6) +
                  0.05f * lattice(x, y, c + 9);
        rgb[c] = std::min(1.0f, std::max(0.0f, v));
    }
}

struct Gpu {
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0;
    VkPhysicalDeviceMemoryProperties memory{};
    float timestampPeriod = 1;
    uint32_t effectiveApi = VK_API_VERSION_1_0;
    bool sync2 = false;
    bool half = false;       // shaderFloat16 is on (the engine's half-precision forms can run)
    uint32_t vendor = 0;
    char name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE] = {0};
};

struct Picture {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
};

struct Buffer {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    void *mapped = nullptr;
};

int findMemory(const Gpu &gpu, uint32_t bits, VkMemoryPropertyFlags wanted) {
    for (uint32_t i = 0; i < gpu.memory.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (gpu.memory.memoryTypes[i].propertyFlags & wanted) == wanted) return (int) i;
    return -1;
}

bool makeBuffer(const Gpu &gpu, VkDeviceSize size, VkBufferUsageFlags usage, Buffer &buffer) {
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = size;
    info.usage = usage;
    if (vkCreateBuffer(gpu.device, &info, nullptr, &buffer.buffer) != VK_SUCCESS) return false;
    VkMemoryRequirements need;
    vkGetBufferMemoryRequirements(gpu.device, buffer.buffer, &need);
    int type = findMemory(gpu, need.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (type < 0) return false;
    VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    alloc.allocationSize = need.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    return vkAllocateMemory(gpu.device, &alloc, nullptr, &buffer.memory) == VK_SUCCESS && vkBindBufferMemory(gpu.device, buffer.buffer, buffer.memory, 0) == VK_SUCCESS &&
           vkMapMemory(gpu.device, buffer.memory, 0, VK_WHOLE_SIZE, 0, &buffer.mapped) == VK_SUCCESS;
}

bool makePicture(const Gpu &gpu, VkFormat format, VkImageUsageFlags usage, Picture &picture) {
    VkImageCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    info.imageType = VK_IMAGE_TYPE_2D;
    info.format = format;
    info.extent = {kWidth, kHeight, 1};
    info.mipLevels = 1;
    info.arrayLayers = 1;
    info.samples = VK_SAMPLE_COUNT_1_BIT;
    info.tiling = VK_IMAGE_TILING_OPTIMAL;
    info.usage = usage;
    info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(gpu.device, &info, nullptr, &picture.image) != VK_SUCCESS) return false;
    VkMemoryRequirements need;
    vkGetImageMemoryRequirements(gpu.device, picture.image, &need);
    int type = findMemory(gpu, need.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (type < 0) return false;
    VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    alloc.allocationSize = need.size;
    alloc.memoryTypeIndex = (uint32_t) type;
    if (vkAllocateMemory(gpu.device, &alloc, nullptr, &picture.memory) != VK_SUCCESS || vkBindImageMemory(gpu.device, picture.image, picture.memory, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    view.image = picture.image;
    view.viewType = VK_IMAGE_VIEW_TYPE_2D;
    view.format = format;
    view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return vkCreateImageView(gpu.device, &view, nullptr, &picture.view) == VK_SUCCESS;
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

bool openGpu(Gpu &gpu, bool wantSync2, std::string &out) {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo = &app;
    if (vkCreateInstance(&info, nullptr, &gpu.instance) != VK_SUCCESS) {
        app.apiVersion = VK_API_VERSION_1_1;
        if (vkCreateInstance(&info, nullptr, &gpu.instance) != VK_SUCCESS) { say(out, "  no Vulkan instance"); return false; }
    }
    uint32_t count = 1;
    vkEnumeratePhysicalDevices(gpu.instance, &count, &gpu.physical);
    if (!gpu.physical) { say(out, "  no GPU"); return false; }
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu.physical, &props);
    gpu.timestampPeriod = props.limits.timestampPeriod;
    gpu.vendor = props.vendorID;
    snprintf(gpu.name, sizeof gpu.name, "%s", props.deviceName);
    gpu.effectiveApi = std::min(app.apiVersion, props.apiVersion);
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
    bool hasF16Extension = false;
    for (auto &e : extensions) {
        if (!strcmp(e.extensionName, "VK_KHR_synchronization2")) hasSync2Extension = true;
        if (!strcmp(e.extensionName, "VK_KHR_shader_float16_int8")) hasF16Extension = true;
    }

    VkPhysicalDeviceSynchronization2Features sync2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES};
    VkPhysicalDeviceShaderFloat16Int8Features f16{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
    VkPhysicalDeviceFeatures2 features{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    features.pNext = &sync2;
    sync2.pNext = &f16;
    auto getFeatures2 = (PFN_vkGetPhysicalDeviceFeatures2) vkGetInstanceProcAddr(gpu.instance, "vkGetPhysicalDeviceFeatures2");
    if (getFeatures2 && (hasSync2Extension || hasF16Extension || gpu.effectiveApi >= VK_API_VERSION_1_2)) getFeatures2(gpu.physical, &features);
    VkPhysicalDeviceFeatures supported;
    vkGetPhysicalDeviceFeatures(gpu.physical, &supported);
    if (!supported.shaderStorageImageExtendedFormats) { say(out, "  the GPU has no extended storage image formats"); return false; }

    gpu.sync2 = wantSync2 && hasSync2Extension && sync2.synchronization2;
    gpu.half = f16.shaderFloat16 && (hasF16Extension || gpu.effectiveApi >= VK_API_VERSION_1_2);
    VkPhysicalDeviceSynchronization2Features enable{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES};
    enable.synchronization2 = VK_TRUE;
    VkPhysicalDeviceShaderFloat16Int8Features enableHalf{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
    enableHalf.shaderFloat16 = VK_TRUE;
    VkPhysicalDeviceFeatures2 enabled{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    enabled.features.shaderStorageImageExtendedFormats = VK_TRUE;
    const void *chain = nullptr;
    if (gpu.half) { enableHalf.pNext = (void *) chain; chain = &enableHalf; }
    if (gpu.sync2) { enable.pNext = (void *) chain; chain = &enable; }
    enabled.pNext = (void *) chain;
    std::vector<const char *> names;
    if (gpu.sync2) names.push_back("VK_KHR_synchronization2");
    if (gpu.half && gpu.effectiveApi < VK_API_VERSION_1_2) names.push_back("VK_KHR_shader_float16_int8");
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
    device.ppEnabledExtensionNames = names.empty() ? nullptr : names.data();
    if (vkCreateDevice(gpu.physical, &device, nullptr, &gpu.device) != VK_SUCCESS) { say(out, "  could not create a device"); return false; }
    vkGetDeviceQueue(gpu.device, gpu.family, 0, &gpu.queue);
    return true;
}

float halfToFloat(uint16_t h) {
    uint32_t sign = (h >> 15) & 1, exp = (h >> 10) & 31, mant = h & 1023;
    float v;
    if (exp == 0) v = std::ldexp((float) mant, -24);
    else if (exp == 31) v = mant ? NAN : INFINITY;
    else v = std::ldexp((float) (mant + 1024), (int) exp - 25);
    return sign ? -v : v;
}

double psnr(const std::vector<float> &a, const std::vector<float> &b) {
    double sum = 0;
    size_t n = 0;
    for (uint32_t y = 24; y < kHeight - 24; y++)
        for (uint32_t x = 24; x < kWidth - 24; x++)
            for (int c = 0; c < 3; c++) {
                double d = a[(y * kWidth + x) * 3 + c] - b[(y * kWidth + x) * 3 + c];
                sum += d * d;
                n++;
            }
    double mse = sum / n;
    return mse < 1e-12 ? 99.0 : 10.0 * std::log10(1.0 / mse);
}

void runVariant(bool wantSync2, std::string &out) {
    Gpu gpu;
    if (!openGpu(gpu, wantSync2, out)) return;
    say(out, "-- %s barriers (Vulkan %u.%u effective)", gpu.sync2 ? "synchronization2" : "Vulkan 1.1 (translated)", VK_VERSION_MAJOR(gpu.effectiveApi), VK_VERSION_MINOR(gpu.effectiveApi));
    say(out, "   GPU: %s (vendor 0x%x), shaderFloat16 %s", gpu.name, gpu.vendor, gpu.half ? "yes" : "no");
    if (wantSync2 && !gpu.sync2) { say(out, "   (this driver has no synchronization2: the translated barriers are the only path; skipping the duplicate)"); return; }

    {
        const struct { VkFormat format; const char *name; } formats[] = {{VK_FORMAT_R16_SFLOAT, "R16F"}, {VK_FORMAT_R16G16_SFLOAT, "RG16F"}, {VK_FORMAT_R16G16B16A16_SFLOAT, "RGBA16F"},
                                                                         {VK_FORMAT_A2B10G10R10_UNORM_PACK32, "A2B10G10R10"}, {VK_FORMAT_R8_UNORM, "R8"}, {VK_FORMAT_R8G8B8A8_UNORM, "RGBA8"}};
        std::string line = "   formats (storage/sampled/linear):";
        for (auto &f : formats) {
            VkFormatProperties p;
            vkGetPhysicalDeviceFormatProperties(gpu.physical, f.format, &p);
            VkFormatFeatureFlags o = p.optimalTilingFeatures;
            line += std::string(" ") + f.name + "=" + ((o & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) ? "S" : "-") + ((o & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) ? "T" : "-") + ((o & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) ? "L" : "-");
        }
        say(out, "%s", line.c_str());
    }
    Picture previous, current, result;
    Buffer upload, download;
    const VkDeviceSize frameBytes = (VkDeviceSize) kWidth * kHeight * 4;
    if (!makePicture(gpu, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, previous) ||
        !makePicture(gpu, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, current) ||
        !makePicture(gpu, VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, result) ||
        !makeBuffer(gpu, frameBytes * 2, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, upload) || !makeBuffer(gpu, frameBytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, download)) {
        say(out, "   could not make the pictures");
        return;
    }

    // the two frames, and the true middle, and a plain blend
    std::vector<float> truth((size_t) kWidth * kHeight * 3), blend(truth.size());
    uint8_t *frames = (uint8_t *) upload.mapped;
    for (uint32_t y = 0; y < kHeight; y++)
        for (uint32_t x = 0; x < kWidth; x++) {
            float p[3], c[3], m[3];
            texture((int) x, (int) y, p);
            texture((int) x - kShiftX, (int) y - kShiftY, c);
            texture((int) x - kShiftX / 2, (int) y - kShiftY / 2, m);
            for (int k = 0; k < 3; k++) {
                uint8_t pb = (uint8_t) std::lround(p[k] * 255), cb = (uint8_t) std::lround(c[k] * 255);
                frames[(y * kWidth + x) * 4 + k] = pb;
                frames[frameBytes + (y * kWidth + x) * 4 + k] = cb;
                truth[(y * kWidth + x) * 3 + k] = m[k];
                blend[(y * kWidth + x) * 3 + k] = (pb + cb) / 510.0f;
            }
            frames[(y * kWidth + x) * 4 + 3] = 255;
            frames[frameBytes + (y * kWidth + x) * 4 + 3] = 255;
        }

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

    auto submit = [&]() {
        VkSubmitInfo s{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        s.commandBufferCount = 1;
        s.pCommandBuffers = &cmd;
        vkQueueSubmit(gpu.queue, 1, &s, VK_NULL_HANDLE);
        vkQueueWaitIdle(gpu.queue);
    };
    auto begin = [&]() {
        vkResetCommandBuffer(cmd, 0);
        VkCommandBufferBeginInfo b{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        b.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        vkBeginCommandBuffer(cmd, &b);
    };

    // upload both frames, then leave them readable by shaders and the output readable by a copy
    begin();
    Picture *frameImages[2] = {&previous, &current};
    for (int i = 0; i < 2; i++) {
        barrier(cmd, frameImages[i]->image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy copy{};
        copy.bufferOffset = frameBytes * i;
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.imageExtent = {kWidth, kHeight, 1};
        vkCmdCopyBufferToImage(cmd, upload.buffer, frameImages[i]->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        barrier(cmd, frameImages[i]->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    }
    barrier(cmd, result.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, 0, VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
    vkEndCommandBuffer(cmd);
    submit();

    // the two engines as the app builds them, then Orion FG's cost tiers of the economy engine (zerofg.h DfOption) in float and, where the GPU has
    // shaderFloat16, in half precision: per-pass GPU times and the picture's score for each
    struct Run { zerofg::Mode mode; const char *name; uint32_t df; bool half; };
    std::vector<Run> runs = {{zerofg::Mode::kReallyZero, "ReallyZero (economy)", 0, false}, {zerofg::Mode::kZero, "Zero (quality)", 0, false}};
    const uint32_t tiers[4] = {0, zerofg::kDfCoarseFlow | zerofg::kDfTwoSteps, zerofg::kDfCoarseFlow | zerofg::kDfTwoSteps | zerofg::kDfPlainColour, zerofg::kDfFast};
    static const char *const tierNames[2][4] = {{"economy tier 0 float", "economy tier 1 float", "economy tier 2 float", "economy tier 3 float"}, {"economy tier 0 half", "economy tier 1 half", "economy tier 2 half", "economy tier 3 half"}};
    for (int h = 0; h < (gpu.half ? 2 : 1); h++)
        for (int t = 0; t < 4; t++) runs.push_back({zerofg::Mode::kReallyZero, tierNames[h][t], tiers[t], h == 1});
    VkQueryPool passPool = VK_NULL_HANDLE;
    {
        VkQueryPoolCreateInfo pi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
        pi.queryType = VK_QUERY_TYPE_TIMESTAMP;
        pi.queryCount = 256;
        vkCreateQueryPool(gpu.device, &pi, nullptr, &passPool);
    }
    for (const Run &run : runs) {
        zerofg::CreateInfo create;
        create.vulkan.instance = gpu.instance;
        create.vulkan.physical_device = gpu.physical;
        create.vulkan.device = gpu.device;
        create.vulkan.get_instance_proc_addr = vkGetInstanceProcAddr;
        create.mode = run.mode;
        create.backend = zerofg::Backend::kCompat;
        create.capabilities.effective_api_version = gpu.effectiveApi;
        create.capabilities.synchronization2_enabled = gpu.sync2;
        create.capabilities.shader_storage_image_extended_formats_enabled = true;
        create.capabilities.shader_float16_enabled = run.half;
        create.df_options = run.df;
        zerofg::Status status = zerofg::Status::kSuccess;
        auto engine = zerofg::Interpolator::Create(create, &status);
        if (!engine) { say(out, "   %-22s could not be created (status %d)", run.name, (int) status); continue; }
        status = engine->Resize(kWidth, kHeight, VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_A2B10G10R10_UNORM_PACK32);
        if (status != zerofg::Status::kSuccess) { say(out, "   %-22s Resize refused (status %d)", run.name, (int) status); continue; }

        zerofg::Image in[2], target;
        for (int i = 0; i < 2; i++) {
            in[i].image = frameImages[i]->image;
            in[i].view = frameImages[i]->view;
            in[i].layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            in[i].format = VK_FORMAT_R8G8B8A8_UNORM;
            in[i].width = kWidth;
            in[i].height = kHeight;
            in[i].usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        }
        target.image = result.image;
        target.view = result.view;
        target.layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        target.format = VK_FORMAT_A2B10G10R10_UNORM_PACK32;
        target.width = kWidth;
        target.height = kHeight;
        target.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;

        std::vector<double> times;
        std::vector<zerofg::DebugSurface> surfaces;
        std::vector<Buffer> dumps;
        bool failed = false;
        zerofg::PassTiming timing;
        timing.pool = passPool;
        timing.capacity = 256;
        std::map<std::string, double> passSums;     // pass name -> total ms over the pass-timing rounds
        int passRounds = 0;
        for (int round = 0; round < 20 && !failed; round++) {
            const bool timedPasses = round >= 12 && passPool != VK_NULL_HANDLE;
            begin();
            // fill the output with a marker colour first: what is still the marker afterwards was never written
            barrier(cmd, result.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkClearColorValue marker = {{0.25f, 0.5f, 0.75f, 1.0f}};
            VkImageSubresourceRange all{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            vkCmdClearColorImage(cmd, result.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &marker, 1, &all);
            barrier(cmd, result.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            vkCmdResetQueryPool(cmd, queries, 0, 2);
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queries, 0);
            if (timedPasses) {
                vkCmdResetQueryPool(cmd, timing.pool, 0, timing.capacity);
                timing.used = 1;
                timing.names.clear();
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timing.pool, 0);
                zerofg::ActivePassTiming() = &timing;
            }
            status = engine->Interpolate(cmd, (uint32_t) (round % 3), in[0], in[1], 0.5f, target);
            zerofg::ActivePassTiming() = nullptr;
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, 1);
            if (round == 11 && status == zerofg::Status::kSuccess) {
                VkBufferImageCopy copy{};
                copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                copy.imageExtent = {kWidth, kHeight, 1};
                vkCmdCopyImageToBuffer(cmd, result.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, download.buffer, 1, &copy);
                // every internal surface the engine offers, copied out for a pass-by-pass comparison between drivers
                engine->DebugSurfaces(&surfaces);
                VkMemoryBarrier all{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
                all.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
                all.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT;
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &all, 0, nullptr, 0, nullptr);
                dumps.resize(surfaces.size());
                for (size_t s = 0; s < surfaces.size(); s++) {
                    const zerofg::DebugSurface &d = surfaces[s];
                    if (d.image) {
                        VkDeviceSize texel = d.format == VK_FORMAT_R16G16B16A16_SFLOAT ? 8 : d.format == VK_FORMAT_R16_SFLOAT ? 2 : 4;
                        if (!makeBuffer(gpu, d.width * d.height * texel, VK_BUFFER_USAGE_TRANSFER_DST_BIT, dumps[s])) continue;
                        VkBufferImageCopy c{};
                        c.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                        c.imageExtent = {d.width, d.height, 1};
                        vkCmdCopyImageToBuffer(cmd, d.image, VK_IMAGE_LAYOUT_GENERAL, dumps[s].buffer, 1, &c);
                    } else if (d.buffer) {
                        if (!makeBuffer(gpu, d.bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, dumps[s])) continue;
                        VkBufferCopy c{0, 0, d.bytes};
                        vkCmdCopyBuffer(cmd, d.buffer, dumps[s].buffer, 1, &c);
                    }
                }
            }
            vkEndCommandBuffer(cmd);
            if (status != zerofg::Status::kSuccess) { say(out, "   %-22s Interpolate refused (status %d)", run.name, (int) status); failed = true; break; }
            submit();
            uint64_t stamps[2] = {};
            vkGetQueryPoolResults(gpu.device, queries, 0, 2, sizeof stamps, stamps, sizeof(uint64_t), VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
            if (round >= 2 && round < 12) times.push_back((stamps[1] - stamps[0]) * gpu.timestampPeriod / 1e6);
            if (timedPasses && timing.used > 1 && timing.names.size() + 1 >= timing.used) {
                std::vector<uint64_t> st(timing.used);
                vkGetQueryPoolResults(gpu.device, timing.pool, 0, timing.used, st.size() * 8, st.data(), 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
                for (uint32_t i = 1; i < timing.used; i++) passSums[timing.names[i - 1]] += (st[i] - st[i - 1]) * gpu.timestampPeriod / 1e6;
                passRounds++;
            }
        }
        if (failed) continue;
        std::sort(times.begin(), times.end());

        for (size_t s = 0; s < surfaces.size() && &run - runs.data() < 2; s++) {      // the surface dump of the sweep's runs would only repeat
            const zerofg::DebugSurface &d = surfaces[s];
            if (!dumps[s].mapped) continue;
            if (d.image) {
                size_t texels = (size_t) d.width * d.height;
                size_t perTexel = d.format == VK_FORMAT_R16G16B16A16_SFLOAT ? 4 : 1;
                const uint16_t *h = (const uint16_t *) dumps[s].mapped;
                double sum = 0, big = 0;
                size_t nonzero = 0, bad = 0;
                for (size_t i = 0; i < texels * perTexel; i++) {
                    float v = halfToFloat(h[i]);
                    if (!std::isfinite(v)) { bad++; continue; }
                    sum += v;
                    big = std::max<double>(big, std::fabs(v));
                    nonzero += v != 0;
                }
                say(out, "     %-13s %4ux%-4u mean %9.4f max|v| %9.3f nonzero %5.1f%% nonfinite %zu", d.name, d.width, d.height, sum / (texels * perTexel), big, 100.0 * nonzero / (texels * perTexel), bad);
            } else {
                size_t n = d.bytes / 4;
                const uint32_t *w = (const uint32_t *) dumps[s].mapped;
                size_t nonzero = 0;
                for (size_t i = 0; i < n; i++) nonzero += w[i] != 0;
                say(out, "     %-13s %8zu words, nonzero %5.1f%%, first %08x %08x %08x %08x", d.name, n, 100.0 * nonzero / n, w[0], n > 1 ? w[1] : 0, n > 2 ? w[2] : 0, n > 3 ? w[3] : 0);
            }
        }
        const uint32_t *words = (const uint32_t *) download.mapped;
        std::vector<float> made((size_t) kWidth * kHeight * 3);
        for (size_t i = 0; i < (size_t) kWidth * kHeight; i++) {
            uint32_t w = words[i];
            made[i * 3 + 0] = (w & 1023) / 1023.0f;
            made[i * 3 + 1] = ((w >> 10) & 1023) / 1023.0f;
            made[i * 3 + 2] = ((w >> 20) & 1023) / 1023.0f;
        }
        double mean = 0, maxValue = 0;
        size_t zeros = 0, untouched = 0;
        for (size_t i = 0; i < (size_t) kWidth * kHeight; i++)
            untouched += std::fabs(made[i * 3] - 0.25f) < 0.01f && std::fabs(made[i * 3 + 1] - 0.5f) < 0.01f && std::fabs(made[i * 3 + 2] - 0.75f) < 0.01f;
        for (float v : made) { mean += v; maxValue = std::max<double>(maxValue, v); zeros += v == 0; }
        say(out, "   pixels still the marker colour (never written): %.1f%%", 100.0 * untouched / ((double) kWidth * kHeight));
        size_t centre = ((kHeight / 2) * kWidth + kWidth / 2) * 3;
        say(out, "   output: mean %.3f max %.3f, %.1f%% exactly 0; centre %.3f %.3f %.3f (true %.3f %.3f %.3f)", mean / made.size(), maxValue, 100.0 * zeros / made.size(),
            made[centre], made[centre + 1], made[centre + 2], truth[centre], truth[centre + 1], truth[centre + 2]);
        say(out, "   %-22s %dx%d  GPU %.2f ms (best %.2f, worst %.2f)   PSNR vs the true middle: engine %.1f dB, plain blend %.1f dB%s", run.name, kWidth, kHeight,
            times[times.size() / 2], times.front(), times.back(), psnr(made, truth), psnr(blend, truth), engine->HalfPrecision() ? "  [half precision forms]" : "");
        if (passRounds > 0) {
            std::string line = "     passes (ms):";
            char one[96];
            for (auto &kv : passSums) { snprintf(one, sizeof one, " %s=%.3f", kv.first.c_str(), kv.second / passRounds); line += one; }
            say(out, "%s", line.c_str());
        }
    }
    vkDeviceWaitIdle(gpu.device);
    // the process is short-lived: the objects are left for the driver to take with it
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_orion_emu_debug_AccelProbe_selfTest(JNIEnv *env, jclass) {
    std::string out;
    say(out, "== Frame generation self-test: two frames that move %d,%d pixels, engine asked for the middle", kShiftX, kShiftY);
    runVariant(true, out);
    runVariant(false, out);
    return env->NewStringUTF(out.c_str());
}
