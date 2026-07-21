/*
 * Native PTY support: creates a pseudo-terminal and forks a subprocess
 * (typically a shell) attached to it. Based on standard forkpty(3).
 */
#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <pty.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static char *dup_jstring(JNIEnv *env, jstring str) {
    if (str == NULL) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, str, NULL);
    if (utf == NULL) return NULL;
    char *result = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, str, utf);
    return result;
}

static char **dup_jstring_array(JNIEnv *env, jobjectArray array) {
    if (array == NULL) return NULL;
    jsize len = (*env)->GetArrayLength(env, array);
    char **result = calloc((size_t) len + 1, sizeof(char *));
    if (result == NULL) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring element = (jstring) (*env)->GetObjectArrayElement(env, array, i);
        result[i] = dup_jstring(env, element);
        (*env)->DeleteLocalRef(env, element);
    }
    result[len] = NULL;
    return result;
}

JNIEXPORT jint JNICALL
Java_com_fonde_terminal_TermPty_createSubprocess(JNIEnv *env, jclass clazz,
                                                 jstring j_cmd, jobjectArray j_args,
                                                 jobjectArray j_env, jstring j_cwd,
                                                 jint rows, jint cols,
                                                 jintArray j_pid_out) {
    (void) clazz;

    /* Extract everything from the JVM BEFORE forking: JNI calls are not
     * safe in the child of a multi-threaded process. */
    char *cmd = dup_jstring(env, j_cmd);
    char **argv = dup_jstring_array(env, j_args);
    char **envp = dup_jstring_array(env, j_env);
    char *cwd = dup_jstring(env, j_cwd);

    struct winsize ws = {
            .ws_row = (unsigned short) rows,
            .ws_col = (unsigned short) cols,
    };

    int ptm = -1;
    pid_t pid = forkpty(&ptm, NULL, NULL, &ws);
    if (pid < 0) {
        free(cmd);
        free(cwd);
        return -1;
    }

    if (pid == 0) {
        /* Child: restore default signal handlers the JVM may have blocked. */
        sigset_t signals_to_unblock;
        sigfillset(&signals_to_unblock);
        sigprocmask(SIG_UNBLOCK, &signals_to_unblock, NULL);
        for (int i = 1; i < NSIG; i++) signal(i, SIG_DFL);

        if (cwd != NULL && chdir(cwd) != 0) {
            /* Fall back to / rather than dying. */
            chdir("/");
        }
        if (envp != NULL) {
            execve(cmd, argv, envp);
        } else {
            execv(cmd, argv);
        }
        fprintf(stderr, "exec(\"%s\") failed: %s\r\n", cmd, strerror(errno));
        _exit(127);
    }

    /* Parent. */
    free(cmd);
    free(cwd);
    if (argv != NULL) {
        for (char **p = argv; *p; p++) free(*p);
        free(argv);
    }
    if (envp != NULL) {
        for (char **p = envp; *p; p++) free(*p);
        free(envp);
    }

    jint pid_int = (jint) pid;
    (*env)->SetIntArrayRegion(env, j_pid_out, 0, 1, &pid_int);
    return ptm;
}

JNIEXPORT void JNICALL
Java_com_fonde_terminal_TermPty_setPtyWindowSize(JNIEnv *env, jclass clazz,
                                                 jint fd, jint rows, jint cols) {
    (void) env;
    (void) clazz;
    struct winsize ws = {
            .ws_row = (unsigned short) rows,
            .ws_col = (unsigned short) cols,
    };
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_fonde_terminal_TermPty_waitFor(JNIEnv *env, jclass clazz, jint pid) {
    (void) env;
    (void) clazz;
    int status = 0;
    if (waitpid((pid_t) pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return -WTERMSIG(status);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_fonde_terminal_TermPty_sendSignal(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void) env;
    (void) clazz;
    kill((pid_t) pid, sig);
}
