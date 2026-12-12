"""Compose the native iPad workspace with the prepared Moonlight controller."""

from pathlib import Path


HERE = Path(__file__).resolve().parent


def apply(files, stock, edit):
    directory = 'Limelight/ViewControllers'
    main = f'{directory}/MainFrameViewController.m'
    for name in ('JavaRemoteWorkbenchHosts.inc', 'JavaRemoteWorkbenchView.inc',
                 'JavaRemoteWorkbenchQuality.inc'):
        files[f'{directory}/{name}'] = (HERE / name).read_text(encoding='utf-8')
    files['Limelight/JavaRemoteDeviceButton.inc'] = (HERE / 'JavaRemoteDeviceButton.inc').read_text(encoding='utf-8')

    edit(main, '@implementation MainFrameViewController {', '''#if !TARGET_OS_TV
#include "JavaRemoteWorkbenchView.inc"
@interface MainFrameViewController () <JRWorkbenchDelegate>
@end
#endif

@implementation MainFrameViewController {
#if !TARGET_OS_TV
    JRWorkbenchView *_jrcWorkbench;
#endif''')

    # The original app picker remains available on tvOS. iPad connects only
    # when explicitly requested, via the selected account's Desktop entry.
    edit(main, '- (void)alreadyPaired {', '''- (void)alreadyPaired {
#if !TARGET_OS_TV
    [self jrcLaunchDesktop];
#else''')
    edit(main, '\n}\n\n- (void) updateAppEntry:', '\n#endif\n}\n\n- (void) updateAppEntry:')
    edit(main, 'if (_selectedHost != nil && _selectedHost.pairState == PairStatePaired) {',
         'if (TARGET_OS_TV && _selectedHost != nil && _selectedHost.pairState == PairStatePaired) {')

    edit(main, '    [super viewDidAppear:animated];', """    [super viewDidAppear:animated];
#if TARGET_OS_SIMULATOR && !TARGET_OS_TV
    if ([NSProcessInfo.processInfo.arguments containsObject:@"-jrShowQuality"] && !self.presentedViewController)
        [self jrcShowQuality];
#endif""")
    # Disable the game settings drawer, its edge gesture and the redundant
    # navigation bar. Each workbench column has an independent scroll view.
    edit(main, '    [self.view addGestureRecognizer:self.revealViewController.panGestureRecognizer];',
         '    self.revealViewController.panGestureRecognizer.enabled = NO;')
    edit(main, '    [self.navigationController setNavigationBarHidden:NO animated:YES];',
         '    [self.navigationController setNavigationBarHidden:!TARGET_OS_TV animated:NO];')
    edit(main, '    [super viewWillAppear:animated];', '''    [super viewWillAppear:animated];
#if !TARGET_OS_TV
    [self.navigationController setNavigationBarHidden:YES animated:NO];
    [self updateHosts];
    self.view.window.overrideUserInterfaceStyle =
        [NSUserDefaults.standardUserDefaults integerForKey:@"JRInterfaceStyle"];
#endif''')
    edit(main, '    hostScrollView.alwaysBounceVertical = YES;\n    hostScrollView.showsVerticalScrollIndicator = YES;',
         '''    hostScrollView.scrollEnabled = NO;
    hostScrollView.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
    self.collectionView.scrollEnabled = NO;
    self.collectionView.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;''')
    edit(main, '    [self adjustScrollViewForSafeArea:self->hostScrollView];',
         '    if (TARGET_OS_TV) [self adjustScrollViewForSafeArea:self->hostScrollView];')
    edit(main, '    [self adjustScrollViewForSafeArea:self.collectionView];',
         '    if (TARGET_OS_TV) [self adjustScrollViewForSafeArea:self.collectionView];')

    edit('Limelight/Stream/StreamManager.m', '        // App already running, resume it', '''#if !TARGET_OS_TV
        // Never resume an unrelated app just because another session is busy.
        if (![_config.appID isEqualToString:[serverInfoResp getStringTag:@"currentgame"]]) {
            [_callbacks launchFailed:@"主机正在串流其他应用。请先在 Windows 上结束该会话。"];
            return;
        }
#endif
        // App already running, resume it''')
