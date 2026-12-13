// Output helpers: everything the firmware says goes out on the USB serial
// port as one JSON object per line (see PROTOCOL.md).
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// {"t":"log","msg":"..."}
void outLog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));

// Append a JSON-escaped, quoted string to buf (bounded by cap). Returns new length.
size_t jsonStr(char *buf, size_t len, size_t cap, const char *s);

// Format bytes as lowercase hex into out (needs 2*n+1 bytes).
void toHex(char *out, const uint8_t *d, size_t n);

// Write a complete line (adds '\n').
void outLine(const char *s);

// Milliseconds since boot.
uint32_t millis(void);

#ifdef __cplusplus
}
#endif
