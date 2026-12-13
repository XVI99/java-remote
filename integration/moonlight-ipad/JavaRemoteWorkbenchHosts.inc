// MainFrameViewController owns the stream segue. Selection stays local to the
// workbench until the user explicitly starts a connection.
- (void)updateHosts {
    if (!hostScrollView) return;
    if (!_jrcWorkbench) {
        _jrcWorkbench = [[JRWorkbenchView alloc] initWithFrame:hostScrollView.bounds];
        _jrcWorkbench.delegate = self;
        _jrcWorkbench.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
        [hostScrollView addSubview:_jrcWorkbench];
    }
    [_jrcWorkbench showHosts:[[self jrcAccountHosts] sortedArrayUsingSelector:@selector(compareName:)]
                     account:[self jrcAccountName] status:[self jrcAccountStatus]];
    [_jrcWorkbench showInboxStatus:_jrcReceiver.status];
    [self jrcSelectionChanged];
}

- (void)jrcSelectionChanged {
    [_jrcFileSheet checkSelection];
    [_jrcReceiver focus:[_jrcWorkbench currentIdentifier]];
}

- (void)jrcOpenInbox {
    if (!_jrcAccount || _jrcSigningOut || _background || _selectedHost || !_jrcReceiver ||
        self.presentedViewController || UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    JRFileInboxSheet *inbox = [[JRFileInboxSheet alloc] initWithReceiver:_jrcReceiver];
    UINavigationController *sheet = [[UINavigationController alloc] initWithRootViewController:inbox];
    sheet.modalPresentationStyle = UIModalPresentationFormSheet;
    sheet.preferredContentSize = CGSizeMake(520, 620);
    [self presentViewController:sheet animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)jrcSendFileTo:(TemporaryHost *)host { [self jrcFilePanel:host browsing:NO]; }
- (void)jrcBrowseFilesOn:(TemporaryHost *)host { [self jrcFilePanel:host browsing:YES]; }

- (void)jrcFilePanel:(TemporaryHost *)host browsing:(BOOL)browsing {
    JRCAccount *account = _jrcAccount;
    if (!account || _background || _jrcSigningOut || _selectedHost || self.presentedViewController ||
        ![_jrcWorkbench isSelected:host] || host.state != StateOnline || host.pairState != PairStatePaired ||
        UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    NSDictionary *peer = [_jrcRows[host.uuid] copy];
    NSData *pin = [_jrcPins[host.uuid] copy];
    if (!pin.length || ![pin isEqual:host.serverCert] || ![JRCDigest(pin) isEqual:peer[@"certificate"]] ||
        ![peer[@"id"] isEqual:host.uuid] || [peer[@"removed"] boolValue]) return;
    UIViewController<JRFilePanel> *settings;
    if (browsing) {
        JRFileBrowser *browser = [[JRFileBrowser alloc] initWithAccount:account peer:peer pin:pin];
        browser.localPath = _jrcReceiver.folder.localPath;
        settings = browser;
    } else {
        settings = [[JRFileSheet alloc] initWithAccount:account peer:peer pin:pin];
    }
    __weak typeof(self) weakSelf = self;
    settings.isCurrent = ^BOOL {
        typeof(self) owner = weakSelf;
        if (!owner || owner->_jrcAccount != account || owner->_jrcSigningOut || owner->_selectedHost ||
            ![owner->_jrcWorkbench isSelected:host] || owner->_jrcHosts[peer[@"id"]] != host ||
            ![owner->_jrcPins[peer[@"id"]] isEqual:pin] || ![host.serverCert isEqual:pin]) return NO;
        NSDictionary *current = owner->_jrcRows[peer[@"id"]];
        for (NSString *key in @[@"id", @"name", @"certificate", @"address", @"port"])
            if (![current[key] isEqual:peer[key]]) return NO;
        return ![current[@"removed"] boolValue];
    };
    _jrcFileSheet = settings;
    UINavigationController *sheet = [[UINavigationController alloc] initWithRootViewController:settings];
    sheet.modalPresentationStyle = UIModalPresentationFormSheet;
    sheet.modalInPresentation = YES;
    sheet.preferredContentSize = CGSizeMake(560, 664);
    [self presentViewController:sheet animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)jrcShowQuality {
    JRQualityController *settings = [JRQualityController new];
    __weak MainFrameViewController *weakSelf = self;
    settings.didSave = ^{ [weakSelf updateHosts]; };
    UINavigationController *sheet = [[UINavigationController alloc] initWithRootViewController:settings];
    sheet.modalPresentationStyle = UIModalPresentationFormSheet;
    sheet.preferredContentSize = CGSizeMake(510, UIContentSizeCategoryIsAccessibilityCategory(self.traitCollection.preferredContentSizeCategory) ? 640 : 464);
    [self presentViewController:sheet animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)jrcLaunchDesktop {
    TemporaryHost *host = _selectedHost;
    NSString *account = [self jrcAccountName];
    NSString *endpoint = host.activeAddress;
    NSData *certificate = host.serverCert;
    if (!host || !account.length || !endpoint.length || !certificate.length) {
        [self pairFailed:@"未能确认主机地址和配对证书。请重新连接。"];
        return;
    }

    // Read a fresh list from this paired host, never a cached app or the first
    // entry in the list. The server can change the Desktop ID between launches.
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        HttpManager *manager = [[HttpManager alloc] initWithAddress:endpoint httpsPort:host.httpsPort
                                                       serverCert:certificate];
        AppListResponse *response = [AppListResponse new];
        NSURLRequest *request = [manager newAppListRequest];
        if (request) {
            [manager executeRequestSynchronously:[HttpRequest requestForResponse:response withUrlRequest:request]];
        }
        TemporaryApp *desktop = nil;
        if ([response isStatusOk]) {
            for (TemporaryApp *app in [response getAppList]) {
                if (app.id.length && app.name.length && [app.name caseInsensitiveCompare:@"Desktop"] == NSOrderedSame) {
                    desktop = app;
                    break;
                }
            }
        }

        dispatch_async(dispatch_get_main_queue(), ^{
            if (self->_selectedHost != host) return;
            [self hideLoadingFrame:^{
                if (self->_selectedHost != host) return;
                [self showHostSelectionView];
                [self updateHosts];
                if (![account isEqualToString:[self jrcAccountName]] ||
                    ![[self jrcAccountHosts] containsObject:host] ||
                    ![host.activeAddress isEqualToString:endpoint] ||
                    ![host.serverCert isEqualToData:certificate] ||
                    UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
                if (!desktop) {
                    NSString *message = [response isStatusOk]
                        ? @"这台电脑未提供 Desktop。请检查 Windows 端的远程桌面配置。"
                        : @"未能读取远程桌面信息。请检查网络和设备配对状态后重试。";
                    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"无法打开桌面"
                        message:message preferredStyle:UIAlertControllerStyleAlert];
                    [alert addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
                    [self presentViewController:alert animated:YES completion:nil];
                    return;
                }
                desktop.host = host;
                [self prepareToStreamApp:desktop];
                [self->_jrcReceiver stream:self->_jrcRows[host.uuid] pin:certificate];
                [self performSegueWithIdentifier:@"createStreamFrame" sender:nil];
            }];
        });
    });
}
