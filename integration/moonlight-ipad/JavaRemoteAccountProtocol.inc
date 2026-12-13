// Included once before MainFrameViewController's implementation.
#import "../JavaRemoteAccountCrypto.h"
#import <CommonCrypto/CommonKeyDerivation.h>
#import <limits.h>
#import <arpa/inet.h>
#import <ifaddrs.h>
#import <sys/socket.h>
#import <string.h>
#import <unistd.h>

static const NSUInteger JRCMaxBody = 65536;

static long long JRCNow(void) {
    return (long long)(NSDate.date.timeIntervalSince1970 * 1000);
}

static BOOL JRCMatches(id value, NSString *pattern) {
    return [value isKindOfClass:NSString.class] &&
           [value rangeOfString:pattern options:NSRegularExpressionSearch].location != NSNotFound;
}

static BOOL JRCTailscale(NSString *address) {
    struct in_addr ip;
    return JRCMatches(address, @"\\A[0-9.]{7,15}\\z") &&
           inet_pton(AF_INET, address.UTF8String, &ip) == 1 &&
           (ntohl(ip.s_addr) & 0xffc00000U) == 0x64400000U;
}

// Windows binds the advertised device to the actual source of the POST.
// Resolve the routed interface without sending any datagrams. A cellular
// address in shared address space alone does not establish a VPN route.
static NSString *JRCSource(NSString *address) {
    if (!JRCTailscale(address)) return nil;
    struct sockaddr_in remote = {.sin_len = sizeof(remote), .sin_family = AF_INET, .sin_port = htons(17881)};
    inet_pton(AF_INET, address.UTF8String, &remote.sin_addr);
    int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (fd < 0) return nil;
    struct sockaddr_in local = {0};
    socklen_t length = sizeof(local);
    BOOL routed = connect(fd, (struct sockaddr *)&remote, sizeof(remote)) == 0 &&
                  getsockname(fd, (struct sockaddr *)&local, &length) == 0;
    close(fd);
    if (!routed || local.sin_addr.s_addr == remote.sin_addr.s_addr) return nil;
    struct ifaddrs *interfaces = NULL;
    if (getifaddrs(&interfaces)) return nil;
    NSString *result = nil;
    for (struct ifaddrs *it = interfaces; it; it = it->ifa_next) {
        if (!it->ifa_addr || it->ifa_addr->sa_family != AF_INET || strncmp(it->ifa_name, "utun", 4)) continue;
        if (((struct sockaddr_in *)it->ifa_addr)->sin_addr.s_addr != local.sin_addr.s_addr) continue;
        char ip[INET_ADDRSTRLEN];
        if (inet_ntop(AF_INET, &local.sin_addr, ip, sizeof(ip))) result = [NSString stringWithUTF8String:ip];
        break;
    }
    freeifaddrs(interfaces);
    return JRCTailscale(result) ? result : nil;
}

static NSString *JRCNormalize(NSString *input) {
    if (![input isKindOfClass:NSString.class]) return nil;
    // Normalize first: compatibility spaces become ordinary spaces before Java-style trimming.
    NSCharacterSet *spaces = [NSCharacterSet characterSetWithCharactersInString:
        @"\t\n\v\f\r\x1c\x1d\x1e\x1f \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000"];
    NSString *name = [[[input precomposedStringWithCompatibilityMapping]
                       stringByTrimmingCharactersInSet:spaces] lowercaseString];
    return name.length && name.length <= 128 && !JRCMatches(name, @"\\p{Cc}") ? name : nil;
}

static NSData *JRCKey(NSString *name, NSString *password) {
    if (!name || !password.length || password.length > 1024) return nil;
    // sizeof includes the NUL separator required by UserAccount.fromPassword.
    static const char prefix[] = "JavaRemote peer account v1";
    NSMutableData *salt = [NSMutableData dataWithBytes:prefix length:sizeof(prefix)];
    [salt appendData:[name dataUsingEncoding:NSUTF8StringEncoding]];
    NSData *utf8 = [password dataUsingEncoding:NSUTF8StringEncoding];
    if (!utf8) return nil;
    NSMutableData *key = [NSMutableData dataWithLength:32];
    int result = CCKeyDerivationPBKDF(kCCPBKDF2, utf8.bytes, utf8.length, salt.bytes, salt.length,
                                       kCCPRFHmacAlgSHA256, 600000, key.mutableBytes, key.length);
    return result == kCCSuccess ? key : nil;
}

static NSString *JRCSign(NSData *key, NSString *domain, NSString *content) {
    NSMutableData *message = [[domain dataUsingEncoding:NSASCIIStringEncoding] mutableCopy];
    [message appendBytes:"\0" length:1];
    [message appendData:[content dataUsingEncoding:NSASCIIStringEncoding]];
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CCHmac(kCCHmacAlgSHA256, key.bytes, key.length, message.bytes, message.length, digest);
    return JRCHex(digest);
}

static NSString *JRCProof(NSData *key, NSString *domain, NSString *address, NSString *action,
                          NSString *nonce, NSString *binding, NSData *body) {
    NSString *content = [NSString stringWithFormat:@"%@\n%@\n%@\n%@\n%@", address, action, nonce, binding, JRCDigest(body)];
    return JRCSign(key, domain, content);
}

static BOOL JRCVerify(NSString *expected, NSString *actual) {
    NSData *left = [expected dataUsingEncoding:NSASCIIStringEncoding];
    NSData *right = [actual dataUsingEncoding:NSASCIIStringEncoding];
    if (left.length != 64 || right.length != 64) return NO;
    const uint8_t *a = left.bytes, *b = right.bytes;
    volatile uint8_t difference = 0;
    for (NSUInteger i = 0; i < 64; i++) difference |= a[i] ^ b[i];
    return difference == 0;
}

static BOOL JRCInteger(id value, long long minimum, long long maximum) {
    if (![value isKindOfClass:NSNumber.class] || CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID() ||
        CFNumberIsFloatType((__bridge CFNumberRef)value)) return NO;
    return [value longLongValue] >= minimum && [value longLongValue] <= maximum;
}

static BOOL JRCDevice(id row) {
    // Inbox capabilities are direct-response metadata only. Never persist
    // or relay one nested in a device record.
    if (![row isKindOfClass:NSDictionary.class] || row[@"fileInbox"] || row[@"tabletFiles"] || row[@"tabletShare"] ||
        row[@"fileChallenge"] || row[@"controlPem"] || row[@"controlProof"]) return NO;
    NSString *name = row[@"name"];
    return JRCMatches(row[@"id"], @"\\A[a-f0-9-]{36}\\z") && [[NSUUID alloc] initWithUUIDString:row[@"id"]] &&
           [name isKindOfClass:NSString.class] && [name stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length &&
           [name lengthOfBytesUsingEncoding:NSUTF8StringEncoding] <= 128 && !JRCMatches(name, @"\\p{Cc}") &&
           JRCTailscale(row[@"address"]) && JRCInteger(row[@"port"], 1029, 65514) &&
           JRCMatches(row[@"certificate"], @"\\A[a-f0-9]{64}\\z") && JRCInteger(row[@"seen"], 0, LLONG_MAX - 2) &&
           (!row[@"revision"] || JRCInteger(row[@"revision"], 0, LLONG_MAX - 2)) &&
           (!row[@"host"] || CFGetTypeID((__bridge CFTypeRef)row[@"host"]) == CFBooleanGetTypeID()) &&
           (!row[@"files"] || CFGetTypeID((__bridge CFTypeRef)row[@"files"]) == CFBooleanGetTypeID()) &&
           (!row[@"removed"] || CFGetTypeID((__bridge CFTypeRef)row[@"removed"]) == CFBooleanGetTypeID());
}

static BOOL JRCHasHost(NSDictionary *row) {
    if (row[@"host"]) return [row[@"host"] boolValue];
    return !([row[@"name"] isEqual:@"iPad"] && [row[@"port"] intValue] == 47989);
}

static BOOL JRCDeviceList(id rows) {
    if (![rows isKindOfClass:NSArray.class] || [rows count] > 96) return NO;
    for (id row in rows) if (!JRCDevice(row)) return NO;
    return YES;
}

// The saved cache has room for a page of deletion records separate from
// the 96 current devices. The signed v1 wire format stays at 96 rows.
static BOOL JRCStoredDevices(id rows) {
    if (![rows isKindOfClass:NSArray.class] || [rows count] > 192) return NO;
    NSUInteger live = 0, removed = 0;
    for (NSDictionary *row in rows) {
        if (!JRCDevice(row)) return NO;
        if ([row[@"removed"] boolValue]) removed++;
        else live++;
    }
    return live <= 96 && removed <= 96;
}

static NSArray *JRCDevicePage(NSDictionary *records) {
    if (records.count <= 96) return records.allValues;
    NSArray *keys = [records.allKeys sortedArrayUsingSelector:@selector(compare:)];
    NSUInteger from = (JRCNow() / 10000 * 47) % keys.count;
    NSMutableArray *rows = [NSMutableArray arrayWithCapacity:96];
    for (NSUInteger n = 0; n < 96; n++) [rows addObject:records[keys[(from+n)%keys.count]]];
    return rows;
}

static NSURLSessionConfiguration *JRCAccountOptions(void) {
    NSURLSessionConfiguration *options = NSURLSessionConfiguration.ephemeralSessionConfiguration;
    options.URLCache = nil;
    options.URLCredentialStorage = nil;
    options.HTTPCookieStorage = nil;
    options.connectionProxyDictionary = @{@"HTTPEnable": @NO, @"HTTPSEnable": @NO, @"SOCKSEnable": @NO,
                                          @"ProxyAutoConfigEnable": @NO, @"ProxyAutoDiscoveryEnable": @NO};
    return options;
}

// One ephemeral session per request, with an enforced streaming size bound.
// Reject redirects, cookies, proxying and authentication prompts.
@interface JRCAccountReply : NSObject <NSURLSessionDataDelegate>
@property(nonatomic, strong) NSHTTPURLResponse *response;
@property(nonatomic, strong) NSMutableData *body;
@property(nonatomic, strong) dispatch_semaphore_t finished;
@property(nonatomic) BOOL valid;
- (BOOL)send:(NSURLRequest *)request;
@end

@implementation JRCAccountReply
- (BOOL)send:(NSURLRequest *)request {
    if (!JRCSource(request.URL.host)) return NO;
    _valid = NO;
    _response = nil;
    _finished = dispatch_semaphore_create(0);
    _body = [NSMutableData data];
    NSURLSessionConfiguration *options = JRCAccountOptions();
    options.timeoutIntervalForResource = 5;
    NSURLSession *session = [NSURLSession sessionWithConfiguration:options delegate:self delegateQueue:nil];
    [[session dataTaskWithRequest:request] resume];
    long result = dispatch_semaphore_wait(_finished, dispatch_time(DISPATCH_TIME_NOW, 6*NSEC_PER_SEC));
    [session invalidateAndCancel];
    return result == 0 && _valid;
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task
        willPerformHTTPRedirection:(NSHTTPURLResponse *)response newRequest:(NSURLRequest *)request
        completionHandler:(void (^)(NSURLRequest *))completion {
    completion(nil);
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didReceiveChallenge:(NSURLAuthenticationChallenge *)challenge
        completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential *))completion {
    completion(NSURLSessionAuthChallengeCancelAuthenticationChallenge, nil);
}

- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveData:(NSData *)data {
    if (data.length > JRCMaxBody - _body.length) {
        _body = nil;
        [task cancel];
    } else [_body appendData:data];
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error {
    if (!error && _body && [task.response isKindOfClass:NSHTTPURLResponse.class]) {
        _response = (NSHTTPURLResponse *)task.response;
        _valid = YES;
    }
    dispatch_semaphore_signal(_finished);
}
@end

// Immutable credentials are shared with workers. The controller owns all
// device state on the main queue and only sends snapshots to the workers.
@interface JRCAccount : NSObject
@property(nonatomic, copy, readonly) NSString *name;
@property(nonatomic, copy, readonly) NSString *slot;
@property(nonatomic, copy, readonly) NSString *deviceID;
@property(nonatomic, copy, readonly) NSString *fingerprint;
@property(nonatomic, copy, readonly) NSData *key;
@property(nonatomic, copy, readonly) NSData *publicCertificate;
@property(nonatomic, readonly) NSCache *fileChallenges;
@property(nonatomic, readonly) NSCache *fileProofs;
@property(atomic, copy) NSString *fileInbox; // opaque route, nil when not receiving
@property(atomic, copy) NSDictionary *fileShare; // one ephemeral address + nonce, never a path
- (instancetype)initWithName:(NSString *)name key:(NSData *)key certificate:(NSData *)certificate;
- (NSDictionary *)discover:(NSString *)address devices:(NSArray *)rows verifiedAt:(NSDate *)stamp
                 previous:(NSDictionary *)peer certificate:(NSData *)certificate manual:(BOOL)manual
                    error:(NSString **)message;
- (NSDictionary *)exchange:(NSString *)address devices:(NSArray *)devices pin:(NSString *)pin error:(NSString **)message;
- (NSDictionary *)exchange:(NSString *)address devices:(NSArray *)devices pin:(NSString *)pin
                 receiving:(BOOL)receiving error:(NSString **)message;
@end

@implementation JRCAccount
- (instancetype)initWithName:(NSString *)name key:(NSData *)key certificate:(NSData *)certificate {
    if (!(self = [super init])) return nil;
    if (![name isKindOfClass:NSString.class] || !name.length || ![key isKindOfClass:NSData.class] ||
        key.length != 32 || !certificate.length) return nil;
    if (![JRCNormalize(name) isEqual:name]) return nil;
    _name = [name copy];
    _key = [key copy];
    _slot = [@"devices-" stringByAppendingString:JRCSign(_key, @"local-account-scope-v1", @"")];
    _publicCertificate = [certificate copy];
    _fingerprint = JRCDigest(certificate);
    _fileChallenges = [NSCache new];
    _fileProofs = [NSCache new];
    _fileChallenges.countLimit = 96;
    _fileProofs.countLimit = 16;
    // Stable across restarts, different for each account on the same iPad.
    NSString *identity = JRCSign(_key, @"ipad-device-v1", _fingerprint);
    _deviceID = [NSString stringWithFormat:@"%@-%@-%@-%@-%@", [identity substringToIndex:8],
                 [identity substringWithRange:NSMakeRange(8, 4)], [identity substringWithRange:NSMakeRange(12, 4)],
                 [identity substringWithRange:NSMakeRange(16, 4)], [identity substringWithRange:NSMakeRange(20, 12)]];
    return self;
}

// The first probe discloses no device records. A signed hello authenticates
// the account; only a recent direct sync permits relaying other devices.
// A legacy host can still be added explicitly, or recognized by its pin.
- (NSDictionary *)discover:(NSString *)address devices:(NSArray *)rows verifiedAt:(NSDate *)stamp
                 previous:(NSDictionary *)peer certificate:(NSData *)certificate manual:(BOOL)manual
                    error:(NSString **)message {
    if (!JRCSource(address)) {
        *message = @"请连接 Tailscale，并输入另一台设备的 Tailscale IPv4。";
        return nil;
    }
    BOOL pinned = certificate.length && [peer[@"address"] isEqual:address] && JRCHasHost(peer) &&
        [JRCDigest(certificate) isEqual:peer[@"certificate"]];
    NSTimeInterval age = -stamp.timeIntervalSinceNow;
    BOOL recent = stamp && age >= 0 && age < 18 && [peer[@"address"] isEqual:address];
    if (!recent) {
        JRCAccountReply *probe = [JRCAccountReply new];
        NSDictionary *verified = [self signedExchange:address action:@"hello"
            body:[@"{}" dataUsingEncoding:NSUTF8StringEncoding] channel:probe timeout:4 error:message];
        if (!verified) {
            NSInteger status = probe.response.statusCode;
            if (status != 403 && status != 404 && status != 405) return nil;
            if (!manual) {
                if (!pinned) return nil;
                JRDesktopClient *client = [[JRDesktopClient alloc] initWithAddress:address
                    httpsPort:[peer[@"port"] intValue] - 5 serverCert:certificate];
                BOOL trusted = [client confirmPairing];
                [client close];
                if (!trusted) return nil;
            }
            *message = nil;
        }
    }
    return [self exchange:address devices:recent ? rows : @[] pin:nil receiving:pinned error:message];
}

- (NSDictionary *)exchange:(NSString *)address devices:(NSArray *)devices pin:(NSString *)pin error:(NSString **)message {
    return [self exchange:address devices:devices pin:pin receiving:NO error:message];
}

// Only a foreground, previously pinned peer gets a pull-only capability.
// Keep host/files false: this device has no server and accepts no connections.
- (NSDictionary *)exchange:(NSString *)address devices:(NSArray *)devices pin:(NSString *)pin
                 receiving:(BOOL)receiving error:(NSString **)message {
    NSString *source = JRCSource(address);
    if (!source) {
        *message = @"请连接 Tailscale，并输入另一台设备的 Tailscale IPv4。";
        return nil;
    }
    // The v1 device schema requires a port even for viewer-only devices.
    NSDictionary *me = @{@"id": _deviceID, @"name": @"iPad", @"address": source, @"port": @47989,
                         @"certificate": _fingerprint, @"host": @NO, @"files": @NO, @"seen": @(JRCNow()), @"revision": @0, @"removed": @NO};
    NSString *action = pin ? @"pair" : @"sync";
    NSString *route = receiving ? self.fileInbox : nil;
    NSDictionary *payload = pin ? @{@"self": me, @"certificate": _fingerprint, @"pin": pin}
                                : route ? @{@"self": me, @"devices": devices, @"tabletFiles": @1, @"fileInbox": route}
                                : @{@"self": me, @"devices": devices};
    NSDictionary *share = self.fileShare;
    if (!pin && route && [share[@"address"] isEqual:address] && [share[@"inbox"] isEqual:route]) {
        NSMutableDictionary *announcement = [payload mutableCopy];
        announcement[@"tabletShare"] = share[@"token"];
        payload = announcement;
    }
    NSData *body = [NSJSONSerialization dataWithJSONObject:payload options:0 error:NULL];
    if (!body || body.length > JRCMaxBody) {
        *message = @"设备列表过大，无法同步。";
        return nil;
    }
    return [self signedExchange:address action:action body:body channel:nil timeout:4 error:message];
}

// File messages use the same account proofs, signed clock correction and
// bounded replies. Only their body framing and response schema differ.
- (NSDictionary *)signedExchange:(NSString *)address action:(NSString *)action body:(NSData *)body
                         channel:(JRCAccountReply *)channel timeout:(NSTimeInterval)timeout
                           error:(NSString **)message {
    BOOL file = [action isEqual:@"file"], hello = [action isEqual:@"hello"];
    BOOL screen = [action isEqual:@"screen"];
    if (!JRCTailscale(address) || !(file || hello || screen || [action isEqual:@"sync"] || [action isEqual:@"pair"]) ||
        (hello && ![body isEqual:[@"{}" dataUsingEncoding:NSUTF8StringEncoding]]) ||
        !body.length || body.length > JRCMaxBody + (file ? 1024 * 1024 : 0)) {
        *message = @"请求内容或设备地址无效。";
        return nil;
    }
    NSString *accountID = JRCDigest([_name dataUsingEncoding:NSUTF8StringEncoding]);
    NSString *timestamp = [NSString stringWithFormat:@"%lld", JRCNow()];
    NSURL *url = [NSURL URLWithString:[NSString stringWithFormat:@"http://%@:17881/v1/%@", address, action]];
    for (int attempt = 0; attempt < 2; attempt++) {
        uint8_t random[24];
        if (SecRandomCopyBytes(kSecRandomDefault, sizeof(random), random) != errSecSuccess) {
            *message = @"无法生成安全随机数。";
            return nil;
        }
        NSString *nonce = [[NSData dataWithBytes:random length:sizeof(random)] base64EncodedStringWithOptions:0];
        nonce = [[nonce stringByReplacingOccurrencesOfString:@"+" withString:@"-"]
                 stringByReplacingOccurrencesOfString:@"/" withString:@"_"];
        NSString *proof = JRCProof(_key, @"peer-request-v1", address, action, nonce, timestamp, body);
        NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url cachePolicy:NSURLRequestReloadIgnoringLocalCacheData timeoutInterval:timeout];
        request.HTTPMethod = @"POST";
        request.HTTPBody = body;
        request.allHTTPHeaderFields = @{@"Content-Type": file ? @"application/octet-stream" : @"application/json",
                                        @"Cache-Control": @"no-store",
                                        @"X-JRC-Account": accountID, @"X-JRC-Time": timestamp,
                                        @"X-JRC-Nonce": nonce, @"X-JRC-Proof": proof};
        JRCAccountReply *reply = channel ?: [JRCAccountReply new];
        if (![reply send:request]) {
            *message = @"无法连接 Windows。请确认 giantsRemote 已上线，且两端 Tailscale 可互通。";
            return nil;
        }
        NSInteger status = reply.response.statusCode;
        NSString *signature = [reply.response valueForHTTPHeaderField:@"X-JRC-Proof"];
        if (status == 409) {
            NSString *clock = [reply.response valueForHTTPHeaderField:@"X-JRC-Time"];
            if (attempt || !JRCMatches(clock, @"\\A[0-9]{1,16}\\z") ||
                !JRCVerify(JRCProof(_key, @"peer-clock-v1", address, action, nonce, proof,
                                    [clock dataUsingEncoding:NSASCIIStringEncoding]), signature)) {
                *message = @"两端时间校验失败，请检查系统时间。";
                return nil;
            }
            timestamp = clock;
            continue;
        }
        if (status != 200) {
            *message = status == 403 && screen ? @"请确认电脑已支持超级屏请求，并先连接一次此电脑。" :
                       status == 403 && file ? @"电脑未授权传输，请检查配对和账号状态。" :
                       status == 403 ? @"验证失败，请确认两端账号和密码相同。" :
                       status == 404 || status == 405 ? @"请将两端 giantsRemote 更新到兼容版本。" :
                       @"Windows 设备暂时无法连接，请稍后重试。";
            return nil;
        }
        if (!JRCVerify(JRCProof(_key, @"peer-response-v1", address, action, nonce, proof, reply.body), signature)) {
            *message = @"对方设备的身份验证失败。";
            return nil;
        }
        id result = [NSJSONSerialization JSONObjectWithData:reply.body options:0 error:NULL];
        if (hello) {
            if ([result isKindOfClass:NSDictionary.class] && ![result count]) return result;
            *message = @"设备发现回执无效。";
            return nil;
        }
        if (screen) {
            if ([result isKindOfClass:NSDictionary.class] && [result[@"status"] isKindOfClass:NSString.class]) return result;
            *message = @"电脑返回的超级屏状态无效。";
            return nil;
        }
        if (file) {
            if ([result isKindOfClass:NSDictionary.class]) return result;
            *message = @"对方返回的文件传输信息无效。";
            return nil;
        }
        if (![result isKindOfClass:NSDictionary.class] || !JRCDevice(result[@"self"]) ||
            ![result[@"self"][@"address"] isEqual:address] || [result[@"self"][@"id"] isEqual:_deviceID] ||
            [result[@"self"][@"removed"] boolValue] || !JRCDeviceList(result[@"devices"] ?: @[])) {
            *message = @"对方返回的设备信息无效。";
            return nil;
        }
        // Pair and sync may each deliver a fresh challenge in the signed
        // envelope. It never becomes part of the persisted/gossiped row.
        NSString *challenge = result[@"fileChallenge"];
        if (JRCMatches(challenge, @"\\A[a-f0-9]{64}\\z"))
            [_fileChallenges setObject:challenge forKey:address];
        else [_fileChallenges removeObjectForKey:address];
        return result;
    }
    *message = @"设备时间校验失败。";
    return nil;
}
@end
