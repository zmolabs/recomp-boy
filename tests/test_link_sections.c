#include "libtcc.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "Failed at line %d: %s\n", __LINE__, #expr); return 1; \
} } while (0)

static unsigned long largest_request;

static void *track_allocations(void *ptr, unsigned long size) {
    if (!size) {
        free(ptr);
        return NULL;
    }
    if (size > largest_request) largest_request = size;
    void *result = realloc(ptr, size);
    if (!result) abort();
    return result;
}

static int link_sections(const char *path) {
    TCCState *state = tcc_new();
    CHECK(state);
    tcc_set_options(state, "-nostdlib -fPIC -Wl,-z,noexecstack");
    CHECK(tcc_set_output_type(state, TCC_OUTPUT_DLL) == 0);

    // Start on the heap, cross 1 MiB and grow several more times. Pointers
    // to the initial and final bytes exercise relocation after each move.
    for (int i = 0; i < 12; ++i) {
        char source[256];
        snprintf(source, sizeof(source),
                 "unsigned char block%d[400000] = {%d};"
                 "unsigned char *ends%d[] = {block%d, block%d + 399999};",
                 i, i + 1, i, i, i);
        CHECK(tcc_compile_string(state, source) == 0);
    }
    CHECK(tcc_output_file(state, path) == 0);
    tcc_delete(state);

    void *handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) fprintf(stderr, "%s\n", dlerror());
    CHECK(handle);
    for (int i = 0; i < 12; ++i) {
        char name[32];
        snprintf(name, sizeof(name), "ends%d", i);
        unsigned char **ends = dlsym(handle, name);
        CHECK(ends && ends[1] == ends[0] + 399999);
        CHECK(*ends[0] == i + 1 && *ends[1] == 0);
    }
    CHECK(dlclose(handle) == 0);
    CHECK(remove(path) == 0);
    return 0;
}

int main(void) {
    CHECK(link_sections("./mapped_sections.so") == 0);
    tcc_set_realloc(track_allocations);
    CHECK(link_sections("./custom_sections.so") == 0);
    tcc_set_realloc(NULL);
    CHECK(largest_request >= 12 * 400000);
    return 0;
}
