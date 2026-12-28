#ifndef RECOMP_SHIM_STDDEF_H
#define RECOMP_SHIM_STDDEF_H

typedef unsigned long size_t;
typedef long          ptrdiff_t;

#ifndef NULL
#define NULL ((void*)0)
#endif

#ifndef offsetof
#define offsetof(type, member) ((size_t)&(((type*)0)->member))
#endif

#endif /* RECOMP_SHIM_STDDEF_H */
