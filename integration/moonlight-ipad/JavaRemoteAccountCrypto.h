#pragma once
#import <Foundation/Foundation.h>
#import <Security/Security.h>
#import <CommonCrypto/CommonCrypto.h>

// The account name, derived credential and device list belong in the encrypted
// data field. Do not put them in searchable keychain attributes or defaults.
static inline NSMutableDictionary *JRCKeychainQuery(NSString *slot) {
    return [@{(__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
              (__bridge id)kSecAttrService: @"io.javaremote.ipad.v1",
              (__bridge id)kSecAttrAccount: slot} mutableCopy];
}

static inline NSData *JRCRead(NSString *slot) {
    NSMutableDictionary *query = JRCKeychainQuery(slot);
    query[(__bridge id)kSecReturnData] = @YES;
    CFTypeRef value = NULL;
    if (SecItemCopyMatching((__bridge CFDictionaryRef)query, &value) != errSecSuccess) return nil;
    return CFBridgingRelease(value);
}

static inline BOOL JRCWrite(NSString *slot, NSData *data) {
    NSMutableDictionary *query = JRCKeychainQuery(slot);
    if (!data) {
        OSStatus status = SecItemDelete((__bridge CFDictionaryRef)query);
        return status == errSecSuccess || status == errSecItemNotFound;
    }
    NSDictionary *values = @{(__bridge id)kSecValueData: data,
                             (__bridge id)kSecAttrAccessible: (__bridge id)kSecAttrAccessibleWhenUnlockedThisDeviceOnly};
    OSStatus status = SecItemUpdate((__bridge CFDictionaryRef)query, (__bridge CFDictionaryRef)values);
    if (status != errSecItemNotFound) return status == errSecSuccess;
    [query addEntriesFromDictionary:values];
    return SecItemAdd((__bridge CFDictionaryRef)query, NULL) == errSecSuccess;
}

static inline NSString *JRCHex(const uint8_t digest[CC_SHA256_DIGEST_LENGTH]) {
    static const char alphabet[] = "0123456789abcdef";
    char hex[CC_SHA256_DIGEST_LENGTH * 2];
    for (NSUInteger i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        hex[i*2] = alphabet[digest[i] >> 4];
        hex[i*2+1] = alphabet[digest[i] & 15];
    }
    return [[NSString alloc] initWithBytes:hex length:sizeof(hex) encoding:NSASCIIStringEncoding];
}

static inline NSString *JRCDigest(NSData *data) {
    if (!data) return nil;
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(data.bytes, (CC_LONG)data.length, digest);
    return JRCHex(digest);
}
