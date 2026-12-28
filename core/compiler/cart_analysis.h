#pragma once

#include "recompiler/analyzer.h"

namespace gbrecomp {

// Consumed by extract_code_ranges and build_cart_graph. Unlike analyze(), this
// does not retain an instruction lookup map or standalone project diagnostics.
AnalysisResult analyze_cart(const ROM& rom, const AnalyzerOptions& options);

} // namespace gbrecomp
