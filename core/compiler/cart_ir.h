#pragma once

#include "recompiler/ir/ir_builder.h"
#include <algorithm>
#include <set>

namespace gbrecomp::ir {

// Cart emission keeps a read-only graph and decoded input. Each worker lowers
// one block at a time into private scratch space. No mutating IR passes or
// cross-body inlining may run on this graph.
struct CartInstructions {
    std::vector<Instruction> decoded;
    std::vector<std::vector<size_t>> indices;

    struct BlockIndex {
        std::vector<const BasicBlock*> by_id;
        std::vector<uint8_t> has_start_instr;

        void build(const Program& program, const CartInstructions& input) {
            const size_t size = program.blocks.empty()
                ? 0
                : static_cast<size_t>(program.blocks.rbegin()->first) + 1;
            by_id.assign(size, nullptr);
            has_start_instr.assign(size, 0);
            for (const auto& [id, block] : program.blocks) {
                by_id[id] = &block;
                if (id < input.indices.size()) {
                    for (size_t idx : input.indices[id]) {
                        if (idx < input.decoded.size() &&
                            input.decoded[idx].address == block.start_address) {
                            has_start_instr[id] = 1;
                            break;
                        }
                    }
                }
            }
        }

        const BasicBlock* get(uint32_t id) const {
            return id < by_id.size() ? by_id[id] : nullptr;
        }
    };

    template<class Body>
    void collect_dispatch_pcs(const BlockIndex& blocks, const Body& body,
                              std::vector<uint16_t>& out) const {
        out.clear();
        out.push_back(body.entry_address);
        std::vector<uint32_t> members;
        members.reserve(body.block_ids.size());
        for (auto id : body.block_ids) {
            const auto* block = blocks.get(id);
            if (!block) continue;
            members.push_back(AnalysisResult::make_addr(block->bank, block->start_address));
        }
        std::sort(members.begin(), members.end());
        auto has_member = [&](uint32_t addr) {
            return std::binary_search(members.begin(), members.end(), addr);
        };
        // Every decoded instruction emits a source location. Interior resume
        // points are therefore already covered. A terminal call or halt can
        // also resume at a member block with no instruction at its start.
        for (auto id : body.block_ids) {
            const auto* block = blocks.get(id);
            if (!block) continue;
            if (body.may_switch_rom_bank || block->is_entry) {
                out.push_back(block->start_address);
            } else {
                for (auto pred : block->predecessors) {
                    if (!has_member(pred)) {
                        out.push_back(block->start_address);
                        break;
                    }
                }
            }
            const Instruction* last = nullptr;
            if (id < indices.size()) {
                for (auto index : indices[id]) {
                    if (index >= decoded.size()) continue;
                    last = &decoded[index];
                    out.push_back(last->address);
                }
            }
            if (!last || !block->end_address) continue;
            switch (last->type) {
                case InstructionType::CALL_NN:
                case InstructionType::CALL_CC_NN:
                case InstructionType::RST:
                case InstructionType::HALT:
                case InstructionType::STOP:
                    if (has_member(AnalysisResult::make_addr(block->bank, block->end_address)))
                        out.push_back(block->end_address);
                    break;
                default: break;
            }
        }
        std::sort(out.begin(), out.end());
        out.erase(std::unique(out.begin(), out.end()), out.end());
    }

    template<class Body>
    std::set<uint16_t> dispatch_pcs(const Program& program, const Body& body) const {
        BlockIndex blocks;
        blocks.build(program, *this);
        std::vector<uint16_t> pcs;
        collect_dispatch_pcs(blocks, body, pcs);
        return std::set<uint16_t>(pcs.begin(), pcs.end());
    }

    const BasicBlock& lower(const BasicBlock& block, BasicBlock& scratch) const {
        BuilderOptions options;
        options.emit_comments = false;
        options.emit_source_locations = true;
        options.preserve_flags_exactly = true;
        IRBuilder builder(options);
        scratch.label = block.label;
        scratch.end_address = block.end_address;
        scratch.instructions.clear();
        const auto& input = indices.at(block.id);
        scratch.instructions.reserve(input.size());
        for (auto index : input) {
            if (index < decoded.size()) builder.lower_instruction(decoded[index], scratch);
        }
        return scratch;
    }
};

// The eager variant also serves as a reference for emission equivalence tests.
Program build_cart_ir(IRBuilder& builder, const AnalysisResult& analysis, const std::string& rom_name);
Program build_cart_graph(AnalysisResult analysis, const std::string& rom_name, CartInstructions& input);

} // namespace gbrecomp::ir
