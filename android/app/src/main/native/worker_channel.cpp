#include "worker_channel.h"
#include <cerrno>
#include <cstring>
#include <mutex>
#include <sys/socket.h>

namespace worker {
namespace {
constexpr int ReadFrame = 100;
struct Request {
    int32_t method, display, x, y, contact;
    char package[96];
};

bool transfer(int fd, void *data, size_t remaining, bool writing) {
    auto *p = static_cast<char *>(data);
    while (remaining) {
        ssize_t n = writing ? send(fd, p, remaining, MSG_NOSIGNAL) : recv(fd, p, remaining, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        remaining -= n;
        p += n;
    }
    return true;
}

int channel = -1;
uint8_t *mapping = nullptr;
bool held[Slots]{};
std::mutex gate;

int exchange(Request &request) {
    int32_t status = -1;
    if (!transfer(channel, &request, sizeof(request), true) ||
        !transfer(channel, &status, sizeof(status), false)) {
        shutdown(channel, SHUT_RDWR);
        return -1;
    }
    return status;
}

int handle(const Request &req, int display, uint8_t *pixels) {
    if (req.method == ReadFrame) {
        if (req.contact < 0 || req.contact >= static_cast<int>(Slots)) return -1;
        const FrameInfo frame = GetLockedPixels();
        if (!frame.data) return -1;
        const bool valid = frame.width == Width && frame.height == Height &&
                           frame.stride == Width * 3 && frame.length == Bytes;
        if (valid) memcpy(pixels + Bytes * req.contact, frame.data, Bytes);
        UnlockPixels(frame);
        return valid ? 0 : -1;
    }
    if (display <= 0 || req.display != display) return -1;
    MethodParam param{};
    param.display_id = display;
    switch (req.method) {
        case TOUCH_DOWN: case TOUCH_MOVE: case TOUCH_UP:
            param.args.touch = {{req.x, req.y}, req.contact};
            break;
        case KEY_DOWN: case KEY_UP:
            param.args.key = {req.x};
            break;
        case START_GAME:
            if (!memchr(req.package, 0, sizeof(req.package))) return -1;
            param.args.start_game = {req.package, req.x};
            break;
        default: return -1;
    }
    param.method = static_cast<MethodType>(req.method);
    return DispatchInputMessage(param);
}
}

bool enabled() { return channel >= 0; }

bool attach(int socket, void *pixels) {
    if (enabled() || socket < 0 || !pixels) return false;
    mapping = static_cast<uint8_t *>(pixels);
    channel = socket;
    return true;
}

FrameInfo capture() {
    std::lock_guard<std::mutex> lock(gate);
    for (int i = 0; i < static_cast<int>(Slots); ++i) {
        if (held[i]) continue;
        Request request{ReadFrame, 0, 0, 0, i, {}};
        if (exchange(request)) return {};
        held[i] = true;
        return {Width, Height, Width * 3, Bytes, mapping + Bytes * i, &held[i]};
    }
    return {};
}

int release(FrameInfo frame) {
    std::lock_guard<std::mutex> lock(gate);
    for (auto &slot : held) {
        if (frame.frame_ref == &slot && slot) {
            slot = false;
            return 0;
        }
    }
    return -1;
}

int input(const MethodParam &param) {
    Request req{};
    req.method = param.method;
    req.display = param.display_id;
    switch (param.method) {
        case TOUCH_DOWN: case TOUCH_MOVE: case TOUCH_UP:
            req.x = param.args.touch.p.x;
            req.y = param.args.touch.p.y;
            req.contact = param.args.touch.contact;
            break;
        case KEY_DOWN: case KEY_UP:
            req.x = param.args.key.key_code;
            break;
        case START_GAME: {
            const char *name = param.args.start_game.package_name;
            if (!name || strnlen(name, sizeof(req.package)) >= sizeof(req.package)) return -1;
            strcpy(req.package, name);
            req.x = param.args.start_game.force_stop;
            break;
        }
        default: return 0;
    }
    std::lock_guard<std::mutex> lock(gate);
    return exchange(req);
}

void serve(int socket, int display, void *pixels) {
    Request request{};
    while (transfer(socket, &request, sizeof(request), false)) {
        int32_t result = handle(request, display, static_cast<uint8_t *>(pixels));
        if (!transfer(socket, &result, sizeof(result), true)) break;
    }
}
}
