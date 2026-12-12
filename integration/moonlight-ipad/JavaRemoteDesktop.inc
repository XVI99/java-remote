// The renderer and input surface share one transform. UIKit converts absolute
// touches, pencil and pointer positions back to the complete stream coordinates.
- (void)jrcRetryLayout {
    if (!_jrcReady || _jrcClosing || _jrcInactive) return;
    [_jrcDesktop startReport];
    [_jrcLayoutRetry setTitle:@"正在获取显示屏信息…" forState:UIControlStateNormal];
    _jrcLayoutRetry.enabled = NO;
}

- (void)jrcWaitForLayout {
    if (!_jrcLayoutRetry) {
        _jrcLayoutRetry = [UIButton buttonWithType:UIButtonTypeSystem];
        _jrcLayoutRetry.titleLabel.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
        _jrcLayoutRetry.titleLabel.adjustsFontForContentSizeCategory = YES;
        _jrcLayoutRetry.titleLabel.numberOfLines = 0;
        _jrcLayoutRetry.titleLabel.textAlignment = NSTextAlignmentCenter;
        [_jrcLayoutRetry setTitleColor:UIColor.whiteColor forState:UIControlStateNormal];
        [_jrcLayoutRetry setTitleColor:UIColor.lightGrayColor forState:UIControlStateDisabled];
        [_jrcLayoutRetry addTarget:self action:@selector(jrcRetryLayout) forControlEvents:UIControlEventTouchUpInside];
        [_scrollView addSubview:_jrcLayoutRetry];
    }
    const CGSize size = _scrollView.bounds.size;
    _jrcLayoutRetry.bounds = CGRectMake(0, 0, MAX(1, size.width - 48), MIN(132, size.height));
    _jrcLayoutRetry.center = CGPointMake(size.width / 2, size.height / 2);
    if (CACurrentMediaTime() - _jrcStartTime < 3) {
        [self jrcRetryLayout];
    } else {
        [_jrcLayoutRetry setTitle:@"暂未取得显示屏布局，已暂停输入。\n轻点重新获取" forState:UIControlStateNormal];
        _jrcLayoutRetry.enabled = YES;
    }
}

- (void)jrcPositionDesktop {
    if (!_jrcViewport || !_jrcReady) return;
    CGSize host = _scrollView.bounds.size, view = _streamView.bounds.size;
    if (host.width < 1 || host.height < 1 || view.width < 1 || view.height < 1) return;
    _jrcLastSize = host;
    [_scrollView setZoomScale:1 animated:NO];
    _scrollView.contentOffset = CGPointZero;
    _scrollView.contentSize = host;
    CGRect canvas = JRCanvas(_jrcScreens);
    CGRect selected = canvas;
    NSString *key = self.streamConfig.jrScreenKey;
    if (key.length) {
        NSDictionary *match = nil;
        if (!CGRectIsNull(canvas)) {
            for (NSDictionary *tile in _jrcScreens) {
                if ([tile[@"screenKey"] isEqual:key] &&
                    [JRDisplayKey(_jrcScreens,tile[@"id"]) isEqual:key]) match = tile;
            }
        }
        if (!match) {
            _jrcViewport.hidden = YES;
            _jrcLayoutReady = NO;
            [self jrcSendSessionMode];
            [self jrcSyncStreamInput];
            [self jrcWaitForLayout];
            return;
        }
        _jrcScreenID = match[@"id"];
        _jrcDisplay.accessibilityValue = match[@"name"];
        canvas = selected = JRDisplayRect(match);
    } else if (!CGRectIsNull(canvas)) {
        NSDictionary *active = _jrcScreens.firstObject;
        for (NSDictionary *tile in _jrcScreens) {
            if ([tile[@"id"] isEqual:_jrcScreenID]) active = tile;
        }
        _jrcScreenID = active[@"id"];
        selected = JRDisplayRect(active);
        _jrcDisplay.accessibilityValue = active[@"name"];
    } else {
        // No safe mapping from a touch to a display until the first valid
        // report. Never expose the whole multi-monitor canvas as screen 1.
        [self jrcWaitForLayout];
        return;
    }
    CGFloat ratio = (CGFloat)self.streamConfig.width / self.streamConfig.height;
    CGSize video = CGSizeMake(MIN(view.width, view.height * ratio), MIN(view.height, view.width / ratio));
    CGFloat fit = MIN(video.width / canvas.size.width, video.height / canvas.size.height);
    CGFloat scale = MIN(host.width / selected.size.width, host.height / selected.size.height) / fit;
    CGSize clipped = CGSizeMake(selected.size.width * fit * scale, selected.size.height * fit * scale);
    _jrcViewport.bounds = (CGRect){CGPointZero, clipped};
    _jrcViewport.center = CGPointMake(host.width / 2, host.height / 2);
    _streamView.transform = CGAffineTransformMakeScale(scale, scale);
    _streamView.center = CGPointMake(clipped.width / 2 + (CGRectGetMidX(canvas) - CGRectGetMidX(selected)) * fit * scale,
                                     clipped.height / 2 + (CGRectGetMidY(canvas) - CGRectGetMidY(selected)) * fit * scale);
    if (!_jrcLayoutReady) {
        _jrcViewport.hidden = NO;
        _jrcLayoutReady = YES;
        [_jrcLayoutRetry removeFromSuperview];
        _jrcLayoutRetry = nil;
        [self jrcSendSessionMode];
        [self jrcSyncStreamInput];
    }
}

- (BOOL)jrcCanChangeStream {
    NSDictionary *privacy = _jrcDesktop.latestReport[@"privacy"];
    if (!privacy || _jrcPrivacyDeadline || _jrcPrivacy.on) return NO;
    NSString *phase = privacy[@"phase"];
    // Without a grant the host reports "unknown", also in view-only mode.
    if ([phase isEqual:@"off"] || [phase isEqual:@"failed"]) return YES;
    return ![privacy[@"authorized"] boolValue] && [phase isEqual:@"unknown"];
}

- (void)jrcReplaceDisplay:(NSDictionary *)tile {
    if (_jrcInactive || _jrcClosing || !_jrcReady || !_jrcLayoutReady) return;
    UINavigationController *nav = self.navigationController;
    NSString *key = JRDisplayKey(_jrcScreens, tile[@"id"]);
    if (nav.topViewController != self || !key.length || [key isEqual:self.streamConfig.jrScreenKey]) return;
    // Negotiating a new canvas releases the existing privacy lease. Never
    // trigger that automatically while privacy is on or its state is unknown.
    if (![self jrcCanChangeStream]) {
        _jrcPrivacyInfo.text = @"请先确认隐私屏已关闭，再切换显示屏。";
        UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, _jrcPrivacyInfo.text);
        return;
    }
    StreamConfiguration *current = self.streamConfig;
    StreamConfiguration *next = [StreamConfiguration new];
    next.jrHostName = current.jrHostName;
    next.jrScreens = _jrcScreens;
    next.jrScreenKey = key;
    next.host = current.host;
    next.httpsPort = current.httpsPort;
    next.serverCert = current.serverCert;
    next.appID = current.appID;
    next.appName = current.appName;
    next.frameRate = current.frameRate;
    next.bitRate = current.bitRate;
    next.gamepadMask = current.gamepadMask;
    next.optimizeGameSettings = current.optimizeGameSettings;
    next.playAudioOnPC = current.playAudioOnPC;
    next.swapABXYButtons = current.swapABXYButtons;
    next.audioConfiguration = current.audioConfiguration;
    next.supportedVideoFormats = current.supportedVideoFormats;
    next.multiController = current.multiController;
    next.useFramePacing = current.useFramePacing;
    TemporarySettings *settings = [[DataManager new] getSettings];
    CGSize size = JRStreamRaster(_jrcScreens, CGSizeMake(settings.width.intValue,settings.height.intValue), key);
    next.width = (int)size.width;
    next.height = (int)size.height;
    // Recreate the input and decoder owners together. The next stream manager
    // generates fresh session keys and verifies the same paired certificate.
    [self jrcStopStreamControls];
    [_streamMan stopStream];
    [self updatePreferredDisplayMode:NO];
    StreamFrameViewController *replacement = [StreamFrameViewController new];
    replacement.streamConfig = next;
    NSMutableArray *controllers = [nav.viewControllers mutableCopy];
    controllers[controllers.count - 1] = replacement;
    [nav setViewControllers:controllers animated:NO];
}

- (void)jrcChooseDisplay:(UIView *)source {
    if (self.presentedViewController || _jrcScreens.count < 2) return;
    if (self.streamConfig.jrScreenKey.length && ![self jrcCanChangeStream]) {
        UIAlertController *notice = [UIAlertController alertControllerWithTitle:@"暂时无法切换显示屏"
            message:@"切换需要重新建立视频连接，请先在控制中心确认隐私屏已关闭。" preferredStyle:UIAlertControllerStyleAlert];
        [notice addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
        [self presentViewController:notice animated:YES completion:nil];
        return;
    }
    UIAlertController *sheet = [UIAlertController alertControllerWithTitle:@"选择显示屏" message:nil
        preferredStyle:UIAlertControllerStyleActionSheet];
    for (NSDictionary *tile in _jrcScreens) {
        NSString *title = [NSString stringWithFormat:@"显示屏 %lu  %@%@",
            (unsigned long)[_jrcScreens indexOfObject:tile] + 1, tile[@"name"],
            [tile[@"id"] isEqual:_jrcScreenID] ? @"  · 当前" : @""];
        [sheet addAction:[UIAlertAction actionWithTitle:title style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
            if (self->_jrcClosing || self->_jrcInactive) return;
            if (self.streamConfig.jrScreenKey.length && ![tile[@"id"] isEqual:self->_jrcScreenID]) {
                [self jrcReplaceDisplay:tile];
                return;
            }
            self->_jrcScreenID = tile[@"id"];
            [self jrcPositionDesktop];
            [self jrcClosePanel];
        }]];
    }
    [sheet addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    sheet.popoverPresentationController.sourceView = source;
    sheet.popoverPresentationController.sourceRect = source.bounds;
    [self presentViewController:sheet animated:YES completion:nil];
}

- (void)jrcBeginDesktop {
    StreamConfiguration *config = self.streamConfig;
    _jrcDesktop = [[JRDesktopClient alloc] initWithAddress:config.host httpsPort:config.httpsPort serverCert:config.serverCert];
    _jrcScreens = CGRectIsNull(JRCanvas(config.jrScreens)) ? nil : config.jrScreens;
    [self jrcPositionDesktop];
    [_jrcDesktop startReport];
}

- (void)jrcEndDesktop {
    _jrcLayoutReady = NO;
    _jrcViewport.hidden = YES;
    [_jrcLayoutRetry removeFromSuperview];
    _jrcLayoutRetry = nil;
    [self jrcStopTextSync];
    [_jrcDesktop close];
    _jrcDesktop = nil;
    _jrcCopying = NO;
}

- (NSDictionary *)jrcDesktopReport {
    return _jrcDesktop.latestReport;
}

- (void)jrcRefreshDesktop {
    if (_jrcInactive || !_jrcReady || _jrcClosing) return;
    NSArray *screens = _jrcDesktop.latestReport[@"displays"];
    if (!_jrcLayoutReady || (screens.count && ![screens isEqual:_jrcScreens])) {
        if (screens.count) _jrcScreens = screens;
        [self jrcPositionDesktop];
    }
    [_jrcDesktop startReport];
    if (_jrcTextSync.on && !_jrcWatchOnly) [self jrcReadClipboard:YES];
}

- (void)jrcStopTextSync {
    ++_jrcCopyToken;
    _jrcTextScope = nil;
    [_jrcTextClient close];
    _jrcTextClient = nil;
    _jrcCopying = NO;
    _jrcTextRevision = nil;
}

- (void)jrcToggleTextSync {
    [self jrcStopTextSync];
    if (_jrcTextSync.on) [self jrcReadClipboard:YES];
}

- (void)jrcCopyRemoteText {
    [self jrcStopTextSync];
    [self jrcReadClipboard:NO];
}

- (void)jrcReadClipboard:(BOOL)automatic {
    if (!_jrcReady || !_jrcLayoutReady || _jrcClosing || _jrcInactive || _jrcWatchOnly || _jrcCopying || !_jrcDesktop) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    NSString *scope = report[@"textScope"], *latest = report[@"clipboardRevision"];
    if (!report || (report[@"sessionAccess"] && !scope)) return;
    if (scope != _jrcTextScope && ![scope isEqual:_jrcTextScope]) {
        _jrcTextScope = scope;
        _jrcTextRevision = latest;
    }
    if (automatic && latest && (!_jrcTextRevision || [latest isEqual:_jrcTextRevision])) {
        _jrcTextRevision = latest;
        return;
    }
    if (!_jrcTextClient) {
        StreamConfiguration *config = self.streamConfig;
        _jrcTextClient = [[JRDesktopClient alloc] initWithAddress:config.host httpsPort:config.httpsPort serverCert:config.serverCert];
    }
    if (!_jrcTextClient) return;
    _jrcCopying = YES;
    NSInteger before = UIPasteboard.generalPasteboard.changeCount;
    JRDesktopClient *client = _jrcTextClient;
    __weak typeof(self) weakSelf = self;
    [client readTextSince:(automatic ? (_jrcTextRevision ?: @"") : nil) scope:scope completion:^(NSString *text, NSString *revision) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || client != owner->_jrcTextClient) return;
            owner->_jrcCopying = NO;
            if (!owner->_jrcReady || owner->_jrcClosing || owner->_jrcInactive || owner->_jrcWatchOnly) return;
            NSDictionary *current = owner->_jrcDesktop.latestReport;
            if (!current || (scope && ![current[@"textScope"] isEqual:scope]) ||
                (!scope && current[@"sessionAccess"])) return;
            if (automatic && !owner->_jrcTextSync.on) return;
            if (revision.length) owner->_jrcTextRevision = revision;
            BOOL copied = text != nil && UIPasteboard.generalPasteboard.changeCount == before;
            if (copied) {
                [UIPasteboard.generalPasteboard setItems:@[@{@"public.utf8-plain-text": text}]
                    options:@{UIPasteboardOptionLocalOnly: @YES}];
            }
            if (automatic) return;
            NSString *status = copied ? @"已复制到 iPad" : @"未复制，请重试";
            UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, status);
            if (!owner->_jrcPanel.hidden) {
                UIButton *button = owner->_jrcCopy;
                NSString *original = @"复制远端文本";
                [button setTitle:status forState:UIControlStateNormal];
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 1600 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
                    [button setTitle:original forState:UIControlStateNormal];
                });
            }
        });
    }];
}

// A forwarded Ctrl+C and the Windows application's clipboard update are
// asynchronous. Only a newer revision may replace the iPad's local clipboard.
- (void)jrcAwaitCopy:(NSUInteger)token previous:(NSString *)previous scope:(NSString *)scope
               local:(NSInteger)local deadline:(CFTimeInterval)deadline {
    if (token != _jrcCopyToken || !_jrcReady || _jrcClosing || _jrcInactive || _jrcWatchOnly ||
        !_streamView.userInteractionEnabled || UIPasteboard.generalPasteboard.changeCount != local ||
        CACurrentMediaTime() >= deadline) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    if (![report[@"textScope"] isEqual:scope]) return;
    NSString *latest = report[@"clipboardRevision"];
    if (latest && ![latest isEqual:previous]) {
        [self jrcCopyRemoteText];
        return;
    }
    [_jrcDesktop startReport];
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 120 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        [weakSelf jrcAwaitCopy:token previous:previous scope:scope local:local deadline:deadline];
    });
}

- (void)jrcDidSendCopy {
    if (!_jrcReady || _jrcWatchOnly || _jrcClosing || _jrcInactive) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    NSString *previous = report[@"clipboardRevision"], *scope = report[@"textScope"];
    // Older hosts have no revision-only endpoint. Explicit copy and the
    // opt-in text synchronizer remain available there.
    if (!previous || !scope) return;
    [self jrcStopTextSync];
    _jrcTextRevision = previous;
    _jrcTextScope = scope;
    [self jrcAwaitCopy:_jrcCopyToken previous:previous scope:scope
                 local:UIPasteboard.generalPasteboard.changeCount deadline:CACurrentMediaTime() + 2.5];
}
