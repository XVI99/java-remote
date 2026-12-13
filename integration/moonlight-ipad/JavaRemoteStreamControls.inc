// All UIKit state and rate decisions live on the main queue. The only paths
// that enable remote input are first video, resume, and leaving the panel.
- (void)jrcSyncStreamInput {
    BOOL enable = _jrcReady && _jrcLayoutReady && !_jrcClosing && !_jrcInactive && !_jrcWatchOnly &&
        _jrcPanel.hidden && !self.presentedViewController &&
        UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
    if (!enable) {
        [self jrcCancelPendingPaste];
        [_streamView jrcSuspendInput];
        return;
    }
    if (_streamView.userInteractionEnabled) return;
    _streamView.userInteractionEnabled = YES;
    if (!_jrcInputConfigured) {
        [_streamView setupStreamView:nil interactionDelegate:self config:self.streamConfig];
        _jrcInputConfigured = YES;
    }
    [_streamView becomeFirstResponder];
}

- (void)jrcSendSessionMode {
    if (!_jrcReady || _jrcEnded || _jrcClosing) return;
    BOOL control = _jrcLayoutReady && !_jrcInactive && !_jrcWatchOnly &&
        UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
    LiSendJavaRemoteMode(control ? 1 : 0);
    _jrcModeSent = CACurrentMediaTime();
}

- (void)jrcStartStreamControls {
    _jrcStartTime = CACurrentMediaTime();
    _jrcReady = YES;
    _jrcHandle.accessibilityLabel = @"控制中心";
    _jrcRateSupported = LiJavaRemoteRateSupported() != 0;
    _jrcRate.minimum = LiJavaRemoteMinimumRate();
    if (_jrcRate.automatic && self.streamConfig.jrRecovering)
        _jrcRate.target = MAX(_jrcRate.minimum, MIN(1000, self.streamConfig.jrResumeRate));
    [self jrcSetBudget:self.streamConfig.bitRate];
    [self jrcBeginDesktop];
    if (!_jrcLayoutReady) [self jrcSendSessionMode];
    [self jrcSyncStreamInput];
    [self jrcRevealHandle];
    [self jrcUpdateStats];
    __weak typeof(self) weakSelf = self;
    _statsUpdateTimer = [NSTimer scheduledTimerWithTimeInterval:1 repeats:YES block:^(NSTimer *timer) {
        [weakSelf jrcUpdateStats];
    }];
}

- (void)jrcSuspendStreamControls {
    if (_jrcEnded) return;
    _jrcEnded = YES;
    _jrcReady = NO;
    [_statsUpdateTimer invalidate];
    _statsUpdateTimer = nil;
    [_jrcFoldTimer invalidate];
    _jrcHandle.hidden = _jrcPanel.hidden = _jrcBackdrop.hidden = _jrcHUD.hidden = YES;
    _exitSwipeRecognizer.enabled = NO;
    [self jrcSyncStreamInput];
    [self jrcEndDesktop];
}

- (void)jrcStopStreamControls {
    if (_jrcClosing) return;
    _jrcClosing = YES;
    [self jrcStopRecovery];
    [self jrcSuspendStreamControls];
}

- (void)jrcConfirmLeave {
    if (_jrcClosing || self.presentedViewController) return;
    [_streamView jrcSuspendInput];
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"断开远程连接？"
        message:@"将返回工作台。Windows 上的应用会继续运行。" preferredStyle:UIAlertControllerStyleAlert];
    __weak typeof(self) weakSelf = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:^(UIAlertAction *action) {
        [weakSelf jrcResumeAfterAlert];
    }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"断开连接" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        [weakSelf returnToMainFrame];
    }]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)jrcResumeAfterAlert {
    if (self.presentedViewController) {
        [self dismissViewControllerAnimated:YES completion:^{ [self jrcSyncStreamInput]; }];
    } else {
        [self jrcSyncStreamInput];
    }
}

// Snap to the nearest safe-area edge and preserve the relative position
// when the iPad rotates or its window is resized.
- (CGRect)jrcHandleTravel {
    CGRect safe = self.view.safeAreaLayoutGuide.layoutFrame;
    return CGRectMake(CGRectGetMinX(safe) + 32, CGRectGetMinY(safe) + 32,
                      MAX(1, safe.size.width - 64), MAX(1, safe.size.height - 64));
}

- (void)jrcPlaceHandle {
    CGRect travel = [self jrcHandleTravel];
    CGFloat x = _jrcEdge == UIRectEdgeLeft ? 0 : _jrcEdge == UIRectEdgeRight ? 1 : _jrcFraction;
    CGFloat y = _jrcEdge == UIRectEdgeTop ? 0 : _jrcEdge == UIRectEdgeBottom ? 1 : _jrcFraction;
    CGPoint center = CGPointMake(travel.origin.x + x * travel.size.width, travel.origin.y + y * travel.size.height);
    if (_jrcFolded) {
        center.x += _jrcEdge == UIRectEdgeLeft ? -22 : _jrcEdge == UIRectEdgeRight ? 22 : 0;
        center.y += _jrcEdge == UIRectEdgeTop ? -22 : _jrcEdge == UIRectEdgeBottom ? 22 : 0;
    }
    _jrcHandle.center = center;
    _jrcHandle.alpha = _jrcFolded ? 0.48 : 1;
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    if (!_jrcDragging) [self jrcPlaceHandle];
}

- (void)jrcRevealHandle {
    [_jrcFoldTimer invalidate];
    _jrcFolded = NO;
    [UIView animateWithDuration:UIAccessibilityIsReduceMotionEnabled() ? 0 : 0.2
                          delay:0 options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                     animations:^{ [self jrcPlaceHandle]; } completion:nil];
    if (!_jrcReady || !_jrcPanel.hidden || _jrcDragging || UIAccessibilityIsVoiceOverRunning()) return;
    __weak typeof(self) weakSelf = self;
    _jrcFoldTimer = [NSTimer scheduledTimerWithTimeInterval:4 repeats:NO block:^(NSTimer *timer) {
        typeof(self) owner = weakSelf;
        if (!owner || owner->_jrcDragging || owner->_jrcHandle.highlighted) return;
        owner->_jrcFolded = YES;
        [UIView animateWithDuration:UIAccessibilityIsReduceMotionEnabled() ? 0 : 0.25
                         animations:^{ [owner jrcPlaceHandle]; }];
    }];
}

- (void)jrcMoveHandle:(UIPanGestureRecognizer *)pan {
    if (pan.state == UIGestureRecognizerStateBegan) {
        [_jrcFoldTimer invalidate];
        _jrcDragging = YES;
        _jrcFolded = NO;
        _jrcHandle.alpha = 1;
    }
    CGRect travel = [self jrcHandleTravel];
    CGPoint p = [pan locationInView:self.view];
    CGFloat x = MIN(travel.size.width, MAX(0, p.x - travel.origin.x));
    CGFloat y = MIN(travel.size.height, MAX(0, p.y - travel.origin.y));
    _jrcHandle.center = CGPointMake(travel.origin.x + x, travel.origin.y + y);
    if (pan.state == UIGestureRecognizerStateChanged || pan.state == UIGestureRecognizerStateBegan) return;
    _jrcDragging = NO;
    if (MIN(x, travel.size.width - x) < MIN(y, travel.size.height - y)) {
        _jrcEdge = x < travel.size.width / 2 ? UIRectEdgeLeft : UIRectEdgeRight;
        _jrcFraction = y / travel.size.height;
    } else {
        _jrcEdge = y < travel.size.height / 2 ? UIRectEdgeTop : UIRectEdgeBottom;
        _jrcFraction = x / travel.size.width;
    }
    [self jrcRevealHandle];
}

- (void)jrcOpenPanel {
    if (_jrcClosing || self.presentedViewController) return;
    if (!_jrcReady) {
        [self jrcConfirmLeave];
        return;
    }
    _jrcBackdrop.hidden = _jrcPanel.hidden = NO;
    _jrcHandle.hidden = YES;
    _exitSwipeRecognizer.enabled = NO;
    [_jrcFoldTimer invalidate];
    [self jrcSyncStreamInput];
    [self jrcUpdateStats];
    [self jrcShowSection];
    UIAccessibilityPostNotification(UIAccessibilityScreenChangedNotification, _jrcMode);
}

- (void)jrcClosePanel {
    if (!_jrcReady || _jrcClosing) return;
    _jrcBackdrop.hidden = _jrcPanel.hidden = YES;
    [self jrcApplyHUD];
    _jrcHandle.hidden = NO;
    _exitSwipeRecognizer.enabled = YES;
    if (self.presentedViewController.isBeingDismissed) {
        [self.presentedViewController.transitionCoordinator animateAlongsideTransition:nil
            completion:^(id<UIViewControllerTransitionCoordinatorContext> context) { [self jrcSyncStreamInput]; }];
    } else {
        [self jrcSyncStreamInput];
    }
    [self jrcRevealHandle];
    UIAccessibilityPostNotification(UIAccessibilityLayoutChangedNotification, _jrcHandle);
}

- (void)jrcShowSection {
    for (NSUInteger i = 0; i < _jrcPages.count; i++) {
        _jrcPages[i].hidden = i != _jrcSections.selectedSegmentIndex;
    }
    _jrcScroll.contentOffset = CGPointZero;
    [self jrcApplyHUD];
    if (_jrcReady) [self jrcUpdateStats];
}

- (void)jrcChangeMode {
    _jrcWatchOnly = _jrcMode.selectedSegmentIndex == 1;
    [self jrcSendSessionMode];
    if (_jrcWatchOnly) {
        _jrcTextSync.on = NO;
        [self jrcStopTextSync];
    }
    [NSUserDefaults.standardUserDefaults setBool:_jrcWatchOnly forKey:@"JRWatchOnly"];
    [self jrcSyncStreamInput];
    [self jrcUpdateStats];
}

- (void)jrcShowKeyboard {
    if (!_jrcReady || !_jrcLayoutReady || _jrcWatchOnly || _jrcClosing) return;
    [self jrcClosePanel];
    [_streamView jrcToggleKeyboard];
}

- (void)jrcPasteLocal {
    if (!_jrcReady || !_jrcLayoutReady || _jrcWatchOnly || _jrcInactive || _jrcClosing) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    if (!report || (report[@"sessionAccess"] && !JRClipGrant(report)) || _jrcCopying) return;
    if (JRClipV2(report)) {
        [self jrcExchangeClipboard:YES automatic:NO];
        return;
    }
    // Legacy host: read only in direct response to the explicit paste action.
    NSString *text = UIPasteboard.generalPasteboard.string;
    if (!_jrcReady || !_jrcLayoutReady || _jrcWatchOnly || _jrcInactive || _jrcClosing) return;
    NSData *data = [text dataUsingEncoding:NSUTF8StringEncoding];
    NSString *message = nil;
    if (!data.length) message = @"iPad 剪贴板没有可用的文本。";
    else if (data.length > INT_MAX) message = @"文本超过系统单次输入可用空间。";
    else if (LiSendUtf8TextEvent(data.bytes, (unsigned int)data.length) != 0) message = @"发送失败，请检查远程连接。";
    if (!message) {
        [self jrcClosePanel];
        return;
    }
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"粘贴到远端" message:message preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"知道了" style:UIAlertActionStyleDefault handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)jrcRequestCopy {
    if (_jrcReady && _jrcLayoutReady && !_jrcWatchOnly && !_jrcInactive && !_jrcClosing) [self jrcCopyRemoteText];
}

- (void)jrcSwitchDisplay:(UIButton *)source {
    if (_jrcReady && !_jrcClosing && !_jrcInactive) [self jrcChooseDisplay:source];
}

// The host applies a new budget atomically with the new encoder. Preserve the
// current congestion-control percentage, including any active network backoff.
- (void)jrcSetBudget:(int)kbps {
    if (kbps <= 0 || _jrcBudgetKbps == kbps) return;
    if (_jrcBudgetKbps && !_jrcRate.automatic)
        _jrcRate.target = JRManualPermille(_jrcBitrate.value, kbps);
    _jrcBudgetKbps = kbps;
    float maximum = kbps / 1000.0;
    _jrcBitrate.minimumValue = 0;
    _jrcBitrate.maximumValue = maximum;
    _jrcBitrate.minimumValue = MIN(maximum, MAX(1, ceil(kbps / 500.0) / 10));
    _jrcBitrate.value = kbps * _jrcRate.target / 1000000.0;
}

- (void)jrcToggleAutomatic {
    if (!_jrcReady || !_jrcRateSupported) return;
    if (_jrcAuto.on) {
        JRUseAutomaticRate(&_jrcRate, LiJavaRemoteLossReport());
        [NSUserDefaults.standardUserDefaults setBool:YES forKey:@"JRAutoBitrate"];
    } else {
        _jrcRate.automatic = false;
        _jrcBitrate.value = _jrcBudgetKbps * _jrcRate.target / 1000000.0;
        [self jrcManualRate];
    }
    [self jrcUpdateStats];
}

- (void)jrcChoosePreset {
    NSInteger index = _jrcPresets.selectedSegmentIndex;
    if (index < 0) return;
    _jrcBitrate.value = [@[@8, @14, @30][index] floatValue];
    [self jrcManualRate];
}

- (void)jrcManualRate {
    if (!_jrcReady || !_jrcRateSupported || _jrcBudgetKbps <= 0) return;
    _jrcAuto.on = NO;
    _jrcRate.automatic = false;
    _jrcBitrate.value = roundf(_jrcBitrate.value * 2) / 2;
    _jrcRate.target = JRManualPermille(_jrcBitrate.value, _jrcBudgetKbps);
    NSUserDefaults *prefs = NSUserDefaults.standardUserDefaults;
    if ([prefs boolForKey:@"JRAutoBitrate"] || [prefs doubleForKey:@"JRBitrateMbps"] != _jrcBitrate.value) {
        [prefs setDouble:_jrcBitrate.value forKey:@"JRManualBitrateMbps"];
        [prefs setDouble:_jrcBitrate.value forKey:@"JRBitrateMbps"];
        [prefs setBool:NO forKey:@"JRAutoBitrate"];
    }
    [self jrcUpdateStats];
}

- (void)jrcUpdateRate:(NSDictionary *)report now:(CFTimeInterval)now rtt:(int)rtt jitter:(int)jitter {
    // UI actions also refresh this view. Sample cumulative counters only
    // once per telemetry interval, independently of panel visibility.
    if (!_jrcInactive && now - _jrcLinkAt >= 0.95) {
        _jrcLinkAt = now;
        LiJavaRemoteGetLinkStats(&_jrcVideoPackets, &_jrcFecRecovered, &_jrcFecFailed);
        if (_jrcRateSupported)
            JRObserveLink(&_jrcRate, now, _jrcVideoPackets, _jrcFecRecovered, _jrcFecFailed, rtt, jitter);
    }
    if (_jrcRateSupported && !_jrcInactive) {
        JRSampleRate(&_jrcRate, now, LiJavaRemoteLossReport(), rtt, jitter);
        if (!_jrcBitrate.tracking && JRRateDue(&_jrcRate, now)) {
            _jrcRate.triedAt = now;
            _jrcRateFailed = LiSendJavaRemoteRate((uint16_t)_jrcRate.target) != 0;
            if (!_jrcRateFailed) {
                _jrcRate.sentAt = now;
                _jrcRate.lastSent = _jrcRate.target;
            }
        }
    }
    double target = [report[@"encoderKbps"] doubleValue] / 1000;
    if (_jrcRate.automatic && !_jrcBitrate.tracking)
        _jrcBitrate.value = _jrcBudgetKbps * _jrcRate.target / 1000000.0;
    _jrcRateValue.text = _jrcRate.automatic
        ? (target > 0 ? [NSString stringWithFormat:@"编码目标  %.1f Mbps", target] : @"等待编码目标反馈")
        : [NSString stringWithFormat:@"手动目标  %.1f Mbps", _jrcBitrate.value];
    _jrcPresets.selectedSegmentIndex = UISegmentedControlNoSegment;
    for (NSInteger i = 0; i < 3; i++) {
        float value = [@[@8, @14, @30][i] floatValue];
        [_jrcPresets setEnabled:_jrcRateSupported && value >= _jrcBitrate.minimumValue &&
            value <= _jrcBitrate.maximumValue forSegmentAtIndex:i];
        if (!_jrcRate.automatic && fabs(_jrcBitrate.value - value) < 0.01) _jrcPresets.selectedSegmentIndex = i;
    }
    _jrcAuto.enabled = _jrcRateSupported;
    _jrcBitrate.enabled = _jrcRateSupported && _jrcBitrate.maximumValue > _jrcBitrate.minimumValue;
    if (!_jrcRateSupported) _jrcRateHint.text = @"主机未提供实时码率调节，请在工作台更改后重新连接。";
    else if (_jrcRateFailed) _jrcRateHint.text = @"码率请求发送失败，正在重试。";
    else if (_jrcRate.lastSent != _jrcRate.target) _jrcRateHint.text = @"等待发送最新码率目标…";
    else _jrcRateHint.text = [NSString stringWithFormat:@"本次可调 %.1f – %.1f Mbps。手动选择的码率下次仍会使用。", _jrcBitrate.minimumValue, _jrcBitrate.maximumValue];
}

- (void)jrcUpdatePrivacy:(NSDictionary *)privacy {
    BOOL authorized = [privacy[@"authorized"] boolValue];
    NSString *phase = privacy[@"phase"];
    BOOL on = [phase isEqualToString:@"on"];
    BOOL off = [phase isEqualToString:@"off"];
    BOOL failed = [phase isEqualToString:@"failed"];
    if (privacy) _jrcPrivacyClear = off || failed || (!authorized && [phase isEqual:@"unknown"]);
    if (_jrcPrivacyDeadline) {
        if (!authorized || (_jrcRequestOn ? on : off)) {
            _jrcPrivacyDeadline = 0;
        } else if (CACurrentMediaTime() >= _jrcPrivacyDeadline) {
            _jrcPrivacyDeadline = 0;
            _jrcPrivacyNotice = @"主机未确认请求，请核对当前状态后重试。";
        }
    }
    // A successful send is not proof of physical screen coverage.
    _jrcPrivacy.on = authorized && on;
    NSDictionary *report = [self jrcDesktopReport];
    BOOL waitingForControl = report[@"sessionAccess"] && !report[@"textScope"];
    _jrcPrivacy.enabled = _jrcLayoutReady && !waitingForControl && _jrcReady && !_jrcWatchOnly && !_jrcInactive && !_jrcPrivacyDeadline &&
        authorized && (on || off || failed);
    NSString *state = @{@"on":@"已开启", @"off":@"已关闭", @"starting":@"正在开启", @"stopping":@"正在关闭",
                        @"failed":@"开启失败"}[phase ?: @""] ?: @"遮挡状态待确认";
    if (!privacy || !privacy[@"authorized"]) state = @"尚未收到主机的有效状态";
    else if (waitingForControl && !_jrcWatchOnly) state = @"等待主机确认控制模式";
    else if (!authorized) state = @"主机未授权本次连接";
    else if (_jrcPrivacyDeadline) state = @"等待主机确认";
    if (_jrcWatchOnly) state = [state stringByAppendingString:@" · 观看模式只读"];
    if (_jrcPrivacyNotice && authorized && !(_jrcRequestOn ? on : off))
        state = [NSString stringWithFormat:@"%@\n%@", state, _jrcPrivacyNotice];
    _jrcPrivacyInfo.text = state;
    _jrcPrivacy.accessibilityValue = state;
}

- (void)jrcTogglePrivacy {
    _jrcRequestOn = _jrcPrivacy.on;
    [self jrcUpdatePrivacy:[self jrcDesktopReport][@"privacy"]];
    if (!_jrcPrivacy.enabled || _jrcPrivacy.on == _jrcRequestOn) return;
    _jrcPrivacyNotice = nil;
    if (LiSendJavaRemotePrivacyRequest(_jrcRequestOn ? 1 : 0) == 0)
        _jrcPrivacyDeadline = CACurrentMediaTime() + 6;
    else _jrcPrivacyNotice = @"未能发送隐私屏请求，请检查主机权限和版本。";
    [self jrcUpdatePrivacy:[self jrcDesktopReport][@"privacy"]];
}

- (BOOL)jrcHUDPreview {
    return !_jrcPanel.hidden && _jrcSections.selectedSegmentIndex == 2;
}

- (void)jrcApplyHUD {
    NSInteger value = MAX(0, MIN(100, lround(_jrcTransparency.value)));
    BOOL preview = [self jrcHUDPreview];
    _jrcHUD.hidden = !_jrcReady || _jrcClosing || (!_jrcStats.on && !_jrcPoor && !preview);
    // Only the independent backing view fades. Keep the glyphs and the stream opaque.
    _jrcHUDBackground.alpha = (100 - value) / 100.0;
    _jrcHUDPrimary.layer.shadowRadius = _jrcHUDDetail.layer.shadowRadius = value >= 50 ? 2 : 1.5;
    _jrcAlphaValue.text = [NSString stringWithFormat:@"%ld%%", (long)value];
    _jrcTransparency.accessibilityValue = _jrcAlphaValue.text;
    _jrcAlphaSteps.selectedSegmentIndex = value % 25 ? UISegmentedControlNoSegment : value / 25;
    if (_jrcHUDLeft.active != preview) {
        (preview ? _jrcHUDRight : _jrcHUDLeft).active = NO;
        (preview ? _jrcHUDLeft : _jrcHUDRight).active = YES;
    }
}

- (void)jrcAlphaChanged {
    [NSUserDefaults.standardUserDefaults setDouble:1 - round(_jrcTransparency.value) / 100.0
                                           forKey:@"JRStatsBackgroundOpacity"];
    [self jrcApplyHUD];
}

- (void)jrcAlphaPreset:(UISegmentedControl *)sender {
    if (sender.selectedSegmentIndex < 0) return;
    _jrcTransparency.value = sender.selectedSegmentIndex * 25;
    [self jrcAlphaChanged];
}

- (void)jrcStatsChanged {
    [NSUserDefaults.standardUserDefaults setBool:_jrcStats.on forKey:@"JRStatsVisible"];
    [self jrcUpdateStats];
}

- (void)jrcUpdateStats {
    if (!_jrcReady || _jrcClosing) return;
    if (!_jrcWatchOnly && !_jrcInactive && CACurrentMediaTime() - _jrcModeSent >= 3)
        [self jrcSendSessionMode];
    uint32_t rtt = 0, jitter = 0;
    BOOL measured = LiGetEstimatedRttInfo(&rtt, &jitter);
    CFTimeInterval now = CACurrentMediaTime();
    if (!_jrcPanel.hidden) {
        int elapsed = (int)MAX(0, now - _jrcStartTime);
        _jrcIdentity.text = [NSString stringWithFormat:@"%@  ·  %02d:%02d:%02d",
            self.streamConfig.jrHostName ?: @"远程电脑", elapsed/3600, (elapsed/60)%60, elapsed%60];
    }
    NSDictionary *report = [self jrcDesktopReport];
    [self jrcUpdateRate:report now:now rtt:measured ? (int)rtt : -1 jitter:measured ? (int)jitter : -1];
    [self jrcUpdatePrivacy:report[@"privacy"]];
    [self jrcUpdateClipboardUI:report];
    _jrcHandle.accessibilityValue = _jrcWatchOnly ? @"观看模式" : @"控制模式";
    [self jrcApplyHUD];
    video_stats_t stats;
    NSString *codec = nil;
    BOOL valid = [_streamMan jrcVideoStats:&stats codec:&codec] && stats.endTime > stats.startTime &&
                 now - stats.endTime < 3 && stats.totalFrames > 0;
    if (codec.length) _jrcCodec = codec;
    [self jrcUpdateLiveFormat:report];
    if (_jrcHUD.hidden) return;
    NSString *delay = measured ? [NSString stringWithFormat:@"%u ms", rtt] : @"—";
    NSString *variation = measured ? [NSString stringWithFormat:@"%u ms", jitter] : @"—";
    NSString *fps = valid ? [NSString stringWithFormat:@"%.1f", stats.receivedFrames / (stats.endTime - stats.startTime)] : @"—";
    NSString *lost = valid ? [NSString stringWithFormat:@"%.1f%%", 100.0 * stats.networkDroppedFrames / stats.totalFrames] : @"—";
    double target = [report[@"encoderKbps"] doubleValue] / 1000;
    NSString *bitrate = target > 0 ? [NSString stringWithFormat:@"%.1f Mbps", target] : @"—";
    _jrcHUDPrimary.text = (_jrcStats.on || [self jrcHUDPreview]) ? [NSString stringWithFormat:@"延迟 %@    接收 %@ FPS    目标 %@", delay, fps, bitrate] : @"网络不稳定，请降低码率";
    NSString *mode = _jrcRate.automatic && _jrcRateSupported ? [NSString stringWithFormat:@"自动 %.0f%%", _jrcRate.target / 10.0] : @"固定码率";
    _jrcHUDDetail.hidden = !_jrcStats.on && ![self jrcHUDPreview];
    _jrcHUDDetail.text = [NSString stringWithFormat:@"波动 %@    丢帧 %@    FEC 恢复 %u 包 / 失败 %u 帧\n%d × %d    %u 包    %@",
                          variation, lost, _jrcFecRecovered, _jrcFecFailed, self.streamConfig.width,
                          self.streamConfig.height, _jrcVideoPackets, mode];
}

- (UILabel *)jrcLabel:(NSString *)text style:(UIFontTextStyle)style {
    UILabel *label = [UILabel new];
    label.font = [UIFont preferredFontForTextStyle:style];
    label.adjustsFontForContentSizeCategory = YES;
    label.numberOfLines = 0;
    label.text = text;
    label.textColor = [style isEqualToString:UIFontTextStyleFootnote] ? UIColor.secondaryLabelColor : UIColor.labelColor;
    return label;
}

- (UIStackView *)jrcStack:(NSArray<UIView *> *)children {
    UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:children];
    stack.axis = UILayoutConstraintAxisVertical;
    stack.spacing = 12;
    return stack;
}

- (UIStackView *)jrcRow:(NSString *)text icon:(NSString *)icon control:(UIView *)control {
    UIImageView *glyph = [[UIImageView alloc] initWithImage:[[UIImage imageNamed:icon] imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate]];
    glyph.contentMode = UIViewContentModeScaleAspectFit;
    glyph.tintColor = UIColor.secondaryLabelColor;
    [glyph.widthAnchor constraintEqualToConstant:21].active = YES;
    [glyph.heightAnchor constraintEqualToConstant:21].active = YES;
    [control setContentCompressionResistancePriority:UILayoutPriorityRequired forAxis:UILayoutConstraintAxisHorizontal];
    UIStackView *row = [[UIStackView alloc] initWithArrangedSubviews:@[glyph, [self jrcLabel:text style:UIFontTextStyleBody], control]];
    row.spacing = 10;
    row.alignment = UIStackViewAlignmentCenter;
    [row.heightAnchor constraintGreaterThanOrEqualToConstant:40].active = YES;
    return row;
}

- (UIButton *)jrcButton:(NSString *)title icon:(NSString *)icon action:(SEL)action {
    UIButtonConfiguration *config = [UIButtonConfiguration tintedButtonConfiguration];
    config.image = [[UIImage imageNamed:icon] imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate];
    config.imagePadding = 8;
    config.title = title;
    config.cornerStyle = UIButtonConfigurationCornerStyleLarge;
    UIButton *button = [UIButton buttonWithConfiguration:config primaryAction:nil];
    [button addTarget:self action:action forControlEvents:UIControlEventPrimaryActionTriggered];
    button.pointerInteractionEnabled = YES;
    [button.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    return button;
}

- (UISwitch *)jrcSwitch:(NSString *)name on:(BOOL)enabled action:(SEL)action {
    UISwitch *toggle = [UISwitch new];
    toggle.accessibilityLabel = name;
    toggle.on = enabled;
    [toggle addTarget:self action:action forControlEvents:UIControlEventValueChanged];
    return toggle;
}

- (UIStackView *)jrcQualityPage {
    _jrcAuto = [self jrcSwitch:@"自动调整码率" on:_jrcRate.automatic action:@selector(jrcToggleAutomatic)];
    _jrcPresets = [[UISegmentedControl alloc] initWithItems:@[@"高清 8M", @"超清 14M", @"原画 30M"]];
    [_jrcPresets addTarget:self action:@selector(jrcChoosePreset) forControlEvents:UIControlEventValueChanged];
    _jrcBitrate = [UISlider new];
    _jrcBitrate.accessibilityLabel = @"手动码率，单位 Mbps";
    [self jrcSetBudget:self.streamConfig.bitRate];
    [_jrcBitrate addTarget:self action:@selector(jrcManualRate) forControlEvents:UIControlEventValueChanged];
    _jrcRateValue = [self jrcLabel:nil style:UIFontTextStyleHeadline];
    _jrcRateHint = [self jrcLabel:nil style:UIFontTextStyleFootnote];
    _jrcFormat = [self jrcLabel:nil style:UIFontTextStyleSubheadline];
    _jrcLiveHint = [self jrcLabel:nil style:UIFontTextStyleFootnote];
    _jrcLiveResolution = JRSegments(@"实时分辨率", @[@"720p", @"1080p", @"1440p"], UISegmentedControlNoSegment);
    _jrcLiveFPS = JRSegments(@"实时帧率", @[@"30", @"60", @"90", @"120", @"144"], UISegmentedControlNoSegment);
    for (UISegmentedControl *control in @[_jrcLiveResolution, _jrcLiveFPS]) {
        [control addTarget:self action:@selector(jrcChooseLiveFormat:) forControlEvents:UIControlEventValueChanged];
    }
    NSInteger maximum = UIScreen.mainScreen.maximumFramesPerSecond;
    for (NSUInteger index = 0; index < JRFrameRates().count; index++)
        [_jrcLiveFPS setEnabled:JRFrameRates()[index].integerValue <= maximum forSegmentAtIndex:index];
    return [self jrcStack:@[
        _jrcFormat,
        [self jrcLabel:@"分辨率" style:UIFontTextStyleBody], _jrcLiveResolution,
        [self jrcLabel:@"帧率（FPS）" style:UIFontTextStyleBody], _jrcLiveFPS, _jrcLiveHint,
        [self jrcRow:@"自动调整码率" icon:@"jr-gauge" control:_jrcAuto],
        _jrcPresets, _jrcRateValue, _jrcBitrate, _jrcRateHint
    ]];
}

- (UIStackView *)jrcSecurityPage {
    _jrcPrivacy = [self jrcSwitch:@"被控端隐私屏" on:NO action:@selector(jrcTogglePrivacy)];
    _jrcPrivacyInfo = [self jrcLabel:nil style:UIFontTextStyleSubheadline];
    return [self jrcStack:@[
        [self jrcRow:@"被控端隐私屏" icon:@"jr-shield-check" control:_jrcPrivacy],
        _jrcPrivacyInfo,
        [self jrcLabel:@"开启后，Windows 的实体屏幕会被遮挡，iPad 上的远程画面仍可见。需先在被控电脑上授权。" style:UIFontTextStyleFootnote],
        [self jrcLabel:@"在被控电脑上紧急解除" style:UIFontTextStyleHeadline],
        [self jrcLabel:@"Ctrl + Alt + Shift + F9" style:UIFontTextStyleBody]
    ]];
}

- (UIStackView *)jrcMorePage {
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    _jrcStats = [self jrcSwitch:@"显示详细网络状态" on:[defaults boolForKey:@"JRStatsVisible"] action:@selector(jrcStatsChanged)];
    _jrcAlphaValue = [self jrcLabel:nil style:UIFontTextStyleSubheadline];
    _jrcTransparency = [UISlider new];
    _jrcTransparency.maximumValue = 100;
    _jrcTransparency.continuous = YES;
    _jrcTransparency.accessibilityHint = @"0% 为实色背景，100% 只显示文字";
    _jrcTransparency.value = 100 * (1 - [defaults doubleForKey:@"JRStatsBackgroundOpacity"]);
    _jrcTransparency.accessibilityLabel = @"网络面板背景透明度";
    _jrcTransparency.accessibilityIdentifier = @"networkTransparency";
    [_jrcTransparency.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [_jrcTransparency addTarget:self action:@selector(jrcAlphaChanged) forControlEvents:UIControlEventValueChanged];
    _jrcAlphaSteps = [[UISegmentedControl alloc] initWithItems:@[@"0%", @"25%", @"50%", @"75%", @"100%"]];
    _jrcAlphaSteps.accessibilityLabel = @"网络背景透明度预设";
    [_jrcAlphaSteps addTarget:self action:@selector(jrcAlphaPreset:) forControlEvents:UIControlEventValueChanged];
    _jrcDisplay = [self jrcButton:@"切换显示器" icon:@"jr-monitor" action:@selector(jrcSwitchDisplay:)];
    _jrcKeyboard = [self jrcButton:@"打开键盘" icon:@"jr-keyboard" action:@selector(jrcShowKeyboard)];
    _jrcTextSync = [self jrcSwitch:@"自动同步剪贴板" on:NO action:@selector(jrcToggleTextSync)];
    _jrcClipInfo = [self jrcLabel:nil style:UIFontTextStyleFootnote];
    _jrcClipStatus = [self jrcLabel:nil style:UIFontTextStyleFootnote];
    _jrcClipStatus.hidden = YES;
    _jrcCopy = [self jrcButton:@"复制电脑内容到 iPad" icon:@"jr-clipboard" action:@selector(jrcRequestCopy)];
    _jrcPaste = [self jrcButton:@"将 iPad 内容粘贴到电脑" icon:@"jr-clipboard" action:@selector(jrcPasteLocal)];
    return [self jrcStack:@[
        [self jrcRow:@"显示详细网络状态" icon:@"jr-activity" control:_jrcStats],
        [self jrcRow:@"背景透明度" icon:@"jr-eye" control:_jrcAlphaValue], _jrcTransparency, _jrcAlphaSteps,
        _jrcDisplay, _jrcKeyboard,
        [self jrcRow:@"自动同步剪贴板" icon:@"jr-clipboard" control:_jrcTextSync],
        _jrcClipInfo, _jrcClipStatus, _jrcCopy, _jrcPaste,
        [self jrcLabel:@"三指轻点可切换键盘。观看模式下，键盘、鼠标和剪贴板均停用。" style:UIFontTextStyleFootnote]
    ]];
}

- (void)jrcInstallHUD {
    _jrcHUDPrimary = [UILabel new];
    _jrcHUDDetail = [UILabel new];
    UIStackView *hud = [self jrcStack:@[_jrcHUDPrimary, _jrcHUDDetail]];
    UIView *overlay = [UIView new];
    _jrcHUD = overlay;
    _jrcHUDBackground = [UIView new];
    _jrcHUDBackground.accessibilityIdentifier = @"networkBackground";
    _jrcHUDBackground.backgroundColor = [UIColor colorWithWhite:0.04 alpha:1];
    _jrcHUDBackground.translatesAutoresizingMaskIntoConstraints = NO;
    [overlay addSubview:_jrcHUDBackground];
    [overlay addSubview:hud];
    overlay.hidden = YES;
    overlay.userInteractionEnabled = NO;
    overlay.translatesAutoresizingMaskIntoConstraints = NO;
    hud.spacing = 3;
    hud.layoutMargins = UIEdgeInsetsMake(9, 13, 9, 13);
    hud.layoutMarginsRelativeArrangement = YES;
    _jrcHUDBackground.layer.cornerRadius = 14;
    _jrcHUDBackground.layer.cornerCurve = kCACornerCurveContinuous;
    for (UILabel *label in @[_jrcHUDPrimary, _jrcHUDDetail]) {
        label.textColor = UIColor.whiteColor;
        label.font = [UIFont monospacedDigitSystemFontOfSize:label == _jrcHUDPrimary ? 13 : 12
                                                    weight:label == _jrcHUDPrimary ? UIFontWeightSemibold : UIFontWeightMedium];
        label.numberOfLines = 0;
        label.layer.shadowColor = UIColor.blackColor.CGColor;
        label.layer.shadowOpacity = 1;
        label.layer.shadowRadius = 1.5;
        label.layer.shadowOffset = CGSizeMake(0, 1);
    }
    hud.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:overlay];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    _jrcHUDLeft = [overlay.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:14];
    _jrcHUDRight = [overlay.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-14];
    [NSLayoutConstraint activateConstraints:@[
        [_jrcHUDBackground.leadingAnchor constraintEqualToAnchor:overlay.leadingAnchor],
        [_jrcHUDBackground.trailingAnchor constraintEqualToAnchor:overlay.trailingAnchor],
        [_jrcHUDBackground.topAnchor constraintEqualToAnchor:overlay.topAnchor],
        [_jrcHUDBackground.bottomAnchor constraintEqualToAnchor:overlay.bottomAnchor],
        [hud.leadingAnchor constraintEqualToAnchor:overlay.leadingAnchor],
        [hud.trailingAnchor constraintEqualToAnchor:overlay.trailingAnchor],
        [hud.topAnchor constraintEqualToAnchor:overlay.topAnchor],
        [hud.bottomAnchor constraintEqualToAnchor:overlay.bottomAnchor],
        _jrcHUDRight,
        [overlay.widthAnchor constraintLessThanOrEqualToAnchor:safe.widthAnchor constant:-28],
        [overlay.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor constant:-14]
    ]];
}

- (void)jrcAddStreamControls {
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    [defaults registerDefaults:@{@"JRAutoBitrate":@YES, @"JRStatsBackgroundOpacity":@0.6}];
    _jrcRate = JRInitialRate(self.streamConfig.jrRecovering ? self.streamConfig.jrResumeAutomatic :
                             [defaults boolForKey:@"JRAutoBitrate"]);
    if (self.streamConfig.jrRecovering)
        _jrcRate.target = MAX(200, MIN(1000, self.streamConfig.jrResumeRate));
    [self jrcInstallHUD];
    _jrcEdge = UIRectEdgeRight;
    _jrcFraction = 0.22;
    UIButtonConfiguration *handle = [UIButtonConfiguration filledButtonConfiguration];
    handle.baseBackgroundColor = [UIColor colorWithWhite:0.12 alpha:0.85];
    UIVisualEffect *material = [UIBlurEffect effectWithStyle:UIBlurEffectStyleSystemThickMaterial];
    if (@available(iOS 26.0, *)) {
        material = [UIGlassEffect effectWithStyle:UIGlassEffectStyleRegular];
        handle = [UIButtonConfiguration glassButtonConfiguration];
    }
    handle.image = [[UIImage imageNamed:@"jr-sliders-horizontal"] imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate];
    handle.cornerStyle = UIButtonConfigurationCornerStyleCapsule;
    _jrcHandle = [UIButton buttonWithConfiguration:handle primaryAction:nil];
    _jrcHandle.bounds = CGRectMake(0, 0, 52, 52);
    _jrcHandle.pointerInteractionEnabled = YES;
    _jrcHandle.accessibilityLabel = @"取消连接";
    _jrcHandle.accessibilityHint = @"拖动可吸附到屏幕边缘";
    [_jrcHandle addTarget:self action:@selector(jrcOpenPanel) forControlEvents:UIControlEventPrimaryActionTriggered];
    UIPanGestureRecognizer *drag = [[UIPanGestureRecognizer alloc] initWithTarget:self action:@selector(jrcMoveHandle:)];
    [_jrcHandle addGestureRecognizer:drag];
    [self.view addSubview:_jrcHandle];

    UIControl *backdrop = [[UIControl alloc] initWithFrame:self.view.bounds];
    _jrcBackdrop = backdrop;
    backdrop.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    [backdrop addTarget:self action:@selector(jrcClosePanel) forControlEvents:UIControlEventTouchUpInside];
    backdrop.hidden = YES;
    [self.view addSubview:backdrop];
    _jrcPanel = [[UIVisualEffectView alloc] initWithEffect:material];
    _jrcPanel.translatesAutoresizingMaskIntoConstraints = NO;
    _jrcPanel.layer.cornerRadius = 28;
    _jrcPanel.layer.cornerCurve = kCACornerCurveContinuous;
    _jrcPanel.clipsToBounds = YES;
    _jrcPanel.hidden = YES;
    _jrcPanel.accessibilityViewIsModal = YES;
    [self.view addSubview:_jrcPanel];

    UIButton *close = [self jrcButton:nil icon:@"jr-x" action:@selector(jrcClosePanel)];
    close.accessibilityLabel = @"关闭控制中心";
    [close.widthAnchor constraintEqualToConstant:44].active = YES;
    UIStackView *header = [self jrcRow:@"控制中心" icon:@"jr-sliders-horizontal" control:close];
    _jrcMode = [[UISegmentedControl alloc] initWithItems:@[@"控制", @"观看"]];
    _jrcMode.selectedSegmentIndex = _jrcWatchOnly ? 1 : 0;
    [_jrcMode addTarget:self action:@selector(jrcChangeMode) forControlEvents:UIControlEventValueChanged];
    _jrcSections = [[UISegmentedControl alloc] initWithItems:@[@"画质", @"安全", @"更多"]];
    _jrcSections.selectedSegmentIndex = 0;
    [_jrcSections addTarget:self action:@selector(jrcShowSection) forControlEvents:UIControlEventValueChanged];
    _jrcPages = @[[self jrcQualityPage], [self jrcSecurityPage], [self jrcMorePage]];
    UIStackView *pages = [self jrcStack:_jrcPages];
    pages.translatesAutoresizingMaskIntoConstraints = NO;
    _jrcScroll = [UIScrollView new];
    _jrcScroll.delaysContentTouches = NO;
    _jrcScroll.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
    [_jrcScroll addSubview:pages];
    UIButton *leave = [self jrcButton:@"断开连接" icon:@"jr-log-out" action:@selector(jrcConfirmLeave)];
    leave.tintColor = UIColor.systemRedColor;
    _jrcIdentity = [self jrcLabel:nil style:UIFontTextStyleSubheadline];
    _jrcIdentity.numberOfLines = 1;
    _jrcIdentity.textColor = UIColor.secondaryLabelColor;
    UIStackView *body = [self jrcStack:@[header, _jrcIdentity, _jrcMode, _jrcSections, _jrcScroll, leave]];
    [body setCustomSpacing:0 afterView:header];
    body.translatesAutoresizingMaskIntoConstraints = NO;
    UIView *container = _jrcPanel.contentView;
    [container addSubview:body];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    NSLayoutConstraint *width = [_jrcPanel.widthAnchor constraintEqualToConstant:370];
    NSLayoutConstraint *height = [_jrcPanel.heightAnchor constraintEqualToConstant:580];
    height.priority = width.priority = UILayoutPriorityDefaultHigh;
    UILayoutGuide *scroll = _jrcScroll.contentLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        width, height,
        [_jrcPanel.leadingAnchor constraintGreaterThanOrEqualToAnchor:safe.leadingAnchor constant:12],
        [_jrcPanel.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12],
        [_jrcPanel.topAnchor constraintEqualToAnchor:safe.topAnchor constant:12],
        [_jrcPanel.bottomAnchor constraintLessThanOrEqualToAnchor:safe.bottomAnchor constant:-12],
        [body.leadingAnchor constraintEqualToAnchor:container.leadingAnchor constant:20],
        [body.trailingAnchor constraintEqualToAnchor:container.trailingAnchor constant:-20],
        [body.topAnchor constraintEqualToAnchor:container.topAnchor constant:14],
        [body.bottomAnchor constraintEqualToAnchor:container.bottomAnchor constant:-18],
        [pages.leadingAnchor constraintEqualToAnchor:scroll.leadingAnchor],
        [pages.trailingAnchor constraintEqualToAnchor:scroll.trailingAnchor],
        [pages.topAnchor constraintEqualToAnchor:scroll.topAnchor],
        [pages.bottomAnchor constraintEqualToAnchor:scroll.bottomAnchor],
        [pages.widthAnchor constraintEqualToAnchor:_jrcScroll.frameLayoutGuide.widthAnchor]
    ]];
    [self jrcShowSection];
}
