// Run against Foundation + APFS on the macOS builder. Everything is inside
// a newly created temporary fixture. No real account, document or device.
#import "../JavaRemoteFileAccess.h"
#include <assert.h>
#include <string.h>

static void fixture(int root, const char *name, const char *payload) {
    int fd = openat(root, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
    assert(fd >= 0 && JRFileWriteBytes(fd, (const uint8_t *)payload, strlen(payload)));
    assert(close(fd) == 0);
}

int main(void) {
    @autoreleasepool {
        NSString *path = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
        NSURL *base = [NSURL fileURLWithPath:path];
        assert(mkdir(base.fileSystemRepresentation, 0700) == 0);
        int parent = open(base.fileSystemRepresentation, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
        assert(parent >= 0 && mkdirat(parent, "share", 0700) == 0);
        int root = openat(parent, "share", O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
        assert(root >= 0);
        @try {
            NSOperation *task = [NSOperation new];
            fixture(parent, "outside", "unchanged");
            fixture(root, "one.txt", "old");
            fixture(root, ".hidden", "hidden");
            fixture(root, "example.p12", "ignored");
            fixture(root, "key-header", "BEGIN " "PRIVATE " "KEY-----");
            assert(mkdirat(root,"nested",0700) == 0);
            assert(symlinkat("../outside", root, "link") == 0);
            assert(symlinkat("..", root, "up") == 0);
            assert(linkat(parent, "outside", root, "hard-link", 0) == 0);
            assert(JRFileOpenRelative(root,@"/up/outside",NO) < 0);
            assert(JRFileOpenRelative(root,@"/link",NO) < 0);
            assert(JRFileOpenRelative(root,@"/hard-link",NO) < 0);
            assert(JRFileOpenRelative(root,@"/nested/../../outside",NO) < 0);
            assert(JRFileOpenRelative(root,@"/.hidden",NO) < 0);
            assert(JRFileOpenRelative(root,@"/example.p12",NO) < 0);
            assert(JRFileOpenRelative(root,@"/key-header",NO) < 0);
            assert(JRFileOpenRelative(root,@"/one.txt",YES) < 0);
            int nested = JRFileOpenRelative(root,@"/nested",YES);
            assert(nested >= 0);
            for (int i=0; i<37; i++) {
                NSString *name = [NSString stringWithFormat:@"file-%d",i];
                fixture(nested, name.fileSystemRepresentation, "example");
            }
            close(nested);
            NSMutableDictionary *request = [@{@"path":@"/nested", @"offset":@0,
                @"id":NSUUID.UUID.UUIDString.lowercaseString, @"attempt":NSUUID.UUID.UUIDString.lowercaseString,
                @"share":NSUUID.UUID.UUIDString.lowercaseString} mutableCopy];
            NSDictionary *identity = @{@"sender":@"tablet", @"source":@"mock", @"target":@"desktop"};
            NSDictionary *first = JRFileDirectoryPage(root, request, identity, task);
            assert([first[@"entries"] count] == 32 && [first[@"more"] isEqual:@YES]);
            assert([first[@"parent"] isEqual:@"/"] && [first[@"op"] isEqual:@"directory"]);
            assert(JRFileBody(first,nil).length <= 40 * 1024);
            request[@"offset"] = @32;
            NSDictionary *second = JRFileDirectoryPage(root, request, identity, task);
            assert([second[@"entries"] count] == 5 && [second[@"more"] isEqual:@NO]);
            request[@"path"] = @"/up";
            assert(!JRFileDirectoryPage(root, request, identity, task));
            request[@"path"] = @"/";
            request[@"offset"] = @0;
            NSDictionary *listing = JRFileDirectoryPage(root, request, identity, task);
            assert([listing[@"entries"] count] == 3); // nested, one.txt and innocuously named key-header
            fixture(parent, "part", "new");
            NSURL *stage = [base URLByAppendingPathComponent:@"part" isDirectory:NO];
            assert([JRFilePublishVerified(stage,root,@"one.txt",task) isEqual:@"one (2).txt"]);
            char bytes[3];
            int old = JRFileOpenRelative(root,@"/one.txt",NO);
            assert(old >= 0 && read(old,bytes,3) == 3 && !memcmp(bytes,"old",3));
            close(old);
            int fresh = JRFileOpenRelative(root,@"/one (2).txt",NO);
            assert(fresh >= 0 && read(fresh,bytes,3) == 3 && !memcmp(bytes,"new",3));
            close(fresh);
            fixture(parent,"part","again");
            assert(!JRFilePublishVerified(stage,root,@"../outside",task));
            [task cancel];
            assert(!JRFilePublishVerified(stage,root,@"cancelled.txt",task));
            assert(JRFileOpenRelative(root,@"/cancelled.txt",NO) < 0);
            puts("PASS scoped paths, link rejection, paged browsing, no overwrite and cancellation");
        } @finally {
            close(root);
            close(parent);
            assert([NSFileManager.defaultManager removeItemAtURL:base error:NULL]);
        }
    }
}
