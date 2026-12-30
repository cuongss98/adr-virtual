// Chuyển hướng đường dẫn dữ liệu của Guest sang thư mục ảo của từng instance.
// Hook: open, openat, stat, lstat, access, mkdir, unlink, rename, readlink (libc).
#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdarg.h>
#include <string>
#include <vector>
#include <mutex>
#include <errno.h>
#include "shadowhook.h"

#define TAG "VS-IO"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Rule { std::string from, to; };
std::vector<Rule> g_rules;
std::mutex g_mu; // chỉ khoá khi ghi cấu hình; đọc sau khi install nên bất biến

// Trả về đường dẫn đã ánh xạ vào buf. Khớp theo tiền tố thư mục (đúng ranh giới '/').
const char* redirect(const char* path, std::string& buf) {
    if (!path || path[0] != '/') return path;
    for (const auto& r : g_rules) {
        size_t n = r.from.size();
        if (strncmp(path, r.from.c_str(), n) == 0 && (path[n] == '\0' || path[n] == '/')) {
            buf = r.to + (path + n);
            return buf.c_str();
        }
    }
    return path;
}

// ---- bản gốc ----
int (*orig_openat)(int, const char*, int, ...) = nullptr;
int (*orig_open)(const char*, int, ...) = nullptr;
int (*orig_stat)(const char*, struct stat*) = nullptr;
int (*orig_lstat)(const char*, struct stat*) = nullptr;
int (*orig_access)(const char*, int) = nullptr;
int (*orig_mkdir)(const char*, mode_t) = nullptr;
int (*orig_unlink)(const char*) = nullptr;
int (*orig_rename)(const char*, const char*) = nullptr;
ssize_t (*orig_readlink)(const char*, char*, size_t) = nullptr;

inline mode_t get_mode(int flags, va_list& ap) {
    return (flags & (O_CREAT | O_TMPFILE)) ? (mode_t) va_arg(ap, int) : 0;
}

int my_openat(int dirfd, const char* path, int flags, ...) {
    va_list ap; va_start(ap, flags); mode_t mode = get_mode(flags, ap); va_end(ap);
    std::string b;
    return orig_openat(dirfd, redirect(path, b), flags, mode);
}
int my_open(const char* path, int flags, ...) {
    va_list ap; va_start(ap, flags); mode_t mode = get_mode(flags, ap); va_end(ap);
    std::string b;
    return orig_open(redirect(path, b), flags, mode);
}
int my_stat(const char* p, struct stat* s)  { std::string b; return orig_stat(redirect(p, b), s); }
int my_lstat(const char* p, struct stat* s) { std::string b; return orig_lstat(redirect(p, b), s); }
int my_access(const char* p, int m)         { std::string b; return orig_access(redirect(p, b), m); }
int my_mkdir(const char* p, mode_t m)       { std::string b; return orig_mkdir(redirect(p, b), m); }
int my_unlink(const char* p)                { std::string b; return orig_unlink(redirect(p, b)); }
int my_rename(const char* a, const char* c) {
    std::string b1, b2; return orig_rename(redirect(a, b1), redirect(c, b2));
}
ssize_t my_readlink(const char* p, char* buf, size_t n) {
    std::string b; return orig_readlink(redirect(p, b), buf, n);
}

bool hook(const char* name, void* repl, void** orig) {
    void* stub = shadowhook_hook_sym_name("libc.so", name, repl, orig);
    if (!stub) {
        LOGE("hook %s failed: %s", name, shadowhook_to_errmsg(shadowhook_get_errno()));
        return false;
    }
    return true;
}

std::string jstr(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

} // namespace

extern "C" {

// Kotlin: external fun nativeInstall(rules: Array<String>) ; rules = [from1,to1,from2,to2,...]
JNIEXPORT jboolean JNICALL
Java_com_vspace_native_IORedirect_nativeInstall(JNIEnv* env, jclass, jobjectArray rules) {
    {
        std::lock_guard<std::mutex> l(g_mu);
        g_rules.clear();
        jsize n = env->GetArrayLength(rules);
        for (jsize i = 0; i + 1 < n; i += 2) {
            auto f = (jstring) env->GetObjectArrayElement(rules, i);
            auto t = (jstring) env->GetObjectArrayElement(rules, i + 1);
            std::string from = jstr(env, f), to = jstr(env, t);
            while (from.size() > 1 && from.back() == '/') from.pop_back();
            while (to.size() > 1 && to.back() == '/') to.pop_back();
            g_rules.push_back({from, to});
        }
    }
    if (shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false) != 0) {
        LOGE("shadowhook_init failed");
        return JNI_FALSE;
    }
    bool ok = true;
    ok &= hook("openat",   (void*) my_openat,   (void**) &orig_openat);
    ok &= hook("open",     (void*) my_open,     (void**) &orig_open);
    ok &= hook("stat",     (void*) my_stat,     (void**) &orig_stat);
    ok &= hook("lstat",    (void*) my_lstat,    (void**) &orig_lstat);
    ok &= hook("access",   (void*) my_access,   (void**) &orig_access);
    ok &= hook("mkdir",    (void*) my_mkdir,    (void**) &orig_mkdir);
    ok &= hook("unlink",   (void*) my_unlink,   (void**) &orig_unlink);
    ok &= hook("rename",   (void*) my_rename,   (void**) &orig_rename);
    ok &= hook("readlink", (void*) my_readlink, (void**) &orig_readlink);
    return ok ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
