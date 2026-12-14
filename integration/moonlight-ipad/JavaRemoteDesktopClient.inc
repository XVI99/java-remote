// Compiled once, outside the view controller implementation.
#include "JavaRemoteClipboardMedia.h"
@interface HttpManager (JRIdentity)
- (SecIdentityRef)getClientCertificate CF_RETURNS_RETAINED;
@end

@implementation JRDesktopClient {
    NSURLSession *_jrSession;
    NSData *_jrPin;
    JRClipTransfer *_jrPendingClip;
    NSURL *_jrBase;
    dispatch_group_t _jrRequest;
    NSDictionary *_jrReport;
    NSTimeInterval _jrReceived;
    BOOL _jrFetching;
}

- (id)initWithAddress:(NSString *)endpoint httpsPort:(unsigned short)port serverCert:(NSData *)cert {
    if (!cert.length || !port || !endpoint.length) return nil;
    if ((self = [super initWithAddress:endpoint httpsPort:port serverCert:cert])) {
        NSURLComponents *components = [NSURLComponents new];
        components.scheme = @"https";
        components.host = [Utils addressPortStringToAddress:endpoint];
        components.port = @(port);
        _jrBase = components.URL;
        if (!_jrBase.host.length) return nil;
        _jrPin = [cert copy];
        _jrRequest = dispatch_group_create();
        NSURLSessionConfiguration *configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration;
        configuration.timeoutIntervalForRequest = 2;
        configuration.timeoutIntervalForResource = 4;
        configuration.URLCache = nil;
        configuration.URLCredentialStorage = nil;
        configuration.HTTPCookieStorage = nil;
        configuration.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
        _jrSession = [NSURLSession sessionWithConfiguration:configuration delegate:self delegateQueue:nil];
    }
    return self;
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task
    willPerformHTTPRedirection:(NSHTTPURLResponse *)response newRequest:(NSURLRequest *)request
    completionHandler:(void (^)(NSURLRequest *))completion {
    completion(nil);
}

- (void)URLSession:(NSURLSession *)session didReceiveChallenge:(NSURLAuthenticationChallenge *)challenge
    completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential *))completion {
    NSURLProtectionSpace *space = challenge.protectionSpace;
    NSURLCredential *credential = nil;
    if ([space.host isEqualToString:_jrBase.host] && space.port == _jrBase.port.integerValue) {
        if ([space.authenticationMethod isEqualToString:NSURLAuthenticationMethodServerTrust] && space.serverTrust) {
            NSArray *chain = CFBridgingRelease(SecTrustCopyCertificateChain(space.serverTrust));
            SecCertificateRef peer = (__bridge SecCertificateRef)chain.firstObject;
            NSData *leaf = peer ? CFBridgingRelease(SecCertificateCopyData(peer)) : nil;
            if ([_jrPin isEqualToData:leaf]) credential = [NSURLCredential credentialForTrust:space.serverTrust];
        } else if ([space.authenticationMethod isEqualToString:NSURLAuthenticationMethodClientCertificate]) {
            SecIdentityRef identity = [self getClientCertificate];
            if (identity) {
                credential = [NSURLCredential credentialWithIdentity:identity certificates:nil
                    persistence:NSURLCredentialPersistenceNone];
                CFRelease(identity);
            }
        }
    }
    completion(credential ? NSURLSessionAuthChallengeUseCredential : NSURLSessionAuthChallengeCancelAuthenticationChallenge,
               credential);
}

- (void)close {
    @synchronized(self) {
        [_jrSession invalidateAndCancel];
        _jrSession = nil;
        _jrPendingClip = nil;
        _jrReport = nil;
    }
}

- (void)exchangePath:(NSString *)path body:(NSData *)body done:(void (^)(NSDictionary *))done {
    NSURL *url = [NSURL URLWithString:path relativeToURL:_jrBase].absoluteURL;
    NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
    if (body) {
        request.HTTPMethod = @"POST";
        request.HTTPBody = body;
        [request setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];
    }
    NSUInteger limit = [path isEqual:@"/jrc/clipboard/v2"] ? 2 * JRClipChunk + 512 : 131072;
    NSURLSessionDataTask *task;
    @synchronized(self) {
        task = [_jrSession dataTaskWithRequest:request completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
            NSDictionary *result = nil;
            if (!error && [(NSHTTPURLResponse *)response statusCode] == 200 && data.length && data.length <= limit) {
                id object = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
                if ([object isKindOfClass:NSDictionary.class]) result = object;
            }
            done(result);
        }];
    }
    if (task) [task resume];
    else done(nil);
}

- (void)readPath:(NSString *)path done:(void (^)(NSDictionary *))done {
    [self exchangePath:path body:nil done:done];
}

- (void)requestFormat:(JRLiveSize)target host:(JRLiveReport)host autoKbps:(int)autoKbps completion:(void (^)(BOOL refused))completion {
    NSDictionary *payload = JRLiveBody(target, host, autoKbps);
    NSData *body = payload ? [NSJSONSerialization dataWithJSONObject:payload options:0 error:NULL] : nil;
    if (!body.length || body.length > 512) { completion(YES); return; }
    [self exchangePath:@"/jrc/format" body:body done:^(NSDictionary *result) {
        // A transport error is ambiguous. Poll the serial instead of retrying.
        uint64_t serial;
        BOOL refused = result && (!JRDesktopBoolean(result[@"ok"]) || ![result[@"ok"] boolValue] ||
                                   !JRDesktopUInt64(result[@"serial"], &serial) || serial != host.serial + 1);
        completion(refused);
    }];
}

static BOOL JRDecimalString(id value, NSUInteger digits) {
    if (![value isKindOfClass:NSString.class] || ![value length] || [value length] > digits) return NO;
    return [value rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:@"0123456789"].invertedSet].location == NSNotFound;
}

- (void)startReport {
    @synchronized(self) {
        if (!_jrSession || _jrFetching) return;
        _jrFetching = YES;
        dispatch_group_enter(_jrRequest);
    }
    NSTimeInterval sampled = NSProcessInfo.processInfo.systemUptime;
    [self readPath:@"/jrc/desktop" done:^(NSDictionary *result) {
        @synchronized(self) {
            self->_jrFetching = NO;
            if (self->_jrSession && [result[@"protocol"] isEqual:@1]) {
                NSMutableDictionary *report = [NSMutableDictionary dictionary];
                report[@"clipSampled"] = @(sampled);
                if (JRIdleDesktop(result, result[@"displays"])) report[@"idleConfirmed"] = @YES;
                if (!CGRectIsNull(JRCanvas(result[@"displays"]))) report[@"displays"] = result[@"displays"];
                if ([result[@"encoderKbps"] isKindOfClass:NSNumber.class]) report[@"encoderKbps"] = result[@"encoderKbps"];
                JRLiveReport live;
                if (JRReadLiveFormat(result[@"liveFormat"], &live)) report[@"liveFormat"] = result[@"liveFormat"];
                // If a host advertises scoped access, malformed/missing grants stay closed.
                if (result[@"sessionAccess"] || self->_jrReport[@"sessionAccess"]) {
                    report[@"sessionAccess"] = @YES;
                    if (JRClipGrant(result)) {
                        report[@"textScope"] = result[@"textScope"];
                        report[@"clipboardRevision"] = result[@"clipboardRevision"];
                        if (JRClipV2(result)) report[@"clipboardBundle"] = @2;
                    }
                }
                NSDictionary *privacy = result[@"privacy"];
                if ([privacy isKindOfClass:NSDictionary.class] && [privacy[@"phase"] isKindOfClass:NSString.class] &&
                    [privacy[@"authorized"] isKindOfClass:NSNumber.class]) report[@"privacy"] = privacy;
                self->_jrReport = report.copy;
                self->_jrReceived = NSProcessInfo.processInfo.systemUptime;
            }
        }
        dispatch_group_leave(self->_jrRequest);
    }];
}

// Runs on the workbench's background launch queue, in parallel with app discovery.
- (NSArray *)initialScreens {
    if (NSThread.isMainThread) return nil;
    dispatch_group_wait(_jrRequest, dispatch_time(DISPATCH_TIME_NOW, 400 * NSEC_PER_MSEC));
    return self.latestReport[@"displays"];
}

// Foreground file sends and recovery use a new, pinned client on their
// own background queue. A cached discovery record cannot authorize either.
- (BOOL)confirmPairing {
    if (NSThread.isMainThread) return NO;
    @synchronized(self) {
        if (!_jrSession || _jrFetching || _jrReport) return NO;
    }
    [self startReport];
    return dispatch_group_wait(_jrRequest, dispatch_time(DISPATCH_TIME_NOW, 2LL * NSEC_PER_SEC)) == 0 &&
           self.latestReport != nil;
}

// Only the background relaunch operation may call this. Recheck immediately
// after validating application identity: somebody else may have connected
// during discovery. There is no takeover or terminate-and-retry path.
- (BOOL)confirmIdleScreens:(NSArray *)screens {
    if (![self confirmPairing]) return NO;
    NSDictionary *report = self.latestReport;
    return [report[@"idleConfirmed"] boolValue] && [report[@"displays"] isEqual:screens];
}

- (NSDictionary *)latestReport {
    @synchronized(self) {
        return NSProcessInfo.processInfo.systemUptime - _jrReceived <= 3.0 ? _jrReport : nil;
    }
}

static int JRHexValue(unichar c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
}

// A separate pinned client carries every clipboard chunk. Keep binary
// conversion and image work off the main queue and away from telemetry.
- (void)advanceClipboard:(JRClipTransfer *)transfer
                  valid:(BOOL (^)(void))valid pace:(unsigned (^)(void))pace
             completion:(void (^)(JRClipOutcome, NSDictionary *, NSString *))completion {
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        @autoreleasepool {
            NSDictionary *part = [transfer request];
            NSData *body = part ? [NSJSONSerialization dataWithJSONObject:part options:0 error:NULL] : nil;
            if (!body.length || body.length > 2 * JRClipChunk + 512) {
                completion(JRClipInvalid, nil, nil);
                return;
            }
            dispatch_async(dispatch_get_main_queue(), ^{
                // Recheck mode, generation and local changeCount before every
                // chunk, including the final, independently authorized commit.
                if (!valid()) { completion(JRClipChanged, nil, nil); return; }
                [self exchangePath:@"/jrc/clipboard/v2" body:body done:^(NSDictionary *result) {
                    JRClipOutcome state = [transfer consume:result];
                    if (state == JRClipContinue) {
                        BOOL commitNext = [part[@"op"] isEqual:@"push"] && [result[@"offset"] isEqual:part[@"total"]];
                        dispatch_async(dispatch_get_main_queue(), ^{
                            if (!valid()) { completion(JRClipChanged, nil, nil); return; }
                            unsigned delay = commitNext ? 0 : pace();
                            if (!delay) {
                                [self advanceClipboard:transfer valid:valid pace:pace completion:completion];
                                return;
                            }
                            // The timer keeps no payload alive after close, even
                            // while waiting several seconds on a saturated link.
                            @synchronized(self) {
                                if (!self->_jrSession) return;
                                self->_jrPendingClip = transfer;
                            }
                            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)delay * NSEC_PER_MSEC),
                                           dispatch_get_main_queue(), ^{
                                JRClipTransfer *next;
                                @synchronized(self) {
                                    next = self->_jrPendingClip;
                                    self->_jrPendingClip = nil;
                                }
                                if (!next) return;
                                if (!valid()) { completion(JRClipChanged, nil, nil); return; }
                                [self advanceClipboard:next valid:valid pace:pace completion:completion];
                            });
                        });
                        return;
                    }
                    if (state != JRClipComplete) { completion(state, nil, nil); return; }
                    NSDictionary *item = transfer.received ? JRClipDecode(transfer.received) : nil;
                    if (transfer.received && !item) { completion(JRClipInvalid, nil, nil); return; }
                    // Decoding and the final HTTP response can take time. Do
                    // not publish a stale local item or paste a different copy.
                    [self readPath:@"/jrc/desktop" done:^(NSDictionary *status) {
                        if (![status[@"protocol"] isEqual:@1] || !JRClipV2(status) ||
                            ![status[@"textScope"] isEqual:transfer.scope]) completion(JRClipUnavailable, nil, nil);
                        else if (![status[@"clipboardRevision"] isEqual:transfer.revision]) completion(JRClipChanged, nil, nil);
                        else completion(JRClipComplete, item, transfer.revision);
                    }];
                }];
            });
        }
    });
}

// The Windows service sends hexadecimal UTF-16LE chunks. Decode only after
// reassembly so surrogate pairs can span a 32 KiB boundary.
- (void)readChunk:(NSMutableData *)payload revision:(NSString *)revision size:(NSUInteger)size
       previous:(NSString *)previous scope:(NSString *)scope completion:(void (^)(NSString *, NSString *))completion {
    NSString *path = [NSString stringWithFormat:@"/jrc/clipboard?revision=%@&offset=%lu",
                      revision ?: @"0", (unsigned long)payload.length];
    if (scope) {
        if (!JRDecimalString(scope, 20) || [scope hasPrefix:@"0"]) { completion(nil, nil); return; }
        path = [path stringByAppendingFormat:@"&scope=%@", scope];
    }
    [self readPath:path done:^(NSDictionary *part) {
        NSString *rev = part[@"revision"], *hex = part[@"data"], *total = part[@"bytes"];
        if (![part[@"ok"] isEqual:@YES] ||
            ![part[@"encoding"] isEqual:@"utf-16le"] || ![hex isKindOfClass:NSString.class] ||
            !JRDecimalString(rev, 20) ||
            ![total isKindOfClass:NSString.class] || total.longLongValue < 0 ||
            ![part[@"offset"] isEqual:@(payload.length).stringValue]) {
            completion(nil, nil);
            return;
        }
        NSUInteger bytes = revision ? size : (NSUInteger)total.longLongValue;
        if ((revision && ![revision isEqualToString:rev]) || ![total isEqual:@(bytes).stringValue] ||
            (bytes & 1) || payload.length > bytes || hex.length != 2 * MIN((NSUInteger)32768, bytes - payload.length)) {
            completion(nil, nil);
            return;
        }
        // When enabling automatic sync, remember the current revision without
        // overwriting the iPad clipboard. Only subsequent copies are delivered.
        if (!JRClipRoom(bytes)) { completion(nil, nil); return; }
        if (![part[@"hasText"] isEqual:@YES] ||
            (!revision && previous && (!previous.length || [rev isEqual:previous]))) {
            completion(nil, rev);
            return;
        }
        uint8_t buffer[32768];
        for (NSUInteger i = 0; i < hex.length; i += 2) {
            int hi = JRHexValue([hex characterAtIndex:i]), lo = JRHexValue([hex characterAtIndex:i+1]);
            if (hi < 0 || lo < 0) { completion(nil, nil); return; }
            buffer[i/2] = (uint8_t)((hi << 4) | lo);
        }
        NSUInteger available = os_proc_available_memory();
        if (available && available < MAX(4 * 1024 * 1024, payload.length * 2)) { completion(nil, nil); return; }
        [payload appendBytes:buffer length:hex.length / 2];
        if (payload.length == bytes) {
            completion([[NSString alloc] initWithData:payload encoding:NSUTF16LittleEndianStringEncoding], rev);
        } else {
            [self readChunk:payload revision:rev size:bytes previous:previous scope:scope completion:completion];
        }
    }];
}

- (void)readTextSince:(NSString *)previous scope:(NSString *)scope completion:(void (^)(NSString *, NSString *))completion {
    [self readChunk:[NSMutableData data] revision:nil size:0 previous:previous scope:scope completion:completion];
}
@end
