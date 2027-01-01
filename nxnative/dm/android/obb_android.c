// Streaming 64-bit OBB unpacker (format NX2AOBB1) for standalone Android ports.
// Uses zlib crc32() and a 4 MiB streaming buffer so 6+ GiB archives unpack with minimal RAM.
#include "obb_android.h"
#include <dirent.h>
#include <errno.h>
#include <android/log.h>
#include <fcntl.h>
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>
#include "dm.h"

#define OBB_MAGIC "NX2AOBB1"
#define OBB_FORMAT_VER 1u
#define OBB_BUF_SIZE (4u * 1024u * 1024u)
#define OBB_STAMP ".obb-installed.json"

static uint16_t rd_u16(const uint8_t *p) { return (uint16_t)(p[0] | ((uint16_t)p[1] << 8)); }
static uint32_t rd_u32(const uint8_t *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint64_t rd_u64(const uint8_t *p) { return (uint64_t)rd_u32(p) | ((uint64_t)rd_u32(p + 4) << 32); }

static int read_exact(int fd, uint8_t *buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = read(fd, buf + got, n - got);
        if (r < 0) { if (errno == EINTR) continue; return -1; }
        if (r == 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int write_exact(int fd, const uint8_t *buf, size_t n) {
    size_t put = 0;
    while (put < n) {
        ssize_t w = write(fd, buf + put, n - put);
        if (w < 0) { if (errno == EINTR) continue; return -1; }
        put += (size_t)w;
    }
    return 0;
}

static int safe_rel_path(const char *rel) {
    if (!rel || !rel[0] || rel[0] == '/' || strchr(rel, '\\')) return 0;
    const char *p = rel;
    while (*p) {
        if (p[0] == '.' && p[1] == '.' && (p[2] == '/' || p[2] == '\0')) return 0;
        const char *sl = strchr(p, '/');
        if (!sl) break;
        p = sl + 1;
    }
    return 1;
}

static void mkdirs(const char *path) {
    char tmp[1024];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0775);
            *p = '/';
        }
    }
    mkdir(tmp, 0775);
}

static int find_best_obb(const char *obb_dir, char *out_path, size_t cap, char *out_name, size_t ncap, uint32_t *out_ver) {
    DIR *d = opendir(obb_dir);
    if (!d) return 0;
    struct dirent *de;
    int found = 0;
    uint32_t best_ver = 0;
    while ((de = readdir(d))) {
        const char *nm = de->d_name;
        if (strncmp(nm, "main.", 5) != 0) continue;
        size_t len = strlen(nm);
        if (len < 10 || strcmp(nm + len - 4, ".obb") != 0) continue;
        char *end = NULL;
        unsigned long ver = strtoul(nm + 5, &end, 10);
        if (!end || *end != '.') continue;
        if (!found || (uint32_t)ver > best_ver) {
            found = 1;
            best_ver = (uint32_t)ver;
            snprintf(out_name, ncap, "%s", nm);
            snprintf(out_path, cap, "%s/%s", obb_dir, nm);
        }
    }
    closedir(d);
    if (found && out_ver) *out_ver = best_ver;
    return found;
}

static int stamp_matches(const char *root, const char *obb_name, uint64_t obb_size, int64_t obb_mtime) {
    char path[1024], buf[1024];
    snprintf(path, sizeof path, "%s/%s", root, OBB_STAMP);
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    size_t n = fread(buf, 1, sizeof buf - 1, f);
    fclose(f);
    buf[n] = '\0';
    char want_name[300], want_size[64], want_mtime[64];
    snprintf(want_name, sizeof want_name, "\"file\": \"%s\"", obb_name);
    snprintf(want_size, sizeof want_size, "\"size\": %llu", (unsigned long long)obb_size);
    snprintf(want_mtime, sizeof want_mtime, "\"mtime\": %lld", (long long)obb_mtime);
    if (!strstr(buf, want_name) || !strstr(buf, want_size) || !strstr(buf, want_mtime)) return 0;
    struct stat st;
    snprintf(path, sizeof path, "%s/nx2a-data.json", root);
    if (stat(path, &st) != 0) return 0;
    snprintf(path, sizeof path, "%s/mods", root);
    if (stat(path, &st) != 0 || !S_ISDIR(st.st_mode)) return 0;
    snprintf(path, sizeof path, "%s/shaders.dmsv", root);
    if (stat(path, &st) != 0) return 0;
    return 1;
}

static void write_stamp(const char *root, const char *obb_name, uint64_t obb_size, int64_t obb_mtime, uint32_t ver_code, uint32_t count) {
    char path[1024], tmp[1032];
    snprintf(path, sizeof path, "%s/%s", root, OBB_STAMP);
    snprintf(tmp, sizeof tmp, "%s.tmp", path);
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    fprintf(f, "{\n  \"format\": 1,\n  \"file\": \"%s\",\n  \"size\": %llu,\n  \"mtime\": %lld,\n  \"version_code\": %u,\n  \"files\": %u\n}\n",
            obb_name, (unsigned long long)obb_size, (long long)obb_mtime, ver_code, count);
    fclose(f);
    rename(tmp, path);
}

static void obb_log_exc(JNIEnv *E, const char *where) {
    if (!E || !(*E)->ExceptionCheck(E)) return;
    jthrowable ex = (*E)->ExceptionOccurred(E);
    (*E)->ExceptionClear(E);
    char msg[512] = "unknown Java exception";
    if (ex) {
        jclass tc = (*E)->GetObjectClass(E, ex);
        jmethodID tm = tc ? (*E)->GetMethodID(E, tc, "toString", "()Ljava/lang/String;") : NULL;
        jstring js = tm ? (jstring)(*E)->CallObjectMethod(E, ex, tm) : NULL;
        if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E);
        if (js) {
            const char *u = (*E)->GetStringUTFChars(E, js, NULL);
            if (u) { snprintf(msg, sizeof msg, "%s", u); (*E)->ReleaseStringUTFChars(E, js, u); }
            (*E)->DeleteLocalRef(E, js);
        }
        if (tc) (*E)->DeleteLocalRef(E, tc);
        (*E)->DeleteLocalRef(E, ex);
    }
    LOG("[RED] [obb] %s threw: %s", where, msg);
    __android_log_print(ANDROID_LOG_ERROR, "dmhost", "[obb] %s threw: %s", where, msg);
}

static JNIEnv *obb_attach(ANativeActivity *act, int *attached) {
    *attached = 0;
    if (!act || !act->vm || !act->clazz) {
        LOG("[RED] [obb] obb_attach: missing act/vm/clazz");
        __android_log_print(ANDROID_LOG_ERROR, "dmhost", "[obb] obb_attach: missing act/vm/clazz");
        return NULL;
    }
    JNIEnv *E = NULL;
    if ((*act->vm)->GetEnv(act->vm, (void **)&E, JNI_VERSION_1_6) == JNI_OK) return E;
    jint r = (*act->vm)->AttachCurrentThread(act->vm, &E, NULL);
    if (r == JNI_OK) {
        *attached = 1;
        return E;
    }
    LOG("[RED] [obb] AttachCurrentThread failed: %d", (int)r);
    __android_log_print(ANDROID_LOG_ERROR, "dmhost", "[obb] AttachCurrentThread failed: %d", (int)r);
    return NULL;
}

static void obb_detach(ANativeActivity *act, int attached) {
    if (attached && act && act->vm) (*act->vm)->DetachCurrentThread(act->vm);
}

static void obb_java_progress(JNIEnv *E, jobject clazz, jmethodID m_prog, int64_t done, int64_t total, const char *label) {
    if (!E || !clazz || !m_prog) return;
    jstring jl = (*E)->NewStringUTF(E, label ? label : "");
    (*E)->CallVoidMethod(E, clazz, m_prog, (jlong)done, (jlong)total, jl);
    if (jl) (*E)->DeleteLocalRef(E, jl);
    obb_log_exc(E, "showObbProgress");
}

static void obb_java_hide(JNIEnv *E, jobject clazz, jmethodID m_hide) {
    if (!E || !clazz || !m_hide) return;
    (*E)->CallVoidMethod(E, clazz, m_hide);
    obb_log_exc(E, "hideObbProgress");
}

int dm_obb_find_pending(ANativeActivity *act, const char *root, dm_obb_job *out) {
    if (!act || !root || !root[0] || !out) return 0;
    memset(out, 0, sizeof *out);
    char obb_dir[640] = "";
    if (act->obbPath && act->obbPath[0]) snprintf(obb_dir, sizeof obb_dir, "%s", act->obbPath);
    if (!obb_dir[0] && act->env && act->clazz) {
        JNIEnv *E = act->env;
        jclass c = (*E)->GetObjectClass(E, act->clazz);
        jmethodID gm = c ? (*E)->GetMethodID(E, c, "getObbDir", "()Ljava/io/File;") : NULL;
        jobject dir = gm ? (*E)->CallObjectMethod(E, act->clazz, gm) : NULL;
        if (dir && !(*E)->ExceptionCheck(E)) {
            jclass cf = (*E)->GetObjectClass(E, dir);
            jmethodID gp = cf ? (*E)->GetMethodID(E, cf, "getAbsolutePath", "()Ljava/lang/String;") : NULL;
            jstring sp = gp ? (*E)->CallObjectMethod(E, dir, gp) : NULL;
            if (sp && !(*E)->ExceptionCheck(E)) {
                const char *utf = (*E)->GetStringUTFChars(E, sp, NULL);
                if (utf) { snprintf(obb_dir, sizeof obb_dir, "%s", utf); (*E)->ReleaseStringUTFChars(E, sp, utf); }
                (*E)->DeleteLocalRef(E, sp);
            }
            if (cf) (*E)->DeleteLocalRef(E, cf);
            (*E)->DeleteLocalRef(E, dir);
        }
        if (c) (*E)->DeleteLocalRef(E, c);
        if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E);
    }
    if (!obb_dir[0]) return 0;
    if (!find_best_obb(obb_dir, out->obb_path, sizeof out->obb_path, out->obb_name, sizeof out->obb_name, &out->obb_ver)) return 0;
    struct stat st;
    if (stat(out->obb_path, &st) != 0) return 0;
    out->obb_size = (uint64_t)st.st_size;
    out->obb_mtime = (int64_t)st.st_mtime;
    if (stamp_matches(root, out->obb_name, out->obb_size, out->obb_mtime)) {
        LOG("[obb] %s already extracted (%llu bytes)", out->obb_name, (unsigned long long)out->obb_size);
        return 0;
    }
    return 1;
}

int dm_obb_run_job(ANativeActivity *act, const char *root, const dm_obb_job *job) {
    if (!root || !root[0] || !job || !job->obb_path[0]) return 0;
    int fd = open(job->obb_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { LOG("[RED] [obb] cannot open %s: %s", job->obb_path, strerror(errno)); return 0; }
    uint8_t hdr[32];
    if (read_exact(fd, hdr, sizeof hdr) != 0 || memcmp(hdr, OBB_MAGIC, 8) != 0) {
        LOG("[RED] [obb] %s is not a valid NX2AOBB1 archive", job->obb_path);
        close(fd);
        return 0;
    }
    uint32_t fmt_ver = rd_u32(hdr + 8), file_count = rd_u32(hdr + 12);
    uint64_t total_bytes = rd_u64(hdr + 16);
    uint32_t ver_code = rd_u32(hdr + 24);
    if (fmt_ver != OBB_FORMAT_VER) {
        LOG("[RED] [obb] %s has unsupported format version %u", job->obb_path, fmt_ver);
        close(fd);
        return 0;
    }
    LOG("[obb] extracting %s (%u files, %.2f GiB, versionCode %u) into %s", job->obb_name, file_count, total_bytes / (1024.0 * 1024.0 * 1024.0), ver_code, root);
    int attached = 0;
    JNIEnv *E = obb_attach(act, &attached);
    jmethodID m_prog = NULL, m_hide = NULL;
    if (E) {
        jclass c = (*E)->GetObjectClass(E, act->clazz);
        if (c) {
            m_prog = (*E)->GetMethodID(E, c, "showObbProgress", "(JJLjava/lang/String;)V");
            if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E);
            m_hide = (*E)->GetMethodID(E, c, "hideObbProgress", "()V");
            if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E);
            (*E)->DeleteLocalRef(E, c);
        }
    }
    uint8_t *buf = malloc(OBB_BUF_SIZE);
    if (!buf) {
        obb_java_hide(E, act ? act->clazz : NULL, m_hide);
        obb_detach(act, attached);
        close(fd);
        return 0;
    }
    uint64_t done_bytes = 0, last_ui = 0;
    int ok = 1;
    obb_java_progress(E, act ? act->clazz : NULL, m_prog, 0, (int64_t)total_bytes, job->obb_name);
    for (uint32_t i = 0; i < file_count; i++) {
        uint8_t eh[16];
        if (read_exact(fd, eh, sizeof eh) != 0) { ok = 0; break; }
        uint16_t plen = rd_u16(eh), flags = rd_u16(eh + 2); (void)flags;
        uint32_t want_crc = rd_u32(eh + 4);
        uint64_t fsz = rd_u64(eh + 8);
        if (!plen || plen >= 512) { ok = 0; break; }
        char rel[512];
        if (read_exact(fd, (uint8_t *)rel, plen) != 0) { ok = 0; break; }
        rel[plen] = '\0';
        if (!safe_rel_path(rel)) { LOG("[RED] [obb] rejected unsafe path: %s", rel); ok = 0; break; }
        char dst[1100], tmp[1112], parent[1100];
        snprintf(dst, sizeof dst, "%s/%s", root, rel);
        snprintf(tmp, sizeof tmp, "%s.part", dst);
        struct stat existing;
        int keep_existing = (!strcmp(rel, "settings.txt") && stat(dst, &existing) == 0);
        if (!keep_existing) {
            snprintf(parent, sizeof parent, "%s", dst);
            char *sl = strrchr(parent, '/');
            if (sl) { *sl = '\0'; mkdirs(parent); }
        }
        int out_fd = keep_existing ? -1 : open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0664);
        if (!keep_existing && out_fd < 0) { LOG("[RED] [obb] cannot create %s: %s", tmp, strerror(errno)); ok = 0; break; }
        uLong crc = crc32(0L, Z_NULL, 0);
        uint64_t left = fsz;
        while (left > 0) {
            size_t chunk = left > OBB_BUF_SIZE ? OBB_BUF_SIZE : (size_t)left;
            if (read_exact(fd, buf, chunk) != 0) { ok = 0; break; }
            crc = crc32(crc, buf, (uInt)chunk);
            if (out_fd >= 0 && write_exact(out_fd, buf, chunk) != 0) { ok = 0; break; }
            left -= chunk;
            done_bytes += chunk;
            if (done_bytes - last_ui >= (16u * 1024u * 1024u)) {
                last_ui = done_bytes;
                char msg[160];
                snprintf(msg, sizeof msg, "%u / %u files  (%.2f / %.2f GB)", i + 1, file_count,
                         done_bytes / (1024.0 * 1024.0 * 1024.0), total_bytes / (1024.0 * 1024.0 * 1024.0));
                obb_java_progress(E, act ? act->clazz : NULL, m_prog, (int64_t)done_bytes, (int64_t)total_bytes, msg);
            }
        }
        if (out_fd >= 0) close(out_fd);
        if (!ok) { if (!keep_existing) unlink(tmp); break; }
        if ((uint32_t)crc != want_crc) {
            LOG("[RED] [obb] CRC32 mismatch on %s (got %08x want %08x)", rel, (uint32_t)crc, want_crc);
            if (!keep_existing) unlink(tmp);
            ok = 0;
            break;
        }
        if (!keep_existing && rename(tmp, dst) != 0) {
            LOG("[RED] [obb] rename %s -> %s failed: %s", tmp, dst, strerror(errno));
            unlink(tmp);
            ok = 0;
            break;
        }
    }
    free(buf);
    close(fd);
    obb_java_hide(E, act ? act->clazz : NULL, m_hide);
    obb_detach(act, attached);
    if (ok) {
        write_stamp(root, job->obb_name, job->obb_size, job->obb_mtime, ver_code ? ver_code : job->obb_ver, file_count);
        LOG("[obb] extracted %u files (%.2f GiB) cleanly", file_count, done_bytes / (1024.0 * 1024.0 * 1024.0));
    }
    return ok;
}

void dm_obb_notify_finished(ANativeActivity *act, int ok) {
    int attached = 0;
    JNIEnv *E = obb_attach(act, &attached);
    if (!E) {
        LOG("[RED] [obb] notify_finished: no JNIEnv");
        __android_log_print(ANDROID_LOG_ERROR, "dmhost", "[obb] notify_finished: no JNIEnv");
        return;
    }
    jclass c = (*E)->GetObjectClass(E, act->clazz);
    obb_log_exc(E, "GetObjectClass");
    jmethodID m = c ? (*E)->GetMethodID(E, c, "onObbFinished", "(Z)V") : NULL;
    obb_log_exc(E, "GetMethodID(onObbFinished)");
    if (m) {
        __android_log_print(ANDROID_LOG_INFO, "dmhost", "[obb] calling onObbFinished(%d)", ok);
        (*E)->CallVoidMethod(E, act->clazz, m, (jboolean)(ok ? JNI_TRUE : JNI_FALSE));
        obb_log_exc(E, "CallVoidMethod(onObbFinished)");
    } else {
        LOG("[RED] [obb] onObbFinished method not found");
        __android_log_print(ANDROID_LOG_ERROR, "dmhost", "[obb] onObbFinished method not found");
    }
    if (c) (*E)->DeleteLocalRef(E, c);
    obb_detach(act, attached);
}
