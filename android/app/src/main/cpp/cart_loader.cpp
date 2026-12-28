#include "cart_loader.h"

#include "recomp_gbrt_bridge.h"

#include <android/log.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#define LOG_TAG "RecompCartLoader"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace recomp {

namespace {

bool ensureDir(const std::string& path) {
    struct stat st {};
    if (stat(path.c_str(), &st) == 0) {
        return S_ISDIR(st.st_mode);
    }
    if (mkdir(path.c_str(), 0700) == 0) {
        return true;
    }
    return errno == EEXIST;
}

std::string sanitizeKey(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    for (char c : raw) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
            (c >= '0' && c <= '9') || c == '-' || c == '_') {
            out.push_back(c);
        } else {
            out.push_back('_');
        }
    }
    if (out.empty()) {
        out = "cart";
    }
    if (out.size() > 64) {
        out.resize(64);
    }
    return out;
}

bool readFileBytes(const std::string& path, std::vector<uint8_t>& out, std::string& err) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) {
        err = "Failed to open ROM file '" + path + "': " + std::strerror(errno);
        return false;
    }
    if (std::fseek(f, 0, SEEK_END) != 0) {
        std::fclose(f);
        err = "Failed to seek ROM file";
        return false;
    }
    long sz = std::ftell(f);
    if (sz <= 0 || sz > (16L * 1024L * 1024L)) {
        std::fclose(f);
        err = "Invalid ROM file size";
        return false;
    }
    std::rewind(f);
    out.resize(static_cast<size_t>(sz));
    if (std::fread(out.data(), 1, out.size(), f) != out.size()) {
        std::fclose(f);
        out.clear();
        err = "Short read while loading ROM file";
        return false;
    }
    std::fclose(f);
    return true;
}

uint64_t findNextGeneration(const std::string& cart_dir) {
    uint64_t max_gen = 0;
    DIR* dir = opendir(cart_dir.c_str());
    if (!dir) return 1;
    while (struct dirent* ent = readdir(dir)) {
        unsigned long long gen = 0;
        if (std::sscanf(ent->d_name, "cart.g%llu.so", &gen) == 1) {
            if (gen > max_gen) {
                max_gen = static_cast<uint64_t>(gen);
            }
        }
    }
    closedir(dir);
    return max_gen + 1;
}

} // namespace

CartLoader::CartLoader(std::string app_files_dir)
    : app_files_dir_(std::move(app_files_dir)) {}

CartLoader::~CartLoader() {
    unload();
}

void CartLoader::cleanupOldGenerations(const std::string& cart_dir, const std::string& keep_path) {
    DIR* dir = opendir(cart_dir.c_str());
    if (!dir) return;
    while (struct dirent* ent = readdir(dir)) {
        std::string name = ent->d_name;
        if (name == "." || name == "..") continue;
        if (name.rfind("cart.g", 0) == 0) {
            std::string full = cart_dir + "/" + name;
            if (full != keep_path) {
                unlink(full.c_str());
            }
        }
    }
    closedir(dir);
}

bool CartLoader::stageReadOnlySo(const std::string& src_path,
                                 const std::string& cart_key,
                                 std::string& out_staged_path,
                                 std::string& out_error) {
    const std::string carts_root = app_files_dir_ + "/carts";
    if (!ensureDir(carts_root)) {
        out_error = "Failed to create app-private carts directory";
        return false;
    }

    const std::string cart_dir = carts_root + "/" + sanitizeKey(cart_key);
    if (!ensureDir(cart_dir)) {
        out_error = "Failed to create cart directory: " + cart_dir;
        return false;
    }

    const uint64_t gen = findNextGeneration(cart_dir);
    const std::string final_path = cart_dir + "/cart.g" + std::to_string(gen) + ".so";
    const std::string tmp_path = final_path + ".tmp";

    int in_fd = open(src_path.c_str(), O_RDONLY);
    if (in_fd < 0) {
        out_error = "Failed to open source cart .so '" + src_path + "': " + std::strerror(errno);
        return false;
    }

    int out_fd = open(tmp_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (out_fd < 0) {
        close(in_fd);
        out_error = "Failed to create staging file '" + tmp_path + "': " + std::strerror(errno);
        return false;
    }

    uint8_t buf[32768];
    ssize_t nread;
    bool copy_ok = true;
    while ((nread = read(in_fd, buf, sizeof(buf))) > 0) {
        ssize_t written = 0;
        while (written < nread) {
            ssize_t w = write(out_fd, buf + written, static_cast<size_t>(nread - written));
            if (w <= 0) {
                copy_ok = false;
                break;
            }
            written += w;
        }
        if (!copy_ok) break;
    }
    if (nread < 0) {
        copy_ok = false;
    }

    if (copy_ok && fsync(out_fd) != 0) {
        copy_ok = false;
    }
    close(in_fd);
    close(out_fd);

    if (!copy_ok) {
        unlink(tmp_path.c_str());
        out_error = "I/O error while staging cart .so into app-private storage";
        return false;
    }

    if (rename(tmp_path.c_str(), final_path.c_str()) != 0) {
        unlink(tmp_path.c_str());
        out_error = std::string("Atomic rename failed: ") + std::strerror(errno);
        return false;
    }

    /* Android 14+ (API 34+) Safer Dynamic Code Loading: MUST be read-only BEFORE dlopen() */
    if (chmod(final_path.c_str(), 0444) != 0) {
        unlink(final_path.c_str());
        out_error = std::string("chmod(0444) failed before dlopen: ") + std::strerror(errno);
        return false;
    }

    cleanupOldGenerations(cart_dir, final_path);
    out_staged_path = final_path;
    return true;
}

bool CartLoader::load(const std::string& source_so_path,
                      const std::string& external_rom_path,
                      const std::string& cart_key,
                      std::string& out_error) {
    unload();

    std::string staged_path;
    if (!stageReadOnlySo(source_so_path, cart_key, staged_path, out_error)) {
        LOGE("Staging failed: %s", out_error.c_str());
        return false;
    }

    LOGI("Opening read-only cart module: %s", staged_path.c_str());
    void* handle = dlopen(staged_path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        const char* dl_err = dlerror();
        out_error = std::string("dlopen() failed: ") + (dl_err ? dl_err : "unknown error");
        LOGE("%s", out_error.c_str());
        return false;
    }

    auto get_desc = reinterpret_cast<RecompCartGetDescriptorFn>(
        dlsym(handle, RECOMP_CART_ENTRY_SYMBOL));
    if (!get_desc) {
        const char* dl_err = dlerror();
        out_error = std::string("Missing entry symbol ") + RECOMP_CART_ENTRY_SYMBOL + ": " +
                    (dl_err ? dl_err : "not found");
        dlclose(handle);
        LOGE("%s", out_error.c_str());
        return false;
    }

    const RecompCartDescriptor* desc = get_desc();
    std::vector<uint8_t> rom_bytes;
    uint8_t rom_sha[32] = {0};
    const uint8_t* expected_sha = nullptr;
    uint64_t expected_size = 0;

    if (!external_rom_path.empty()) {
        if (!readFileBytes(external_rom_path, rom_bytes, out_error)) {
            dlclose(handle);
            LOGE("%s", out_error.c_str());
            return false;
        }
        recomp_sha256(rom_bytes.data(), rom_bytes.size(), rom_sha);
        expected_sha = rom_sha;
        expected_size = static_cast<uint64_t>(rom_bytes.size());
    }

    char val_err[256] = {0};
    int val_rc = recomp_cart_validate_descriptor(
        desc, expected_sha, expected_size, val_err, sizeof(val_err));
    if (val_rc != RECOMP_CART_OK) {
        out_error = val_err[0] ? val_err : "Cart descriptor ABI validation failed";
        dlclose(handle);
        LOGE("ABI validation failed (%d): %s", val_rc, out_error.c_str());
        return false;
    }

    if (rom_bytes.empty()) {
        if (!desc->embedded_rom || desc->rom_size == 0) {
            out_error = "ROM-less cart module requires a matching .gb/.gbc ROM file";
            dlclose(handle);
            LOGE("%s", out_error.c_str());
            return false;
        }
        recomp_sha256(desc->embedded_rom, static_cast<size_t>(desc->rom_size), rom_sha);
        if (std::memcmp(rom_sha, desc->rom_sha256, 32) != 0) {
            out_error = "Embedded ROM checksum mismatch inside cart module";
            dlclose(handle);
            LOGE("%s", out_error.c_str());
            return false;
        }
        rom_bytes.assign(desc->embedded_rom, desc->embedded_rom + desc->rom_size);
    }

    loaded_.dl_handle = handle;
    loaded_.descriptor = desc;
    loaded_.staged_so_path = staged_path;
    loaded_.rom_bytes = std::move(rom_bytes);

    LOGI("Loaded cart '%s' (id=%s, size=%llu, cgb=0x%02X, battery=%u, rtc=%u)",
         desc->title, desc->cart_id,
         static_cast<unsigned long long>(desc->rom_size),
         static_cast<unsigned>(desc->cgb_flag),
         static_cast<unsigned>(desc->has_battery),
         static_cast<unsigned>(desc->has_rtc));
    return true;
}

void CartLoader::unload() {
    recomp_gbrt_bind_cart(nullptr);
    loaded_.rom_bytes.clear();
    loaded_.descriptor = nullptr;
    if (loaded_.dl_handle) {
        dlclose(loaded_.dl_handle);
        loaded_.dl_handle = nullptr;
    }
    loaded_.staged_so_path.clear();
}

} // namespace recomp
