#import "UIComputerView.h"

@implementation UIComputerView {
    __weak id<HostCallback> _callback;
    TemporaryHost *_host;
}

- (id)initForAddWithCallback:(id<HostCallback>)callback {
    self = [super initWithFrame:CGRectZero];
    if (self) {
        _callback = callback;
        UIButtonConfiguration *config = [UIButtonConfiguration filledButtonConfiguration];
        if (@available(iOS 26.0, *)) config = [UIButtonConfiguration prominentGlassButtonConfiguration];
        config.title = @"添加设备";
        config.image = [UIImage systemImageNamed:@"plus"];
        config.imagePadding = 8;
        self.configuration = config;
        [self addTarget:self action:@selector(addDevice) forControlEvents:UIControlEventPrimaryActionTriggered];
    }
    return self;
}

- (id)initWithComputer:(TemporaryHost *)host andCallback:(id<HostCallback>)callback {
    self = [super initWithFrame:CGRectZero];
    if (self) {
        _host = host;
        _callback = callback;
        self.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeading;
        self.pointerInteractionEnabled = YES;
        UIButtonConfiguration *config = [UIButtonConfiguration plainButtonConfiguration];
        config.title = host.name;
        config.image = [UIImage systemImageNamed:@"desktopcomputer"];
        config.imagePadding = 14;
        config.contentInsets = NSDirectionalEdgeInsetsMake(10, 12, 10, 12);
        self.configuration = config;
        [self addTarget:self action:@selector(selectDevice) forControlEvents:UIControlEventPrimaryActionTriggered];
        [self addInteraction:[[UIContextMenuInteraction alloc] initWithDelegate:self]];
    }
    return self;
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(refreshStatus) object:nil];
    if (self.window && _host) [self refreshStatus];
}

- (void)refreshStatus {
    if (!self.window) return;
    NSString *status = @"正在检测";
    if (_host.state == StateOffline) status = @"离线";
    if (_host.state == StateOnline) status = _host.pairState == PairStatePaired ? @"可连接" : @"待配对";

    UIButtonConfiguration *config = self.configuration;
    if (![config.subtitle isEqualToString:status] || ![config.title isEqualToString:_host.name]) {
        config.title = _host.name;
        config.subtitle = status;
        self.configuration = config;
        self.accessibilityLabel = _host.name;
        self.accessibilityValue = status;
    }
    [self performSelector:@selector(refreshStatus) withObject:nil afterDelay:2];
}

- (void)selectDevice { [_callback hostClicked:_host view:self]; }
- (void)addDevice { [_callback addHostClicked]; }

- (UIContextMenuConfiguration *)contextMenuInteraction:(UIContextMenuInteraction *)interaction
                        configurationForMenuAtLocation:(CGPoint)location {
    [self cancelTrackingWithEvent:nil];
    [_callback hostLongClicked:_host view:self];
    return nil;
}

@end
