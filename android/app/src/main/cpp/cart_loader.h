#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "recomp_cart_abi.h"

namespace recomp {

struct LoadedCart {
    void* dl_handle = nullptr;
    const RecompCartDescriptor* descriptor = nullptr;
    std::string staged_so_path;
    std::vector<uint8_t> rom_bytes; /* Populated either from external ROM or embedded_rom */
};

class CartLoader {
public:
    explicit CartLoader(std::string app_files_dir);
    ~CartLoader();

    CartLoader(const CartLoader&) = delete;
    CartLoader& operator=(const CartLoader&) = delete;

    /*
     * Stages `source_so_path` into app-private read-only storage:
     *   <filesDir>/carts/<cart_key>/cart.g<N>.so (mode 0444 BEFORE dlopen),
     * calls dlopen(RTLD_NOW | RTLD_LOCAL), resolves recomp_cart_get_descriptor(),
     * validates ABI/layout/ROM SHA-256, and populates `loaded_`.
     *
     * If `external_rom_path` is non-empty, loads ROM bytes from disk and validates
     * against descriptor->rom_sha256 (required for --romless carts).
     */
    bool load(const std::string& source_so_path,
              const std::string& external_rom_path,
              const std::string& cart_key,
              std::string& out_error);

    void unload();

    const LoadedCart* active() const { return loaded_.dl_handle ? &loaded_ : nullptr; }

private:
    bool stageReadOnlySo(const std::string& src_path,
                         const std::string& cart_key,
                         std::string& out_staged_path,
                         std::string& out_error);
    void cleanupOldGenerations(const std::string& cart_dir, const std::string& keep_path);

    std::string app_files_dir_;
    LoadedCart loaded_;
};

} // namespace recomp
