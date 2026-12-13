// Main-queue owner of foreground presence and the current inbox. Idle
// polling is restricted to directly verified, previously pinned peers.
// Streaming keeps only its own peer online on a separate utility queue.
static BOOL JRFileMatches(NSDictionary *peer, NSData *pin, NSDictionary *row, NSData *currentPin) {
    if (!pin.length || ![pin isEqual:currentPin] || ![JRCDigest(pin) isEqual:row[@"certificate"]] ||
        [row[@"removed"] boolValue] || ![row[@"host"] boolValue] || ![row[@"files"] boolValue]) return NO;
    for (NSString *key in @[@"id", @"address", @"port", @"name", @"certificate"])
        if (![peer[key] isEqual:row[key]]) return NO;
    return YES;
}

@interface JRFileReceiver : NSObject
@property(nonatomic, copy) void (^didUpdate)(NSString *);
@property(nonatomic, copy) void (^resync)(void);
@property(nonatomic, copy) void (^refreshSheet)(BOOL);
@property(nonatomic, readonly) JRCAccount *account;
@property(nonatomic, readonly) JRFileFolder *folder;
@property(nonatomic, readonly) NSString *status;
@property(nonatomic, readonly) BOOL changing;
@property(nonatomic, readonly) BOOL receiving;
@property(nonatomic, readonly) NSString *sharePeer;
@property(nonatomic, readonly) BOOL sharing;
- (void)focus:(NSString *)identifier;
- (void)toggleShare;
- (instancetype)initWithAccount:(JRCAccount *)account;
- (void)changeFolder:(NSURL *)url;
- (void)cancelDownload;
- (void)observe:(NSDictionary *)data pin:(NSData *)pin;
- (void)reconcile:(NSDictionary *)rows pins:(NSDictionary *)pins;
- (void)stream:(NSDictionary *)peer pin:(NSData *)pin;
- (void)stop;
@end

@implementation JRFileReceiver {
    NSOperationQueue *_queue, *_heartbeat;
    dispatch_queue_t _storage;
    NSCache *_receipts;
    NSMutableDictionary *_hosts, *_jobs;
    JRFileDownload *_current;
    JRFileGrant *_grant;
    NSString *_selection;
    NSDictionary *_stream;
    BOOL _sessionShare, _shareStopped;
    NSData *_streamPin;
    NSUInteger _generation;
    double _nextHeartbeat, _nextFolderCheck;
    BOOL _active, _stopped, _verifying;
    NSTimer *_timer;
}

- (instancetype)initWithAccount:(JRCAccount *)account {
    if ((self = [super init])) {
        _account = account;
        _hosts = [NSMutableDictionary dictionary];
        _jobs = [NSMutableDictionary dictionary];
        _queue = [NSOperationQueue new];
        _heartbeat = [NSOperationQueue new];
        _queue.maxConcurrentOperationCount = _heartbeat.maxConcurrentOperationCount = 1;
        _queue.qualityOfService = _heartbeat.qualityOfService = NSQualityOfServiceUtility;
        _storage = dispatch_queue_create("io.giantsremote.ipad.inbox", DISPATCH_QUEUE_SERIAL);
        _receipts = [NSCache new];
        _receipts.countLimit = 96;
        NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
        [center addObserver:self selector:@selector(suspend:) name:UIApplicationWillResignActiveNotification object:nil];
        [center addObserver:self selector:@selector(suspend:) name:UIApplicationDidEnterBackgroundNotification object:nil];
        [center addObserver:self selector:@selector(resume:) name:UIApplicationDidBecomeActiveNotification object:nil];
        __weak typeof(self) weakSelf = self;
        _timer = [NSTimer scheduledTimerWithTimeInterval:2 repeats:YES block:^(NSTimer *timer) {
            if (!weakSelf) [timer invalidate];
            else [weakSelf poll];
        }];
        [self resume:nil];
    }
    return self;
}

- (void)dealloc {
    [_timer invalidate];
    [_queue cancelAllOperations];
    [_heartbeat cancelAllOperations];
    [NSNotificationCenter.defaultCenter removeObserver:self];
}

- (void)notify:(BOOL)filesChanged {
    if (_stopped) return;
    if (_didUpdate) _didUpdate(_status);
    if (_refreshSheet) _refreshSheet(filesChanged);
}

- (void)suspend:(NSNotification *)note {
    _active = NO;
    [self revokeShare];
    ++_generation;
    _account.fileInbox = nil;
    [_queue cancelAllOperations];
    [_heartbeat cancelAllOperations];
    [_jobs removeAllObjects];
    [_hosts removeAllObjects];
    _verifying = NO;
    if (_current) {
        _status = @"已离开前台，接收已停止。";
        _current = nil;
        [self notify:YES];
    }
}

- (void)stop {
    _stopped = YES;
    [self suspend:nil];
    [_timer invalidate];
    [NSNotificationCenter.defaultCenter removeObserver:self];
}

- (void)resume:(NSNotification *)note {
    if (_stopped || _active || UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    _active = YES;
    _nextHeartbeat = 0;
    [self refreshFolder:nil change:NO];
}

- (void)refreshFolder:(NSURL *)url change:(BOOL)change {
    if (_stopped || !_active || _changing) return;
    _changing = YES;
    if (change) [self notify:NO];
    JRCAccount *account = _account;
    JRFileFolder *old = _folder;
    dispatch_async(_storage, ^{
        JRFileFolder *folder = change ? [JRFileFolder change:account to:url] : old;
        BOOL failed = change && !folder;
        if (!folder) folder = [JRFileFolder load:account];
        NSString *route = [folder available];
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_changing = NO;
            if (self->_stopped) return;
            self->_folder = folder;
            self->_nextFolderCheck = JRFileNow() + 24;
            if (!self->_active) return;
            BOOL announce = ![account.fileInbox isEqual:route];
            if (announce) [self revokeShare];
            account.fileInbox = route;
            if (failed) self->_status = @"无法保存目录授权，请选择可写的本地文件夹。";
            else if (change && !self->_current) self->_status = @"接收目录已更新。";
            if (announce || change) {
                [self notify:NO];
                self->_nextHeartbeat = 0;
                if (!self->_stream && self.resync) self.resync();
            }
        });
    });
}

- (BOOL)sharing { return _grant != nil; }

- (NSString *)sharePeer {
    if (_grant) return _grant.peer[@"name"];
    if (!_selection || !_active || !_folder || [_account.fileInbox isEqual:@"unavailable"] ||
        ![_account.fileInbox isEqual:_folder.token]) return nil;
    NSDictionary *entry = _hosts[_selection];
    return entry && JRFileNow() - [entry[@"seen"] doubleValue] < 18 ? entry[@"peer"][@"name"] : nil;
}

- (void)focus:(NSString *)identifier {
    if (_grant && ![_grant.peer[@"id"] isEqual:identifier]) [self revokeShare];
    _selection = [identifier copy];
}

- (void)revokeShare {
    if (!_grant) return;
    [_grant revoke];
    _grant = nil;
    _sessionShare = NO;
    _account.fileShare = nil;
    _nextHeartbeat = 0;
    _status = @"已停止共享文件夹。";
    [self notify:NO];
}

- (void)toggleShare {
    _shareStopped = _grant != nil;
    if (_grant) {
        [self revokeShare];
    } else {
        if (!self.sharePeer || _changing || !_active ||
            UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
        NSDictionary *entry = _hosts[_selection];
        _grant = [[JRFileGrant alloc] initWithPeer:entry[@"peer"] pin:entry[@"pin"] folder:_folder];
        _account.fileShare = @{@"address":_grant.peer[@"address"], @"inbox":_folder.token, @"token":_grant.token};
        _status = [NSString stringWithFormat:@"正在共享给 %@", self.sharePeer];
        _nextHeartbeat = 0;
        [self notify:NO];
    }
    if (!_stream && _resync) _resync();
}

- (void)changeFolder:(NSURL *)url {
    [self revokeShare];
    [self refreshFolder:url change:YES];
}

- (BOOL)receiving { return _current != nil; }

- (void)cancelDownload {
    if (!_current) return;
    [_current cancel];
    _current = nil;
    _status = @"已停止接收，请核对收件箱。";
    [self notify:YES];
}

- (void)forget:(NSString *)identifier {
    if ([_grant.peer[@"id"] isEqual:identifier]) [self revokeShare];
    JRFileDownload *job = _jobs[identifier];
    if (_current && job == _current) [self cancelDownload];
    [job cancel];
    [_jobs removeObjectForKey:identifier];
    [_hosts removeObjectForKey:identifier];
}

- (void)reconcile:(NSDictionary *)rows pins:(NSDictionary *)pins {
    for (NSString *identifier in _hosts.allKeys) {
        NSDictionary *entry = _hosts[identifier];
        if (!JRFileMatches(entry[@"peer"], entry[@"pin"], rows[identifier], pins[identifier]))
            [self forget:identifier];
    }
}

- (void)observe:(NSDictionary *)data pin:(NSData *)pin {
    NSDictionary *peer = data[@"self"];
    NSString *identifier = peer[@"id"];
    if (!_active || !identifier || (_stream && ![_stream[@"id"] isEqual:identifier])) return;
    if (!JRFileMatches(peer, pin, peer, pin) || !JRFileInbox(data,peer)) {
        [self forget:identifier];
        return;
    }
    NSDictionary *old = _hosts[identifier];
    if (old && !JRFileMatches(old[@"peer"], old[@"pin"], peer, pin)) [self forget:identifier];
    _hosts[identifier] = @{@"peer":peer, @"pin":pin, @"seen":@(JRFileNow())};
    if ([_selection isEqual:identifier] && _refreshSheet) _refreshSheet(NO);
}

- (void)stream:(NSDictionary *)peer pin:(NSData *)pin {
    ++_generation;
    [_heartbeat cancelAllOperations];
    _verifying = NO;
    if (_sessionShare) [self revokeShare];
    _shareStopped = NO;
    _stream = [peer copy];
    _streamPin = [pin copy];
    _nextHeartbeat = 0;
    if (!_stream) return;
    if (_grant && !JRFileMatches(_grant.peer, _grant.pin, peer, pin)) [self revokeShare];
    for (NSString *identifier in _hosts.allKeys)
        if (![identifier isEqual:_stream[@"id"]]) [self forget:identifier];
    [self poll];
}

- (void)heartbeat {
    if (_verifying || !_stream || JRFileNow() < _nextHeartbeat ||
        !JRFileMatches(_stream, _streamPin, _stream, _streamPin)) return;
    _verifying = YES;
    _nextHeartbeat = JRFileNow() + 7.9;
    NSUInteger generation = _generation;
    NSDictionary *peer = _stream;
    NSData *pin = _streamPin;
    JRCAccount *account = _account;
    [_heartbeat addOperationWithBlock:^{
        NSString *error = nil;
        NSDictionary *data = [account exchange:peer[@"address"] devices:@[] pin:nil receiving:YES error:&error];
        dispatch_async(dispatch_get_main_queue(), ^{
            if (generation != self->_generation || !self->_active) return;
            self->_verifying = NO;
            if (!data) return;
            if (JRFileInbox(data,peer)) [self observe:data pin:pin];
            else [self forget:peer[@"id"]];
        });
    }];
}

- (void)poll {
    if (!_active || _stopped || UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    if (!_folder || (JRFileToken(_folder.token) && JRFileNow() >= _nextFolderCheck))
        [self refreshFolder:nil change:NO];
    if (!_folder || !_account.fileInbox) return;
    // The app-owned inbox is available only to the selected, pinned stream.
    // Custom Files bookmarks never become implicit shares.
    if (_stream && !_grant && !_shareStopped && [_folder.token isEqual:@"default"] &&
        [_selection isEqual:_stream[@"id"]] && self.sharePeer &&
        JRFileMatches(_stream,_streamPin,_hosts[_selection][@"peer"],_hosts[_selection][@"pin"])) {
        [self toggleShare];
        _sessionShare = _grant != nil;
    }
    [self heartbeat];
    if (_grant && JRFileNow() - [_hosts[_grant.peer[@"id"]][@"seen"] doubleValue] >= 18) [self revokeShare];
    if (_current || _changing) return;
    for (NSString *identifier in _hosts.allKeys) {
        NSDictionary *entry = _hosts[identifier];
        if (_jobs[identifier] || JRFileNow() - [entry[@"seen"] doubleValue] >= 18) continue;
        JRFileDownload *job = [[JRFileDownload alloc] initWithAccount:_account peer:entry[@"peer"]
            pin:entry[@"pin"] folder:_folder receipts:_receipts];
        if ([_grant.peer[@"id"] isEqual:identifier]) job.grant = _grant;
        _jobs[identifier] = job;
        __weak typeof(self) weakSelf = self;
        __weak JRFileDownload *weakJob = job;
        job.progress = ^(NSString *text) {
            dispatch_async(dispatch_get_main_queue(), ^{
                typeof(self) owner = weakSelf;
                JRFileDownload *active = weakJob;
                if (!owner || !active || active.cancelled || owner->_jobs[identifier] != active) return;
                owner->_current = active;
                owner->_status = text;
                [owner notify:NO];
            });
        };
        job.result = ^(NSString *text, BOOL saved) {
            dispatch_async(dispatch_get_main_queue(), ^{
                typeof(self) owner = weakSelf;
                JRFileDownload *active = weakJob;
                if (!owner || !active || owner->_jobs[identifier] != active) return;
                owner->_current = nil;
                if (!active.cancelled || saved) owner->_status = text;
                [owner notify:saved];
            });
        };
        job.completionBlock = ^{
            dispatch_async(dispatch_get_main_queue(), ^{
                typeof(self) owner = weakSelf;
                if (!owner || owner->_jobs[identifier] != weakJob) return;
                if (owner->_current && owner->_current == weakJob) {
                    owner->_current = nil;
                    [owner notify:NO];
                }
                [owner->_jobs removeObjectForKey:identifier];
            });
        };
        [_queue addOperation:job];
    }
}
@end
