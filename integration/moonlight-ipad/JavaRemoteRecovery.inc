// Network failure only. This path is separate from live encoder changes and
// never revives a previous privacy request, clipboard grant or input owner.
- (void)jrcStopRecovery {
    [_jrcRecoveryClient close];
    _jrcRecoveryClient = nil;
    _jrcRecoveryAlert = nil;
}

- (BOOL)jrcRecoveryActive:(JRDesktopClient *)client {
    return client && _jrcRecoveryClient == client && !_jrcClosing && !_jrcInactive &&
           self.navigationController.topViewController == self && self.view.window.isKeyWindow &&
           UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
}

- (void)jrcCheckRecovery:(unsigned)attempt {
    unsigned seconds = JRRecoveryDelay(attempt);
    if (!seconds) {
        _jrcRecoveryAlert.title = @"未能恢复连接";
        _jrcRecoveryAlert.message = @"无法确认原电脑、显示屏或会话状态，请返回工作台重新连接。";
        [self jrcStopRecovery];
        return;
    }
    _jrcRecoveryAlert.message = [NSString stringWithFormat:
        @"正在验证原电脑和显示屏（%u/3）。重连后剪贴板同步和隐私屏将保持关闭。", attempt + 1];
    JRDesktopClient *client = _jrcRecoveryClient;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)seconds * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        typeof(self) owner = weakSelf;
        if (![owner jrcRecoveryActive:client]) {
            if (owner && owner->_jrcRecoveryClient == client) [owner returnToMainFrame];
            return;
        }
        [client readPath:@"/jrc/desktop" done:^(NSDictionary *report) {
            dispatch_async(dispatch_get_main_queue(), ^{
                typeof(self) controller = weakSelf;
                if (!controller || controller->_jrcRecoveryClient != client) return;
                if (![controller jrcRecoveryActive:client] ||
                    controller.presentedViewController != controller->_jrcRecoveryAlert) {
                    [controller returnToMainFrame];
                    return;
                }
                if (!JRIdleDesktop(report, controller->_jrcScreens)) {
                    [controller jrcCheckRecovery:attempt + 1];
                    return;
                }
                StreamConfiguration *prior = controller.streamConfig;
                StreamConfiguration *next = [controller jrcNextConfig:prior.jrScreenKey
                    raster:CGSizeMake(prior.width, prior.height)];
                next.jrRecovering = YES;
                next.jrResumeWatchOnly = controller->_jrcWatchOnly;
                next.jrResumeAutomatic = controller->_jrcRate.automatic;
                next.jrResumeRate = controller->_jrcRate.target;
                [controller dismissViewControllerAnimated:NO completion:^{
                    if ([controller jrcRecoveryActive:client]) [controller jrcReplaceSession:next];
                    else if (controller->_jrcRecoveryClient == client) [controller returnToMainFrame];
                }];
            });
        }];
    });
}

- (BOOL)jrcTryRecovery:(int)error {
    StreamConfiguration *prior = self.streamConfig;
    if (!JRTransportInterrupted(error) || !_jrcReady || !_jrcLayoutReady || _jrcEnded || _jrcInactive ||
        _jrcClosing || prior.jrRecovering || !prior.host.length || !prior.serverCert.length || !prior.httpsPort ||
        !prior.appID.length || !_jrcPrivacyClear || _jrcPrivacyDeadline || _jrcPrivacy.on || _jrcRequestOn ||
        self.presentedViewController || self.navigationController.topViewController != self ||
        !self.view.window.isKeyWindow || UIApplication.sharedApplication.applicationState != UIApplicationStateActive)
        return NO;
    JRDesktopClient *client = [[JRDesktopClient alloc] initWithAddress:prior.host
        httpsPort:prior.httpsPort serverCert:prior.serverCert];
    if (!client) return NO;
    [self jrcSuspendStreamControls];
    [_streamMan stopStream];
    UIApplication.sharedApplication.idleTimerDisabled = NO;
    _jrcRecoveryClient = client;
    _jrcRecoveryAlert = [UIAlertController alertControllerWithTitle:@"网络中断，正在重连"
        message:nil preferredStyle:UIAlertControllerStyleAlert];
    __weak typeof(self) weakSelf = self;
    [_jrcRecoveryAlert addAction:[UIAlertAction actionWithTitle:@"返回工作台" style:UIAlertActionStyleCancel
        handler:^(UIAlertAction *action) { [weakSelf returnToMainFrame]; }]];
    [self jrcCheckRecovery:0];
    [self presentViewController:_jrcRecoveryAlert animated:NO completion:nil];
    return YES;
}
