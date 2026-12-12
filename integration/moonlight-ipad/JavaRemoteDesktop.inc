// The renderer and input surface share one transform. UIKit converts absolute
// touches, pencil and pointer positions back to the complete stream coordinates.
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
    if (!CGRectIsNull(canvas)) {
        NSDictionary *active = _jrcScreens.firstObject;
        for (NSDictionary *tile in _jrcScreens) {
            if ([tile[@"id"] isEqual:_jrcScreenID]) active = tile;
        }
        _jrcScreenID = active[@"id"];
        selected = JRDisplayRect(active);
        _jrcDisplay.accessibilityValue = active[@"name"];
    } else {
        canvas = selected = CGRectMake(0, 0, self.streamConfig.width, self.streamConfig.height);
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
}

- (void)jrcChooseDisplay:(UIView *)source {
    if (self.presentedViewController || _jrcScreens.count < 2) return;
    UIAlertController *sheet = [UIAlertController alertControllerWithTitle:@"选择显示屏" message:nil
        preferredStyle:UIAlertControllerStyleActionSheet];
    for (NSDictionary *tile in _jrcScreens) {
        NSString *title = [NSString stringWithFormat:@"显示屏 %lu  %@%@",
            (unsigned long)[_jrcScreens indexOfObject:tile] + 1, tile[@"name"],
            [tile[@"id"] isEqual:_jrcScreenID] ? @"  · 当前" : @""];
        [sheet addAction:[UIAlertAction actionWithTitle:title style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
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
    _jrcScreens = config.jrScreens;
    [self jrcPositionDesktop];
    [_jrcDesktop startReport];
}

- (void)jrcEndDesktop {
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
    if (screens.count && ![screens isEqual:_jrcScreens]) {
        _jrcScreens = screens;
        [self jrcPositionDesktop];
    }
    [_jrcDesktop startReport];
    if (_jrcTextSync.on && !_jrcWatchOnly) [self jrcReadClipboard:YES];
}

- (void)jrcStopTextSync {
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
    if (_jrcCopying) [self jrcStopTextSync];
    [self jrcReadClipboard:NO];
}

- (void)jrcReadClipboard:(BOOL)automatic {
    if (!_jrcReady || _jrcClosing || _jrcInactive || _jrcWatchOnly || _jrcCopying || !_jrcDesktop) return;
    if (!_jrcTextClient) {
        StreamConfiguration *config = self.streamConfig;
        _jrcTextClient = [[JRDesktopClient alloc] initWithAddress:config.host httpsPort:config.httpsPort serverCert:config.serverCert];
    }
    if (!_jrcTextClient) return;
    _jrcCopying = YES;
    NSInteger before = UIPasteboard.generalPasteboard.changeCount;
    JRDesktopClient *client = _jrcTextClient;
    __weak typeof(self) weakSelf = self;
    [client readTextSince:automatic ? (_jrcTextRevision ?: @"") : nil completion:^(NSString *text, NSString *revision) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || client != owner->_jrcTextClient) return;
            owner->_jrcCopying = NO;
            if (!owner->_jrcReady || owner->_jrcClosing || owner->_jrcInactive || owner->_jrcWatchOnly) return;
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

- (void)jrcDidSendCopy {
    // Wait for the Windows application to finish processing the forwarded Ctrl+C.
    NSInteger before = UIPasteboard.generalPasteboard.changeCount;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 350 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        if (self->_streamView.userInteractionEnabled && UIPasteboard.generalPasteboard.changeCount == before)
            [self jrcCopyRemoteText];
    });
}
