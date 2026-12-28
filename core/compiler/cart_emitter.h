#pragma once

#include "recompiler/codegen/c_emitter.h"
#include "cart_ir.h"
#include <functional>

namespace gbrecomp::codegen {

// A cart consumes chunks synchronously in link order. The CLI keeps using
// generate_output(), which returns the complete standalone project in memory.
using CartChunkWriter = std::function<void(const std::string& filename,
                                           const std::string& source,
                                           bool function_chunk)>;

GeneratedOutput generate_cart_output(const ir::Program& program,
                                     const uint8_t* rom_data,
                                     size_t rom_size,
                                     const GeneratorOptions& options,
                                     const CartChunkWriter& write_chunk,
                                     const ir::CartInstructions* input = nullptr);

} // namespace gbrecomp::codegen
