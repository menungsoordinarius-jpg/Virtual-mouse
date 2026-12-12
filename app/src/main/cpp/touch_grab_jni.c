#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define PT_EVIOCGRAB 0x40044590UL

JNIEXPORT jint JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativeOpenReadOnlyNonBlock(
        JNIEnv *env,
        jobject thiz,
        jstring path) {
    (void) thiz;
    if (path == NULL) {
        return -EINVAL;
    }
    const char *cpath = (*env)->GetStringUTFChars(env, path, NULL);
    if (cpath == NULL) {
        return -ENOMEM;
    }
    int fd = open(cpath, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    int savedErrno = errno;
    (*env)->ReleaseStringUTFChars(env, path, cpath);
    if (fd < 0) {
        return (savedErrno > 0) ? -savedErrno : -EIO;
    }
    return fd;
}

JNIEXPORT jint JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativeIoctlGrab(
        JNIEnv *env,
        jobject thiz,
        jint fd,
        jint grab) {
    (void) env;
    (void) thiz;
    if (fd < 0) {
        return -EBADF;
    }
    unsigned long arg = (grab != 0) ? 1UL : 0UL;
    int rc = ioctl((int) fd, PT_EVIOCGRAB, arg);
    if (rc < 0) {
        int savedErrno = errno;
        return (savedErrno > 0) ? -savedErrno : -EIO;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativePollAndReadEvents(
        JNIEnv *env,
        jobject thiz,
        jint fd,
        jint timeoutMs,
        jlongArray statsOut) {
    (void) thiz;
    if (fd < 0) {
        return -EBADF;
    }

    jlong localStats[4] = {0, 0, 0, 0};

    struct pollfd pfd;
    pfd.fd = (int) fd;
    pfd.events = POLLIN;
    pfd.revents = 0;

    int prc = poll(&pfd, 1, (int) timeoutMs);
    if (prc < 0) {
        int savedErrno = errno;
        if (savedErrno == EINTR) {
            return 0;
        }
        return (savedErrno > 0) ? -savedErrno : -EIO;
    }

    if (prc > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) {
        return -ENODEV;
    }

    if (prc > 0 && (pfd.revents & POLLIN)) {
        struct input_event events[64];
        while (1) {
            ssize_t n = read((int) fd, events, sizeof(events));
            if (n < 0) {
                int savedErrno = errno;
                if (savedErrno == EAGAIN || savedErrno == EWOULDBLOCK) {
                    break;
                }
                if (savedErrno == EINTR) {
                    continue;
                }
                return (savedErrno > 0) ? -savedErrno : -EIO;
            }
            if (n == 0) {
                break;
            }
            size_t count = (size_t) n / sizeof(struct input_event);
            for (size_t i = 0; i < count; i++) {
                localStats[0]++;
                if (events[i].type == EV_SYN && events[i].code == SYN_REPORT) {
                    localStats[1]++;
                } else if (events[i].type == EV_ABS) {
                    localStats[2]++;
                } else if (events[i].type == EV_KEY) {
                    localStats[3]++;
                }
            }
            if ((size_t) n < sizeof(events)) {
                break;
            }
        }
    }

    if (statsOut != NULL && (*env)->GetArrayLength(env, statsOut) >= 4) {
        (*env)->SetLongArrayRegion(env, statsOut, 0, 4, localStats);
    }

    return (jint) localStats[0];
}

JNIEXPORT jint JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativeCloseFd(
        JNIEnv *env,
        jobject thiz,
        jint fd) {
    (void) env;
    (void) thiz;
    if (fd < 0) {
        return -EBADF;
    }
    int rc = close((int) fd);
    if (rc < 0) {
        int savedErrno = errno;
        return (savedErrno > 0) ? -savedErrno : -EIO;
    }
    return 0;
}

JNIEXPORT jstring JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativeGetDeviceName(
        JNIEnv *env,
        jobject thiz,
        jint fd) {
    (void) thiz;
    if (fd < 0) {
        return NULL;
    }
    char name[256];
    memset(name, 0, sizeof(name));
    if (ioctl((int) fd, EVIOCGNAME(sizeof(name) - 1), name) < 0) {
        return NULL;
    }
    name[sizeof(name) - 1] = '\0';
    return (*env)->NewStringUTF(env, name);
}

JNIEXPORT jstring JNICALL
Java_com_sanny_pointertest_TouchGrabNative_nativeStrError(
        JNIEnv *env,
        jobject thiz,
        jint errNum) {
    (void) thiz;
    int absErr = (errNum < 0) ? -errNum : errNum;
    const char *msg = strerror(absErr);
    return (*env)->NewStringUTF(env, msg != NULL ? msg : "Unknown error");
}
