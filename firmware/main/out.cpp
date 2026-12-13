#include "out.h"

#include <stdarg.h>
#include <stdio.h>

#include "esp_timer.h"

void outLine(const char *s) {
    fputs(s, stdout);
    fputc('\n', stdout);
    fflush(stdout);
}

uint32_t millis(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

size_t jsonStr(char *buf, size_t len, size_t cap, const char *s) {
    if (len + 3 > cap) return len;
    buf[len++] = '"';
    for (; *s && len + 8 < cap; s++) {
        unsigned char c = *s;
        if (c == '"' || c == '\\') {
            buf[len++] = '\\';
            buf[len++] = c;
        } else if (c < 0x20 || c >= 0x7F) {
            len += snprintf(buf + len, cap - len, "\\u%04x", c);
        } else {
            buf[len++] = c;
        }
    }
    buf[len++] = '"';
    buf[len] = 0;
    return len;
}

void outLog(const char *fmt, ...) {
    char msg[192];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    char line[256];
    size_t n = snprintf(line, sizeof line, "{\"t\":\"log\",\"msg\":");
    n = jsonStr(line, n, sizeof line - 2, msg);
    line[n++] = '}';
    line[n] = 0;
    outLine(line);
}

void toHex(char *out, const uint8_t *d, size_t n) {
    static const char hx[] = "0123456789abcdef";
    for (size_t i = 0; i < n; i++) {
        out[2 * i] = hx[d[i] >> 4];
        out[2 * i + 1] = hx[d[i] & 15];
    }
    out[2 * n] = 0;
}
