// Starts ffmpeg with open files handed over as numbered descriptors.
//
// Videos arrive as content:// addresses that only this process may open. ProcessBuilder closes
// every descriptor in the child, so ffmpeg could never read them. Here the child keeps them
// and reads through ffmpeg's "fd:" protocol, which also spares copying the video first.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>

#define FIRST_FD 10
#define PARKING 200

static char **strings(JNIEnv *env, jobjectArray a) {
    jsize n = (*env)->GetArrayLength(env, a);
    char **out = calloc((size_t) n + 1, sizeof(char *));
    for (jsize i = 0; out && i < n; i++) {
        jstring s = (*env)->GetObjectArrayElement(env, a, i);
        const char *c = (*env)->GetStringUTFChars(env, s, NULL);
        out[i] = c ? strdup(c) : NULL;
        if (c) (*env)->ReleaseStringUTFChars(env, s, c);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

static void release(char **a) {
    if (!a) return;
    for (char **p = a; *p; p++) free(*p);
    free(a);
}

// Returns {pid, stdout, stderr}, or {-errno}.
JNIEXPORT jintArray JNICALL
Java_app_kova_Native_start(JNIEnv *env, jobject self, jobjectArray jargs, jobjectArray jenv, jstring jdir, jintArray jfds) {
    (void) self;
    int out[2] = {-1, -1}, err[2] = {-1, -1};
    int fds[16];
    jsize count = (*env)->GetArrayLength(env, jfds);
    jint result[3] = {-EINVAL, -1, -1};
    pid_t pid = -1;
    if (count > 16) goto done;
    (*env)->GetIntArrayRegion(env, jfds, 0, count, fds);

    // Everything that allocates happens before fork. The child may only make plain system calls.
    char **args = strings(env, jargs);
    char **vars = strings(env, jenv);
    const char *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    if (!args || !vars || !dir || pipe2(out, O_CLOEXEC) || pipe2(err, O_CLOEXEC)) {
        result[0] = errno ? -errno : -ENOMEM;
    } else if ((pid = fork()) == 0) {
        int null = open("/dev/null", O_RDONLY);
        // Park the files high up first, so moving one can't overwrite another.
        int moved[18];
        for (int i = 0; i < count; i++) moved[i] = fcntl(fds[i], F_DUPFD_CLOEXEC, PARKING);
        int o = fcntl(out[1], F_DUPFD_CLOEXEC, PARKING), e = fcntl(err[1], F_DUPFD_CLOEXEC, PARKING);
        dup2(null, 0);
        dup2(o, 1);
        dup2(e, 2);
        for (int i = 0; i < count; i++) if (dup2(moved[i], FIRST_FD + i) < 0) _exit(126);
        // Close the app's other descriptors: sockets, databases and the like are none of ffmpeg's business.
        for (int fd = 3; fd < 1024; fd++) if (fd < FIRST_FD || fd >= FIRST_FD + count) close(fd);
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL);
        signal(SIGPIPE, SIG_DFL);
        // Yield to whatever the user is doing on screen.
        setpriority(PRIO_PROCESS, 0, 5);
        if (chdir(dir) == 0) execve(args[0], args, vars);
        _exit(127);
    } else {
        result[0] = pid > 0 ? pid : -errno;
    }
    if (dir) (*env)->ReleaseStringUTFChars(env, jdir, dir);
    release(args);
    release(vars);
    if (out[1] >= 0) close(out[1]);
    if (err[1] >= 0) close(err[1]);
    if (pid > 0) {
        result[1] = out[0];
        result[2] = err[0];
    } else {
        if (out[0] >= 0) close(out[0]);
        if (err[0] >= 0) close(err[0]);
    }
done:;
    jintArray r = (*env)->NewIntArray(env, 3);
    if (r) (*env)->SetIntArrayRegion(env, r, 0, 3, result);
    return r;
}

JNIEXPORT jint JNICALL
Java_app_kova_Native_waitFor(JNIEnv *env, jobject self, jint pid) {
    (void) env; (void) self;
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) if (errno != EINTR) return -errno;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

JNIEXPORT void JNICALL
Java_app_kova_Native_kill(JNIEnv *env, jobject self, jint pid) {
    (void) env; (void) self;
    if (pid > 0) kill(pid, SIGKILL);
}

JNIEXPORT void JNICALL
Java_app_kova_Native_hold(JNIEnv *env, jobject self, jint pid, jboolean on) {
    (void) env; (void) self;
    if (pid > 0) kill(pid, on ? SIGSTOP : SIGCONT);
}
