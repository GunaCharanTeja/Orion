#include "frame_gen.hpp"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <sys/stat.h>
#include <vector>

#include "fg_pacing.hpp"

#define FG_LOG(...) __android_log_print(ANDROID_LOG_INFO, "FrameGen", __VA_ARGS__)

namespace {

constexpr VkFormat kFormat = VK_FORMAT_A2B10G10R10_UNORM_PACK32;

bool hasEglExtension(EGLDisplay display, const char *name) {
    const char *list = eglQueryString(display, EGL_EXTENSIONS);
    return list && strstr(list, name);
}

}  // namespace

FrameGen::~FrameGen() {
    destroy();
}

const char *FrameGen::backendName() const {
    switch (device.backend) {
        case zerofg::Backend::kCompat: return "compat";
        case zerofg::Backend::kQcom: return "qcom";
        default: return "modern";
    }
}

void FrameGen::fail(const char *why) {
    reason = why;
    broken = true;
    FG_LOG("not available: %s", why);
}

bool FrameGen::openVulkan() {
    orion::FgDevice::Options options;
    options.external = true;
    std::string why;
    if (!device.open(options, why)) { fail(why.c_str()); return false; }
    FG_LOG("device %s: Vulkan %u.%u, subgroup %u, sync2 %s, high priority %s, GPU fences %s", device.name, VK_VERSION_MAJOR(device.apiVersion), VK_VERSION_MINOR(device.apiVersion),
           device.capabilities.subgroup_size, device.sync2 ? "yes" : "no", device.highPriority ? "yes" : "no", device.syncFiles ? "yes" : "no");

    // fences GL and Vulkan pass to each other need EGL's side of it as well
    static auto dupFence = (PFNEGLDUPNATIVEFENCEFDANDROIDPROC) eglGetProcAddress("eglDupNativeFenceFDANDROID");
    gpuSync = device.syncFiles && dupFence && hasEglExtension(display, "EGL_ANDROID_native_fence_sync") && hasEglExtension(display, "EGL_KHR_wait_sync") &&
              hasEglExtension(display, "EGL_KHR_fence_sync");

    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = device.family;
    if (vkCreateCommandPool(device.device, &poolInfo, nullptr, &pool) != VK_SUCCESS) { fail("no command pool"); return false; }

    VkQueryPoolCreateInfo queryInfo{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
    queryInfo.queryType = VK_QUERY_TYPE_TIMESTAMP;
    queryInfo.queryCount = kOutputs * 2;
    if (vkCreateQueryPool(device.device, &queryInfo, nullptr, &timestamps) != VK_SUCCESS) timestamps = VK_NULL_HANDLE;

    VkCommandBufferAllocateInfo allocInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    allocInfo.commandPool = pool;
    allocInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    allocInfo.commandBufferCount = 1;
    for (Output &o : outputs) {
        if (vkAllocateCommandBuffers(device.device, &allocInfo, &o.cmd) != VK_SUCCESS) { fail("no command buffer"); return false; }
        VkFenceCreateInfo fenceInfo{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
        if (vkCreateFence(device.device, &fenceInfo, nullptr, &o.fence) != VK_SUCCESS) { fail("no fence"); return false; }
        if (gpuSync) {
            VkExportSemaphoreCreateInfo exportInfo{VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO};
            exportInfo.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
            VkSemaphoreCreateInfo semInfo{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            semInfo.pNext = &exportInfo;
            if (vkCreateSemaphore(device.device, &semInfo, nullptr, &o.done) != VK_SUCCESS) gpuSync = false;
        }
    }
    if (gpuSync) {
        VkSemaphoreCreateInfo semInfo{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        if (vkCreateSemaphore(device.device, &semInfo, nullptr, &glDone) != VK_SUCCESS) gpuSync = false;
    }
    FG_LOG("GPU-side hand-offs between GL and Vulkan: %s", gpuSync ? "on" : "off (the CPU waits)");
    openCache();
    // a GPU known to be slow starts at a cheaper tier (the Quality engine has none)
    if (!quality && !tierChosen && wantTier < fgpace::startTier(device.name))
        wantTier = fgpace::startTier(device.name);
    return createEngine();
}

// The pipeline cache: Mali and Adreno compile the engine's ~15 compute shaders when a pipeline is made (hundreds of milliseconds in all, a visible
// hitch on every start of generation and every change of cost tier). The driver validates the data against its own build and device, so a file from
// another driver is simply ignored.
void FrameGen::openCache() {
    cachePath.clear();
    cacheBytes = 0;
    char name[256] = {0};
    if (FILE *f = fopen("/proc/self/cmdline", "r")) {
        size_t n = fread(name, 1, sizeof name - 1, f);
        name[n] = 0;
        fclose(f);
    }
    if (char *colon = strchr(name, ':')) *colon = 0;      // a service process: the package is before the colon
    if (!strchr(name, '.')) return;                       // not a package name (a test program)
    std::string dir = std::string("/data/data/") + name + "/cache";
    mkdir(dir.c_str(), 0700);
    dir += "/orion-fg";
    mkdir(dir.c_str(), 0700);
    cachePath = dir + "/pipelines.bin";
    std::vector<char> data;
    if (FILE *f = fopen(cachePath.c_str(), "rb")) {
        fseek(f, 0, SEEK_END);
        long size = ftell(f);
        fseek(f, 0, SEEK_SET);
        if (size > 0 && size <= (16L << 20)) {
            data.resize((size_t) size);
            if (fread(data.data(), 1, data.size(), f) != data.size()) data.clear();
        }
        fclose(f);
    }
    VkPipelineCacheCreateInfo info{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    info.initialDataSize = data.size();
    info.pInitialData = data.empty() ? nullptr : data.data();
    if (vkCreatePipelineCache(device.device, &info, nullptr, &pipelineCache) != VK_SUCCESS && !data.empty()) {
        info.initialDataSize = 0;
        info.pInitialData = nullptr;
        if (vkCreatePipelineCache(device.device, &info, nullptr, &pipelineCache) != VK_SUCCESS) pipelineCache = VK_NULL_HANDLE;
    }
    cacheBytes = data.size();
    FG_LOG("pipeline cache: %s, %zu bytes read", pipelineCache ? "on" : "off", data.size());
}

void FrameGen::saveCache() {
    if (!pipelineCache || cachePath.empty()) return;
    size_t size = 0;
    if (vkGetPipelineCacheData(device.device, pipelineCache, &size, nullptr) != VK_SUCCESS || size == 0 || size == cacheBytes || size > (16u << 20)) return;
    std::vector<char> data(size);
    if (vkGetPipelineCacheData(device.device, pipelineCache, &size, data.data()) != VK_SUCCESS) return;
    const std::string tmp = cachePath + ".tmp";
    FILE *f = fopen(tmp.c_str(), "wb");
    if (!f) return;
    const bool ok = fwrite(data.data(), 1, size, f) == size;
    fclose(f);
    if (ok && rename(tmp.c_str(), cachePath.c_str()) == 0) {
        cacheBytes = size;
        FG_LOG("pipeline cache: %zu bytes written", size);
    } else {
        remove(tmp.c_str());
    }
}

bool FrameGen::createEngine() {
    zerofg::CreateInfo info;
    info.vulkan.instance = device.instance;
    info.vulkan.physical_device = device.physical;
    info.vulkan.device = device.device;
    info.vulkan.get_instance_proc_addr = vkGetInstanceProcAddr;
    info.vulkan.pipeline_cache = pipelineCache;
    info.mode = quality ? zerofg::Mode::kZero : zerofg::Mode::kReallyZero;
    info.backend = device.backend;
    info.capabilities = device.capabilities;
    info.frame_context_count = kOutputs + 1;    // one more than the most phases of a pair
    // cost tiers: the dense-flow engine gives up a little picture for GPU time (zerofg.h DfOption; the lab put it at -0.1 dB or less on real footage)
    static const uint32_t tierOptions[3] = { 0, zerofg::kDfCoarseFlow | zerofg::kDfTwoSteps, zerofg::kDfFast };
    info.df_options = tierOptions[std::clamp(wantTier, 0, 2)];
    zerofg::Status status = zerofg::Status::kSuccess;
    engine = zerofg::Interpolator::Create(info, &status);
    if (!engine) {
        // a fast path this driver cannot take: the engine's plain forms
        if (device.backend != zerofg::Backend::kCompat) {
            FG_LOG("engine (%s) refused (%d), trying the compatible forms", backendName(), (int) status);
            device.backend = zerofg::Backend::kCompat;
            info.backend = device.backend;
            engine = zerofg::Interpolator::Create(info, &status);
        }
        if (!engine) {
            fail("the frame generation engine could not start on this GPU");
            return false;
        }
    }
    engineQuality = quality;
    engineTier = wantTier;
    saveCache();
    FG_LOG("engine: %s, tier %d, %s forms, %s precision", engineName(), engineTier, backendName(), engine->HalfPrecision() ? "half" : "float");
    return true;
}

bool FrameGen::createShared(Shared &shared, bool output) {
    AHardwareBuffer_Desc desc{};
    desc.width = (uint32_t) width;
    desc.height = (uint32_t) height;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
    // GL draws the real frames (framebuffer) and only shows the generated ones; Vulkan reads the first and, where the driver lets it, writes the second as storage
    bool storage = false;
    if (output) {
        desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER;
        storage = AHardwareBuffer_allocate(&desc, &shared.buffer) == 0;
        if (!storage) {
            desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
            shared.buffer = nullptr;
        }
    } else {
        desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;
    }
    if (!shared.buffer && AHardwareBuffer_allocate(&desc, &shared.buffer) != 0) return false;

    VkAndroidHardwareBufferFormatPropertiesANDROID format{VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID props{VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID};
    props.pNext = &format;
    if (device.getBufferProperties(device.device, shared.buffer, &props) != VK_SUCCESS) return false;
    if (format.format != kFormat) { FG_LOG("the buffer's Vulkan format is %d, not the expected one", (int) format.format); return false; }

    shared.usage = VK_IMAGE_USAGE_SAMPLED_BIT;
    if (output) {
        shared.usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if (storage) {
            VkPhysicalDeviceExternalImageFormatInfo external{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO};
            external.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
            VkPhysicalDeviceImageFormatInfo2 query{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2};
            query.pNext = &external;
            query.format = kFormat;
            query.type = VK_IMAGE_TYPE_2D;
            query.tiling = VK_IMAGE_TILING_OPTIMAL;
            query.usage = shared.usage | VK_IMAGE_USAGE_STORAGE_BIT;
            VkImageFormatProperties2 answer{VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2};
            if (device.getImageFormatProperties2(device.physical, &query, &answer) == VK_SUCCESS && (format.formatFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT))
                shared.usage |= VK_IMAGE_USAGE_STORAGE_BIT;
        }
    }

    VkExternalMemoryImageCreateInfo externalImage{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    externalImage.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkImageCreateInfo imageInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    imageInfo.pNext = &externalImage;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = kFormat;
    imageInfo.extent = {(uint32_t) width, (uint32_t) height, 1};
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = shared.usage;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(device.device, &imageInfo, nullptr, &shared.image) != VK_SUCCESS) return false;

    VkMemoryDedicatedAllocateInfo dedicated{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
    dedicated.image = shared.image;
    VkImportAndroidHardwareBufferInfoANDROID import{VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID};
    import.pNext = &dedicated;
    import.buffer = shared.buffer;
    VkMemoryAllocateInfo allocInfo{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocInfo.pNext = &import;
    allocInfo.allocationSize = props.allocationSize;
    allocInfo.memoryTypeIndex = (uint32_t) __builtin_ctz(props.memoryTypeBits);
    if (vkAllocateMemory(device.device, &allocInfo, nullptr, &shared.memory) != VK_SUCCESS) return false;
    if (vkBindImageMemory(device.device, shared.image, shared.memory, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo viewInfo{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    viewInfo.image = shared.image;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = kFormat;
    viewInfo.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (vkCreateImageView(device.device, &viewInfo, nullptr, &shared.view) != VK_SUCCESS) return false;

    // the GL side: a texture over the same buffer, and for a real frame a framebuffer the scene is drawn into
    const EGLint attribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    shared.eglImage = eglCreateImageKHR(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, eglGetNativeClientBufferANDROID(shared.buffer), attribs);
    if (shared.eglImage == EGL_NO_IMAGE_KHR) return false;
    glGenTextures(1, &shared.texture);
    glBindTexture(GL_TEXTURE_2D, shared.texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, shared.eglImage);
    glBindTexture(GL_TEXTURE_2D, 0);
    if (glGetError() != GL_NO_ERROR) return false;
    if (!output) {
        glGenFramebuffers(1, &shared.framebuffer);
        glBindFramebuffer(GL_FRAMEBUFFER, shared.framebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, shared.texture, 0);
        bool complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        if (!complete) { FG_LOG("GL cannot draw into a hardware buffer of this format"); return false; }
    }
    return true;
}

void FrameGen::destroyShared(Shared &shared) {
    if (shared.framebuffer) glDeleteFramebuffers(1, &shared.framebuffer);
    if (shared.texture) glDeleteTextures(1, &shared.texture);
    if (shared.eglImage != EGL_NO_IMAGE_KHR) eglDestroyImageKHR(display, shared.eglImage);
    if (device.device != VK_NULL_HANDLE) {
        if (shared.view) vkDestroyImageView(device.device, shared.view, nullptr);
        if (shared.image) vkDestroyImage(device.device, shared.image, nullptr);
        if (shared.memory) vkFreeMemory(device.device, shared.memory, nullptr);
    }
    if (shared.buffer) AHardwareBuffer_release(shared.buffer);
    shared = Shared{};
}

void FrameGen::destroySized() {
    if (device.device != VK_NULL_HANDLE) vkDeviceWaitIdle(device.device);
    for (Shared &slot : slots) destroyShared(slot);
    for (Output &o : outputs) {
        destroyShared(o.shared);
        if (o.syncFd >= 0) close(o.syncFd);
        o.syncFd = -1;
        o.submitted = o.timed = false;
        o.ms = 0;
    }
    width = height = 0;
    resetPairs();
}

void FrameGen::resetPairs() {
    for (Output &o : outputs) {
        if (o.syncFd >= 0) close(o.syncFd);
        o.syncFd = -1;
        o.submitted = o.timed = false;
        o.ms = 0;
    }
    if (lastDoneFd >= 0) close(lastDoneFd);
    lastDoneFd = -1;
    haveNewest = havePair = false;
    cutPending = true;
}

bool FrameGen::resize(int w, int h) {
    destroySized();
    width = w;
    height = h;
    for (Shared &slot : slots)
        if (!createShared(slot, false)) return false;
    directOutput = true;
    for (Output &o : outputs) {
        if (!createShared(o.shared, true)) return false;
        directOutput = directOutput && (o.shared.usage & VK_IMAGE_USAGE_STORAGE_BIT);
    }
    zerofg::Status status = engine->Resize((uint32_t) w, (uint32_t) h, kFormat, kFormat);
    if (status != zerofg::Status::kSuccess) { FG_LOG("engine resize %dx%d failed: %d", w, h, (int) status); return false; }
    FG_LOG("generating at %dx%d, output written %s", w, h, directOutput ? "in place" : "then copied");
    return true;
}

bool FrameGen::prepare(EGLDisplay eglDisplay, int w, int h, bool wantQuality, int tier, bool tierFixed) {
    if (broken) return false;
    display = eglDisplay;
    quality = wantQuality;
    wantTier = tier;
    tierChosen = tierFixed;
    if (!vulkanReady) {
        vulkanReady = true;
        if (!openVulkan()) return false;
    }
    if (quality != engineQuality || (engineTier != wantTier && vulkanReady && engine)) {
        // the other engine: a new one, and its working resources are made again by the resize below
        vkDeviceWaitIdle(device.device);
        engine.reset();
        if (!createEngine()) return false;
        FG_LOG("engine changed to %s, tier %d", engineName(), engineTier);
        if (width > 0 && width == w && height == h) {
            // the shared frames do not depend on the engine: only its own working images are made again, and the pair in flight is dropped
            resetPairs();
            if (engine->Resize((uint32_t) w, (uint32_t) h, kFormat, kFormat) != zerofg::Status::kSuccess) {
                destroySized();
                fail("the engine could not be resized");
                return false;
            }
        } else {
            width = height = 0;
        }
    }
    // the engine makes the pipelines of the other phases (x3, x4) when they are first used: the cache is written once they have been
    if (++prepared == 240) saveCache();
    if (w != width || h != height) {
        if (!resize(w, h)) {
            destroySized();
            fail("the shared frames could not be made at this size");
            return false;
        }
    }
    return true;
}

int FrameGen::nativeFence() {
    static auto dupFence = (PFNEGLDUPNATIVEFENCEFDANDROIDPROC) eglGetProcAddress("eglDupNativeFenceFDANDROID");
    EGLSyncKHR sync = eglCreateSyncKHR(display, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
    if (sync == EGL_NO_SYNC_KHR) return -1;
    glFlush();      // the fence only exists once its commands are on their way
    int fd = dupFence(display, sync);
    eglDestroySyncKHR(display, sync);
    return fd;
}

// GL waits on the GPU for a fence from Vulkan; the descriptor is spent either way.
void FrameGen::waitOn(int fd) {
    const EGLint attribs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, fd, EGL_NONE};
    EGLSyncKHR sync = eglCreateSyncKHR(display, EGL_SYNC_NATIVE_FENCE_ANDROID, attribs);
    if (sync == EGL_NO_SYNC_KHR) {
        close(fd);
        vkQueueWaitIdle(device.queue);
        return;
    }
    eglWaitSyncKHR(display, sync, 0);
    eglDestroySyncKHR(display, sync);
}

GLuint FrameGen::beginScene() {
    // Vulkan may still be reading the buffer the scene is about to be drawn into (an overtaken pair): GL waits for it on the GPU
    if (lastDoneFd >= 0) {
        waitOn(lastDoneFd);
        lastDoneFd = -1;
    }
    drawing = haveNewest ? (newest + 1) % kSlots : 0;
    return slots[drawing].framebuffer;
}

bool FrameGen::commitScene() {
    previous = newest;
    newest = drawing;
    slots[newest].sequence = ++sequence;
    havePair = haveNewest && !cutPending;
    haveNewest = true;
    cutPending = false;
    return havePair;
}

bool FrameGen::recordPhase(int k, float phase, VkSemaphore wait) {
    Output &o = outputs[k];
    // this output's last use is done before its command buffer and the engine's descriptors for it are used again (a frame ago: no wait in practice)
    if (vkWaitForFences(device.device, 1, &o.fence, VK_TRUE, 200ull * 1000 * 1000) != VK_SUCCESS) { fail("the GPU did not finish a generated frame"); return false; }
    if (o.timed && timestamps != VK_NULL_HANDLE) {
        uint64_t stamps[2] = {};
        if (vkGetQueryPoolResults(device.device, timestamps, (uint32_t) k * 2, 2, sizeof stamps, stamps, sizeof(uint64_t), VK_QUERY_RESULT_64_BIT) == VK_SUCCESS)
            o.ms = (float) ((double) (stamps[1] - stamps[0]) * device.timestampPeriod / 1e6);
    }
    vkResetFences(device.device, 1, &o.fence);
    vkResetCommandBuffer(o.cmd, 0);
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(o.cmd, &begin);
    if (timestamps != VK_NULL_HANDLE) {
        vkCmdResetQueryPool(o.cmd, timestamps, (uint32_t) k * 2, 2);
        vkCmdWriteTimestamp(o.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timestamps, (uint32_t) k * 2);
        o.timed = true;
    }

    // ownership of the shared buffers comes from GL (the foreign queue) and goes back to it afterwards
    auto transfer = [&](VkImage image, VkImageLayout from, VkImageLayout to, uint32_t srcFamily, uint32_t dstFamily) {
        VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
        b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        b.oldLayout = from;
        b.newLayout = to;
        b.srcQueueFamilyIndex = srcFamily;
        b.dstQueueFamilyIndex = dstFamily;
        b.image = image;
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        vkCmdPipelineBarrier(o.cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 1, &b);
    };
    const VkImageLayout read = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    Shared &before = slots[previous], &latest = slots[newest];
    transfer(before.image, VK_IMAGE_LAYOUT_GENERAL, read, device.foreignFamily, device.family);
    transfer(latest.image, VK_IMAGE_LAYOUT_GENERAL, read, device.foreignFamily, device.family);
    transfer(o.shared.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, device.foreignFamily, device.family);

    auto wrap = [&](const Shared &shared, VkImageLayout layout) {
        zerofg::Image z;
        z.image = shared.image;
        z.view = shared.view;
        z.layout = layout;
        z.format = kFormat;
        z.width = (uint32_t) width;
        z.height = (uint32_t) height;
        z.usage = shared.usage;
        z.tiling = VK_IMAGE_TILING_OPTIMAL;
        z.creation_facts_known = true;
        z.sequence = shared.sequence;
        return z;
    };
    zerofg::Status status = engine->Interpolate(o.cmd, (uint32_t) k, wrap(before, read), wrap(latest, read), phase, wrap(o.shared, VK_IMAGE_LAYOUT_GENERAL));

    transfer(before.image, read, VK_IMAGE_LAYOUT_GENERAL, device.family, device.foreignFamily);
    transfer(latest.image, read, VK_IMAGE_LAYOUT_GENERAL, device.family, device.foreignFamily);
    transfer(o.shared.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, device.family, device.foreignFamily);
    if (timestamps != VK_NULL_HANDLE) vkCmdWriteTimestamp(o.cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timestamps, (uint32_t) k * 2 + 1);
    vkEndCommandBuffer(o.cmd);
    if (status != zerofg::Status::kSuccess) {
        FG_LOG("interpolate: %d", (int) status);
        // the fence was reset: signal it again so nothing waits on work that was never submitted
        VkSubmitInfo empty{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        vkQueueSubmit(device.queue, 1, &empty, o.fence);
        fail("the engine refused a frame");
        return false;
    }

    const VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount = wait != VK_NULL_HANDLE ? 1 : 0;
    submit.pWaitSemaphores = &wait;
    submit.pWaitDstStageMask = &waitStage;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &o.cmd;
    submit.signalSemaphoreCount = gpuSync ? 1 : 0;
    submit.pSignalSemaphores = &o.done;
    if (vkQueueSubmit(device.queue, 1, &submit, o.fence) != VK_SUCCESS) { fail("the GPU refused the work"); return false; }
    o.submitted = true;

    o.cpuWait = !gpuSync;
    if (gpuSync) {
        VkSemaphoreGetFdInfoKHR info{VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR};
        info.semaphore = o.done;
        info.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        int fd = -1;
        if (device.getSemaphoreFd(device.device, &info, &fd) == VK_SUCCESS) o.syncFd = fd;   // -1 with success: already signalled, nothing to wait for
        else o.cpuWait = true;
    }
    return true;
}

bool FrameGen::generate(const float *phases, int count) {
    if (broken || !havePair) return false;
    count = std::min(count, (int) kOutputs);
    VkSemaphore wait = VK_NULL_HANDLE;
    if (gpuSync) {
        // Vulkan waits on the GPU for what GL drew: the scene of the newest real frame, and every read of the outputs it is about to write
        int fd = nativeFence();
        if (fd >= 0) {
            VkImportSemaphoreFdInfoKHR import{VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR};
            import.semaphore = glDone;
            import.flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT;
            import.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
            import.fd = fd;
            if (device.importSemaphoreFd(device.device, &import) == VK_SUCCESS) wait = glDone;
            else { close(fd); glFinish(); }
        } else {
            glFinish();
        }
    } else {
        glFinish();
    }
    for (int k = 0; k < count; k++) {
        if (outputs[k].syncFd >= 0) { close(outputs[k].syncFd); outputs[k].syncFd = -1; }
        if (!recordPhase(k, phases[k], k == 0 ? wait : VK_NULL_HANDLE)) return false;
    }
    if (lastDoneFd >= 0) close(lastDoneFd);
    lastDoneFd = count > 0 && outputs[count - 1].syncFd >= 0 ? dup(outputs[count - 1].syncFd) : -1;
    float sum = 0;
    int n = 0;
    for (const Output &o : outputs)
        if (o.ms > 0) { sum += o.ms; n++; }
    lastMs = n ? sum / (float) n : 0;
    return true;
}

GLuint FrameGen::takeOutput(int k) {
    Output &o = outputs[k];
    if (!o.submitted) return 0;
    if (o.syncFd >= 0) {
        int fd = o.syncFd;
        o.syncFd = -1;
        waitOn(fd);
    } else if (o.cpuWait) {
        vkWaitForFences(device.device, 1, &o.fence, VK_TRUE, 200ull * 1000 * 1000);
    }
    return o.shared.texture;
}

void FrameGen::dropOutputs(int from) {
    for (int k = from; k < kOutputs; k++) {
        if (outputs[k].syncFd >= 0) { close(outputs[k].syncFd); outputs[k].syncFd = -1; }
    }
}

void FrameGen::destroy() {
    if (device.device != VK_NULL_HANDLE) vkDeviceWaitIdle(device.device);
    saveCache();
    engine.reset();
    destroySized();
    if (device.device != VK_NULL_HANDLE) {
        for (Output &o : outputs) {
            if (o.fence) vkDestroyFence(device.device, o.fence, nullptr);
            if (o.done) vkDestroySemaphore(device.device, o.done, nullptr);
            o.fence = VK_NULL_HANDLE;
            o.done = VK_NULL_HANDLE;
            o.cmd = VK_NULL_HANDLE;
        }
        if (glDone) vkDestroySemaphore(device.device, glDone, nullptr);
        if (timestamps) vkDestroyQueryPool(device.device, timestamps, nullptr);
        if (pool) vkDestroyCommandPool(device.device, pool, nullptr);
        if (pipelineCache) vkDestroyPipelineCache(device.device, pipelineCache, nullptr);
    }
    pipelineCache = VK_NULL_HANDLE;
    glDone = VK_NULL_HANDLE;
    timestamps = VK_NULL_HANDLE;
    pool = VK_NULL_HANDLE;
    device.close();
    vulkanReady = false;
    engineQuality = false;
    broken = false;
    reason.clear();
}
