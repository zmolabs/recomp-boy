#include "../core/compiler/analysis_workspace.h"
#include <algorithm>
#include <iostream>

using namespace gbrecomp;

#define CHECK(expr) do { if (!(expr)) { std::cerr << "Failed: " #expr "\n"; return 1; } } while (0)

static int compare_analysis(bool aggressive) {
    // The same offset in two banks, overlapping branches, a mapper write,
    // duplicate pointers, invalid code and an explicit RAM overlay.
    std::vector<uint8_t> bytes(4 * 16384, 0xff);
    auto put = [&](size_t offset, std::initializer_list<uint8_t> data) {
        std::copy(data.begin(), data.end(), bytes.begin() + offset);
    };
    put(0x100, {0xc3, 0x50, 0x01});
    put(0x147, {0x19, 1, 0});
    put(0x150, {0x3e, 2, 0xea, 0, 0x20, 0xcd, 0, 0x40, 0xc9});
    put(0x200, {0, 0x40, 0, 0x40, 0, 0x40});
    put(0x300, {0xd3});
    put(0x4000, {0x04, 0x20, 0xfd, 0xc9});
    put(0x8000, {0x05, 0x28, 1, 0x00, 0xc9});
    put(0xc000, {0x00, 0xc9});
    auto rom = ROM::load_from_buffer(std::move(bytes), "banked");
    CHECK(rom && rom->is_valid());
    AnalyzerOptions opts;
    opts.aggressive_scan = aggressive;
    opts.entry_points = {0x150, 0x300, 0x14000, 0x24000};
    opts.ram_overlays.push_back({0xff80, 0x34000, 2});
    auto project = analyze(*rom, opts);
    auto cart = analyze_cart(*rom, opts);
    CHECK(project.get_instruction(1, 0x4000) && project.get_instruction(2, 0x4000));
    CHECK(project.get_instruction(0, 0xff80));
    CHECK(!project.get_instruction(0, 0x300));
    CHECK(cart.addr_to_index.empty());
    CHECK(project.instructions.size() == cart.instructions.size());
    CHECK(project.blocks.size() == cart.blocks.size());
    CHECK(project.functions.size() == cart.functions.size());
    for (const auto& [key, block] : project.blocks) {
        const auto& actual = cart.blocks.at(key);
        CHECK(block.instruction_indices == actual.instruction_indices);
        CHECK(block.successors == actual.successors);
        CHECK(block.predecessors == actual.predecessors);
        if (!block.instruction_indices.empty()) CHECK(block.end_address == actual.end_address);
    }
    for (const auto& [key, func] : project.functions) {
        const auto& actual = cart.functions.at(key);
        CHECK(func.name == actual.name);
        CHECK(func.block_addresses == actual.block_addresses);
        CHECK(func.may_switch_rom_bank == actual.may_switch_rom_bank);
        CHECK(func.crosses_banks == actual.crosses_banks);
    }
    return 0;
}

int main() {
    CHECK(compare_analysis(false) == 0);
    CHECK(compare_analysis(true) == 0);

    // Bank 257 must not inherit bank 1's nodes or processed flags.
    AnalysisResult graph{};
    for (BankId bank : {1, 257}) {
        auto root = AnalysisResult::make_addr(bank, 0x4000);
        graph.call_targets.insert(root);
        graph.strong_call_targets.insert(root);
        auto& block = graph.blocks[root];
        block.bank = bank;
        block.successors = {root + 1, root + 2, root, 0x100};
        if (bank == 1) {
            graph.blocks[root + 1].bank = bank;
            graph.call_targets.insert(root + 1);
        }
        graph.blocks[root + 2].bank = bank;
        graph.call_targets.insert(root + 2);
        graph.synthetic_entry_targets.insert(root + 2);
    }
    build_cart_functions(graph);
    CHECK(graph.functions.size() == 4);
    CHECK(graph.functions.at(0x14000).block_addresses == std::vector<uint16_t>({0x4000, 0x4001}));
    CHECK(graph.functions.at(0x1014000).block_addresses == std::vector<uint16_t>({0x4000}));
    CHECK(graph.functions.at(0x1014000).crosses_banks);
}
