// iPad-only MainFrameViewController methods. No write to Moonlight's global
// host database or shortcuts. The authenticated account owns the entire list.
- (NSString *)jrcAccountName { return _jrcAccount.name; }

- (NSArray<TemporaryHost *> *)jrcAccountHosts {
    return _jrcHosts.allValues ?: @[];
}

- (NSString *)jrcAccountStatus {
    if (_jrcAccountNote) return _jrcAccountNote;
    if (!_jrcAccount) return @"未登录";
    if (!_jrcHosts.count) return @"请添加 Windows 设备";
    NSUInteger count = 0;
    for (TemporaryHost *host in _jrcHosts.allValues) if (host.state == StateOnline) count++;
    if (count) return [NSString stringWithFormat:@"%lu 台设备在线", (unsigned long)count];
    return _jrcPending.count ? @"正在同步设备…" : @"暂无在线设备";
}

- (void)jrcAccountMessage:(NSString *)message {
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"JavaRemote" message:message preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)jrcRefreshDevices {
    for (NSString *identifier in _jrcRows) {
        NSDictionary *row = _jrcRows[identifier];
        if ([row[@"removed"] boolValue]) {
            [_jrcHosts removeObjectForKey:identifier];
            [_jrcVerified removeObjectForKey:identifier];
            [_jrcPins removeObjectForKey:identifier];
            continue;
        }
        TemporaryHost *host = _jrcHosts[identifier] ?: [TemporaryHost new];
        host.uuid = identifier;
        host.name = row[@"name"];
        host.activeAddress = host.address = [NSString stringWithFormat:@"%@:%@", row[@"address"], row[@"port"]];
        host.httpsPort = [row[@"port"] intValue] - 5;
        host.state = _jrcVerified[identifier] && [_jrcVerified[identifier] timeIntervalSinceNow] > -25 ? StateOnline : StateOffline;
        NSData *cert = _jrcPins[identifier];
        host.serverCert = [JRCDigest(cert) isEqual:row[@"certificate"]] ? cert : nil;
        host.pairState = host.serverCert ? PairStatePaired : PairStateUnpaired;
        _jrcHosts[identifier] = host;
    }
    [self updateHosts];
}

- (void)jrcSaveDevices:(BOOL)immediate {
    if (!_jrcAccount || (!immediate && _jrcLastSave && [_jrcLastSave timeIntervalSinceNow] > -30)) return;
    NSData *cache = [NSPropertyListSerialization dataWithPropertyList:@{@"devices": _jrcRows.allValues, @"pins": _jrcPins}
                               format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil];
    if (cache && JRCWrite(_jrcAccount.slot, cache)) _jrcLastSave = NSDate.date;
    else _jrcAccountNote = @"钥匙串不可用，设备列表未保存";
}

- (void)jrcUseAccount:(JRCAccount *)account {
    [_jrcSyncQueue cancelAllOperations];
    _jrcAccount = account;
    _jrcLastSave = nil;
    _jrcAccountNote = nil;
    _jrcRows = [NSMutableDictionary dictionary];
    _jrcPins = [NSMutableDictionary dictionary];
    _jrcHosts = [NSMutableDictionary dictionary];
    _jrcVerified = [NSMutableDictionary dictionary];
    _jrcPending = [NSMutableSet set];
    NSData *data = account ? JRCRead(account.slot) : nil;
    NSDictionary *cache = data ? [NSPropertyListSerialization propertyListWithData:data options:0 format:NULL error:nil] : nil;
    if ([cache isKindOfClass:NSDictionary.class] && JRCDeviceList(cache[@"devices"]) &&
        [cache[@"pins"] isKindOfClass:NSDictionary.class]) {
        for (NSDictionary *row in cache[@"devices"]) {
            NSString *identifier = row[@"id"];
            if ([identifier isEqual:account.deviceID]) continue;
            _jrcRows[identifier] = row;
            NSData *pin = cache[@"pins"][identifier];
            if ([pin isKindOfClass:NSData.class] && [JRCDigest(pin) isEqual:row[@"certificate"]]) _jrcPins[identifier] = pin;
        }
    }
    [self jrcRefreshDevices];
    [self jrcSyncPeers];
}

- (void)jrcRestoreAccount {
    _jrcSyncQueue = [NSOperationQueue new];
    _jrcSyncQueue.maxConcurrentOperationCount = 4;
    UIApplication.sharedApplication.shortcutItems = @[];
    NSData *data = JRCRead(@"account");
    NSDictionary *saved = data ? [NSPropertyListSerialization propertyListWithData:data options:0 format:NULL error:nil] : nil;
    JRCAccount *account = nil;
    if ([saved isKindOfClass:NSDictionary.class] && _clientCert.length) {
        account = [[JRCAccount alloc] initWithName:saved[@"name"] key:saved[@"key"] certificate:_clientCert];
    }
    [self jrcUseAccount:account];
    __weak MainFrameViewController *weakSelf = self;
    [NSTimer scheduledTimerWithTimeInterval:12 repeats:YES block:^(NSTimer *timer) {
        MainFrameViewController *controller = weakSelf;
        if (!controller) { [timer invalidate]; return; }
        if (controller.viewIfLoaded.window && UIApplication.sharedApplication.applicationState == UIApplicationStateActive)
            [controller jrcSyncPeers];
    }];
}

- (void)jrcSignIn:(NSArray<UITextField *> *)fields remember:(BOOL)remember {
    NSString *name = JRCNormalize(fields[0].text);
    NSString *password = fields[1].text;
    fields[1].text = @"";
    if (!name || !password.length || password.length > 1024) {
        [self jrcAccountMessage:@"请输入有效的账号和密码。"];
        return;
    }
    _jrcAccountNote = @"正在登录…";
    [self updateHosts];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSData *key = JRCKey(name, password);
        JRCAccount *account = [[JRCAccount alloc] initWithName:name key:key certificate:self->_clientCert];
        NSData *data = remember && account ? [NSPropertyListSerialization dataWithPropertyList:@{@"name": name, @"key": key}
                              format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil] : nil;
        BOOL success = account && (!remember || data) && JRCWrite(@"account", data);
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_jrcAccountNote = nil;
            if (success) [self jrcUseAccount:account];
            else {
                [self updateHosts];
                [self jrcAccountMessage:@"登录失败，请确认钥匙串可用。"];
            }
        });
    });
}

- (void)jrcAccountAction {
    if (_selectedHost || (!_jrcAccount && _jrcAccountNote)) return;
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:_jrcAccount ? _jrcAccount.name : @"登录 JavaRemote"
        message:_jrcAccount ? @"退出后将清除本机的登录凭据。" : @"请使用与 Windows 相同的账号和密码。添加设备时会验证双方身份。"
        preferredStyle:UIAlertControllerStyleAlert];
    if (_jrcAccount) {
        [alert addAction:[UIAlertAction actionWithTitle:@"退出登录" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
            if (!JRCWrite(@"account", nil)) { [self jrcAccountMessage:@"钥匙串不可用，未能退出登录。"]; return; }
            [self jrcUseAccount:nil];
        }]];
    } else {
        [alert addTextFieldWithConfigurationHandler:^(UITextField *field) {
            field.placeholder = @"账号";
            field.autocapitalizationType = UITextAutocapitalizationTypeNone;
            field.autocorrectionType = UITextAutocorrectionTypeNo;
            field.textContentType = UITextContentTypeUsername;
        }];
        [alert addTextFieldWithConfigurationHandler:^(UITextField *field) {
            field.placeholder = @"密码";
            field.secureTextEntry = YES;
            field.textContentType = UITextContentTypePassword;
        }];
        NSArray *fields = alert.textFields;
        [alert addAction:[UIAlertAction actionWithTitle:@"登录并记住" style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
            [self jrcSignIn:fields remember:YES];
        }]];
        [alert addAction:[UIAlertAction actionWithTitle:@"仅本次登录" style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
            [self jrcSignIn:fields remember:NO];
        }]];
    }
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)jrcMerge:(NSDictionary *)data restore:(BOOL)restore {
    // Signed gossip conveys membership and removals. It never conveys presence.
    for (NSDictionary *row in data[@"devices"]) {
        NSString *identifier = row[@"id"];
        if ([identifier isEqual:_jrcAccount.deviceID]) continue;
        NSDictionary *old = _jrcRows[identifier];
        long long revision = [row[@"revision"] longLongValue], prior = [old[@"revision"] longLongValue];
        if ((!old && _jrcRows.count < 96) || (old && (revision > prior ||
            (revision == prior && [row[@"seen"] longLongValue] > [old[@"seen"] longLongValue])))) {
            if (![row[@"address"] isEqual:old[@"address"]] || ![row[@"certificate"] isEqual:old[@"certificate"]] ||
                ![row[@"port"] isEqual:old[@"port"]]) [_jrcVerified removeObjectForKey:identifier];
            _jrcRows[identifier] = row;
        }
    }
    NSMutableDictionary *peer = [data[@"self"] mutableCopy];
    NSString *identifier = peer[@"id"];
    NSDictionary *old = _jrcRows[identifier];
    if ((!old && _jrcRows.count >= 96) || (!restore && [old[@"removed"] boolValue])) return;
    long long revision = [old[@"revision"] longLongValue];
    if (restore && [old[@"removed"] boolValue]) revision = MAX(JRCNow(), revision + 1);
    peer[@"revision"] = @(revision);
    peer[@"seen"] = @(JRCNow());
    _jrcRows[identifier] = [peer copy];
    _jrcVerified[identifier] = NSDate.date;
}

- (void)jrcSyncPeers {
    if (!_jrcAccount || _background || _selectedHost || _jrcPending.count || !_jrcRows.count) return;
    [self jrcRefreshDevices];
    JRCAccount *account = _jrcAccount;
    NSArray *rows = _jrcRows.allValues;
    for (NSDictionary *row in rows) {
        NSString *address = row[@"address"];
        if ([_jrcPending containsObject:address] || [row[@"removed"] boolValue]) continue;
        [_jrcPending addObject:address];
        [_jrcSyncQueue addOperationWithBlock:^{
            NSString *error = nil;
            NSDictionary *data = [account exchange:address devices:rows pin:nil error:&error];
            dispatch_async(dispatch_get_main_queue(), ^{
                if (account != self->_jrcAccount) return;
                [self->_jrcPending removeObject:address];
                if (self->_selectedHost) return;
                if (data) {
                    [self jrcMerge:data restore:NO];
                    [self jrcSaveDevices:NO];
                }
                if (!self->_jrcPending.count || data) [self jrcRefreshDevices];
            });
        }];
    }
}

- (void)jrcForgetHost:(TemporaryHost *)host {
    if (_selectedHost || !_jrcAccount || _jrcHosts[host.uuid] != host) return;
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"移除设备"
        message:[NSString stringWithFormat:@"从当前账号移除“%@”？移除记录会同步到同账号的其他设备。", host.name]
        preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"移除" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        NSMutableDictionary *row = [self->_jrcRows[host.uuid] mutableCopy];
        row[@"revision"] = @(MAX(JRCNow(), [row[@"revision"] longLongValue] + 1));
        row[@"seen"] = @(JRCNow());
        row[@"removed"] = @YES;
        self->_jrcRows[host.uuid] = [row copy];
        [self jrcRefreshDevices];
        [self jrcSaveDevices:YES];
        [self jrcSyncPeers];
    }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)addHostClicked {
    if (!_jrcAccount) { [self jrcAccountAction]; return; }
    if (_selectedHost) return;
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"添加设备"
        message:@"输入 Windows 的 Tailscale IPv4，串流端口将自动同步。" preferredStyle:UIAlertControllerStyleAlert];
    [alert addTextFieldWithConfigurationHandler:^(UITextField *field) {
        field.placeholder = @"100.x.x.x";
        field.keyboardType = UIKeyboardTypeNumbersAndPunctuation;
    }];
    UITextField *field = alert.textFields.firstObject;
    [alert addAction:[UIAlertAction actionWithTitle:@"添加" style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
        NSString *address = [field.text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
        if (!JRCTailscale(address)) { [self jrcAccountMessage:@"请输入有效的 Tailscale IPv4 地址。"]; return; }
        [self jrcCheckAddress:address host:nil];
    }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)hostClicked:(TemporaryHost *)host view:(UIView *)view {
    if (!_jrcAccount) { [self jrcAccountAction]; return; }
    if (_selectedHost || !host || _jrcHosts[host.uuid] != host) return;
    _selectedHost = host;
    [self jrcCheckAddress:_jrcRows[host.uuid][@"address"] host:host];
}

- (void)jrcCheckAddress:(NSString *)address host:(TemporaryHost *)host {
    JRCAccount *account = _jrcAccount;
    NSArray *rows = _jrcRows.allValues;
    [self showLoadingFrame:^{
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            NSString *error = nil;
            NSDictionary *result = [account exchange:address devices:rows pin:nil error:&error];
            dispatch_async(dispatch_get_main_queue(), ^{
                if (account != self->_jrcAccount || self->_selectedHost != host) { [self hideLoadingFrame:nil]; return; }
                NSString *identifier = result[@"self"][@"id"];
                if (!result || (host && ![host.uuid isEqual:identifier])) {
                    [self pairFailed:error ?: @"设备身份已变化，请重新添加。"];
                    return;
                }
                [self jrcMerge:result restore:!host];
                [self jrcRefreshDevices];
                [self jrcSaveDevices:YES];
                if (!self->_jrcHosts[identifier]) { [self pairFailed:@"此设备已被移除或设备列表已满。"]; return; }
                if (host) [self jrcConnectHost:host peer:result[@"self"]];
                else [self hideLoadingFrame:^{ [self jrcSyncPeers]; }];
            });
        });
    }];
}

// Sunshine hashes the exact client PEM bytes submitted by PairManager.
// The signed server certificate, in contrast, is SHA-256 over DER.
// Windows will approve exactly one matching native request for this intent.
- (void)jrcConnectHost:(TemporaryHost *)host peer:(NSDictionary *)peer {
    JRCAccount *account = _jrcAccount;
    HttpManager *http = [[HttpManager alloc] initWithHost:host];
    PairManager *pair = [[PairManager alloc] initWithManager:http clientCert:_clientCert callback:self];
    pair.jrcPinned = host.serverCert.length > 0;
    pair.jrcApprove = ^NSString *(NSString *pin, NSString *__autoreleasing *error) {
        NSDictionary *result = [account exchange:peer[@"address"] devices:nil pin:pin error:error];
        if (!result) return nil;
        NSDictionary *target = result[@"self"];
        for (NSString *field in @[@"id", @"address", @"port", @"certificate"]) {
            if (![target[field] isEqual:peer[field]]) {
                *error = @"设备身份或证书已变化，请重新连接。";
                return nil;
            }
        }
        return target[@"certificate"];
    };
    [_opQueue addOperation:pair];
}

- (void)startPairing:(NSString *)PIN {
    // No PIN dialog on iPad. jrcApprove authorizes on the account channel.
}

- (void)pairFailed:(NSString *)message {
    dispatch_async(dispatch_get_main_queue(), ^{
        [self hideLoadingFrame:^{
            [self showHostSelectionView];
            [self jrcAccountMessage:message ?: @"设备连接失败，请检查 Windows 端登录和连接状态。"];
        }];
    });
}

- (void)pairSuccessful:(NSData *)serverCert {
    dispatch_async(dispatch_get_main_queue(), ^{
        TemporaryHost *host = self->_selectedHost;
        if (!host || ![JRCDigest(serverCert) isEqual:self->_jrcRows[host.uuid][@"certificate"]]) {
            [self pairFailed:@"Windows 主机证书验证失败。"];
            return;
        }
        self->_jrcPins[host.uuid] = serverCert;
        host.serverCert = serverCert;
        host.pairState = PairStatePaired;
        [self jrcSaveDevices:YES];
        [self alreadyPaired];
    });
}
