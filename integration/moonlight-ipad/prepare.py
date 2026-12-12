"""Prepare the giantsRemote iPad preview from the reviewed iOS source snapshot."""

from argparse import ArgumentParser
from pathlib import Path
import plistlib
import posixpath
import re
import shutil
import desktop_overlay
import workbench_overlay
import stream_overlay
import account_overlay
import subprocess


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PIN = '02dc9780496eeeac6d01c8bbdccb8b6fe71ef28a'
DEPENDENCIES = {
    'X1Kit': '6e842ae9d5a21916d7c9693c7385d1ac672bc4fa',
    'moonlight-common/moonlight-common-c': 'f900dd4767759c7b9d0e93bcea666b55c69ea62f',
    'moonlight-common/moonlight-common-c/enet': 'aca87840b57f045a1f7f9299e4b1b9b8e2a5e2f1',
    'moonlight-common/moonlight-common-c/nanors': 'b1e3c22ca0cdc0bb83e3cd6ed1a2fc77869ed99a',
}
PROJECT = 'Moonlight.xcodeproj'
TARGET = 'FB290CED19B2C406004C83CF'


def validate_overlay_imports(files):
    # Check against the exact generated paths (also on case-insensitive hosts).
    # Upstream SDK headers are resolved by Xcode, local overlay imports must not be.
    pattern = re.compile(r'^\s*#(?:include|import)\s+"([^"]+)"', re.MULTILINE)
    for name, content in files.items():
        if not name.endswith(('.m', '.h', '.inc', '.c', '.mm')):
            continue
        for target in pattern.findall(content):
            if not posixpath.basename(target).lower().startswith(('javaremote', 'giantsremote')):
                continue
            location = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
            if location not in files:
                raise ValueError(f'{name}: unresolved overlay import {target}')


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f'Expected one reviewed source fragment: {old.splitlines()[0]}')
    return text.replace(old, new, 1)


def ios_method(text, signature, following, new):
    start = text.index(signature)
    end = text.index(following, start + len(signature))
    return (text[:start] + '#if TARGET_OS_TV\n' + text[start:end] +
            '#else\n' + new + '\n#endif\n\n' + text[end:])


def git(source, *args):
    return subprocess.check_output(['git', '-C', str(source), *args]).decode('utf-8')


def scheme():
    reference = (f'<BuildableReference BuildableIdentifier="primary" BlueprintIdentifier="{TARGET}" '
                 f'BuildableName="giantsRemote.app" BlueprintName="giantsRemote" ReferencedContainer="container:{PROJECT}"/>')
    return f'''<?xml version="1.0" encoding="UTF-8"?>
<Scheme version="1.7">
  <BuildAction parallelizeBuildables="YES" buildImplicitDependencies="YES">
    <BuildActionEntries>
      <BuildActionEntry buildForTesting="YES" buildForRunning="YES" buildForProfiling="YES" buildForArchiving="YES" buildForAnalyzing="YES">
        {reference}
      </BuildActionEntry>
    </BuildActionEntries>
  </BuildAction>
  <LaunchAction buildConfiguration="Debug" selectedDebuggerIdentifier="Xcode.DebuggerFoundation.Debugger.LLDB" selectedLauncherIdentifier="Xcode.DebuggerFoundation.Launcher.LLDB" launchStyle="0" useCustomWorkingDirectory="NO" ignoresPersistentStateOnLaunch="NO" debugDocumentVersioning="YES" debugServiceExtension="internal" allowLocationSimulation="YES">
    <BuildableProductRunnable runnableDebuggingMode="0">{reference}</BuildableProductRunnable>
  </LaunchAction>
  <AnalyzeAction buildConfiguration="Debug"/>
  <ArchiveAction buildConfiguration="Release" revealArchiveInOrganizer="YES"/>
</Scheme>
'''


def prepare(source):
    if source.name != 'moonlight-ipad-build-src' or git(source, 'rev-parse', 'HEAD').strip() != PIN:
        raise ValueError('Use the derived checkout named moonlight-ipad-build-src at the locked revision.')
    for directory, pin in DEPENDENCIES.items():
        if git(source / directory, 'rev-parse', 'HEAD').strip() != pin:
            raise ValueError(f'Initialize the locked submodule {directory} before preparing the project.')

    files = {}

    def stock(name):
        return git(source, 'show', f'{PIN}:{name}').replace('\r\n', '\n')

    def edit(name, old, new):
        files[name] = replace_once(files.get(name) or stock(name), old, new)

    root_project = f'{PROJECT}/project.pbxproj'
    project = stock(root_project)
    target_start = project.index(f'{TARGET} /* Moonlight */ = {{')
    target_end = project.index('/* End PBXNativeTarget section */', target_start)
    target_settings = project[target_start:target_end]
    target_settings = replace_once(target_settings, 'name = Moonlight;', 'name = giantsRemote;')
    target_settings = replace_once(target_settings, 'productName = Limelight;', 'productName = giantsRemote;')
    project = project[:target_start] + target_settings + project[target_end:]
    project = replace_once(project, 'path = Moonlight.app;', 'path = giantsRemote.app;')
    project = project.replace('/* Moonlight.app */', '/* giantsRemote.app */')
    project = re.sub(r'^[ \t]*(?:DEVELOPMENT_TEAM|DevelopmentTeam) = DM46QST4M7;\n', '', project, flags=re.M)
    # The later two configurations belong to the iOS app target, after its project-level configurations.
    target_config = project.index('FB290D2119B2C406004C83CF /* Debug */ = {')
    prefix, app_config = project[:target_config], project[target_config:]
    app_config = app_config.replace('PRODUCT_BUNDLE_IDENTIFIER = "com.moonlight-stream.Moonlight";',
                                    'PRODUCT_BUNDLE_IDENTIFIER = io.javaremote.ipad.preview;')
    app_config = app_config.replace('CODE_SIGN_IDENTITY = "iPhone Developer";',
                                    'CODE_SIGN_STYLE = Automatic;')
    app_config = app_config.replace('"CODE_SIGN_IDENTITY[sdk=iphoneos*]" = "iPhone Developer";',
                                    'TARGETED_DEVICE_FAMILY = 2;')
    app_config = app_config.replace('IPHONEOS_DEPLOYMENT_TARGET = "$(RECOMMENDED_IPHONEOS_DEPLOYMENT_TARGET)";',
                                    'IPHONEOS_DEPLOYMENT_TARGET = 15.0;')
    files[root_project] = prefix + app_config
    files[f'{PROJECT}/xcshareddata/xcschemes/giantsRemote iPad.xcscheme'] = scheme()

    plist_name = 'Limelight/Limelight-Info.plist'
    info = plistlib.loads(stock(plist_name).encode('utf-8'))
    info['CFBundleDisplayName'] = 'giantsRemote'
    info['CFBundleName'] = 'giantsRemote'
    info['CADisableMinimumFrameDurationOnPhone'] = True
    info.pop('UIRequiresFullScreen', None)
    info['UISupportedInterfaceOrientations~ipad'] = [
        'UIInterfaceOrientationPortrait', 'UIInterfaceOrientationPortraitUpsideDown',
        'UIInterfaceOrientationLandscapeLeft', 'UIInterfaceOrientationLandscapeRight'
    ]
    info['NSLocalNetworkUsageDescription'] = 'giantsRemote 通过已连接的 Tailscale 网络访问你的 Windows 主机。'
    info['NSBluetoothAlwaysUsageDescription'] = 'giantsRemote 在你开启控制后使用支持的蓝牙鼠标。'
    info['NSBluetoothPeripheralUsageDescription'] = info['NSBluetoothAlwaysUsageDescription']
    info.pop('NSBonjourServices', None)
    files[plist_name] = plistlib.dumps(info, sort_keys=False).decode('utf-8')

    button = 'Limelight/UIComputerView.m'
    files[button] = ('#import <TargetConditionals.h>\n#if TARGET_OS_TV\n' + stock(button) +
                     '\n#else\n#include "JavaRemoteDeviceButton.inc"\n#endif\n')
    main = 'Limelight/ViewControllers/MainFrameViewController.m'
    files[main] = ios_method(stock(main), '- (void)updateHosts {', '- (float) getCompViewX:',
                             '#include "JavaRemoteWorkbenchHosts.inc"')
    edit(main, '    hostScrollView.delaysContentTouches = NO;', '''    hostScrollView.delaysContentTouches = NO;
#if !TARGET_OS_TV
    hostScrollView.frame = self.view.bounds;
    hostScrollView.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    hostScrollView.backgroundColor = UIColor.systemGroupedBackgroundColor;
    hostScrollView.alwaysBounceVertical = YES;
    hostScrollView.showsVerticalScrollIndicator = YES;
#endif''')
    edit(main, '    if ([hostList count] == 1) {\n        [self hostClicked:[hostList anyObject] view:nil];',
         '    if (TARGET_OS_TV && [hostList count] == 1) {\n        [self hostClicked:[hostList anyObject] view:nil];')
    edit(main, '    else if ([hostList count] == 0) {\n        self.title = @"Searching for PCs on your network...";\n    }\n    else {\n        self.title = @"Select Host";\n    }',
         '    else {\n        self.title = @"工作台";\n    }')
    edit(main, '@"Pairing"\n', '@"配对设备"\n')
    edit(main, '@"Enter the following PIN on the host machine: %@\\n\\nIf your host PC is running Sunshine, navigate to the Sunshine web UI to enter the PIN."',
         '@"在 Windows giantsRemote 的「配对设备」中确认此四位码：%@"')
    edit(main, '@"If Moonlight doesn\'t find your local gaming PC automatically,\\nenter the IP address of your PC"',
         '@"输入 Windows 主机的 Tailscale IPv4。使用自定义端口时，填写 IP:端口。"')
    files[main] = files[main].replace('@"Add Host Manually"', '@"添加设备"')
    edit(main, '    [_upButton setTarget:self];', '    [_settingsButton setImage:[UIImage systemImageNamed:@"slider.horizontal.3"]];\n    _settingsButton.accessibilityLabel = @"串流设置";\n    [_upButton setTarget:self];')
    edit(main, '[self->_upButton setTitle:@"Select New Host"];', '[self->_upButton setTitle:@"设备"];')
    edit(main, '    // Hide 1px border line\n', '    // Use system navigation materials on iPad.\n#if TARGET_OS_TV\n')
    edit(main, '    // Check for a pending shortcut action when appearing', '#endif\n\n    // Check for a pending shortcut action when appearing')
    edit(main, '    _streamConfig.gamepadMask = [ControllerSupport getConnectedGamepadMask:_streamConfig];',
         '    _streamConfig.gamepadMask = TARGET_OS_TV ? [ControllerSupport getConnectedGamepadMask:_streamConfig] : 0;')

    discovery = 'Limelight/Network/DiscoveryManager.m'
    files[discovery] = ios_method(stock(discovery), '- (void) discoverHost:', '- (void) resetDiscoveryState',
                                  '#include "JavaRemoteDiscovery.inc"')
    edit(discovery, '    [_mdnsMan searchForHosts];', '    if (TARGET_OS_TV) [_mdnsMan searchForHosts];')
    worker = 'Limelight/Network/DiscoveryWorker.m'
    edit(worker, '- (NSArray*) getHostAddressList {', '''- (NSArray*) getHostAddressList {
#if !TARGET_OS_TV
    return _host.address.length ? @[_host.address] : @[];
#else''')
    edit(worker, '    return array;\n}', '    return array;\n#endif\n}')
    pairing = 'Limelight/Network/PairManager.m'
    edit(pairing, '    Log(LOG_I, @"PIN: %@, salt %@", PIN, salt);\n', '')
    http = 'Limelight/Network/HttpManager.m'
    for line in ('    Log(LOG_D, @"Making Request: %@", request);\n',
                 '            Log(LOG_D, @"Received response: %@", response);\n',
                 '                Log(LOG_D, @"\\n\\nReceived data: %@\\n\\n", [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]);\n',
                 '    Log(LOG_I, @"Requesting: %@", urlString);\n'):
        edit(http, line, '')
    edit(http, '            Log(LOG_D, @"Connection error: %@", error);',
         '            Log(LOG_D, @"Connection error code: %ld", (long)error.code);')

    stream = 'Limelight/ViewControllers/StreamFrameViewController.m'
    workbench_overlay.apply(files, stock, edit)
    account_overlay.apply(files, stock, edit)
    stream_overlay.apply(files, stock, edit)
    desktop_overlay.apply(files, edit)
    desktop_overlay.control(files, git, source, edit)
    desktop_overlay.assets(files, source)
    # The private preview reports reachability through its configured host.
    for name in (main, stream):
        files[name], count = re.subn(r'LiTestClientConnectivity\(CONN_TEST_SERVER,[^;]+\)',
                                     'ML_TEST_RESULT_INCONCLUSIVE', files[name])
        if count != 2:
            raise ValueError(f'Unexpected connectivity checks in {name}')

    files['Limelight/Network/JavaRemoteDiscovery.inc'] = (HERE / 'JavaRemoteDiscovery.inc').read_text(encoding='utf-8')
    validate_overlay_imports(files)
    for name, content in files.items():
        destination = source / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(content, encoding='utf-8', newline='\n')
    for name in ('build-ios.sh', 'verify-ipa.py'):
        shutil.copyfile(HERE / name, source / name)
    return set(files) | {'build-ios.sh', 'verify-ipa.py', 'JavaRemote.png'}


if __name__ == '__main__':
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, default=ROOT / 'tools' / 'moonlight-ipad-build-src')
    args = parser.parse_args()
    prepare(args.source.resolve())
    print(f'Prepared {args.source.resolve() / PROJECT}')
