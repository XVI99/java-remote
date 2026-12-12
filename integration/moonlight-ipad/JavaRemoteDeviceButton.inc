#import "UIComputerView.h"

@implementation UIComputerView {
    __weak id<HostCallback> _callback;
    TemporaryHost *_host;
    UILabel *_name;
    UILabel *_status;
    UIView *_dot;
    UIImageView *_icon;
}

- (id)initForAddWithCallback:(id<HostCallback>)callback {
    self = [super initWithFrame:CGRectZero];
    if (self) {
        _callback = callback;
        UIButtonConfiguration *config = [UIButtonConfiguration tintedButtonConfiguration];
        if (@available(iOS 26.0, *)) config = [UIButtonConfiguration glassButtonConfiguration];
        config.title = @"添加设备";
        config.image = [[UIImage imageNamed:@"jr-plus"] imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate];
        config.imagePadding = 8;
        self.configuration = config;
        self.pointerInteractionEnabled = YES;
        [self addTarget:self action:@selector(addDevice) forControlEvents:UIControlEventPrimaryActionTriggered];
    }
    return self;
}

- (id)initWithComputer:(TemporaryHost *)host andCallback:(id<HostCallback>)callback {
    self = [super initWithFrame:CGRectZero];
    if (self) {
        _host = host;
        _callback = callback;
        self.pointerInteractionEnabled = YES;
        self.isAccessibilityElement = YES;
        self.layer.cornerRadius = 12;
        self.layer.cornerCurve = kCACornerCurveContinuous;
        _icon = [[UIImageView alloc] initWithImage:[[UIImage imageNamed:@"jr-monitor"]
                                                   imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate]];
        _icon.contentMode = UIViewContentModeScaleAspectFit;
        _name = [UILabel new];
        _name.font = [UIFont preferredFontForTextStyle:UIFontTextStyleHeadline];
        _name.adjustsFontForContentSizeCategory = YES;
        _status = [UILabel new];
        _status.font = [UIFont preferredFontForTextStyle:UIFontTextStyleFootnote];
        _status.adjustsFontForContentSizeCategory = YES;
        _status.textColor = UIColor.secondaryLabelColor;
        _dot = [UIView new];
        _dot.layer.cornerRadius = 4;

        UIStackView *state = [[UIStackView alloc] initWithArrangedSubviews:@[_dot, _status]];
        state.alignment = UIStackViewAlignmentCenter;
        state.spacing = 6;
        UIStackView *labels = [[UIStackView alloc] initWithArrangedSubviews:@[_name, state]];
        labels.axis = UILayoutConstraintAxisVertical;
        labels.spacing = 2;
        UIStackView *row = [[UIStackView alloc] initWithArrangedSubviews:@[_icon, labels]];
        row.alignment = UIStackViewAlignmentCenter;
        row.spacing = 12;
        row.userInteractionEnabled = NO;
        row.translatesAutoresizingMaskIntoConstraints = NO;
        [self addSubview:row];
        [NSLayoutConstraint activateConstraints:@[
            [_icon.widthAnchor constraintEqualToConstant:24],
            [_icon.heightAnchor constraintEqualToConstant:24],
            [_dot.widthAnchor constraintEqualToConstant:8],
            [_dot.heightAnchor constraintEqualToConstant:8],
            [row.leadingAnchor constraintEqualToAnchor:self.leadingAnchor constant:12],
            [row.trailingAnchor constraintEqualToAnchor:self.trailingAnchor constant:-12],
            [row.topAnchor constraintEqualToAnchor:self.topAnchor constant:10],
            [row.bottomAnchor constraintEqualToAnchor:self.bottomAnchor constant:-10],
        ]];
        [self addTarget:self action:@selector(selectDevice) forControlEvents:UIControlEventPrimaryActionTriggered];
        [self addInteraction:[[UIContextMenuInteraction alloc] initWithDelegate:self]];
        [self setSelected:NO];
    }
    return self;
}

- (void)setSelected:(BOOL)selected {
    [super setSelected:selected];
    if (!_host) return;
    self.backgroundColor = selected ? [UIColor.systemBlueColor colorWithAlphaComponent:0.16] : UIColor.clearColor;
    _icon.tintColor = selected ? UIColor.systemBlueColor : UIColor.secondaryLabelColor;
    NSString *state = _host.state == StateOnline ? @"在线" : _host.state == StateOffline ? @"离线" : @"正在验证";
    _dot.backgroundColor = _host.state == StateOnline ? UIColor.systemGreenColor : UIColor.systemGrayColor;
    _name.text = _host.name;
    _status.text = state;
    self.accessibilityLabel = _name.text;
    self.accessibilityValue = state;
}

- (void)setHighlighted:(BOOL)highlighted {
    [super setHighlighted:highlighted];
    if (_host) self.alpha = highlighted ? 0.65 : 1;
}

- (void)selectDevice { [_callback hostClicked:_host view:self]; }
- (void)addDevice { [_callback addHostClicked]; }

- (UIContextMenuConfiguration *)contextMenuInteraction:(UIContextMenuInteraction *)interaction
                        configurationForMenuAtLocation:(CGPoint)location {
    __weak UIComputerView *weakRow = self;
    return [UIContextMenuConfiguration configurationWithIdentifier:nil previewProvider:nil
        actionProvider:^UIMenu *(NSArray<UIMenuElement *> *suggestions) {
            UIAction *forget = [UIAction actionWithTitle:@"移除设备" image:[UIImage imageNamed:@"jr-trash-2"]
                identifier:nil handler:^(UIAction *action) {
                    UIComputerView *row = weakRow;
                    if (row) [row->_callback hostLongClicked:row->_host view:row];
                }];
            forget.attributes = UIMenuElementAttributesDestructive;
            return [UIMenu menuWithTitle:@"" children:@[forget]];
        }];
}

@end
