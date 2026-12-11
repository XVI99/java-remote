- (void)updateHosts {
    [hostScrollView.subviews makeObjectsPerformSelector:@selector(removeFromSuperview)];

    NSArray<TemporaryHost *> *devices;
    @synchronized (hostList) {
        devices = [[hostList allObjects] sortedArrayUsingSelector:@selector(compareName:)];
    }

    UILabel *heading = [UILabel new];
    heading.text = devices.count ? @"设备" : @"连接到一台电脑";
    heading.font = [UIFont preferredFontForTextStyle:UIFontTextStyleTitle1];
    heading.adjustsFontForContentSizeCategory = YES;
    heading.numberOfLines = 0;
    heading.accessibilityTraits |= UIAccessibilityTraitHeader;

    UIStackView *list = [[UIStackView alloc] initWithArrangedSubviews:@[heading]];
    list.translatesAutoresizingMaskIntoConstraints = NO;
    list.axis = UILayoutConstraintAxisVertical;
    list.spacing = 12;
    if (!devices.count) {
        UILabel *explanation = [UILabel new];
        explanation.text = @"输入 Windows 主机的 Tailscale IPv4，配对后即可连接。";
        explanation.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
        explanation.adjustsFontForContentSizeCategory = YES;
        explanation.textColor = UIColor.secondaryLabelColor;
        explanation.numberOfLines = 0;
        [list addArrangedSubview:explanation];
    }

    for (TemporaryHost *device in devices) {
        UIButton *row = [[UIComputerView alloc] initWithComputer:device andCallback:self];
        [list addArrangedSubview:row];
        [row.heightAnchor constraintGreaterThanOrEqualToConstant:54].active = YES;
    }

    UIButton *add = [[UIComputerView alloc] initForAddWithCallback:self];
    UIStackView *actions = [[UIStackView alloc] initWithArrangedSubviews:@[add, [UIView new]]];
    actions.spacing = 8;
    [list addArrangedSubview:actions];
    [add.heightAnchor constraintGreaterThanOrEqualToConstant:44].active = YES;
    [hostScrollView addSubview:list];

    UILayoutGuide *frame = hostScrollView.frameLayoutGuide;
    UILayoutGuide *content = hostScrollView.contentLayoutGuide;
    NSLayoutConstraint *horizontal = [list.widthAnchor constraintEqualToAnchor:frame.widthAnchor constant:-40];
    horizontal.priority = UILayoutPriorityDefaultHigh;
    [NSLayoutConstraint activateConstraints:@[
        horizontal,
        [content.widthAnchor constraintEqualToAnchor:frame.widthAnchor],
        [list.widthAnchor constraintLessThanOrEqualToConstant:620],
        [list.centerXAnchor constraintEqualToAnchor:frame.centerXAnchor],
        [list.topAnchor constraintEqualToAnchor:content.topAnchor constant:24],
        [list.bottomAnchor constraintEqualToAnchor:content.bottomAnchor constant:-24],
    ]];

    [self updateHostShortcuts];
    [self updateTitle];
}
