#ifndef NX2A_OBB_ANDROID_H
#define NX2A_OBB_ANDROID_H

#include <android/native_activity.h>
#include <stdint.h>

typedef struct {
    char obb_path[1024];
    char obb_name[256];
    uint64_t obb_size;
    int64_t obb_mtime;
    uint32_t obb_ver;
} dm_obb_job;

int dm_obb_find_pending(ANativeActivity *act, const char *root, dm_obb_job *out);
int dm_obb_run_job(ANativeActivity *act, const char *root, const dm_obb_job *job);
void dm_obb_notify_finished(ANativeActivity *act, int ok);

#endif
