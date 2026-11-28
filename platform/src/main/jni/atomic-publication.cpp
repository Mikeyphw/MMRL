#include <jni.h>
#include <cerrno>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static bool bytes(JNIEnv* env, jbyteArray input, std::string& out) {
    if (!input) return false;
    const jsize n = env->GetArrayLength(input);
    if (n <= 0 || n > 4096) return false;
    out.resize(static_cast<size_t>(n));
    env->GetByteArrayRegion(input, 0, n, reinterpret_cast<jbyte*>(&out[0]));
    return !env->ExceptionCheck() && out.find('\0') == std::string::npos;
}
static bool component(const std::string& value) {
    return value != "." && value != ".." && value.find('/') == std::string::npos;
}
// Walk from root using directory descriptors, refusing symlinks in every component.
static int directory_fd(const std::string& path) {
    if (path.empty() || path[0] != '/') { errno = EINVAL; return -1; }
    int fd = open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    size_t pos = 1;
    while (fd >= 0 && pos < path.size()) {
        const size_t end = path.find('/', pos);
        const std::string part = path.substr(pos, end == std::string::npos ? end : end - pos);
        if (!component(part) || part.empty()) { close(fd); errno = EINVAL; return -1; }
        const int next = openat(fd, part.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        const int error = errno;
        close(fd);
        if (next < 0) { errno = error; return -1; }
        fd = next;
        if (end == std::string::npos) break;
        pos = end + 1;
    }
    return fd;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_dergoogler_mmrl_platform_file_AtomicFilePublication_moveNoReplace(
    JNIEnv* env, jclass, jbyteArray directory, jbyteArray source, jbyteArray destination) {
    std::string dir, src, dst;
    if (!bytes(env, directory, dir) || !bytes(env, source, src) || !bytes(env, destination, dst) ||
        !component(src) || !component(dst) || src == dst) return EINVAL;
    const int fd = directory_fd(dir);
    if (fd < 0) return errno;
    struct stat info{};
    int error = 0;
    if (fstatat(fd, src.c_str(), &info, AT_SYMLINK_NOFOLLOW) != 0) error = errno;
    else if (!S_ISREG(info.st_mode) || info.st_nlink != 1) error = EINVAL;
    else {
#ifdef SYS_renameat2
        if (syscall(SYS_renameat2, fd, src.c_str(), fd, dst.c_str(), 1U) != 0) error = errno;
#else
        error = ENOSYS;
#endif
        // Never downgrade to an overwrite-capable rename. A hard-link fallback
        // also fails closed when the volume does not support it.
        if (error == ENOSYS || error == EINVAL || error == EOPNOTSUPP) {
            if (linkat(fd, src.c_str(), fd, dst.c_str(), 0) != 0) error = errno;
            else if (unlinkat(fd, src.c_str(), 0) != 0) error = errno;
            else error = 0;
        }
        if (error == 0 && fsync(fd) != 0 && errno != EINVAL && errno != EOPNOTSUPP) error = errno;
    }
    close(fd);
    return error;
}
