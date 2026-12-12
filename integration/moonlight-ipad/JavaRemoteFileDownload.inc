// Read or write below the selected inbox only while a single, explicit
// foreground grant remains valid. Never persist this token or its peer.
@interface JRFileGrant : NSObject
@property(nonatomic, readonly) NSString *token;
@property(nonatomic, readonly) NSDictionary *peer;
@property(nonatomic, readonly) NSData *pin;
@property(nonatomic, readonly) JRFileFolder *folder;
- (instancetype)initWithPeer:(NSDictionary *)peer pin:(NSData *)pin folder:(JRFileFolder *)folder;
- (BOOL)bind:(NSOperation *)job;
- (void)revoke;
@end

@implementation JRFileGrant {
    BOOL _revoked;
    __weak NSOperation *_job;
}

- (instancetype)initWithPeer:(NSDictionary *)peer pin:(NSData *)pin folder:(JRFileFolder *)folder {
    if ((self = [super init])) {
        _token = NSUUID.UUID.UUIDString.lowercaseString;
        _peer = [peer copy];
        _pin = [pin copy];
        _folder = folder;
    }
    return self;
}

- (BOOL)bind:(NSOperation *)job {
    @synchronized(self) {
        if (_revoked || job.cancelled) return NO;
        _job = job; // one serial receiver queue per account
        return YES;
    }
}

- (void)revoke {
    NSOperation *job;
    @synchronized(self) { _revoked = YES; job = _job; }
    [job cancel];
}
@end

// Pull a Windows-selected file from a paired host. No listener, background
// task or automatically uploaded path is involved. A serial utility queue
// owns the short-lived receipt cache so a lost completion cannot republish.
@interface JRFileDownload : NSOperation
@property(nonatomic, copy) void (^progress)(NSString *);
@property(nonatomic, strong) JRFileGrant *grant;
@property(nonatomic, copy) void (^result)(NSString *, BOOL);
@property(nonatomic, copy, readonly) NSDictionary *peer;
@property(nonatomic, copy, readonly) NSData *pin;
- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin
                         folder:(JRFileFolder *)folder receipts:(NSCache *)receipts;
@end

@implementation JRFileDownload {
    JRCAccount *_account;
    JRFileFolder *_folder;
    JRFileChannel *_channel;
    JRFileUpload *_outgoing;
    NSString *_servedFile;
    NSCache *_receipts;
    NSDictionary *_identity, *_job;
    NSString *_receiptKey, *_saved, *_digest;
    dispatch_semaphore_t _wake;
    JRFilePullFlow _flow;
    double _created, _checked, _progressAt;
    BOOL _remoteStopped;
}

- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin
                         folder:(JRFileFolder *)folder receipts:(NSCache *)receipts {
    if ((self = [super init])) {
        _account = account;
        _folder = folder;
        _receipts = receipts;
        _peer = [peer copy];
        _pin = [pin copy];
        _created = JRFileNow();
        _channel = [JRFileChannel new];
        _wake = dispatch_semaphore_create(0);
    }
    return self;
}

- (void)cancel {
    [super cancel];
    [_channel close];
    JRFileUpload *upload;
    @synchronized(self) { upload = _outgoing; }
    [upload cancel];
    dispatch_semaphore_signal(_wake);
}

- (NSDictionary *)request:(NSString *)op error:(NSString **)error {
    NSDictionary *header = JRFilePullRequest(_identity, op, _job, _flow.offset, _digest);
    if (!header || self.cancelled) return nil;
    NSDictionary *reply = [_account signedExchange:_peer[@"address"] action:@"file" body:JRFileBody(header,nil)
        channel:_channel timeout:[op isEqual:@"pull"] ? 12 : 4 error:error];
    NSString *status = reply[@"status"];
    if ([status isEqual:@"paused"] || [status isEqual:@"cancelled"] || [status isEqual:@"error"]) {
        _remoteStopped = YES;
        *error = [status isEqual:@"paused"] ? @"电脑已暂停发送。" :
            [status isEqual:@"cancelled"] ? @"电脑已取消发送。" : @"电脑停止了发送，请检查源文件。";
        return nil;
    }
    return reply;
}

- (NSString *)pullInto:(int)fd {
    CC_SHA256_CTX hash;
    if (!CC_SHA256_Init(&hash)) return @"无法校验文件。";
    while (!_flow.eof) {
        @autoreleasepool {
            while (!self.cancelled) {
                double delay = _flow.next - JRFileNow();
                if (delay <= 0) break;
                dispatch_semaphore_wait(_wake, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)));
            }
            if (self.cancelled) return @"已取消接收。";
            NSString *error = nil;
            if (JRFileNow() - _checked >= 8) {
                _checked = JRFileNow();
                if (!JRFileVerify(_account, _peer, _pin, _identity[@"source"], NO, &error))
                    return error ?: @"设备身份已变化。";
            }
            double started = JRFileNow();
            NSDictionary *reply = [self request:@"pull" error:&error];
            if (!reply) return error ?: @"接收已停止。";
            NSData *data = JRFilePullChunk(reply, &_flow, started, JRFileNow());
            if (!data || self.cancelled) return @"文件分块或偏移不正确，接收已停止。";
            if (data.length && (!JRFileWriteBytes(fd, data.bytes, data.length) ||
                !CC_SHA256_Update(&hash, data.bytes, (CC_LONG)data.length)))
                return @"写入失败，请检查 iPad 的可用空间。";
            if (_flow.eof) {
                uint8_t digest[CC_SHA256_DIGEST_LENGTH];
                if (!CC_SHA256_Final(digest, &hash) || !JRCVerify(JRCHex(digest), reply[@"sha"]))
                    return @"校验失败，未保存文件。";
                _digest = JRCHex(digest);
            }
            if (_progress && JRFileNow() >= _progressAt) {
                NSString *amount = [NSByteCountFormatter stringFromByteCount:(long long)_flow.offset
                    countStyle:NSByteCountFormatterCountStyleFile];
                NSString *total = [NSByteCountFormatter stringFromByteCount:(long long)_flow.total
                    countStyle:NSByteCountFormatterCountStyleFile];
                _progress([NSString stringWithFormat:@"正在接收 %@ · %@ / %@", _job[@"name"], amount, total]);
                _progressAt = JRFileNow() + .25;
            }
        }
    }
    return fsync(fd) == 0 ? nil : @"未能写入完整文件。";
}

- (NSString *)store {
    NSURL *stage = [NSURL fileURLWithPath:[NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString]];
    const char *path = stage.fileSystemRepresentation;
    int fd = path ? open(path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600) : -1;
    if (fd < 0) return @"无法创建临时文件。";
    @try {
        if (![NSFileManager.defaultManager setAttributes:@{NSFileProtectionKey:NSFileProtectionComplete}
            ofItemAtPath:stage.path error:NULL]) return @"无法保护临时文件。";
        NSString *error = [self pullInto:fd];
        int closed = close(fd);
        fd = -1;
        if (error || closed || !_digest || self.cancelled) return error ?: @"文件未保存。";
        _saved = [_folder publish:stage name:_job[@"name"] inbox:_job[@"inbox"]
            destination:_job[@"destination"] task:self];
        if (!_saved) return @"保存失败，请检查接收目录的授权、文件名或剩余空间。";
        [_receipts setObject:@{@"sha":_digest, @"name":_job[@"name"], @"total":_job[@"total"],
            @"inbox":_job[@"inbox"], @"saved":_saved, @"share":_job[@"share"] ?: @"",
            @"destination":_job[@"destination"] ?: @""} forKey:_receiptKey];
        return nil;
    } @finally {
        if (fd >= 0) close(fd);
        unlink(path);
    }
}

- (BOOL)bindGrant:(NSDictionary *)request {
    if (!_grant || ![_grant.token isEqual:request[@"share"]] || _folder != _grant.folder ||
        ![_folder.token isEqual:_account.fileInbox] || ![_pin isEqual:_grant.pin]) return NO;
    for (NSString *key in @[@"id", @"address", @"port", @"name", @"certificate"])
        if (![_grant.peer[key] isEqual:_peer[key]]) return NO;
    return [_grant bind:self];
}

// Windows holds the destination of a requested file. Reuse only the
// task IDs and authorized share, never a local path supplied by the peer.
- (BOOL)sendFromRoot:(int)root request:(NSDictionary *)request {
    NSString *path = request[@"path"];
    int fd = JRFileOpenRelative(root, path, NO);
    if (fd < 0) return NO;
    @try {
        struct stat info;
        if (fstat(fd, &info) || !JRFileEntryAllowed(&info, NO)) return NO;
        JRFileSource *source = [JRFileSource fromInfo:info name:path.lastPathComponent url:nil];
        if (!source) return NO;
        JRFileUpload *upload = [[JRFileUpload alloc] initWithAccount:_account peer:_peer pin:_pin
            source:source inbox:request[@"inbox"]];
        [upload useRequestedDescriptor:fd request:request];
        @synchronized(self) {
            if (self.cancelled) return NO;
            _outgoing = upload;
        }
        void (^progress)(NSString *) = _progress;
        upload.progressHandler = ^(NSString *status, uint64_t sent, unsigned limit) {
            if (progress) progress([NSString stringWithFormat:@"正在从共享目录发送 %@ · %@", source.name,
                [NSByteCountFormatter stringFromByteCount:(long long)sent countStyle:NSByteCountFormatterCountStyleFile]]);
        };
        __block BOOL success = NO;
        upload.resultHandler = ^(NSString *status, BOOL sent) { success = sent; };
        [upload start];
        @synchronized(self) { _outgoing = nil; }
        if (success) _servedFile = source.name;
        return success;
    } @finally { close(fd); }
}

- (NSString *)serve:(NSDictionary *)request {
    if (!JRFileToken(request[@"id"]) || !JRFileToken(request[@"attempt"]) || !JRFileToken(request[@"share"]))
        return @"共享请求信息无效。";
    __block NSDictionary *response = nil;
    BOOL directory = [request[@"status"] isEqual:@"directory"];
    NSString *error = nil;
    if ([self bindGrant:request] && JRFileVirtualPath(request[@"path"])) {
        NSString *inbox = JRFileVerify(_account, _peer, _pin, _identity[@"source"], YES, &error);
        if (inbox && !self.cancelled && (directory || JRFileCanRoute(inbox, request[@"inbox"]))) {
            [_folder access:_folder.token writing:NO task:self apply:^(int root) {
                if (directory) response = JRFileDirectoryPage(root, request, self->_identity, self);
                else [self sendFromRoot:root request:request];
            }];
        }
    }
    if (self.cancelled || _servedFile) return nil;
    if (!response) {
        NSMutableDictionary *failure = [_identity mutableCopy];
        for (NSString *key in @[@"id", @"attempt", @"share"]) failure[key] = request[key];
        failure[@"op"] = @"directory";
        failure[@"error"] = @"iPad 共享已失效或所选项目不可用。";
        response = failure;
    }
    NSDictionary *ack = [_account signedExchange:_peer[@"address"] action:@"file"
        body:JRFileBody(response,nil) channel:_channel timeout:5 error:&error];
    if (![ack[@"status"] isEqual:@"ok"]) return @"共享请求未得到确认。";
    return response[@"error"];
}

- (NSString *)receive {
    if (self.cancelled || JRFileNow() - _created >= 8 || !_account.fileInbox) return nil;
    NSString *source = JRCSource(_peer[@"address"]);
    if (!source || ![JRCDigest(_pin) isEqual:_peer[@"certificate"]]) return nil;
    _channel.sourceAddress = source;
    _identity = @{@"sender":_account.deviceID, @"source":source, @"target":_peer[@"id"]};
    NSString *error = nil;
    NSDictionary *reply = [self request:@"pending" error:&error];
    if (!reply || [reply[@"status"] isEqual:@"empty"] || self.cancelled) return nil;
    if ([reply[@"status"] isEqual:@"directory"] || [reply[@"status"] isEqual:@"requestFile"])
        return [self serve:reply];
    if (![reply[@"status"] isEqual:@"ok"] || !JRFileToken(reply[@"id"]) || !JRFileToken(reply[@"attempt"]))
        return @"接收任务信息无效。";
    _job = reply;
    _receiptKey = [NSString stringWithFormat:@"%@/%@/%@", _peer[@"id"], reply[@"id"], reply[@"attempt"]];
    NSDictionary *previous = [_receipts objectForKey:_receiptKey];
    if (previous && !previous[@"sha"]) return nil; // a cancelled attempt is not a new send
    if (!JRFilePinnedDirectory(reply, _grant.token, _account.fileInbox) ||
        (reply[@"share"] && ![self bindGrant:reply])) return @"共享目录无效或授权已过期。";
    if (!JRFilePending(reply, _account.fileInbox, &_flow, JRFileNow()) ||
        !JRFileCanRoute(_folder.token, reply[@"inbox"])) return @"文件名、收件目录或任务大小无效。";
    if (_progress) _progress([NSString stringWithFormat:@"正在验证来自 %@ 的文件", _peer[@"name"]]);
    _checked = JRFileNow();
    if (!JRFileVerify(_account, _peer, _pin, source, YES, &error) || self.cancelled)
        return error ?: @"无法验证发送电脑。";
    if (previous) {
        for (NSString *key in @[@"name", @"total", @"inbox"])
            if (![previous[key] isEqual:reply[key]]) return @"重复任务信息不一致。";
        for (NSString *key in @[@"share", @"destination"])
            if (![previous[key] isEqual:(reply[key] ?: @"")]) return @"重复任务目录不一致。";
        _digest = previous[@"sha"];
        _saved = previous[@"saved"];
    } else {
        NSString *route = reply[@"inbox"];
        if (![route isEqual:@"default"] && ![[_folder available] isEqual:route]) return @"目录授权失效，请重新选择。";
        error = [self store];
        if (error) return error;
    }
    NSDictionary *ack = [self request:@"received" error:&error];
    return [ack[@"status"] isEqual:@"completed"] ? nil :
        [NSString stringWithFormat:@"已保存 %@，电脑尚未确认收件。", _saved];
}

- (void)main {
    @autoreleasepool {
        NSString *error = [self receive];
        [_channel close];
        if (_job && !_saved && !_remoteStopped && ![_receipts objectForKey:_receiptKey]) {
            [_receipts setObject:@{} forKey:_receiptKey];
            if ([JRCSource(_peer[@"address"]) isEqual:_identity[@"source"]]) {
                NSString *ignored = nil;
                NSData *body = JRFileBody(JRFilePullRequest(_identity, @"cancel", _job, 0, nil), nil);
                [_account signedExchange:_peer[@"address"] action:@"file" body:body channel:nil timeout:2 error:&ignored];
            }
        }
        if (_result && _servedFile) {
            _result([NSString stringWithFormat:@"已发送 %@ 至 %@", _servedFile, _peer[@"name"]], NO);
        } else if (_result && (error || _saved)) {
            NSString *folder = [_job[@"inbox"] isEqual:@"default"] ? @"本机收件箱" : _folder.label;
            _result(error ?: [NSString stringWithFormat:@"已保存到 %@ · %@", folder, _saved], _saved != nil);
        }
    }
}
@end
