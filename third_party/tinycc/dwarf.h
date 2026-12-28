/*-
 * Copyright (c) 2007 John Birrell (jb@freebsd.org)
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 * 1. Redistributions of source code must retain the above copyright
 *notice, this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright
 *notice, this list of conditions and the following disclaimer in the
 *documentation and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE AUTHOR AND CONTRIBUTORS ``AS IS'' AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED.IN NO EVENT SHALL THE AUTHOR OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS
 * OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION)
 * HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
 * LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY
 * OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF
 * SUCH DAMAGE.
 */

/* Recomp Boy, 2026-12-28. Numeric identifiers for tccdbg.c and tccrun.c.
 * This local subset replaces the upstream compiler's elfutils header.
 * See UPSTREAM_VERSION.txt for the pinned source revisions.
 */
#ifndef RECOMP_TCC_DWARF_H
#define RECOMP_TCC_DWARF_H

/* FreeBSD elftoolchain, libdwarf/dwarf.h */
#define DW_ATE_boolean                  0x02
#define DW_ATE_float                    0x04
#define DW_ATE_signed                   0x05
#define DW_ATE_signed_char              0x06
#define DW_ATE_unsigned                 0x07
#define DW_ATE_unsigned_char            0x08
#define DW_AT_bit_size                  0x0d
#define DW_AT_byte_size                 0x0b
#define DW_AT_comp_dir                  0x1b
#define DW_AT_const_value               0x1c
#define DW_AT_data_bit_offset           0x6b
#define DW_AT_data_member_location      0x38
#define DW_AT_decl_file                 0x3a
#define DW_AT_decl_line                 0x3b
#define DW_AT_encoding                  0x3e
#define DW_AT_external                  0x3f
#define DW_AT_frame_base                0x40
#define DW_AT_high_pc                   0x12
#define DW_AT_language                  0x13
#define DW_AT_location                  0x02
#define DW_AT_low_pc                    0x11
#define DW_AT_name                      0x03
#define DW_AT_producer                  0x25
#define DW_AT_sibling                   0x01
#define DW_AT_stmt_list                 0x10
#define DW_AT_type                      0x49
#define DW_AT_upper_bound               0x2f
#define DW_CFA_advance_loc              0x40
#define DW_CFA_advance_loc4             0x04
#define DW_CFA_def_cfa                  0x0c
#define DW_CFA_def_cfa_offset           0x0e
#define DW_CFA_def_cfa_register         0x0d
#define DW_CFA_nop                      0x00
#define DW_CFA_offset                   0x80
#define DW_CFA_restore                  0xc0
#define DW_EH_PE_absptr                 0x00
#define DW_EH_PE_datarel                0x30
#define DW_EH_PE_pcrel                  0x10
#define DW_EH_PE_sdata4                 0x0b
#define DW_EH_PE_udata4                 0x03
#define DW_FORM_addr                    0x01
#define DW_FORM_block1                  0x0a
#define DW_FORM_data1                   0x0b
#define DW_FORM_data16                  0x1e
#define DW_FORM_data2                   0x05
#define DW_FORM_data4                   0x06
#define DW_FORM_data8                   0x07
#define DW_FORM_exprloc                 0x18
#define DW_FORM_flag                    0x0c
#define DW_FORM_line_strp               0x1f
#define DW_FORM_ref4                    0x13
#define DW_FORM_sdata                   0x0d
#define DW_FORM_sec_offset              0x17
#define DW_FORM_strp                    0x0e
#define DW_FORM_udata                   0x0f
#define DW_LANG_C11                     0x1d
#define DW_LANG_C99                     0x0c
#define DW_LNE_define_file              0x03
#define DW_LNE_end_sequence             0x01
#define DW_LNE_hi_user                  0xff
#define DW_LNE_set_address              0x02
#define DW_LNS_advance_line             0x03
#define DW_LNS_advance_pc               0x02
#define DW_LNS_const_add_pc             0x08
#define DW_LNS_fixed_advance_pc         0x09
#define DW_LNS_set_epilogue_begin       0x0b
#define DW_LNS_set_file                 0x04
#define DW_LNS_set_prologue_end         0x0a
#define DW_OP_addr                      0x03
#define DW_OP_call_frame_cfa            0x9c
#define DW_OP_fbreg                     0x91
#define DW_OP_reg13                     0x5d
#define DW_OP_reg29                     0x6d
#define DW_OP_reg5                      0x55
#define DW_OP_reg6                      0x56
#define DW_OP_reg8                      0x58
#define DW_TAG_array_type               0x01
#define DW_TAG_base_type                0x24
#define DW_TAG_compile_unit             0x11
#define DW_TAG_enumeration_type         0x04
#define DW_TAG_enumerator               0x28
#define DW_TAG_formal_parameter         0x05
#define DW_TAG_lexical_block            0x0b
#define DW_TAG_member                   0x0d
#define DW_TAG_pointer_type             0x0f
#define DW_TAG_structure_type           0x13
#define DW_TAG_subprogram               0x2e
#define DW_TAG_subrange_type            0x21
#define DW_TAG_subroutine_type          0x15
#define DW_TAG_typedef                  0x16
#define DW_TAG_union_type               0x17
#define DW_TAG_variable                 0x34
#define DW_UT_compile                   0x01

/* Eli Bendersky, pyelftools elftools/dwarf/enums.py (public domain) */
#define DW_EH_PE_signed                 0x08
#define DW_LNCT_directory_index         0x02
#define DW_LNCT_path                    0x01

#endif
