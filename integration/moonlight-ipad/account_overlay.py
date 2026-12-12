"""Add the Windows account protocol to the prepared iPad controller."""

from pathlib import Path


HERE = Path(__file__).resolve().parent


def apply(files, stock, edit):
    main = 'Limelight/ViewControllers/MainFrameViewController.m'
    pairing = 'Limelight/Network/PairManager.m'
    http = 'Limelight/Network/HttpManager.m'
    crypto = 'Limelight/Crypto/CryptoManager.m'

    for name in ('JavaRemoteAccount.inc', 'JavaRemoteAccountProtocol.inc', 'JavaRemoteFileFlow.h',
                 'JavaRemoteFileProtocol.h', 'JavaRemoteFileTransfer.inc', 'JavaRemoteFileSheet.inc',
                 'JavaRemoteFileFolder.inc', 'JavaRemoteFileDownload.inc', 'JavaRemoteFileReceiver.inc',
                 'JavaRemoteFileInbox.inc', 'JavaRemoteFileAccess.h', 'JavaRemoteFileBrowser.inc', 'JavaRemoteFileProof.h'):
        files[f'Limelight/ViewControllers/{name}'] = (HERE / name).read_text(encoding='utf-8')
    header = 'JavaRemoteAccountCrypto.h'
    files[f'Limelight/{header}'] = (HERE / header).read_text(encoding='utf-8')
    edit(main, '@implementation MainFrameViewController {', '''#if !TARGET_OS_TV
#include "JavaRemoteAccountProtocol.inc"
#include "JavaRemoteFileTransfer.inc"
#include "JavaRemoteFileFolder.inc"
#include "JavaRemoteFileDownload.inc"
#include "JavaRemoteFileReceiver.inc"
#include "JavaRemoteFileBrowser.inc"
#include "JavaRemoteFileSheet.inc"
#include "JavaRemoteFileInbox.inc"
#endif
@implementation MainFrameViewController {
#if !TARGET_OS_TV
    JRCAccount *_jrcAccount;
    __weak UIViewController<JRFilePanel> *_jrcFileSheet;
    JRFileReceiver *_jrcReceiver;
    NSString *_jrcAccountNote;
    NSOperationQueue *_jrcSyncQueue;
    NSMutableSet<NSString *> *_jrcPending;
    NSMutableDictionary<NSString *, NSDictionary *> *_jrcRows;
    NSMutableDictionary<NSString *, TemporaryHost *> *_jrcHosts;
    NSMutableDictionary<NSString *, NSDate *> *_jrcVerified;
    NSMutableDictionary<NSString *, NSData *> *_jrcPins;
    NSDate *_jrcLastSave;
    dispatch_queue_t _jrcStorage;
    NSUInteger _jrcSaveGeneration;
    BOOL _jrcSigningOut;
#endif''')

    edit(main, '    self.view.window.overrideUserInterfaceStyle =',
         '    [_jrcReceiver stream:nil pin:nil];\n    self.view.window.overrideUserInterfaceStyle =')

    # Replace only the stock iPad enrollment and host selection methods.
    # Keep tvOS's original callbacks intact.
    def tv_only(start, end, alternative=''):
        text = files[main]
        before = text.index(start)
        after = text.index(end, before + len(start))
        methods = text[before:after]
        other = '#else\n' + alternative + '\n' if alternative else ''
        edit(main, methods, '#if TARGET_OS_TV\n' + methods + other + '#endif\n\n')

    tv_only('- (void)startPairing:', '- (void)disableUpButton', '#include "JavaRemoteAccount.inc"')
    tv_only('- (void) hostClicked:', '- (UIViewController*) activeViewController')
    tv_only('- (void) addHostClicked', '- (void) prepareToStreamApp:')
    edit(main, '''    [self retrieveSavedHosts];
    _discMan = [[DiscoveryManager alloc] initWithHosts:[hostList allObjects] andCallback:self];''',
         '''#if TARGET_OS_TV
    [self retrieveSavedHosts];
    _discMan = [[DiscoveryManager alloc] initWithHosts:[hostList allObjects] andCallback:self];
#else
    [self jrcRestoreAccount];
#endif''')
    edit(main, '-(void)beginForegroundRefresh\n{', '''-(void)beginForegroundRefresh
{
#if !TARGET_OS_TV
    [self jrcSyncPeers];
#endif''')

    edit('Limelight/Network/PairManager.h', '@interface PairManager : NSOperation',
         '''@interface PairManager : NSOperation
#if !TARGET_OS_TV
@property(nonatomic) BOOL jrcPinned;
@property(nonatomic, copy) NSString *(^jrcApprove)(NSString *, NSString *__autoreleasing *);
#endif''')
    edit(pairing, '#import "PairManager.h"', '''#import "PairManager.h"
#if !TARGET_OS_TV
#import "../JavaRemoteAccountCrypto.h"
#endif''')
    edit(pairing, '        if (![[serverInfoResp getStringTag:@"PairStatus"] isEqual:@"1"]) {',
         '''        BOOL paired = [[serverInfoResp getStringTag:@"PairStatus"] isEqual:@"1"];
#if !TARGET_OS_TV
        paired = paired && self.jrcPinned;
#endif
        if (!paired) {''')
    edit(pairing, '            if (appversion == nil) {', '            if (appversion.length == 0) {')
    edit(pairing, '            [_callback alreadyPaired];', '''#if TARGET_OS_TV
            [_callback alreadyPaired];
#else
            dispatch_async(dispatch_get_main_queue(), ^{ [self->_callback alreadyPaired]; });
#endif''')
    edit(pairing, '    // Start a background task to help prevent the app from being killed',
         '''#if !TARGET_OS_TV
    NSString *reason = nil;
    NSString *expected = self.jrcApprove ? self.jrcApprove(PIN, &reason) : nil;
    if (expected.length != 64) {
        [_callback pairFailed:reason ?: @"设备身份校验失败。"];
        return;
    }
#endif
    // Start a background task to help prevent the app from being killed''')
    edit(pairing, '    [_httpManager setServerCert:derCertBytes];',
         '''#if !TARGET_OS_TV
    if (![JRCDigest(derCertBytes) isEqual:expected]) {
        if (bgId != UIBackgroundTaskInvalid) [[UIApplication sharedApplication] endBackgroundTask:bgId];
        [_callback pairFailed:@"配对证书与同账号设备证书不一致。"];
        return;
    }
#endif
    [_httpManager setServerCert:derCertBytes];''')

    # Never forward native client certificates, challenge messages or launch
    # parameters across a redirect. Fail closed if the pinned cert is absent.
    edit(http, '- (void)URLSession:(NSURLSession *)session didReceiveChallenge:',
         '''#if !TARGET_OS_TV
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task
        willPerformHTTPRedirection:(NSHTTPURLResponse *)response newRequest:(NSURLRequest *)request
        completionHandler:(void (^)(NSURLRequest *))completion {
    completion(nil);
}
#endif

- (void)URLSession:(NSURLSession *)session didReceiveChallenge:''')
    edit(http, '        if (!CFEqual(actualCertData, (__bridge CFDataRef)_serverCert)) {',
         '        if (!_serverCert || !CFEqual(actualCertData, (__bridge CFDataRef)_serverCert)) {')
    start = files[http].index('        if (SecTrustGetCertificateCount(')
    end = files[http].index('        // Allow TLS handshake to proceed', start)
    checks = files[http][start:end]
    edit(http, checks, checks.replace('NSURLSessionAuthChallengePerformDefaultHandling',
                                      'NSURLSessionAuthChallengeCancelAuthenticationChallenge'))
    edit(http, 'persistence:NSURLCredentialPersistencePermanent', 'persistence:NSURLCredentialPersistenceForSession')
    edit(http, '    return [self createRequestFromString:urlString timeout:EXTRA_LONG_TIMEOUT_SEC];',
         '    return [self createRequestFromString:urlString timeout:(TARGET_OS_TV ? EXTRA_LONG_TIMEOUT_SEC : 30)];')

    # Keep the native client identity out of Documents too. This preview builds
    # a fresh identity if the earlier PIN-only preview used the old file store.
    edit(crypto, '#import "CryptoManager.h"', '''#import "CryptoManager.h"
#if !TARGET_OS_TV
#import "../JavaRemoteAccountCrypto.h"
#endif''')
    edit(crypto, '    BIO_free(bio);\n    \n    bio = BIO_new(BIO_s_mem());',
         '    BIO_free(bio);\n    if (!x509) return nil;\n    \n    bio = BIO_new(BIO_s_mem());')
    file_path = '''    NSArray *paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES);
    NSString *documentsDirectory = [paths objectAtIndex:0];
    NSString *file = [documentsDirectory stringByAppendingPathComponent:item];
'''
    edit(crypto, file_path + '    return [NSData dataWithContentsOfFile:file];', '    return JRCRead(item);')
    edit(crypto, file_path + '    [data writeToFile:file atomically:NO];', '    JRCWrite(item, data);')
    edit(crypto, '            [CryptoManager writeCryptoObject:@"client.crt" data:certData];',
         '''#if !TARGET_OS_TV
            // A transient keychain failure must not produce a half-loaded identity.
            cert = certData;
            p12 = p12Data;
            key = keyData;
#endif
            [CryptoManager writeCryptoObject:@"client.crt" data:certData];''')
