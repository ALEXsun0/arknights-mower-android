#include "worker_channel.h"
#include <cassert>
#include <sys/socket.h>
#include <cstdlib>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

// Use an unlinked file in place of Android ashmem. The FD transfer and mappings are real.
static int ASharedMemory_create(const char *, size_t size) {
    char file[] = "/tmp/mower-worker-XXXXXX";
    int fd = mkstemp(file);
    assert(fd >= 0 && unlink(file) == 0 && ftruncate(fd, size) == 0);
    return fd;
}
static int ASharedMemory_setProt(int, int prot) { return prot == PROT_READ ? 0 : -1; }
static size_t ASharedMemory_getSize(int fd) {
    struct stat info{};
    assert(fstat(fd, &info) == 0);
    return info.st_size;
}
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0
#endif
#ifndef TEMP_FAILURE_RETRY
#define TEMP_FAILURE_RETRY(call) (call)
#endif
#include "worker_android.cpp"

static uint8_t image[worker::Bytes]{};
static int acquired, released, inputs;

FrameInfo GetLockedPixels() {
    image[0] = ++acquired;
    return {worker::Width, worker::Height, worker::Width * 3, worker::Bytes, image, image};
}
int UnlockPixels(FrameInfo frame) {
    assert(frame.frame_ref == image);
    ++released;
    return 0;
}
int DispatchInputMessage(MethodParam p) {
    assert(p.method == TOUCH_DOWN && p.display_id == 7);
    assert(p.args.touch.p.x == 23 && p.args.touch.p.y == 44 && p.args.touch.contact == 2);
    ++inputs;
    return 0;
}

int main() {
    int sockets[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    alarm(10);
    const pid_t pid = fork();
    assert(pid >= 0);
    if (pid != 0) {
        close(sockets[1]);
        serveMaaWorker(nullptr, nullptr, sockets[0], 7);
        close(sockets[0]);
        int status = 0;
        assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
        assert(acquired == 4 && released == 4 && inputs == 1);
        return 0;
    }
    close(sockets[0]);
    assert(attachMaaWorker(nullptr, nullptr, sockets[1]));
    auto a = worker::capture(), b = worker::capture(), c = worker::capture();
    assert(!worker::capture().data);
    assert(*static_cast<uint8_t *>(a.data) == 1 && *static_cast<uint8_t *>(c.data) == 3);
    assert(worker::release(b) == 0 && worker::release(b) == -1);
    auto d = worker::capture();
    assert(b.data == d.data && *static_cast<uint8_t *>(d.data) == 4);
    assert(!worker::release(a) && !worker::release(d) && !worker::release(c));
    MethodParam p{};
    p.method = TOUCH_DOWN;
    p.args.touch = {{23, 44}, 2};
    assert(worker::input(p) == -1);
    p.display_id = 7;
    assert(worker::input(p) == 0);
    shutdown(sockets[1], SHUT_RDWR);
    assert(!worker::capture().data && worker::input(p) == -1);
    close(sockets[1]);
    _exit(0);
}
