#include <fcntl.h>
#include <jni.h>
#include <linux/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jlong JNICALL
Java_io_github_hhaouala_videosegmenter_MergePanel_storageCreationTime(
        JNIEnv *env, jclass type, jint fd) {
    (void)env;
    (void)type;
    struct statx info = {0};
    if (syscall(SYS_statx, fd, "", AT_EMPTY_PATH, STATX_TYPE | STATX_BTIME, &info) == 0
            && (info.stx_mask & STATX_BTIME) != 0
            && (info.stx_mode & S_IFMT) == S_IFREG
            && info.stx_btime.tv_sec > 0) {
        return (jlong) info.stx_btime.tv_sec * 1000 + info.stx_btime.tv_nsec / 1000000;
    }
    return 0;
}
