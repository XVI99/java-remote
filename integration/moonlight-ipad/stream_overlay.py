"""Wire the native iPad stream controls into the locked Moonlight sources."""

from pathlib import Path
from textwrap import dedent, indent


HERE = Path(__file__).resolve().parent


def apply(files, stock, edit):
    for name in ('JavaRemoteStreamRate.inc', 'JavaRemoteStreamControls.inc'):
        files[f'Limelight/ViewControllers/{name}'] = (HERE / name).read_text(encoding='utf-8')
    stream = 'Limelight/ViewControllers/StreamFrameViewController.m'
    edit(stream, '#include <Limelight.h>', '''#include <Limelight.h>
#if !TARGET_OS_TV
#include "JavaRemoteStreamRate.inc"
extern int LiJavaRemoteRateSupported(void);
extern int LiJavaRemoteMinimumRate(void);
extern int LiSendJavaRemoteMode(int control);
extern int LiSendJavaRemoteRate(uint16_t permille);
extern uint32_t LiJavaRemoteLossReport(void);
extern void LiJavaRemoteGetLinkStats(uint32_t *video, uint32_t *recovered, uint32_t *failed);
extern int LiSendJavaRemotePrivacyRequest(int enabled);
#endif''')
    edit(stream, '    UIScreenEdgePanGestureRecognizer *_exitSwipeRecognizer;', '''    UIScreenEdgePanGestureRecognizer *_exitSwipeRecognizer;
    BOOL _jrcClosing, _jrcReady, _jrcWatchOnly, _jrcInputConfigured, _jrcInactive, _jrcPopEnabled, _jrcEnded;
    BOOL _jrcDragging, _jrcFolded, _jrcPoor, _jrcRateSupported, _jrcRateFailed;
    UIRectEdge _jrcEdge;
    CGFloat _jrcFraction;
    JRStreamRate _jrcRate;
    NSTimer *_jrcFoldTimer;
    UIButton *_jrcHandle, *_jrcKeyboard, *_jrcDisplay, *_jrcCopy, *_jrcPaste;
    UIView *_jrcBackdrop, *_jrcHUD, *_jrcHUDBackground;
    NSLayoutConstraint *_jrcHUDLeft, *_jrcHUDRight;
    UISegmentedControl *_jrcAlphaSteps;
    UIVisualEffectView *_jrcPanel;
    UIScrollView *_jrcScroll;
    UISegmentedControl *_jrcMode, *_jrcSections, *_jrcPresets;
    NSArray<UIStackView *> *_jrcPages;
    UISwitch *_jrcAuto, *_jrcStats, *_jrcPrivacy;
    UISlider *_jrcBitrate, *_jrcTransparency;
    UILabel *_jrcRateValue, *_jrcRateHint, *_jrcFormat, *_jrcPrivacyInfo, *_jrcAlphaValue;
    UILabel *_jrcHUDPrimary, *_jrcHUDDetail;
    NSString *_jrcPrivacyNotice;
    CFTimeInterval _jrcPrivacyDeadline;
    UILabel *_jrcIdentity;
    CFTimeInterval _jrcStartTime;
    BOOL _jrcRequestOn;''')
    edit(stream, '    _controllerSupport = [[ControllerSupport alloc] initWithConfig:self.streamConfig delegate:self];',
         '''#if TARGET_OS_TV
    _controllerSupport = [[ControllerSupport alloc] initWithConfig:self.streamConfig delegate:self];
#else
    _jrcWatchOnly = self.streamConfig.jrRecovering ? self.streamConfig.jrResumeWatchOnly :
        [NSUserDefaults.standardUserDefaults boolForKey:@"JRWatchOnly"];
    _jrcPopEnabled = self.navigationController.interactivePopGestureRecognizer.enabled;
    self.navigationController.interactivePopGestureRecognizer.enabled = NO;
#endif''')
    edit(stream, '    [_streamView setupStreamView:_controllerSupport interactionDelegate:self config:self.streamConfig];',
         '''#if TARGET_OS_TV
    [_streamView setupStreamView:_controllerSupport interactionDelegate:self config:self.streamConfig];
#else
    _streamView.userInteractionEnabled = NO;
    _streamView.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
#endif''')
    edit(stream, '    _exitSwipeRecognizer.delaysTouchesBegan = NO;', '    _exitSwipeRecognizer.delaysTouchesBegan = YES;')
    edit(stream, '    [_tipLabel setText:@"Tip: Swipe from the left edge to disconnect from your PC"];',
         '    [_tipLabel setText:@"轻点悬浮按钮打开控制中心，向右轻扫左边缘可退出"];')
    edit(stream, '    [self.view addSubview:_tipLabel];\n}', '''    [self.view addSubview:_tipLabel];
#if !TARGET_OS_TV
    _scrollView.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    [self jrcAddStreamControls];
#endif
}

#if !TARGET_OS_TV
#include "JavaRemoteStreamControls.inc"
#endif''')
    edit(stream, '    if (parent == nil) {\n        [_controllerSupport cleanup];',
         '''    if (parent == nil) {
#if !TARGET_OS_TV
        [self jrcStopStreamControls];
        self.navigationController.interactivePopGestureRecognizer.enabled = _jrcPopEnabled;
#endif
        [_controllerSupport cleanup];''')
    edit(stream, '- (void) returnToMainFrame {', '''- (void) returnToMainFrame {
#if !TARGET_OS_TV
    if (_jrcClosing) return;
    [self jrcStopStreamControls];
    if (self.presentedViewController) [self dismissViewControllerAnimated:NO completion:nil];
#endif''')
    edit(stream, '- (void)applicationWillResignActive:(NSNotification *)notification {',
         '''- (void)applicationWillResignActive:(NSNotification *)notification {
#if !TARGET_OS_TV
    _jrcInactive = YES;
    if (_jrcRecoveryClient || (self.streamConfig.jrRecovering && !_jrcReady && !_jrcEnded)) {
        [self returnToMainFrame];
        return;
    }
    _jrcLive.queued = false;
    [self jrcSendSessionMode];
    [self jrcStopTextSync];
    [self jrcSyncStreamInput];
#endif''')
    edit(stream, '- (void)applicationDidBecomeActive:(NSNotification *)notification {',
         '''- (void)applicationDidBecomeActive:(NSNotification *)notification {
#if !TARGET_OS_TV
    _jrcInactive = NO;
    [self jrcSendSessionMode];
    [self jrcSyncStreamInput];
#endif''')
    for start in ('- (void)edgeSwiped {', '- (void) streamExitRequested {'):
        original = stock(stream)
        fragment = original[original.index(start):original.index('\n}', original.index(start))]
        edit(stream, fragment, start + '''
#if TARGET_OS_TV
    [self returnToMainFrame];
#else
    ''' + ('if (_exitSwipeRecognizer.state == UIGestureRecognizerStateEnded) ' if 'edgeSwiped' in start else '') +
             '''[self jrcConfirmLeave];
#endif''')
    edit(stream, '        if (self->_settings.statsOverlay) {', '        if (TARGET_OS_TV && self->_settings.statsOverlay) {')
    edit(stream, '- (void)connectionStatusUpdate:(int)status {', '''- (void)connectionStatusUpdate:(int)status {
#if !TARGET_OS_TV
    dispatch_async(dispatch_get_main_queue(), ^{ self->_jrcPoor = (status == CONN_STATUS_POOR); });
    return;
#endif''')
    edit(stream, '''- (void) videoContentShown {
    [_spinner stopAnimating];
    [self.view setBackgroundColor:[UIColor blackColor]];
}''', '''- (void) videoContentShown {
    dispatch_async(dispatch_get_main_queue(), ^{
        [self->_spinner stopAnimating];
        self.view.backgroundColor = UIColor.blackColor;
#if !TARGET_OS_TV
        if (!self->_jrcEnded && !self->_jrcClosing && !self->_jrcReady) [self jrcStartStreamControls];
#endif
    });
}''')
    edit(stream, '    return [GCMouse mice].count > 0;', '    return NO; // Use UIKit pointer routing on iPad.')
    # Termination callbacks run off the main thread. Stop polling before showing
    # a terminal error, even if a disconnect confirmation / display sheet is open.
    for start in ('- (void)connectionTerminated:', '- (void) stageFailed:', '- (void) launchFailed:'):
        original = stock(stream)
        first = original.index(start)
        last = original.index('        // Allow the display to go to sleep now', first)
        fragment = original[first:last]
        edit(stream, fragment, fragment + '''#if !TARGET_OS_TV
        if (self->_jrcClosing) return;
        [self jrcSuspendStreamControls];
        if (self.presentedViewController) [self dismissViewControllerAnimated:NO completion:nil];
#endif
''')

    terminated = original.index('- (void)connectionTerminated:')
    before = original[terminated:original.index('        // Allow the display to go to sleep now', terminated)]
    guard = before + '#if !TARGET_OS_TV\n        if (self->_jrcClosing) return;\n'
    edit(stream, guard, guard + '        if ([self jrcTryRecovery:errorCode]) return;\n')
    manager = 'Limelight/Stream/StreamManager'
    for anchor in ('    NSString* pairStatus = [serverInfoResp getStringTag:@"PairStatus"];',
                   '    HttpResponse* launchResp = [[HttpResponse alloc] init];',
                   '    HttpResponse* resumeResp = [[HttpResponse alloc] init];'):
        edit(manager + '.m', anchor, ('    if (self.cancelled) return;\n' if 'pairStatus' in anchor
                                      else '    if (self.cancelled) return NO;\n') + anchor)
    for old, new in {
        'Starting %@...': '正在连接 %@…',
        '%s in progress...': '正在连接 · %s',
        'Connection Error': '连接异常', 'Connection Failed': '连接失败',
        'Connection Terminated': '连接已断开', 'OK': '好',
        'No video received from host.': '没有收到主机的视频数据。',
        'Your network connection isn\'t performing well. Reduce your video bitrate setting or try a faster connection.':
            '当前网络不稳定，请降低码率或检查 Tailscale 连接。',
        r'The connection was terminated\n\nError code: %@': '远程连接已结束，错误代码 %@',
        '%s failed with error %d': '连接阶段 %s 失败，错误代码 %d',
        r'\n\nCheck your firewall and port forwarding rules for port(s):\n%s': r'\n\n请检查防火墙是否允许以下端口通过 Tailscale 连接。\n%s',
    }.items():
        files[stream] = files[stream].replace('@"' + old + '"', '@"' + new + '"')
    edit(manager + '.m', '@"Failed to connect to PC"', '@"无法连接主机，请检查两端的 Tailscale 状态。"')
    edit(manager + '.m', '@"Device not paired to PC"', '@"设备配对已失效。请返回工作台重新连接。"')
    stat_method = '- (BOOL)jrcVideoStats:(video_stats_t *)stats codec:(NSString **)codec'
    edit(manager + '.h', '- (NSString*) getStatsOverlayText;', '- (NSString*) getStatsOverlayText;\n' + stat_method + ';')
    edit(manager + '.m', '- (NSString*) getStatsOverlayText {', stat_method + ''' {
    if (![_connection getVideoStats:stats]) return NO;
    *codec = [_connection getActiveCodecName];
    return YES;
}

- (NSString*) getStatsOverlayText {''')
    edit(manager + '.m', '        VideoDecoderRenderer* renderer = ', '        if (self.cancelled) return;\n        VideoDecoderRenderer* renderer = ')
    edit(manager + '.m', '    [_connection terminate];', '''    // The control-stream telemetry getters are valid only until
    // LiStopConnection. Queue shutdown behind the main-thread UI teardown.
    if (![NSThread isMainThread]) {
        dispatch_async(dispatch_get_main_queue(), ^{ [self stopStream]; });
        return;
    }
    if (self.cancelled) return;
    [self cancel];
    [_connection cancel];
    [_connection terminate];''')
    edit(manager + '.m', '    id<ConnectionCallbacks> _callbacks;', '    __weak id<ConnectionCallbacks> _callbacks;')
    edit('Limelight/Stream/VideoDecoderRenderer.m', '    id<ConnectionCallbacks> _callbacks;',
         '    __weak id<ConnectionCallbacks> _callbacks;')
    connection = 'Limelight/Stream/Connection.m'
    files['Limelight/Stream/JavaRemoteConnection.inc'] = (HERE / 'JavaRemoteConnection.inc').read_text(encoding='utf-8')
    edit(connection, '    SERVER_INFORMATION _serverInfo;', '''    VideoDecoderRenderer *_jrRenderer;
    __weak id<ConnectionCallbacks> _jrListener;
    SERVER_INFORMATION _serverInfo;''')
    edit(connection, 'static id<ConnectionCallbacks> _callbacks;', 'static __weak id<ConnectionCallbacks> _callbacks;')
    edit(connection, '    renderer = myRenderer;\n    _callbacks = callbacks;',
         '    _jrRenderer = myRenderer;\n    _jrListener = callbacks;')
    original = stock(connection)
    edit(connection, original[original.index('-(void) terminate'):original.index('-(id) initWithConfig:')],
         '#include "JavaRemoteConnection.inc"\n\n')
    edit(connection, original[original.index('-(void) main'):original.index('@end', original.index('-(void) main'))], '')
    edit(connection, original[original.index('    // Use a lock to ensure'):original.index('    NSString *rawAddress')],
         '''    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        initLock = [[NSLock alloc] init];
        videoStatsLock = [[NSLock alloc] init];
    });

''')
    # Capture the recipient while common still owns this connection. Never
    # dereference the global listener from a delayed termination callback.
    edit(connection, '    [_callbacks connectionTerminated: errorCode];', '''    __weak id<ConnectionCallbacks> recipient = _callbacks;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        [recipient connectionTerminated:errorCode];
    });''')
    edit(connection, 'static int audioFrameSize;', '''static int audioFrameSize;
static SDL_atomic_t jrAudioStopping;
static void JRStopAudio(void) { SDL_AtomicSet(&jrAudioStopping, 1); }''')
    edit(connection, '    SDL_PauseAudioDevice(audioDevice, 0);',
         '    SDL_AtomicSet(&jrAudioStopping, 0);\n    SDL_PauseAudioDevice(audioDevice, 0);')
    edit(connection, '    _arCallbacks.init = ArInit;', '    _arCallbacks.init = ArInit;\n    _arCallbacks.stop = JRStopAudio;')
    edit(connection, '''        while (SDL_GetQueuedAudioSize(audioDevice) / audioFrameSize > 10) {
            SDL_Delay(1);
        }''','''        // Route changes and background suspension can stop SDL consuming
        // audio. Drop a stale sample instead of blocking teardown indefinitely.
        for (unsigned waits = 0; ; ++waits) {
            if (SDL_AtomicGet(&jrAudioStopping)) return;
            if (SDL_GetQueuedAudioSize(audioDevice) / audioFrameSize <= 10) break;
            if (waits >= 25) return;
            SDL_Delay(1);
        }''')
    absolute = 'Limelight/Input/AbsoluteTouchHandler.m'
    edit(absolute, '    StreamView* view;', '    __weak StreamView* view;')
    edit(absolute, '    // Raise the left click and start a right click',
         '    if (!view.userInteractionEnabled || !lastTouchDown) return;\n    // Raise the left click and start a right click')
    edit(absolute, '        // Left button up on finger up', '''        if (!lastTouchDown) return;
        lastTouchDown = nil;
        // Left button up on finger up''')
    edit('Limelight/Input/RelativeTouchHandler.m', '    UIView* view;', '    __weak UIView* view;')
    patch_input(stock, edit)
    patch_live_renderer(files, edit)


def patch_input(stock, edit):
    view = 'Limelight/Input/StreamView.m'
    contents = stock(view)
    edit(view, '    return LiSendPenEvent(type, LI_TOOL_TYPE_PEN, 0, location.x / videoSize.width, location.y / videoSize.height,',
         '    int result = LiSendPenEvent(type, LI_TOOL_TYPE_PEN, 0, location.x / videoSize.width, location.y / videoSize.height,')
    edit(view, '    [self getTiltFromAltitudeAngle:event.altitudeAngle]) != LI_ERR_UNSUPPORTED;', """    [self getTiltFromAltitudeAngle:event.altitudeAngle]);
    if (result == 0 && type == LI_TOUCH_EVENT_DOWN) jrPenDown = YES;
    if (type == LI_TOUCH_EVENT_UP || type == LI_TOUCH_EVENT_CANCEL) jrPenDown = NO;
    return result != LI_ERR_UNSUPPORTED;""")
    edit('Limelight/Input/StreamView.h', '- (void) showOnScreenControls;', '''- (void) showOnScreenControls;
- (void)jrcToggleKeyboard;
- (void)jrcSuspendInput;''')
    edit(view, '    NSMutableSet* keysDown;', '''    NSMutableSet* keysDown;
    BOOL jrPenDown;
    NSMutableDictionary<NSNumber *, UIPress *> *heldKeys;''')
    edit(view, '    keysDown = [[NSMutableSet alloc] init];',
         '    heldKeys = [NSMutableDictionary dictionary];\n    keysDown = [[NSMutableSet alloc] init];')
    # UIKit hit testing routes mouse / trackpad events between the desktop and
    # floating controls. Do not subscribe to process-wide gamepad or X1 events.
    begin = contents.index('    onScreenControls = [[OnScreenControls alloc]')
    end = contents.index('    if (@available(iOS 13.4, *)) {', begin)
    edit(view, contents[begin:end], '    // UIKit handles desktop pointers on iPad.\n')
    edit(view, '    x1mouse = [[X1Mouse alloc] init];', '#if TARGET_OS_TV\n    x1mouse = [[X1Mouse alloc] init];')
    edit(view, '        [x1mouse start];\n    }', '        [x1mouse start];\n    }\n#endif')
    for result, spaces in (('YES', 12), ('', 12), ('nil', 4)):
        guard = indent('''if (@available(iOS 14.0, *)) {
    if ([GCMouse current] != nil) {
        // We'll handle this with GCMouse. Do nothing here.
        return''' + (f' {result}' if result else '') + ''';
    }
}''', ' ' * spaces)
        edit(view, guard, '    if (!self.userInteractionEnabled) return nil;' if result == 'nil' else '')
    # Reuse the stock keyboard's complete accessory row from both the gesture
    # and the explicit button, maintaining just one input field and responder.
    start = contents.index('        if ([[event allTouches] count] == 3) {')
    end = contents.index('\n        }\n    }\n}', start)
    keyboard = indent(dedent(contents[contents.index('            if (isInputingText)', start):end]
                             .replace('\n#', '\n            #')), '    ')
    edit(view, contents[start:end + len('\n        }\n    }\n}')], '''        if ([[event allTouches] count] == 3) [self jrcToggleKeyboard];
    }
}

- (void)jrcToggleKeyboard {
    if (!self.userInteractionEnabled) return;
''' + keyboard + '''
}

- (void)jrcSuspendInput {
    extern void LiJavaRemoteCancelText(void);
    LiJavaRemoteCancelText();
    if (jrPenDown) {
        LiSendPenEvent(LI_TOUCH_EVENT_CANCEL, LI_TOOL_TYPE_PEN, 0, 0, 0, 0, 0, 0, 0, 0);
        jrPenDown = NO;
    }
    if (!self.userInteractionEnabled) return;
    [keyInputField resignFirstResponder];
    [self resignFirstResponder];
    [interactionTimer invalidate];
    interactionTimer = nil;
    [interactionDelegate userInteractionEnded];
    for (UIPress *press in heldKeys.allValues) [KeyboardSupport sendKeyEventForPress:press down:NO];
    [heldKeys removeAllObjects];
    [touchHandler touchesCancelled:[NSSet set] withEvent:nil];
    if (lastMouseButtonMask) {
        for (int i = BUTTON_LEFT; i <= BUTTON_X2; i++) LiSendMouseButtonEvent(BUTTON_ACTION_RELEASE, i);
        lastMouseButtonMask = 0;
    }
    self.userInteractionEnabled = NO;
}

- (void)pressesCancelled:(NSSet<UIPress *> *)presses withEvent:(UIPressesEvent *)event {
    [self pressesEnded:presses withEvent:event];
}''')
    edit(view, '    id<UserInteractionDelegate> interactionDelegate;', '    __weak id<UserInteractionDelegate> interactionDelegate;')
    for state, down in (('Began', 'YES'), ('Ended', 'NO')):
        anchor = f'- (void)presses{state}:(NSSet<UIPress *> *)presses withEvent:(UIPressesEvent *)event {{'
        edit(view, anchor, anchor + '\n    if (!self.userInteractionEnabled) return;')
        command = f'            if ([KeyboardSupport sendKeyEventForPress:press down:{down}]) {{'
        edit(view, command, command + '''
                NSNumber *key = press.key ? @(press.key.keyCode) : @(-1 - (NSInteger)press.type);
                ''' + ('heldKeys[key] = press;' if down == 'YES' else '[heldKeys removeObjectForKey:key];'))
    edit(view, '- (void)textFieldDidEndEditing:(UITextField *)textField {', '''- (void)textFieldDidEndEditing:(UITextField *)textField {
    isInputingText = false;''')
    # LiSend* already queues reliable packets. Enqueue committed text and both
    # halves of a software keypress in order on the UI thread. Otherwise delayed
    # GCD work could inject additional input after switching to watch mode.
    start = contents.index('    NSString* inputText = textField.text;')
    end = contents.index('    // Reset text field back to known state', start)
    edit(view, contents[start:end], '''    if (!self.userInteractionEnabled || textField.markedTextRange) return;
    NSString *text = textField.text;
    if (!text.length) {
        LiSendKeyboardEvent(0x08, KEY_ACTION_DOWN, 0);
        LiSendKeyboardEvent(0x08, KEY_ACTION_UP, 0);
    } else {
        if ([text hasPrefix:@"0"]) text = [text substringFromIndex:1];
        struct KeyEvent key = {0};
        if (text.length == 1)
            key = [KeyboardSupport translateKeyEvent:[text characterAtIndex:0] withModifierFlags:0];
        if (key.keycode) [self sendLowLevelEvent:key];
        else if (text.length) {
            NSData *data = [text dataUsingEncoding:NSUTF8StringEncoding];
            if (data.length && data.length <= INT_MAX) LiSendUtf8TextEvent(data.bytes, (unsigned int)data.length);
        }
    }

''')
    start = contents.index('    dispatch_async(', contents.index('- (void)sendLowLevelEvent:'))
    end = contents.index('\n}', start)
    edit(view, contents[start:end], '''    if (!self.userInteractionEnabled) return;
    if (event.modifier) LiSendKeyboardEvent(event.modifierKeycode, KEY_ACTION_DOWN, event.modifier);
    LiSendKeyboardEvent2(event.keycode, KEY_ACTION_DOWN, event.modifier, SS_KBE_FLAG_NON_NORMALIZED);
    LiSendKeyboardEvent2(event.keycode, KEY_ACTION_UP, event.modifier, SS_KBE_FLAG_NON_NORMALIZED);
    if (event.modifier) LiSendKeyboardEvent(event.modifierKeycode, KEY_ACTION_UP, event.modifier);''')
    for signature in (
        '- (void)toolbarButtonClicked:(UIButton *)sender {',
        '- (void)touchesBegan:(NSSet *)touches withEvent:(UIEvent *)event {',
        '- (void)touchesMoved:(NSSet *)touches withEvent:(UIEvent *)event {',
        '- (void)touchesEnded:(NSSet *)touches withEvent:(UIEvent *)event {',
        '- (void)touchesCancelled:(NSSet *)touches withEvent:(UIEvent *)event {',
        '- (void)mouseWheelMovedContinuous:(UIPanGestureRecognizer *)gesture {',
        '- (void)mouseWheelMovedDiscrete:(UIPanGestureRecognizer *)gesture {',
        '- (void)sendStylusHoverEvent:(UIHoverGestureRecognizer*)gesture API_AVAILABLE(ios(13.0)) {',
    ):
        edit(view, signature, signature + '\n    if (!self.userInteractionEnabled) return;')
    edit(view, '    // This method is called when the "Return" key is pressed.',
         '    if (!self.userInteractionEnabled) return NO;')
    edit(view, '- (BOOL)canBecomeFirstResponder {\n    return YES;', '- (BOOL)canBecomeFirstResponder {\n    return self.userInteractionEnabled;')
    edit(view, '    NSString *charset = ', '    if (!self.userInteractionEnabled) return @[];\n    NSString *charset = ')


def patch_live_renderer(files, edit):
    """Reconfigure the existing decoder's geometry and display clock on main."""
    method = '- (void)jrcApplyWidth:(int)width height:(int)height fps:(int)fps'
    for name, anchor in (('VideoDecoderRenderer', '- (void)start;'),
                         ('StreamManager', '- (void) stopStream;'),
                         ('Connection', '-(void) terminate;')):
        edit(f'Limelight/Stream/{name}.h', anchor, method + ';\n' + anchor)
    edit('Limelight/Stream/StreamManager.m', '- (void) stopStream', method + """ {
    if (!self.cancelled) [_connection jrcApplyWidth:width height:height fps:fps];
}

- (void) stopStream""")
    edit('Limelight/Input/StreamView.h', '- (void)jrcToggleKeyboard;',
         '- (void)jrcSetAspectRatio:(float)ratio;\n- (void)jrcToggleKeyboard;')
    edit('Limelight/Input/StreamView.m', '- (CGSize) getVideoAreaSize {', """- (void)jrcSetAspectRatio:(float)ratio {
    streamAspectRatio = ratio;
#if !TARGET_OS_TV
    if (@available(iOS 13.4, *)) {
        for (id<UIInteraction> item in self.interactions) {
            if ([item isKindOfClass:UIPointerInteraction.class]) [(UIPointerInteraction *)item invalidate];
        }
    }
#endif
}

- (CGSize) getVideoAreaSize {""")

    # Moonlight rebuilds the format description on every IDR. Keep that path
    # and its display layer. Reuse the initial layout and pacing rules in place.
    renderer = 'Limelight/Stream/VideoDecoderRenderer.m'
    source = files[renderer]
    start = source.index('    // Ensure the AVSampleBufferDisplayLayer is sized')
    end = source.index('    // Hide the layer until', start)
    layout = source[start:end]
    link = source.index('    [_displayLink addToRunLoop:')
    pacing = source[source.index('    if (@available(', source.index('- (void)start\n')):link]
    edit(renderer, layout, '    [self jrcLayoutLayer];\n\n')
    edit(renderer, pacing, '    [self jrcUpdatePacing];\n')
    edit(renderer, 'forMode:NSDefaultRunLoopMode];', 'forMode:NSRunLoopCommonModes];')
    edit(renderer, '- (void)reinitializeDisplayLayer', f"""- (void)jrcLayoutLayer {{
{layout.rstrip()}
}}

- (void)jrcUpdatePacing {{
{pacing.rstrip()}
}}

{method} {{
    NSAssert(NSThread.isMainThread, @"Live format must run on the UI thread");
    float ratio = (float)width / (float)height;
    if (ratio != _streamAspectRatio) {{
        _streamAspectRatio = ratio;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        [self jrcLayoutLayer];
        [_view jrcSetAspectRatio:ratio];
        [CATransaction commit];
    }}
    if (frameRate != fps) {{
        frameRate = fps;
        [self jrcUpdatePacing];
    }}
}}

- (void)reinitializeDisplayLayer""")
