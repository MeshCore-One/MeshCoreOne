#include <os/log.h>
#include <stdint.h>

os_log_t mc1_os_log_create(const char *subsystem, const char *category) {
    return os_log_create(subsystem, category);
}

void mc1_os_log_public(os_log_t log, uint8_t level, const char *msg) {
    os_log_with_type(log, (os_log_type_t)level, "%{public}s", msg);
}
