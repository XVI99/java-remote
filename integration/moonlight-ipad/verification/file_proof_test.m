#import "../JavaRemoteFileProof.h"
#include <assert.h>
#include <stdio.h>

int main(void) {
    @autoreleasepool {
        // No keychain entry or application credentials are needed by this test.
        NSDictionary *attrs = @{
            (__bridge id)kSecAttrKeyType: (__bridge id)kSecAttrKeyTypeRSA,
            (__bridge id)kSecAttrKeySizeInBits: @2048,
            (__bridge id)kSecPrivateKeyAttrs: @{(__bridge id)kSecAttrIsPermanent: @NO},
        };
        SecKeyRef key = SecKeyCreateRandomKey((__bridge CFDictionaryRef)attrs, NULL);
        assert(key);
        SecKeyRef publicKey = SecKeyCopyPublicKey(key);
        assert(publicKey);
        NSString *challenge = @"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        NSString *changed = @"1123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        NSData *message = [[NSString stringWithFormat:@"giantsRemote-file-access-v1\n%@", challenge]
            dataUsingEncoding:NSUTF8StringEncoding];
        NSData *signature = JRFileSign(key, challenge);
        assert(signature.length == 256);
        SecKeyAlgorithm algorithm = kSecKeyAlgorithmRSASignatureMessagePKCS1v15SHA256;
        assert(SecKeyVerifySignature(publicKey, algorithm, (__bridge CFDataRef)message,
                                     (__bridge CFDataRef)signature, NULL));
        assert(!SecKeyVerifySignature(publicKey, algorithm, (__bridge CFDataRef)JRFileProofMessage(changed),
                                      (__bridge CFDataRef)signature, NULL));
        assert(!JRFileSign(key, @"short"));
        assert(!JRFileSign(key, challenge.uppercaseString));
        assert(!JRFileSign(NULL, challenge));
        CFRelease(publicKey);
        CFRelease(key);

        NSString *cert = @"-----BEGIN CERTIFICATE-----\nYQ==\n-----END CERTIFICATE-----\n";
        NSData *pem = [cert dataUsingEncoding:NSASCIIStringEncoding];
        assert(JRFilePublicPEM(pem));
        assert(!JRFilePublicPEM([[cert stringByAppendingString:@"unexpected"] dataUsingEncoding:NSASCIIStringEncoding]));
        assert(!JRFilePublicPEM([[cert stringByAppendingString:cert] dataUsingEncoding:NSASCIIStringEncoding]));
        NSDictionary *proof = @{@"controlPem":[pem base64EncodedStringWithOptions:0],
                                @"controlProof":[signature base64EncodedStringWithOptions:0]};
        for (NSDictionary *header in @[@{@"op":@"browse", @"path":@""},
                                       @{@"op":@"pull", @"paths":@[@"D:\\Folder\\item.txt"]},
                                       @{@"op":@"start", @"destination":@"D:\\Folder"}]) {
            assert(!JRFileAuthorizedHeader(header, nil));
            NSDictionary *result = JRFileAuthorizedHeader(header, proof);
            assert(result.count == header.count + 2);
            assert([result[@"controlPem"] isEqual:proof[@"controlPem"]]);
            assert([result[@"controlProof"] isEqual:proof[@"controlProof"]]);
            assert(!result[@"controlClient"] && !header[@"controlProof"]);
        }
        for (NSDictionary *header in @[@{@"op":@"pending"}, @{@"op":@"pull", @"offset":@0},
                                       @{@"op":@"start", @"destination":@""}, @{@"op":@"data"},
                                       @{@"op":@"received"}, @{@"op":@"directory"}]) {
            assert(JRFileAuthorizedHeader(header, proof) == header);
        }
        assert((!JRFileAuthorizedHeader(@{@"op":@"start", @"destination":@1}, proof)));
        assert((!JRFileAuthorizedHeader(@{@"op":@"data", @"controlProof":@"extra"}, proof)));
        puts("PASS ephemeral file pairing proof and restricted request scope");
    }
    return 0;
}
