#pragma once
#include "JavaRemoteFileProtocol.h"
#include <sys/stat.h>
#include <stdio.h>
#include <unistd.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>

// Every user-visible path is virtual and rooted at an already authorized
// descriptor. Resolve one component at a time, without following links.
// A regular file must have exactly one link, including on the last open.
static inline BOOL JRFileEntryAllowed(const struct stat *info, BOOL directory) {
    return !(info->st_flags & UF_HIDDEN) &&
        (directory ? S_ISDIR(info->st_mode) : S_ISREG(info->st_mode) && info->st_nlink == 1 &&
        info->st_size >= 0 && info->st_size <= 9007199254740991LL);
}

static inline BOOL JRFileSharedContent(int fd) {
    uint8_t prefix[8192];
    ssize_t n;
    do n = pread(fd, prefix, sizeof(prefix), 0); while (n < 0 && errno == EINTR);
    if (n <= 0) return n == 0;
    NSString *text = [[NSString alloc] initWithBytes:prefix length:(NSUInteger)n encoding:NSISOLatin1StringEncoding];
    NSString *keyHeader = @"BEGIN [A-Z0-9 -]{0,40}PRIVATE KEY(?: BLOCK)?-----|PuTTY-User-Key-File-";
    return text && [text rangeOfString:keyHeader options:NSRegularExpressionSearch].location == NSNotFound;
}

static inline int JRFileOpenRelative(int root, NSString *path, BOOL directory) {
    if (!JRFileVirtualPath(path) || (!directory && path.length == 1)) return -1;
    const int flags = O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC;
    int fd = openat(root, ".", flags | O_DIRECTORY);
    if (fd < 0 || path.length == 1) return fd;
    NSArray *parts = [[path substringFromIndex:1] componentsSeparatedByString:@"/"];
    for (NSUInteger index = 0; index < parts.count; index++) {
        NSString *part = parts[index];
        BOOL folder = directory || index + 1 < parts.count;
        const char *name = part.fileSystemRepresentation;
        struct stat before, after;
        if (!name || fstatat(fd, name, &before, AT_SYMLINK_NOFOLLOW) ||
            !JRFileEntryAllowed(&before, folder)) { close(fd); return -1; }
        int next = openat(fd, name, flags | (folder ? O_DIRECTORY : 0));
        close(fd);
        if (next < 0) return -1;
        fd = next;
        if (fstat(fd, &after) || !JRFileEntryAllowed(&after, folder) ||
            after.st_dev != before.st_dev || after.st_ino != before.st_ino) { close(fd); return -1; }
    }
    if (!directory && !JRFileSharedContent(fd)) { close(fd); return -1; }
    return fd;
}

static inline NSDictionary *JRFileDirectoryPage(int root, NSDictionary *request, NSDictionary *identity,
                                               NSOperation *task) {
    NSString *path = request[@"path"];
    if (!JRFileVirtualPath(path) || !JRFileNumber(request[@"offset"], 1000000) ||
        !JRFileToken(request[@"id"]) || !JRFileToken(request[@"attempt"]) || !JRFileToken(request[@"share"])) return nil;
    int fd = JRFileOpenRelative(root, path, YES);
    if (fd < 0) return nil;
    DIR *dir = fdopendir(fd);
    if (!dir) { close(fd); return nil; }
    @try {
        NSMutableDictionary *reply = [identity mutableCopy];
        reply[@"op"] = @"directory";
        for (NSString *k in @[@"id", @"attempt", @"share", @"path", @"offset"]) reply[k] = request[k];
        reply[@"parent"] = JRFileVirtualParent(path);
        reply[@"more"] = @NO;
        uint64_t skip = [request[@"offset"] unsignedLongLongValue];
        NSMutableArray *items = [NSMutableArray array];
        reply[@"entries"] = items;
        while (!task.cancelled) {
            @autoreleasepool {
                errno = 0;
                struct dirent *entry = readdir(dir);
                if (!entry) return errno ? nil : reply;
                NSString *name = [NSString stringWithUTF8String:entry->d_name];
                if (!JRFileShareName(name)) continue;
                struct stat info;
                if (fstatat(fd, entry->d_name, &info, AT_SYMLINK_NOFOLLOW)) continue;
                BOOL folder = S_ISDIR(info.st_mode);
                if (!JRFileEntryAllowed(&info, folder)) continue;
                NSString *child = [path stringByAppendingPathComponent:name];
                if (!JRFileVirtualPath(child)) continue;
                if (skip) { skip--; continue; }
                if (items.count == 32) { reply[@"more"] = @YES; return reply; }
                [items addObject:@{@"name":name, @"path":child, @"directory":@(folder),
                                   @"size":folder ? @0 : @(info.st_size)}];
                NSUInteger length = JRFileBody(reply, nil).length;
                if (!length || length > 40 * 1024) {
                    [items removeLastObject];
                    reply[@"more"] = @YES;
                    return items.count ? reply : nil;
                }
            }
        }
        return nil;
    } @finally { closedir(dir); }
}

static inline BOOL JRFileWriteBytes(int fd, const uint8_t *bytes, size_t length) {
    while (length) {
        ssize_t n = write(fd, bytes, length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return NO;
        length -= (size_t)n;
        bytes += n;
    }
    return YES;
}

// A provider on another volume cannot accept a direct rename. Copy only
// already verified data to an exclusive sibling, then atomically publish.
// Never replace a file, a directory or a symlink even if a collision races us.
static inline BOOL JRFileCopyVerified(NSURL *stage, int directory, const char *name, NSOperation *task) {
    int input = open(stage.fileSystemRepresentation, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (input < 0) return NO;
    int output = openat(directory, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    BOOL success = NO;
    if (output >= 0) {
        NSMutableData *buffer = [NSMutableData dataWithLength:128 * 1024];
        while (!task.cancelled) {
            ssize_t n = read(input, buffer.mutableBytes, buffer.length);
            if (n < 0 && errno == EINTR) continue;
            if (!n) { success = fsync(output) == 0; break; }
            if (n < 0 || !JRFileWriteBytes(output, buffer.bytes, (size_t)n)) break;
        }
        if (close(output)) success = NO;
        if (!success) unlinkat(directory, name, 0);
    }
    close(input);
    return success;
}

static inline NSString *JRFilePublishVerified(NSURL *stage, int directory, NSString *name, NSOperation *task) {
    NSString *sibling = nil;
    NSString *saved = nil;
    for (int index = 0; index < 1000 && !task.cancelled; index++) {
        NSString *candidate = name;
        if (index) {
            NSString *stem = name.stringByDeletingPathExtension;
            candidate = [NSString stringWithFormat:@"%@ (%d)", stem, index + 1];
            if (name.pathExtension.length) candidate = [candidate stringByAppendingPathExtension:name.pathExtension];
        }
        if (!JRFileReceiveName(candidate)) break;
        int source = sibling ? directory : AT_FDCWD;
        const char *path = sibling ? sibling.fileSystemRepresentation : stage.fileSystemRepresentation;
        if (!renameatx_np(source, path, directory, candidate.fileSystemRepresentation, RENAME_EXCL)) {
            sibling = nil;
            saved = candidate;
            break;
        }
        if (errno == EEXIST) continue;
        if (errno != EXDEV || sibling) break;
        NSString *temporary = [@".giants-" stringByAppendingString:NSUUID.UUID.UUIDString];
        if (!JRFileCopyVerified(stage, directory, temporary.fileSystemRepresentation, task)) break;
        sibling = temporary;
        index--; // retry the same name with a same-volume atomic rename
    }
    if (sibling) unlinkat(directory, sibling.fileSystemRepresentation, 0);
    return saved;
}
