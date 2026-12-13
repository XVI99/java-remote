"""Shared settings and authenticated desktop services for the native iPad client."""
from pathlib import Path
import json
import shutil


HERE = Path(__file__).resolve().parent


def settings(edit):
    before = '    UIApplicationShortcutItem* shortcut = [launchOptions valueForKey:UIApplicationLaunchOptionsShortcutItemKey];'
    edit('Limelight/AppDelegate.m', before, '''    [NSUserDefaults.standardUserDefaults registerDefaults:@{
        @"JRWatchOnly": @NO, @"JRAutoBitrate": @YES, @"JRStatsVisible": @NO,
        @"JRStatsBackgroundOpacity": @0.6, @"JRResolutionHeight": @1440,
        @"JRFramerate": @60, @"JRBitrateMbps": @32, @"JRManualBitrateMbps": @32
    }];
''' + before)
    edit('Limelight/Database/DataManager.m', '    return tempSettings;', '''#if !TARGET_OS_TV
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    NSInteger height = [defaults integerForKey:@"JRResolutionHeight"];
    NSInteger fps = [defaults integerForKey:@"JRFramerate"];
    if (height != 720 && height != 1080 && height != 1440) height = 1440;
    if (fps != 30 && fps != 60 && fps != 90 && fps != 120 && fps != 144) fps = 60;
    double rate = [defaults doubleForKey:@"JRBitrateMbps"];
    if (!(rate >= 1 && rate <= 100)) rate = 32;
    tempSettings.width = @(height * 16 / 9);
    tempSettings.height = @(height);
    tempSettings.framerate = @(fps);
    tempSettings.bitrate = @((int)(rate * 1000 + 0.5));
    tempSettings.optimizeGames = NO;
    tempSettings.absoluteTouchMode = YES;
    tempSettings.btMouseSupport = NO;
    tempSettings.onscreenControls = @0;
    tempSettings.statsOverlay = NO;
#endif
    return tempSettings;''')


def control(files, git, source, edit):
    repo = 'moonlight-common/moonlight-common-c'
    # The Objective-C bridge takes a weak snapshot of the right listener and
    # dispatches asynchronously. Common's detached shim could look it up after
    # a new session had already installed its callbacks.
    key = f'{repo}/src/Connection.c'
    common = git(source / repo, 'show', 'HEAD:src/Connection.c').replace('\r\n', '\n')
    files[key] = common
    edit(key, '''static bool alreadyTerminated;
static PLT_THREAD terminationCallbackThread;
static int terminationCallbackErrorCode;''', '''#include <stdatomic.h>
static atomic_bool alreadyTerminated;''')
    edit(key, common[common.index('static void terminationCallbackThreadFunc'):common.index('static bool parseRtspPortNumberFromUrl')],
         '''static void ClInternalConnectionTerminated(int errorCode) {
    if (!ConnectionInterrupted && !atomic_exchange(&alreadyTerminated, true)) {
        originalTerminationCallback(errorCode);
    }
}

''')
    # A paste is one ordered UTF-8 event. Common C already splits it into
    # individual Unicode scalars. Cancel the unsent portion when control ends.
    key = f'{repo}/src/InputStream.c'
    files[key] = git(source / repo, 'show', 'HEAD:src/InputStream.c').replace('\r\n', '\n')
    edit(key, 'static bool initialized;', """static bool initialized;
#include <stdatomic.h>
static atomic_uint jrcTextEpoch;
void LiJavaRemoteCancelText(void) {
    atomic_fetch_add_explicit(&jrcTextEpoch, 1, memory_order_relaxed);
}""")
    edit(key, '    uint32_t enetPacketFlags;\n    uint8_t channelId;',
         '    uint32_t enetPacketFlags;\n    uint32_t textEpoch;\n    uint8_t channelId;')
    edit(key, '    holder->channelId = CTRL_CHANNEL_UTF8;',
         '    holder->textEpoch = atomic_load_explicit(&jrcTextEpoch, memory_order_relaxed);\n    holder->channelId = CTRL_CHANNEL_UTF8;')
    live = 'holder->textEpoch == atomic_load_explicit(&jrcTextEpoch, memory_order_relaxed)'
    edit(key, 'while (i < totalLength && !PltIsThreadInterrupted(&inputSendThread))',
         'while (i < totalLength && ' + live + ' && !PltIsThreadInterrupted(&inputSendThread))')
    edit(key, 'while (!PltIsThreadInterrupted(&inputSendThread) && isControlDataInTransit())',
         'while (' + live + ' && !PltIsThreadInterrupted(&inputSendThread) && isControlDataInTransit())')
    edit(key, 'if (!sendInputPacket(&splitPacket, i + 1 < totalLength))',
         'if (!sendInputPacket(&splitPacket, i + codePointLength < totalLength))')
    # The pinned queue's packetCountFecRecovered/Failed fields are never
    # updated. Count packets rebuilt and frames dropped at their actual sites.
    key = f'{repo}/src/RtpVideoQueue.c'
    files[f'{repo}/src/JavaRemoteLink.h'] = (HERE / 'JavaRemoteLink.h').read_text(encoding='utf-8')
    files[key] = git(source / repo, 'show', 'HEAD:src/RtpVideoQueue.c').replace('\r\n', '\n')
    anchor = 'void RtpvInitializeQueue(PRTP_VIDEO_QUEUE queue) {'
    edit(key, anchor, """#include "JavaRemoteLink.h"
static JRLinkCounters jrcLink;
void LiJavaRemoteGetLinkStats(uint32_t *video, uint32_t *recovered, uint32_t *failed) {
    JRLinkSnapshot(&jrcLink, video, recovered, failed);
}

""" + anchor + '\n    JRLinkReset(&jrcLink);')
    anchor = '        queue->stats.packetCountVideo += queue->bufferDataPackets;'
    edit(key, anchor, anchor + '\n        JRLinkBlock(&jrcLink, queue->bufferDataPackets);')
    anchor = '            // Report the final status of the FEC queue before dropping this frame'
    if files[key].count(anchor) != 2:
        raise ValueError('Expected two unrecoverable FEC frame paths')
    files[key] = files[key].replace(anchor, anchor + '\n            JRLinkFailed(&jrcLink);')
    anchor = '        if (reconstructFrame(queue) == 0) {'
    edit(key, anchor, anchor + '\n            JRLinkRecovered(&jrcLink, queue->bufferDataPackets, queue->receivedDataPackets);')
    key = f'{repo}/src/ControlStream.c'
    files[key] = git(source / repo, 'show', 'HEAD:src/ControlStream.c').replace('\r\n', '\n')
    edit(key, '#define CONN_STATUS_SAMPLE_PERIOD 3000', '''#define CONN_STATUS_SAMPLE_PERIOD 3000
#include <stdatomic.h>
// Publish the monotonic millisecond stamp and the report as one atomic snapshot.
static atomic_ullong jrcLossReport;
static uint32_t jrcIntervalBase;
uint32_t LiJavaRemoteLossReport(void) {
    const uint64_t snapshot = atomic_load_explicit(&jrcLossReport, memory_order_relaxed);
    const uint32_t age = (uint32_t)PltGetMillis() - (uint32_t)(snapshot >> 32);
    return age < 2u * CONN_STATUS_SAMPLE_PERIOD ? (uint32_t)snapshot : 0;
}''')
    edit(key, '    lastIntervalLossPercentage = 0;', '''    lastIntervalLossPercentage = 0;
    jrcIntervalBase = 0;
    atomic_store_explicit(&jrcLossReport, 0, memory_order_relaxed);''')
    edit(key, '        intervalStartTimeMs = now;', '''
        // Upstream counts the frame index jump after a pause in the next interval.
        // Keep its status callbacks untouched but exclude the gap for rate control.
        const uint32_t sampledFrames = lastSeenFrame - jrcIntervalBase;
        if (intervalTotalFrameCount != 0 && sampledFrames >= 10 &&
            intervalGoodFrameCount >= 0 && (uint32_t)intervalGoodFrameCount <= sampledFrames &&
            now - intervalStartTimeMs <= 2u * CONN_STATUS_SAMPLE_PERIOD) {
            const uint32_t loss = 100u - (uint32_t)((uint64_t)intervalGoodFrameCount * 100u / sampledFrames);
            // Retain the sequence across expired intervals. Zero means no report.
            const uint32_t previous = (uint32_t)atomic_load_explicit(&jrcLossReport, memory_order_relaxed);
            const uint32_t next = (previous & 0xffffff00u) + 0x100u;
            const uint32_t report = (next ? next : 0x100u) | loss;
            atomic_store_explicit(&jrcLossReport, (now << 32) | report, memory_order_relaxed);
        }
        jrcIntervalBase = now - intervalStartTimeMs > 2u * CONN_STATUS_SAMPLE_PERIOD ? frameIndex - 1u : lastSeenFrame;
        intervalStartTimeMs = now;''')
    anchor = '// Called by the input stream to send a packet for Gen 5+ servers'
    edit(key, anchor, '''int LiJavaRemoteRateSupported(void) {
    return IS_SUNSHINE() && encryptedControlStream && (SunshineFeatureFlags & 0x08000000u) &&
           (EncryptionFeaturesEnabled & SS_ENC_CONTROL_V2);
}

int LiSendJavaRemoteMode(int control) {
    if (!IS_SUNSHINE() || !encryptedControlStream || !(SunshineFeatureFlags & 0x04000000u) ||
        !(EncryptionFeaturesEnabled & SS_ENC_CONTROL_V2)) return LI_ERR_UNSUPPORTED;
    const uint8_t request = control ? 1 : 0;
    return sendMessageAndForget(0x4a74, sizeof(request), &request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

int LiJavaRemoteMinimumRate(void) {
    return LiJavaRemoteRateSupported() && (SunshineFeatureFlags & 0x02000000u) ? 100 : 200;
}

int LiSendJavaRemoteRate(uint16_t permille) {
    if (!LiJavaRemoteRateSupported() || permille < LiJavaRemoteMinimumRate() || permille > 1000) return LI_ERR_UNSUPPORTED;
    const uint8_t request[] = { (uint8_t)(permille >> 8), (uint8_t)permille };
    return sendMessageAndForget(0x4a73, sizeof(request), request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

int LiSendJavaRemotePrivacyRequest(int enabled) {
    if (!IS_SUNSHINE() || !encryptedControlStream || !(SunshineFeatureFlags & 0x40000000u)) {
        return LI_ERR_UNSUPPORTED;
    }
    const uint8_t request = enabled ? 1 : 0;
    return sendMessageAndForget(0x4a71, sizeof(request), &request, CTRL_CHANNEL_GENERIC,
                                ENET_PACKET_FLAG_RELIABLE, false) ? 0 : -1;
}

''' + anchor)


def apply(files, edit):
    settings(edit)
    root = 'Limelight/ViewControllers'
    for part in ('JavaRemoteDesktop.h', 'JavaRemoteDesktop.inc', 'JavaRemoteLiveFormat.h',
                 'JavaRemoteLiveFormat.inc', 'JavaRemoteQualityControls.h', 'JavaRemoteClipboardWire.h',
                 'JavaRemoteTransferPacing.h',
                 'JavaRemoteClipboard.h', 'JavaRemoteClipboardMedia.h', 'JavaRemoteClipboard.inc',
                 'JavaRemoteRecovery.h', 'JavaRemoteRecovery.inc'):
        files[f'{root}/{part}'] = (HERE / part).read_text(encoding='utf-8')
    controls = f'{root}/JavaRemoteStreamControls.inc'
    edit(controls, '    [super viewDidLayoutSubviews];', '    [super viewDidLayoutSubviews];\n    if (_jrcReady && !CGSizeEqualToSize(_jrcLastSize, _scrollView.bounds.size)) [self jrcPositionDesktop];')
    edit(controls, '        [weakSelf jrcUpdateStats];', '        [weakSelf jrcRefreshDesktop];\n        [weakSelf jrcUpdateStats];')
    stream = f'{root}/StreamFrameViewController.m'
    files[f'{root}/JavaRemoteDesktopClient.inc'] = (HERE / 'JavaRemoteDesktopClient.inc').read_text(encoding='utf-8')
    edit(stream, '@implementation StreamFrameViewController {', '#if !TARGET_OS_TV\n#import <os/proc.h>\n#include "JavaRemoteDesktopClient.inc"\n#endif\n@implementation StreamFrameViewController {')
    main = f'{root}/MainFrameViewController.m'
    edit(main, '#include "JavaRemoteWorkbenchView.inc"', '#include "JavaRemoteDesktop.h"\n#include "JavaRemoteWorkbenchView.inc"')
    edit(main, '    JRWorkbenchView *_jrcWorkbench;', '    JRWorkbenchView *_jrcWorkbench;\n    NSArray *_jrcLaunchScreens;')
    workbench = f'{root}/JavaRemoteWorkbenchHosts.inc'
    edit(workbench, '        AppListResponse *response = [AppListResponse new];', '''        JRDesktopClient *probe = [[JRDesktopClient alloc] initWithAddress:endpoint
            httpsPort:host.httpsPort serverCert:certificate];
        [probe startReport];
        AppListResponse *response = [AppListResponse new];''')
    edit(workbench, '        TemporaryApp *desktop = nil;', '''        NSArray *layout = [probe initialScreens];
        [probe close];
        TemporaryApp *desktop = nil;''')
    edit(workbench, '                [self prepareToStreamApp:desktop];', '''                self->_jrcLaunchScreens = layout;
                [self prepareToStreamApp:desktop];
                self->_jrcLaunchScreens = nil;''')
    edit('Limelight/Stream/StreamConfiguration.h', '@property NSString* host;', '''@property NSString* host;
@property (nonatomic, copy) NSArray *jrScreens;
@property (nonatomic, copy) NSString *jrScreenKey;
@property (nonatomic, copy) NSString *jrHostName;
@property (nonatomic) BOOL jrRecovering;
@property (nonatomic) BOOL jrResumeWatchOnly;
@property (nonatomic) BOOL jrResumeAutomatic;
@property (nonatomic) int jrResumeRate;''')
    edit('Limelight/Network/HttpManager.m', '    // This blocks while the app is launching',
         """#if !TARGET_OS_TV
    if (config.jrScreenKey.length) {
        urlString = [urlString stringByAppendingFormat:@"&jrcScreen=%@", config.jrScreenKey];
    }
#endif
    // This blocks while the app is launching""")
    for response in ('launchResp', 'resumeResp'):
        selected = f'    *sessionUrl = [{response} getStringTag:@"sessionUrl0"];'
        edit('Limelight/Stream/StreamManager.m', selected, f"""#if !TARGET_OS_TV
    if (_config.jrScreenKey.length && ![[{response} getStringTag:@"jrcScreen"] isEqual:_config.jrScreenKey]) {{
        [_callbacks launchFailed:@"显示屏已经变化，请重新选择设备。"];
        return NO;
    }}
#endif
""" + selected)
    # An automatic recovery must never retry a rejected certificate over
    # HTTP or silently switch to a different app on the paired computer.
    manager = 'Limelight/Stream/StreamManager.m'
    edit(manager, '#import "ServerInfoResponse.h"', '#import "ServerInfoResponse.h"\n#import "AppListResponse.h"\n#import "TemporaryApp.h"')
    edit(manager, '#import "HttpManager.h"', '#import "HttpManager.h"\n#if !TARGET_OS_TV\n#include "../ViewControllers/JavaRemoteDesktop.h"\n#endif')
    # Reuse the pinned no-redirect transport for the entire recovery handshake.
    edit(manager, '    HttpManager* hMan = [[HttpManager alloc] initWithAddress:_config.host httpsPort:_config.httpsPort',
         """#if !TARGET_OS_TV
    if (_config.jrRecovering) {
        JRDesktopClient *client = [[JRDesktopClient alloc] initWithAddress:_config.host
            httpsPort:_config.httpsPort serverCert:_config.serverCert];
        [self jrcStartWithManager:client];
        [client close];
        return;
    }
#endif
    HttpManager* hMan = [[HttpManager alloc] initWithAddress:_config.host httpsPort:_config.httpsPort""")
    edit(manager, '    ServerInfoResponse* serverInfoResp = [[ServerInfoResponse alloc] init];', """
    [self jrcStartWithManager:hMan];
}

- (void)jrcStartWithManager:(HttpManager *)hMan {
    if (self.cancelled) return;
    ServerInfoResponse* serverInfoResp = [[ServerInfoResponse alloc] init];""")
    edit(manager, '    // resumeApp and launchApp handle calling launchFailed', """#if !TARGET_OS_TV
    if (_config.jrRecovering) {
        BOOL idle = [(JRDesktopClient *)hMan confirmIdleScreens:_config.jrScreens];
        if (self.cancelled) return;
        if (!idle) {
            [_callbacks launchFailed:@"原主机不再空闲或显示屏已变化，请从工作台重新连接。"];
            return;
        }
    }
#endif
    // resumeApp and launchApp handle calling launchFailed""")
    request = """    [hMan executeRequestSynchronously:[HttpRequest requestForResponse:serverInfoResp withUrlRequest:[hMan newServerInfoRequest:false]
                                       fallbackError:401 fallbackRequest:[hMan newHttpServerInfoRequest]]];"""
    edit(manager, request, """#if !TARGET_OS_TV
    if (_config.jrRecovering) {
        NSURLRequest *info = _config.serverCert.length && _config.httpsPort ? [hMan newServerInfoRequest:true] : nil;
        if (![info.URL.scheme isEqual:@"https"]) {
            [_callbacks launchFailed:@"无法验证原主机，请从工作台重新连接。"];
            return;
        }
        [hMan executeRequestSynchronously:[HttpRequest requestForResponse:serverInfoResp withUrlRequest:info]];
    } else
#endif
""" + request)
    # Account-based discovery does not populate the Moonlight codec flags.
    # Reuse the serverinfo already fetched by StreamManager before starting RTSP.
    info = '    // Only perform this check on GFE (as indicated by MJOLNIR in state value)'
    quality = 'Limelight/Stream/JavaRemoteQuality.h'
    files[quality] = (HERE / 'JavaRemoteQuality.h').read_text(encoding='utf-8')
    edit('Limelight/Stream/StreamManager.m', '#import "StreamManager.h"',
         '#import "StreamManager.h"\n#include "JavaRemoteQuality.h"')
    edit('Limelight/Stream/StreamManager.m', info, """#if !TARGET_OS_TV
    if (_config.jrRecovering) {
        AppListResponse *apps = [AppListResponse new];
        NSURLRequest *request = [hMan newAppListRequest];
        if ([request.URL.scheme isEqual:@"https"]) {
            [hMan executeRequestSynchronously:[HttpRequest requestForResponse:apps withUrlRequest:request]];
        }
        if (self.cancelled) return;
        BOOL same = NO;
        if ([apps isStatusOk]) {
            for (TemporaryApp *app in [apps getAppList]) {
                if (app.name.length && [app.name caseInsensitiveCompare:@"Desktop"] == NSOrderedSame &&
                    [app.id isEqualToString:_config.appID]) { same = YES; break; }
            }
        }
        if (!same) {
            [_callbacks launchFailed:@"原桌面应用已变化，请从工作台重新连接。"];
            return;
        }
    }
    _config.serverCodecModeSupport = [[serverInfoResp getStringTag:@"ServerCodecModeSupport"] intValue];
    if ((_config.width > 4096 || _config.height > 4096) && !(_config.serverCodecModeSupport & 0x100)) {
        double factor = 4096.0 / MAX(_config.width, _config.height);
        _config.width = 2 * (int)(_config.width * factor / 2);
        _config.height = 2 * (int)(_config.height * factor / 2);
    }
    NSUserDefaults *jrDefaults = NSUserDefaults.standardUserDefaults;
    if (!_config.jrRecovering && [jrDefaults boolForKey:@"JRAutoBitrate"]) {
        _config.bitRate = JRStartingKbps((int)[jrDefaults integerForKey:@"JRResolutionHeight"],
                                         _config.frameRate, _config.width, _config.height);
    }
#endif
""" + info)
    anchor = '    _streamConfig.width = [streamSettings.width intValue];'
    edit(main, anchor, anchor + '''
#if !TARGET_OS_TV
    _streamConfig.jrHostName = app.host.name;
    _streamConfig.jrScreens = _jrcLaunchScreens;
    _streamConfig.jrScreenKey = JRDisplayKey(_jrcLaunchScreens, nil);
    CGSize raster = JRStreamRaster(_jrcLaunchScreens, CGSizeMake(_streamConfig.width, _streamConfig.height), _streamConfig.jrScreenKey);
    if ((raster.width <= 4096 && raster.height <= 4096) ||
        VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC)) {
        _streamConfig.width = (int)raster.width;
        _streamConfig.height = (int)raster.height;
    }
#endif''')
    edit(stream, '#include "JavaRemoteStreamRate.inc"', '#include "JavaRemoteDesktop.h"\n#include "JavaRemoteQualityControls.h"\n#include "JavaRemoteRecovery.h"\n#include "../Stream/JavaRemoteQuality.h"\n#include "JavaRemoteStreamRate.inc"')
    edit(stream, '    BOOL _jrcRequestOn;', '''    BOOL _jrcRequestOn;
    JRDesktopClient *_jrcDesktop, *_jrcRecoveryClient;
    BOOL _jrcPrivacyClear;
    UIAlertController *_jrcRecoveryAlert;
    JRLiveFormat _jrcLive;
    int _jrcBudgetKbps;
    uint32_t _jrcVideoPackets, _jrcFecRecovered, _jrcFecFailed;
    CFTimeInterval _jrcLinkAt;
    UISegmentedControl *_jrcLiveResolution, *_jrcLiveFPS;
    UILabel *_jrcLiveHint;
    NSString *_jrcLiveNotice, *_jrcCodec;
    BOOL _jrcLiveScheduled, _jrcLivePosting;
    UIView *_jrcViewport;
    UIButton *_jrcLayoutRetry;
    BOOL _jrcLayoutReady;
    NSArray *_jrcScreens;
    NSString *_jrcScreenID;
    CGSize _jrcLastSize;
    BOOL _jrcCopying, _jrcClipV2, _jrcPasteBlocked;
    UISwitch *_jrcTextSync;
    UILabel *_jrcClipInfo, *_jrcClipStatus;
    NSString *_jrcTextRevision, *_jrcTextScope;
    NSInteger _jrcKnownLocal, _jrcRemoteCopyLocal;
    BOOL _jrcRemoteCopy;
    NSTimeInterval _jrcClipAfter;
    CFTimeInterval _jrcPasteUntil;
    NSInteger _jrcPasteLocal;
    NSProgress *_jrcClipRead;
    NSUInteger _jrcCopyToken;
    CFTimeInterval _jrcModeSent;
    JRDesktopClient *_jrcTextClient;''')
    edit(stream, '#include "JavaRemoteStreamControls.inc"', '#include "JavaRemoteDesktop.inc"\n#include "JavaRemoteRecovery.inc"\n#include "JavaRemoteClipboard.inc"\n#include "JavaRemoteLiveFormat.inc"\n#include "JavaRemoteStreamControls.inc"')
    edit(stream, '        [_scrollView addSubview:_streamView];', '''#if TARGET_OS_TV
        [_scrollView addSubview:_streamView];
#else
        _scrollView.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
        _scrollView.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
        _jrcViewport = [[UIView alloc] initWithFrame:_scrollView.bounds];
        _jrcViewport.clipsToBounds = YES;
        _jrcViewport.hidden = YES;
        [_scrollView addSubview:_jrcViewport];
        _streamView.autoresizingMask = UIViewAutoresizingNone;
        [_jrcViewport addSubview:_streamView];
#endif''')
    edit(stream, '    return _streamView;', '''#if !TARGET_OS_TV
    if (_jrcViewport) return _jrcViewport;
#endif
    return _streamView;''')
    edit('Limelight/Input/StreamView.h', '- (void) userInteractionEnded;', '''- (void) userInteractionEnded;
#if !TARGET_OS_TV
@optional
- (void)jrcDidSendCopy;
- (BOOL)jrcPreparePaste;
- (void)jrcCancelPendingPaste;
#endif''')
    view = 'Limelight/Input/StreamView.m'
    edit(view, '    BOOL jrPenDown;', """    BOOL jrPenDown;
#if !TARGET_OS_TV
    NSMutableDictionary<NSNumber *, UIPress *> *jrDeferredCommand;
    NSMutableSet<NSNumber *> *jrClipboardKeys;
    BOOL jrCommandUsed;
#endif""")
    edit(view, '    heldKeys = [NSMutableDictionary dictionary];', """    heldKeys = [NSMutableDictionary dictionary];
#if !TARGET_OS_TV
    jrDeferredCommand = [NSMutableDictionary dictionary];
    jrClipboardKeys = [NSMutableSet set];
#endif""")
    edit(view, '    LiJavaRemoteCancelText();', """    LiJavaRemoteCancelText();
#if !TARGET_OS_TV
    [jrDeferredCommand removeAllObjects];
    [jrClipboardKeys removeAllObjects];
    jrCommandUsed = NO;
    if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
        [interactionDelegate jrcCancelPendingPaste];
#endif""")
    for signature, action in (
        ('- (void)touchesBegan:(NSSet *)touches withEvent:(UIEvent *)event {', 'if (!jrCommandUsed) [self jrcForwardCommand];'),
        ('- (void)pressesCancelled:(NSSet<UIPress *> *)presses withEvent:(UIPressesEvent *)event {', 'jrCommandUsed = YES;')):
        edit(view, signature, signature + """
#if !TARGET_OS_TV
    """ + action + """
    if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
        [interactionDelegate jrcCancelPendingPaste];
#endif""")
    # UIKit may deliver hardware shortcuts through either UIKeyCommand or
    # pressesBegan:. Both paths share the same clipboard ordering and key pairs.
    anchor = '- (void)touchesBegan:(NSSet *)touches withEvent:(UIEvent *)event {'
    edit(view, anchor, """#if !TARGET_OS_TV
- (void)jrcForwardCommand {
    for (NSNumber *key in jrDeferredCommand) {
        UIPress *press = jrDeferredCommand[key];
        if ([KeyboardSupport sendKeyEventForPress:press down:YES]) heldKeys[key] = press;
    }
    [jrDeferredCommand removeAllObjects];
}

- (void)jrcTaskManager {
    if (!self.userInteractionEnabled) return;
    if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
        [interactionDelegate jrcCancelPendingPaste];
    // Clear physical modifiers before the foreground switch; the host
    // synthesizes and releases both around this one Escape event.
    for (NSNumber *key in @[@(UIKeyboardHIDUsageKeyboardLeftControl), @(UIKeyboardHIDUsageKeyboardRightControl),
                            @(UIKeyboardHIDUsageKeyboardLeftShift), @(UIKeyboardHIDUsageKeyboardRightShift)]) {
        UIPress *held = heldKeys[key];
        if (!held) continue;
        [KeyboardSupport sendKeyEventForPress:held down:NO];
        [heldKeys removeObjectForKey:key];
        [jrClipboardKeys addObject:key];
    }
    LiSendKeyboardEvent(0x801B, KEY_ACTION_DOWN, MODIFIER_CTRL | MODIFIER_SHIFT);
    LiSendKeyboardEvent(0x801B, KEY_ACTION_UP, 0);
}

- (void)jrcClipboardShortcut:(short)vk {
    if (!self.userInteractionEnabled) return;
    // Command can remain held from an earlier Windows shortcut. Release its
    // Win event before C/X/V and defer forwarding it again until needed.
    for (NSNumber *key in @[@(UIKeyboardHIDUsageKeyboardLeftGUI), @(UIKeyboardHIDUsageKeyboardRightGUI)]) {
        UIPress *held = heldKeys[key];
        if (held) {
            [KeyboardSupport sendKeyEventForPress:held down:NO];
            jrDeferredCommand[key] = held;
            [heldKeys removeObjectForKey:key];
        }
    }
    jrCommandUsed = YES;
    if (vk == 0x56 && [interactionDelegate respondsToSelector:@selector(jrcPreparePaste)] &&
        [interactionDelegate jrcPreparePaste]) return;
    if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
        [interactionDelegate jrcCancelPendingPaste];
    // The host synthesizes Ctrl only if no physical Ctrl is held.
    int down = LiSendKeyboardEvent(0x8000 | vk, KEY_ACTION_DOWN, MODIFIER_CTRL);
    int up = LiSendKeyboardEvent(0x8000 | vk, KEY_ACTION_UP, MODIFIER_CTRL);
    if (!down && !up && vk != 0x56 && [interactionDelegate respondsToSelector:@selector(jrcDidSendCopy)])
        [interactionDelegate jrcDidSendCopy];
}
#endif

""" + anchor)
    # A single event may contain both Command and a letter in either order.
    anchor = '- (void)pressesBegan:(NSSet<UIPress *> *)presses withEvent:(UIPressesEvent *)event {\n    if (!self.userInteractionEnabled) return;'
    edit(view, anchor, anchor + """
#if !TARGET_OS_TV
    if (@available(iOS 13.4, *)) {
        for (UIPress *press in presses) {
            UIKeyboardHIDUsage code = press.key.keyCode;
            if (code == UIKeyboardHIDUsageKeyboardLeftGUI || code == UIKeyboardHIDUsageKeyboardRightGUI) {
                if (!jrDeferredCommand.count) jrCommandUsed = NO;
                jrDeferredCommand[@(code)] = press;
            }
        }
    }
#endif""")
    down = '            if ([KeyboardSupport sendKeyEventForPress:press down:YES]) {'
    edit(view, down, """#if !TARGET_OS_TV
            UIKeyboardHIDUsage code = press.key.keyCode;
            NSNumber *usage = @(code);
            if (code == UIKeyboardHIDUsageKeyboardLeftGUI || code == UIKeyboardHIDUsageKeyboardRightGUI) {
                // A standalone Command still taps Win. Wait for the next key
                // before forwarding so Cmd+V cannot open Windows history.
                handled = YES;
                continue;
            }
            UIKeyModifierFlags modifiers = press.key.modifierFlags &
                (UIKeyModifierShift | UIKeyModifierControl | UIKeyModifierAlternate | UIKeyModifierCommand);
            if (jrDeferredCommand.count) modifiers |= UIKeyModifierCommand;
            if (heldKeys[@(UIKeyboardHIDUsageKeyboardLeftControl)] ||
                heldKeys[@(UIKeyboardHIDUsageKeyboardRightControl)]) modifiers |= UIKeyModifierControl;
            if (heldKeys[@(UIKeyboardHIDUsageKeyboardLeftShift)] ||
                heldKeys[@(UIKeyboardHIDUsageKeyboardRightShift)]) modifiers |= UIKeyModifierShift;
            if (code == UIKeyboardHIDUsageKeyboardEscape &&
                modifiers == (UIKeyModifierControl | UIKeyModifierShift)) {
                if (![jrClipboardKeys containsObject:usage]) {
                    [jrClipboardKeys addObject:usage];
                    [self jrcTaskManager];
                }
                handled = YES;
                continue;
            }
            if ((modifiers == UIKeyModifierControl || modifiers == UIKeyModifierCommand) &&
                (code == UIKeyboardHIDUsageKeyboardC || code == UIKeyboardHIDUsageKeyboardX ||
                 code == UIKeyboardHIDUsageKeyboardV)) {
                if (![jrClipboardKeys containsObject:usage]) {
                    [jrClipboardKeys addObject:usage];
                    [self jrcClipboardShortcut:(short)(0x41 + code - UIKeyboardHIDUsageKeyboardA)];
                }
                handled = YES;
                continue;
            }
            [self jrcForwardCommand];
            if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
                [interactionDelegate jrcCancelPendingPaste];
#endif
""" + down)
    up = '            if ([KeyboardSupport sendKeyEventForPress:press down:NO]) {'
    edit(view, up, """#if !TARGET_OS_TV
            NSNumber *usage = @(press.key.keyCode);
            if ([jrClipboardKeys containsObject:usage]) {
                [jrClipboardKeys removeObject:usage];
                handled = YES;
                continue;
            }
            if (jrDeferredCommand[usage]) {
                if (!jrCommandUsed) {
                    [KeyboardSupport sendKeyEventForPress:jrDeferredCommand[usage] down:YES];
                    [KeyboardSupport sendKeyEventForPress:press down:NO];
                }
                [jrDeferredCommand removeObjectForKey:usage];
                handled = YES;
                continue;
            }
#endif
""" + up)
    anchor = '- (void)keyPressed:(UIKeyCommand *)cmd {'
    edit(view, anchor, anchor + """
#if !TARGET_OS_TV
    if (!self.userInteractionEnabled) return;
    UIKeyModifierFlags mods = cmd.modifierFlags & ~UIKeyModifierAlphaShift;
    if (mods == (UIKeyModifierControl | UIKeyModifierShift) && [cmd.input isEqual:UIKeyInputEscape]) {
        if (![jrClipboardKeys containsObject:@(UIKeyboardHIDUsageKeyboardEscape)]) [self jrcTaskManager];
        return;
    }
    NSString *input = cmd.input.lowercaseString;
    if ((mods == UIKeyModifierControl || mods == UIKeyModifierCommand) &&
        [@[@"c", @"x", @"v"] containsObject:input]) {
        short vk = (short)[input.uppercaseString characterAtIndex:0];
        if (![jrClipboardKeys containsObject:@(UIKeyboardHIDUsageKeyboardA + vk - 0x41)])
            [self jrcClipboardShortcut:vk];
        return;
    }
    [self jrcForwardCommand];
    if ([interactionDelegate respondsToSelector:@selector(jrcCancelPendingPaste)])
        [interactionDelegate jrcCancelPendingPaste];
#endif""")
    anchor = '    return commands;'
    edit(view, anchor, """#if !TARGET_OS_TV
    UIKeyCommand *taskManager = [UIKeyCommand keyCommandWithInput:UIKeyInputEscape
        modifierFlags:UIKeyModifierControl | UIKeyModifierShift action:@selector(keyPressed:)];
    if (@available(iOS 15.0, *)) taskManager.wantsPriorityOverSystemBehavior = YES;
    [commands addObject:taskManager];
    for (NSString *letter in @[@"c", @"x", @"v"]) {
        [commands addObject:[UIKeyCommand keyCommandWithInput:letter modifierFlags:UIKeyModifierCommand
                                                      action:@selector(keyPressed:)]];
    }
    for (UIKeyCommand *command in commands) {
        if ((command.modifierFlags == UIKeyModifierControl || command.modifierFlags == UIKeyModifierCommand) &&
            [@[@"c", @"x", @"v"] containsObject:command.input]) {
            if (@available(iOS 15.0, *)) command.wantsPriorityOverSystemBehavior = YES;
        }
    }
#endif
""" + anchor)


def assets(files, source):
    icons = HERE.parent / 'moonlight-workbench' / 'ui' / 'icons'
    catalog = 'Limelight/Images.xcassets'
    used = set()
    import re
    for text in list(files.values()):
        used.update(re.findall(r'@"jr-([a-z0-9-]+)"', text))
    for icon in sorted(icons.glob('*.svg')):
        folder = f'{catalog}/jr-{icon.stem}.imageset'
        used.discard(icon.stem)
        files[f'{folder}/{icon.name}'] = icon.read_text(encoding='utf-8').replace('currentColor', '#000000')
        files[f'{folder}/Contents.json'] = json.dumps({
            'images': [{'idiom': 'universal', 'filename': icon.name}],
            'info': {'author': 'xcode', 'version': 1},
            'properties': {'preserves-vector-representation': True, 'template-rendering-intent': 'template'}
        }) + '\n'
    if used:
        raise ValueError(f'Missing Lucide glyphs: {sorted(used)}')
    files['Lucide-LICENSE.txt'] = (icons / 'LICENSE').read_text(encoding='utf-8')
    shutil.copyfile(HERE.parents[1] / 'packaging/assets/app-icon.png', source / 'JavaRemote.png')
