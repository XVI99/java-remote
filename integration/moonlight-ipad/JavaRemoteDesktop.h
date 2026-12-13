#pragma once
#include "JavaRemoteLiveFormat.h"
#if defined(JR_LAYOUT_TEST)
#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#else
#import "HttpManager.h"
#import "Utils.h"
#import <Security/Security.h>
#import <UIKit/UIKit.h>

@interface JRDesktopClient : HttpManager <NSURLSessionTaskDelegate>
- (void)startReport;
- (void)requestFormat:(JRLiveSize)target host:(JRLiveReport)host autoKbps:(int)autoKbps completion:(void (^)(BOOL refused))completion;
- (NSArray *)initialScreens;
- (BOOL)confirmPairing;
- (BOOL)confirmIdleScreens:(NSArray *)screens;
- (NSDictionary *)latestReport;
- (void)readTextSince:(NSString *)previous scope:(NSString *)scope completion:(void (^)(NSString *, NSString *))completion;
- (void)close;
@end
#endif

// Keep identifiers as decimal strings over JSON, including values above 2^53.
static inline BOOL JRDesktopUInt64(id text, uint64_t *out) {
    if (![text isKindOfClass:NSString.class] || ![text length] || [text length] > 20 ||
        ([text length] > 1 && [text hasPrefix:@"0"])) return NO;
    uint64_t value = 0;
    for (NSUInteger i = 0; i < [text length]; i++) {
        unichar ch = [text characterAtIndex:i];
        if (ch < '0' || ch > '9') return NO;
        uint64_t digit = ch - '0';
        if (value > (UINT64_MAX - digit) / 10) return NO;
        value = value * 10 + digit;
    }
    *out = value;
    return YES;
}

static inline BOOL JRDesktopBoolean(id value) {
    return [value isKindOfClass:NSNumber.class] &&
           CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID();
}

static inline BOOL JRReadLiveFormat(NSDictionary *raw, JRLiveReport *out) {
    JRLiveReport info = {0};
    if (![raw isKindOfClass:NSDictionary.class] ||
        !JRDesktopUInt64(raw[@"epoch"], &info.epoch) || !info.epoch ||
        !JRDesktopUInt64(raw[@"serial"], &info.serial) ||
        !JRDesktopBoolean(raw[@"pending"]) || !JRDesktopBoolean(raw[@"rejected"])) return NO;
    for (NSString *key in @[@"width", @"height", @"fps"]) {
        NSNumber *value = raw[key];
        if (![value isKindOfClass:NSNumber.class] || value.doubleValue != value.intValue) return NO;
    }
    NSNumber *budget = raw[@"budgetKbps"];
    if (budget) {
        if (![budget isKindOfClass:NSNumber.class] || JRDesktopBoolean(budget) ||
            budget.doubleValue != budget.intValue || budget.intValue > 100000 ||
            (budget.intValue && budget.intValue < 2000)) return NO;
        info.budgetKbps = budget.intValue;
    }
    info.actual = (JRLiveSize){ [raw[@"width"] intValue], [raw[@"height"] intValue], [raw[@"fps"] intValue] };
    info.pending = [raw[@"pending"] boolValue];
    info.rejected = [raw[@"rejected"] boolValue];
    if (!JRLiveValid(info.actual) || (info.pending && info.rejected)) return NO;
    *out = info;
    return YES;
}

static inline NSDictionary *JRLiveBody(JRLiveSize target, JRLiveReport host, int autoKbps) {
    if (!JRLiveValid(target) || !host.epoch || host.serial == UINT64_MAX || host.pending ||
        (autoKbps && (autoKbps < 2000 || autoKbps > 100000))) return nil;
    NSMutableDictionary *body = [@{@"epoch": @(host.epoch).stringValue, @"serial": @(host.serial).stringValue,
             @"width": @(target.width), @"height": @(target.height), @"fps": @(target.fps)} mutableCopy];
    if (autoKbps && !JRLiveSame(target, host.actual)) body[@"autoKbps"] = @(autoKbps);
    return body;
}

// The same canvas rules as StreamPolicy::raster. Reject malformed or overlapping
// tiles before using peer coordinates for the viewport and absolute input.
static inline CGRect JRDisplayRect(NSDictionary *screen) {
    return CGRectMake([screen[@"x"] intValue], [screen[@"y"] intValue],
                      [screen[@"width"] intValue], [screen[@"height"] intValue]);
}

static inline CGRect JRCanvas(NSArray *screens) {
    if (![screens isKindOfClass:NSArray.class] || !screens.count || screens.count > 8) return CGRectNull;
    CGRect bounds = CGRectNull, tiles[8];
    NSUInteger used = 0;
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
        for (NSUInteger i = 0; i < used; i++) if (CGRectIntersectsRect(r, tiles[i])) return CGRectNull;
        tiles[used++] = r;
        [ids addObject:screen[@"id"]];
        bounds = CGRectUnion(bounds, r);
    }
    if (bounds.size.width > 8192 || bounds.size.height > 8192 ||
        bounds.size.width * bounds.size.height > 16777216) return CGRectNull;
    return bounds;
}

static inline CGSize JRRaster(NSArray *screens, CGSize requested) {
    CGRect canvas = JRCanvas(screens);
    // A virtual 4:3 desktop is a single tile too. Preserve its aspect
    // through launch, reconnect and live changes instead of padding to 16:9.
    if (CGRectIsNull(canvas)) return requested;
    CGFloat scale = 0;
    for (NSDictionary *screen in screens) {
        CGSize s = JRDisplayRect(screen).size;
        CGFloat fit = MIN(requested.width / MAX(s.width, s.height), requested.height / MIN(s.width, s.height));
        scale = MAX(scale, MIN(1., fit));
    }
    return CGSizeMake(2 * ceil(canvas.size.width * scale / 2), 2 * ceil(canvas.size.height * scale / 2));
}

// A key is not a credential or a device name. Only forward a canonical uint64
// from a complete, unambiguous layout delivered by the pinned HTTPS peer.
static inline NSString *JRDisplayKey(NSArray *screens, NSString *identifier) {
    if (CGRectIsNull(JRCanvas(screens)) || screens.count<2) return nil;
    NSMutableSet *keys = [NSMutableSet set];
    NSString *selected = nil;
    for (NSDictionary *tile in screens) {
        NSString *key = tile[@"screenKey"];
        uint64_t value;
        if (!JRDesktopUInt64(key, &value) || !value || [keys containsObject:key]) return nil;
        [keys addObject:key];
        if (identifier ? [tile[@"id"] isEqual:identifier] : !selected) selected = key;
    }
    return selected;
}

static inline CGSize JRStreamRaster(NSArray *screens, CGSize requested, NSString *key) {
    if (!key || CGRectIsNull(JRCanvas(screens))) return JRRaster(screens, requested);
    for (NSDictionary *tile in screens) {
        if (![tile[@"screenKey"] isEqual:key]) continue;
        CGSize size = JRDisplayRect(tile).size;
        CGFloat fit = MIN(1., MIN(requested.width/MAX(size.width,size.height),
                                  requested.height/MIN(size.width,size.height)));
        return CGSizeMake(2*ceil(size.width*fit/2), 2*ceil(size.height*fit/2));
    }
    return JRRaster(screens, requested);
}

// Live presets use exactly the same display key and coordinate system as launch.
// Never fall back to an all-screen raster if the selected display disappeared.
static inline JRLiveSize JRLiveRaster(NSArray *screens, NSString *identifier, NSString *key,
                                       int preset, int fps, BOOL h264) {
    if (CGRectIsNull(JRCanvas(screens)) ||
        (key.length && ![JRDisplayKey(screens, identifier) isEqual:key]) ||
        (preset != 720 && preset != 1080 && preset != 1440)) return (JRLiveSize){0};
    CGSize size = JRStreamRaster(screens, CGSizeMake(preset * 16 / 9, preset), key);
    if (h264 && MAX(size.width, size.height) > 4096) {
        CGFloat scale = 4096.0 / MAX(size.width, size.height);
        size = CGSizeMake(2 * floor(size.width * scale / 2), 2 * floor(size.height * scale / 2));
    }
    return (JRLiveSize){(int)size.width, (int)size.height, fps};
}

// Recovery is limited to a fresh authenticated idle host with the exact
// previous layout. A new capture grant or changed monitor needs user input.
static inline BOOL JRIdleDesktop(NSDictionary *report, NSArray *screens) {
    NSDictionary *privacy = report[@"privacy"];
    return [report[@"protocol"] isEqual:@1] && JRDesktopBoolean(report[@"sessionAccess"]) &&
           [report[@"sessionAccess"] boolValue] && JRDesktopBoolean(report[@"sessionIdle"]) &&
           [report[@"sessionIdle"] boolValue] && [report[@"textScope"] isEqual:@"0"] &&
           !report[@"liveFormat"] && !CGRectIsNull(JRCanvas(screens)) && [report[@"displays"] isEqual:screens] &&
           [privacy isKindOfClass:NSDictionary.class] && JRDesktopBoolean(privacy[@"authorized"]) &&
           ![privacy[@"authorized"] boolValue] && ([privacy[@"phase"] isEqual:@"off"] ||
           [privacy[@"phase"] isEqual:@"unknown"] || [privacy[@"phase"] isEqual:@"failed"]);
}
