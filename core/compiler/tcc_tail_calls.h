#pragma once

#include <cstddef>
#include <string>
#include <string_view>

namespace recomp {

struct TccTailCallRewriteResult {
    std::string owned;
    bool modified = false;

    std::string_view view(std::string_view original) const noexcept {
        return modified ? std::string_view(owned) : original;
    }
};

inline std::string_view trim_tcc_tail_call_line(std::string_view sv) noexcept {
    while (!sv.empty() && (sv.front() == ' ' || sv.front() == '\t' || sv.front() == '\r')) {
        sv.remove_prefix(1);
    }
    while (!sv.empty() && (sv.back() == ' ' || sv.back() == '\t' || sv.back() == '\r')) {
        sv.remove_suffix(1);
    }
    return sv;
}

inline bool is_tcc_tail_call_line(std::string_view prev_raw,
                                  std::string_view curr_raw,
                                  std::string_view next_raw) noexcept {
    const std::string_view next = trim_tcc_tail_call_line(next_raw);
    if (next != "return;") {
        return false;
    }
    const std::string_view prev = trim_tcc_tail_call_line(prev_raw);
    if (prev != "if (ctx->single_step_mode) return;" &&
        prev != "/* fallthrough to function */") {
        return false;
    }
    const std::string_view curr = trim_tcc_tail_call_line(curr_raw);
    if (curr.size() < 6 || curr.substr(curr.size() - 6) != "(ctx);") {
        return false;
    }
    /* Never elide runtime helpers like gb_ret(ctx) / gbrt_* (none appear here,
     * but guard explicitly for defense-in-depth). */
    const bool is_bank_guarded =
        (curr.rfind("if (gb_resolve_rom_bank(ctx, ", 0) == 0);
    const bool is_runtime_helper =
        (curr.rfind("gbrt_", 0) == 0 ||
         curr == "gb_ret(ctx);");
    return is_bank_guarded || !is_runtime_helper;
}

/*
 * Single-pass streaming rewriter using O(1) auxiliary storage (only
 * previous/current/next string_view windows).
 *
 * When no line is dropped, returns `result.modified == false` with
 * `result.owned` empty so callers can write `src` directly via
 * `result.view(src)` with zero copies or allocations.
 *
 * When at least one line is dropped, populates `result.owned` by appending
 * contiguous unchanged spans in order and sets `result.modified = true`.
 */
inline TccTailCallRewriteResult rewrite_tcc_tail_calls_to_trampoline_view(std::string_view src) {
    TccTailCallRewriteResult result;

    size_t pos = 0;
    bool eof = false;
    auto next_line = [&](std::string_view& text, size_t& start, size_t& end_with_nl) -> bool {
        if (eof) {
            return false;
        }
        start = pos;
        const size_t nl = src.find('\n', pos);
        if (nl == std::string_view::npos) {
            text = src.substr(pos);
            end_with_nl = src.size();
            eof = true;
        } else {
            text = src.substr(pos, nl - pos);
            end_with_nl = nl + 1;
            pos = nl + 1;
        }
        return true;
    };

    std::string_view prev_text;
    size_t prev_start = 0, prev_end = 0;
    if (!next_line(prev_text, prev_start, prev_end)) {
        return result;
    }

    std::string_view curr_text;
    size_t curr_start = 0, curr_end = 0;
    if (!next_line(curr_text, curr_start, curr_end)) {
        return result;
    }

    std::string_view next_text;
    size_t next_start = 0, next_end = 0;
    size_t copy_from = 0;

    while (next_line(next_text, next_start, next_end)) {
        if (is_tcc_tail_call_line(prev_text, curr_text, next_text)) {
            if (!result.modified) {
                result.modified = true;
                result.owned.reserve(src.size());
            }
            if (curr_start > copy_from) {
                result.owned.append(src.data() + copy_from, curr_start - copy_from);
            }
            copy_from = curr_end;
        }
        prev_text = curr_text;
        curr_text = next_text;
        curr_start = next_start;
        curr_end = next_end;
    }

    if (result.modified) {
        if (copy_from < src.size()) {
            result.owned.append(src.data() + copy_from, src.size() - copy_from);
        }
    }
    return result;
}

inline std::string rewrite_tcc_tail_calls_to_trampoline(std::string_view src) {
    TccTailCallRewriteResult result = rewrite_tcc_tail_calls_to_trampoline_view(src);
    if (result.modified) {
        return std::move(result.owned);
    }
    return std::string(src);
}

} // namespace recomp
