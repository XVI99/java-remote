"""Static patch/reproducibility checks only; never executes a Sunshine binary.

Run from any directory: python validate_patch.py --upstream /path/to/pristine/Sunshine
Writes a disposable, source-only Git tree beneath this validation directory.
"""
from pathlib import Path
import argparse
import difflib
import hashlib
import json
import re
import subprocess
import tempfile

from prepare_patch import BASE, FILES, PIN, git, transform


def require(condition, label):
    if not condition:
        raise AssertionError(label)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def body(source, signature):
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[opening + 1:end - 1]


def source_checks(before, after):
    main = after["src/main.cpp"]
    config = after["src/config.cpp"]
    entry = after["src/entry_handler.cpp"]
    admin = after["src/confighttp.cpp"]
    nv = after["src/platform/windows/nvprefs/nvprefs_interface.cpp"]
    windows = after["src/platform/windows/misc.cpp"]
    proc = after["src/process.cpp"]
    checks = []

    first = main[main.index("int main(int argc"):main.index("#ifdef __linux__", main.index("int main(int argc"))]
    require('std::strcmp(argv[i], "--jrc-capabilities")' in first, "early exact CLI dispatch")
    require("argc != 2" in first and "return 2;" in first and "return 0;" in first, "probe rejects extra arguments early")
    require(not re.search(r"config::|logging::|platf::|nvprefs_instance|task_pool", first), "probe precedes setup calls")
    raw = re.search(r'R"\((\{"integrationProtocol".*?\})\)"', first).group(1)
    expected = dict(integrationProtocol=1, managedMode=True, isolatedRuntimeRequired=True,
                    skipsNvidiaPreferences=True, disablesMdns=True, separateAdminLoopback=True,
                    managedShutdownApi=True, videoOnly=True, startupProbeMayInitializeCapture=True, sourceCommit=PIN)
    require(json.loads(raw) == expected and len(raw.encode()) + 1 < 1024, "bounded exact protocol JSON")
    checks.append("early capabilities source dispatch and bounded JSON (no executable run)")

    require('false,  // jrc_managed_mode' in config, "managed mode defaults off")
    require('mode->second != "enabled" && mode->second != "disabled"' in config, "strict opt-in values")
    apply = body(config, "  void apply_config(config_map_t &&vars)")
    require(apply.index("prepare_jrc_managed_config(vars)") < apply.index("log_config_settings") < apply.index('path_f(vars, "pkey"'), "preflight precedes path creation/logging")
    preflight = body(config, "  void prepare_jrc_managed_config")
    for fragment in ['make_address_v4', 'address.to_string() != bind->second', '0xffc00000u', '0x64400000u',
                     '0x7f000001u', '!path.is_absolute()', 'lexically_relative(root)',
                     'fs::canonical(root) != root', 'FILE_ATTRIBUTE_REPARSE_POINT',
                     'fs::weakly_canonical(path) != cursor', 'part.native().find(L\':\')',
                     '{"file_apps", "file_state", "credentials_file", "pkey", "cert", "log_path"}',
                     'owned_path(sunshine.config_file)', 'fs::is_regular_file(vars.at("file_apps"))',
                     'credentials.get<std::string>(key, "").empty()', '"managed mode does not allow legacy commands"']:
        require(fragment in preflight, f"preflight safety: {fragment}")
    require(apply.index("apply_flags(it->second.c_str())") < apply.index("sunshine.flags.reset(flag::UPNP)"), "UPnP disabled after all flags")
    for flag in ("UPNP", "FRESH_STATE", "CONST_PIN"):
        require(f"sunshine.flags.reset(flag::{flag})" in apply, f"managed forbids {flag}")
    require('sunshine.prep_cmds.clear()' in apply, "no retained global prep commands")
    parse = body(config, "  int parse(int argc")
    require(parse.index('auto vars = fs::exists') < parse.index('file_handler::make_directory'), "read-before-create")
    require('managed == vars.end() || managed->second == "disabled"' in parse, "upstream file creation only when off")
    require('sunshine.jrc_managed_mode && (service_admin_launch || shortcut_launch)' in parse, "managed refuses service shortcut/elevation")
    checks.append("strict bind/path/auth preflight before configured writes; forced policy after flags")

    require('!config::sunshine.jrc_managed_mode && nvprefs_instance.load()' in main, "startup nvprefs gate")
    require('!config::sunshine.jrc_managed_mode && nvprefs_instance.owning_undo_file()' in main, "exit nvprefs gate")
    load = body(nv, "  bool nvprefs_interface::load()")
    require(load.index("config::sunshine.jrc_managed_mode") < load.index("GetEnvironmentVariableW"), "central nvprefs gate before shared undo resolution")
    require('!config::sunshine.jrc_managed_mode && nvprefs_instance.load()' in windows, "stream nvprefs gate")
    for signature in ("  void streaming_will_start()", "  void streaming_will_stop()"):
        require(body(windows, signature).lstrip().startswith("if (config::sunshine.jrc_managed_mode)"), "skip paired global Windows tuning")
    for call in ('mDNS = platf::publish::start();', 'upnp_unmap = upnp::start();',
                 'config::select_all_gamepad_drivers_if_licensed(lvh::get_license_status().license.licensed());'):
        require(f"if (!config::sunshine.jrc_managed_mode) {{\n      {call}" in main or
                f"if (!config::sunshine.jrc_managed_mode) {{\n    {call}" in main, f"explicit managed call gate: {call}")
    require('if (!config::sunshine.jrc_managed_mode) {\n    // Even disabled' in main, "display init skipped, not merely configured disabled")
    checks.append("NVIDIA startup/stream/exit/central gates; display recovery/driver auto-selection/discovery/global tuning skipped")

    require('config::sunshine.jrc_managed_mode ? "127.0.0.1" : net::get_bind_address(address_family)' in admin, "admin loopback independent of media")
    for source in (entry, admin):
        require(re.search(r'jrc_managed_mode \? "127\.0\.0\.1"s? : net::get_bind_address_url_host', source), "admin URL uses loopback")
    probe = '  if (video::probe_encoders()) {\n    BOOST_LOG(error) << "Video failed to find working encoder"sv;\n  }'
    require(probe in before["src/main.cpp"] and probe in main, "capture/encoder probe deliberately preserved")
    require(main.index('Managed admin credentials were not loaded') < main.index('std::jthread httpThread'), "no first-run listener without credentials")
    execute = body(proc, "  int proc_t::execute")
    require(execute.index('Managed mode permits only command-free Desktop') < execute.index('_app = *iter') < execute.index('_wfsopen'), "command/prep/detached/output blocked before execution")
    checks.append("separate admin loopback+URLs; no auth/pairing bypass; command-free Desktop gate; capture probe retained")
    shutdown = body(admin, "  void jrcShutdown")
    for fragment in ('!config::sunshine.jrc_managed_mode', 'config::sunshine.username.empty()',
                     'request->remote_endpoint().address()', '!= "127.0.0.1"',
                     'authenticate(response, request)', 'validate_csrf_token(response, request, client_id)',
                     'validate_stored_csrf_token(response, request, client_id, token->second)',
                     'request->header.find("X-CSRF-Token")', 'token == request->header.end()',
                     '!request->parse_query_string().empty()', 'request->content.peek()', 'if (!ec)',
                     'task_pool.push([]() { lifetime::exit_sunshine(0, true); });'):
        require(fragment in shutdown, f"shutdown gate: {fragment}")
    require(shutdown.index('authenticate(response, request)') < shutdown.index('send_response(response') <
            shutdown.index('response->send(') < shutdown.index('task_pool.push'), "authenticated shutdown after response completion")
    require('if (config::sunshine.jrc_managed_mode) {\n      server.resource["^/api/jrc/shutdown$"]["POST"] = jrcShutdown;' in admin,
            "shutdown is managed-only exact POST route")
    require('print_req(' not in shutdown, "do not log shutdown credentials/request values")
    require(body(admin, '  void print_req').lstrip().startswith('if (config::sunshine.jrc_managed_mode)'), "managed admin never dumps request headers or query tokens")
    checks.append("managed-only authenticated literal-loopback parameter-free POST shutdown; CSRF policy; signal queued only after successful async response write")
    return checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", type=Path, required=True)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    upstream = args.upstream.resolve()
    require(git(upstream, "rev-parse", "HEAD").decode().strip() == PIN, "wrong baseline HEAD")
    original_status = git(upstream, "status", "--porcelain", "--untracked-files=no")
    require(not original_status, "mirror has tracked changes")
    patch = BASE / "patches" / "0001-jrc-managed-mode.patch"
    subsequent = (
        (BASE / "patches" / "0002-build-skip-wix-without-dotnet-sdk.patch", "0722f2bb863ce911d9e05bbf2cd56e931429b4494aee37f1078b32cebbef8f05"),
        (BASE / "patches" / "0003-fail-closed-launch.patch", "45cc41f58e7e331cb88e683a7813669f7b44e706ee5ac3464c5d6db090916da6"),
        (BASE / "patches" / "0004-require-effective-managed-mode.patch", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
        (BASE / "patches" / "0005-stable-display-target.patch", "e1d7014cc1b2691cab5b81fab4dac8e214aae8642647d945e7cd3d35180432aa"),
        (BASE / "patches" / "0006-direct-desktop-canvas.patch", "9d7e7b386fc074471985ba966b3aabfaa3f5d7faca2836386f92079d2094dd7e"),
        (BASE / "patches" / "0007-physical-capture-lease.patch", "5e9e427a5cd06d98459bdbedcd68d9c51b86e13e3b24c6211210cb1a033416fc"),
        (BASE / "patches" / "0008-managed-privacy-requests.patch", "7e58579555b842863b80485bae2cbb38e32e24af3cead8ebd0d5fbbb50322412"),
        (BASE / "patches" / "0009-owned-virtual-display.patch", "dc34ab037f81da5b510a2147c1ec12b3cfeff24e04ec6845b5be7a40296bda93"),
        (BASE / "patches" / "0010-virtual-display-privacy.patch", "b19ba2fa7e1a314c2cf811bc2e880e32cb10530573a1b45f69b3844f4099569b"),
        (BASE / "patches" / "0011-retire-canvas-input.patch", "2603e9b5494010597aa8c925227e87c90884fb0367b16d7d657f923ab9f092c9"),
        (BASE / "patches" / "0012-canvas-control-heartbeat.patch", "a440124be8469f4e836ea11c8f1528349f3a436ef38dabaadf9d78eeb8d1f938"),
        (BASE / "patches" / "0013-canvas-point-selection.patch", "4c7a2009098b9d5d4cea54455ed450e5b7e6f3e6b5d309a0b88b7ba4684618e6"),
        (BASE / "patches" / "0014-pace-fixed-physical-display.patch", "1d9e58974d7b49f49d0c92141f5e819a9e71a4358ea12331319bc68efd7aec11"),
        (BASE / "patches" / "0015-reconnect-after-display-switch.patch", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
        (BASE / "patches" / "0016-desktop-services.patch", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"),
        (BASE / "patches" / "0017-live-rate.patch", "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"),
        (BASE / "patches" / "0018-session-access.patch", "d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"),
        (BASE / "patches" / "0019-single-display-stream.patch", "8f267ac201fde9f21d401032eec4367491c01b9abea031df2fd0b05eeefb44bb"),
        (BASE / "patches" / "0020-live-format.patch", "7664e5372a3def81355f522ce1079e34562b70544e07db833dc2278eaf9e5beb"),
        (BASE / "patches" / "0021-clipboard.patch", "9bed35106060c034be2759651772fbfd35f1cb84353f4c4d8d96a1459a75810b"),
    )
    require(digest((BASE / "desktop-services/jrc_clipboard.hpp").read_bytes()) ==
            "c9ed46cd6ad3d377a7eaecbf43bc5a470dcac0f30307c881a375b9374b2b6107", "shared clipboard formats")
    for path, expected in subsequent:
        require(digest(path.read_bytes()) == expected, f"reviewed patch hash: {path.name}")
    patch_data = patch.read_bytes()
    hashes = json.loads((BASE / "validation" / "source-hashes.json").read_text(encoding="utf-8"))
    require(hashes["sourceCommit"] == PIN and hashes["patchSha256"] == digest(patch_data), "manifest/patch integrity")
    before = {name: git(upstream, "show", f"{PIN}:{name}").decode("utf-8") for name in FILES}
    after = {name: transform(name, source) for name, source in before.items()}
    reproduced = ""
    for name in FILES:
        reproduced += f"diff --git a/{name} b/{name}\n"
        reproduced += "".join(difflib.unified_diff(before[name].splitlines(keepends=True), after[name].splitlines(keepends=True),
                                                  fromfile=f"a/{name}", tofile=f"b/{name}"))
        require(hashes["files"][name] == {"before": digest(before[name].encode()), "after": digest(after[name].encode())}, f"blob hashes: {name}")
    require(reproduced.encode() == patch_data, "patch reproducibility")
    source_copy = BASE.parents[1] / "tools" / "sunshine-managed-worktree"
    if source_copy.exists():
        for name, source in after.items():
            require((source_copy / name).read_bytes() == source.encode(), f"documented source-copy bytes: {name}")
    checks = source_checks(before, after)
    for name in ("LICENSE", "NOTICE"):
        require((BASE / "docs" / f"UPSTREAM-{name}").read_bytes() == git(upstream, "show", f"{PIN}:{name}"), "verbatim upstream legal notices")
    apps = json.loads((BASE / "docs" / "desktop-apps.json").read_text())
    require(apps == {"env": {}, "apps": [{"name": "Desktop", "exclude-global-prep-cmd": True}]}, "command-free Desktop profile")
    with tempfile.TemporaryDirectory(prefix="patch-check-", dir=BASE / "validation") as scratch:
        tree = Path(scratch)
        subprocess.run(["git", "-C", str(tree), "init", "-q"], check=True, capture_output=True)
        baseline = dict(before)
        wix_path = "cmake/packaging/windows_wix.cmake"
        baseline[wix_path] = git(upstream, "show", f"{PIN}:{wix_path}").decode("utf-8")
        for name in ("src/platform/common.h", "src/input.cpp", "src/input.h", "src/nvhttp.h", "src/nvhttp.cpp", "src/platform/windows/display_base.cpp",
                     "src/platform/windows/display.h", "src/platform/windows/display_vram.cpp",
                     "src/rtsp.cpp", "src/rtsp.h", "src/stream.cpp", "src/stream.h", "src/video.cpp", "src/video.h"):
            baseline[name] = git(upstream, "show", f"{PIN}:{name}").decode("utf-8")
        for name, source in baseline.items():
            target = tree / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(source.encode())

        def apply(path, *options):
            subprocess.run(["git", "-c", "core.autocrlf=false", "-C", str(tree), "apply", "--whitespace=error-all", *options, str(path)],
                           check=True, capture_output=True)

        apply(patch, "--check")
        apply(patch)
        for name, source in after.items():
            require((tree / name).read_bytes() == source.encode(), f"0001 patched bytes: {name}")
        for path, _ in subsequent:
            apply(path, "--check")
            apply(path)

        main_source = (tree / "src/main.cpp").read_text(encoding="utf-8")
        expected_caps = json.loads((BASE / "docs" / "capabilities.expected.json").read_text(encoding="utf-8"))
        caps = re.search(r'R"\((\{"integrationProtocol".*?\})\)"', main_source)
        require(caps is not None and json.loads(caps.group(1)) == expected_caps,
                "documented capabilities match the complete patch chain")
        require(main_source.index("jrc::decide_launch(argc, argv)") < main_source.index("config::parse(argc, argv)"),
                "launch arguments are checked before parsing config")
        config_source = (tree / "src/config.cpp").read_text(encoding="utf-8")
        parsed = config_source.index("bool config_loaded = false")
        configured = config_source.index("apply_config(std::move(vars))", parsed)
        before_apply = config_source[parsed:configured]
        require('if (managed == vars.end() || managed->second != "enabled")' in before_apply
                and 'throw std::invalid_argument("effective jrc_managed_mode must be enabled")' in before_apply
                and "file_handler::make_directory" not in before_apply and "std::ofstream" not in before_apply,
                "effective managed mode required before configuration writes")
        checks.extend(["documented capabilities match the complete patch chain",
                       "effective managed mode checked before configuration writes"])

        display_source = (tree / "src/platform/windows/display_base.cpp").read_text(encoding="utf-8")
        resolve_virtual = body(display_source, "  std::optional<jrc::canvas_layout_t> resolve_virtual_layout")
        require(resolve_virtual.index("virtual_lease_live(event_name)") < resolve_virtual.index("resolve_display_target(")
                and "!tile || !virtual_lease_live(event_name)" in resolve_virtual,
                "virtual target is resolved inside the live lease")
        require("vdd_adapter_matches(target.adapterId, vdd_instance)" in display_source
                and "active_layout.virtual_lease.empty() || virtual_lease_live(active_layout.virtual_lease)" in display_source
                and 'physical_capture_lease privacy_capture {(bound || canvas) && !is_hdr()}' in display_source,
                "virtual adapter identity, input lease and guarded SDR privacy capture")
        rtsp = (tree / "src/rtsp.cpp").read_text(encoding="utf-8")
        description = body(rtsp, "  void cmd_describe(")
        require("jrc::uses_canvas_view(" in description and "features |= jrc::privacy_feature_flag" in description,
                "announce the privacy protocol for pinned canvas sessions")
        checks.append("virtual display path, live Windows event and exact PnP identity")

        input_source = (tree / "src/input.cpp").read_text(encoding="utf-8")
        retire_input = body(input_source, "  void retire_canvas_view(")
        require("canvas_input_view == view" in retire_input and "reset_canvas_input()" in retire_input
                and "input::retire_canvas_view(view)" in body(display_source, "  void withdraw_canvas_view("),
                "layout withdrawal queues release for the retiring input view")
        repeat = body(input_source, "  void repeat_key(")
        owner_live = body(input_source, "  bool canvas_owner_live(")
        require("canvas_view_live(canvas_input_view)" in owner_live
                and repeat.index("canvas_owner_live()") < repeat.index("send_key_and_modifiers(")
                and "reset_canvas_input()" in body(input_source, "  void check_canvas_input("),
                "expired canvas stops repetition and releases held input")
        require("uses_canvas_view" in body(rtsp, "    bool insert("), "one active RTSP session for a managed canvas")
        checks.append("canvas retirement, capture timeout and repeat are scoped to the current view")

        stream_source = (tree / "src/stream.cpp").read_text(encoding="utf-8")
        encrypted_control = stream_source[stream_source.index("server->map(packetTypes[IDX_ENCRYPTED]"):
                                          stream_source.index("// This thread handles latency-sensitive control messages")]
        require(encrypted_control.index("cipher.decrypt") < encrypted_control.index("input::observe_canvas_control(")
                < encrypted_control.index("input::passthrough(")
                and "session->client_cert.empty()" in encrypted_control and "SS_ENC_CONTROL_V2" in encrypted_control,
                "canvas heartbeat follows authenticated encrypted control on the same stream")
        pulse = body(input_source, "  void observe_canvas_control(")
        require(pulse.index("input->input_queue.clear()") < pulse.index("canvas_control_generation.fetch_add")
                < pulse.index("canvas_control_activity.store"), "gap discards the old queue before publishing activity")
        dispatch = body(input_source, "  bool passthrough_next_message(")
        require(dispatch.index("canvas_control_live(*input, generation)") < dispatch.index("switch (util::endian::little")
                and "canvas_owner_live()" in body(input_source, "  void check_canvas_input(")
                and "canvas_owner_live()" in repeat,
                "heartbeat gates input dispatch, repeats and release of held state")
        checks.append("paired encrypted heartbeat bounds the lifetime of active canvas input")

        pick = body(encrypted_control, "      if (type == jrc::canvas_pick_control_type)")
        require(encrypted_control.index("cipher.decrypt") < encrypted_control.index("type == jrc::canvas_pick_control_type")
                and "SS_ENC_CONTROL_V2" in pick and "session::live_video_id" in pick
                and "epoch == jrc::physical_capture_lease::live_epoch()" in pick,
                "only a paired encrypted viewer can nominate within the capture epoch bound to its stream")
        pick_geometry = body(display_source, "  std::string canvas_pick_target(")
        require("live_view(active_view)" in pick_geometry and "canvas_pick_point" in pick_geometry
                and "PtInRect(&tile.bounds, point)" in pick_geometry and "return tile.target_path" in pick_geometry,
                "selection produces the target from a concrete tile of the live canvas")
        capture_status = body((tree / "src/confighttp.cpp").read_text(encoding="utf-8"), "  void jrcPhysicalCapture(")
        require("jrcAuthenticateLocal" in capture_status and "canvas_pick_current" in capture_status
                and "scope == jrcLivePhysicalScope()" in capture_status,
                "the local status publishes only selections revalidated against the current paired canvas")
        checks.append("canvas point nominations use encrypted paired control, pinned capture geometry and local target validation")

        encode_run = body((tree / "src/video.cpp").read_text(encoding="utf-8"), "  void encode_run(")
        require("uses_paced_physical_display" in encode_run and "images->try_pop()" in encode_run
                and "else if (!shutdown_event->peek() && images->running() && !reinit_event.peek())" in encode_run
                and encode_run.index("physical_capture_lease::live_epoch() != cadence_epoch") < encode_run.index("encode(frame_nr++"),
                "fixed display pacing starts with a sample and stops when its captured source retires")
        require(stream_source.index("frame_header.frame_processing_latency = latency") <
                stream_source.index("presentation_time = ratecontrol_frame_start"),
                "paced RTP timeline leaves actual capture timing available for host latency")
        checks.append("fixed 60 FPS physical displays pace the latest capture with lease checks and native timestamps")

        admin_source = (tree / "src/confighttp.cpp").read_text(encoding="utf-8")
        shutdown = body(admin_source, "  void jrcShutdown(")
        require(shutdown.index("authenticate(response, request)") < shutdown.index("validate_stored_csrf_token") <
                shutdown.index("response->send(") < shutdown.index("if (!ec)") <
                shutdown.index("stream::mark_display_switch_shutdown()") < shutdown.index("lifetime::exit_sunshine"),
                "the switch notice follows authenticated, CSRF-protected shutdown response delivery")
        require('server.resource["^/api/jrc/shutdown$"]["POST"]' in admin_source and
                "jrcShutdown(response, request, false);" in admin_source and
                'server.resource["^/api/jrc/shutdown-for-display-switch$"]["POST"]' in admin_source and
                "jrcShutdown(response, request, true);" in admin_source,
                "only the display switch POST opts in to reconnection")
        require("session->config.controlProtocolType == 13" in stream_source and
                "(session->config.encryptionFlagsEnabled & SS_ENC_CONTROL_V2) &&" in stream_source and
                "(session->config.mlFeatureFlags & JRC_DISPLAY_RECONNECT_FEATURE)" in stream_source and
                "can_resume ? display_switch : graceful_shutdown" in stream_source,
                "only viewers that negotiated authenticated control and the reconnect extension get the switch notice")
        checks.append("negotiated display-switch notice is separate from ordinary shutdown")

        nvhttp = (tree / "src/nvhttp.cpp").read_text(encoding="utf-8")
        require("last_verified_client_cert" not in nvhttp and "identity(request)" in nvhttp and
                "textScope" in nvhttp and "clipboardRevision" in nvhttp and
                "rtsp_stream::desktop_scope(owner.cert) != access" in nvhttp,
                "each text request is tied to the current TLS owner before and after reading")
        require("desktop_access.controlling()" in stream_source and "jrc::session_access::command" in stream_source
                and "session->adaptive.request" in stream_source, "control permissions and live encoder feedback")
        checks.append("scoped desktop services and encrypted session mode")
        require("jrcScreen" in nvhttp and "jrc::capture_canvas(key)" in nvhttp
                and "screenKey" in (tree / "src/jrc_desktop_services.hpp").read_text(encoding="utf-8")
                and "capture_canvas(selected_screen)" in (tree / "src/platform/windows/display_vram.cpp").read_text(encoding="utf-8"),
                "screen selector is checked before launching and when opening the capture device")
        checks.append("authenticated single-display capture")
        require('https_server.resource["^/jrc/format$"]["POST"]' in nvhttp and
                'https_server.resource["^/jrc/clipboard/v2$"]["POST"]' in nvhttp and
                'rtsp_stream::desktop_scope(owner.cert) == access' in nvhttp and
                'stream::session::client_cert(session) != cert' in (tree / "src/rtsp.cpp").read_text(encoding="utf-8"),
                "live changes stay on the active peer and clipboard requires control")
        checks.append("active-session video changes and clipboard bundles")
        patched_count = sum(1 for file in tree.rglob("*") if file.is_file() and ".git" not in file.relative_to(tree).parts)
        for path in reversed([patch, *(path for path, _ in subsequent)]):
            apply(path, "--reverse", "--check")
            apply(path, "--reverse")
        require(not (tree / "src/jrc_launch_gate.hpp").exists(), "new gate header removed on reverse")
        require(not (tree / "src/jrc_display_target.hpp").exists(), "new display header removed on reverse")
        require(not (tree / "src/platform/windows/jrc_canvas.h").exists(), "canvas header removed on reverse")
        require(not (tree / "src/jrc_capture_lease.hpp").exists(), "capture lease header removed on reverse")
        require(not (tree / "src/jrc_privacy_intent.hpp").exists(), "managed privacy header removed on reverse")
        require(not (tree / "src/jrc_canvas_pick.hpp").exists(), "canvas point selection header removed on reverse")
        require({x.relative_to(tree).as_posix() for x in tree.rglob("*") if x.is_file() and ".git" not in x.relative_to(tree).parts} == set(baseline), "all created files removed on reverse")
        for name, source in baseline.items():
            require((tree / name).read_bytes() == source.encode(), f"restored baseline bytes: {name}")
    require(git(upstream, "status", "--porcelain", "--untracked-files=no") == original_status, "mirror preserved")
    result = dict(status="static-source-validation-passed", sourceCommit=PIN,
                  patchSha256=digest(patch_data), changedSourceFiles=patched_count,
                  checks=["pristine pinned mirror; replay and reverse of 0001–0021; deterministic 0001 reproduction", *checks],
                  notPerformed=["Sunshine compilation", "Sunshine executable or --version/capabilities invocation", "capture/GPU/desktop/listener/stream tests", "service, driver, installer, firewall or global-setting actions"])
    if args.report:
        report = args.report.resolve()
        require(report.is_relative_to(BASE / "validation"), "report must stay in owned validation folder")
        report.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
