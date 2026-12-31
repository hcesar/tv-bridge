/* LD_PRELOAD for a desktop adbd: its libcutils stubs this out, and without it
 * there is no socket on which to ask "Allow debugging?". */
#include <stdlib.h>

int android_get_control_socket(const char *name) {
    const char *fd = getenv("ANDROID_SOCKET_adbd");
    (void) name;
    return fd ? atoi(fd) : -1;
}
