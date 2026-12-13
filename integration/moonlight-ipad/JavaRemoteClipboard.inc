// The opt-in, local pasteboard and UI belong to this controller and the main
// thread. Neither the clipboard contents nor the grant survive the session.
- (BOOL)jrcCanUseClipboard {
    return _jrcReady && _jrcLayoutReady && !_jrcClosing && !_jrcInactive && !_jrcWatchOnly &&
           _jrcDesktop && UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
}

- (void)jrcClipMessage:(NSString *)message {
    if ([_jrcClipStatus.text isEqual:message]) return;
    _jrcClipStatus.text = message;
    _jrcClipStatus.hidden = !message.length;
}

- (void)jrcUpdateClipboardUI:(NSDictionary *)report {
    BOOL ready = [self jrcCanUseClipboard];
    BOOL granted = JRClipGrant(report), v2 = JRClipV2(report);
    BOOL legacy = report && !report[@"sessionAccess"];
    _jrcKeyboard.enabled = ready;
    _jrcCopy.enabled = ready && !_jrcCopying && (granted || legacy);
    _jrcPaste.enabled = ready && !_jrcCopying && (granted || legacy);
    _jrcTextSync.enabled = ready && (granted || _jrcTextSync.on);
    if (_jrcWatchOnly) _jrcClipInfo.text = @"观看模式不读写剪贴板。";
    else if (v2) _jrcClipInfo.text = @"本次控制可双向同步新复制的文本、图片和富文本。系统可能请求粘贴权限。";
    else if (granted) _jrcClipInfo.text = @"旧版主机支持自动接收新文本。发送文本请轻点下方的粘贴按钮。";
    else if (legacy) _jrcClipInfo.text = @"旧版主机仅支持手动复制和粘贴文本。";
    else _jrcClipInfo.text = @"等待主机确认控制权限。";
}

- (void)jrcCancelClipboardTransfer {
    JRDesktopClient *client = _jrcTextClient;
    _jrcTextClient = nil;
    [_jrcClipRead cancel];
    _jrcClipRead = nil;
    [client close];
    _jrcCopying = NO;
    _jrcPasteUntil = 0;
    _jrcPasteBlocked = NO;
}

- (void)jrcStopTextSync {
    ++_jrcCopyToken;
    [NSNotificationCenter.defaultCenter removeObserver:self name:UIPasteboardChangedNotification object:nil];
    [self jrcCancelClipboardTransfer];
    _jrcTextSync.on = NO;
    _jrcClipV2 = _jrcRemoteCopy = NO;
    _jrcTextScope = _jrcTextRevision = nil;
    _jrcClipAfter = 0;
    [self jrcClipMessage:nil];
}

- (void)jrcLocalClipboardChanged:(NSNotification *)notification {
    // UIKit may batch changeCount updates until the end of the event loop.
    // Coalesce the notification and check the private local origin before upload.
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 50 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        [weakSelf jrcRefreshClipboard];
    });
}

- (void)jrcToggleTextSync {
    BOOL enable = _jrcTextSync.on;
    [self jrcStopTextSync];
    NSDictionary *report = _jrcDesktop.latestReport;
    if (!enable || ![self jrcCanUseClipboard] || !JRClipGrant(report) || self.presentedViewController) return;
    BOOL bundle = JRClipV2(report);
    NSString *scope = report[@"textScope"];
    NSUInteger token = _jrcCopyToken;
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"允许本次控制同步剪贴板？"
        message:bundle ? @"两台设备将互相读取并替换新复制的文本、图片和富文本，可能包括敏感内容。请按系统提示选择是否允许粘贴。切换到观看模式、离开应用或断开连接后会停止同步。"
                       : @"旧版主机新复制的文本将替换 iPad 剪贴板。切换到观看模式、离开应用或断开连接后会停止同步。"
        preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    __weak typeof(self) weakSelf = self;
    [alert addAction:[UIAlertAction actionWithTitle:@"允许本次同步" style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
        typeof(self) owner = weakSelf;
        if (![owner jrcCanUseClipboard] || owner->_jrcCopyToken != token) return;
        NSDictionary *fresh = owner->_jrcDesktop.latestReport;
        if (![fresh[@"textScope"] isEqual:scope] || JRClipV2(fresh) != bundle) return;
        owner->_jrcTextSync.on = YES;
        owner->_jrcTextScope = scope;
        owner->_jrcClipV2 = bundle;
        owner->_jrcClipAfter = NSProcessInfo.processInfo.systemUptime;
        [owner jrcClipMessage:@"正在确认连接，就绪后即可复制…"];
        [owner->_jrcDesktop startReport];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 200 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
            [weakSelf jrcRefreshClipboard];
        });
    }]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)jrcRefreshClipboard {
    if (!_jrcTextSync.on) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    if (![self jrcCanUseClipboard] || ![report[@"textScope"] isEqual:_jrcTextScope] ||
        _jrcClipV2 != JRClipV2(report)) {
        [self jrcStopTextSync];
        [self jrcClipMessage:@"控制权限已变化，自动同步已停止。"];
        return;
    }
    if (_jrcCopying || [report[@"clipSampled"] doubleValue] <= _jrcClipAfter) return;
    NSString *remote = report[@"clipboardRevision"];
    UIPasteboard *board = UIPasteboard.generalPasteboard;
    NSInteger local = board.changeCount;
    if (!_jrcTextRevision) {
        // Capture only counters from a request started after consent. Never
        // download the existing remote copy or inspect the current local item.
        _jrcKnownLocal = local;
        _jrcTextRevision = remote;
        if (_jrcClipV2) {
            [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(jrcLocalClipboardChanged:)
                name:UIPasteboardChangedNotification object:board];
        }
        [self jrcClipMessage:_jrcClipV2 ? @"双向同步已开启。" : @"自动接收新文本已开启。"];
        return;
    }
    if (_jrcClipV2 && local != _jrcKnownLocal && [board containsPasteboardTypes:@[JRClipOrigin]]) {
        _jrcKnownLocal = local;
        if (_jrcRemoteCopy) _jrcRemoteCopyLocal = local;
        _jrcPasteBlocked = NO;
    }
    if (local != _jrcRemoteCopyLocal) _jrcRemoteCopy = NO;
    switch (JRClipDecide(_jrcClipV2 && local != _jrcKnownLocal, ![remote isEqual:_jrcTextRevision])) {
        case JRClipConflict:
            _jrcKnownLocal = local;
            _jrcTextRevision = remote;
            _jrcPasteUntil = 0;
            _jrcPasteBlocked = YES;
            [self jrcClipMessage:@"两端同时复制，已各自保留。请重新复制。"];
            break;
        case JRClipSend: [self jrcExchangeClipboard:YES automatic:YES]; break;
        case JRClipReceive: [self jrcExchangeClipboard:NO automatic:YES]; break;
        case JRClipIdle: break;
    }
}

// Load only the selected in-memory data formats and honor the system's paste
// permission result. A denial stops the opt-in instead of repeatedly prompting.
- (void)jrcLoadProvider:(NSItemProvider *)provider types:(NSArray<NSString *> *)types
                values:(NSMutableDictionary *)values valid:(BOOL (^)(void))valid
            completion:(void (^)(JRClipOutcome, NSData *))completion {
    if (!valid()) { completion(JRClipChanged, nil); return; }
    if (values.count == types.count) {
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            @autoreleasepool {
                NSData *data = JRClipEncode(types, values);
                completion(data ? JRClipComplete : JRClipInvalid, data);
            }
        });
        return;
    }
    NSString *type = types[values.count];
    __weak typeof(self) weakSelf = self;
    _jrcClipRead = [provider loadDataRepresentationForTypeIdentifier:type completionHandler:^(NSData *data, NSError *error) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || !valid()) { completion(JRClipChanged, nil); return; }
            owner->_jrcClipRead = nil;
            if (error || !data) { completion(JRClipDenied, nil); return; }
            if (!JRClipRoom(data.length)) { completion(JRClipNoRoom, nil); return; }
            values[type] = data;
            [owner jrcLoadProvider:provider types:types values:values valid:valid completion:completion];
        });
    }];
    // A provider can disappear while the system is asking for permission.
    // Avoid locking the controls or holding the previous clipboard indefinitely.
    __weak NSProgress *pending = _jrcClipRead;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 30LL * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        typeof(self) owner = weakSelf;
        if (!owner || !pending || owner->_jrcClipRead != pending) return;
        [owner jrcStopTextSync];
        [owner jrcClipMessage:@"读取剪贴板超时，请重试。"];
    });
}

- (void)jrcCancelPendingPaste {
    _jrcPasteUntil = 0;
}

// A hardware Ctrl+V can arrive before an upload finishes. Consume both
// halves of V and replay exactly once only in the same focused input surface.
- (BOOL)jrcPreparePaste {
    _jrcPasteUntil = 0;
    if (!_jrcTextSync.on || !_jrcClipV2 || !_jrcTextRevision || ![self jrcCanUseClipboard]) return NO;
    UIPasteboard *board = UIPasteboard.generalPasteboard;
    NSInteger local = board.changeCount;
    // The Windows clipboard already holds the selection. Its download may be
    // delayed, in progress or unsupported (files), none of which blocks paste.
    if (_jrcRemoteCopy && local == _jrcRemoteCopyLocal) return NO;
    _jrcRemoteCopy = NO;
    if (local == _jrcKnownLocal && !_jrcPasteBlocked) return NO;
    if ([board containsPasteboardTypes:@[JRClipOrigin]]) return NO;
    _jrcPasteUntil = CACurrentMediaTime() + 30;
    _jrcPasteLocal = local;
    // Retry a failed local upload on explicit paste, never paste unrelated
    // Windows data while the selected iPad content is still outstanding.
    NSDictionary *report = _jrcDesktop.latestReport;
    if (_jrcPasteBlocked && local == _jrcKnownLocal && JRClipV2(report) &&
        [report[@"textScope"] isEqual:_jrcTextScope]) [self jrcExchangeClipboard:YES automatic:YES];
    else [self jrcRefreshClipboard];
    return YES;
}

- (void)jrcPasteCommitted {
    if (![self jrcCanUseClipboard] || !_streamView.userInteractionEnabled ||
        !_jrcPanel.hidden || self.presentedViewController || !self.view.window.isKeyWindow) return;
    // The host synthesizes Ctrl only when the physical key is not held.
    int down = LiSendKeyboardEvent(0x8056, KEY_ACTION_DOWN, MODIFIER_CTRL);
    int up = LiSendKeyboardEvent(0x8056, KEY_ACTION_UP, MODIFIER_CTRL);
    if (down || up) [self jrcClipMessage:@"已发送到电脑剪贴板，请手动粘贴。"];
}

- (void)jrcFinishClipboard:(JRClipOutcome)state item:(NSDictionary *)item revision:(NSString *)revision
                  previous:(NSString *)previous local:(NSInteger)before sending:(BOOL)sending automatic:(BOOL)automatic {
    UIPasteboard *board = UIPasteboard.generalPasteboard;
    BOOL unchanged = before == board.changeCount;
    BOOL expired = automatic && _jrcPasteUntil > 0 && _jrcPasteUntil <= CACurrentMediaTime() && _jrcPasteLocal == before;
    BOOL paste = sending && unchanged && state == JRClipComplete &&
        (automatic ? _jrcPasteUntil > CACurrentMediaTime() && _jrcPasteLocal == before : !_jrcPanel.hidden);
    _jrcPasteUntil = 0;
    _jrcClipAfter = NSProcessInfo.processInfo.systemUptime;
    NSString *message;
    if (state == JRClipComplete) _jrcPasteBlocked = NO;
    if (state == JRClipComplete && item && unchanged) {
        [board setItems:@[item] options:@{UIPasteboardOptionLocalOnly:@YES}];
        _jrcKnownLocal = board.changeCount;
        if (_jrcRemoteCopy) _jrcRemoteCopyLocal = _jrcKnownLocal;
        _jrcTextRevision = revision;
        message = @"已复制到 iPad。";
    } else if (state == JRClipComplete && sending) {
        _jrcKnownLocal = before;
        _jrcTextRevision = revision;
        message = expired ? @"已复制到电脑，粘贴等待已超时。请再按 Ctrl+V。" : @"已复制到电脑。";
    } else if (state == JRClipChanged || !unchanged) {
        // Leave both counters untouched. A fresh observation decides whether
        // one side superseded the transfer or both sides have newer data.
        message = @"剪贴板已变化，已取消本次传输。";
    } else {
        _jrcKnownLocal = before;
        _jrcTextRevision = revision ?: previous;
        if (sending && _jrcTextSync.on) _jrcPasteBlocked = YES;
        if (state == JRClipDenied) {
            if (_jrcTextSync.on) [self jrcStopTextSync];
            message = @"未能读取 iPad 剪贴板。请检查系统粘贴权限，或手动粘贴。";
        } else if (state == JRClipOmitted) message = @"已跳过文件、受保护或不支持的内容。";
        else if (state == JRClipNoRoom) message = @"可用内存不足，已保留原剪贴板。";
        else if (state == JRClipInvalid) message = @"剪贴板格式无效，未同步。";
        else message = @"未收到完整确认，请重新复制。";
    }
    [self jrcClipMessage:message];
    [self jrcUpdateClipboardUI:_jrcDesktop.latestReport];
    if (!automatic) UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, message);
    if (paste) {
        if (!automatic) [self jrcClosePanel];
        [self jrcPasteCommitted];
    }
    [_jrcDesktop startReport];
}

- (void)jrcExchangeClipboard:(BOOL)sending automatic:(BOOL)automatic {
    if (![self jrcCanUseClipboard] || _jrcCopying || (automatic && !_jrcTextSync.on)) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    BOOL bundle = JRClipV2(report);
    if (!report || (report[@"sessionAccess"] && !JRClipGrant(report)) || (sending && !bundle)) return;
    NSString *scope = report[@"textScope"], *previous = report[@"clipboardRevision"];
    StreamConfiguration *config = self.streamConfig;
    JRDesktopClient *client = [[JRDesktopClient alloc] initWithAddress:config.host httpsPort:config.httpsPort
                                                          serverCert:config.serverCert];
    if (!client) return;
    _jrcTextClient = client;
    _jrcCopying = YES;
    [self jrcUpdateClipboardUI:report];
    [self jrcClipMessage:sending ? @"正在发送剪贴板…" : @"正在接收剪贴板…"];
    NSInteger before = UIPasteboard.generalPasteboard.changeCount;
    __weak typeof(self) weakSelf = self;
    BOOL (^active)(void) = ^BOOL {
        typeof(self) owner = weakSelf;
        if (![owner jrcCanUseClipboard] || owner->_jrcTextClient != client ||
            (automatic && !owner->_jrcTextSync.on)) return NO;
        NSDictionary *current = owner->_jrcDesktop.latestReport;
        return current && JRClipV2(current) == bundle &&
               (scope ? [current[@"textScope"] isEqual:scope] : !current[@"sessionAccess"]);
    };
    BOOL (^valid)(void) = ^BOOL {
        return active() && UIPasteboard.generalPasteboard.changeCount == before;
    };
    void (^done)(JRClipOutcome, NSDictionary *, NSString *) = ^(JRClipOutcome state, NSDictionary *item, NSString *revision) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            [client close];
            if (!owner || owner->_jrcTextClient != client) return;
            if (!active()) { [owner jrcStopTextSync]; return; }
            owner->_jrcClipRead = nil;
            owner->_jrcTextClient = nil;
            owner->_jrcCopying = NO;
            [owner jrcFinishClipboard:state item:item revision:revision previous:previous
                                local:before sending:sending automatic:automatic];
        });
    };
    if (!bundle) {
        [client readTextSince:automatic ? _jrcTextRevision : nil scope:scope completion:^(NSString *text, NSString *revision) {
            if (automatic && revision && ![revision isEqual:previous]) {
                done(JRClipChanged, nil, nil);
                return;
            }
            NSDictionary *item = text ? @{@"public.utf8-plain-text":text} : nil;
            done(text ? JRClipComplete : revision ? JRClipOmitted : JRClipUnavailable, item, revision);
        }];
        return;
    }

    void (^exchange)(NSString *, NSData *) = ^(NSString *revision, NSData *payload) {
        JRClipTransfer *transfer = [[JRClipTransfer alloc] initWithScope:scope revision:revision upload:payload];
        if (!transfer) { done(JRClipInvalid, nil, nil); return; }
        [client advanceClipboard:transfer valid:valid pace:^unsigned {
            typeof(self) owner = weakSelf;
            if (!owner) return 0;
            int target = owner->_jrcBudgetKbps * owner->_jrcRate.target / 1000;
            unsigned delay = JRClipDelayMs(JRLinkUnderPressure(&owner->_jrcRate, CACurrentMediaTime()),
                                           owner->_jrcPoor, target);
            [owner jrcClipMessage:delay
                ? (sending ? @"网络拥塞，正在减速发送剪贴板…" : @"网络拥塞，正在减速接收剪贴板…")
                : (sending ? @"正在发送剪贴板…" : @"正在接收剪贴板…")];
            return delay;
        } completion:done];
    };
    if (!sending && (automatic || _jrcPanel.hidden)) { exchange(previous, nil); return; }
    if (!sending) {
        // Explicit copy may follow the Windows copy command before telemetry
        // updates. Obtain metadata only, then read that exact revision.
        [client readPath:@"/jrc/desktop" done:^(NSDictionary *fresh) {
            if (![fresh[@"protocol"] isEqual:@1] || !JRClipV2(fresh) || ![fresh[@"textScope"] isEqual:scope])
                done(JRClipUnavailable, nil, nil);
            else exchange(fresh[@"clipboardRevision"], nil);
        }];
        return;
    }
    if (!valid()) { done(JRClipChanged, nil, nil); return; }
    NSArray<NSItemProvider *> *items = UIPasteboard.generalPasteboard.itemProviders;
    if (!items.count) { done(JRClipDenied, nil, nil); return; }
    if (items.count != 1) { done(JRClipOmitted, nil, nil); return; }
    NSItemProvider *provider = items.firstObject;
    NSArray *types = JRClipTypes(provider.registeredTypeIdentifiers, automatic);
    if (!types.count) { done(JRClipOmitted, nil, nil); return; }
    [self jrcLoadProvider:provider types:types values:[NSMutableDictionary dictionary] valid:valid
               completion:^(JRClipOutcome state, NSData *payload) {
        if (state == JRClipComplete && payload.length) exchange(previous, payload);
        else done(state, nil, nil);
    }];
}

- (void)jrcCopyRemoteText {
    [self jrcExchangeClipboard:NO automatic:NO];
}

// A forwarded Ctrl+C and the Windows application's clipboard update are
// asynchronous. Only a newer revision may replace the iPad's local clipboard.
- (void)jrcAwaitCopy:(NSUInteger)token previous:(NSString *)previous scope:(NSString *)scope
               local:(NSInteger)local deadline:(CFTimeInterval)deadline {
    if (token != _jrcCopyToken || ![self jrcCanUseClipboard] || !_streamView.userInteractionEnabled ||
        UIPasteboard.generalPasteboard.changeCount != local || CACurrentMediaTime() >= deadline) return;
    NSDictionary *report = _jrcDesktop.latestReport;
    if (![report[@"textScope"] isEqual:scope]) return;
    NSString *latest = report[@"clipboardRevision"];
    if (latest && ![latest isEqual:previous]) {
        if (_jrcTextSync.on) [self jrcRefreshClipboard];
        else [self jrcCopyRemoteText];
        return;
    }
    [_jrcDesktop startReport];
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 120 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        [weakSelf jrcAwaitCopy:token previous:previous scope:scope local:local deadline:deadline];
    });
}

- (void)jrcDidSendCopy {
    if (![self jrcCanUseClipboard]) return;
    // A remote C/X supersedes pending iPad transfers, even before a fresh
    // revision arrives. Keep automatic sync active for subsequent copies.
    [self jrcCancelClipboardTransfer];
    _jrcRemoteCopy = YES;
    _jrcRemoteCopyLocal = _jrcKnownLocal = UIPasteboard.generalPasteboard.changeCount;
    [self jrcClipMessage:nil];
    [self jrcUpdateClipboardUI:_jrcDesktop.latestReport];
    NSDictionary *report = _jrcDesktop.latestReport;
    if (!JRClipGrant(report)) return;
    [self jrcAwaitCopy:++_jrcCopyToken previous:report[@"clipboardRevision"] scope:report[@"textScope"]
                 local:_jrcRemoteCopyLocal deadline:CACurrentMediaTime() + 2.5];
}
