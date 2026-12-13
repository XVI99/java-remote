#define JR_LAYOUT_TEST 1
#import "../JavaRemoteDesktop.h"
#include <assert.h>
#include <stdio.h>
int main(void) {
    @autoreleasepool {
        NSString *a = @"18446744073709551615", *b = @"9007199254741011";
        NSDictionary *first = @{@"id":@"one",@"name":@"left",@"x":@(-2560),@"y":@0,
            @"width":@2560,@"height":@1440,@"screenKey":a};
        NSMutableDictionary *second = [@{@"id":@"two",@"name":@"right",@"x":@0,@"y":@0,
            @"width":@2560,@"height":@1440,@"screenKey":b} mutableCopy];
        NSArray *screens = @[first,second];
        CGSize size = CGSizeMake(2560,1440);
        NSArray *tablet = @[@{@"id":@"panel",@"name":@"Tablet",@"x":@0,@"y":@0,
                              @"width":@1920,@"height":@1440}];
        assert(!JRDisplayKey(tablet, nil));
        assert(CGSizeEqualToSize(JRStreamRaster(tablet,size,nil),CGSizeMake(1920,1440)));
        assert(JRLiveSame(JRLiveRaster(tablet,@"panel",nil,1080,60,YES),(JRLiveSize){1440,1080,60}));
        assert(JRLiveSame(JRLiveRaster(tablet,@"panel",nil,720,60,NO),(JRLiveSize){960,720,60}));
        assert(CGSizeEqualToSize(JRStreamRaster(@[first],size,nil),size));
        assert(CGSizeEqualToSize(JRStreamRaster(nil,size,nil),size));
        NSMutableDictionary *idle = [@{@"protocol":@1, @"sessionAccess":@YES, @"textScope":@"0",
            @"displays":screens, @"privacy":@{@"authorized":@NO,@"phase":@"unknown"}} mutableCopy];
        assert(!JRIdleDesktop(idle,screens));
        idle[@"sessionIdle"] = @1;
        assert(!JRIdleDesktop(idle,screens));
        idle[@"sessionIdle"] = @NO;
        assert(!JRIdleDesktop(idle,screens));
        idle[@"sessionIdle"] = @YES;
        assert(JRIdleDesktop(idle,screens));
        assert(!JRIdleDesktop(idle,@[first]));
        idle[@"liveFormat"] = @{};
        assert(!JRIdleDesktop(idle,screens));
        [idle removeObjectForKey:@"liveFormat"];
        idle[@"textScope"] = @"1";
        assert(!JRIdleDesktop(idle,screens));
        idle[@"textScope"] = @"0";
        idle[@"privacy"] = @{@"authorized":@YES,@"phase":@"on"};
        assert(!JRIdleDesktop(idle,screens));
        assert([JRDisplayKey(screens,nil) isEqual:a]);
        assert([JRDisplayKey(screens,@"two") isEqual:b]);
        assert(CGSizeEqualToSize(JRStreamRaster(screens,size,b),size));
        assert(CGSizeEqualToSize(JRStreamRaster(screens,size,nil),CGSizeMake(5120,1440)));
        assert(!JRDisplayKey(@[first],@"one"));
        assert(!JRDisplayKey(screens,@"absent"));
        for (NSString *value in @[a,@"-1",@"01",@"0",@"18446744073709551616",@"2&mode=1"]) {
            second[@"screenKey"] = value;
            assert(!JRDisplayKey(screens,nil));
        }
        [second removeObjectForKey:@"screenKey"];
        assert(!JRDisplayKey(screens,nil));
        second[@"screenKey"] = b;
        second[@"width"] = @1440; second[@"height"] = @2560;
        assert(CGSizeEqualToSize(JRStreamRaster(screens,size,b),CGSizeMake(1440,2560)));
        JRLiveSize portrait = JRLiveRaster(screens, @"two", b, 720, 60, NO);
        assert(JRLiveSame(portrait, (JRLiveSize){720,1280,60}));
        assert(!JRLiveValid(JRLiveRaster(screens, @"one", b, 720, 60, NO)));
        assert(!JRLiveValid(JRLiveRaster(screens, @"two", @"9", 720, 60, NO)));
        second[@"width"] = @2560; second[@"height"] = @1440;
        JRLiveSize legacy = JRLiveRaster(screens, @"two", nil, 1440, 90, YES);
        assert(JRLiveSame(legacy, (JRLiveSize){4096,1152,90}));
        assert(JRLiveSame(JRLiveRaster(screens, @"one", a, 1080, 60, YES), (JRLiveSize){1920,1080,60}));
        NSMutableDictionary *raw = [@{@"epoch":a, @"serial":b, @"width":@2560, @"height":@1440,
                                      @"fps":@60, @"pending":@NO, @"rejected":@NO} mutableCopy];
        JRLiveReport report;
        assert(JRReadLiveFormat(raw, &report));
        assert(report.epoch == UINT64_MAX && report.serial == 9007199254741011ULL);
        NSDictionary *body = JRLiveBody(portrait, report, 0);
        assert([body[@"serial"] isEqual:b] && [body[@"epoch"] isEqual:a]);
        assert([body[@"width"] isEqual:@720] && [body[@"height"] isEqual:@1280]);
        assert([body[@"fps"] isEqual:@60] && !body[@"autoKbps"] && !report.budgetKbps);
        assert([JRLiveBody(portrait,report,10000)[@"autoKbps"] isEqual:@10000]);
        assert(!JRLiveBody(report.actual,report,40000)[@"autoKbps"]);
        assert(!JRLiveBody(portrait,report,100001));
        raw[@"budgetKbps"] = @40000;
        assert(JRReadLiveFormat(raw,&report) && report.budgetKbps == 40000);
        raw[@"budgetKbps"] = @1;
        assert(!JRReadLiveFormat(raw,&report));
        [raw removeObjectForKey:@"budgetKbps"];
        for (NSString *key in raw.allKeys) {
            NSMutableDictionary *bad = [raw mutableCopy];
            [bad removeObjectForKey:key];
            assert(!JRReadLiveFormat(bad, &report));
        }
        for (id value in @[@1, @"-1", @"01", @"0", @"18446744073709551616", @"1/2", NSNull.null]) {
            raw[@"epoch"] = value;
            assert(!JRReadLiveFormat(raw, &report));
        }
        raw[@"epoch"] = a;
        raw[@"serial"] = @"0";
        assert(JRReadLiveFormat(raw, &report) && !report.serial);
        raw[@"pending"] = @0;
        assert(!JRReadLiveFormat(raw, &report));
        raw[@"pending"] = @YES;
        assert(JRReadLiveFormat(raw, &report) && !JRLiveBody(portrait, report, 0));
        raw[@"rejected"] = @YES;
        assert(!JRReadLiveFormat(raw, &report));
        raw[@"pending"] = @NO;
        raw[@"width"] = @1280.5;
        assert(!JRReadLiveFormat(raw, &report));
        puts("PASS iPad live raster, display ownership and strict format JSON");
        second[@"x"] = @(-1);
        assert(CGRectIsNull(JRCanvas(screens)));
        puts("PASS iPad display selection, portrait, legacy streams and invalid selectors");
    }
}
