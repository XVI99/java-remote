@import UniformTypeIdentifiers;

@interface JRFileSheet : UIViewController <UIDocumentPickerDelegate, JRFilePanel>
@property(nonatomic, copy) BOOL (^isCurrent)(void);
- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin;
- (void)checkSelection;
- (void)invalidateTransfer;
@end

@implementation JRFileSheet {
    JRCAccount *_account;
    NSDictionary *_peer;
    NSData *_pin;
    NSString *_inbox, *_remoteDirectory;
    __weak JRFileBrowser *_browser;
    JRFileSource *_source;
    JRFileUpload *_upload;
    NSOperationQueue *_queue;
    NSUInteger _generation;
    BOOL _ended, _loading;
    UIButton *_choose, *_send, *_browse;
    UISegmentedControl *_route;
    UILabel *_file, *_status, *_destination, *_size;
    UIProgressView *_progress;
}

- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin {
    if ((self = [super initWithNibName:nil bundle:nil])) {
        _account = account;
        _peer = [peer copy];
        _pin = [pin copy];
        _queue = [NSOperationQueue new];
        _queue.maxConcurrentOperationCount = 1;
        _queue.qualityOfService = NSQualityOfServiceUtility;
    }
    return self;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = @"发送文件";
    self.view.backgroundColor = UIColor.systemGroupedBackgroundColor;
    self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"取消"
        style:UIBarButtonItemStylePlain target:self action:@selector(closeSheet)];
    _file = JRLabel(@"尚未选择文件", UIFontTextStyleBody, UIColor.labelColor);
    _file.lineBreakMode = NSLineBreakByCharWrapping;
    _file.accessibilityIdentifier = @"transferName";
    _size = JRLabel(nil, UIFontTextStyleFootnote, UIColor.secondaryLabelColor);
    _size.hidden = YES;
    _choose = JRWorkbenchButton(@"plus", @"选择文件", nil, NO, self, @selector(pickDocument));
    _choose.accessibilityIdentifier = @"transferPick";
    _route = [[UISegmentedControl alloc] initWithItems:@[@"默认下载目录"]];
    _route.accessibilityLabel = @"保存到";
    _route.accessibilityIdentifier = @"transferInbox";
    [_route addTarget:self action:@selector(selectInbox) forControlEvents:UIControlEventValueChanged];
    _browse = JRWorkbenchButton(@"search", @"浏览电脑文件夹…", nil, NO, self, @selector(browseRemote));
    _browse.accessibilityIdentifier = @"transferBrowse";
    _destination = JRLabel(@"正在核对电脑的收件目录…", UIFontTextStyleFootnote, UIColor.secondaryLabelColor);
    _status = JRLabel(nil, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor);
    _status.accessibilityIdentifier = @"transferStatus";
    _progress = [[UIProgressView alloc] initWithProgressViewStyle:UIProgressViewStyleDefault];
    _progress.accessibilityLabel = @"发送进度";
    _progress.hidden = YES;
    _send = JRWorkbenchButton(@"arrow-right", @"发送", nil, YES, self, @selector(confirmSend));
    _send.accessibilityIdentifier = @"transferSend";
    UIStackView *content = JRColumn(@[
        JRDetailLine(@"monitor-check", @"接收电脑", _peer[@"name"]),
        JRDetailLine(@"link", @"连接地址", _peer[@"address"]),
        JRRule(), JRColumn(@[_file, _size], 4), _choose, JRRule(),
        JRHeading(@"保存到"), _route, _browse, _destination, _progress, _status, _send
    ], 12);
    UIScrollView *scroll = JRScroller(content, 24, 460);
    scroll.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:scroll];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [scroll.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [scroll.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [scroll.topAnchor constraintEqualToAnchor:safe.topAnchor],
        [scroll.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor]
    ]];
    NSNotificationCenter *notifications = NSNotificationCenter.defaultCenter;
    [notifications addObserver:self selector:@selector(leavingForeground:)
        name:UIApplicationWillResignActiveNotification object:nil];
    [notifications addObserver:self selector:@selector(leavingForeground:)
        name:UIApplicationDidEnterBackgroundNotification object:nil];
    [self loadInbox];
}

- (void)dealloc {
    [NSNotificationCenter.defaultCenter removeObserver:self];
    [_queue cancelAllOperations];
}

- (void)viewDidDisappear:(BOOL)animated {
    [super viewDidDisappear:animated];
    if (self.isBeingDismissed || self.navigationController.isBeingDismissed) [self invalidateTransfer];
}

- (void)leavingForeground:(NSNotification *)notification {
    if (_upload || [notification.name isEqual:UIApplicationDidEnterBackgroundNotification])
        [self invalidateTransfer];
}

- (void)checkSelection {
    if (!_ended && (!_isCurrent || !_isCurrent())) [self invalidateTransfer];
}

- (void)invalidateTransfer {
    if (_ended) return;
    [_browser invalidateTransfer];
    BOOL inProgress = _upload != nil;
    [_queue cancelAllOperations];
    [self finish:inProgress ? @"已停止发送。若电脑正在保存，请核对收件目录。" : @"设备或应用状态已变化，请重新选择。"
         success:NO];
}

- (void)closeSheet {
    if (_upload) { [self invalidateTransfer]; return; }
    _ended = YES;
    ++_generation;
    [_queue cancelAllOperations];
    [self dismissViewControllerAnimated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)finish:(NSString *)message success:(BOOL)success {
    ++_generation;
    _ended = YES;
    _source = nil;
    _inbox = nil;
    _upload = nil;
    _account = nil;
    _pin = nil;
    _isCurrent = nil;
    _progress.hidden = !success;
    _progress.progress = success ? 1 : 0;
    _send.hidden = _choose.hidden = _browse.hidden = YES;
    _route.enabled = NO;
    _status.text = message;
    _status.textColor = success ? UIColor.systemGreenColor : UIColor.labelColor;
    self.navigationItem.leftBarButtonItem.title = @"完成";
    UIAccessibilityPostNotification(UIAccessibilityAnnouncementNotification, message);
}

- (NSString *)chosenInbox {
    if (_remoteDirectory.length) return @"default";
    NSInteger index = _route.selectedSegmentIndex;
    return index == 0 ? @"default" : index == 1 && JRFileToken(_inbox) ? _inbox : nil;
}

- (void)refreshActions {
    BOOL ready = !_ended && !_upload && !_loading && _inbox.length > 0;
    _choose.enabled = _route.enabled = _browse.enabled = ready;
    _send.enabled = ready && _source && JRFileCanRoute(_inbox, [self chosenInbox]);
}

- (void)selectInbox {
    _remoteDirectory = nil;
    NSString *route = [self chosenInbox];
    _destination.text = !route ? @"远端目录不可用，请明确选择其他位置。" :
        [route isEqual:@"default"] ? @"远端 · 默认下载目录" : @"远端 · 电脑设置的自定义目录";
    [self refreshActions];
}

- (void)browseRemote {
    [self checkSelection];
    if (_ended || !_browse.enabled || self.presentedViewController) return;
    JRFileBrowser *browser = [[JRFileBrowser alloc] initWithAccount:_account peer:_peer pin:_pin];
    _browser = browser;
    browser.localPath = _source.url.path;
    browser.isCurrent = _isCurrent;
    __weak typeof(self) weakSelf = self;
    browser.picked = ^(NSString *path) {
        typeof(self) owner = weakSelf;
        if (!owner || owner->_ended || !owner->_isCurrent || !owner->_isCurrent()) return;
        owner->_remoteDirectory = [path copy];
        owner->_route.selectedSegmentIndex = UISegmentedControlNoSegment;
        owner->_destination.text = [NSString stringWithFormat:@"远端 · %@", path];
        [owner refreshActions];
    };
    [self.navigationController pushViewController:browser animated:!UIAccessibilityIsReduceMotionEnabled()];
}

- (void)loadInbox {
    _loading = YES;
    [self refreshActions];
    _status.text = @"正在验证配对和接收权限…";
    NSUInteger generation = ++_generation;
    NSDictionary *peer = _peer;
    JRCAccount *account = _account;
    NSData *pin = _pin;
    __weak typeof(self) weakSelf = self;
    [_queue addOperationWithBlock:^{
        NSString *error = nil;
        NSString *source = JRCSource(peer[@"address"]);
        NSString *token = JRFileVerify(account, peer, pin, source, YES, &error);
        // Resolve the destination before enabling Send. Legacy inbox-only peers
        // still accept files, without an additional folder-selection step.
        NSString *folder = nil;
        BOOL browsable = token && JRFileDigest([account.fileChallenges objectForKey:peer[@"address"]]);
        if (browsable) {
            NSDictionary *proof = nil;
            NSString *issue = nil;
            if (JRFileVerifyDirect(account, peer, pin, source, YES, &proof, &issue)) {
                NSDictionary *fields = @{@"op":@"browse", @"path":@"@resume", @"offset":@0,
                                         @"sender":account.deviceID, @"target":peer[@"id"], @"source":source};
                NSData *body = JRFileBody(JRFileAuthorizedHeader(fields,proof),nil);
                JRFileChannel *channel = [JRFileChannel new];
                channel.sourceAddress = source;
                NSDictionary *page = body ? [account signedExchange:peer[@"address"] action:@"file" body:body
                                                         channel:channel timeout:6 error:&issue] : nil;
                [channel close];
                NSString *path = page[@"path"];
                if (JRFileWindowsPath(path) && path.length > 3 && JRFileWindowsPage(page,path,0)) folder = path;
            }
        }
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || generation != owner->_generation) return;
            [owner checkSelection];
            if (owner->_ended) return;
            if (!token) {
                owner->_destination.text = @"收件目录不可用";
                [owner finish:error ?: @"暂时无法获取收件目录，请稍后重试。" success:NO];
                return;
            }
            owner->_loading = NO;
            owner->_inbox = token;
            BOOL custom = JRFileToken(token);
            BOOL missing = [token isEqual:@"unavailable"];
            if (custom) [owner->_route insertSegmentWithTitle:@"自定义目录" atIndex:1 animated:NO];
            owner->_route.selectedSegmentIndex = missing ? UISegmentedControlNoSegment : custom ? 1 : 0;
            [owner selectInbox];
            owner->_browse.hidden = !browsable;
            if (folder) {
                owner->_remoteDirectory = [folder copy];
                owner->_route.selectedSegmentIndex = UISegmentedControlNoSegment;
                owner->_destination.text = [NSString stringWithFormat:@"远端 · %@",folder];
            }
            owner->_status.text = @"点发送即可传输。请保持应用在前台，接收电脑会自动保存文件。";
            [owner refreshActions];
        });
    }];
}

- (void)pickDocument {
    [self checkSelection];
    if (!_choose.enabled || self.presentedViewController || _ended ||
        UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    UIDocumentPickerViewController *picker = [[UIDocumentPickerViewController alloc]
        initForOpeningContentTypes:@[UTTypeData] asCopy:NO];
    picker.allowsMultipleSelection = NO;
    picker.delegate = self;
    [self presentViewController:picker animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    [self checkSelection];
    if (_ended || _upload || _loading || urls.count != 1) return;
    _source = nil;
    _size.hidden = YES;
    _loading = YES;
    _file.text = @"正在核对文件信息…";
    [self refreshActions];
    NSUInteger generation = ++_generation;
    NSURL *url = urls.firstObject;
    __weak typeof(self) weakSelf = self;
    [_queue addOperationWithBlock:^{
        JRFileSource *source = [JRFileSource inspect:url];
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || generation != owner->_generation) return;
            [owner checkSelection];
            if (owner->_ended) return;
            owner->_loading = NO;
            owner->_source = source;
            owner->_file.text = source ? [NSString stringWithFormat:@"本地 · %@", source.url.path ?: source.name] :
                @"无法读取该文件，请选择名称适用于 Windows 的普通文件。";
            owner->_size.text = [NSByteCountFormatter stringFromByteCount:(long long)source.size countStyle:NSByteCountFormatterCountStyleFile];
            owner->_size.hidden = !source;
            [owner refreshActions];
            UIAccessibilityPostNotification(UIAccessibilityLayoutChangedNotification, owner->_file);
        });
    }];
}

// Only a deliberate tap starts a transfer. The picker returns metadata only.
- (void)confirmSend {
    [self checkSelection];
    NSString *destination = [self chosenInbox];
    if (!_send.enabled || !_source || _upload || _ended || self.presentedViewController ||
        !self.view.window.isKeyWindow || UIApplication.sharedApplication.applicationState != UIApplicationStateActive ||
        !JRFileCanRoute(_inbox, destination)) return;
    _upload = [[JRFileUpload alloc] initWithAccount:_account peer:_peer pin:_pin source:_source inbox:destination];
    _upload.destination = _remoteDirectory;
    NSUInteger generation = ++_generation;
    [self refreshActions];
    _progress.hidden = NO;
    _status.text = @"正在核对接收电脑…";
    self.navigationItem.leftBarButtonItem.title = @"取消发送";
    __weak typeof(self) weakSelf = self;
    _upload.progressHandler = ^(NSString *text, uint64_t sent, unsigned limit) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || generation != owner->_generation) return;
            [owner checkSelection];
            if (owner->_ended) return;
            owner->_progress.progress = owner->_source.size ? (float)((double)sent / owner->_source.size) : 0;
            NSString *amount = [NSByteCountFormatter stringFromByteCount:(long long)sent countStyle:NSByteCountFormatterCountStyleFile];
            NSString *cap = limit ? [NSString stringWithFormat:@" · 上限 %@/秒",
                [NSByteCountFormatter stringFromByteCount:limit countStyle:NSByteCountFormatterCountStyleFile]] : @"";
            owner->_status.text = sent ? [NSString stringWithFormat:@"%@ · 已发送 %@%@", text, amount, cap] : text;
        });
    };
    _upload.resultHandler = ^(NSString *message, BOOL success) {
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (owner && generation == owner->_generation) [owner finish:message success:success];
        });
    };
    [_queue addOperation:_upload];
}
@end
