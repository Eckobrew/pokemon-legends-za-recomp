// Skippable and resumable first-run shader and compute pipeline warm-up on Vulkan.
// Checkpoint state is persisted in <DM_ROOT>/shader_prep.state together with vk_pipeline_cache.bin.
#include "gfx_vk.h"
#include <CommonCrypto/CommonDigest.h>
#include <android/native_window.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define SP_MAGIC "NX2ASP01"
#define SP_CHECKPOINT_INTERVAL 250u

extern ANativeWindow *dm_front_window(void);
extern void vk_shader_prep_entry(uint64_t key, uint32_t stage);

typedef struct {
    char magic[8];
    char id_hex[65];
    uint32_t done;
    uint32_t total;
    uint32_t completed;
} sp_state;

static _Atomic int g_sp_active;
static _Atomic int g_sp_skip;
static _Atomic uint32_t g_sp_next;
static _Atomic uint32_t g_sp_done;
static _Atomic uint32_t g_sp_total;
static _Atomic uint32_t g_sp_completed;
static _Atomic int g_sp_reset_req;
static char g_sp_path[1024];
static char g_sp_id[65];
static float g_btn_rect[4] = {0.30f, 0.60f, 0.70f, 0.78f};
static pthread_mutex_t g_sp_btn_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_sp_io_mu = PTHREAD_MUTEX_INITIALIZER;

static uint64_t sp_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)ts.tv_nsec / 1000000ull;
}

static void sp_identity(char out_hex[65], uint32_t shader_count) {
    uint8_t bhash[32], digest[32];
    vk_shaders_bundle_hash(bhash);
    CC_SHA256_CTX hc;
    CC_SHA256_Init(&hc);
    CC_SHA256_Update(&hc, bhash, sizeof bhash);
    CC_SHA256_Update(&hc, &shader_count, sizeof shader_count);
    CC_SHA256_Update(&hc, &V.props.vendorID, sizeof V.props.vendorID);
    CC_SHA256_Update(&hc, &V.props.deviceID, sizeof V.props.deviceID);
    CC_SHA256_Update(&hc, &V.props.driverVersion, sizeof V.props.driverVersion);
    CC_SHA256_Update(&hc, V.props.pipelineCacheUUID, sizeof V.props.pipelineCacheUUID);
    CC_SHA256_Final(digest, &hc);
    static const char H[] = "0123456789abcdef";
    for (int i = 0; i < 32; i++) {
        out_hex[i * 2] = H[digest[i] >> 4];
        out_hex[i * 2 + 1] = H[digest[i] & 15];
    }
    out_hex[64] = '\0';
}

static int sp_load(const char *path, sp_state *st) {
    memset(st, 0, sizeof *st);
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    int ok = fscanf(f, "%8s %64s %u %u %u", st->magic, st->id_hex, &st->done, &st->total, &st->completed) == 5 &&
             !strcmp(st->magic, SP_MAGIC);
    fclose(f);
    return ok;
}

static void sp_save_locked(uint32_t done, uint32_t total, uint32_t completed) {
    if (!g_sp_path[0] || !g_sp_id[0]) return;
    char tmp[1032];
    snprintf(tmp, sizeof tmp, "%s.tmp", g_sp_path);
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    fprintf(f, "%s %s %u %u %u\n", SP_MAGIC, g_sp_id, done, total, completed);
    fflush(f);
    fsync(fileno(f));
    fclose(f);
    rename(tmp, g_sp_path);
}

void dm_shader_prep_save_checkpoint(void) {
    if (!atomic_load(&g_sp_active)) return;
    uint32_t done = atomic_load(&g_sp_done), total = atomic_load(&g_sp_total);
    pthread_mutex_lock(&g_sp_io_mu);
    vk_pipeline_cache_save();
    sp_save_locked(done, total, done >= total && total > 0 ? 1u : 0u);
    pthread_mutex_unlock(&g_sp_io_mu);
}

int dm_shader_prep_active(void) { return atomic_load(&g_sp_active); }
void dm_shader_prep_skip(void) { atomic_store(&g_sp_skip, 1); }

void dm_shader_prep_touch(float nx, float ny) {
    if (!atomic_load(&g_sp_active)) return;
    float r[4];
    pthread_mutex_lock(&g_sp_btn_mu);
    memcpy(r, g_btn_rect, sizeof r);
    pthread_mutex_unlock(&g_sp_btn_mu);
    if (nx >= r[0] - 0.04f && nx <= r[2] + 0.04f && ny >= r[1] - 0.05f && ny <= r[3] + 0.05f) {
        atomic_store(&g_sp_skip, 1);
    }
}

void dm_shader_prep_reset(void) {
    atomic_store(&g_sp_reset_req, 1);
    atomic_store(&g_sp_completed, 0);
    const char *root = getenv("DM_ROOT");
    if (!root || !*root) return;
    char path[1024];
    snprintf(path, sizeof path, "%s/shader_prep.state", root);
    unlink(path);
    LOG("[shaders] shader prep checkpoint cleared; next launch will rebuild");
}

const char *dm_shader_prep_status(void) {
    static char buf[48];
    if (atomic_load(&g_sp_reset_req)) return "Rebuild";
    uint32_t total = atomic_load(&g_sp_total), done = atomic_load(&g_sp_done);
    if (atomic_load(&g_sp_completed)) return "Ready (Rebuild)";
    if (total > 0 && done > 0 && done < total) {
        snprintf(buf, sizeof buf, "%u%% (Rebuild)", (unsigned)((uint64_t)done * 100u / total));
        return buf;
    }
    return "Rebuild";
}

typedef struct { uint32_t total; uint32_t start; } sp_work;

static void *sp_worker(void *arg) {
    sp_work *w = arg;
    pthread_setname_np(pthread_self(), "shader prep");
    for (;;) {
        if (atomic_load(&g_sp_skip)) break;
        uint32_t idx = atomic_fetch_add(&g_sp_next, 1);
        if (idx >= w->total) break;
        uint64_t key = 0;
        uint32_t stage = 0;
        if (vk_shader_entry_info(idx, &key, &stage)) {
            vk_shader_prep_entry(key, stage);
        }
        uint32_t d = atomic_fetch_add(&g_sp_done, 1) + 1;
        if (d % SP_CHECKPOINT_INTERVAL == 0 && !atomic_load(&g_sp_skip)) {
            pthread_mutex_lock(&g_sp_io_mu);
            vk_pipeline_cache_save();
            sp_save_locked(d, w->total, 0u);
            pthread_mutex_unlock(&g_sp_io_mu);
        }
    }
    return NULL;
}

void dm_shader_prep_run(void) {
    const char *en = getenv("DM_SHADER_PREP");
    if (!en || !atoi(en)) return;
    if (getenv("DM_GL_ACTIVE")) return;
    const char *root = getenv("DM_ROOT");
    if (!root || !*root) return;
    vk_init();
    uint32_t total = vk_shader_count();
    if (!total) { LOG("[shaders] shader prep skipped: no shaders in bundle"); return; }
    snprintf(g_sp_path, sizeof g_sp_path, "%s/shader_prep.state", root);
    sp_identity(g_sp_id, total);
    sp_state st;
    uint32_t start = 0;
    if (sp_load(g_sp_path, &st) && !strcmp(st.id_hex, g_sp_id) && st.total == total) {
        if (st.completed) {
            atomic_store(&g_sp_done, total);
            atomic_store(&g_sp_total, total);
            atomic_store(&g_sp_completed, 1);
            LOG("[shaders] shader prep already complete (%u shaders, %s)", total, vk_active_driver_label());
            return;
        }
        if (st.done > 0 && st.done < total) start = st.done;
    } else if (st.magic[0]) {
        LOG("[shaders] shader bundle or driver changed; restarting shader prep from 0/%u", total);
    }
    // Wait briefly for the NativeActivity surface to come up so progress is visible.
    for (int i = 0; i < 60 && !dm_front_window(); i++) usleep(50000);
    atomic_store(&g_sp_skip, 0);
    atomic_store(&g_sp_next, start);
    atomic_store(&g_sp_done, start);
    atomic_store(&g_sp_total, total);
    atomic_store(&g_sp_completed, 0);
    atomic_store(&g_sp_active, 1);
    long nc = sysconf(_SC_NPROCESSORS_ONLN);
    int nt = nc > 2 ? (int)(nc / 2) : 1;
    if (nt > 4) nt = 4;
    if (nt < 1) nt = 1;
    LOG("[shaders] %s shader prep: %u / %u on %d workers (%s)", start ? "resuming" : "starting", start, total, nt, vk_active_driver_label());
    sp_work work = {total, start};
    pthread_t th[4];
    int started = 0;
    for (int i = 0; i < nt; i++) {
        if (pthread_create(&th[started], NULL, sp_worker, &work) == 0) started++;
    }
    uint64_t t0 = sp_now_ms();
    char sub[128], detail[160];
    snprintf(sub, sizeof sub, "%s  |  %s", vk_active_driver_label(), V.props.deviceName);
    const char *title = start ? "RESUMING SHADER BUILD" : "BUILDING SHADERS";
    while (atomic_load(&g_sp_done) < total && !atomic_load(&g_sp_skip)) {
        uint32_t d = atomic_load(&g_sp_done);
        uint32_t delta = d > start ? d - start : 0;
        uint64_t elapsed_ms = sp_now_ms() - t0;
        uint32_t pct = (uint32_t)((uint64_t)d * 100u / total);
        if (delta >= 20 && elapsed_ms > 500) {
            uint64_t eta_s = ((uint64_t)(total - d) * elapsed_ms) / ((uint64_t)delta * 1000ull);
            snprintf(detail, sizeof detail, "%u / %u  (%u%%)  ETA %llus", d, total, pct, (unsigned long long)eta_s);
        } else {
            snprintf(detail, sizeof detail, "%u / %u  (%u%%)", d, total, pct);
        }
        float rect[4];
        if (vk_progress_present(title, sub, detail, (float)d / (float)total, "SKIP (RESUME LATER)", rect)) {
            pthread_mutex_lock(&g_sp_btn_mu);
            memcpy(g_btn_rect, rect, sizeof rect);
            pthread_mutex_unlock(&g_sp_btn_mu);
        }
        usleep(50000);
    }
    for (int i = 0; i < started; i++) pthread_join(th[i], NULL);
    uint32_t final_done = atomic_load(&g_sp_done);
    int skipped = atomic_load(&g_sp_skip) != 0 && final_done < total;
    uint32_t completed = (!skipped && final_done >= total) ? 1u : 0u;
    pthread_mutex_lock(&g_sp_io_mu);
    vk_pipeline_cache_save();
    sp_save_locked(final_done, total, completed);
    pthread_mutex_unlock(&g_sp_io_mu);
    atomic_store(&g_sp_completed, completed);
    atomic_store(&g_sp_active, 0);
    vk_progress_done();
    LOG("[shaders] shader prep %s at %u / %u (%.1f s)", skipped ? "paused (resumable)" : "complete", final_done, total, (sp_now_ms() - t0) / 1000.0);
}
