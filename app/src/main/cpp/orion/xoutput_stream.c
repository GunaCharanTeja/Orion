#include <malloc.h>
#include <string.h>
#include <errno.h>
#include <poll.h>
#include <sys/socket.h>
#include <jni.h>
#include <unistd.h>

#include "socket_utils.h"
#include "orion.h"

typedef struct XOutputStream {
    int fd;
    int ancillaryFd;
    int stalled;      /* the client stopped reading: output is dropped until its socket is writable */
    struct {
        void* data;
        int capacity;
        int position;
        int limit;
    } buffer;
} XOutputStream;

static void ensureSpaceIsAvailable(XOutputStream* outputStream, int length) {
    if ((outputStream->buffer.capacity - outputStream->buffer.position) >= length) return;

    int newCapacity = outputStream->buffer.capacity + length;
    void* newData = realloc(outputStream->buffer.data, newCapacity);
    outputStream->buffer.capacity = newCapacity;
    outputStream->buffer.limit = newCapacity;
    outputStream->buffer.data = newData;
}

static XOutputStream* XOutputStream_allocate(int fd, int initialCapacity) {
    XOutputStream* outputStream = calloc(1, sizeof(XOutputStream));
    outputStream->fd = fd;
    outputStream->buffer.data = calloc(initialCapacity, 1);
    outputStream->buffer.capacity = initialCapacity;
    outputStream->buffer.limit = initialCapacity;
    return outputStream;
}

static void XOutputStream_destroy(XOutputStream* outputStream) {
    if (!outputStream) return;
    MEMFREE(outputStream->buffer.data);
    MEMFREE(outputStream);
}

/* How long a message that is already half sent may wait for the client to read. */
#define XOUTPUT_PARTIAL_WAIT_MS 200

/*
 * Sends the buffer to the client without ever blocking for long. Events go out from the UI thread (touch
 * input), so a client that stops reading its socket (a game that froze, was stopped by the GPU driver or
 * starved of memory) must not freeze the app: its buffer fills, a blocking write() waits forever and
 * Android reports "Input dispatching timed out" (ANR). A client that does not read is marked stalled
 * and its output is dropped until the socket is writable again.
 */
static jboolean XOutputStream_send(XOutputStream* outputStream) {
    if (outputStream->buffer.position == 0) return JNI_TRUE;
    outputStream->buffer.limit = outputStream->buffer.position;
    outputStream->buffer.position = 0;

    const char* ptr = outputStream->buffer.data;
    int left = outputStream->buffer.limit;
    int ancillaryFd = outputStream->ancillaryFd;
    outputStream->ancillaryFd = 0;
    jboolean ok = JNI_TRUE;

    struct pollfd pfd = { .fd = outputStream->fd, .events = POLLOUT, .revents = 0 };

    if (outputStream->stalled) {
        if (poll(&pfd, 1, 0) > 0 && (pfd.revents & POLLOUT)) outputStream->stalled = 0;
        else {
            if (ancillaryFd > 0) close(ancillaryFd);   /* nobody will receive it */
            goto done;
        }
    }

    if (ancillaryFd > 0) {
        /* the descriptor goes with the first bytes; the socket has room (checked above or just used) */
        if (poll(&pfd, 1, 0) <= 0 || !(pfd.revents & POLLOUT)) {
            outputStream->stalled = 1;
            close(ancillaryFd);
            goto done;
        }
        int n = send_fds(outputStream->fd, &ancillaryFd, 1, (void*)ptr, left);
        if (n < 0) { ok = JNI_FALSE; goto done; }
        ptr += n;
        left -= n;
    }

    while (left > 0) {
        ssize_t n = send(outputStream->fd, ptr, left, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n > 0) {
            ptr += n;
            left -= n;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            if (left == outputStream->buffer.limit) {   /* nothing went out: the client is not reading */
                outputStream->stalled = 1;
                break;
            }
            /* the message is half sent: give the client a moment to catch up, then give up on it */
            pfd.revents = 0;
            if (poll(&pfd, 1, XOUTPUT_PARTIAL_WAIT_MS) > 0 && (pfd.revents & POLLOUT)) continue;
            outputStream->stalled = 1;
            break;
        }
        ok = JNI_FALSE;   /* the client is gone */
        break;
    }

done:
    outputStream->buffer.limit = outputStream->buffer.capacity;
    return ok;
}

JNIEXPORT jlong JNICALL
Java_com_orion_emu_xconnector_XOutputStream_nativeAllocate(JNIEnv *env, jobject obj, jint fd,
                                                          jint initialCapacity) {
    XOutputStream* outputStream = XOutputStream_allocate(fd, initialCapacity);
    return (jlong)outputStream;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_setAncillaryFd(JNIEnv *env, jclass obj, jlong nativePtr, jint ancillaryFd) {
    ((XOutputStream*)nativePtr)->ancillaryFd = ancillaryFd;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeByte(JNIEnv *env, jclass obj, jlong nativePtr, jbyte value) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    ensureSpaceIsAvailable(outputStream, 1);
    *(jbyte*)(outputStream->buffer.data + outputStream->buffer.position++) = value;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeShort(JNIEnv *env, jclass obj, jlong nativePtr, jshort value) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    ensureSpaceIsAvailable(outputStream, 2);
    *(jshort*)(outputStream->buffer.data + outputStream->buffer.position) = value;
    outputStream->buffer.position += 2;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeInt(JNIEnv *env, jclass obj, jlong nativePtr, jint value) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    ensureSpaceIsAvailable(outputStream, 4);
    *(jint*)(outputStream->buffer.data + outputStream->buffer.position) = value;
    outputStream->buffer.position += 4;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeLong(JNIEnv *env, jclass obj, jlong nativePtr, jlong value) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    ensureSpaceIsAvailable(outputStream, 8);
    *(jlong*)(outputStream->buffer.data + outputStream->buffer.position) = value;
    outputStream->buffer.position += 8;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writePad(JNIEnv *env, jclass obj, jlong nativePtr, jint length) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    ensureSpaceIsAvailable(outputStream, length);
    memset(outputStream->buffer.data + outputStream->buffer.position, 0, length);
    outputStream->buffer.position += length;
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeAt(JNIEnv *env, jclass obj,
                                                   jlong nativePtr, jint position, jbyteArray data) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    jbyte* dataPtr = (*env)->GetByteArrayElements(env, data, 0);
    jsize length = (*env)->GetArrayLength(env, data);
    memcpy(outputStream->buffer.data + position, dataPtr, length);
    (*env)->ReleaseByteArrayElements(env, data, dataPtr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_writeByteBuffer(JNIEnv *env, jclass obj,
                                                           jlong nativePtr, jobject data,
                                                           jint offset, jint length) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    void* dataAddr = (*env)->GetDirectBufferAddress(env, data);
    ensureSpaceIsAvailable(outputStream, length);
    memcpy(outputStream->buffer.data + outputStream->buffer.position, dataAddr + offset, length);
    outputStream->buffer.position += length;
}

JNIEXPORT jboolean JNICALL
Java_com_orion_emu_xconnector_XOutputStream_sendData(JNIEnv *env, jclass obj, jlong nativePtr) {
    return XOutputStream_send((XOutputStream*)nativePtr);
}

JNIEXPORT void JNICALL
Java_com_orion_emu_xconnector_XOutputStream_destroy(JNIEnv *env, jclass obj, jlong nativePtr) {
    XOutputStream_destroy((XOutputStream*)nativePtr);
}

JNIEXPORT jint JNICALL
Java_com_orion_emu_xconnector_XOutputStream_length(JNIEnv *env, jclass obj, jlong nativePtr) {
    XOutputStream* outputStream = (XOutputStream*)nativePtr;
    return outputStream->buffer.position;
}