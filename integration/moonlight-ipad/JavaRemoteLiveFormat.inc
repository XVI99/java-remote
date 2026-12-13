// All state and UI mutations run on the main queue. The pinned desktop client
// serializes status reads, including the regular one-second telemetry refresh.
- (void)jrcApplyLiveFormat:(JRLiveSize)size {
    StreamConfiguration *config = self.streamConfig;
    if (config.width == size.width && config.height == size.height && config.frameRate == size.fps) return;
    BOOL needsLayout = config.width * size.height != config.height * size.width;
    config.width = size.width;
    config.height = size.height;
    config.frameRate = size.fps;
    [_streamMan jrcApplyWidth:size.width height:size.height fps:size.fps];
    // Keep the user's zoom and scroll position for FPS-only or same-aspect switches.
    if (needsLayout) [self jrcPositionDesktop];
}

- (void)jrcPollLiveFormat {
    if (_jrcLiveScheduled || !(_jrcLive.queued || _jrcLive.expecting)) return;
    _jrcLiveScheduled = YES;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 170 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        typeof(self) owner = weakSelf;
        if (!owner) return;
        owner->_jrcLiveScheduled = NO;
        if (owner->_jrcInactive || owner->_jrcClosing || !owner->_jrcReady) return;
        if (owner->_jrcLive.expecting) [owner->_jrcDesktop startReport];
        [owner jrcUpdateLiveFormat:[owner jrcDesktopReport]];
    });
}

- (void)jrcPostLiveFormat {
    _jrcLivePosting = YES;
    JRDesktopClient *desktop = _jrcDesktop;
    uint64_t expecting = _jrcLive.expecting;
    __weak typeof(self) weakSelf = self;
    JRLiveSize target = _jrcLive.target;
    int budget = _jrcRate.automatic ? JRStartingKbps(_jrcLive.preset, target.fps, target.width, target.height) : 0;
    [desktop requestFormat:target host:_jrcLive.host autoKbps:budget completion:^(BOOL refused) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || owner->_jrcDesktop != desktop || owner->_jrcClosing || !owner->_jrcReady) return;
            owner->_jrcLivePosting = NO;
            if (refused && owner->_jrcLive.expecting == expecting) {
                owner->_jrcLive.expecting = 0;
                owner->_jrcLiveNotice = @"主机未受理本次切换，请稍后重试。";
            }
            if (owner->_jrcInactive) return;
            [desktop startReport];
            [owner jrcUpdateLiveFormat:[owner jrcDesktopReport]];
        });
    }];
}

- (void)jrcUpdateLiveFormat:(NSDictionary *)report {
    if (_jrcClosing || !_jrcReady || _jrcInactive) return;
    CFTimeInterval now = CACurrentMediaTime();
    JRLiveReport status = {0};
    BOOL supported = JRReadLiveFormat(report[@"liveFormat"], &status);
    JRLiveEvent event = supported ? JRLiveObserve(&_jrcLive, status, now) : JRLiveStale;
    BOOL valid = event != JRLiveStale;
    BOOL layout = _jrcLayoutReady && [report[@"displays"] isEqual:_jrcScreens];
    if (!valid || !layout) _jrcLive.queued = false;
    if (!valid) event = JRLiveExpire(&_jrcLive, now);

    NSUserDefaults *options = NSUserDefaults.standardUserDefaults;
    if (event == JRLiveApplied) {
        [options setInteger:_jrcLive.preset forKey:@"JRResolutionHeight"];
        // A resolution-only change must not overwrite a higher workbench FPS
        // preference that was clamped at launch to this display's refresh rate.
        if (status.actual.fps != self.streamConfig.frameRate) {
            [options setInteger:status.actual.fps forKey:@"JRFramerate"];
        }
        _jrcLiveNotice = @"已切换，下次连接将沿用此设置。";
    } else if (event == JRLiveRejected) {
        _jrcLiveNotice = @"主机未能切换，已恢复当前画质选项。";
    } else if (event == JRLiveTimeout) {
        _jrcLiveNotice = @"暂未收到切换确认，将继续核对主机状态。";
    }
    if (valid && !status.pending && !status.rejected && !_jrcLive.expecting && event != JRLiveRejected) {
        [self jrcApplyLiveFormat:status.actual];
        [self jrcSetBudget:status.budgetKbps ?: self.streamConfig.bitRate];
    }
    if (!_jrcLivePosting && JRLiveSubmit(&_jrcLive, now)) [self jrcPostLiveFormat];
    [self jrcPollLiveFormat];

    BOOL changing = _jrcLive.queued || _jrcLive.expecting;
    BOOL busy = changing || (valid && status.pending);
    _jrcDisplay.enabled = _jrcLayoutReady && _jrcScreens.count > 1 && !busy;
    _jrcLiveResolution.enabled = _jrcLiveFPS.enabled =
        valid && layout && !_jrcLivePosting && JRLiveEditable(&_jrcLive);
    int height = changing ? _jrcLive.preset : (int)[options integerForKey:@"JRResolutionHeight"];
    int fps = changing ? _jrcLive.target.fps : self.streamConfig.frameRate;
    JRSelectSegment(_jrcLiveResolution, [JRHeights() indexOfObject:@(height)]);
    JRSelectSegment(_jrcLiveFPS, [JRFrameRates() indexOfObject:@(fps)]);
    _jrcFormat.text = [NSString stringWithFormat:@"%d × %d  ·  %d FPS  ·  %@", self.streamConfig.width,
                       self.streamConfig.height, self.streamConfig.frameRate, _jrcCodec ?: @"连接中"];
    if (_jrcLive.expired) _jrcLiveHint.text = _jrcLiveNotice;
    else if (busy) _jrcLiveHint.text = @"正在切换，等待主机确认…";
    else if (!report) _jrcLiveHint.text = @"正在获取主机画质信息…";
    else if (!supported) _jrcLiveHint.text = @"主机未提供实时切换，可在工作台设置下次连接的画质。";
    else if (!valid || !layout) _jrcLiveHint.text = @"正在核对当前连接和显示屏布局…";
    else _jrcLiveHint.text = _jrcLiveNotice ?: [NSString stringWithFormat:@"轻点即可切换。此 iPad 最高支持 %ld FPS。",
                                                 (long)UIScreen.mainScreen.maximumFramesPerSecond];
}

- (void)jrcChooseLiveFormat:(UISegmentedControl *)sender {
    if (_jrcInactive || _jrcClosing || !_jrcReady || !_jrcLayoutReady || !sender.enabled) return;
    NSInteger resIndex = _jrcLiveResolution.selectedSegmentIndex;
    NSInteger fpsIndex = _jrcLiveFPS.selectedSegmentIndex;
    if (resIndex < 0 || resIndex >= (NSInteger)JRHeights().count ||
        fpsIndex < 0 || fpsIndex >= (NSInteger)JRFrameRates().count) return;
    int preset = JRHeights()[resIndex].intValue;
    int fps = JRFrameRates()[fpsIndex].intValue;
    JRLiveSize target = JRLiveRaster(_jrcScreens, _jrcScreenID, self.streamConfig.jrScreenKey,
                                    preset, fps, [_jrcCodec hasPrefix:@"H.264"]);
    if (sender == _jrcLiveFPS && !_jrcLive.queued && JRLiveValid(target)) {
        // Preserve the exact negotiated size, even for an unusual host canvas.
        target.width = _jrcLive.host.actual.width;
        target.height = _jrcLive.host.actual.height;
    }
    if (fps > UIScreen.mainScreen.maximumFramesPerSecond ||
        !JRLiveQueue(&_jrcLive, target, preset, CACurrentMediaTime())) {
        _jrcLiveNotice = @"暂时无法使用此组合，请检查显示屏布局和帧率。";
    } else {
        _jrcLiveNotice = _jrcLive.queued ? nil : @"当前已使用此画面尺寸和帧率。";
    }
    [self jrcUpdateLiveFormat:[self jrcDesktopReport]];
}
