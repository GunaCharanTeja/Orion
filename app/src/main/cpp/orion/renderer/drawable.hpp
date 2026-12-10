#pragma once

#include <mutex>

#include "renderer_jni.hpp"

struct GLTexture {
    int id;
    bool isDirty;
    EGLImageKHR eglImage;
    bool sizeChanged;
};

struct Drawable { 
    int id;
    int width;
    int format;
    int height;
    int stride;
    std::unique_ptr<GLTexture> glTexture;
    bool isDirectContent;
    void *data;
    AHardwareBuffer *ahb;
    int sync_fence;
};