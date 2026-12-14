// The account provider owns authorization and the list of visible hosts.
// A device tap changes selection. Only the primary action starts streaming.
@protocol JRWorkbenchDelegate <HostCallback>
- (void)jrcAccountAction;
- (void)jrcSignIn:(NSArray<UITextField *> *)fields remember:(BOOL)remember;
- (void)jrcSyncPeers;
- (void)jrcForgetHost:(TemporaryHost *)host;
- (void)jrcShowQuality;
- (void)jrcSendFileTo:(TemporaryHost *)host;
- (void)jrcSuperScreen:(TemporaryHost *)host;
- (void)jrcBrowseFilesOn:(TemporaryHost *)host;
- (void)jrcOpenInbox;
- (void)jrcSelectionChanged;
@end

static UIImage *JRWorkbenchIcon(NSString *name) {
    return [[UIImage imageNamed:[@"jr-" stringByAppendingString:name]]
        imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate];
}

static UIImageView *JRIconView(NSString *name, CGFloat size) {
    UIImageView *icon = [[UIImageView alloc] initWithImage:JRWorkbenchIcon(name)];
    icon.contentMode = UIViewContentModeScaleAspectFit;
    [icon.widthAnchor constraintEqualToConstant:size].active = YES;
    [icon.heightAnchor constraintEqualToConstant:size].active = YES;
    icon.tintColor = UIColor.systemBlueColor;
    return icon;
}

static UILabel *JRLabel(NSString *text, UIFontTextStyle style, UIColor *color) {
    UILabel *label = [UILabel new];
    label.text = text;
    label.textColor = color;
    label.font = [UIFont preferredFontForTextStyle:style];
    label.adjustsFontForContentSizeCategory = YES;
    label.numberOfLines = 0;
    return label;
}

static UILabel *JRHeading(NSString *text) {
    UILabel *label = JRLabel(text, UIFontTextStyleHeadline, UIColor.labelColor);
    label.accessibilityTraits |= UIAccessibilityTraitHeader;
    return label;
}

static UIStackView *JRRow(NSArray<UIView *> *items, CGFloat gap) {
    UIStackView *row = [[UIStackView alloc] initWithArrangedSubviews:items];
    row.alignment = UIStackViewAlignmentCenter;
    row.spacing = gap;
    return row;
}

static UIStackView *JRColumn(NSArray<UIView *> *items, CGFloat gap) {
    UIStackView *column = [[UIStackView alloc] initWithArrangedSubviews:items];
    column.axis = UILayoutConstraintAxisVertical;
    column.spacing = gap;
    return column;
}

static UIView *JRRule(void) {
    UIView *line = [UIView new];
    line.backgroundColor = UIColor.separatorColor;
    [line.heightAnchor constraintEqualToConstant:1 / UIScreen.mainScreen.scale].active = YES;
    return line;
}

static UIScrollView *JRScroller(UIStackView *stack, CGFloat inset, CGFloat maxWidth) {
    UIScrollView *scroll = [ComputerScrollView new];
    scroll.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
    scroll.keyboardDismissMode = UIScrollViewKeyboardDismissModeInteractive;
    scroll.delaysContentTouches = NO;
    scroll.showsHorizontalScrollIndicator = NO;
    stack.translatesAutoresizingMaskIntoConstraints = NO;
    [scroll addSubview:stack];
    UILayoutGuide *frame = scroll.frameLayoutGuide;
    UILayoutGuide *content = scroll.contentLayoutGuide;
    NSLayoutConstraint *width = [stack.widthAnchor constraintEqualToAnchor:frame.widthAnchor constant:-2 * inset];
    width.priority = 999;
    [NSLayoutConstraint activateConstraints:@[
        width, [stack.widthAnchor constraintLessThanOrEqualToConstant:maxWidth],
        [content.widthAnchor constraintEqualToAnchor:frame.widthAnchor],
        [stack.centerXAnchor constraintEqualToAnchor:content.centerXAnchor],
        [stack.topAnchor constraintEqualToAnchor:content.topAnchor constant:inset],
        [stack.bottomAnchor constraintEqualToAnchor:content.bottomAnchor constant:-inset]
    ]];
    return scroll;
}

static UIButton *JRWorkbenchButton(NSString *name, NSString *title, NSString *accessibility,
                                   BOOL primary, id target, SEL selector) {
    UIButtonConfiguration *config = primary ? [UIButtonConfiguration filledButtonConfiguration]
                                           : [UIButtonConfiguration plainButtonConfiguration];
    if (@available(iOS 26.0, *)) {
        if (primary) config = [UIButtonConfiguration prominentGlassButtonConfiguration];
    }
    config.image = JRWorkbenchIcon(name);
    config.title = title;
    config.imagePadding = 8;
    config.contentInsets = NSDirectionalEdgeInsetsMake(8, 10, 8, 10);
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
    button.configuration = config;
    button.pointerInteractionEnabled = YES;
    button.accessibilityLabel = accessibility ?: title;
    if (selector) [button addTarget:target action:selector forControlEvents:UIControlEventPrimaryActionTriggered];
    // Hidden stack items must be allowed to collapse in compact navigation.
    for (NSLayoutDimension *dimension in @[button.widthAnchor, button.heightAnchor]) {
        NSLayoutConstraint *minimum = [dimension constraintGreaterThanOrEqualToConstant:44];
        minimum.priority = 999;
        minimum.active = YES;
    }
    return button;
}

static UIView *JRDetailLine(NSString *icon, NSString *title, NSString *value) {
    UILabel *name = JRLabel(title, UIFontTextStyleSubheadline, UIColor.labelColor);
    UILabel *description = JRLabel(value, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor);
    description.textAlignment = NSTextAlignmentRight;
    UIStackView *row = JRRow(@[JRIconView(icon, 19), name, description], 10);
    [name setContentHuggingPriority:UILayoutPriorityDefaultHigh forAxis:UILayoutConstraintAxisHorizontal];
    [row.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    return row;
}

#include "JavaRemoteWorkbenchQuality.inc"

@interface JRWorkbenchView : UIView <HostCallback, UITextFieldDelegate>
@property (nonatomic, weak) id<JRWorkbenchDelegate> delegate;
- (BOOL)isSelected:(TemporaryHost *)host;
- (NSString *)currentIdentifier;
- (void)showInboxStatus:(NSString *)status;
- (void)showHosts:(NSArray<TemporaryHost *> *)hosts account:(NSString *)name status:(NSString *)status;
@end

@implementation JRWorkbenchView {
    NSArray<TemporaryHost *> *_hosts;
    TemporaryHost *_current;
    NSString *_account;
    NSString *_status;
    NSArray *_deviceSnapshot;
    NSArray *_detailSnapshot;
    UIView *_sidebar;
    UIScrollView *_sidebarScroll;
    UIStackView *_deviceRows;
    UILabel *_count;
    UISearchTextField *_search;
    UIButton *_login, *_submit, *_inbox;
    UITextField *_username, *_password;
    UISwitch *_remember;
    UIButton *_sync;
    UIButton *_sidebarSettings;
    UIButton *_add;
    UIScrollView *_details;
    UIStackView *_body;
    UIStackView *_toolbar;
    UIButton *_back;
    UIButton *_display;
    UIButton *_quality;
    BOOL _showDetails;
    BOOL _compact;
    BOOL _stackActions;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = UIColor.systemGroupedBackgroundColor;
    self.tintColor = UIColor.systemBlueColor;
    _sidebar = [UIView new];
    _sidebar.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
    [self addSubview:_sidebar];

    UILabel *brand = JRLabel(@"giantsRemote", UIFontTextStyleTitle2, UIColor.labelColor);
    brand.accessibilityTraits |= UIAccessibilityTraitHeader;
    brand.numberOfLines = 1;
    brand.adjustsFontSizeToFitWidth = YES;
    _sync = JRWorkbenchButton(@"refresh-cw", nil, @"同步设备", NO, self, @selector(refresh));
    UIImageView *appIcon = JRIconView(@"monitor", 32);
    appIcon.image = [UIImage imageNamed:@"AppIcon76x76"] ?: appIcon.image;
    appIcon.layer.cornerRadius = 8;
    appIcon.layer.cornerCurve = kCACornerCurveContinuous;
    appIcon.clipsToBounds = YES;
    UIStackView *header = JRRow(@[appIcon, brand, _sync], 8);

    _login = JRWorkbenchButton(@"circle-user-round", nil, @"账号与设备", NO, self, @selector(accountAction));
    _login.accessibilityIdentifier = @"workbenchOpenHost";
    _login.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeading;

    _count = JRLabel(@"", UIFontTextStyleFootnote, UIColor.secondaryLabelColor);
    _count.textAlignment = NSTextAlignmentRight;
    UIStackView *section = JRRow(@[JRHeading(@"我的设备"), _count], 8);
    _search = [UISearchTextField new];
    _search.placeholder = @"搜索名称或地址";
    _search.accessibilityLabel = _search.placeholder;
    _search.returnKeyType = UIReturnKeySearch;
    _search.autocapitalizationType = UITextAutocapitalizationTypeNone;
    _search.autocorrectionType = UITextAutocorrectionTypeNo;
    _search.delegate = self;
    [_search addTarget:self action:@selector(renderDevices) forControlEvents:UIControlEventEditingChanged];
    _deviceRows = JRColumn(@[], 4);
    _sidebarSettings = JRWorkbenchButton(@"sliders-horizontal", @"串流设置", nil, NO, self, @selector(openSettings));
    _inbox = JRWorkbenchButton(@"clipboard", @"文件收件箱", nil, NO, self, @selector(openInbox));
    _inbox.accessibilityIdentifier = @"workbenchInbox";
    _inbox.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeading;
    UIStackView *sidebarBody = JRColumn(@[header, _login, _inbox, JRRule(), section, _search, _deviceRows, _sidebarSettings], 12);
    _sidebarScroll = JRScroller(sidebarBody, 16, 540);
    [_sidebar addSubview:_sidebarScroll];
    _add = [[UIComputerView alloc] initForAddWithCallback:self];
    [_sidebar addSubview:_add];

    _back = JRWorkbenchButton(@"chevron-right", nil, @"我的设备", NO, self, @selector(backToDevices));
    _back.imageView.transform = CGAffineTransformMakeScale(-1, 1);
    UILabel *title = JRLabel(@"远程桌面", UIFontTextStyleTitle2, UIColor.labelColor);
    title.accessibilityTraits |= UIAccessibilityTraitHeader;
    title.numberOfLines = 1;
    title.adjustsFontSizeToFitWidth = YES;
    [title setContentCompressionResistancePriority:UILayoutPriorityDefaultLow forAxis:UILayoutConstraintAxisHorizontal];
    _quality = JRWorkbenchButton(@"sliders-horizontal", @"串流设置", nil, NO, self, @selector(openSettings));
    _quality.accessibilityIdentifier = @"workbenchOpenQuality";
    _display = JRWorkbenchButton(@"palette", nil, @"显示选项", NO, nil, NULL);
    _display.showsMenuAsPrimaryAction = YES;
    [self refreshAppearanceMenu];
    [title setContentHuggingPriority:UILayoutPriorityDefaultLow - 1 forAxis:UILayoutConstraintAxisHorizontal];
    [_quality setContentHuggingPriority:UILayoutPriorityDefaultHigh forAxis:UILayoutConstraintAxisHorizontal];
    _toolbar = JRRow(@[_back, title, _quality, _display], 6);
    [self addSubview:_toolbar];
    _body = JRColumn(@[], 12);
    _details = JRScroller(_body, 24, 820);
    [self addSubview:_details];
    return self;
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (self.window) self.window.overrideUserInterfaceStyle =
        [NSUserDefaults.standardUserDefaults integerForKey:@"JRInterfaceStyle"];
}

- (void)refreshAppearanceMenu {
    NSMutableArray *items = [NSMutableArray array];
    NSArray *names = @[@"跟随系统配色", @"浅色", @"深色"];
    NSInteger style = [NSUserDefaults.standardUserDefaults integerForKey:@"JRInterfaceStyle"];
    __weak JRWorkbenchView *weakSelf = self;
    for (NSInteger i = 0; i < 3; ++i) {
        UIAction *action = [UIAction actionWithTitle:names[i] image:nil identifier:nil handler:^(UIAction *item) {
            [NSUserDefaults.standardUserDefaults setInteger:i forKey:@"JRInterfaceStyle"];
            weakSelf.window.overrideUserInterfaceStyle = i;
            [weakSelf refreshAppearanceMenu];
        }];
        action.state = style == i ? UIMenuElementStateOn : UIMenuElementStateOff;
        [items addObject:action];
    }
    _display.menu = [UIMenu menuWithTitle:@"显示选项" children:items];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGRect bounds = UIEdgeInsetsInsetRect(self.bounds, self.safeAreaInsets);
    CGFloat width = CGRectGetWidth(bounds), height = CGRectGetHeight(bounds);
    if (width < 1 || height < 1) return;
    _compact = width < 700;
    CGFloat side = _compact ? width : MAX(250, MIN(304, floor(width * 0.26)));
    CGFloat detailWidth = _compact ? width : width - side;
    CGFloat x = CGRectGetMaxX(bounds) - detailWidth;
    CGFloat y = CGRectGetMinY(bounds);
    _sidebar.hidden = _compact && _showDetails;
    _sidebarSettings.hidden = !_compact;
    _sidebar.frame = CGRectMake(CGRectGetMinX(bounds), y, side, height);
    _sidebarScroll.frame = CGRectMake(0, 0, side, MAX(0, height - 74));
    _add.frame = CGRectMake(16, height - 62, side - 32, 46);
    _toolbar.hidden = _details.hidden = _compact && !_showDetails;
    _back.hidden = !_compact;
    BOOL slim = detailWidth < 420;
    if (slim == (_quality.configuration.title != nil)) {
        UIButtonConfiguration *config = _quality.configuration;
        config.title = slim ? nil : @"串流设置";
        _quality.configuration = config;
    }
    _toolbar.frame = CGRectMake(x + 16, y + 6, detailWidth - 32, 50);
    _details.frame = CGRectMake(x, y + 62, detailWidth, MAX(0, height - 62));
    CGRect keyboard = self.keyboardLayoutGuide.layoutFrame;
    CGFloat covered = CGRectGetHeight(CGRectIntersection(_details.frame, keyboard));
    _details.contentInset = UIEdgeInsetsMake(0, 0, covered, 0);
    _details.verticalScrollIndicatorInsets = _details.contentInset;
    BOOL vertical = detailWidth < 540 || UIContentSizeCategoryIsAccessibilityCategory(self.traitCollection.preferredContentSizeCategory);
    if (_stackActions != vertical && _current) {
        _stackActions = vertical;
        [self renderDetails];
    }
}

- (void)showHosts:(NSArray<TemporaryHost *> *)hosts account:(NSString *)name status:(NSString *)status {
    if (_account != name && ![_account isEqualToString:name]) {
        _search.text = nil;
        _current = nil;
        _showDetails = NO;
        _deviceSnapshot = nil;
        _detailSnapshot = nil;
    }
    _account = [name copy];
    _status = [status copy];
    _hosts = name.length ? [hosts copy] : @[];
    NSUInteger index = _current ? [_hosts indexOfObject:_current] : NSNotFound;
    _current = index == NSNotFound ? _hosts.firstObject : _hosts[index];
    if (!_current && _account.length) _showDetails = NO;
    _count.text = [NSString stringWithFormat:@"%lu", (unsigned long)_hosts.count];
    _sync.enabled = _account.length > 0;
    _inbox.hidden = !_account.length;
    _search.hidden = _hosts.count <= 5;
    if (_search.hidden) {
        [_search resignFirstResponder];
        _search.text = nil;
    }
    UIButtonConfiguration *account = _login.configuration;
    account.title = _account.length ? _account : @"登录 giantsRemote";
    account.subtitle = _status;
    account.titlePadding = 4;
    account.titleLineBreakMode = NSLineBreakByTruncatingTail;
    _login.configuration = account;
    if (_submit) {
        UIButtonConfiguration *action = _submit.configuration;
        action.showsActivityIndicator = [_status isEqualToString:@"正在登录…"];
        _submit.enabled = !action.showsActivityIndicator;
        _submit.configuration = action;
    }
    _login.accessibilityLabel = account.title;
    _login.accessibilityValue = _status;
    _login.accessibilityHint = _account.length ? @"管理账号" : @"登录并同步设备";
    // Account probes can finish in bursts. Preserve keyboard focus, VoiceOver
    // focus and in-progress touches when the visible values haven't changed.
    NSMutableArray *snapshot = [NSMutableArray array];
    for (TemporaryHost *host in _hosts) {
        [snapshot addObject:@[host.uuid, host.name, host.address ?: @"", @(host.state)]];
    }
    if (![snapshot isEqualToArray:_deviceSnapshot]) {
        _deviceSnapshot = [snapshot copy];
        [self renderDevices];
    }
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    NSArray *detail = @[_account ?: @"", _current.uuid ?: @"", _current.name ?: @"", _current.address ?: @"",
        @(_current.state), @(_current.pairState), @(_current.serverCert.length > 0),
        @([defaults boolForKey:@"JRWatchOnly"]), @([defaults integerForKey:@"JRResolutionHeight"]),
        @([defaults integerForKey:@"JRFramerate"]), @([defaults boolForKey:@"JRAutoBitrate"]),
        @([defaults doubleForKey:@"JRBitrateMbps"])];
    if (![detail isEqualToArray:_detailSnapshot]) {
        _detailSnapshot = detail;
        [self renderDetails];
    }
    [self setNeedsLayout];
}

- (NSArray<TemporaryHost *> *)filteredHosts {
    NSString *query = [_search.text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (!query.length) return _hosts;
    return [_hosts filteredArrayUsingPredicate:[NSPredicate predicateWithBlock:^BOOL(TemporaryHost *host, NSDictionary *bindings) {
        return [host.name localizedCaseInsensitiveContainsString:query] || [host.address containsString:query];
    }]];
}

- (void)renderDevices {
    for (UIView *row in _deviceRows.arrangedSubviews) [row removeFromSuperview];
    NSArray *filtered = [self filteredHosts];
    if (!filtered.count) {
        NSString *message = !_account.length ? @"登录后可查看同一账号的设备。"
                          : _hosts.count ? @"没有匹配的设备" : @"暂无其他设备";
        [_deviceRows addArrangedSubview:JRLabel(message, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor)];
    }
    for (TemporaryHost *host in filtered) {
        UIComputerView *row = [[UIComputerView alloc] initWithComputer:host andCallback:self];
        row.selected = [host isEqual:_current];
        [_deviceRows addArrangedSubview:row];
    }
}

- (BOOL)textFieldShouldReturn:(UITextField *)textField {
    if (textField == _username) { [_password becomeFirstResponder]; return YES; }
    if (textField == _password) { [self submitSignIn]; return YES; }
    [textField resignFirstResponder];
    TemporaryHost *first = self.filteredHosts.firstObject;
    if (first) [self hostClicked:first view:textField];
    return YES;
}

- (void)hostClicked:(TemporaryHost *)host view:(UIView *)view {
    if (![_hosts containsObject:host]) return;
    [self endEditing:YES];
    _current = host;
    [self.delegate jrcSelectionChanged];
    _detailSnapshot = nil;
    _showDetails = YES;
    [self renderDevices];
    [self renderDetails];
    _details.contentOffset = CGPointZero;
    [self setNeedsLayout];
    UIAccessibilityPostNotification(UIAccessibilityLayoutChangedNotification, _body.arrangedSubviews.firstObject);
}

- (void)hostLongClicked:(TemporaryHost *)host view:(UIView *)view {
    if ([_hosts containsObject:host]) [self.delegate jrcForgetHost:host];
}

- (void)backToDevices {
    _showDetails = NO;
    [self setNeedsLayout];
}

- (void)accountAction {
    if (_account.length) { [self.delegate jrcAccountAction]; return; }
    _showDetails = YES;
    [self setNeedsLayout];
    [self layoutIfNeeded];
    [_username becomeFirstResponder];
}

- (void)submitSignIn {
    if (!_submit.enabled || _account.length || !_username || !_password) return;
    [self endEditing:YES];
    [self.delegate jrcSignIn:@[_username, _password] remember:_remember.on];
}

- (UITextField *)credentialField:(BOOL)password {
    UITextField *field = [UITextField new];
    field.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
    field.adjustsFontForContentSizeCategory = YES;
    field.placeholder = password ? @"密码" : @"账号";
    field.accessibilityLabel = field.placeholder;
    field.autocapitalizationType = UITextAutocapitalizationTypeNone;
    field.autocorrectionType = UITextAutocorrectionTypeNo;
    field.spellCheckingType = UITextSpellCheckingTypeNo;
    field.secureTextEntry = password;
    field.textContentType = password ? UITextContentTypePassword : UITextContentTypeUsername;
    field.returnKeyType = password ? UIReturnKeyGo : UIReturnKeyNext;
    field.delegate = self;
    field.clearButtonMode = UITextFieldViewModeWhileEditing;
    [field.heightAnchor constraintGreaterThanOrEqualToConstant:48].active = YES;
    [field setContentCompressionResistancePriority:UILayoutPriorityDefaultLow forAxis:UILayoutConstraintAxisHorizontal];
    return field;
}

- (void)showSignIn {
    if (!_username) {
        _username = [self credentialField:NO];
        _password = [self credentialField:YES];
        _remember = [UISwitch new];
        _remember.on = YES;
        _remember.accessibilityLabel = @"下次自动登录";
    }
    UIStackView *fields = JRColumn(@[
        JRRow(@[JRIconView(@"circle-user-round", 20), _username], 12), JRRule(),
        JRRow(@[JRIconView(@"lock-keyhole", 20), _password], 12), JRRule(),
        JRRow(@[JRLabel(@"下次自动登录", UIFontTextStyleBody, UIColor.labelColor), _remember], 12)
    ], 4);
    [fields.arrangedSubviews.lastObject.heightAnchor constraintGreaterThanOrEqualToConstant:46].active = YES;
    fields.layoutMarginsRelativeArrangement = YES;
    fields.directionalLayoutMargins = NSDirectionalEdgeInsetsMake(4, 16, 4, 16);
    fields.layer.cornerRadius = 16;
    fields.layer.cornerCurve = kCACornerCurveContinuous;
    fields.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
    [_body addArrangedSubview:fields];
    _submit = JRWorkbenchButton(@"arrow-right", @"登录", @"登录", YES, self, @selector(submitSignIn));
    [_body addArrangedSubview:_submit];
}
- (void)refresh { [self.delegate jrcSyncPeers]; }
- (void)openSettings { [self.delegate jrcShowQuality]; }
- (void)openInbox { [self.delegate jrcOpenInbox]; }

- (void)showInboxStatus:(NSString *)status {
    UIButtonConfiguration *button = _inbox.configuration;
    if (button.subtitle == status || [button.subtitle isEqual:status]) return;
    button.subtitle = status;
    button.subtitleLineBreakMode = NSLineBreakByTruncatingTail;
    _inbox.configuration = button;
    _inbox.accessibilityValue = status;
}
- (void)removeDevice { if (_current) [self.delegate jrcForgetHost:_current]; }
- (void)addHostClicked {
    if (_account.length) [self.delegate addHostClicked];
    else [self accountAction];
}

- (NSString *)currentIdentifier { return _current.uuid; }

- (BOOL)isSelected:(TemporaryHost *)host {
    return host && _current == host && [_hosts containsObject:host];
}

- (void)openSuperScreen {
    if ([self isSelected:_current]) [self.delegate jrcSuperScreen:_current];
}

- (void)chooseFile {
    if ([self isSelected:_current]) [self.delegate jrcSendFileTo:_current];
}

- (void)chooseRemoteFile {
    if ([self isSelected:_current]) [self.delegate jrcBrowseFilesOn:_current];
}

- (void)startConnection:(UIButton *)sender {
    if (_current.state == StateOnline && _account.length && [_hosts containsObject:_current]) {
        [self.delegate hostClicked:_current view:sender];
    }
}

- (void)changeMode:(UISegmentedControl *)sender {
    [NSUserDefaults.standardUserDefaults setBool:sender.selectedSegmentIndex == 1 forKey:@"JRWatchOnly"];
    [self renderDetails];
}

- (void)renderDetails {
    for (UIView *view in _body.arrangedSubviews) [view removeFromSuperview];
    if (_account.length) {
        _username = _password = nil;
        _submit = nil;
        _remember = nil;
    }
    BOOL online = _current && _current.state == StateOnline;
    NSString *title = _current ? _current.name : _account.length ? @"连接另一台电脑" : @"连接你的电脑";
    NSString *state = !_account.length ? @"尚未登录" : !_current ? @"尚未添加设备"
                    : online ? @"在线，可连接" : _current.state == StateOffline ? @"离线" : @"正在验证";
    UIImageView *device = JRIconView(_current ? @"monitor" : @"laptop", 34);
    UIStackView *tile = JRRow(@[device], 0);
    tile.layoutMarginsRelativeArrangement = YES;
    tile.directionalLayoutMargins = NSDirectionalEdgeInsetsMake(14, 14, 14, 14);
    tile.backgroundColor = [UIColor.systemBlueColor colorWithAlphaComponent:0.13];
    tile.layer.cornerRadius = 16;
    tile.layer.cornerCurve = kCACornerCurveContinuous;
    UILabel *name = JRLabel(title, UIFontTextStyleTitle1, UIColor.labelColor);
    name.accessibilityTraits |= UIAccessibilityTraitHeader;
    name.numberOfLines = 2;
    UILabel *availability = JRLabel(state, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor);
    UIView *dot = [UIView new];
    dot.backgroundColor = online ? UIColor.systemGreenColor : UIColor.systemGrayColor;
    dot.layer.cornerRadius = 4;
    [dot.widthAnchor constraintEqualToConstant:8].active = YES;
    [dot.heightAnchor constraintEqualToConstant:8].active = YES;
    UIStackView *identity = JRColumn(_account.length ? @[name, JRRow(@[dot, availability], 7)] : @[name], 4);
    UIStackView *header = JRRow(@[tile, identity], 16);
    if (_current) {
        UIButton *remove = JRWorkbenchButton(@"trash-2", nil, @"移除设备", NO, self, @selector(removeDevice));
        remove.tintColor = UIColor.secondaryLabelColor;
        remove.accessibilityIdentifier = @"workbenchRemoveDevice";
        [header addArrangedSubview:remove];
    }
    [_body addArrangedSubview:header];

    if (!_current) {
        NSString *note = _account.length
            ? @"在 Windows 上登录同一账号，并将两台设备接入同一 Tailscale 网络。也可以直接输入主机的 Tailscale IPv4 地址。"
            : @"使用与 Windows 端相同的账号和密码登录。首次连接时，请添加电脑的 Tailscale 地址。";
        [_body addArrangedSubview:JRLabel(note, UIFontTextStyleBody, UIColor.secondaryLabelColor)];
        if (_account.length) {
            [_body addArrangedSubview:JRWorkbenchButton(@"plus", @"添加设备", nil, YES, self, @selector(addHostClicked))];
        } else {
            [self showSignIn];
        }
    } else {
        if (!online) {
            NSString *hint = _current.state == StateOffline
                ? @"请确认电脑已打开 giantsRemote，并检查两端的 Tailscale 连接。" : @"正在检查对方的连接状态。";
            [_body addArrangedSubview:JRLabel(hint, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor)];
        }
        NSString *auth = !online ? @"等待验证"
            : _current.pairState == PairStatePaired && _current.serverCert.length ? @"已配对" : @"连接时配对";
        [_body setCustomSpacing:28 afterView:_body.arrangedSubviews.lastObject];
        [_body addArrangedSubview:JRHeading(@"连接信息")];
        [_body addArrangedSubview:JRColumn(@[
            JRRule(), JRDetailLine(@"link", @"连接地址", _current.address ?: _current.activeAddress ?: @"暂无地址"),
            JRRule(), JRDetailLine(@"shield-check", @"设备配对", auth), JRRule()
        ], 4)];
        [_body setCustomSpacing:24 afterView:_body.arrangedSubviews.lastObject];
        [_body addArrangedSubview:JRHeading(@"操作模式")];
        BOOL watch = [NSUserDefaults.standardUserDefaults boolForKey:@"JRWatchOnly"];
        NSString *hint = watch ? @"仅查看远程屏幕，不发送键盘、鼠标或触控输入。" : @"使用触控、键盘或鼠标操作远程电脑。";
        [_body addArrangedSubview:JRLabel(hint, UIFontTextStyleSubheadline, UIColor.secondaryLabelColor)];
        UISegmentedControl *mode = JRSegments(@"操作模式", @[@"控制模式", @"观看模式"], watch ? 1 : 0);
        mode.accessibilityIdentifier = @"workbenchMode";
        [mode addTarget:self action:@selector(changeMode:) forControlEvents:UIControlEventValueChanged];
        UIButton *connect = JRWorkbenchButton(watch ? @"eye" : @"mouse-pointer-2",
            !online ? state : watch ? @"开始观看" : @"开始控制", nil, YES, self, @selector(startConnection:));
        connect.enabled = online;
        connect.accessibilityIdentifier = watch ? @"workbenchStartWatching" : @"workbenchStartControl";
        UIStackView *actions = _stackActions ? JRColumn(@[mode, connect], 12) : JRRow(@[mode, connect], 16);
        if (!_stackActions) actions.distribution = UIStackViewDistributionFillEqually;
        [_body addArrangedSubview:actions];
        UIButton *screen = JRWorkbenchButton(@"monitor", @"超级屏 · iPad 4:3", nil, NO, self, @selector(openSuperScreen));
        screen.accessibilityIdentifier = @"workbenchSuperScreen";
        screen.accessibilityHint = @"连接前请求电脑创建适配 iPad 的扩展桌面。";
        screen.enabled = online;
        [_body addArrangedSubview:screen];
        UIButton *send = JRWorkbenchButton(@"arrow-right", @"发送文件…", nil, NO, self, @selector(chooseFile));
        send.accessibilityIdentifier = @"workbenchSendFile";
        send.enabled = online && _current.pairState == PairStatePaired && _current.serverCert.length;
        send.accessibilityHint = send.enabled ? @"选择文件和接收目录后即可发送。" : @"请先连接并配对此电脑。";
        UIButton *browse = JRWorkbenchButton(@"search", @"浏览电脑文件…", nil, NO, self, @selector(chooseRemoteFile));
        browse.accessibilityIdentifier = @"workbenchBrowseFiles";
        browse.enabled = send.enabled;
        browse.accessibilityHint = browse.enabled ? @"选择电脑文件并接收到本机。" : @"请先连接并配对此电脑。";
        UIStackView *files = _stackActions ? JRColumn(@[send, browse], 4) : JRRow(@[send, browse], 16);
        if (!_stackActions) files.distribution = UIStackViewDistributionFillEqually;
        [_body addArrangedSubview:files];
    }
    [_body setCustomSpacing:28 afterView:_body.arrangedSubviews.lastObject];
    [_body addArrangedSubview:JRHeading(@"串流配置")];
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    NSInteger height = [defaults integerForKey:@"JRResolutionHeight"];
    NSString *resolution = [NSString stringWithFormat:@"%ld × %ld", (long)height * 16 / 9, (long)height];
    NSString *fps = [NSString stringWithFormat:@"%ld FPS", (long)[defaults integerForKey:@"JRFramerate"]];
    NSString *rate = [defaults boolForKey:@"JRAutoBitrate"] ? @"网络自适应" :
        [NSString stringWithFormat:@"%.1f Mbps", [defaults doubleForKey:@"JRBitrateMbps"]];
    UIStackView *summary = JRColumn(@[
        JRDetailLine(@"monitor", @"分辨率", resolution), JRRule(),
        JRDetailLine(@"activity", @"请求帧率", fps), JRRule(),
        JRDetailLine(@"gauge", @"码率", rate)
    ], 4);
    summary.layoutMarginsRelativeArrangement = YES;
    summary.directionalLayoutMargins = NSDirectionalEdgeInsetsMake(8, 16, 8, 16);
    summary.backgroundColor = UIColor.secondarySystemGroupedBackgroundColor;
    summary.layer.cornerRadius = 16;
    summary.layer.cornerCurve = kCACornerCurveContinuous;
    [_body addArrangedSubview:summary];
}
@end
