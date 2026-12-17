#pragma once

#ifndef EGL_EGLEXT_PROTOTYPES
#define EGL_EGLEXT_PROTOTYPES
#endif
#ifndef GL_GLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#endif

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <memory>
#include <string>

#include "../framegen_device.hpp"

// Frame generation for the EGL renderer. The scene of each real frame is drawn by GL straight into a hardware buffer that Vulkan
// reads (no copy); the ZeroFG engine builds the frames between the last two real ones into output buffers that GL then shows.
// GL and Vulkan hand the buffers to each other through GPU fences, so neither waits on the CPU; every phase of a pair is
// submitted as soon as the pair is complete, and the renderer's pacing loop only sleeps and presents.
// Render thread only (its GL context current).
class FrameGen {
    public:
        static constexpr int kSlots = 3;      // the newest real frame, the one before it, and the one being drawn
        static constexpr int kOutputs = 4;    // the most generated frames of one pair (x4 with a phase carried over)

        ~FrameGen();

        // Gets everything ready for a scene of this size (the first call opens Vulkan). False when this phone cannot do it: why() says.
        bool prepare(EGLDisplay display, int width, int height, bool quality, int tier = 0, bool tierFixed = false);
        bool usable() const { return !broken; }
        const std::string &why() const { return reason; }

        // The framebuffer the next real frame's scene is drawn into (GL waits first for any Vulkan work still reading its buffer).
        GLuint beginScene();
        // The scene was drawn: it is the newest real frame. True when there is a pair (a real frame before it, no cut between).
        bool commitScene();
        // The newest real frame as a texture, and the last one that was generated into.
        GLuint realTexture() const { return slots[newest].texture; }
        // A cut, a pause or a size change: nothing is generated from across it.
        void cut() { havePair = false; cutPending = true; }
        bool hasPair() const { return havePair; }

        // Submits the generation of `count` frames of the pair (previous real, newest real) at these phases (0..1, ascending).
        bool generate(const float *phases, int count);
        // GL waits on the GPU for generated frame k, then its texture is good to draw. Each is shown at most once.
        GLuint takeOutput(int k);
        // The generated frames not shown (a newer real frame overtook them): their fences are let go.
        void dropOutputs(int from);

        // GPU time of the last pair's generation, the average of its frames (ms), and the engine in use
        float generateMs() const { return lastMs; }
        // GPU time of generated frame k the last time it was made (0 until it has been; the first of a pair includes the flow)
        float outputMs(int k) const { return outputs[k].ms; }
        int tier() const { return engineTier; }
        const char *engineName() const { return engineQuality ? "Quality" : "Balanced"; }
        const char *backendName() const;
        const char *deviceName() const { return device.name; }
        void destroy();

    private:
        struct Shared {
            AHardwareBuffer *buffer = nullptr;
            VkImage image = VK_NULL_HANDLE;
            VkDeviceMemory memory = VK_NULL_HANDLE;
            VkImageView view = VK_NULL_HANDLE;
            VkImageUsageFlags usage = 0;
            EGLImageKHR eglImage = EGL_NO_IMAGE_KHR;
            GLuint texture = 0;
            GLuint framebuffer = 0;
            uint64_t sequence = 0;
        };
        struct Output {
            Shared shared;
            VkCommandBuffer cmd = VK_NULL_HANDLE;
            VkFence fence = VK_NULL_HANDLE;
            VkSemaphore done = VK_NULL_HANDLE;
            int syncFd = -1;               // the fence GL waits on, until it takes it
            bool submitted = false;
            bool cpuWait = false;          // no fence to hand GL: the CPU waits for the work instead
            bool timed = false;
            float ms = 0;
        };

        orion::FgDevice device;
        EGLDisplay display = EGL_NO_DISPLAY;
        bool broken = false;
        bool vulkanReady = false;
        std::string reason;
        VkPipelineCache pipelineCache = VK_NULL_HANDLE;
        std::string cachePath;
        int prepared = 0;                  // prepare() calls, to write the cache once the phase pipelines exist
        size_t cacheBytes = 0;             // what the cache held when last read or written
        int width = 0, height = 0;
        bool quality = false, engineQuality = false, tierChosen = false;
        int wantTier = 0, engineTier = 0;       // the engine's cost tier (fg_pacing.hpp CostGuard::tier): 0 the full engine
        bool gpuSync = false;              // sync files both ways; otherwise the CPU waits
        bool directOutput = false;         // the engine writes the output buffer itself (storage on a shared buffer)

        Shared slots[kSlots];
        Output outputs[kOutputs];
        int newest = 0, previous = 0, drawing = 0;
        bool havePair = false, haveNewest = false, cutPending = true;
        uint64_t sequence = 0;
        int lastDoneFd = -1;               // the last generation's fence, for the GL scene draw that follows

        VkCommandPool pool = VK_NULL_HANDLE;
        VkSemaphore glDone = VK_NULL_HANDLE;
        VkQueryPool timestamps = VK_NULL_HANDLE;
        float lastMs = 0;
        std::unique_ptr<zerofg::Interpolator> engine;

        bool openVulkan();
        bool createEngine();
        void openCache();                  // the pipeline cache, from the app's cache folder
        void saveCache();                  // written back when the engine made pipelines the file did not have
        void resetPairs();                 // no pair in flight: the next real frame starts one
        bool resize(int w, int h);
        bool createShared(Shared &shared, bool output);
        void destroyShared(Shared &shared);
        void destroySized();
        bool recordPhase(int k, float phase, VkSemaphore wait);
        int nativeFence();
        void waitOn(int fd);
        void fail(const char *why);
};
