#include <errno.h>
#include <fcntl.h>
#include <spawn.h>
#include <stddef.h>
#include <unistd.h>

#if defined(__APPLE__)
#include <crt_externs.h>
#define MARYK_ENVIRON (*_NSGetEnviron())
#else
extern char **environ;
#define MARYK_ENVIRON environ
#endif

/**
 * Spawn through the platform C library so PATH lookup and process creation
 * happen without running Kotlin code in a post-fork child.
 */
static inline int maryk_spawnp(pid_t *pid, char *const argv[], int *stdout_fd) {
    int pipefd[2];
    if (pipe(pipefd) < 0)
        return errno;

    int result = 0;
    for (int i = 0; i < 2; i++) {
        int fd = fcntl(pipefd[i], F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
        if (fd < 0) {
            result = errno;
            goto cleanup;
        }
        close(pipefd[i]);
        pipefd[i] = fd;
    }
    if (fcntl(pipefd[0], F_SETFL, O_NONBLOCK) < 0) {
        result = errno;
        goto cleanup;
    }

    posix_spawn_file_actions_t actions;
    result = posix_spawn_file_actions_init(&actions);
    if (result != 0)
        goto cleanup;
    result = posix_spawn_file_actions_adddup2(&actions, pipefd[1], STDOUT_FILENO);
    if (result == 0)
        result = posix_spawnp(pid, argv[0], &actions, NULL, argv, MARYK_ENVIRON);
    posix_spawn_file_actions_destroy(&actions);

cleanup:
    close(pipefd[1]);
    if (result == 0)
        *stdout_fd = pipefd[0];
    else
        close(pipefd[0]);
    return result;
}
