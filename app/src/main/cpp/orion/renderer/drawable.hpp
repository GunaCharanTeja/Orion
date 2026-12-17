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
    bool swapRB = false;      // a client's buffer declared RGBA that holds BGRA pixels: red and blue are swapped when it is drawn
    void *data;
    AHardwareBuffer *ahb;
    int sync_fence;
};