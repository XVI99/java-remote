#pragma once
#include "JavaRemoteDesktop.h"
#include "JavaRemoteClipboardWire.h"
#if !defined(JR_LAYOUT_TEST)
#import <os/proc.h>
#endif

typedef NS_ENUM(NSInteger, JRClipOutcome) {
    JRClipContinue, JRClipComplete, JRClipOmitted, JRClipChanged,
    JRClipInvalid, JRClipUnavailable, JRClipNoRoom, JRClipDenied
};

static inline BOOL JRClipRoom(uint64_t bytes) {
    if (bytes > NSIntegerMax) return NO;
#if !defined(JR_LAYOUT_TEST)
    // Keep space for an immutable representation and UIKit's pasteboard copy.
    // Never shorten a string or accept a prefix in response to memory pressure.
    uint64_t available = os_proc_available_memory();
    if (!available) available = NSProcessInfo.processInfo.physicalMemory / 4;
    if (bytes > available / 3) return NO;
#endif
    return YES;
}

static inline BOOL JRClipRevision(NSString *value) {
    uint64_t revision;
    return JRDesktopUInt64(value, &revision) && revision <= UINT32_MAX;
}

static inline BOOL JRClipGrant(NSDictionary *report) {
    uint64_t scope;
    return JRDesktopBoolean(report[@"sessionAccess"]) && [report[@"sessionAccess"] boolValue] &&
           JRDesktopUInt64(report[@"textScope"], &scope) && scope &&
           JRClipRevision(report[@"clipboardRevision"]);
}

static inline BOOL JRClipV2(NSDictionary *report) {
    return JRClipGrant(report) && [report[@"clipboardBundle"] isEqual:@2];
}

static inline BOOL JRClipAppend(NSMutableData *payload, uint8_t kind, NSData *data) {
    if (!data.length || data.length > NSIntegerMax - 9 ||
        payload.length > NSIntegerMax - 9 - data.length ||
        !JRClipRoom(payload.length + 9 + data.length)) return NO;
    uint8_t header[9] = {kind};
    JRClipPutLE(header + 1, data.length, 8);
    [payload appendBytes:header length:9];
    [payload appendData:data];
    return YES;
}

static inline NSData *JRClipWindowsText(NSString *text) {
    if (!text.length || !JRClipRoom((uint64_t)text.length * 2 + 2)) return nil;
    NSMutableData *body = [[text dataUsingEncoding:NSUTF16LittleEndianStringEncoding] mutableCopy];
    [body increaseLengthBy:2];
    return JRClipTextValid(body.bytes, body.length) ? body : nil;
}

// Byte offsets are relative to the start of the complete CF_HTML structure.
// Do not render HTML, load linked resources or export a local SourceURL.
static inline NSData *JRClipWindowsHTML(NSData *html) {
    if (!html.length || !JRClipRoom(html.length) || memchr(html.bytes, 0, html.length) ||
        ![[NSString alloc] initWithData:html encoding:NSUTF8StringEncoding]) return nil;
    NSData *begin = [@"<!--StartFragment-->" dataUsingEncoding:NSUTF8StringEncoding];
    NSData *end = [@"<!--EndFragment-->" dataUsingEncoding:NSUTF8StringEncoding];
    NSRange all = NSMakeRange(0, html.length);
    NSRange start = [html rangeOfData:begin options:0 range:all];
    NSRange finish = [html rangeOfData:end options:NSDataSearchBackwards range:all];
    BOOL wrap = start.location == NSNotFound || finish.location == NSNotFound || NSMaxRange(start) > finish.location;
    NSUInteger length = html.length + (wrap ? begin.length + end.length : 0);
    NSUInteger first = wrap ? begin.length : NSMaxRange(start);
    NSUInteger last = wrap ? begin.length + html.length : finish.location;
    NSString *format = @"Version:1.0\r\nStartHTML:%010lu\r\nEndHTML:%010lu\r\nStartFragment:%010lu\r\nEndFragment:%010lu\r\n";
    NSUInteger base = 0;
    NSString *header;
    do {
        header = [NSString stringWithFormat:format, (unsigned long)base, (unsigned long)(base + length),
                  (unsigned long)(base + first), (unsigned long)(base + last)];
        if (header.length == base) break;
        base = header.length;
    } while (YES);
    NSMutableData *wrapped = [[header dataUsingEncoding:NSUTF8StringEncoding] mutableCopy];
    if (wrap) [wrapped appendData:begin];
    [wrapped appendData:html];
    if (wrap) [wrapped appendData:end];
    [wrapped increaseLengthBy:1];
    JRClipPart view;
    return JRClipHTMLBody(wrapped.bytes, wrapped.length, &view) ? wrapped : nil;
}

// Pure request/acknowledgement state. At most one caller advances a transaction.
// A push only becomes visible on the host after its separately guarded commit.
@interface JRClipTransfer : NSObject
- (instancetype)initWithScope:(NSString *)scope revision:(NSString *)revision upload:(NSData *)data;
- (NSDictionary *)request;
- (JRClipOutcome)consume:(NSDictionary *)reply;
@property(nonatomic, readonly) NSString *scope;
@property(nonatomic, readonly) NSString *revision;
@property(nonatomic, readonly) NSData *received;
@end

@implementation JRClipTransfer {
    NSString *_identifier;
    NSData *_upload;
    NSMutableData *_download;
    NSUInteger _total, _offset;
    BOOL _waiting, _finished;
}

- (instancetype)initWithScope:(NSString *)scope revision:(NSString *)revision upload:(NSData *)data {
    uint64_t value;
    if (!JRDesktopUInt64(scope, &value) || !value || !JRClipRevision(revision) || (data && !data.length)) return nil;
    if ((self = [super init])) {
        _scope = [scope copy];
        _revision = [revision copy];
        _identifier = [NSUUID.UUID.UUIDString.lowercaseString stringByReplacingOccurrencesOfString:@"-" withString:@""];
        _upload = data;
        _total = data.length;
        if (!data) _download = [NSMutableData data];
    }
    return self;
}

- (NSData *)received { return _finished && _offset == _total ? _download : nil; }

- (NSDictionary *)request {
    if (_finished || _waiting) return nil;
    BOOL commit = _upload && _offset == _total;
    NSMutableDictionary *body = [@{@"scope":_scope, @"revision":_revision, @"id":_identifier,
        @"op":_upload ? (commit ? @"commit" : @"push") : @"pull", @"offset":@(_offset).stringValue} mutableCopy];
    if (_upload && !commit) {
        NSUInteger n = MIN((NSUInteger)JRClipChunk, _total - _offset);
        NSMutableData *hex = [NSMutableData dataWithLength:2*n];
        JRClipEncodeChunk((const uint8_t *)_upload.bytes + _offset, n, hex.mutableBytes);
        body[@"total"] = @(_total).stringValue;
        body[@"data"] = [[NSString alloc] initWithData:hex encoding:NSASCIIStringEncoding];
    }
    _waiting = YES;
    return body;
}

- (JRClipOutcome)consume:(NSDictionary *)reply {
    if (!_waiting || _finished) return JRClipInvalid;
    _waiting = NO;
    _finished = YES;
    if (!reply) return JRClipUnavailable;
    if (!JRDesktopBoolean(reply[@"ok"])) return JRClipInvalid;
    if (![reply[@"ok"] boolValue]) {
        if ([reply[@"reason"] isEqual:@"changed"]) return JRClipChanged;
        if ([reply[@"reason"] isEqual:@"invalid"]) return JRClipInvalid;
        return JRClipUnavailable;
    }
    if (_upload) {
        if (_offset == _total) {
            if (!JRClipRevision(reply[@"revision"]) || [reply[@"revision"] isEqual:_revision]) return JRClipInvalid;
            _revision = [reply[@"revision"] copy];
            return JRClipComplete;
        }
        NSUInteger next = _offset + MIN((NSUInteger)JRClipChunk, _total - _offset);
        if (![reply[@"offset"] isEqual:@(next).stringValue]) return JRClipInvalid;
        _offset = next;
    } else {
        if (reply[@"omitted"]) return !_offset && JRDesktopBoolean(reply[@"omitted"]) &&
            [reply[@"omitted"] boolValue] ? JRClipOmitted : JRClipInvalid;
        uint64_t total;
        NSString *encoded = reply[@"data"];
        if (!JRDesktopUInt64(reply[@"total"], &total) || total <= _offset ||
            (_offset && total != _total) || ![reply[@"offset"] isEqual:@(_offset).stringValue] ||
            ![reply[@"revision"] isEqual:_revision] || ![encoded isKindOfClass:NSString.class]) return JRClipInvalid;
        if ((!_offset && !JRClipRoom(total)) || !JRClipRoom(_offset + JRClipChunk)) return JRClipNoRoom;
        _total = (NSUInteger)total;
        NSUInteger n = MIN((NSUInteger)JRClipChunk, _total - _offset);
        if (encoded.length != n*2) return JRClipInvalid;
        NSData *hex = [encoded dataUsingEncoding:NSASCIIStringEncoding];
        [_download increaseLengthBy:n];
        if (!JRClipDecodeChunk(hex.bytes, hex.length, (uint8_t *)_download.mutableBytes + _offset,
                               _total - _offset)) return JRClipInvalid;
        _offset += n;
        if (_offset == _total) return JRClipComplete;
    }
    _finished = NO;
    return JRClipContinue;
}
@end
