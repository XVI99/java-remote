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
    key = f'{repo}/src/ControlStream.c'
    files[key] = git(source / repo, 'show', 'HEAD:src/ControlStream.c').replace('\r\n', '\n')
    edit(key, 'static int lastIntervalLossPercentage;', '''static int lastIntervalLossPercentage;
#include <stdatomic.h>
static atomic_uint jrcLossReport;
uint32_t LiJavaRemoteLossReport(void) {
    return atomic_load_explicit(&jrcLossReport, memory_order_relaxed);
}''')
    edit(key, '    lastIntervalLossPercentage = 0;', '''    lastIntervalLossPercentage = 0;
    atomic_store_explicit(&jrcLossReport, 0, memory_order_relaxed);''')
    edit(key, '            lastIntervalLossPercentage = frameLossPercent;', '''            lastIntervalLossPercentage = frameLossPercent;
            if (intervalTotalFrameCount >= 10 && frameLossPercent >= 0 && frameLossPercent <= 100) {
                uint32_t sequence = (LiJavaRemoteLossReport() >> 8) + 1;
                atomic_store_explicit(&jrcLossReport, (sequence << 8) | (uint32_t)frameLossPercent, memory_order_relaxed);
            }''')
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

int LiSendJavaRemoteRate(uint16_t permille) {
    if (!LiJavaRemoteRateSupported() || permille < 200 || permille > 1000) return LI_ERR_UNSUPPORTED;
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
    for part in ('JavaRemoteDesktop.h', 'JavaRemoteDesktop.inc'):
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
@property (nonatomic, copy) NSString *jrHostName;''')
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
    # Account-based discovery does not populate the Moonlight codec flags.
    # Reuse the serverinfo already fetched by StreamManager before starting RTSP.
    info = '    // Only perform this check on GFE (as indicated by MJOLNIR in state value)'
    quality = 'Limelight/Stream/JavaRemoteQuality.h'
    files[quality] = (HERE / 'JavaRemoteQuality.h').read_text(encoding='utf-8')
    edit('Limelight/Stream/StreamManager.m', '#import "StreamManager.h"',
         '#import "StreamManager.h"\n#include "JavaRemoteQuality.h"')
    edit('Limelight/Stream/StreamManager.m', info, """#if !TARGET_OS_TV
    _config.serverCodecModeSupport = [[serverInfoResp getStringTag:@"ServerCodecModeSupport"] intValue];
    if ((_config.width > 4096 || _config.height > 4096) && !(_config.serverCodecModeSupport & 0x100)) {
        double factor = 4096.0 / MAX(_config.width, _config.height);
        _config.width = 2 * (int)(_config.width * factor / 2);
        _config.height = 2 * (int)(_config.height * factor / 2);
    }
    NSUserDefaults *jrDefaults = NSUserDefaults.standardUserDefaults;
    if ([jrDefaults boolForKey:@"JRAutoBitrate"]) {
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
    edit(stream, '#include "JavaRemoteStreamRate.inc"', '#include "JavaRemoteDesktop.h"\n#include "JavaRemoteStreamRate.inc"')
    edit(stream, '    BOOL _jrcRequestOn;', '''    BOOL _jrcRequestOn;
    JRDesktopClient *_jrcDesktop;
    UIView *_jrcViewport;
    UIButton *_jrcLayoutRetry;
    BOOL _jrcLayoutReady;
    NSArray *_jrcScreens;
    NSString *_jrcScreenID;
    CGSize _jrcLastSize;
    BOOL _jrcCopying;
    UISwitch *_jrcTextSync;
    NSString *_jrcTextRevision, *_jrcTextScope;
    NSUInteger _jrcCopyToken;
    CFTimeInterval _jrcModeSent;
    JRDesktopClient *_jrcTextClient;''')
    edit(stream, '#include "JavaRemoteStreamControls.inc"', '#include "JavaRemoteDesktop.inc"\n#include "JavaRemoteStreamControls.inc"')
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
#endif''')
    edit('Limelight/Input/StreamView.m', '                heldKeys[key] = press;', '''                heldKeys[key] = press;
#if !TARGET_OS_TV
                if (press.key.keyCode == UIKeyboardHIDUsageKeyboardC &&
                    (press.key.modifierFlags & UIKeyModifierControl) &&
                    [interactionDelegate respondsToSelector:@selector(jrcDidSendCopy)]) {
                    [interactionDelegate jrcDidSendCopy];
                }
#endif''')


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
