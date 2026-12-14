// iPad-only MainFrameViewController methods. No write to Moonlight's global
// host database or shortcuts. The authenticated account owns the entire list.
- (NSString *)jrcAccountName { return _jrcAccount.name; }

- (NSArray<TemporaryHost *> *)jrcAccountHosts {
    return _jrcHosts.allValues ?: @[];
}

- (NSString *)jrcAccountStatus {
    if (_jrcAccountNote) return _jrcAccountNote;
    if (!_jrcAccount) return @"未登录";
    if (!_jrcHosts.count) return @"点“添加设备”，输入电脑的 Tailscale IPv4";
    NSUInteger count = 0;
    for (TemporaryHost *host in _jrcHosts.allValues) if (host.state == StateOnline) count++;
    if (count) return [NSString stringWithFormat:@"%lu 台设备在线", (unsigned long)count];
    return _jrcPending.count ? @"正在同步设备…" : @"暂无在线设备";
}

- (void)jrcAccountMessage:(NSString *)message {
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"giantsRemote" message:message preferredStyle:UIAlertControllerStyleAlert];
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
        NSTimeInterval age = -[_jrcVerified[identifier] timeIntervalSinceNow];
        host.state = JRCHasHost(row) && _jrcVerified[identifier] && age >= 0 && age < 25 ? StateOnline : StateOffline;
        NSData *cert = _jrcPins[identifier];
        host.serverCert = [JRCDigest(cert) isEqual:row[@"certificate"]] ? cert : nil;
        host.pairState = host.serverCert ? PairStatePaired : PairStateUnpaired;
        _jrcHosts[identifier] = host;
    }
    [_jrcReceiver reconcile:_jrcRows pins:_jrcPins];
    [self updateHosts];
}

static NSDictionary *JRCLoadDevices(JRCAccount *account) {
    NSData *data = account ? JRCRead(account.slot) : nil;
    id cache = data ? [NSPropertyListSerialization propertyListWithData:data options:0 format:NULL error:nil] : nil;
    if (![cache isKindOfClass:NSDictionary.class] || !JRCStoredDevices(cache[@"devices"]) ||
        ![cache[@"pins"] isKindOfClass:NSDictionary.class]) return nil;
    return cache;
}

- (void)jrcSaveDevices:(BOOL)immediate {
    if (!_jrcAccount || _jrcSigningOut || (!immediate && _jrcLastSave &&
        [_jrcLastSave timeIntervalSinceNow] > -30 && [_jrcLastSave timeIntervalSinceNow] <= 0)) return;
    JRCAccount *account = _jrcAccount;
    NSDictionary *snapshot = @{@"devices":_jrcRows.allValues, @"pins":_jrcPins.copy};
    NSUInteger generation = ++_jrcSaveGeneration;
    _jrcLastSave = NSDate.date;
    dispatch_async(_jrcStorage, ^{
        NSData *cache = [NSPropertyListSerialization dataWithPropertyList:snapshot
                                   format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil];
        BOOL ok = cache && JRCWrite(account.slot, cache);
        dispatch_async(dispatch_get_main_queue(), ^{
            if (account != self->_jrcAccount || generation != self->_jrcSaveGeneration) return;
            NSString *failure = @"钥匙串不可用，设备列表未保存";
            if (!ok) {
                self->_jrcAccountNote = failure;
                self->_jrcLastSave = nil;
            } else if ([self->_jrcAccountNote isEqual:failure]) {
                self->_jrcAccountNote = nil;
            } else return;
            [self updateHosts];
        });
    });
}

- (void)jrcStartReceiver {
    [_jrcReceiver stop];
    _jrcReceiver = _jrcAccount ? [[JRFileReceiver alloc] initWithAccount:_jrcAccount] : nil;
    __weak typeof(self) weakSelf = self;
    _jrcReceiver.didUpdate = ^(NSString *status) {
        typeof(self) owner = weakSelf;
        if (owner && owner.viewIfLoaded.window) [owner->_jrcWorkbench showInboxStatus:status];
    };
    _jrcReceiver.resync = ^{ [weakSelf jrcSyncPeers]; };
}

- (void)jrcUseAccount:(JRCAccount *)account cache:(NSDictionary *)cache {
    [_jrcFileSheet invalidateTransfer];
    ++_jrcSaveGeneration;
    [_jrcSyncQueue cancelAllOperations];
    _jrcAccount = account;
    [self jrcStartReceiver];
    _jrcLastSave = nil;
    _jrcAccountNote = nil;
    _jrcRows = [NSMutableDictionary dictionary];
    _jrcPins = [NSMutableDictionary dictionary];
    _jrcHosts = [NSMutableDictionary dictionary];
    _jrcVerified = [NSMutableDictionary dictionary];
    _jrcPending = [NSMutableSet set];
    if (cache) {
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
    _jrcStorage = dispatch_queue_create("io.javaremote.ipad.account", DISPATCH_QUEUE_SERIAL);
    _jrcAccountNote = @"正在恢复登录…";
    NSData *certificate = [_clientCert copy];
    dispatch_async(_jrcStorage, ^{
        NSData *data = JRCRead(@"account");
        NSDictionary *saved = data ? [NSPropertyListSerialization propertyListWithData:data options:0 format:NULL error:nil] : nil;
        JRCAccount *account = nil;
        if ([saved isKindOfClass:NSDictionary.class] && certificate.length)
            account = [[JRCAccount alloc] initWithName:saved[@"name"] key:saved[@"key"] certificate:certificate];
        NSDictionary *cache = JRCLoadDevices(account);
        dispatch_async(dispatch_get_main_queue(), ^{ [self jrcUseAccount:account cache:cache]; });
    });
    __weak MainFrameViewController *weakSelf = self;
    [NSTimer scheduledTimerWithTimeInterval:8 repeats:YES block:^(NSTimer *timer) {
        MainFrameViewController *controller = weakSelf;
        if (!controller) { [timer invalidate]; return; }
        if (controller.viewIfLoaded.window && UIApplication.sharedApplication.applicationState == UIApplicationStateActive)
            [controller jrcSyncPeers];
    }];
}

- (void)jrcSignIn:(NSArray<UITextField *> *)fields remember:(BOOL)remember {
    if (_jrcAccount || _selectedHost || _jrcAccountNote || fields.count != 2) return;
    NSString *name = JRCNormalize(fields[0].text);
    NSString *password = fields[1].text;
    fields[1].text = @"";
    if (!name || !password.length || password.length > 1024) {
        [self jrcAccountMessage:@"请输入有效的账号和密码。"];
        return;
    }
    _jrcAccountNote = @"正在登录…";
    [self updateHosts];
    dispatch_async(_jrcStorage, ^{
        NSData *key = JRCKey(name, password);
        JRCAccount *account = [[JRCAccount alloc] initWithName:name key:key certificate:self->_clientCert];
        NSData *data = remember && account ? [NSPropertyListSerialization dataWithPropertyList:@{@"name": name, @"key": key}
                              format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil] : nil;
        BOOL success = account && (!remember || data) && JRCWrite(@"account", data);
        NSDictionary *cache = success ? JRCLoadDevices(account) : nil;
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_jrcAccountNote = nil;
            if (success) [self jrcUseAccount:account cache:cache];
            else {
                [self updateHosts];
                [self jrcAccountMessage:@"登录失败，请确认钥匙串可用。"];
            }
        });
    });
}

- (void)jrcAccountAction {
    if (_selectedHost) return;
    if (!_jrcAccount) { [_jrcWorkbench accountAction]; return; }
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:_jrcAccount.name
        message:@"退出后将清除本机的登录凭据。" preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"退出登录" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        if (self->_jrcSigningOut || self->_selectedHost) return;
        [self->_jrcFileSheet invalidateTransfer];
        [self->_jrcReceiver stop];
        self->_jrcSigningOut = YES;
        dispatch_async(self->_jrcStorage, ^{
            BOOL ok = JRCWrite(@"account", nil);
            dispatch_async(dispatch_get_main_queue(), ^{
                self->_jrcSigningOut = NO;
                if (ok) [self jrcUseAccount:nil cache:nil];
                else {
                    [self jrcStartReceiver];
                    [self jrcAccountMessage:@"钥匙串不可用，未能退出登录。"];
                }
            });
        });
    }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (NSUInteger)jrcDeviceCount {
    NSUInteger count = 0;
    for (NSDictionary *row in _jrcRows.allValues) if (![row[@"removed"] boolValue]) count++;
    return count;
}

- (void)jrcTrimRemoved {
    if (_jrcRows.count <= 96) return;
    NSMutableArray *history = [NSMutableArray array];
    for (NSDictionary *row in _jrcRows.allValues) if ([row[@"removed"] boolValue]) [history addObject:row];
    if (history.count <= 96) return;
    [history sortUsingComparator:^NSComparisonResult(NSDictionary *a, NSDictionary *b) {
        return [b[@"revision"] compare:a[@"revision"]];
    }];
    for (NSUInteger n=96; n<history.count; n++) {
        NSString *identifier = history[n][@"id"];
        [_jrcRows removeObjectForKey:identifier];
        [_jrcVerified removeObjectForKey:identifier];
        [_jrcHosts removeObjectForKey:identifier];
        [_jrcPins removeObjectForKey:identifier];
    }
}

- (void)jrcMerge:(NSDictionary *)data restore:(BOOL)restore {
    // Deletions take effect before insertions. Gossip never grants presence.
    NSUInteger active = [self jrcDeviceCount];
    for (int pass=0; pass<2; pass++) {
        for (NSDictionary *row in data[@"devices"]) {
            BOOL deleted = [row[@"removed"] boolValue];
            if (deleted != (pass == 0)) continue;
            NSString *key = row[@"id"];
            if ([key isEqual:_jrcAccount.deviceID]) continue;
            NSDictionary *old = _jrcRows[key];
            long long revision = [row[@"revision"] longLongValue], prior = [old[@"revision"] longLongValue];
            if (old && (revision < prior || (revision == prior &&
                [row[@"seen"] longLongValue] <= [old[@"seen"] longLongValue]))) continue;
            BOOL existing = old && ![old[@"removed"] boolValue];
            if (!deleted && !existing && active >= 96) continue;
            if (deleted || ![row[@"address"] isEqual:old[@"address"]] ||
                ![row[@"certificate"] isEqual:old[@"certificate"]] || ![row[@"port"] isEqual:old[@"port"]] ||
                JRCHasHost(old) != JRCHasHost(row) || [row[@"files"] boolValue] != [old[@"files"] boolValue])
                [_jrcVerified removeObjectForKey:key];
            if (deleted && existing) active--;
            if (!deleted && !existing) active++;
            _jrcRows[key] = row;
        }
    }
    [self jrcTrimRemoved];
    NSMutableDictionary *peer = [data[@"self"] mutableCopy];
    NSString *identifier = peer[@"id"];
    NSDictionary *old = _jrcRows[identifier];
    if ((!old || [old[@"removed"] boolValue]) && active >= 96) return;
    if (!restore && [old[@"removed"] boolValue]) return;
    long long revision = [old[@"revision"] longLongValue];
    if (restore && [old[@"removed"] boolValue]) revision = MAX(JRCNow(), revision + 1);
    peer[@"revision"] = @(revision);
    peer[@"seen"] = @(JRCNow());
    for (NSString *key in _jrcVerified.allKeys) {
        if (![key isEqual:identifier] && [_jrcRows[key][@"address"] isEqual:peer[@"address"]])
            [_jrcVerified removeObjectForKey:key];
    }
    _jrcRows[identifier] = [peer copy];
    _jrcVerified[identifier] = NSDate.date;
}

- (void)jrcSyncPeers {
    if (!_jrcAccount || _jrcSigningOut || _background || _selectedHost || !_jrcRows.count) return;
    [self jrcRefreshDevices];
    JRCAccount *account = _jrcAccount;
    NSArray *rows = JRCDevicePage(_jrcRows);
    for (NSDictionary *row in _jrcRows.allValues) {
        NSString *address = row[@"address"];
        if ([_jrcPending containsObject:address] || [row[@"removed"] boolValue]) continue;
        [_jrcPending addObject:address];
        NSData *pin = _jrcPins[row[@"id"]];
        NSDate *stamp = _jrcVerified[row[@"id"]];
        BOOL receiving = pin.length && [JRCDigest(pin) isEqual:row[@"certificate"]] && JRCHasHost(row);
        [_jrcSyncQueue addOperationWithBlock:^{
            NSString *error = nil;
            NSDictionary *data = [account discover:address devices:rows verifiedAt:stamp
                previous:row certificate:pin manual:NO error:&error];
            dispatch_async(dispatch_get_main_queue(), ^{
                if (account != self->_jrcAccount) return;
                [self->_jrcPending removeObject:address];
                if (self->_selectedHost) return;
                if (data) {
                    [self jrcMerge:data restore:NO];
                    if (receiving && [data[@"self"][@"id"] isEqual:row[@"id"]] &&
                        [self->_jrcPins[row[@"id"]] isEqual:pin])
                        [self->_jrcReceiver observe:data pin:pin];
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
        message:[NSString stringWithFormat:@"从当前账号移除“%@”？移除记录会同步到同账号的其他设备。已配对的访问权限需在被控电脑上撤销。", host.name]
        preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"移除" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        NSMutableDictionary *row = [self->_jrcRows[host.uuid] mutableCopy];
        row[@"revision"] = @(MAX(JRCNow(), [row[@"revision"] longLongValue] + 1));
        row[@"seen"] = @(JRCNow());
        row[@"removed"] = @YES;
        self->_jrcRows[host.uuid] = [row copy];
        [self jrcTrimRemoved];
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
    if (_selectedHost || _jrcSigningOut || !host || _jrcHosts[host.uuid] != host) return;
    [_jrcFileSheet invalidateTransfer];
    _selectedHost = host;
    [self jrcCheckAddress:_jrcRows[host.uuid][@"address"] host:host];
}

- (void)jrcCheckAddress:(NSString *)address host:(TemporaryHost *)host {
    JRCAccount *account = _jrcAccount;
    if (_jrcSigningOut) return;
    NSDictionary *peer = host ? [_jrcRows[host.uuid] copy] : nil;
    NSDate *stamp = host ? _jrcVerified[host.uuid] : nil;
    NSData *certificate = [host.serverCert copy];
    [self showLoadingFrame:^{
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            NSString *error = nil;
            NSDictionary *result = [account discover:address devices:@[] verifiedAt:stamp
                previous:peer certificate:certificate manual:YES error:&error];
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
                if (host && !JRCHasHost(result[@"self"])) {
                    [self pairFailed:@"对方账号在线，桌面接收服务尚未就绪。"];
                    return;
                }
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
        if (!JRCHasHost(result[@"self"])) { *error = @"对方暂不可被控。"; return nil; }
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
