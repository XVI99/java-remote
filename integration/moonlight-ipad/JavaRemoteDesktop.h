#pragma once
#import "HttpManager.h"
#import "Utils.h"
#import <Security/Security.h>
#import <UIKit/UIKit.h>

@interface JRDesktopClient : HttpManager <NSURLSessionTaskDelegate>
- (void)startReport;
- (NSArray *)initialScreens;
- (NSDictionary *)latestReport;
- (void)readTextSince:(NSString *)previous scope:(NSString *)scope completion:(void (^)(NSString *, NSString *))completion;
- (void)close;
@end

// The same canvas rules as StreamPolicy::raster. Reject malformed or overlapping
// tiles before using peer coordinates for the viewport and absolute input.
static inline CGRect JRDisplayRect(NSDictionary *screen) {
    return CGRectMake([screen[@"x"] intValue], [screen[@"y"] intValue],
                      [screen[@"width"] intValue], [screen[@"height"] intValue]);
}

static inline CGRect JRCanvas(NSArray *screens) {
    if (![screens isKindOfClass:NSArray.class] || !screens.count || screens.count > 8) return CGRectNull;
    CGRect bounds = CGRectNull, tiles[8];
    NSMutableSet *ids = [NSMutableSet set];
    for (NSDictionary *screen in screens) {
        if (![screen isKindOfClass:NSDictionary.class] ||
            ![screen[@"id"] isKindOfClass:NSString.class] || ![screen[@"id"] length] ||
            ![screen[@"name"] isKindOfClass:NSString.class] || [ids containsObject:screen[@"id"]]) return CGRectNull;
        for (NSString *key in @[@"x", @"y", @"width", @"height"]) {
            NSNumber *value = screen[key];
            if (![value isKindOfClass:NSNumber.class] || value.doubleValue != value.intValue) return CGRectNull;
        }
        CGRect r = JRDisplayRect(screen);
        if (r.origin.x < -32768 || r.origin.y < -32768 || r.origin.x > 32767 || r.origin.y > 32767 ||
            r.size.width < 1 || r.size.height < 1 || r.size.width > 8192 || r.size.height > 8192) return CGRectNull;
        for (NSUInteger i = 0; i < ids.count; i++) if (CGRectIntersectsRect(r, tiles[i])) return CGRectNull;
        tiles[ids.count] = r;
        [ids addObject:screen[@"id"]];
        bounds = CGRectUnion(bounds, r);
    }
    if (bounds.size.width > 8192 || bounds.size.height > 8192 ||
        bounds.size.width * bounds.size.height > 16777216) return CGRectNull;
    return bounds;
}

static inline CGSize JRRaster(NSArray *screens, CGSize requested) {
    CGRect canvas = JRCanvas(screens);
    if (CGRectIsNull(canvas) || screens.count < 2) return requested;
    CGFloat scale = 0;
    for (NSDictionary *screen in screens) {
        CGSize s = JRDisplayRect(screen).size;
        CGFloat fit = MIN(requested.width / MAX(s.width, s.height), requested.height / MIN(s.width, s.height));
        scale = MAX(scale, MIN(1., fit));
    }
    return CGSizeMake(2 * ceil(canvas.size.width * scale / 2), 2 * ceil(canvas.size.height * scale / 2));
}
