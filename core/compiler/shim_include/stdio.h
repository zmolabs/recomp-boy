#ifndef RECOMP_SHIM_STDIO_H
#define RECOMP_SHIM_STDIO_H

#include <stddef.h>

typedef struct RecompShimFile FILE;
#define stderr ((FILE*)0)
#define stdout ((FILE*)0)

static inline int fprintf(FILE* stream, const char* fmt, ...) {
    (void)stream;
    (void)fmt;
    return 0;
}

static inline int printf(const char* fmt, ...) {
    (void)fmt;
    return 0;
}

#endif /* RECOMP_SHIM_STDIO_H */
