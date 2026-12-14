#pragma once
#include "JavaRemoteClipboard.h"
#import <UIKit/UIKit.h>

static NSString *const JRClipOrigin = @"io.giantsremote.clipboard-v2.origin";

// Load only known data representations. Do not ask an item provider to open a
// file, instantiate an arbitrary object, or convert active HTML to plain text.
static inline NSArray<NSString *> *JRClipTypes(NSArray<NSString *> *offered, BOOL automatic) {
    for (NSString *type in offered) {
        if ((automatic && [type isEqual:JRClipOrigin]) || [type isEqual:@"public.file-url"] ||
            [type isEqual:@"org.nspasteboard.ConcealedType"] || [type isEqual:@"org.nspasteboard.TransientType"] ||
            [type hasPrefix:@"com.apple.filepromise"] || [type hasPrefix:@"com.apple.pasteboard.promised-file"]) return @[];
    }
    NSMutableArray *types = [NSMutableArray array];
    for (NSArray *choices in @[
        @[@"public.html"], @[@"public.rtf"],
        @[@"public.utf8-plain-text", @"public.utf16-plain-text", @"public.utf16-external-plain-text",
          @"public.plain-text", @"public.text"],
        @[@"public.png", @"public.jpeg", @"public.heic", @"public.heif", @"public.tiff", @"public.image"]
    ]) {
        for (NSString *type in choices) {
            if (![offered containsObject:type]) continue;
            [types addObject:type];
            break;
        }
    }
    return types;
}

static inline NSData *JRClipPNGFromBitmap(JRClipPart part, BOOL v5) {
    JRClipBitmap bitmap;
    if (!JRClipReadBitmap(part.bytes, part.size, v5, &bitmap)) return nil;
    uint64_t bytes = (uint64_t)bitmap.width * bitmap.height * 4;
    if (!JRClipRoom(bytes)) return nil;
    NSMutableData *pixels = [NSMutableData dataWithLength:(NSUInteger)bytes];
    if (!JRClipPixels(&bitmap, pixels.mutableBytes, pixels.length)) return nil;
    CGDataProviderRef source = CGDataProviderCreateWithCFData((__bridge CFDataRef)pixels);
    CGColorSpaceRef color = CGColorSpaceCreateDeviceRGB();
    CGImageRef image = source && color ? CGImageCreate(bitmap.width, bitmap.height, 8, 32, bitmap.width * 4,
        color, kCGBitmapByteOrder32Big | kCGImageAlphaLast, source, NULL, false, kCGRenderingIntentDefault) : NULL;
    NSData *png = image ? UIImagePNGRepresentation([UIImage imageWithCGImage:image]) : nil;
    if (image) CGImageRelease(image);
    if (source) CGDataProviderRelease(source);
    if (color) CGColorSpaceRelease(color);
    return png;
}

// Native DIBV5 lets Win32 programs that do not understand the PNG format paste
// iPad images too. Use top-down rows and no profiles, paths or allocator padding.
static inline NSData *JRClipWindowsBitmap(CGImageRef image) {
    if (!image) return nil;
    size_t w = CGImageGetWidth(image), h = CGImageGetHeight(image);
    if (!w || !h || w > 134217728 / h || !JRClipRoom(124 + w*h*4)) return nil;
    NSMutableData *data = [NSMutableData dataWithLength:124 + w*h*4];
    uint8_t *p = data.mutableBytes;
    JRClipPutLE(p, 124, 4);
    JRClipPutLE(p + 4, w, 4);
    JRClipPutLE(p + 8, 0u - (uint32_t)h, 4);
    JRClipPutLE(p + 12, 1, 2);
    JRClipPutLE(p + 14, 32, 2);
    JRClipPutLE(p + 16, 3, 4);
    JRClipPutLE(p + 20, w*h*4, 4);
    p[42] = p[45] = p[48] = p[55] = 255;
    JRClipPutLE(p + 56, 0x73524742, 4);
    CGColorSpaceRef color = CGColorSpaceCreateDeviceRGB();
    CGContextRef bitmap = color ? CGBitmapContextCreate(p + 124, w, h, 8, w * 4, color,
        kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst) : NULL;
    if (color) CGColorSpaceRelease(color);
    if (!bitmap) return nil;
    CGContextDrawImage(bitmap, CGRectMake(0, 0, w, h), image);
    CGContextRelease(bitmap);
    // CF_DIBV5 expects straight alpha, unlike the drawing context.
    for (size_t i = 124; i < data.length; i += 4) {
        unsigned alpha = p[i+3];
        if (!alpha || alpha == 255) continue;
        for (unsigned c = 0; c < 3; c++)
            p[i+c] = (uint8_t)MIN(255u, (p[i+c] * 255u + alpha/2) / alpha);
    }
    return data;
}

static inline BOOL JRClipAddPicture(NSMutableData *payload, NSString *type, NSData *data) {
    BOOL original = [type isEqual:@"public.png"];
    if (original && !JRClipPNGValid(data.bytes, data.length)) return NO;
    UIImage *image = [UIImage imageWithData:data];
    if (!image.CGImage) return NO;
    size_t w = CGImageGetWidth(image.CGImage), h = CGImageGetHeight(image.CGImage);
    if (!w || !h || w > 134217728 / h) return NO;
    if (!original && !JRClipRoom(w*h*4)) return NO;
    if (image.imageOrientation != UIImageOrientationUp && JRClipRoom(w*h*4)) {
        UIGraphicsImageRendererFormat *format = [UIGraphicsImageRendererFormat defaultFormat];
        format.scale = 1;
        UIGraphicsImageRenderer *render = [[UIGraphicsImageRenderer alloc] initWithSize:image.size format:format];
        UIImage *source = image;
        image = [render imageWithActions:^(UIGraphicsImageRendererContext *context) {
            [source drawInRect:(CGRect){CGPointZero, source.size}];
        }];
        original = NO;
    }
    NSData *png = original ? data : UIImagePNGRepresentation(image);
    if (!png || (!original && !JRClipPNGValid(png.bytes, png.length)) || !JRClipAppend(payload, JRClipPNG, png)) return NO;
    NSData *fallback = JRClipWindowsBitmap(image.CGImage);
    if (fallback) JRClipAppend(payload, JRClipDIB5, fallback);
    return YES;
}

static inline NSData *JRClipEncode(NSArray<NSString *> *types, NSDictionary<NSString *, NSData *> *values) {
    NSMutableData *payload = [NSMutableData data];
    for (NSString *type in types) {
        NSData *data = values[type];
        if (!data.length || !JRClipRoom(data.length)) return nil;
        if ([type isEqual:@"public.html"]) {
            if (!JRClipAppend(payload, JRClipHTML, JRClipWindowsHTML(data))) return nil;
        } else if ([type isEqual:@"public.rtf"]) {
            NSMutableData *rtf = [data mutableCopy];
            if (((const uint8_t *)data.bytes)[data.length - 1]) [rtf increaseLengthBy:1];
            if (!JRClipRTFValid(rtf.bytes, rtf.length) || !JRClipAppend(payload, JRClipRTF, rtf)) return nil;
        } else if ([type hasSuffix:@"text"]) {
            NSStringEncoding encoding = NSUTF8StringEncoding;
            if ([type isEqual:@"public.utf16-plain-text"]) encoding = NSUTF16LittleEndianStringEncoding;
            if ([type isEqual:@"public.utf16-external-plain-text"]) encoding = NSUTF16StringEncoding;
            NSString *text = [[NSString alloc] initWithData:data encoding:encoding];
            if (!JRClipAppend(payload, JRClipText, JRClipWindowsText(text))) return nil;
        } else if (!JRClipAddPicture(payload, type, data)) return nil;
    }
    return payload.length ? payload : nil;
}

static inline NSDictionary *JRClipDecode(NSData *payload) {
    JRClipPart parts[JRClipKinds];
    if (!JRClipRoom(payload.length) || !JRClipUnpack(payload.bytes, payload.length, parts)) return nil;
    NSMutableDictionary *item = [NSMutableDictionary dictionary];
    JRClipPart text = parts[JRClipText], html = parts[JRClipHTML], rich = parts[JRClipRTF];
    if (text.size) {
        NSString *plain = [[NSString alloc] initWithBytes:text.bytes length:text.size-2 encoding:NSUTF16LittleEndianStringEncoding];
        if (!plain) return nil;
        item[@"public.utf8-plain-text"] = plain;
    }
    if (html.size) {
        NSData *body = [NSData dataWithBytes:html.bytes length:html.size];
        if (![[NSString alloc] initWithData:body encoding:NSUTF8StringEncoding]) return nil;
        item[@"public.html"] = body;
    }
    if (rich.size) item[@"public.rtf"] = [NSData dataWithBytes:rich.bytes length:rich.size-1];
    if (parts[JRClipPNG].size) {
        item[@"public.png"] = [NSData dataWithBytes:parts[JRClipPNG].bytes length:parts[JRClipPNG].size];
    } else if (parts[JRClipDIB5].size || parts[JRClipDIB].size) {
        BOOL v5 = parts[JRClipDIB5].size != 0;
        NSData *png = JRClipPNGFromBitmap(parts[v5 ? JRClipDIB5 : JRClipDIB], v5);
        if (!png) return nil;
        item[@"public.png"] = png;
    }
    if (!item.count) return nil;
    item[JRClipOrigin] = [NSData dataWithBytes:"\1" length:1];
    return item;
}
