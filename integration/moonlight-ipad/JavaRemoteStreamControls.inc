- (void)jrcAddStreamControls {
    UIButtonConfiguration *disconnect = [UIButtonConfiguration grayButtonConfiguration];
    UIButtonConfiguration *control = [UIButtonConfiguration filledButtonConfiguration];
    if (@available(iOS 26.0, *)) {
        disconnect = [UIButtonConfiguration glassButtonConfiguration];
        control = [UIButtonConfiguration prominentGlassButtonConfiguration];
    }
    disconnect.title = @"断开";
    control.title = @"开启控制";
    UIButton *endButton = [UIButton buttonWithConfiguration:disconnect primaryAction:nil];
    [endButton addTarget:self action:@selector(returnToMainFrame) forControlEvents:UIControlEventPrimaryActionTriggered];
    _jrcControlButton = [UIButton buttonWithConfiguration:control primaryAction:nil];
    [_jrcControlButton addTarget:self action:@selector(jrcEnableControl) forControlEvents:UIControlEventPrimaryActionTriggered];
    _jrcControlButton.hidden = YES;

    UIStackView *actions = [[UIStackView alloc] initWithArrangedSubviews:@[_jrcControlButton, endButton]];
    actions.spacing = 8;
    actions.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:actions];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [actions.topAnchor constraintEqualToAnchor:safe.topAnchor constant:12],
        [actions.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12],
        [actions.leadingAnchor constraintGreaterThanOrEqualToAnchor:safe.leadingAnchor constant:12],
        [actions.heightAnchor constraintGreaterThanOrEqualToConstant:44],
    ]];
}

- (void)jrcEnableControl {
    if (_jrcClosing || _jrcControlButton.hidden || _controllerSupport) return;
    if (UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    _controllerSupport = [[ControllerSupport alloc] initWithConfig:self.streamConfig delegate:self];
    [_streamView setupStreamView:_controllerSupport interactionDelegate:self config:self.streamConfig];
    _streamView.userInteractionEnabled = YES;
    [_streamView showOnScreenControls];
    [_controllerSupport connectionEstablished];
    _jrcControlButton.hidden = YES;
}
