#ifndef RECOMP_SHIM_STDLIB_H
#define RECOMP_SHIM_STDLIB_H

#include <stddef.h>

static inline void exit(int code) {
    (void)code;
}

static inline void abort(void) {
}

#endif /* RECOMP_SHIM_STDLIB_H */
