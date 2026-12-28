#pragma once

#include "cart_analysis.h"
#include <array>
#include <bitset>
#include <deque>
#include <unordered_map>

namespace gbrecomp {

// Key pages by the full banked address. Allocate only touched pages, including
// RAM overlays. A visited address can lack an instruction (padding or bad opcode).
class AnalysisIndex {
public:
    struct Slot {
        uint32_t state = 0; // one-based, zero means no incoming state
        uint32_t instruction = 0; // one-based
        bool visited = false;
    };

    Slot& operator[](uint32_t address) {
        return pages[address >> 8][address & 255];
    }

    const Slot& lookup(uint32_t address) const {
        static const Slot empty{};
        auto it = pages.find(address >> 8);
        return it == pages.end() ? empty : it->second[address & 255];
    }

    void clear() { pages.clear(); }

private:
    std::unordered_map<uint32_t, std::array<Slot, 256>> pages;
};

// Walk the same FIFO edges as the project analyzer. Cache properties once per
// block, since overlapping entries may traverse a block thousands of times.
static void build_cart_functions(AnalysisResult& result) {
    struct Node {
        const BasicBlock* block = nullptr;
        uint32_t visit = 0;
        bool boundary = false;
        bool processed = false;
        bool switches = false;
    };
    std::vector<Node> nodes(65536);
    std::vector<uint16_t> queue;
    std::set<uint32_t> switches;
    for (const auto& sw : result.bank_tracker.switches()) switches.insert(sw.addr);

    // Both maps are ordered by bank then offset. Reuse the offset index as
    // each new bank starts. Cross-bank successors never enter the local queue.
    auto it = result.blocks.begin();
    uint32_t active_bank = UINT32_MAX;
    for (uint32_t target : result.call_targets) {
        const BankId bank = target >> 16;
        const uint16_t entry = static_cast<uint16_t>(target);
        if (active_bank != bank) {
            active_bank = bank;
            while (it != result.blocks.end() && (it->first >> 16) < bank) ++it;
            for (; it != result.blocks.end() && (it->first >> 16) == bank; ++it) {
                const auto& [addr, block] = *it;
                auto& node = nodes[static_cast<uint16_t>(addr)];
                node = {};
                node.block = &block;
                node.boundary = result.strong_call_targets.count(addr) ||
                                result.synthetic_entry_targets.count(addr);
                for (auto idx : block.instruction_indices) {
                    const auto& instr = result.instructions[idx];
                    if (switches.count(AnalysisResult::make_addr(instr.bank, instr.address))) {
                        node.switches = true;
                        break;
                    }
                }
            }
        }

        const auto& root = nodes[entry];
        if (!root.block || root.block->bank != bank || root.processed) continue;
        Function func;
        func.bank = bank;
        func.entry_address = entry;
        size_t count = 0;
        const uint32_t visit = uint32_t(entry) + 1;
        queue.clear();
        queue.push_back(entry);
        for (size_t i = 0; i < queue.size(); ++i) {
            const auto offset = queue[i];
            auto& node = nodes[offset];
            if (!node.block || node.block->bank != bank || node.visit == visit) continue;
            node.visit = visit;
            if (offset != entry && node.boundary) continue;
            node.processed = true;
            func.block_addresses.push_back(offset);
            count += node.block->instruction_indices.size();
            func.may_switch_rom_bank |= node.switches;
            for (auto successor : node.block->successors) {
                if ((successor >> 16) != bank) func.crosses_banks = true;
                else queue.push_back(static_cast<uint16_t>(successor));
            }
        }

        // Apply the original tiny-function filter without copying the entire
        // function map. Even a removed function has processed its weak targets.
        const bool special = bank == 0 && (entry == 0x100 || entry <= 0x38 ||
                                           (entry >= 0x40 && entry <= 0x60));
        if (count < 3 && !special && !root.boundary && !result.branch_entry_targets.count(target))
            continue;
        func.name = generate_function_name(bank, entry);
        result.functions.emplace(target, std::move(func));
    }
}

} // namespace gbrecomp
