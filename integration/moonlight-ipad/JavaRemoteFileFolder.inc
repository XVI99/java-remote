// The only values on the wire are "default", a random UUID or "unavailable".
// Bookmarks remain in the device-only keychain. The private default folder is
// scoped to one account and is never exposed through app-wide file sharing.
#include "JavaRemoteFileAccess.h"

static NSURL *JRFileDefaultFolder(JRCAccount *account) {
    NSFileManager *files = NSFileManager.defaultManager;
    NSURL *root = [files URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
    NSString *scope = JRCDigest([account.slot dataUsingEncoding:NSUTF8StringEncoding]);
    if (!root.isFileURL || !scope.length) return nil;
    for (NSString *part in @[@"giantsRemote", scope]) {
        root = [root URLByAppendingPathComponent:part isDirectory:YES];
        const char *path = root.fileSystemRepresentation;
        struct stat info;
        if (!path || (mkdir(path, 0700) && errno != EEXIST) || lstat(path, &info) || !S_ISDIR(info.st_mode))
            return nil;
    }
    return root;
}

@interface JRFileFolder : NSObject
@property(nonatomic, readonly, copy) NSString *token;
@property(nonatomic, readonly, copy) NSString *label;
@property(nonatomic, readonly, copy) NSString *localPath;
+ (instancetype)load:(JRCAccount *)account;
+ (instancetype)change:(JRCAccount *)account to:(NSURL *)url;
- (NSString *)available;
- (void)access:(NSString *)inbox writing:(BOOL)writing task:(NSOperation *)task apply:(void (^)(int))apply;
- (NSString *)publish:(NSURL *)stage name:(NSString *)name inbox:(NSString *)inbox
          destination:(NSString *)destination task:(NSOperation *)task;
@end

@implementation JRFileFolder {
    JRCAccount *_account;
    NSData *_bookmark;
}

+ (NSString *)slot:(JRCAccount *)account {
    return [@"inbox-" stringByAppendingString:account.slot];
}

+ (instancetype)load:(JRCAccount *)account {
    JRFileFolder *folder = [JRFileFolder new];
    folder->_account = account;
    folder->_token = @"unavailable";
    folder->_label = @"目录不可用";
    NSMutableDictionary *query = JRCKeychainQuery([self slot:account]);
    query[(__bridge id)kSecReturnData] = @YES;
    CFTypeRef value = NULL;
    OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &value);
    if (status == errSecItemNotFound) {
        folder->_token = @"default";
        folder->_label = @"本机收件箱";
        folder->_localPath = JRFileDefaultFolder(account).path;
    } else if (status == errSecSuccess) {
        NSData *data = CFBridgingRelease(value);
        id saved = [NSPropertyListSerialization propertyListWithData:data options:0 format:NULL error:NULL];
        if ([saved isKindOfClass:NSDictionary.class] && JRFileToken(saved[@"token"]) &&
            [saved[@"bookmark"] isKindOfClass:NSData.class] && [saved[@"bookmark"] length]) {
            folder->_token = [saved[@"token"] copy];
            folder->_bookmark = [saved[@"bookmark"] copy];
            NSURL *resolved = [folder resolve];
            folder->_label = resolved.lastPathComponent ?: @"请重新授权目录";
            folder->_localPath = resolved.path;
        }
    }
    return folder;
}

- (NSURL *)resolve {
    BOOL stale = NO;
    NSURL *url = _bookmark ? [NSURL URLByResolvingBookmarkData:_bookmark options:0
        relativeToURL:nil bookmarkDataIsStale:&stale error:NULL] : nil;
    return !stale && url.isFileURL ? url : nil;
}

+ (instancetype)change:(JRCAccount *)account to:(NSURL *)url {
    NSString *slot = [self slot:account];
    if (!url) return JRCWrite(slot, nil) ? [self load:account] : nil;
    if (!url.isFileURL || ![url startAccessingSecurityScopedResource]) return nil;
    NSData *bookmark = nil;
    @try {
        bookmark = [url bookmarkDataWithOptions:NSURLBookmarkCreationMinimalBookmark
            includingResourceValuesForKeys:nil relativeToURL:nil error:NULL];
    } @finally { [url stopAccessingSecurityScopedResource]; }
    if (!bookmark.length) return nil;
    JRFileFolder *folder = [JRFileFolder new];
    folder->_account = account;
    folder->_token = NSUUID.UUID.UUIDString.lowercaseString;
    folder->_bookmark = bookmark;
    folder->_label = url.lastPathComponent ?: @"自定义目录";
    folder->_localPath = url.path;
    if (![[folder available] isEqual:folder.token]) return nil;
    NSData *saved = [NSPropertyListSerialization dataWithPropertyList:@{@"token":folder.token, @"bookmark":bookmark}
        format:NSPropertyListBinaryFormat_v1_0 options:0 error:NULL];
    return saved.length && JRCWrite(slot, saved) ? folder : nil;
}

- (NSString *)available {
    if ([_token isEqual:@"default"]) return JRFileDefaultFolder(_account) ? _token : @"unavailable";
    NSURL *url = [self resolve];
    if (![url startAccessingSecurityScopedResource]) return @"unavailable";
    @try {
        struct stat info;
        const char *path = url.fileSystemRepresentation;
        return path && !lstat(path, &info) && S_ISDIR(info.st_mode) && !access(path, W_OK) ? _token : @"unavailable";
    } @finally { [url stopAccessingSecurityScopedResource]; }
}

- (void)access:(NSString *)inbox writing:(BOOL)writing task:(NSOperation *)task apply:(void (^)(int))apply {
    if (task.cancelled || !JRFileCanRoute(_token, inbox)) return;
    BOOL scoped = ![inbox isEqual:@"default"];
    NSURL *directory = scoped ? [self resolve] : JRFileDefaultFolder(_account);
    if (!directory || (scoped && ![directory startAccessingSecurityScopedResource])) return;
    @try {
        NSFileCoordinator *coordinator = [[NSFileCoordinator alloc] initWithFilePresenter:nil];
        void (^access)(NSURL *) = ^(NSURL *current) {
            if (task.cancelled || !current.isFileURL || !current.fileSystemRepresentation) return;
            int fd = open(current.fileSystemRepresentation, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (fd < 0) return;
            @try { apply(fd); }
            @finally { close(fd); }
        };
        if (writing) [coordinator coordinateWritingItemAtURL:directory options:0 error:NULL byAccessor:access];
        else [coordinator coordinateReadingItemAtURL:directory options:NSFileCoordinatorReadingWithoutChanges
            error:NULL byAccessor:access];
    } @finally { if (scoped) [directory stopAccessingSecurityScopedResource]; }
}

- (NSString *)publish:(NSURL *)stage name:(NSString *)name inbox:(NSString *)inbox
          destination:(NSString *)destination task:(NSOperation *)task {
    if (!JRFileReceiveName(name)) return nil;
    __block NSString *saved = nil;
    [self access:inbox writing:YES task:task apply:^(int root) {
        int fd = JRFileOpenRelative(root, destination ?: @"/", YES);
        if (fd < 0) return;
        @try { saved = JRFilePublishVerified(stage, fd, name, task); }
        @finally { close(fd); }
    }];
    return saved;
}
@end
