#include "worker_channel.h"
#include <android/sharedmem.h>
#include <cerrno>
#include <cstring>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

namespace {
int exchangeMemory(int socket, int fd) {
    char marker = 'M';
    iovec buffer{&marker, 1};
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))]{};
    msghdr msg{};
    msg.msg_iov = &buffer;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);
    if (fd >= 0) {
        auto *c = CMSG_FIRSTHDR(&msg);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &fd, sizeof(fd));
        return TEMP_FAILURE_RETRY(sendmsg(socket, &msg, MSG_NOSIGNAL)) == 1 ? fd : -1;
    }
    if (TEMP_FAILURE_RETRY(recvmsg(socket, &msg, MSG_CMSG_CLOEXEC)) != 1 || marker != 'M') return -1;
    auto *c = CMSG_FIRSTHDR(&msg);
    if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS ||
        c->cmsg_len != CMSG_LEN(sizeof(int)) || msg.msg_flags & MSG_CTRUNC) return -1;
    memcpy(&fd, CMSG_DATA(c), sizeof(fd));
    return fd;
}
}

// The host owns the writable mapping. The worker only needs a read-only view.
void serveMaaWorker(JNIEnv *, jclass, jint socket, jint display) {
    int fd = ASharedMemory_create("mower-bgr", worker::MappingSize);
    if (fd < 0) return;
    void *pixels = mmap(nullptr, worker::MappingSize, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    const bool ready = pixels != MAP_FAILED && ASharedMemory_setProt(fd, PROT_READ) == 0 &&
                       exchangeMemory(socket, fd) >= 0;
    close(fd);
    if (ready) worker::serve(socket, display, pixels);
    if (pixels != MAP_FAILED) munmap(pixels, worker::MappingSize);
}

jboolean attachMaaWorker(JNIEnv *, jclass, jint socket) {
    int fd = exchangeMemory(socket, -1);
    if (fd < 0) return JNI_FALSE;
    void *pixels = ASharedMemory_getSize(fd) >= worker::MappingSize ?
        mmap(nullptr, worker::MappingSize, PROT_READ, MAP_SHARED, fd, 0) : MAP_FAILED;
    close(fd);
    if (pixels == MAP_FAILED) return JNI_FALSE;
    int copy = dup(socket);
    // Both live for the lifetime of this worker process only.
    if (worker::attach(copy, pixels)) return JNI_TRUE;
    if (copy >= 0) close(copy);
    munmap(pixels, worker::MappingSize);
    return JNI_FALSE;
}
