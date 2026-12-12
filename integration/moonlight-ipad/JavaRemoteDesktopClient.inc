// Compiled once, outside the view controller implementation.
@interface HttpManager (JRIdentity)
- (SecIdentityRef)getClientCertificate CF_RETURNS_RETAINED;
@end

@implementation JRDesktopClient {
    NSURLSession *_jrSession;
    NSData *_jrPin;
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
        _jrReport = nil;
    }
}

- (void)readPath:(NSString *)path done:(void (^)(NSDictionary *))done {
    NSURL *url = [NSURL URLWithString:path relativeToURL:_jrBase].absoluteURL;
    NSURLSessionDataTask *task;
    @synchronized(self) {
        task = [_jrSession dataTaskWithURL:url completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
            NSDictionary *result = nil;
            if (!error && [(NSHTTPURLResponse *)response statusCode] == 200 && data.length && data.length <= 131072) {
                id object = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
                if ([object isKindOfClass:NSDictionary.class]) result = object;
            }
            done(result);
        }];
    }
    if (task) [task resume];
    else done(nil);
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
    [self readPath:@"/jrc/desktop" done:^(NSDictionary *result) {
        @synchronized(self) {
            self->_jrFetching = NO;
            if (self->_jrSession && [result[@"protocol"] isEqual:@1]) {
                NSMutableDictionary *report = [NSMutableDictionary dictionary];
                if (!CGRectIsNull(JRCanvas(result[@"displays"]))) report[@"displays"] = result[@"displays"];
                if ([result[@"encoderKbps"] isKindOfClass:NSNumber.class]) report[@"encoderKbps"] = result[@"encoderKbps"];
                // If a host advertises scoped access, malformed/missing grants stay closed.
                if (result[@"sessionAccess"] || self->_jrReport[@"sessionAccess"]) {
                    report[@"sessionAccess"] = @YES;
                    NSString *scope = result[@"textScope"], *revision = result[@"clipboardRevision"];
                    if ([result[@"sessionAccess"] isEqual:@YES] && JRDecimalString(scope, 20) &&
                        ![scope hasPrefix:@"0"] && JRDecimalString(revision, 10)) {
                        report[@"textScope"] = scope;
                        report[@"clipboardRevision"] = revision;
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
