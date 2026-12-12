#pragma once
#import <Foundation/Foundation.h>
#include "JavaRemoteFileFlow.h"

static inline BOOL JRFileNumber(id value, uint64_t maximum) {
    return [value isKindOfClass:NSNumber.class] &&
        CFGetTypeID((__bridge CFTypeRef)value) != CFBooleanGetTypeID() &&
        !CFNumberIsFloatType((__bridge CFNumberRef)value) && [value longLongValue] >= 0 &&
        [value unsignedLongLongValue] <= maximum;
}

static inline BOOL JRFileToken(id value) {
    return [value isKindOfClass:NSString.class] && [value length] == 36 &&
        [[[[NSUUID alloc] initWithUUIDString:value] UUIDString].lowercaseString isEqual:value];
}

// Inspect only a fresh direct sync response. Neither the token nor the
// advertised capability belongs in device gossip, preferences or logs.
static inline NSString *JRFileInbox(NSDictionary *direct, NSDictionary *peer) {
    NSDictionary *host = direct[@"self"];
    if (![host isKindOfClass:NSDictionary.class] || !JRFileNumber(direct[@"tabletFiles"], 1) ||
        ![direct[@"tabletFiles"] boolValue] || ![host[@"files"] isEqual:@YES] ||
        ![host[@"host"] isEqual:@YES] || [host[@"removed"] boolValue]) return nil;
    for (NSString *field in @[@"id", @"address", @"port", @"certificate", @"name"])
        if (![peer[field] isEqual:host[field]]) return nil;
    id inbox = direct[@"fileInbox"];
    return [inbox isEqual:@"default"] || [inbox isEqual:@"unavailable"] || JRFileToken(inbox) ? inbox : nil;
}

static inline BOOL JRFileCanRoute(NSString *inbox, NSString *chosen) {
    if (![inbox isEqual:@"default"] && ![inbox isEqual:@"unavailable"] && !JRFileToken(inbox)) return NO;
    return [chosen isEqual:@"default"] || (JRFileToken(inbox) && [chosen isEqual:inbox]);
}

static inline BOOL JRFileSafeName(NSString *name) {
    if (![name isKindOfClass:NSString.class] || !name.length || name.length > 255 || [name hasSuffix:@"."] || [name hasSuffix:@" "] ||
        [name rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound ||
        [name rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:@"<>:\"/\\|?*"]].location != NSNotFound)
        return NO;
    NSString *reserved = @"\\A(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[0-9¹²³]|LPT[0-9¹²³]) *(?:\\.|\\z)";
    return [name rangeOfString:reserved options:NSCaseInsensitiveSearch | NSRegularExpressionSearch].location == NSNotFound;
}

static inline NSDictionary *JRFileHeader(NSDictionary *base, JRFileFlow flow, NSString *sha) {
    NSMutableDictionary *header = [base mutableCopy];
    header[@"index"] = flow.step == JRFilePublish ? @1 : @0;
    switch (flow.step) {
        case JRFileStart:
            header[@"op"] = @"start";
            header[@"count"] = @1;
            header[@"copy"] = @"";
            [header removeObjectForKey:@"modified"];
            return header;
        case JRFileBegin:
            header[@"op"] = @"begin";
            header[@"dir"] = @NO;
            header[@"path"] = base[@"name"];
            header[@"size"] = base[@"total"];
            break;
        case JRFileData:
            header[@"op"] = @"data";
            header[@"offset"] = @(flow.sent);
            break;
        case JRFileFinish:
            if (sha.length != 64) return nil;
            header[@"op"] = @"finish";
            header[@"sha"] = sha;
            break;
        case JRFilePublish: header[@"op"] = @"publish"; header[@"group"] = @1; break;
        default: return nil;
    }
    if (flow.step != JRFileBegin) [header removeObjectForKey:@"modified"];
    [header removeObjectsForKeys:@[@"key", @"name", @"total", @"inbox", @"destination", @"share"]];
    return header;
}

static inline NSDictionary *JRFileCancelHeader(NSDictionary *base) {
    return @{@"op":@"cancel", @"id":base[@"id"], @"attempt":base[@"attempt"],
             @"sender":base[@"sender"], @"target":base[@"target"], @"source":base[@"source"]};
}

static inline NSData *JRFileBody(NSDictionary *header, NSData *bytes) {
    BOOL data = [header[@"op"] isEqual:@"data"];
    if (!header || data != (bytes.length > 0) || bytes.length > 1024 * 1024) return nil;
    NSData *line = [NSJSONSerialization dataWithJSONObject:header options:0 error:NULL];
    if (!line.length || line.length >= 65536) return nil;
    NSMutableData *body = [line mutableCopy];
    [body appendBytes:"\n" length:1];
    if (bytes.length) [body appendData:bytes];
    return body;
}

// The caller verifies the response signature before invoking this parser.
static inline BOOL JRFileAccept(JRFileFlow *flow, NSDictionary *reply, NSString *route,
                                NSUInteger bytes, double sentAt, double now) {
    NSString *status = reply[@"status"];
    if (flow->step == JRFilePublish && [status isEqual:@"completed"])
        return JRFileAdvance(flow, bytes, 0, 0, sentAt, now);
    if (![status isEqual:@"ok"] || !JRFileNumber(reply[@"offset"], 0) ||
        !JRFileNumber(reply[@"limit"], 1536 * 1024) ||
        (flow->step == JRFileStart && ![reply[@"inbox"] isEqual:route])) return NO;
    return JRFileAdvance(flow, bytes, 0, [reply[@"limit"] unsignedIntValue], sentAt, now);
}

static inline BOOL JRFileReceiveName(NSString *name) {
    return JRFileSafeName(name) && ![name hasPrefix:@"."] &&
        [name lengthOfBytesUsingEncoding:NSUTF8StringEncoding] <= 255;
}

static inline BOOL JRFileDigest(id sha) {
    return [sha isKindOfClass:NSString.class] && [sha length] == 64 &&
        [sha rangeOfString:@"\\A[a-f0-9]{64}\\z" options:NSRegularExpressionSearch].location == 0;
}

static inline BOOL JRFilePending(NSDictionary *reply, NSString *route, JRFilePullFlow *flow, double now) {
    if (![reply[@"status"] isEqual:@"ok"] || !JRFileToken(reply[@"id"]) || !JRFileToken(reply[@"attempt"]) ||
        !JRFileCanRoute(route, reply[@"inbox"]) || !JRFileReceiveName(reply[@"name"]) ||
        reply[@"path"] || reply[@"dir"] || !JRFileNumber(reply[@"total"], 9007199254740991ULL) ||
        !JRFileNumber(reply[@"limit"], 1536 * 1024) || !JRFileLimit([reply[@"limit"] unsignedIntValue])) return NO;
    *flow = (JRFilePullFlow){[reply[@"total"] unsignedLongLongValue], 0,
                             [reply[@"limit"] unsignedIntValue], now, false};
    return YES;
}

// Keep the response within the existing signed 64 KiB cap. Strict standard
// Base64 prevents truncated or ambiguously padded data from reaching disk.
static inline NSData *JRFilePullChunk(NSDictionary *reply, JRFilePullFlow *flow, double sentAt, double now) {
    NSString *encoded = reply[@"data"];
    id eof = reply[@"eof"];
    if (![reply[@"status"] isEqual:@"ok"] || !JRFileNumber(reply[@"offset"], flow->total) ||
        !JRFileNumber(reply[@"limit"], 1536 * 1024) || ![eof isKindOfClass:NSNumber.class] ||
        CFGetTypeID((__bridge CFTypeRef)eof) != CFBooleanGetTypeID() ||
        ([eof boolValue] ? !JRFileDigest(reply[@"sha"]) : (reply[@"sha"] && ![reply[@"sha"] isEqual:@""])) ||
        ![encoded isKindOfClass:NSString.class] || encoded.length > JRFilePullMaximum / 3 * 4) return nil;
    NSData *data = encoded.length ? [[NSData alloc] initWithBase64EncodedString:encoded options:0] : [NSData data];
    if (!data || ![[data base64EncodedStringWithOptions:0] isEqual:encoded] ||
        !JRFilePulled(flow, data.length, [reply[@"offset"] unsignedLongLongValue], [eof boolValue],
                      [reply[@"limit"] unsignedIntValue], sentAt, now)) return nil;
    return data;
}

static inline NSDictionary *JRFilePullRequest(NSDictionary *identity, NSString *op, NSDictionary *job,
                                             uint64_t offset, NSString *sha) {
    NSMutableDictionary *request = [@{@"sender":identity[@"sender"], @"source":identity[@"source"],
                                     @"target":identity[@"target"], @"op":op} mutableCopy];
    if ([op isEqual:@"pending"]) return request;
    if (!JRFileToken(job[@"id"]) || !JRFileToken(job[@"attempt"])) return nil;
    request[@"id"] = job[@"id"];
    request[@"attempt"] = job[@"attempt"];
    if ([op isEqual:@"pull"]) request[@"offset"] = @(offset);
    else if ([op isEqual:@"received"] && JRFileDigest(sha)) request[@"sha"] = sha;
    else if (![op isEqual:@"cancel"]) return nil;
    return request;
}

// Paths from the picker and the peer never share a namespace. The remote
// browser accepts drive-absolute Windows paths only, never UNC/device paths.
static inline BOOL JRFileWindowsPath(NSString *path) {
    if (![path isKindOfClass:NSString.class] || path.length < 3 || path.length > 4096 ||
        [path rangeOfString:@"\\A[A-Za-z]:\\\\" options:NSRegularExpressionSearch].location != 0) return NO;
    if (path.length == 3) return YES;
    NSArray *components = [[path substringFromIndex:3] componentsSeparatedByString:@"\\"];
    for (NSString *component in components) if (!JRFileSafeName(component)) return NO;
    return YES;
}

static inline NSString *JRFileWindowsParent(NSString *path) {
    if (path.length <= 3) return @"";
    NSUInteger end = [path rangeOfString:@"\\" options:NSBackwardsSearch].location;
    return end == NSNotFound ? nil : [path substringToIndex:MAX(3u, end)];
}

static inline BOOL JRFileWindowsPage(NSDictionary *page, NSString *path, NSUInteger offset) {
    id more = page[@"more"];
    NSArray *entries = page[@"entries"];
    if (![page[@"status"] isEqual:@"ok"] || ![page[@"path"] isEqual:path] ||
        (path.length && !JRFileWindowsPath(path)) || ![page[@"parent"] isEqual:JRFileWindowsParent(path)] ||
        !JRFileNumber(page[@"offset"], offset) || [page[@"offset"] unsignedLongLongValue] != offset ||
        ![more isKindOfClass:NSNumber.class] || CFGetTypeID((__bridge CFTypeRef)more) != CFBooleanGetTypeID() ||
        ![entries isKindOfClass:NSArray.class] || entries.count > 100 || (!entries.count && [more boolValue])) return NO;
    NSMutableSet *seen = [NSMutableSet set];
    for (NSDictionary *entry in entries) {
        if (![entry isKindOfClass:NSDictionary.class]) return NO;
        id directory = entry[@"directory"];
        NSString *item = entry[@"path"];
        NSString *name = entry[@"name"];
        if (![directory isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)directory) != CFBooleanGetTypeID() ||
            !JRFileNumber(entry[@"size"], [directory boolValue] ? 0 : 9007199254740991ULL) ||
            !JRFileWindowsPath(item) || ![JRFileWindowsParent(item) isEqual:path] ||
            [seen containsObject:item.lowercaseString]) return NO;
        [seen addObject:item.lowercaseString];
        if (!path.length) {
            if (![directory boolValue] || item.length != 3 || ![name isEqual:[item substringToIndex:2]]) return NO;
        } else if (![name isEqual:[item substringFromIndex:[item rangeOfString:@"\\" options:NSBackwardsSearch].location + 1]]) return NO;
    }
    return YES;
}

// Automatic folder sharing is stricter than an explicit local document
// selection. Keep hidden items, app databases and common secrets private.
static inline BOOL JRFileShareName(NSString *name) {
    if (!JRFileReceiveName(name) || [name hasPrefix:@"$"]) return NO;
    NSString *protectedName = @"\\A(?:credentials?|keychains?|secrets?|private keys?|wallets?|ssh|gnupg|"
        @"authorized_keys|known_hosts|login data|local state|web data|cookies|passwords\\.txt|"
        @"(?:client[_ -]?secret|credentials|logins|secrets|sunshine_state)\\.json|"
        @"(?:id_(?:rsa|dsa|ecdsa|ed25519)|private[_ -]?key|client[_ -]?secret)(?:[._ -].*)?|"
        @".*\\.(?:pem|pfx|p12|key|ppk|jks|keystore|kdbx?|dpapi|ovpn|rdp|gpg|asc|pkcs8|"
        @"mobileprovision|netrc|keychain-db|bookmark|sqlite(?:-wal|-shm)?))\\z";
    return [name rangeOfString:protectedName options:NSCaseInsensitiveSearch | NSRegularExpressionSearch].location == NSNotFound;
}

static inline BOOL JRFileVirtualPath(NSString *path) {
    if (![path isKindOfClass:NSString.class] || ![path hasPrefix:@"/"] || path.length > 4096) return NO;
    if (path.length == 1) return YES;
    NSArray *parts = [[path substringFromIndex:1] componentsSeparatedByString:@"/"];
    if (parts.count > 128) return NO;
    for (NSString *part in parts) if (!JRFileShareName(part)) return NO;
    return YES;
}

static inline NSString *JRFileVirtualParent(NSString *path) {
    return [path isEqual:@"/"] ? @"" : path.stringByDeletingLastPathComponent;
}

static inline BOOL JRFilePinnedDirectory(NSDictionary *job, NSString *token, NSString *inbox) {
    if (!job[@"share"] && !job[@"destination"]) return YES;
    return JRFileToken(token) && [job[@"share"] isEqual:token] && [job[@"inbox"] isEqual:inbox] &&
        ![inbox isEqual:@"unavailable"] && JRFileVirtualPath(job[@"destination"]);
}
