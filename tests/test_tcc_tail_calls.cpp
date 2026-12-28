#include "../core/compiler/tcc_tail_calls.h"

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <iostream>
#include <new>
#include <string>
#include <string_view>
#include <vector>

namespace {

std::atomic<bool> g_track_allocs{false};
std::atomic<size_t> g_alloc_count{0};
std::atomic<size_t> g_alloc_bytes{0};

void reset_alloc_tracker(bool enable) noexcept {
    g_alloc_count.store(0, std::memory_order_relaxed);
    g_alloc_bytes.store(0, std::memory_order_relaxed);
    g_track_allocs.store(enable, std::memory_order_relaxed);
}

// Non-strippable check macro (Release builds define -DNDEBUG).
#define CHECK(expr)                                                                         \
    do {                                                                                    \
        if (!(expr)) {                                                                      \
            std::cerr << "CHECK failed at line " << __LINE__ << ": " #expr "\n";           \
            return 1;                                                                       \
        }                                                                                   \
    } while (0)

// Exact original std::vector<std::string_view> implementation preserved as test-only oracle.
std::string oracle_rewrite_tcc_tail_calls_to_trampoline(const std::string& src) {
    auto trim = [](std::string_view sv) -> std::string_view {
        while (!sv.empty() && (sv.front() == ' ' || sv.front() == '\t' || sv.front() == '\r')) {
            sv.remove_prefix(1);
        }
        while (!sv.empty() && (sv.back() == ' ' || sv.back() == '\t' || sv.back() == '\r')) {
            sv.remove_suffix(1);
        }
        return sv;
    };

    std::vector<std::string_view> lines;
    lines.reserve(src.size() / 32u + 16u);
    size_t pos = 0;
    while (pos <= src.size()) {
        size_t nl = src.find('\n', pos);
        if (nl == std::string::npos) {
            lines.emplace_back(src.data() + pos, src.size() - pos);
            break;
        }
        lines.emplace_back(src.data() + pos, nl - pos);
        pos = nl + 1;
    }

    std::string out;
    out.reserve(src.size());
    for (size_t i = 0; i < lines.size(); ++i) {
        bool drop_tail_call = false;
        if (i > 0 && i + 1 < lines.size()) {
            const std::string_view prev = trim(lines[i - 1]);
            const std::string_view curr = trim(lines[i]);
            const std::string_view next = trim(lines[i + 1]);
            if (next == "return;" &&
                (prev == "if (ctx->single_step_mode) return;" ||
                 prev == "/* fallthrough to function */") &&
                curr.size() >= 6 &&
                curr.substr(curr.size() - 6) == "(ctx);") {
                const bool is_bank_guarded =
                    (curr.rfind("if (gb_resolve_rom_bank(ctx, ", 0) == 0);
                const bool is_runtime_helper =
                    (curr.rfind("gbrt_", 0) == 0 ||
                     curr == "gb_ret(ctx);");
                if (is_bank_guarded || !is_runtime_helper) {
                    drop_tail_call = true;
                }
            }
        }
        if (!drop_tail_call) {
            out.append(lines[i].data(), lines[i].size());
            if (i + 1 < lines.size()) {
                out.push_back('\n');
            }
        }
    }
    return out;
}

int verify_case(const char* name,
                const std::string& input,
                bool expect_modified,
                bool check_zero_alloc_on_nomatch = true) {
    const std::string expected = oracle_rewrite_tcc_tail_calls_to_trampoline(input);

    if (!expect_modified && check_zero_alloc_on_nomatch) {
        reset_alloc_tracker(true);
    }
    const auto rewritten = recomp::rewrite_tcc_tail_calls_to_trampoline_view(input);
    const std::string_view actual_view = rewritten.view(input);
    const size_t allocs = g_alloc_count.load(std::memory_order_relaxed);
    reset_alloc_tracker(false);

    if (rewritten.modified != expect_modified) {
        std::cerr << "Case '" << name << "': modified=" << rewritten.modified
                  << " expected=" << expect_modified << "\n";
        return 1;
    }
    if (!expect_modified) {
        if (!rewritten.owned.empty()) {
            std::cerr << "Case '" << name << "': owned buffer unexpectedly populated\n";
            return 1;
        }
        if (actual_view.data() != input.data() || actual_view.size() != input.size()) {
            std::cerr << "Case '" << name << "': view did not alias original input\n";
            return 1;
        }
        if (check_zero_alloc_on_nomatch && allocs != 0) {
            std::cerr << "Case '" << name << "': no-match path allocated " << allocs << " time(s)\n";
            return 1;
        }
    }
    if (actual_view != expected) {
        std::cerr << "Case '" << name << "': output mismatch (actual len=" << actual_view.size()
                  << ", expected len=" << expected.size() << ")\n";
        return 1;
    }

    const std::string actual_owned = recomp::rewrite_tcc_tail_calls_to_trampoline(input);
    if (actual_owned != expected) {
        std::cerr << "Case '" << name << "': owning wrapper mismatch\n";
        return 1;
    }
    return 0;
}

} // namespace

void* operator new(std::size_t size) {
    if (g_track_allocs.load(std::memory_order_relaxed)) {
        g_alloc_count.fetch_add(1, std::memory_order_relaxed);
        g_alloc_bytes.fetch_add(size, std::memory_order_relaxed);
    }
    void* p = std::malloc(size == 0 ? 1 : size);
    if (!p) throw std::bad_alloc();
    return p;
}

void operator delete(void* ptr) noexcept {
    std::free(ptr);
}

void operator delete(void* ptr, std::size_t) noexcept {
    std::free(ptr);
}

int main() {
    // Empty, single-line, and two-line inputs.
    CHECK(verify_case("empty", "", false) == 0);
    CHECK(verify_case("single_newline", "\n", false) == 0);
    CHECK(verify_case("double_newline", "\n\n", false) == 0);
    CHECK(verify_case("single_line_no_nl", "return;", false) == 0);
    CHECK(verify_case("single_line_with_nl", "return;\n", false) == 0);
    CHECK(verify_case("single_line_ctx_call", "    func_0100(ctx);", false) == 0);
    CHECK(verify_case("two_lines_no_nl",
                      "if (ctx->single_step_mode) return;\nfunc_0100(ctx);", false) == 0);
    CHECK(verify_case("two_lines_with_nl",
                      "if (ctx->single_step_mode) return;\nfunc_0100(ctx);\n", false) == 0);

    // Trailing newline variants.
    CHECK(verify_case("match_no_trailing_nl",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx);\n"
                      "    return;",
                      true) == 0);
    CHECK(verify_case("match_single_trailing_nl",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx);\n"
                      "    return;\n",
                      true) == 0);
    CHECK(verify_case("match_multiple_trailing_nl",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx);\n"
                      "    return;\n\n\n",
                      true) == 0);

    // Both allowed preceding lines.
    CHECK(verify_case("fallthrough_prev",
                      "    /* fallthrough to function */\n"
                      "    func_0200(ctx);\n"
                      "    return;\n",
                      true) == 0);

    // CRLF, tabs, and mixed indentation.
    CHECK(verify_case("crlf_match",
                      "\t  if (ctx->single_step_mode) return;  \r\n"
                      "\t\tfunc_4000(ctx);\t \r\n"
                      "   \treturn;\r\n",
                      true) == 0);
    CHECK(verify_case("mixed_lf_crlf_fallthrough",
                      "  \t/* fallthrough to function */\t\r\n"
                      "    func_4001(ctx);\n"
                      "\treturn;\r\n"
                      "}\n",
                      true) == 0);

    // Bank guards (normal and guarding helper-like suffix).
    CHECK(verify_case("bank_guarded_target",
                      "    if (ctx->single_step_mode) return;\n"
                      "    if (gb_resolve_rom_bank(ctx, 0x4000) == 2) func_bank2_4000(ctx);\n"
                      "    return;\n",
                      true) == 0);
    CHECK(verify_case("bank_guarded_gbrt_suffix_matches_oracle",
                      "    if (ctx->single_step_mode) return;\n"
                      "    if (gb_resolve_rom_bank(ctx, 0x4000) == 2) gbrt_trampoline(ctx);\n"
                      "    return;\n",
                      true) == 0);

    // Runtime helpers must NOT be elided when unguarded.
    CHECK(verify_case("unguarded_gb_ret",
                      "    if (ctx->single_step_mode) return;\n"
                      "    gb_ret(ctx);\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("unguarded_gbrt_helper",
                      "    if (ctx->single_step_mode) return;\n"
                      "    gbrt_step(ctx);\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("unguarded_gbrt_fallthrough",
                      "    /* fallthrough to function */\n"
                      "    gbrt_dispatch_helper(ctx);\n"
                      "    return;\n",
                      false) == 0);

    // Adjacent candidates and interleaved non-matches.
    CHECK(verify_case("adjacent_candidates",
                      "void f(GBContext* ctx) {\n"
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_a(ctx);\n"
                      "    return;\n"
                      "    /* fallthrough to function */\n"
                      "    func_b(ctx);\n"
                      "    return;\n"
                      "    if (ctx->single_step_mode) return;\n"
                      "    if (gb_resolve_rom_bank(ctx, 0x4000) == 3) func_c(ctx);\n"
                      "    return;\n"
                      "}\n",
                      true) == 0);

    // Invalid neighbors and near-misses.
    CHECK(verify_case("wrong_prev_line",
                      "    ctx->pc = 0x1234;\n"
                      "    func_0150(ctx);\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("missing_return",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx);\n"
                      "    ctx->pc = 0x1235;\n",
                      false) == 0);
    CHECK(verify_case("extra_text_on_return",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx);\n"
                      "    return; /* comment */\n",
                      false) == 0);
    CHECK(verify_case("extra_text_on_curr",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(ctx); /* comment */\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("wrong_arg_name",
                      "    if (ctx->single_step_mode) return;\n"
                      "    func_0150(c);\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("exact_len_6_suffix",
                      "    if (ctx->single_step_mode) return;\n"
                      "    (ctx);\n"
                      "    return;\n",
                      true) == 0);
    CHECK(verify_case("shorter_than_6",
                      "    if (ctx->single_step_mode) return;\n"
                      "    a(c);\n"
                      "    return;\n",
                      false) == 0);
    CHECK(verify_case("match_with_unmatched_around",
                      "static void helper(GBContext* ctx) {\n"
                      "    gb_ret(ctx);\n"
                      "}\n"
                      "void entry(GBContext* ctx) {\n"
                      "    if (ctx->single_step_mode) return;\n"
                      "    gb_ret(ctx);\n"
                      "    return;\n"
                      "    /* fallthrough to function */\n"
                      "    func_next(ctx);\n"
                      "    return;\n"
                      "    return;\n"
                      "}\n",
                      true) == 0);

    // Large repeated chunks (~4 MiB each) with and without matches.
    const std::string filler =
        "    ctx->a = (uint8_t)(ctx->a + 1u);\n"
        "    ctx->pc = 0x4123u;\n"
        "    gb_write8(ctx, 0xC000u, ctx->a);\n";
    const std::string match_block =
        "    if (ctx->single_step_mode) return;\n"
        "    func_bank1_4123(ctx);\n"
        "    return;\n";
    const std::string guard_block =
        "    /* fallthrough to function */\n"
        "    if (gb_resolve_rom_bank(ctx, 0x4000) == 1) func_bank1_4000(ctx);\n"
        "    return;\n";

    std::string large_nomatch;
    large_nomatch.reserve(4u * 1024u * 1024u + 1024u);
    while (large_nomatch.size() < 4u * 1024u * 1024u) {
        large_nomatch.append(filler);
    }
    CHECK(verify_case("large_nomatch_4mb", large_nomatch, false) == 0);

    std::string large_mixed;
    large_mixed.reserve(4u * 1024u * 1024u + 1024u);
    size_t iter = 0;
    while (large_mixed.size() < 4u * 1024u * 1024u) {
        large_mixed.append(filler);
        if ((iter & 7u) == 0u) {
            large_mixed.append(match_block);
        } else if ((iter & 15u) == 3u) {
            large_mixed.append(guard_block);
        }
        ++iter;
    }
    CHECK(verify_case("large_mixed_4mb", large_mixed, true) == 0);

    // Bounded auxiliary storage check: only one output allocation (reserve(src.size()))
    // regardless of line count.
    {
        reset_alloc_tracker(true);
        const auto rewritten = recomp::rewrite_tcc_tail_calls_to_trampoline_view(large_mixed);
        const size_t allocs = g_alloc_count.load(std::memory_order_relaxed);
        const size_t bytes = g_alloc_bytes.load(std::memory_order_relaxed);
        reset_alloc_tracker(false);

        CHECK(rewritten.modified);
        CHECK(allocs == 1u);
        CHECK(bytes <= large_mixed.size() + 64u);
    }

    std::cout << "All tcc_tail_calls checks passed.\n";
    return 0;
}
