#include <math.h>

// Keep the requested FPS in preferences. The streaming pipeline caps it at the
// display refresh rate, and the suggested starting rate uses the same ceiling.
static NSArray<NSNumber *> *JRHeights(void) { return @[@720, @1080, @1440]; }
static NSArray<NSNumber *> *JRFrameRates(void) { return @[@30, @60, @90, @120, @144]; }

static double JRStartingMbps(NSInteger height, NSInteger fps) {
    double rateAt60 = height == 720 ? 10 : height == 1080 ? 20 : 32;
    double factor = MIN(fps, UIScreen.mainScreen.maximumFramesPerSecond) / 60.0;
    return round(rateAt60 * (factor > 1 ? sqrt(factor) : factor));
}

static UISegmentedControl *JRSegments(NSString *label, NSArray<NSString *> *titles, NSInteger selected) {
    UISegmentedControl *control = [[UISegmentedControl alloc] initWithItems:titles];
    control.selectedSegmentIndex = selected >= 0 && selected < (NSInteger)titles.count ? selected : UISegmentedControlNoSegment;
    control.accessibilityLabel = label;
    [control.heightAnchor constraintGreaterThanOrEqualToConstant:40].active = YES;
    [control setContentCompressionResistancePriority:UILayoutPriorityDefaultLow forAxis:UILayoutConstraintAxisHorizontal];
    return control;
}

@interface JRQualityController : UIViewController
@property (nonatomic, copy) void (^didSave)(void);
@end

@implementation JRQualityController {
    UISegmentedControl *_resolution;
    UISegmentedControl *_fps;
    UISlider *_rate;
    UISwitch *_automatic;
    UILabel *_rateName;
    UILabel *_rateValue;
    UILabel *_limit;
    double _manual;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.title = @"串流设置";
    self.view.backgroundColor = UIColor.systemGroupedBackgroundColor;
    self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"取消"
        style:UIBarButtonItemStylePlain target:self action:@selector(closeSheet)];
    self.navigationItem.rightBarButtonItem = [[UIBarButtonItem alloc] initWithTitle:@"应用"
        style:UIBarButtonItemStyleDone target:self action:@selector(saveSettings)];

    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    NSInteger height = [defaults integerForKey:@"JRResolutionHeight"];
    NSInteger fps = [defaults integerForKey:@"JRFramerate"];
    _resolution = JRSegments(@"请求分辨率", @[@"720p", @"1080p", @"1440p"], [JRHeights() indexOfObject:@(height)]);
    _fps = JRSegments(@"请求帧率", @[@"30", @"60", @"90", @"120", @"144"], [JRFrameRates() indexOfObject:@(fps)]);
    if (_resolution.selectedSegmentIndex < 0) _resolution.selectedSegmentIndex = 2;
    if (_fps.selectedSegmentIndex < 0) _fps.selectedSegmentIndex = 1;
    _resolution.accessibilityIdentifier = @"workbenchResolution";
    _fps.accessibilityIdentifier = @"workbenchFrameRate";
    _automatic = [UISwitch new];
    _automatic.accessibilityLabel = @"根据网络自动调整码率";
    _automatic.accessibilityIdentifier = @"workbenchAutoRate";
    _automatic.on = [defaults boolForKey:@"JRAutoBitrate"];
    _rate = [UISlider new];
    _rate.minimumValue = 1;
    _rate.maximumValue = 100;
    _rate.accessibilityIdentifier = @"workbenchBitrate";
    _manual = [defaults doubleForKey:_automatic.on ? @"JRManualBitrateMbps" : @"JRBitrateMbps"];
    _manual = MIN(100, MAX(1, _manual));
    _rateName = JRHeading(@"目标码率");
    _rateValue = JRLabel(@"", UIFontTextStyleBody, UIColor.secondaryLabelColor);
    _rateValue.textAlignment = NSTextAlignmentRight;
    _limit = JRLabel(@"", UIFontTextStyleFootnote, UIColor.secondaryLabelColor);

    for (UIControl *control in @[_resolution, _fps, _rate, _automatic]) {
        [control addTarget:self action:@selector(changed:) forControlEvents:UIControlEventValueChanged];
    }
    UIStackView *stack = JRColumn(@[
        JRHeading(@"请求分辨率"), _resolution,
        JRHeading(@"请求帧率（帧/秒）"), _fps, _limit,
        JRRule(), JRRow(@[JRLabel(_automatic.accessibilityLabel, UIFontTextStyleBody, UIColor.labelColor), _automatic], 12),
        JRRow(@[_rateName, _rateValue], 12), _rate
    ], 12);
    [stack setCustomSpacing:24 afterView:_resolution];
    [stack setCustomSpacing:20 afterView:_limit];
    UIScrollView *scroll = JRScroller(stack, 24, 460);
    scroll.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:scroll];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [scroll.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
        [scroll.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor],
        [scroll.topAnchor constraintEqualToAnchor:safe.topAnchor],
        [scroll.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor]
    ]];
    [self changed:nil];
}

- (void)changed:(UIControl *)sender {
    NSInteger fps = JRFrameRates()[_fps.selectedSegmentIndex].integerValue;
    NSInteger height = JRHeights()[_resolution.selectedSegmentIndex].integerValue;
    NSInteger maximum = UIScreen.mainScreen.maximumFramesPerSecond;
    _limit.text = fps > maximum
        ? [NSString stringWithFormat:@"此 iPad 的屏幕最高支持 %ld 帧/秒，连接时将按此上限请求。", (long)maximum]
        : @"实际帧率取决于主机、网络和屏幕刷新率。";
    if (sender == _rate) _manual = round(_rate.value * 2.0) / 2.0;
    _rate.enabled = !_automatic.on;
    _rate.value = _automatic.on ? JRStartingMbps(height, fps) : _manual;
    _rateName.text = _automatic.on ? @"起始码率" : @"目标码率";
    _rateValue.text = [NSString stringWithFormat:@"%.1f Mbps", _rate.value];
    _rate.accessibilityLabel = _rateName.text;
    _rate.accessibilityValue = _rateValue.text;
}

- (void)saveSettings {
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    [defaults setObject:JRHeights()[_resolution.selectedSegmentIndex] forKey:@"JRResolutionHeight"];
    [defaults setObject:JRFrameRates()[_fps.selectedSegmentIndex] forKey:@"JRFramerate"];
    [defaults setDouble:_manual forKey:@"JRManualBitrateMbps"];
    [defaults setDouble:_rate.value forKey:@"JRBitrateMbps"];
    [defaults setBool:_automatic.on forKey:@"JRAutoBitrate"];
    if (self.didSave) self.didSave();
    [self closeSheet];
}

- (void)closeSheet {
    [self dismissViewControllerAnimated:!UIAccessibilityIsReduceMotionEnabled() completion:nil];
}
@end
