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
        second[@"x"] = @(-1);
        assert(CGRectIsNull(JRCanvas(screens)));
        puts("PASS iPad display selection, portrait, legacy streams and invalid selectors");
    }
}
