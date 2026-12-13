@protocol JRFilePanel <NSObject>
@property(nonatomic, copy) BOOL (^isCurrent)(void);
- (void)checkSelection;
- (void)invalidateTransfer;
@end

// A directory picker while sending, or a file picker when receiving.
// Navigation never requests file bytes. The user must tap the primary action.
@interface JRFileBrowser : UITableViewController <JRFilePanel>
@property(nonatomic, copy) BOOL (^isCurrent)(void);
@property(nonatomic, copy) void (^picked)(NSString *);
@property(nonatomic, copy) NSString *localPath;
- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin;
@end

@implementation JRFileBrowser {
    JRCAccount *_account;
    NSDictionary *_peer;
    NSData *_pin;
    NSOperationQueue *_queue;
    JRFileChannel *_channel;
    NSArray *_entries;
    NSMutableArray *_selection;
    NSString *_path, *_message, *_route;
    BOOL _more, _ended, _loaded;
    NSUInteger _generation;
}

- (instancetype)initWithAccount:(JRCAccount *)account peer:(NSDictionary *)peer pin:(NSData *)pin {
    if ((self = [super initWithStyle:UITableViewStyleInsetGrouped])) {
        _account = account;
        _peer = [peer copy];
        _pin = [pin copy];
        _route = account.fileInbox;
        _path = @"";
        _selection = [NSMutableArray array];
        _queue = [NSOperationQueue new];
        _queue.maxConcurrentOperationCount = 1;
        _queue.qualityOfService = NSQualityOfServiceUtility;
    }
    return self;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = _picked ? @"选择电脑文件夹" : @"浏览电脑文件";
    if (!_picked) self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"完成"
        style:UIBarButtonItemStylePlain target:self action:@selector(closeSheet)];
    self.navigationItem.rightBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"选择"
        style:UIBarButtonItemStyleDone target:self action:@selector(applyChoice)];
    [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(suspend:)
        name:UIApplicationWillResignActiveNotification object:nil];
    [self load:@"@resume" more:NO];
}

- (void)dealloc {
    [NSNotificationCenter.defaultCenter removeObserver:self];
    [_channel close];
    [_queue cancelAllOperations];
}

- (void)viewDidDisappear:(BOOL)animated {
    [super viewDidDisappear:animated];
    if (self.isMovingFromParentViewController || self.navigationController.isBeingDismissed)
        [self invalidateTransfer];
}

- (void)suspend:(NSNotification *)note { [self invalidateTransfer]; }

- (void)closeSheet {
    [self invalidateTransfer];
    [self dismissViewControllerAnimated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)invalidateTransfer {
    if (_ended) return;
    _ended = YES;
    _generation++;
    [_channel close];
    _channel = nil;
    [_queue cancelAllOperations];
    _entries = nil;
    _more = NO;
    _path = @"";
    _localPath = nil;
    _message = @"浏览已结束，请重新打开。";
    [_selection removeAllObjects];
    _isCurrent = nil;
    [self update];
}

- (void)checkSelection {
    if (!_ended && (!_isCurrent || !_isCurrent() ||
        UIApplication.sharedApplication.applicationState != UIApplicationStateActive)) [self invalidateTransfer];
}

- (void)update {
    UIBarButtonItem *action = self.navigationItem.rightBarButtonItem;
    action.title = _picked ? @"选择此目录" : _selection.count ?
        [NSString stringWithFormat:@"接收 (%lu)", (unsigned long)_selection.count] : @"接收";
    action.enabled = !_ended && !_channel && (_picked ? _loaded && _path.length > 3 : _selection.count > 0);
    self.navigationItem.prompt = _channel ? @"正在读取远端目录…" : _message;
    [self.tableView reloadData];
}

- (void)post:(NSDictionary *)fields done:(void (^)(NSDictionary *, NSString *))done {
    [self checkSelection];
    if (_ended || _channel) return;
    NSUInteger generation = ++_generation;
    JRFileChannel *channel = _channel = [JRFileChannel new];
    JRCAccount *account = _account;
    NSDictionary *peer = _peer;
    NSData *pin = _pin;
    NSString *route = _route;
    [self update];
    __weak typeof(self) weakSelf = self;
    [_queue addOperationWithBlock:^{
        NSString *error = nil;
        NSDictionary *reply = nil;
        NSString *address = peer[@"address"];
        NSString *source = JRCSource(address);
        channel.sourceAddress = source;
        NSDictionary *proof = nil;
        if (JRFileVerifyDirect(account, peer, pin, source, YES, &proof, &error)) {
            NSMutableDictionary *request = [fields mutableCopy];
            request[@"source"] = source;
            request[@"sender"] = account.deviceID;
            request[@"target"] = peer[@"id"];
            NSData *body = JRFileBody(JRFileAuthorizedHeader(request,proof), nil);
            if (fields[@"paths"] && (![route isEqual:account.fileInbox] || [route isEqual:@"unavailable"]))
                error = @"接收目录已改变或不可用，请检查文件收件箱。";
            else if (!body || body.length > 60 * 1024) error = @"所选文件路径过长，请分批选择。";
            else reply = [account signedExchange:address action:@"file" body:body channel:channel timeout:10 error:&error];
        }
        [channel close];
        dispatch_async(dispatch_get_main_queue(), ^{
            typeof(self) owner = weakSelf;
            if (!owner || generation != owner->_generation) return;
            [owner checkSelection];
            if (owner->_ended) return;
            owner->_channel = nil;
            NSString *note = reply[@"error"];
            BOOL readable = [note isKindOfClass:NSString.class] && note.length && note.length <= 180 &&
                [note rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location == NSNotFound;
            done(reply, error ?: (readable ? note : nil));
            [owner update];
        });
    }];
}

- (void)load:(NSString *)path more:(BOOL)more {
    BOOL resume = !more && !_loaded && [path isEqual:@"@resume"];
    if (_ended || _channel || !path || (!resume && path.length && !JRFileWindowsPath(path))) return;
    NSUInteger offset = more ? _entries.count : 0;
    __weak typeof(self) weakSelf = self;
    [self post:@{@"op":@"browse", @"path":path, @"offset":@(offset)} done:^(NSDictionary *reply, NSString *error) {
        typeof(self) owner = weakSelf;
        if (!owner) return;
        if (resume && [reply[@"reason"] isEqual:@"directory"]) {
            [owner load:@"" more:NO];
            return;
        }
        NSString *resolved = resume ? reply[@"path"] : path;
        if (![resolved isKindOfClass:NSString.class] || !JRFileWindowsPage(reply, resolved, offset)) {
            owner->_message = error ?: @"无法读取目录，请检查电脑的文件访问权限。";
            return;
        }
        if (!more) [owner->_selection removeAllObjects];
        owner->_path = [resolved copy];
        owner->_loaded = YES;
        owner->_entries = more ? [owner->_entries arrayByAddingObjectsFromArray:reply[@"entries"]] : reply[@"entries"];
        owner->_more = [reply[@"more"] boolValue];
        owner->_message = !owner->_entries.count ? @"此目录为空。" : owner->_picked && resolved.length == 3 ?
            @"请选择磁盘中的文件夹。" : nil;
        if (!more) [owner.tableView setContentOffset:CGPointZero animated:NO];
    }];
}

- (void)applyChoice {
    [self checkSelection];
    if (_ended || _channel || !self.navigationItem.rightBarButtonItem.enabled) return;
    if (_picked) {
        if (!_loaded || !JRFileWindowsPath(_path) || _path.length <= 3) return;
        _picked(_path);
        [self.navigationController popViewControllerAnimated:!UIAccessibilityIsReduceMotionEnabled()];
        return;
    }
    if (!_selection.count || _selection.count > 32 || ![_route isEqual:_account.fileInbox] || [_route isEqual:@"unavailable"]) {
        _message = @"请先在文件收件箱中检查接收目录。";
        [self update];
        return;
    }
    NSArray *paths = [_selection copy];
    __weak typeof(self) weakSelf = self;
    [self post:@{@"op":@"pull", @"paths":paths, @"destination":@""} done:^(NSDictionary *reply, NSString *error) {
        typeof(self) owner = weakSelf;
        if (!owner) return;
        if (![reply[@"status"] isEqual:@"ok"] || !JRFileNumber(reply[@"count"], 32) ||
            [reply[@"count"] unsignedLongLongValue] != paths.count) {
            owner->_message = error ?: @"未能确认发送任务，请先核对文件收件箱。";
            return;
        }
        [owner->_selection removeAllObjects];
        owner->_message = @"已加入传输队列，可在文件收件箱查看进度。";
    }];
}

- (NSInteger)numberOfSectionsInTableView:(UITableView *)tableView { return _ended ? 0 : 2; }

- (NSInteger)tableView:(UITableView *)tableView numberOfRowsInSection:(NSInteger)section {
    return section == 0 ? (_path.length ? 2 : 1) : (NSInteger)_entries.count + (_more ? 1 : 0);
}

- (NSString *)tableView:(UITableView *)tableView titleForHeaderInSection:(NSInteger)section {
    if (section == 0) return [NSString stringWithFormat:@"远端 · %@", _peer[@"name"]];
    return _picked ? @"选择保存位置" : @"点选本页文件，最多 32 个";
}

- (NSString *)tableView:(UITableView *)tableView titleForFooterInSection:(NSInteger)section {
    if (section) return nil;
    return [NSString stringWithFormat:@"本地 · %@", _localPath ?: (_picked ? @"尚未选择文件" : @"请检查文件收件箱")];
}

- (UITableViewCell *)tableView:(UITableView *)tableView cellForRowAtIndexPath:(NSIndexPath *)index {
    UITableViewCell *cell = [tableView dequeueReusableCellWithIdentifier:@"remote"];
    if (!cell) cell = [[UITableViewCell alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:@"remote"];
    UIListContentConfiguration *config = [cell defaultContentConfiguration];
    cell.accessoryType = UITableViewCellAccessoryNone;
    if (!index.section) {
        config.text = index.row ? @"返回上一级" : (_path.length ? _path : @"电脑磁盘");
        config.secondaryText = index.row ? nil : @"轻点刷新";
        config.textProperties.numberOfLines = 0;
        config.textProperties.color = UIColor.systemBlueColor;
    } else if ((NSUInteger)index.row == _entries.count) {
        config.text = @"加载更多";
        config.textProperties.color = UIColor.systemBlueColor;
    } else {
        NSDictionary *entry = _entries[index.row];
        BOOL folder = [entry[@"directory"] boolValue];
        config.text = entry[@"name"];
        config.textProperties.numberOfLines = 2;
        config.secondaryText = folder ? @"文件夹" :
            [NSByteCountFormatter stringFromByteCount:[entry[@"size"] longLongValue] countStyle:NSByteCountFormatterCountStyleFile];
        if (folder) cell.accessoryType = UITableViewCellAccessoryDisclosureIndicator;
        else if (_picked) config.textProperties.color = UIColor.secondaryLabelColor;
        else if ([_selection containsObject:entry[@"path"]]) cell.accessoryType = UITableViewCellAccessoryCheckmark;
    }
    cell.contentConfiguration = config;
    return cell;
}

- (void)tableView:(UITableView *)tableView didSelectRowAtIndexPath:(NSIndexPath *)index {
    [tableView deselectRowAtIndexPath:index animated:NO];
    if (_channel || _ended) return;
    if (!index.section) {
        [self load:index.row ? JRFileWindowsParent(_path) : _path more:NO];
        return;
    }
    if ((NSUInteger)index.row == _entries.count) { [self load:_path more:YES]; return; }
    NSDictionary *entry = _entries[index.row];
    NSString *path = entry[@"path"];
    if ([entry[@"directory"] boolValue]) { [self load:path more:NO]; return; }
    if (_picked) return;
    _message = nil;
    if ([_selection containsObject:path]) [_selection removeObject:path];
    else if (_selection.count == 32) _message = @"一次最多选择 32 个文件。";
    else if (!JRFileReceiveName(entry[@"name"])) _message = @"此文件名不适用于 iPad。";
    else [_selection addObject:path];
    [self update];
}
@end
