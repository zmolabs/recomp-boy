#include "recomp_compiler.h"

#include "recomp_cart_abi.h"
#include "recomp_gbrt_bridge.h"

#include "../compiler/cart_analysis.h"
#include "../compiler/cart_emitter.h"
#include "../compiler/cart_ir.h"
#include "../compiler/tcc_tail_calls.h"
#include "recompiler/rom.h"

#include "libtcc.h"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>
#if defined(__ANDROID__) || defined(__GLIBC__)
#include <malloc.h>
#endif

namespace fs = std::filesystem;

namespace {

std::mutex g_tcc_mutex;

void release_allocator_memory() {
#if defined(__ANDROID__) && __ANDROID_API__ >= 26
#if defined(M_PURGE_ALL)
    if (mallopt(M_PURGE_ALL, 0) == 1) {
        return;
    }
#endif
#if defined(M_PURGE)
    (void)mallopt(M_PURGE, 0);
#endif
#elif defined(__GLIBC__)
    (void)malloc_trim(0);
#endif
}

void set_error(RecompCompileResult* res, const std::string& msg) {
    if (!res) return;
    std::snprintf(res->error_message, sizeof(res->error_message), "%s", msg.c_str());
}

void report_progress(const RecompCompileOptions* opts,
                     RecompCompileStage stage,
                     int done,
                     int total,
                     const char* msg) {
    if (opts && opts->progress_cb) {
        opts->progress_cb(stage, done, total, msg, opts->progress_user_data);
    }
}

std::string sanitize_slug(const std::string& raw, size_t max_len) {
    std::string out;
    out.reserve(raw.size());
    bool prev_underscore = false;
    for (unsigned char c : raw) {
        if (std::isalnum(c)) {
            out.push_back(static_cast<char>(std::tolower(c)));
            prev_underscore = false;
        } else if (c == '-' || c == '_') {
            out.push_back(static_cast<char>(c));
            prev_underscore = (c == '_');
        } else if (!prev_underscore && !out.empty()) {
            out.push_back('_');
            prev_underscore = true;
        }
    }
    while (!out.empty() && (out.back() == '_' || out.back() == '-')) {
        out.pop_back();
    }
    if (out.empty()) {
        out = "cart";
    }
    if (out.size() > max_len) {
        out.resize(max_len);
    }
    return out;
}

std::string sanitize_c_ident(const std::string& raw) {
    std::string out = "cart_";
    for (unsigned char c : raw) {
        if (std::isalnum(c)) {
            out.push_back(static_cast<char>(std::tolower(c)));
        } else {
            out.push_back('_');
        }
    }
    if (out.size() > 36) {
        out.resize(36);
    }
    return out;
}

std::string c_string_literal(const std::string& s, size_t max_bytes) {
    std::string out = "\"";
    size_t count = 0;
    for (unsigned char c : s) {
        if (count + 1 >= max_bytes) break;
        if (c == '\\' || c == '"') {
            out.push_back('\\');
            out.push_back(static_cast<char>(c));
        } else if (c >= 0x20 && c <= 0x7E) {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back(' ');
        }
        ++count;
    }
    out.push_back('"');
    return out;
}

std::string hex_prefix(const uint8_t sha[32], size_t bytes_count) {
    static const char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(bytes_count * 2);
    for (size_t i = 0; i < bytes_count && i < 32; ++i) {
        out.push_back(kHex[(sha[i] >> 4) & 0xF]);
        out.push_back(kHex[sha[i] & 0xF]);
    }
    return out;
}

bool is_battery_mbc(uint8_t mbc) {
    switch (mbc) {
        case 0x03: case 0x06: case 0x09: case 0x0D:
        case 0x0F: case 0x10: case 0x13: case 0x1B:
        case 0x1E: case 0x22: case 0xFE: case 0xFF:
            return true;
        default:
            return false;
    }
}

bool is_rtc_mbc(uint8_t mbc) {
    return mbc == 0x0F || mbc == 0x10 || mbc == 0xFE;
}

std::string parse_rom_title(const uint8_t* rom, size_t rom_size) {
    if (rom_size < 0x150) return "UNTITLED";
    uint8_t cgb = rom[0x0143];
    size_t title_end = (cgb == 0x80 || cgb == 0xC0) ? 0x013F : 0x0144;
    std::string title;
    for (size_t i = 0x0134; i < title_end && rom[i] != 0; ++i) {
        unsigned char b = rom[i];
        if (b >= 0x20 && b <= 0x7E) {
            title.push_back(static_cast<char>(b));
        } else {
            title.push_back(' ');
        }
    }
    while (!title.empty() && title.back() == ' ') title.pop_back();
    while (!title.empty() && title.front() == ' ') title.erase(title.begin());
    return title.empty() ? "UNTITLED" : title;
}

bool write_file_atomic(const fs::path& dst,
                       const uint8_t* data,
                       size_t len,
                       mode_t final_mode,
                       std::string& err) {
    std::error_code ec;
    if (dst.has_parent_path()) {
        fs::create_directories(dst.parent_path(), ec);
    }
    fs::path tmp = dst;
    tmp += ".tmp";

    int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) {
        err = "Failed to open '" + tmp.string() + "': " + std::strerror(errno);
        return false;
    }
    size_t offset = 0;
    while (offset < len) {
        ssize_t w = ::write(fd, data + offset, len - offset);
        if (w <= 0) {
            if (w < 0 && errno == EINTR) continue;
            err = "Write failed for '" + tmp.string() + "': " + std::strerror(errno);
            ::close(fd);
            ::unlink(tmp.c_str());
            return false;
        }
        offset += static_cast<size_t>(w);
    }
    if (::fsync(fd) != 0) {
        err = "fsync failed for '" + tmp.string() + "': " + std::strerror(errno);
        ::close(fd);
        ::unlink(tmp.c_str());
        return false;
    }
    ::close(fd);

    if (::chmod(tmp.c_str(), final_mode) != 0) {
        err = "chmod failed for '" + tmp.string() + "': " + std::strerror(errno);
        ::unlink(tmp.c_str());
        return false;
    }
    if (::rename(tmp.c_str(), dst.c_str()) != 0) {
        err = "Atomic rename failed for '" + dst.string() + "': " + std::strerror(errno);
        ::unlink(tmp.c_str());
        return false;
    }
    return true;
}

bool finalize_existing_file_atomic(const fs::path& tmp_path,
                                   const fs::path& dst_path,
                                   mode_t final_mode,
                                   std::string& err) {
    int fd = ::open(tmp_path.c_str(), O_RDONLY);
    if (fd < 0) {
        err = "Compiler did not produce output file '" + tmp_path.string() + "'";
        return false;
    }
    (void)::fsync(fd);
    ::close(fd);

    if (::chmod(tmp_path.c_str(), final_mode) != 0) {
        err = "chmod failed on compiled module: " + std::string(std::strerror(errno));
        ::unlink(tmp_path.c_str());
        return false;
    }
    if (::rename(tmp_path.c_str(), dst_path.c_str()) != 0) {
        err = "Atomic rename failed on compiled module: " + std::string(std::strerror(errno));
        ::unlink(tmp_path.c_str());
        return false;
    }
    return true;
}

bool write_text_file(const fs::path& path, std::string_view content, std::string& err) {
    std::ofstream ofs(path, std::ios::binary | std::ios::trunc);
    if (!ofs) {
        err = "Failed to write '" + path.string() + "'";
        return false;
    }
    ofs.write(content.data(), static_cast<std::streamsize>(content.size()));
    if (!ofs.good()) {
        err = "I/O error writing '" + path.string() + "'";
        return false;
    }
    return true;
}

/*
 * libtcc (-O0) does not perform sibling tail-call optimization.
 * gbrecomp emits cross-function JP/CALL/RST/fallthrough transitions as:
 *   if (ctx->single_step_mode) return;   (or: fallthrough-to-function marker)
 *   [if (gb_resolve_rom_bank(ctx, 0xXXXX) == B) ]target_func(ctx);
 *   return;
 * When a game loops across function boundaries (e.g., HBlank/VBlank wait loops
 * inside large shared bodies), unoptimized recursion overflows Android's 1 MiB
 * thread stack. Because ctx->pc is already updated prior to the call and
 * gb_dispatch() is a while-loop trampoline, eliding the direct tail call hands
 * control directly back to gb_dispatch() with guaranteed O(1) C stack depth.
 * Implemented in core/compiler/tcc_tail_calls.h as a single-pass O(1)-aux
 * streaming scanner with zero-copy pass-through when no line is elided.
 */

std::vector<uint16_t> find_oam_dma_overlay_destinations(
    const std::vector<uint8_t>& data,
    uint16_t source_addr,
    uint16_t overlay_size) {
    std::vector<uint16_t> destinations;
    if (data.size() < 7) {
        return destinations;
    }
    for (size_t i = 0; i + 7 <= data.size(); ++i) {
        if (data[i] != 0x0E || data[i + 2] != 0x06 || data[i + 4] != 0x21) {
            continue;
        }
        const uint8_t count = data[i + 3];
        const uint16_t copied_source =
            static_cast<uint16_t>(data[i + 5] | (static_cast<uint16_t>(data[i + 6]) << 8));
        if (count != overlay_size || copied_source != source_addr) {
            continue;
        }
        destinations.push_back(static_cast<uint16_t>(0xFF00u | data[i + 1]));
    }
    std::sort(destinations.begin(), destinations.end());
    destinations.erase(std::unique(destinations.begin(), destinations.end()), destinations.end());
    return destinations;
}

std::vector<gbrecomp::AnalyzerOptions::RamOverlay> detect_oam_dma_overlays(const gbrecomp::ROM& rom) {
    const std::vector<uint8_t>& data = rom.bytes();
    const std::vector<uint8_t> wait_pattern = {0xE0, 0x46, 0x3E, 0x28, 0x3D, 0x20, 0xFD, 0xC9};
    std::vector<gbrecomp::AnalyzerOptions::RamOverlay> overlays;

    auto it = std::search(data.begin(), data.end(), wait_pattern.begin(), wait_pattern.end());
    if (it == data.end()) {
        return overlays;
    }

    const size_t rom_idx = static_cast<size_t>(std::distance(data.begin(), it));
    size_t overlay_start = rom_idx;
    uint16_t overlay_size = static_cast<uint16_t>(wait_pattern.size());
    if (rom_idx >= 2 && data[rom_idx - 2] == 0x3E) {
        overlay_start = rom_idx - 2;
        overlay_size = static_cast<uint16_t>(overlay_size + 2);
    }

    const gbrecomp::BankId bank = static_cast<gbrecomp::BankId>(overlay_start / 0x4000u);
    uint16_t offset = static_cast<uint16_t>(overlay_start % 0x4000u);
    if (bank > 0) {
        offset = static_cast<uint16_t>(offset + 0x4000u);
    }

    std::vector<uint16_t> destinations = find_oam_dma_overlay_destinations(data, offset, overlay_size);
    if (destinations.empty()) {
        destinations.push_back(0xFF80u);
    }
    for (uint16_t ram_addr : destinations) {
        gbrecomp::AnalyzerOptions::RamOverlay overlay;
        overlay.ram_addr = ram_addr;
        overlay.rom_addr = gbrecomp::AnalysisResult::make_addr(bank, offset);
        overlay.size = overlay_size;
        overlays.push_back(overlay);
    }
    return overlays;
}

void append_codegen_ram_overlays(
    const gbrecomp::ROM& rom,
    const std::vector<gbrecomp::AnalyzerOptions::RamOverlay>& overlays,
    gbrecomp::codegen::GeneratorOptions& gen_opts) {
    const uint8_t* rom_bytes = rom.data();
    for (const auto& overlay : overlays) {
        const gbrecomp::BankId bank = static_cast<gbrecomp::BankId>(overlay.rom_addr >> 16);
        const uint16_t offset = static_cast<uint16_t>(overlay.rom_addr & 0xFFFFu);
        const size_t rom_idx = (offset < 0x4000u)
            ? static_cast<size_t>(offset)
            : static_cast<size_t>(bank) * 0x4000u + static_cast<size_t>(offset - 0x4000u);
        if (rom_idx >= rom.size()) {
            continue;
        }
        const size_t available = std::min<size_t>(overlay.size, rom.size() - rom_idx);
        if (available == 0) {
            continue;
        }
        gbrecomp::codegen::GeneratorOptions::RamOverlay cg;
        cg.ram_addr = overlay.ram_addr;
        cg.bytes.assign(rom_bytes + rom_idx, rom_bytes + rom_idx + available);
        gen_opts.ram_overlays.push_back(std::move(cg));
    }
}

std::vector<RecompCodeRange> extract_code_ranges(const gbrecomp::AnalysisResult& analysis) {
    std::vector<RecompCodeRange> raw;
    raw.reserve(analysis.blocks.size());
    for (const auto& kv : analysis.blocks) {
        const gbrecomp::BasicBlock& blk = kv.second;
        if (blk.end_address <= blk.start_address) continue;
        if (blk.start_address >= 0x8000u) continue;
        RecompCodeRange r {};
        r.bank = blk.bank;
        r.start_addr = blk.start_address;
        r.end_addr = blk.end_address;
        r.reserved = 0;
        raw.push_back(r);
    }
    std::sort(raw.begin(), raw.end(), [](const RecompCodeRange& a, const RecompCodeRange& b) {
        if (a.bank != b.bank) return a.bank < b.bank;
        if (a.start_addr != b.start_addr) return a.start_addr < b.start_addr;
        return a.end_addr < b.end_addr;
    });

    /* Merge contiguous or overlapping ranges in the same bank */
    std::vector<RecompCodeRange> merged;
    merged.reserve(raw.size());
    for (const auto& r : raw) {
        if (!merged.empty() &&
            merged.back().bank == r.bank &&
            r.start_addr <= merged.back().end_addr) {
            if (r.end_addr > merged.back().end_addr) {
                merged.back().end_addr = r.end_addr;
            }
        } else {
            merged.push_back(r);
        }
    }
    return merged;
}

std::string generate_cart_entry_c(const std::string& c_prefix,
                                  const std::string& cart_id,
                                  const std::string& title,
                                  const uint8_t rom_sha256[32],
                                  uint64_t rom_size,
                                  uint8_t mbc_type,
                                  uint8_t cgb_flag,
                                  uint8_t has_battery,
                                  uint8_t has_rtc,
                                  bool embed_rom,
                                  const std::vector<RecompCodeRange>& code_ranges) {
    std::ostringstream ss;
    ss << "/* Auto-generated by Recomp Boy on-device compiler (Milestone 4) */\n";
    ss << "#include \"recomp_cart_abi.h\"\n";
    ss << "#include \"" << c_prefix << ".h\"\n\n";
    ss << "void recomp_cart_dispatch_impl(GBContext* ctx, uint16_t addr);\n";
    ss << "void recomp_cart_dispatch_call_impl(GBContext* ctx, uint16_t addr);\n\n";

    if (embed_rom) {
        ss << "extern const uint8_t rom_data[];\n";
        ss << "extern const size_t rom_size;\n";
        ss << "#define RECOMP_CART_EMBEDDED_ROM_PTR rom_data\n\n";
    } else {
        ss << "const uint8_t rom_data[0x150] = {0};\n";
        ss << "const size_t rom_size = 0;\n";
        ss << "#define RECOMP_CART_EMBEDDED_ROM_PTR NULL\n\n";
    }

    if (!code_ranges.empty()) {
        ss << "static const RecompCodeRange kCodeRanges[" << code_ranges.size() << "] = {\n";
        for (const auto& r : code_ranges) {
            ss << "    { " << r.bank << "u, 0x" << std::hex << std::uppercase
               << std::setw(4) << std::setfill('0') << r.start_addr << "u, 0x"
               << std::setw(4) << std::setfill('0') << r.end_addr << "u, 0u },\n"
               << std::dec;
        }
        ss << "};\n\n";
    }

    ss << "static const RecompCartDescriptor kCartDescriptor = {\n";
    ss << "    .magic = RECOMP_CART_ABI_MAGIC,\n";
    ss << "    .abi_major = RECOMP_CART_ABI_MAJOR,\n";
    ss << "    .abi_minor = RECOMP_CART_ABI_MINOR,\n";
    ss << "    .struct_size = (uint32_t)sizeof(RecompCartDescriptor),\n";
    ss << "    .layout = RECOMP_MAKE_LAYOUT_CHECK(),\n\n";
    ss << "    .cart_id = " << c_string_literal(cart_id, 64) << ",\n";
    ss << "    .title = " << c_string_literal(title, 32) << ",\n";
    ss << "    .rom_sha256 = { ";
    for (int i = 0; i < 32; ++i) {
        if (i > 0) ss << ", ";
        ss << "0x" << std::hex << std::uppercase << std::setw(2) << std::setfill('0')
           << static_cast<unsigned>(rom_sha256[i]) << "u";
    }
    ss << std::dec << " },\n";
    ss << "    .rom_size = " << rom_size << "ULL,\n";
    ss << "    .mbc_type = 0x" << std::hex << std::uppercase << std::setw(2) << std::setfill('0')
       << static_cast<unsigned>(mbc_type) << "u,\n";
    ss << "    .cgb_flag = 0x" << std::hex << std::uppercase << std::setw(2) << std::setfill('0')
       << static_cast<unsigned>(cgb_flag) << "u,\n" << std::dec;
    ss << "    .has_battery = " << static_cast<unsigned>(has_battery) << "u,\n";
    ss << "    .has_rtc = " << static_cast<unsigned>(has_rtc) << "u,\n\n";
    ss << "    .embedded_rom = RECOMP_CART_EMBEDDED_ROM_PTR,\n\n";
    ss << "    .default_config = " << c_prefix << "_default_config,\n";
    ss << "    .dispatch = recomp_cart_dispatch_impl,\n";
    ss << "    .dispatch_call = recomp_cart_dispatch_call_impl,\n\n";
    if (!code_ranges.empty()) {
        ss << "    .code_ranges = kCodeRanges,\n";
        ss << "    .code_range_count = " << code_ranges.size() << "u,\n";
    } else {
        ss << "    .code_ranges = NULL,\n";
        ss << "    .code_range_count = 0u,\n";
    }
    ss << "};\n\n";
    ss << "__attribute__((visibility(\"default\")))\n";
    ss << "const RecompCartDescriptor* recomp_cart_get_descriptor(void) {\n";
    ss << "    return &kCartDescriptor;\n";
    ss << "}\n";
    return ss.str();
}

struct TccErrorCapture {
    std::string errors;
};

void tcc_error_cb(void* opaque, const char* msg) {
    auto* cap = static_cast<TccErrorCapture*>(opaque);
    if (!cap || !msg) return;
    if (!cap->errors.empty()) cap->errors.push_back('\n');
    if (cap->errors.size() < 400) {
        cap->errors.append(msg);
    }
}

bool compile_with_libtcc(const RecompCompileOptions* opts,
                         const fs::path& gen_dir,
                         const fs::path& obj_dir,
                         const std::vector<fs::path>& c_files,
                         const fs::path& tmp_so_path,
                         std::string& out_error) {
    if (!opts->shim_include_dir || !opts->shim_include_dir[0]) {
        out_error = "libtcc backend requires shim_include_dir";
        return false;
    }

    std::lock_guard<std::mutex> lock(g_tcc_mutex);
    std::vector<fs::path> obj_files;
    obj_files.reserve(c_files.size());

    const int total_tus = static_cast<int>(c_files.size());
    for (int i = 0; i < total_tus; ++i) {
        const fs::path& src = c_files[static_cast<size_t>(i)];
        const fs::path obj = obj_dir / (src.stem().string() + ".o");
        report_progress(opts, RECOMP_STAGE_COMPILE, i, total_tus, "Compiling C11 with libtcc");

        TCCState* s = tcc_new();
        if (!s) {
            out_error = "tcc_new() failed";
            return false;
        }
        TccErrorCapture cap;
        tcc_set_error_func(s, &cap, tcc_error_cb);
        tcc_set_options(s, "-nostdinc -fPIC");
        tcc_add_include_path(s, opts->shim_include_dir);
        tcc_add_include_path(s, opts->abi_include_dir);
        tcc_add_include_path(s, opts->runtime_include_dir);
        tcc_add_include_path(s, gen_dir.c_str());

        if (src.filename() != "cart_entry.c") {
            tcc_define_symbol(s, "gb_dispatch", "recomp_cart_dispatch_impl");
            tcc_define_symbol(s, "gb_dispatch_call", "recomp_cart_dispatch_call_impl");
        }

        if (tcc_set_output_type(s, TCC_OUTPUT_OBJ) != 0) {
            tcc_delete(s);
            out_error = "tcc_set_output_type(OBJ) failed: " + cap.errors;
            return false;
        }
        if (tcc_add_file(s, src.c_str()) != 0) {
            tcc_delete(s);
            out_error = "libtcc compile failed on " + src.filename().string() + ": " + cap.errors;
            return false;
        }
        if (tcc_output_file(s, obj.c_str()) != 0) {
            tcc_delete(s);
            out_error = "libtcc output object failed on " + src.filename().string() + ": " + cap.errors;
            return false;
        }
        tcc_delete(s);
        obj_files.push_back(obj);
    }

    release_allocator_memory();
    report_progress(opts, RECOMP_STAGE_LINK, 0, 1, "Linking cart.so with libtcc");
    TCCState* link = tcc_new();
    if (!link) {
        out_error = "tcc_new() failed for link stage";
        return false;
    }
    TccErrorCapture link_cap;
    tcc_set_error_func(link, &link_cap, tcc_error_cb);

    std::string link_opts = "-nostdlib -Wl,-z,noexecstack";
#if !defined(__ANDROID__)
    link_opts += " -Wl,-rpath,";
    link_opts += opts->libgbrt_dir;
#endif
    /* Must set -nostdlib BEFORE tcc_set_output_type(DLL) so libtcc skips crti.o/crtbegin_so.o */
    tcc_set_options(link, link_opts.c_str());
    if (tcc_set_output_type(link, TCC_OUTPUT_DLL) != 0) {
        tcc_delete(link);
        out_error = "tcc_set_output_type(DLL) failed: " + link_cap.errors;
        return false;
    }
    tcc_add_library_path(link, opts->libgbrt_dir);

    for (const auto& obj : obj_files) {
        if (tcc_add_file(link, obj.c_str()) != 0) {
            tcc_delete(link);
            out_error = "libtcc link failed adding " + obj.filename().string() + ": " + link_cap.errors;
            return false;
        }
    }
    if (tcc_add_library(link, "gbrt") != 0) {
        tcc_delete(link);
        out_error = "libtcc link failed resolving libgbrt.so: " + link_cap.errors;
        return false;
    }
    if (tcc_output_file(link, tmp_so_path.c_str()) != 0) {
        tcc_delete(link);
        out_error = "libtcc link failed writing output .so: " + link_cap.errors;
        return false;
    }
    tcc_delete(link);
    release_allocator_memory();
    return true;
}

bool spawn_and_wait(const std::vector<std::string>& args, std::string& out_error) {
    if (args.empty()) {
        out_error = "Empty command";
        return false;
    }
    int err_pipe[2] = {-1, -1};
    if (::pipe(err_pipe) != 0) {
        out_error = "pipe() failed";
        return false;
    }

    pid_t pid = ::fork();
    if (pid < 0) {
        ::close(err_pipe[0]);
        ::close(err_pipe[1]);
        out_error = "fork() failed: " + std::string(std::strerror(errno));
        return false;
    }
    if (pid == 0) {
        ::close(err_pipe[0]);
        ::dup2(err_pipe[1], STDERR_FILENO);
        ::close(err_pipe[1]);
        std::vector<char*> argv;
        argv.reserve(args.size() + 1);
        for (const auto& a : args) {
            argv.push_back(const_cast<char*>(a.c_str()));
        }
        argv.push_back(nullptr);
        ::execv(argv[0], argv.data());
        _exit(127);
    }

    ::close(err_pipe[1]);
    std::string stderr_text;
    char buf[512];
    ssize_t n;
    while ((n = ::read(err_pipe[0], buf, sizeof(buf))) > 0) {
        if (stderr_text.size() < 400) {
            stderr_text.append(buf, static_cast<size_t>(n));
        }
    }
    ::close(err_pipe[0]);

    int status = 0;
    while (::waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) {
            out_error = "waitpid() failed";
            return false;
        }
    }
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        out_error = "External compiler '" + args[0] + "' failed (exit=" +
                    std::to_string(WIFEXITED(status) ? WEXITSTATUS(status) : -1) + "): " +
                    stderr_text;
        return false;
    }
    return true;
}

bool compile_with_external_clang(const RecompCompileOptions* opts,
                                 const fs::path& gen_dir,
                                 const fs::path& obj_dir,
                                 const std::vector<fs::path>& c_files,
                                 const fs::path& tmp_so_path,
                                 std::string& out_error) {
    if (!opts->external_cc_path || !opts->external_cc_path[0] ||
        ::access(opts->external_cc_path, X_OK) != 0) {
        out_error = "External clang/cc driver is not available or not executable";
        return false;
    }

    std::vector<fs::path> obj_files;
    obj_files.reserve(c_files.size());
    const int total_tus = static_cast<int>(c_files.size());

    for (int i = 0; i < total_tus; ++i) {
        const fs::path& src = c_files[static_cast<size_t>(i)];
        const fs::path obj = obj_dir / (src.stem().string() + ".o");
        report_progress(opts, RECOMP_STAGE_COMPILE, i, total_tus, "Compiling C11 with external clang/cc");

        std::vector<std::string> cmd = {
            opts->external_cc_path,
            "-std=c11",
            "-O1",
            "-fPIC",
            "-fvisibility=hidden",
            std::string("-I") + opts->abi_include_dir,
            std::string("-I") + opts->runtime_include_dir,
            std::string("-I") + gen_dir.string(),
            "-Wno-unused-variable",
            "-Wno-unused-function",
            "-Wno-unused-parameter",
            "-Wno-unused-label",
        };
        if (src.filename() != "cart_entry.c") {
            cmd.push_back("-Dgb_dispatch=recomp_cart_dispatch_impl");
            cmd.push_back("-Dgb_dispatch_call=recomp_cart_dispatch_call_impl");
        }
        cmd.push_back("-c");
        cmd.push_back(src.string());
        cmd.push_back("-o");
        cmd.push_back(obj.string());

        if (!spawn_and_wait(cmd, out_error)) {
            return false;
        }
        obj_files.push_back(obj);
    }

    report_progress(opts, RECOMP_STAGE_LINK, 0, 1, "Linking cart.so with external clang/cc");
    std::vector<std::string> link_cmd = {
        opts->external_cc_path,
        "-shared",
        "-fPIC",
        "-fvisibility=hidden",
        "-Wl,--exclude-libs,ALL",
    };
#if defined(__ANDROID__)
    link_cmd.push_back("-Wl,-z,max-page-size=16384");
#else
    link_cmd.push_back(std::string("-Wl,-rpath,") + opts->libgbrt_dir);
#endif
    for (const auto& obj : obj_files) {
        link_cmd.push_back(obj.string());
    }
    link_cmd.push_back(std::string("-L") + opts->libgbrt_dir);
    link_cmd.push_back("-lgbrt");
    link_cmd.push_back("-o");
    link_cmd.push_back(tmp_so_path.string());

    return spawn_and_wait(link_cmd, out_error);
}

} // namespace

extern "C" {

uint32_t recomp_apply_game_genie_patches(
    uint8_t* rom_data,
    size_t rom_size,
    const RecompCheatOp* ops,
    size_t op_count) {
    if (!rom_data || rom_size < 0x150 || !ops || op_count == 0) {
        return 0;
    }
    const size_t bank_count = (rom_size + 0x3FFFu) / 0x4000u;
    uint32_t applied = 0;

    for (size_t i = 0; i < op_count; ++i) {
        const RecompCheatOp& op = ops[i];
        if (op.type != RECOMP_CHEAT_OP_GAMEGENIE) continue;
        if (op.addr >= 0x8000u) continue;

        const size_t b_start = (op.addr < 0x4000u) ? 0u : 1u;
        const size_t b_end   = (op.addr < 0x4000u) ? 1u : bank_count;
        const uint16_t bank_offset = (op.addr < 0x4000u) ? op.addr : static_cast<uint16_t>(op.addr - 0x4000u);

        for (size_t b = b_start; b < b_end; ++b) {
            const size_t phys = b * 0x4000u + bank_offset;
            if (phys >= rom_size) continue;
            if (op.has_compare && rom_data[phys] != op.compare) continue;
            rom_data[phys] = op.value;
            ++applied;
        }
    }
    return applied;
}

bool recomp_compiler_backend_available(
    RecompCompilerBackend backend,
    const char* external_cc_path) {
    switch (backend) {
        case RECOMP_COMPILER_BACKEND_AUTO:
        case RECOMP_COMPILER_BACKEND_TCC:
            return true;
        case RECOMP_COMPILER_BACKEND_CLANG:
            return external_cc_path && external_cc_path[0] &&
                   (::access(external_cc_path, X_OK) == 0);
        default:
            return false;
    }
}

bool recomp_compile_rom_buffer(
    const uint8_t* rom_data,
    size_t rom_size,
    const char* rom_name,
    const RecompCompileOptions* opts,
    RecompCompileResult* out_result) {
    if (out_result) {
        std::memset(out_result, 0, sizeof(*out_result));
    }
    if (!rom_data || rom_size < 0x150 || rom_size > (16u * 1024u * 1024u)) {
        set_error(out_result, "Invalid ROM size (must be between 336 bytes and 16 MiB)");
        return false;
    }
    if (!opts || !opts->output_so_path || !opts->work_dir ||
        !opts->runtime_include_dir || !opts->abi_include_dir || !opts->libgbrt_dir) {
        set_error(out_result, "Missing required compiler options");
        return false;
    }

    const auto t_start = std::chrono::steady_clock::now();
    report_progress(opts, RECOMP_STAGE_PREPARE, 0, 1, "Preparing ROM buffer");

    /* Resolve backend */
    RecompCompilerBackend backend = opts->backend;
    if (backend == RECOMP_COMPILER_BACKEND_AUTO) {
        backend = RECOMP_COMPILER_BACKEND_TCC;
    }
    if (!recomp_compiler_backend_available(backend, opts->external_cc_path)) {
        set_error(out_result, "Requested compiler backend is not available");
        return false;
    }

    /* Copy ROM and optionally bake Game Genie ROM patches */
    std::vector<uint8_t> rom_buf(rom_data, rom_data + rom_size);
    uint32_t patches_applied = 0;
    if (opts->rom_patches && opts->rom_patch_count > 0) {
        report_progress(opts, RECOMP_STAGE_PATCH_ROM, 0, 1, "Baking Game Genie ROM patches");
        patches_applied = recomp_apply_game_genie_patches(
            rom_buf.data(), rom_buf.size(), opts->rom_patches, opts->rom_patch_count);
    }

    /* Compute metadata and SHA-256 over the exact (possibly patched) ROM */
    uint8_t sha[32] = {0};
    recomp_sha256(rom_buf.data(), rom_buf.size(), sha);
    const std::string title = parse_rom_title(rom_buf.data(), rom_buf.size());
    const uint8_t cgb_flag = rom_buf[0x0143];
    const uint8_t mbc_type = rom_buf[0x0147];
    const uint8_t has_battery = is_battery_mbc(mbc_type) ? 1u : 0u;
    const uint8_t has_rtc = is_rtc_mbc(mbc_type) ? 1u : 0u;

    const std::string base_name = (rom_name && rom_name[0]) ? std::string(rom_name) : title;
    const std::string cart_id = (opts->cart_id && opts->cart_id[0])
        ? sanitize_slug(opts->cart_id, 60)
        : (sanitize_slug(base_name, 48) + "-" + hex_prefix(sha, 4));
    const std::string c_prefix = sanitize_c_ident(base_name);

    /* Optionally persist the (patched) ROM file atomically */
    std::string io_err;
    if (opts->output_rom_path && opts->output_rom_path[0]) {
        if (!write_file_atomic(opts->output_rom_path, rom_buf.data(), rom_buf.size(), 0644, io_err)) {
            set_error(out_result, io_err);
            return false;
        }
    }

    /* Stage 1: In-process gbrecomp_core analysis & IR/C generation */
    try {
    report_progress(opts, RECOMP_STAGE_ANALYZE, 0, 1, "Analyzing SM83 control flow");
    auto rom_opt = gbrecomp::ROM::load_from_buffer(rom_buf, base_name);
    if (!rom_opt || !rom_opt->is_valid()) {
        set_error(out_result, rom_opt ? ("Invalid ROM: " + rom_opt->error()) : "Failed to parse ROM");
        return false;
    }

    gbrecomp::AnalyzerOptions aopts;
    aopts.analyze_all_banks = true;
    aopts.aggressive_scan = opts->aggressive_scan;
    aopts.verbose = false;
    aopts.trace_log = false;
    aopts.ram_overlays = detect_oam_dma_overlays(*rom_opt);

    gbrecomp::AnalysisResult analysis = gbrecomp::analyze_cart(*rom_opt, aopts);
    std::vector<RecompCodeRange> code_ranges = extract_code_ranges(analysis);
    const uint32_t code_range_count = static_cast<uint32_t>(code_ranges.size());
    const uint64_t rom_size_bytes = static_cast<uint64_t>(rom_buf.size());

    report_progress(opts, RECOMP_STAGE_EMIT_C, 0, 2, "Building cart control-flow graph");
    const auto function_count = static_cast<uint32_t>(analysis.functions.size());
    gbrecomp::ir::CartInstructions input;
    auto program = gbrecomp::ir::build_cart_graph(std::move(analysis), c_prefix, input);
    if (out_result) {
        out_result->ir_blocks = program.blocks.size();
        for (const auto& entry : program.functions) {
            out_result->ir_block_references += entry.second.block_ids.size();
        }
    }
    report_progress(opts, RECOMP_STAGE_EMIT_C, 1, 2, "Emitting C11 translation units");

    gbrecomp::codegen::GeneratorOptions gopts;
    gopts.output_prefix = c_prefix;
    gopts.emit_comments = false;
    gopts.emit_address_comments = false;
    gopts.emit_main_entry_point = false;
    gopts.emit_cmake = false;
    gopts.embed_rom_data = opts->embed_rom;
    const unsigned hw_threads = std::thread::hardware_concurrency();
    gopts.parallel_codegen_jobs = (hw_threads > 1u) ? std::min<size_t>(hw_threads, 8u) : 1u;
    append_codegen_ram_overlays(*rom_opt, aopts.ram_overlays, gopts);

    /* Create isolated scratch dirs for this compile job */
    const std::string job_tag =
        "job_" + hex_prefix(sha, 4) + "_" +
        std::to_string(std::chrono::steady_clock::now().time_since_epoch().count());
    const fs::path job_dir = fs::path(opts->work_dir) / job_tag;
    const fs::path gen_dir = job_dir / "gen";
    const fs::path obj_dir = job_dir / "obj";
    std::error_code ec;
    fs::create_directories(gen_dir, ec);
    fs::create_directories(obj_dir, ec);
    if (ec) {
        set_error(out_result, "Failed to create compiler scratch directories: " + ec.message());
        return false;
    }

    struct ScopedDirCleanup {
        fs::path dir;
        ~ScopedDirCleanup() {
            std::error_code ignored;
            fs::remove_all(dir, ignored);
        }
    } cleanup{job_dir};

    auto write_generated = [&](const fs::path& path, std::string_view text) {
        if (out_result) {
            if (path.extension() == ".c") out_result->generated_c_bytes += text.size();
            if (path.extension() == ".h") out_result->generated_header_bytes += text.size();
        }
        return write_text_file(path, text, io_err);
    };
    std::vector<fs::path> chunks;
    auto write_chunk = [&](const std::string& filename, const std::string& source, bool functions) {
        const auto path = gen_dir / filename;
        bool written = false;
        if (functions && backend == RECOMP_COMPILER_BACKEND_TCC) {
            const auto rewritten = recomp::rewrite_tcc_tail_calls_to_trampoline_view(source);
            written = write_generated(path, rewritten.view(source));
        } else {
            written = write_generated(path, source);
        }
        if (!written) throw std::runtime_error(io_err);
        chunks.push_back(path);
    };
    auto generated = gbrecomp::codegen::generate_cart_output(
        program, rom_opt->data(), rom_opt->size(), gopts, write_chunk, &input);
    input = {};
    program = {};
    rom_opt.reset();

    std::vector<fs::path> c_files;
    if (!generated.header_file.empty()) {
        if (!write_generated(gen_dir / generated.header_file, generated.header_content)) {
            set_error(out_result, io_err);
            return false;
        }
    }
    if (!generated.source_file.empty()) {
        fs::path src_p = gen_dir / generated.source_file;
        bool written = false;
        if (backend == RECOMP_COMPILER_BACKEND_TCC) {
            const auto rewritten = recomp::rewrite_tcc_tail_calls_to_trampoline_view(generated.source_content);
            written = write_generated(src_p, rewritten.view(generated.source_content));
        } else {
            written = write_generated(src_p, generated.source_content);
        }
        if (!written) {
            set_error(out_result, io_err);
            return false;
        }
        c_files.push_back(src_p);
    }
    if (opts->embed_rom && !generated.rom_data_file.empty() && !generated.rom_data_content.empty()) {
        fs::path rom_c = gen_dir / generated.rom_data_file;
        if (!write_generated(rom_c, generated.rom_data_content)) {
            set_error(out_result, io_err);
            return false;
        }
        c_files.push_back(rom_c);
    }
    for (const auto& extra : generated.extra_files) {
        fs::path ep = gen_dir / extra.filename;
        if (!write_generated(ep, extra.content)) {
            set_error(out_result, io_err);
            return false;
        }
        if (extra.is_source && ep.extension() == ".c") c_files.push_back(ep);
    }
    generated = {};
    // Preserve the original link order: main, optional ROM, chunks, descriptor.
    c_files.insert(c_files.end(), chunks.begin(), chunks.end());

    /* Emit Recomp Boy ABI descriptor TU with accurate code_ranges */
    const fs::path entry_c = gen_dir / "cart_entry.c";
    const std::string entry_src = generate_cart_entry_c(
        c_prefix, cart_id, title, sha, rom_size_bytes,
        mbc_type, cgb_flag, has_battery, has_rtc, opts->embed_rom, code_ranges);
    if (!write_generated(entry_c, entry_src)) {
        set_error(out_result, io_err);
        return false;
    }
    c_files.push_back(entry_c);
    chunks.clear();
    chunks.shrink_to_fit();
    code_ranges.clear();
    code_ranges.shrink_to_fit();
    rom_buf.clear();
    rom_buf.shrink_to_fit();
    release_allocator_memory();

    /* Ensure parent directory of output_so_path exists */
    const fs::path dst_so(opts->output_so_path);
    if (dst_so.has_parent_path()) {
        fs::create_directories(dst_so.parent_path(), ec);
    }
    const fs::path tmp_so = dst_so.string() + ".tmp";

    /* Stage 2: Compile & Link via chosen backend */
    std::string compile_err;
    bool ok = false;
    if (backend == RECOMP_COMPILER_BACKEND_TCC) {
        ok = compile_with_libtcc(opts, gen_dir, obj_dir, c_files, tmp_so, compile_err);
    } else if (backend == RECOMP_COMPILER_BACKEND_CLANG) {
        ok = compile_with_external_clang(opts, gen_dir, obj_dir, c_files, tmp_so, compile_err);
    }

    if (!ok) {
        ::unlink(tmp_so.c_str());
        set_error(out_result, compile_err);
        return false;
    }

    /* Stage 3: fsync + chmod(0444) + atomic rename (Android API 34+ DCL safe) */
    if (!finalize_existing_file_atomic(tmp_so, dst_so, 0444, io_err)) {
        set_error(out_result, io_err);
        return false;
    }

    const auto t_end = std::chrono::steady_clock::now();
    const uint64_t elapsed_ms = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::milliseconds>(t_end - t_start).count());

    if (out_result) {
        out_result->ok = true;
        out_result->used_backend = backend;
        std::snprintf(out_result->cart_id, sizeof(out_result->cart_id), "%s", cart_id.c_str());
        std::snprintf(out_result->title, sizeof(out_result->title), "%s", title.c_str());
        std::memcpy(out_result->rom_sha256, sha, 32);
        out_result->rom_size = rom_size_bytes;
        out_result->mbc_type = mbc_type;
        out_result->cgb_flag = cgb_flag;
        out_result->has_battery = has_battery;
        out_result->has_rtc = has_rtc;
        out_result->function_count = function_count;
        out_result->code_range_count = code_range_count;
        out_result->patches_applied = patches_applied;
        out_result->elapsed_ms = elapsed_ms;
    }

    report_progress(opts, RECOMP_STAGE_DONE, 1, 1, "Compilation complete");
    return true;
    } catch (const std::exception& e) {
        set_error(out_result, std::string("Compiler exception: ") + e.what());
        return false;
    } catch (...) {
        set_error(out_result, "Unknown native compiler exception");
        return false;
    }
}

bool recomp_compile_rom_file(
    const char* rom_path,
    const RecompCompileOptions* opts,
    RecompCompileResult* out_result) {
    if (out_result) {
        std::memset(out_result, 0, sizeof(*out_result));
    }
    if (!rom_path || !rom_path[0]) {
        set_error(out_result, "ROM path is empty");
        return false;
    }
    std::ifstream ifs(rom_path, std::ios::binary | std::ios::ate);
    if (!ifs) {
        set_error(out_result, std::string("Failed to open ROM file: ") + rom_path);
        return false;
    }
    const std::streampos end_pos = ifs.tellg();
    if (end_pos <= 0 || end_pos > static_cast<std::streampos>(16 * 1024 * 1024)) {
        set_error(out_result, "Invalid ROM file size");
        return false;
    }
    std::vector<uint8_t> buf(static_cast<size_t>(end_pos));
    ifs.seekg(0, std::ios::beg);
    if (!ifs.read(reinterpret_cast<char*>(buf.data()), end_pos)) {
        set_error(out_result, "Failed reading ROM file");
        return false;
    }
    const std::string stem = fs::path(rom_path).stem().string();
    return recomp_compile_rom_buffer(buf.data(), buf.size(), stem.c_str(), opts, out_result);
}

} // extern "C"
