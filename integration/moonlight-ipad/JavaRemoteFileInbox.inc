// Only list files in the account's private inbox. Never enumerate unrelated
// files in a user-picked directory or open received content automatically.
static NSArray *JRFileList(JRCAccount *account) {
    NSURL *root = JRFileDefaultFolder(account);
    if (!root) return nil;
    NSArray *items = [NSFileManager.defaultManager contentsOfDirectoryAtURL:root includingPropertiesForKeys:nil
        options:NSDirectoryEnumerationSkipsHiddenFiles error:NULL];
    if (!items) return nil;
    NSMutableArray *rows = [NSMutableArray array];
    for (NSURL *item in items) {
        struct stat info;
        if (!JRFileReceiveName(item.lastPathComponent) || !item.fileSystemRepresentation ||
            lstat(item.fileSystemRepresentation, &info) || !S_ISREG(info.st_mode)) continue;
        [rows addObject:@{@"url":item, @"size":@(info.st_size), @"inode":@(info.st_ino),
                          @"modified":@(info.st_mtimespec.tv_sec)}];
    }
    [rows sortUsingComparator:^NSComparisonResult(NSDictionary *a, NSDictionary *b) {
        return [b[@"modified"] compare:a[@"modified"]];
    }];
    return rows;
}

static NSURL *JRFileListedURL(NSDictionary *entry) {
    NSURL *url = entry[@"url"];
    struct stat info;
    return url.isFileURL && JRFileReceiveName(url.lastPathComponent) && url.fileSystemRepresentation &&
        !lstat(url.fileSystemRepresentation, &info) && S_ISREG(info.st_mode) &&
        [entry[@"inode"] isEqual:@(info.st_ino)] && [entry[@"size"] isEqual:@(info.st_size)] ? url : nil;
}

@interface JRFileInboxSheet : UITableViewController <UIDocumentPickerDelegate>
- (instancetype)initWithReceiver:(JRFileReceiver *)receiver;
@end

@implementation JRFileInboxSheet {
    JRFileReceiver *_receiver;
    NSArray *_items;
    NSString *_location, *_message, *_shareText;
    BOOL _sharing;
    NSUInteger _generation;
    UIBarButtonItem *_cancel;
}

- (instancetype)initWithReceiver:(JRFileReceiver *)receiver {
    if ((self = [super initWithStyle:UITableViewStyleInsetGrouped])) _receiver = receiver;
    return self;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = @"文件收件箱";
    self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"完成"
        style:UIBarButtonItemStyleDone target:self action:@selector(closeSheet)];
    _cancel = [[UIBarButtonItem alloc] initWithTitle:@"取消传输"
        style:UIBarButtonItemStylePlain target:self action:@selector(cancelTransfer)];
    __weak typeof(self) weakSelf = self;
    _receiver.refreshSheet = ^(BOOL filesChanged) { [weakSelf update:filesChanged]; };
    [self update:YES];
}

- (void)closeSheet { [self dismissViewControllerAnimated:!UIAccessibilityIsReduceMotionEnabled() completion:nil]; }
- (void)cancelTransfer { [_receiver cancelDownload]; }

- (void)update:(BOOL)filesChanged {
    self.navigationItem.rightBarButtonItem = _receiver.receiving ? _cancel : nil;
    self.navigationItem.prompt = _receiver.status;
    NSString *location = [_receiver.account.fileInbox isEqual:@"unavailable"] ?
        @"目录不可用，请重新授权或恢复默认" : _receiver.folder.localPath ?: @"正在检查目录…";
    NSString *share = _receiver.sharePeer ?: @"";
    if (![_location isEqual:location] || ![_shareText isEqual:share] || _sharing != _receiver.sharing) {
        _sharing = _receiver.sharing;
        _shareText = share;
        _location = location;
        [self.tableView reloadData];
    }
    if (!filesChanged) return;
    NSUInteger generation = ++_generation;
    JRCAccount *account = _receiver.account;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSArray *items = JRFileList(account);
        dispatch_async(dispatch_get_main_queue(), ^{
            if (generation != self->_generation) return;
            self->_items = items;
            self->_message = !items ? @"无法读取本机收件箱。" : !items.count ? @"本机收件箱为空。" :
                @"点文件可导出到“文件”，向左轻扫可删除本机副本。";
            [self.tableView reloadData];
        });
    });
}

- (NSInteger)numberOfSectionsInTableView:(UITableView *)tableView { return 2; }

- (NSInteger)tableView:(UITableView *)tableView numberOfRowsInSection:(NSInteger)section {
    return section == 0 ? 3 : (NSInteger)_items.count;
}

- (NSString *)tableView:(UITableView *)tableView titleForHeaderInSection:(NSInteger)section {
    return section == 0 ? @"接收目录" : @"本机收件箱";
}

- (NSString *)tableView:(UITableView *)tableView titleForFooterInSection:(NSInteger)section {
    return section == 0 ? @"前台自动接收同账号已配对电脑发来的文件。更改目录只影响后续任务。自定义目录中的文件请在系统“文件”中查看。" : _message;
}

- (UITableViewCell *)tableView:(UITableView *)tableView cellForRowAtIndexPath:(NSIndexPath *)index {
    UITableViewCell *cell = [tableView dequeueReusableCellWithIdentifier:@"receipt"];
    if (!cell) cell = [[UITableViewCell alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:@"receipt"];
    UIListContentConfiguration *config = [cell defaultContentConfiguration];
    if (index.section == 0) {
        config.text = index.row ? @"恢复默认目录" : @"选择文件夹…";
        config.secondaryText = index.row ? nil : _location;
        config.textProperties.color = UIColor.systemBlueColor;
        cell.accessibilityIdentifier = index.row ? @"inboxDefault" : @"inboxChoose";
        config.secondaryTextProperties.numberOfLines = 0;
        if (index.row == 2) {
            cell.accessibilityIdentifier = @"inboxShare";
            config.text = _sharing ? @"停止共享" : _shareText.length ?
                [NSString stringWithFormat:@"共享给 %@", _shareText] : @"共享给此电脑";
            config.textProperties.color = _sharing ? UIColor.systemRedColor : _shareText.length ?
                UIColor.systemBlueColor : UIColor.secondaryLabelColor;
            config.secondaryText = _sharing ? [NSString stringWithFormat:@"只有 %@ 可浏览此目录，离开前台即停止共享。", _shareText] :
                _shareText.length ? @"允许此电脑浏览、下载和添加此目录及子目录中的文件。仅本次前台会话有效。" :
                @"请先选择在线、已配对的电脑，并检查接收目录。";
        }
    } else {
        NSDictionary *item = _items[index.row];
        config.text = [item[@"url"] lastPathComponent];
        config.textProperties.numberOfLines = 2;
        config.secondaryText = [NSByteCountFormatter stringFromByteCount:[item[@"size"] longLongValue]
            countStyle:NSByteCountFormatterCountStyleFile];
        cell.accessibilityIdentifier = @"inboxExport";
    }
    cell.contentConfiguration = config;
    return cell;
}

- (void)tableView:(UITableView *)tableView didSelectRowAtIndexPath:(NSIndexPath *)index {
    [tableView deselectRowAtIndexPath:index animated:NO];
    if (self.presentedViewController || !_receiver.account.fileInbox) return;
    UIDocumentPickerViewController *picker;
    if (index.section == 0) {
        if (index.row == 2) { [_receiver toggleShare]; return; }
        if (_receiver.changing) return;
        if (index.row) { [_receiver changeFolder:nil]; return; }
        picker = [[UIDocumentPickerViewController alloc] initForOpeningContentTypes:@[UTTypeFolder] asCopy:NO];
        picker.allowsMultipleSelection = NO;
        picker.delegate = self;
    } else {
        NSURL *url = JRFileListedURL(_items[index.row]);
        if (!url) { [self update:YES]; return; }
        picker = [[UIDocumentPickerViewController alloc] initForExportingURLs:@[url] asCopy:YES];
    }
    [self presentViewController:picker animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    if (urls.count == 1) [_receiver changeFolder:urls.firstObject];
}

- (BOOL)tableView:(UITableView *)tableView canEditRowAtIndexPath:(NSIndexPath *)index {
    return index.section == 1;
}

- (void)tableView:(UITableView *)tableView commitEditingStyle:(UITableViewCellEditingStyle)style
    forRowAtIndexPath:(NSIndexPath *)index {
    if (style != UITableViewCellEditingStyleDelete || index.section != 1 || self.presentedViewController) return;
    NSDictionary *entry = _items[index.row];
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:@"删除本机副本？"
        message:[entry[@"url"] lastPathComponent] preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel handler:nil]];
    [alert addAction:[UIAlertAction actionWithTitle:@"删除" style:UIAlertActionStyleDestructive handler:^(UIAlertAction *action) {
        NSURL *url = JRFileListedURL(entry);
        if (url && unlink(url.fileSystemRepresentation)) self.navigationItem.prompt = @"未能删除文件。";
        [self update:YES];
    }]];
    [self presentViewController:alert animated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}
@end
