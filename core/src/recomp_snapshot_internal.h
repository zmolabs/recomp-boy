#pragma once

#include "recomp_snapshot.h"

/* Only rewind may supply the loader-verified identity of an immutable ROM. */
RecompSnapshotStatus recomp_snapshot_capture_with_digest(
    const GBContext* ctx,
    const uint8_t verified_sha256[32],
    uint8_t** out_buf,
    size_t* out_size,
    char* err_buf,
    size_t err_buf_size);
