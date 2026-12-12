#define JR_LAYOUT_TEST 1
#import "../JavaRemoteClipboard.h"
#include <assert.h>
#include <stdio.h>

static JRClipTransfer *transaction(NSData *upload) {
    return [[JRClipTransfer alloc] initWithScope:@"18446744073709551615" revision:@"4294967294" upload:upload];
}

int main(void) {
    @autoreleasepool {
        NSDictionary *grant = @{@"sessionAccess":@YES, @"textScope":@"18446744073709551615",
                                @"clipboardRevision":@"4294967294", @"clipboardBundle":@2};
        assert(JRClipV2(grant));
        assert(!JRClipRevision(@"4294967296") && !JRClipRevision(@"001"));
        assert(![[JRClipTransfer alloc] initWithScope:@"0" revision:@"0" upload:nil]);
        NSString *plain = [@"文字🌏" stringByPaddingToLength:200000 withString:@"连续复制" startingAtIndex:0];
        NSData *html = [@"<strong>多字节</strong>" dataUsingEncoding:NSUTF8StringEncoding];
        NSMutableData *bundle = [NSMutableData data];
        assert(JRClipAppend(bundle, JRClipHTML, JRClipWindowsHTML(html)));
        assert(JRClipAppend(bundle, JRClipText, JRClipWindowsText(plain)));
        JRClipPart parts[JRClipKinds];
        assert(JRClipUnpack(bundle.bytes, bundle.length, parts));
        NSData *fragment = [NSData dataWithBytes:parts[JRClipHTML].bytes length:parts[JRClipHTML].size];
        assert([fragment rangeOfData:html options:0 range:NSMakeRange(0,fragment.length)].location != NSNotFound);
        NSString *text = [[NSString alloc] initWithBytes:parts[JRClipText].bytes
            length:parts[JRClipText].size-2 encoding:NSUTF16LittleEndianStringEncoding];
        assert([text isEqual:plain]);

        JRClipTransfer *sender = transaction(bundle);
        JRClipTransfer *receiver = transaction(nil);
        NSUInteger offset = 0;
        NSString *identifier = nil;
        while (offset < bundle.length) {
            NSDictionary *push = sender.request;
            NSDictionary *pull = receiver.request;
            assert([push[@"op"] isEqual:@"push"] && [pull[@"op"] isEqual:@"pull"]);
            assert([push[@"offset"] isEqual:pull[@"offset"]] && [pull[@"offset"] isEqual:@(offset).stringValue]);
            assert([push[@"scope"] isEqual:grant[@"textScope"]] && [push[@"revision"] isEqual:grant[@"clipboardRevision"]]);
            if (!identifier) identifier = push[@"id"];
            assert(identifier.length == 32 && [identifier isEqual:push[@"id"]]);
            assert([NSJSONSerialization dataWithJSONObject:push options:0 error:NULL].length <= JRClipChunk * 2 + 512);
            offset += [push[@"data"] length]/2;
            assert(([sender consume:@{@"ok":@YES, @"offset":@(offset).stringValue}] == JRClipContinue));
            NSDictionary *chunk = @{@"ok":@YES, @"offset":pull[@"offset"], @"total":push[@"total"],
                                    @"revision":pull[@"revision"], @"data":push[@"data"]};
            assert([receiver consume:chunk] == (offset == bundle.length ? JRClipComplete : JRClipContinue));
        }
        assert([receiver.received isEqual:bundle]);
        NSDictionary *commit = sender.request;
        assert([commit[@"op"] isEqual:@"commit"] && !commit[@"data"]);
        assert(([sender consume:@{@"ok":@YES, @"revision":@"4294967295"}] == JRClipComplete));
        assert(!sender.request && !receiver.request);
        for (NSDictionary *bad in @[
            @{@"ok":@YES, @"revision":@"4294967294", @"offset":@"0", @"total":@"01", @"data":@"00"},
            @{@"ok":@YES, @"revision":@"4294967294", @"offset":@"1", @"total":@"1", @"data":@"00"},
            @{@"ok":@YES, @"revision":@"4294967294", @"offset":@"0", @"total":@"1", @"data":@"GG"},
            @{@"ok":@YES, @"revision":@"4294967295", @"offset":@"0", @"total":@"1", @"data":@"00"},
            @{@"ok":@1, @"omitted":@YES}]) {
            JRClipTransfer *broken = transaction(nil);
            assert(broken.request && [broken consume:bad] == JRClipInvalid && !broken.request);
        }
        JRClipTransfer *protected = transaction(nil);
        assert((protected.request && [protected consume:@{@"ok":@YES, @"omitted":@YES}] == JRClipOmitted));
        JRClipTransfer *changed = transaction(bundle);
        assert((changed.request && [changed consume:@{@"ok":@NO, @"reason":@"changed"}] == JRClipChanged));
        puts("PASS iPad clipboard v2 framing, revision, Unicode, commit and malformed replies");
    }
}
