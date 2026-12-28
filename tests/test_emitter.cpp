#include "../core/compiler/cart_emitter.h"
#include "../core/compiler/cart_ir.h"

#include <iostream>
#include <set>
#include <string_view>
#include <string>

using namespace gbrecomp;

static bool check_block_sharing() {
    AnalysisResult analysis{};
    for (BankId bank : {1, 257}) {
        for (uint16_t addr : {0x4000, 0x4001}) {
            auto key = AnalysisResult::make_addr(bank, addr);
            auto& block = analysis.blocks[key];
            block.bank = bank;
            block.start_address = addr;
            block.end_address = addr + 1;
        }
    }
    analysis.functions[0x14000] = {"first", 0x4000, 1, {0x4000, 0x4001}};
    analysis.functions[0x14001] = {"second", 0x4001, 1, {0x4001}};
    analysis.functions[0x1014001] = {"other", 0x4001, 257, {0x4001}};
    ir::IRBuilder builder;
    auto project = builder.build(analysis, "test");
    auto cart = ir::build_cart_ir(builder, analysis, "test");
    const auto shared = cart.functions.at("first").block_ids.at(1);
    return project.blocks.size() == 4 && cart.blocks.size() == 3 &&
           shared == cart.functions.at("second").block_ids.at(0) &&
           shared != cart.functions.at("other").block_ids.at(0);
}

static bool check_incremental_emission() {
    AnalysisResult analysis{};
    // Shared entry points, cross-bank aliases, an empty resume block and
    // multiple instructions per block exercise both dispatch and body emission.
    for (BankId bank : {1, 257}) {
        for (uint16_t n = 0; n < 32; ++n) {
            uint16_t start = 0x4000 + 8 * n;
            auto key = AnalysisResult::make_addr(bank, start);
            auto& block = analysis.blocks[key];
            block.bank = bank;
            block.start_address = start;
            block.end_address = start + 8;
            if (n % 2 == 0) {
                block.successors.push_back(key + 8);
                analysis.blocks[key + 8].predecessors.push_back(key);
                analysis.functions[key] = {"entry_" + std::to_string(key), start, bank,
                                           {start, static_cast<uint16_t>(start + 8)}};
            } else if (n != 1) {
                analysis.functions[key] = {"alias_" + std::to_string(key), start, bank, {start}};
            }
            if (n == 1) continue;
            for (auto type : {InstructionType::NOP, InstructionType::LD_R_N,
                              n % 2 ? InstructionType::RET : InstructionType::HALT}) {
                Instruction instr{};
                instr.bank = bank;
                instr.address = start + block.instruction_indices.size();
                instr.type = type;
                instr.length = 1;
                instr.cycles = 4;
                block.instruction_indices.push_back(analysis.instructions.size());
                analysis.instructions.push_back(instr);
            }
        }
    }
    ir::BuilderOptions opts;
    opts.emit_comments = false;
    ir::IRBuilder builder(opts);
    auto eager = ir::build_cart_ir(builder, analysis, "test");
    ir::CartInstructions input;
    auto graph = ir::build_cart_graph(std::move(analysis), "test", input);
    if (input.indices.size() != eager.blocks.size() || graph.blocks.size() != eager.blocks.size())
        return false;
    auto generate = [](const ir::Program& program, const ir::CartInstructions* instructions, int jobs) {
        uint8_t rom[32768]{};
        codegen::GeneratorOptions options;
        options.parallel_codegen_jobs = jobs;
        options.embed_rom_data = false;
        std::vector<std::string> files;
        auto output = codegen::generate_cart_output(program, rom, sizeof rom, options,
            [&](const std::string& name, const std::string& text, bool) {
                files.push_back(name);
                files.push_back(text);
            }, instructions);
        files.push_back(output.source_content);
        files.push_back(output.header_content);
        for (const auto& file : output.extra_files) files.push_back(file.content);
        return files;
    };
    const auto reference = generate(eager, nullptr, 1);
    bool shared_step = false;
    bool alias_dispatch = false;
    bool other_bank_dispatch = false;
    for (const auto& file : reference) {
        if (file.find("if (recomp_cart_step(ctx, 16385, 4)) return;") != std::string::npos)
            shared_step = true;
        // Both banked entry points of each two-block component must use one
        // body. Keep distinct bank IDs even when their low bytes match.
        if (file.find("void alias_") != std::string::npos ||
            file.find("void entry_") != std::string::npos) return false;
        if (file.find("case 1: body_01_4010(ctx);") != std::string::npos)
            alias_dispatch = true;
        if (file.find("case 257: body_101_4010(ctx);") != std::string::npos)
            other_bank_dispatch = true;
    }
    if (!alias_dispatch || !other_bank_dispatch) {
        std::cerr << "Missing direct dispatch to banked bodies\n";
        return false;
    }
    if (!shared_step) {
        std::cerr << "Missing shared instruction epilogue\n";
        return false;
    }
    if (reference != generate(graph, &input, 1) || reference != generate(graph, &input, 4))
        return false;
    for (const auto& entry : graph.blocks) {
        if (!entry.second.instructions.empty()) return false;
    }
    return true;
}

static bool check_shared_block_dispatch_and_local_jump() {
    // Two functions in the same bank share blocks (including an empty resume
    // block with an external predecessor) and a third non-bank-switching body
    // performs a local JP to an in-body block. Verify eager IR and incremental
    // graph produce identical output and keep the DispatchEntry winner.
    AnalysisResult analysis{};
    const BankId bank = 2;

    auto add_instr = [&](BasicBlock& blk, uint16_t addr, InstructionType type, uint16_t imm16 = 0) {
        Instruction instr{};
        instr.bank = bank;
        instr.address = addr;
        instr.type = type;
        instr.length = (type == InstructionType::JP_NN) ? 3 : 1;
        instr.cycles = (type == InstructionType::JP_NN) ? 16 : 4;
        instr.imm16 = imm16;
        blk.instruction_indices.push_back(analysis.instructions.size());
        analysis.instructions.push_back(instr);
    };

    const uint32_t k_ext   = AnalysisResult::make_addr(bank, 0x4100);
    const uint32_t k_a     = AnalysisResult::make_addr(bank, 0x4200);
    const uint32_t k_b     = AnalysisResult::make_addr(bank, 0x4208); // shared, empty resume
    const uint32_t k_c     = AnalysisResult::make_addr(bank, 0x4210); // shared, non-empty
    const uint32_t k_jp_a  = AnalysisResult::make_addr(bank, 0x4300);
    const uint32_t k_jp_b  = AnalysisResult::make_addr(bank, 0x4308);

    // External predecessor block (separate component)
    auto& b_ext = analysis.blocks[k_ext];
    b_ext.bank = bank; b_ext.start_address = 0x4100; b_ext.end_address = 0x4101;
    add_instr(b_ext, 0x4100, InstructionType::RET);
    analysis.functions[k_ext] = {"ext_caller", 0x4100, bank, {0x4100}};

    // Shared component: 0x4200 -> 0x4208 (empty, also has external pred k_ext) -> 0x4210
    auto& b_a = analysis.blocks[k_a];
    b_a.bank = bank; b_a.start_address = 0x4200; b_a.end_address = 0x4208;
    b_a.successors.push_back(k_b);
    add_instr(b_a, 0x4200, InstructionType::NOP);

    auto& b_b = analysis.blocks[k_b];
    b_b.bank = bank; b_b.start_address = 0x4208; b_b.end_address = 0x4210;
    b_b.predecessors.push_back(k_a);
    b_b.predecessors.push_back(k_ext);
    b_b.successors.push_back(k_c);

    auto& b_c = analysis.blocks[k_c];
    b_c.bank = bank; b_c.start_address = 0x4210; b_c.end_address = 0x4212;
    b_c.predecessors.push_back(k_b);
    add_instr(b_c, 0x4210, InstructionType::NOP);
    add_instr(b_c, 0x4211, InstructionType::RET);

    // Two overlapping functions in the same bank: higher entry_address (0x4208)
    // must win in DispatchEntry sort order for shared PCs 0x4208, 0x4210, 0x4211.
    analysis.functions[k_a] = {"low_entry", 0x4200, bank, {0x4200, 0x4208, 0x4210}};
    analysis.functions[k_b] = {"high_entry", 0x4208, bank, {0x4208, 0x4210}};

    // Non-bank-switching body with a local JP to an in-body block (exercises find_block_in_body).
    auto& b_jpa = analysis.blocks[k_jp_a];
    b_jpa.bank = bank; b_jpa.start_address = 0x4300; b_jpa.end_address = 0x4303;
    b_jpa.successors.push_back(k_jp_b);
    add_instr(b_jpa, 0x4300, InstructionType::JP_NN, 0x4308);

    auto& b_jpb = analysis.blocks[k_jp_b];
    b_jpb.bank = bank; b_jpb.start_address = 0x4308; b_jpb.end_address = 0x4309;
    b_jpb.predecessors.push_back(k_jp_a);
    add_instr(b_jpb, 0x4308, InstructionType::RET);

    analysis.functions[k_jp_a] = {"local_jp_fn", 0x4300, bank, {0x4300, 0x4308}};

    ir::BuilderOptions bopts;
    bopts.emit_comments = false;
    ir::IRBuilder builder(bopts);
    auto eager = ir::build_cart_ir(builder, analysis, "test");
    ir::CartInstructions input;
    auto graph = ir::build_cart_graph(std::move(analysis), "test", input);

    auto generate = [](const ir::Program& program, const ir::CartInstructions* instructions,
                       bool native_patch_wrappers) {
        uint8_t rom[65536]{};
        codegen::GeneratorOptions options;
        options.parallel_codegen_jobs = 2;
        options.embed_rom_data = false;
        options.native_patch.enabled = native_patch_wrappers;
        std::vector<std::string> files;
        auto output = codegen::generate_cart_output(program, rom, sizeof rom, options,
            [&](const std::string& name, const std::string& text, bool) {
                files.push_back(name);
                files.push_back(text);
            }, instructions);
        files.push_back(output.source_content);
        files.push_back(output.header_content);
        return files;
    };

    // 1. Direct-body cart mode: eager and incremental must match identically,
    //    and local JP must lower to a direct in-body goto.
    const auto direct_eager = generate(eager, nullptr, false);
    const auto direct_inc = generate(graph, &input, false);
    if (direct_eager != direct_inc) {
        std::cerr << "Direct-body shared-block emission differs from eager IR\n";
        return false;
    }
    bool saw_local_goto = false;
    bool saw_empty_resume = false;
    for (const auto& f : direct_inc) {
        if (f.find("goto loc_02_4308;") != std::string::npos) saw_local_goto = true;
        if (f.find("case 0x4208: goto loc_02_4208;") != std::string::npos) saw_empty_resume = true;
    }
    if (!saw_local_goto || !saw_empty_resume) {
        std::cerr << "Missing local JP goto or empty-block resume case\n";
        return false;
    }

    // 2. Wrapper-preserving mode (native_patch enabled, debug_mode false):
    //    exercises fast_cart_dispatch with wrapper names visible in dispatch
    //    so we can verify high_entry wins over low_entry at shared PC 0x4210.
    const auto wrap_eager = generate(eager, nullptr, true);
    const auto wrap_inc = generate(graph, &input, true);
    if (wrap_eager != wrap_inc) {
        std::cerr << "Wrapper-mode shared-block emission differs from eager IR\n";
        return false;
    }
    bool saw_winner = false;
    for (const auto& f : wrap_inc) {
        const auto pos = f.find("case 0x4210:");
        if (pos != std::string::npos) {
            const auto snippet = f.substr(pos, 160);
            if (snippet.find("case 2: high_entry(ctx);") != std::string::npos &&
                snippet.find("low_entry(ctx);") == std::string::npos) {
                saw_winner = true;
            }
        }
    }
    if (!saw_winner) {
        std::cerr << "Dispatch table did not keep DispatchEntry winner at shared PC 0x4210\n";
        return false;
    }
    return true;
}

int main() {
    if (!check_incremental_emission()) {
        std::cerr << "Incremental cart emission differs from eager IR\n";
        return 1;
    }
    if (!check_shared_block_dispatch_and_local_jump()) {
        std::cerr << "Shared-block dispatch / local-jump regression check failed\n";
        return 1;
    }
    if (!check_block_sharing()) {
        std::cerr << "Incorrect sharing of banked IR blocks\n";
        return 1;
    }
    ir::Program program{};
    auto add_function = [&](const std::string& name, BankId bank, uint16_t address) -> ir::BasicBlock& {
        auto id = program.create_block(bank, address);
        program.functions[name] = {name, bank, address, {id}};
        auto& block = program.blocks.at(id);
        block.end_address = address + 1;
        block.instructions.push_back(ir::IRInstruction::make_nop(bank, address));
        return block;
    };

    // Name order selects the first alias. Bank 257 must stay distinct from bank 1.
    add_function("vector_alias", 0, 8);
    add_function("custom_restart", 0, 8);
    add_function("other_bank", 1, 0x4001);
    add_function("custom_target", 257, 0x4001);
    auto& caller = add_function("caller", 257, 0x4000);
    auto& rst = caller.instructions.front();
    rst.opcode = ir::Opcode::RST;
    rst.dst.value.rst_vec = 8;

    auto generate = [&] {
        uint8_t rom[32768]{};
        auto output = codegen::generate_output(program, rom, sizeof rom, {});
        std::string source;
        for (const auto& file : output.extra_files) {
            if (file.filename.find("_funcs_") != std::string::npos) source += file.content;
        }
        return source;
    };

    auto source = generate();
    if (source.find("    custom_restart(ctx);") == std::string::npos ||
        source.find("/* fallthrough to function */\n    custom_target(ctx);") == std::string::npos) {
        std::cerr << "Incorrect RST or banked fallthrough target\n";
        return 1;
    }

    // A new generation must not retain targets from the previous program.
    program.functions.erase("custom_target");
    program.functions.erase("custom_restart");
    program.functions.erase("vector_alias");
    source = generate();
    if (source.find("/* Fallback to dispatcher */") == std::string::npos ||
        source.find("fallthrough to unanalyzed code at 0x4001 in bank 257") == std::string::npos) {
        std::cerr << "Missing fallback for unresolved target\n";
        return 1;
    }

    // Cross multiple batches and compare the ordered translation units against
    // the standalone emitter, including the last partial batch.
    for (int i = 0; i < 4200; ++i) {
        add_function("banked_" + std::to_string(i), 3, 0x4000 + i);
    }
    uint8_t rom[32768]{};
    codegen::GeneratorOptions options;
    // Compare chunk ordering and declarations without the cart timing helper.
    options.debug_mode = true;
    options.emit_cycle_counting = false;
    options.parallel_codegen_jobs = 3;
    options.embed_rom_data = false;
    auto project = codegen::generate_output(program, rom, sizeof rom, options);
    struct Chunk {
        std::string filename;
        std::string content;
        bool functions;
    };
    std::vector<Chunk> chunks;
    auto cart = codegen::generate_cart_output(program, rom, sizeof rom, options,
        [&](const std::string& name, const std::string& text, bool functions) {
            chunks.push_back({name, text, functions});
        });
    size_t index = 0;
    bool saw_subset = false;
    bool saw_dispatch = false;
    bool saw_fallthrough = false;
    for (const auto& file : project.extra_files) {
        if (!file.is_source) continue;
        if (index >= chunks.size() || chunks[index].filename != file.filename ||
            chunks[index].functions != (file.filename.find("_funcs_") != std::string::npos)) {
            std::cerr << "Stream differs at " << file.filename << "\n";
            return 1;
        }
        // Only the declarations between the include and the body may differ.
        const auto& chunk = chunks[index];
        const auto separator = file.content.find("\n\n");
        if (separator == std::string::npos) return 1;
        const auto offset = separator + 2;
        if (chunk.content.substr(0, offset) != file.content.substr(0, offset)) return 1;
        std::string_view text(chunk.content);
        text.remove_prefix(offset);
        std::set<std::string> declarations;
        while (text.starts_with("void ")) {
            auto line = text.substr(0, text.find('\n'));
            if (!line.ends_with("(GBContext* ctx);")) break;
            std::string name(line.substr(5, line.find('(') - 5));
            if (!declarations.insert(name).second) return 1;
            text.remove_prefix(line.size() + 1);
        }
        if (text != std::string_view(file.content).substr(offset)) return 1;
        // Check both directions, including calls across a chunk boundary.
        std::set<std::string> expected;
        for (size_t pos = 0; (pos = text.find("(ctx);", pos)) != std::string_view::npos; pos += 6) {
            const auto start = text.find_last_of(" \t\n", pos) + 1;
            std::string name(text.substr(start, pos - start));
            if (program.functions.count(name)) expected.insert(name);
        }
        if (declarations != expected) {
            std::cerr << "Incorrect declarations in " << file.filename << "\n";
            return 1;
        }
        if (chunk.functions && !declarations.empty() && declarations.size() < 4200) saw_subset = true;
        if (!chunk.functions && declarations.count("banked_0")) saw_dispatch = true;
        if (chunk.functions && declarations.count("banked_1")) saw_fallthrough = true;
        ++index;
    }
    if (!saw_subset || !saw_dispatch || !saw_fallthrough) return 1;
    if (!index || index != chunks.size() || cart.source_content != project.source_content ||
        !cart.rom_data_content.empty() || !cart.main_content.empty()) {
        std::cerr << "Unexpected cart output\n";
        return 1;
    }
    for (const auto& file : cart.extra_files) {
        if (file.content.find("void banked_") != std::string::npos) return 1;
        if (file.is_source || file.filename.ends_with("_metadata.json") ||
            file.filename.ends_with("_native.h")) return 1;
    }
}
