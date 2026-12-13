// Included once in the workbench translation unit. This is an outbound,
// user-initiated foreground operation. No listener or persistent send queue.
#include "JavaRemoteFileProof.h"
#include <fcntl.h>
#include <sys/stat.h>
#include <errno.h>

static double JRFileNow(void) {
    return NSProcessInfo.processInfo.systemUptime;
}

@interface JRFileSource : NSObject
@property(nonatomic, readonly) NSURL *url;
@property(nonatomic, readonly) NSString *name;
@property(nonatomic, readonly) uint64_t size;
@property(nonatomic, readonly) long long modified;
+ (instancetype)inspect:(NSURL *)url;
+ (instancetype)fromInfo:(struct stat)info name:(NSString *)name url:(NSURL *)url;
- (BOOL)matches:(const struct stat *)info;
@end

@implementation JRFileSource {
    struct stat _identity;
}

+ (instancetype)fromInfo:(struct stat)info name:(NSString *)name url:(NSURL *)url {
    if (!JRFileSafeName(name) || !S_ISREG(info.st_mode) || info.st_size < 0 ||
        info.st_size > 9007199254740991LL || info.st_mtimespec.tv_sec > (LLONG_MAX - 999) / 1000 ||
        info.st_mtimespec.tv_sec < LLONG_MIN / 1000) return nil;
    JRFileSource *source = [JRFileSource new];
    source->_identity = info;
    source->_url = [url copy];
    source->_name = [name copy];
    source->_size = (uint64_t)info.st_size;
    source->_modified = info.st_mtimespec.tv_sec * 1000LL + info.st_mtimespec.tv_nsec / 1000000;
    return source;
}

+ (instancetype)inspect:(NSURL *)url {
    if (!url.isFileURL || !JRFileSafeName(url.lastPathComponent) ||
        ![url startAccessingSecurityScopedResource]) return nil;
    __block JRFileSource *source = nil;
    @try {
        NSFileCoordinator *reader = [[NSFileCoordinator alloc] initWithFilePresenter:nil];
        [reader coordinateReadingItemAtURL:url options:NSFileCoordinatorReadingWithoutChanges
            error:NULL byAccessor:^(NSURL *local) {
                struct stat info;
                if (!local.isFileURL || !local.fileSystemRepresentation ||
                    lstat(local.fileSystemRepresentation, &info)) return;
                source = [JRFileSource fromInfo:info name:url.lastPathComponent url:url];
            }];
    } @finally {
        [url stopAccessingSecurityScopedResource];
    }
    return source;
}

- (BOOL)matches:(const struct stat *)info {
    return S_ISREG(info->st_mode) && info->st_dev == _identity.st_dev && info->st_ino == _identity.st_ino &&
        info->st_size == _identity.st_size && info->st_mtimespec.tv_sec == _identity.st_mtimespec.tv_sec &&
        info->st_mtimespec.tv_nsec == _identity.st_mtimespec.tv_nsec &&
        info->st_ctimespec.tv_sec == _identity.st_ctimespec.tv_sec &&
        info->st_ctimespec.tv_nsec == _identity.st_ctimespec.tv_nsec;
}
@end

// One serial, cancellable session per transfer. Reuse TCP connections but
// retain the account client's strict reply cap and no-redirect policy.
@interface JRFileChannel : JRCAccountReply
@property(nonatomic, copy) NSString *sourceAddress;
- (void)close;
@end

@implementation JRFileChannel {
    NSURLSession *_session;
    BOOL _closed;
}

- (BOOL)send:(NSURLRequest *)request {
    NSAssert(!NSThread.isMainThread, @"File I/O must run outside the workbench");
    // Recheck the selected interface before each signed request, including
    // any clock correction. A route change requires a new user action.
    if (![JRCSource(request.URL.host) isEqual:_sourceAddress]) return NO;
    double timeout = request.timeoutInterval + 1;
    self.valid = NO;
    self.response = nil;
    self.body = [NSMutableData data];
    self.finished = dispatch_semaphore_create(0);
    @synchronized(self) {
        if (_closed) return NO;
        if (!_session) {
            NSURLSessionConfiguration *options = JRCAccountOptions();
            options.timeoutIntervalForResource = 22;
            options.HTTPMaximumConnectionsPerHost = 1;
            _session = [NSURLSession sessionWithConfiguration:options delegate:self delegateQueue:nil];
        }
        [[_session dataTaskWithRequest:request] resume];
    }
    long result = dispatch_semaphore_wait(self.finished,
        dispatch_time(DISPATCH_TIME_NOW, (int64_t)(timeout * NSEC_PER_SEC)));
    if (result || !self.valid) { [self close]; return NO; }
    return YES;
}

- (void)close {
    @synchronized(self) {
        _closed = YES;
        [_session invalidateAndCancel];
        _session = nil;
    }
}
@end

@interface HttpManager (JRFileIdentity)
- (SecIdentityRef)getClientCertificate CF_RETURNS_RETAINED;
@end

// The private key stays in Security.framework. Cache only the public proof
// and bind it to the account, host certificate, route and current challenge.
static NSDictionary *JRFileCredentials(JRCAccount *account, JRDesktopClient *client,
                                       NSDictionary *direct, NSString *source, BOOL screen) {
    NSDictionary *peer = direct[@"self"];
    NSString *challenge = [account.fileChallenges objectForKey:peer[@"address"]];
    if (!JRFileDigest(challenge) || ![challenge isEqual:direct[@"fileChallenge"]]) return nil;
    if (screen) challenge = JRCDigest([[@"giantsRemote-screen-v1\n" stringByAppendingString:challenge]
                                      dataUsingEncoding:NSASCIIStringEncoding]);
    NSString *scope = [NSString stringWithFormat:@"%@/%@/%@/%@/%@", source, peer[@"address"],
                        peer[@"id"], peer[@"certificate"], challenge];
    NSCache *cache = account.fileProofs;
    @synchronized(cache) {
        NSDictionary *prior = [cache objectForKey:scope];
        if (prior) return prior;
        NSData *pem = account.publicCertificate;
        if (!JRFilePublicPEM(pem) || ![JRCDigest(pem) isEqual:account.fingerprint]) return nil;
        SecIdentityRef identity = [client getClientCertificate];
        if (!identity) return nil;
        SecKeyRef key = NULL;
        OSStatus status = SecIdentityCopyPrivateKey(identity, &key);
        CFRelease(identity);
        if (status != errSecSuccess || !key) return nil;
        NSData *signature = JRFileSign(key, challenge);
        CFRelease(key);
        if (!signature.length) return nil;
        NSDictionary *proof = @{@"controlPem":[pem base64EncodedStringWithOptions:0],
                                @"controlProof":[signature base64EncodedStringWithOptions:0]};
        [cache setObject:proof forKey:scope];
        return proof;
    }
}

// Use the pinned desktop certificate in addition to the account proofs.
// A sync response can advertise a destination but cannot enroll a new host.
static NSString *JRVerifyDesktop(JRCAccount *account, NSDictionary *peer, NSData *pin, NSString *source,
                                    BOOL checkPairing, BOOL screen, NSDictionary **proof, NSString **error) {
    NSString *address = peer[@"address"];
    if (!source.length || ![JRCSource(address) isEqual:source] ||
        ![JRCDigest(pin) isEqual:peer[@"certificate"]]) {
        *error = @"Tailscale 地址或设备身份已变化，请重新选择电脑。";
        return nil;
    }
    NSDictionary *direct = [account exchange:address devices:@[] pin:nil receiving:YES error:error];
    if (!direct) return nil;
    NSString *inbox;
    if (screen) {
        NSDictionary *host = direct[@"self"];
        if (![host[@"host"] boolValue] || ![host[@"id"] isEqual:peer[@"id"]] ||
            ![host[@"certificate"] isEqual:peer[@"certificate"]] || ![host[@"port"] isEqual:peer[@"port"]]) {
            *error = @"电脑身份已变化，请重新选择电脑。";
            return nil;
        }
        inbox = @"screen";
    } else inbox = JRFileInbox(direct, peer);
    if (!inbox) {
        *error = @"电脑身份或收件设置未通过验证，请确认两端已更新并配对。";
        return nil;
    }
    if (checkPairing || proof) {
        JRDesktopClient *client = [[JRDesktopClient alloc] initWithAddress:address
            httpsPort:[peer[@"port"] intValue] - 5 serverCert:pin];
        BOOL paired = [client confirmPairing];
        if (paired && proof) *proof = JRFileCredentials(account,client,direct,source,screen);
        [client close];
        if (!paired) {
            *error = @"未能验证原电脑的配对状态，请先从工作台重新连接。";
            return nil;
        }
        if (proof && !*proof) {
            *error = screen ? @"请更新电脑端 giantsRemote 后重试超级屏。" : @"暂时无法读取电脑目录，请检查两端版本。";
            return nil;
        }
    }
    return inbox;
}

static NSString *JRFileVerifyDirect(JRCAccount *account, NSDictionary *peer, NSData *pin, NSString *source,
                                    BOOL checkPairing, NSDictionary **proof, NSString **error) {
    return JRVerifyDesktop(account,peer,pin,source,checkPairing,NO,proof,error);
}

static NSString *JRFileVerify(JRCAccount *account, NSDictionary *peer, NSData *pin, NSString *source,
                              BOOL checkPairing, NSString **error) {
    return JRFileVerifyDirect(account,peer,pin,source,checkPairing,NULL,error);
}

@interface JRFileUpload : NSOperation
@property(nonatomic, copy) void (^progressHandler)(NSString *, uint64_t, unsigned);
@property(nonatomic, copy) void (^resultHandler)(NSString *, BOOL);
@property(nonatomic, copy) NSString *destination;
- (void)useRequestedDescriptor:(int)descriptor request:(NSDictionary *)request;
- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin
                         source:(JRFileSource *)source inbox:(NSString *)inbox;
@end

@implementation JRFileUpload {
    JRCAccount *_account;
    NSDictionary *_peer, *_base, *_request, *_proof;
    int _descriptor;
    NSData *_pin;
    NSString *_inbox, *_local;
    JRFileSource *_source;
    JRFileChannel *_channel;
    NSFileCoordinator *_coordinator;
    dispatch_semaphore_t _wake;
    JRFileFlow _flow;
    double _checked, _progressAt;
    BOOL _started, _publishing;
}

- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin
                         source:(JRFileSource *)source inbox:(NSString *)inbox {
    if ((self = [super init])) {
        _account = account;
        _peer = [peer copy];
        _pin = [pin copy];
        _inbox = [inbox copy];
        _source = source;
        _channel = [JRFileChannel new];
        _wake = dispatch_semaphore_create(0);
    }
    return self;
}

// Borrowed only for the synchronous duration of an authorized read.
// A peer-supplied string is never used to directly open a local path.
- (void)useRequestedDescriptor:(int)descriptor request:(NSDictionary *)request {
    _descriptor = descriptor;
    _request = [request copy];
}

- (void)cancel {
    [super cancel];
    [_channel close];
    dispatch_semaphore_signal(_wake);
    NSFileCoordinator *reader;
    @synchronized(self) { reader = _coordinator; }
    [reader cancel];
}

- (void)show:(NSString *)status {
    if (!self.cancelled && _progressHandler) _progressHandler(status, _flow.sent, _flow.limit);
}

- (NSString *)verify:(BOOL)pairing {
    if (self.cancelled) return @"已取消发送。";
    double now = JRFileNow();
    NSString *error = nil;
    NSDictionary *proof = nil;
    BOOL explicitFolder = pairing && _destination.length;
    NSString *destination = explicitFolder ? JRFileVerifyDirect(_account,_peer,_pin,_local,YES,&proof,&error) :
        JRFileVerify(_account, _peer, _pin, _local, pairing, &error);
    _proof = proof;
    if (!destination) return error ?: @"未能验证接收电脑。";
    // Once start acknowledges the inbox, the existing job owns that folder.
    if (_flow.step <= JRFileStart && !JRFileCanRoute(destination, _inbox))
        return @"对方已更换收件目录，请重新选择后发送。";
    _checked = now;
    return nil;
}

- (NSString *)exchangeBytes:(NSData *)bytes sha:(NSString *)sha {
    while (!self.cancelled) {
        double delay = _flow.next - JRFileNow();
        if (delay <= 0) break;
        dispatch_semaphore_wait(_wake, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)));
    }
    if (self.cancelled) return @"已取消发送。";
    if (_flow.step == JRFileStart || JRFileNow() - _checked >= 8) {
        NSString *error = [self verify:_flow.step == JRFileStart];
        if (error) return error;
    }
    if (self.cancelled) return @"已取消发送。";
    if (bytes.length != JRFileChunk(_flow)) return @"文件分块无效，发送已停止。";
    NSDictionary *header = JRFileAuthorizedHeader(JRFileHeader(_base, _flow, sha), _proof);
    _proof = nil;
    NSData *body = JRFileBody(header, bytes);
    if (!body) return @"无法准备文件请求。";
    double started = JRFileNow();
    if (_flow.step == JRFileStart) _started = YES;
    if (_flow.step == JRFilePublish) _publishing = YES;
    NSString *error = nil;
    NSDictionary *reply = [_account signedExchange:_peer[@"address"] action:@"file" body:body
        channel:_channel timeout:_flow.step == JRFilePublish ? 20 : _flow.step == JRFileData ? 12 : 5 error:&error];
    double now = JRFileNow();
    if (!reply) return _publishing ? @"未收到保存确认，请先在电脑上核对收件目录。" : error ?: @"网络中断，发送已停止。";
    if ([reply[@"reason"] isEqual:@"pair"]) return @"连接已变化，未发送文件。请重新选择电脑。";
    if (_flow.step == JRFileStart && _destination && ![_destination isEqual:reply[@"destination"]])
        return @"电脑未确认所选文件夹，已停止发送。";
    if (!JRFileAccept(&_flow, reply, _inbox, bytes.length, started, now)) {
        if ([reply[@"status"] isEqual:@"destination"]) return @"对方收件目录已变化，请重新选择。";
        if ([reply[@"status"] isEqual:@"cancelled"]) return @"对方已取消接收。";
        return _publishing ? @"未确认文件保存结果，请在电脑上核对。" : @"接收方拒绝或返回的传输信息已变化，发送已停止。";
    }
    return nil;
}

- (NSString *)sendDescriptor:(int)fd {
    struct stat info;
    if (fstat(fd, &info) || ![_source matches:&info]) return @"文件已变化，请重新选择。";
    NSString *error = [self exchangeBytes:nil sha:nil]; // start
    if (!error) error = [self exchangeBytes:nil sha:nil]; // begin
    if (error) return error;
    CC_SHA256_CTX sha;
    if (!CC_SHA256_Init(&sha)) return @"无法校验文件。";
    while (_flow.step == JRFileData) {
        @autoreleasepool {
            if (self.cancelled) return @"已取消发送。";
            if (fstat(fd, &info) || ![_source matches:&info]) return @"文件已变化，发送已停止。";
            unsigned length = JRFileChunk(_flow);
            NSMutableData *chunk = [NSMutableData dataWithLength:length];
            for (unsigned pos = 0; pos < length;) {
                if (self.cancelled) return @"已取消发送。";
                ssize_t n = read(fd, (uint8_t *)chunk.mutableBytes + pos, length - pos);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) return @"未能读取完整文件，请检查文件是否仍可用。";
                pos += (unsigned)n;
            }
            if (!CC_SHA256_Update(&sha, chunk.bytes, length)) return @"无法校验文件。";
            error = [self exchangeBytes:chunk sha:nil];
            if (error) return error;
            if (JRFileNow() >= _progressAt) {
                [self show:_flow.limit ? @"按接收端限速发送中" : @"正在发送"];
                _progressAt = JRFileNow() + 0.2;
            }
        }
    }
    if (fstat(fd, &info) || ![_source matches:&info]) return @"文件已变化，发送已停止。";
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    if (!CC_SHA256_Final(digest, &sha)) return @"无法校验文件。";
    [self show:@"正在校验文件"];
    return [self exchangeBytes:nil sha:JRCHex(digest)];
}

- (NSString *)sendSelectedFile {
    if (self.cancelled || _flow.step != JRFileStart) return @"已取消发送。";
    if (_request) return [self sendDescriptor:_descriptor];
    NSURL *url = _source.url;
    if (![url startAccessingSecurityScopedResource]) return @"文件访问授权已失效，请重新选择。";
    __block NSString *error = @"无法读取所选文件。";
    @try {
        NSFileCoordinator *reader = [[NSFileCoordinator alloc] initWithFilePresenter:nil];
        @synchronized(self) {
            if (self.cancelled) return @"已取消发送。";
            _coordinator = reader;
        }
        [reader coordinateReadingItemAtURL:url options:NSFileCoordinatorReadingWithoutChanges
            error:NULL byAccessor:^(NSURL *local) {
                if (self.cancelled || !local.isFileURL || !local.fileSystemRepresentation) return;
                int fd = open(local.fileSystemRepresentation, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
                if (fd < 0) return;
                @try { error = [self sendDescriptor:fd]; }
                @finally { close(fd); }
            }];
    } @finally {
        @synchronized(self) { _coordinator = nil; }
        [url stopAccessingSecurityScopedResource];
    }
    return error;
}

- (NSString *)publishSelectedFile {
    if (_flow.step != JRFilePublish) return @"未完成文件校验。";
    [self show:@"正在确认电脑已保存"];
    return [self exchangeBytes:nil sha:nil];
}

- (NSString *)runTransfer {
    uint8_t random[32];
    _local = JRCSource(_peer[@"address"]);
    if (!_local || SecRandomCopyBytes(kSecRandomDefault, sizeof(random), random) != errSecSuccess)
        return @"无法建立安全的 Tailscale 传输。";
    _channel.sourceAddress = _local;
    if (_destination && (!JRFileWindowsPath(_destination) || _destination.length <= 3))
        return @"请在磁盘下选择文件夹。";
    if (_request && (!JRFileToken(_request[@"id"]) || !JRFileToken(_request[@"attempt"]) ||
        !JRFileToken(_request[@"share"]) || _descriptor < 0 || _destination)) return @"文件请求无效。";
    NSMutableDictionary *header = [@{@"id":_request[@"id"] ?: NSUUID.UUID.UUIDString.lowercaseString,
              @"attempt":_request[@"attempt"] ?: NSUUID.UUID.UUIDString.lowercaseString,
              @"key":JRCHex(random), @"sender":_account.deviceID, @"target":_peer[@"id"], @"source":_local,
              @"name":_source.name, @"total":@(_source.size), @"modified":@(_source.modified), @"inbox":_inbox} mutableCopy];
    if (_destination) header[@"destination"] = _destination;
    if (_request) header[@"share"] = _request[@"share"];
    _base = [header copy];
    [self show:@"正在核对设备和收件目录"];
    _flow = JRFileInitial(_source.size, JRFileNow());
    return [self sendSelectedFile] ?: [self publishSelectedFile];
}

- (void)main {
    @autoreleasepool {
        NSString *error = [self runTransfer];
        [_channel close];
        BOOL success = !error && _flow.step == JRFileDone;
        if (_resultHandler) _resultHandler(success ? @"电脑已确认保存文件。" : error ?: @"发送已停止。", success);
        // A cancellation carries only the original routing IDs. It cannot
        // re-open a job or attach any file bytes.
        if (_started && !success && [JRCSource(_peer[@"address"]) isEqual:_local]) {
            NSString *ignored = nil;
            [_account signedExchange:_peer[@"address"] action:@"file"
                body:JRFileBody(JRFileCancelHeader(_base), nil) channel:nil timeout:2 error:&ignored];
        }
    }
}
@end
