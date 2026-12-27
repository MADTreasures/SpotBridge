/*
 * Compatibility shims for old Android versions.
 *
 * The Rust standard library and its ecosystem assume Android 5.0 (API 21) or newer.
 * Only a handful of C library functions they import are missing on Android 4.x; they are
 * provided here so that the library loads and runs on Android 4.0 (API 14) and up. All shims have
 * hidden visibility: they are used by this library only and never leak into the process.
 */
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <malloc.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <unistd.h>

#define SHIM __attribute__((visibility("hidden")))

/* API 21. A plain system call wrapper; the kernel has had it since 2.6.27. */
SHIM int epoll_create1(int flags) {
    return (int)syscall(__NR_epoll_create1, flags);
}

/* API 16. memalign() has always been there and its result may be passed to free(). */
SHIM int posix_memalign(void **out, size_t alignment, size_t size) {
    if (alignment < sizeof(void *) || (alignment & (alignment - 1)) != 0) {
        return EINVAL;
    }
    void *p = memalign(alignment, size);
    if (p == NULL) {
        return ENOMEM;
    }
    *out = p;
    return 0;
}

/*
 * dlsym(RTLD_DEFAULT, ...) is how the Rust standard library and some crates probe for C
 * library functions that may not exist ("getrandom", "getauxval"). Before Android 6.0 the
 * dynamic linker answers such a question by walking every library loaded into the process
 * and crashes with SIGFPE in dlsym_linear_lookup() when one of them has no usable SysV
 * hash table - seen on Android 4.4 whenever the symbol is missing. Everything asked for
 * this way lives in the C library, so on those versions only libc and libdl are searched.
 *
 * All dlsym() calls of this library are routed here by the linker option --wrap=dlsym.
 */
void *__real_dlsym(void *handle, const char *name);

static int old_linker(void) {
    static int answer = -1;
    if (answer < 0) {
        char value[PROP_VALUE_MAX] = "";
        __system_property_get("ro.build.version.sdk", value);
        /* Unknown counts as old: the narrow search is right on every version. */
        answer = atoi(value) < 23;
    }
    return answer;
}

SHIM void *__wrap_dlsym(void *handle, const char *name) {
    if ((handle != RTLD_DEFAULT && handle != RTLD_NEXT) || !old_linker()) {
        return __real_dlsym(handle, name);
    }
    static const char *const libraries[] = {"libc.so", "libdl.so", "libm.so"};
    static void *handles[3];
    for (int i = 0; i < 3; i++) {
        if (handles[i] == NULL) {
            /* Already loaded; this only fetches the handle, which is never closed. */
            handles[i] = dlopen(libraries[i], RTLD_NOW);
        }
        if (handles[i] != NULL) {
            void *symbol = __real_dlsym(handles[i], name);
            if (symbol != NULL) {
                return symbol;
            }
        }
    }
    return NULL;
}

/* What /proc/cpuinfo says about the processor, in the bit layout of AT_HWCAP. */
static unsigned long cpuinfo_hwcap(void) {
    unsigned long result = 0;
#if defined(__arm__)
    static char text[4096];
    int fd = open("/proc/cpuinfo", O_RDONLY);
    if (fd < 0) {
        return 0;
    }
    ssize_t n = read(fd, text, sizeof(text) - 1);
    close(fd);
    if (n <= 0) {
        return 0;
    }
    text[n] = '\0';
    char *line = strstr(text, "Features");
    if (line == NULL) {
        return 0;
    }
    char *end = strchr(line, '\n');
    if (end != NULL) {
        *end = '\0';
    }
    static const struct {
        const char *name;
        unsigned long bit;
    } features[] = {
        {" neon", 1UL << 12}, {" vfpv3", 1UL << 13}, {" vfpv4", 1UL << 16},
        {" idiva", 1UL << 17}, {" idivt", 1UL << 18},
    };
    for (size_t i = 0; i < sizeof(features) / sizeof(features[0]); i++) {
        const char *hit = strstr(line, features[i].name);
        if (hit != NULL) {
            char after = hit[strlen(features[i].name)];
            if (after == ' ' || after == '\0') {
                result |= features[i].bit;
            }
        }
    }
#endif
    return result;
}

/*
 * API 18. Used for CPU feature detection. Older versions get the answer from
 * /proc/self/auxv or, where an app may not read that, from /proc/cpuinfo. An answer of 0
 * only makes the callers pick their portable code paths.
 */
SHIM unsigned long getauxval(unsigned long type) {
    typedef unsigned long (*getauxval_fn)(unsigned long);
    static getauxval_fn real;
    static int looked_up;
    if (!looked_up) {
        real = (getauxval_fn)__wrap_dlsym(RTLD_DEFAULT, "getauxval");
        looked_up = 1;
    }
    if (real != NULL) {
        return real(type);
    }

    int fd = open("/proc/self/auxv", O_RDONLY);
    if (fd >= 0) {
        unsigned long entry[2];
        for (;;) {
            ssize_t n = read(fd, entry, sizeof(entry));
            if (n != (ssize_t)sizeof(entry) || entry[0] == 0) {
                break;
            }
            if (entry[0] == type) {
                close(fd);
                return entry[1];
            }
        }
        close(fd);
    }
    return type == 16 /* AT_HWCAP */ ? cpuinfo_hwcap() : 0;
}

/*
 * API 21 on 32-bit ARM, where it is only used to symbolise backtraces: stack unwinding
 * itself uses dl_unwind_find_exidx(), which exists everywhere. Without it there are simply
 * no objects to report.
 */
SHIM int dl_iterate_phdr(int (*callback)(struct dl_phdr_info *, size_t, void *), void *data) {
    typedef int (*iterate_fn)(int (*)(struct dl_phdr_info *, size_t, void *), void *);
    static iterate_fn real;
    static int looked_up;
    if (!looked_up) {
        real = (iterate_fn)__wrap_dlsym(RTLD_DEFAULT, "dl_iterate_phdr");
        looked_up = 1;
    }
    return real != NULL ? real(callback, data) : 0;
}
