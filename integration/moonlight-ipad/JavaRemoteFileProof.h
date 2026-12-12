#pragma once
#include "JavaRemoteFileProtocol.h"
#import <Security/Security.h>

// Sign only this domain-separated, strictly validated challenge, never
// arbitrary bytes supplied by the peer. The service also checks the normal
// account HMAC, endpoint and current paired client on every request.
static inline NSData *JRFileProofMessage(NSString *challenge) {
    if (!JRFileDigest(challenge)) return nil;
    return [[@"giantsRemote-file-access-v1\n" stringByAppendingString:challenge]
        dataUsingEncoding:NSUTF8StringEncoding];
}

static inline NSData *JRFileSign(SecKeyRef key, NSString *challenge) {
    NSData *message = JRFileProofMessage(challenge);
    SecKeyAlgorithm algorithm = kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA256;
    if (!message || !key || !SecKeyIsAlgorithmSupported(key, kSecKeyOperationTypeSign, algorithm)) return nil;
    return CFBridgingRelease(SecKeyCreateSignature(key, algorithm, (__bridge CFDataRef)message, NULL));
}

static inline BOOL JRFilePublicPEM(NSData *certificate) {
    if (!certificate.length || certificate.length > 9216) return NO;
    NSString *pem = [[NSString alloc] initWithData:certificate encoding:NSASCIIStringEncoding];
    NSString *pattern = @"\\A-----BEGIN CERTIFICATE-----\\r?\\n[A-Za-z0-9+/=\\r\\n]+"
                         @"-----END CERTIFICATE-----\\r?\\n?\\z";
    return pem && [pem rangeOfString:pattern options:NSRegularExpressionSearch].location == 0;
}

// A named destination, a directory page and a path-based pull are the
// only requests carrying this proof. Never copy it to data chunks or logs.
static inline NSDictionary *JRFileAuthorizedHeader(NSDictionary *header, NSDictionary *proof) {
    if (![header isKindOfClass:NSDictionary.class] || header[@"controlPem"] ||
        header[@"controlProof"] || header[@"controlClient"]) return nil;
    NSString *op = header[@"op"], *destination = header[@"destination"];
    if (![op isKindOfClass:NSString.class] || (destination && ![destination isKindOfClass:NSString.class]))
        return nil;
    if (![op isEqual:@"browse"] && !([op isEqual:@"pull"] && header[@"paths"]) &&
        !([op isEqual:@"start"] && destination.length)) return header;
    if (![proof isKindOfClass:NSDictionary.class]) return nil;
    NSString *publicPEM = proof[@"controlPem"], *signature = proof[@"controlProof"];
    if (![publicPEM isKindOfClass:NSString.class] || !publicPEM.length || publicPEM.length > 12288 ||
        ![signature isKindOfClass:NSString.class] || !signature.length || signature.length > 2048) return nil;
    NSMutableDictionary *signedHeader = [header mutableCopy];
    signedHeader[@"controlPem"] = publicPEM;
    signedHeader[@"controlProof"] = signature;
    return signedHeader;
}
