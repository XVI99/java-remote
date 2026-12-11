"""Reproduce the paired HTTPS desktop-services patch over the reviewed runtime prefix."""
from pathlib import Path
import difflib
import hashlib
import subprocess

ROOT = Path(__file__).resolve().parents[3]
SOURCE = ROOT / "tools/sunshine-build-src"
PATCH = ROOT / "integration/sunshine-managed/patches/0016-desktop-services.patch"
HEADER = Path(__file__).with_name("jrc_desktop_services.hpp")
PIN = "3ced505895a5ed9304e46915d419c51670dc403a"


def main():
    assert subprocess.check_output(["git", "-C", str(SOURCE), "rev-parse", "HEAD"], text=True).strip() == PIN
    target = SOURCE / "src/nvhttp.cpp"
    original = target.read_text(encoding="utf-8")
    assert '#include "jrc_desktop_services.hpp"' not in original, "Patch already applied; restore the reviewed prefix before regeneration."
    include = '#include "jrc_display_target.hpp"'
    anchor = '    https_server.resource["^/applist$"]["GET"] = applist;'
    assert original.count(include) == 1 and original.count(anchor) == 1
    services = '''    if (config::sunshine.jrc_managed_mode) {
      // These routes exist ONLY on the certificate-verified paired HTTPS server.
      https_server.resource["^/jrc/desktop$"]["GET"] = [](resp_https_t response, req_https_t) {
        SimpleWeb::CaseInsensitiveMultimap headers;
        headers.emplace("Content-Type","application/json");
        headers.emplace("Cache-Control","no-store");
        const auto epoch=jrc::physical_capture_lease::live_epoch();
        const auto session=epoch?rtsp_stream::single_live_video_id():0;
        const jrc::privacy_scope scope=session&&epoch==jrc::physical_capture_lease::live_epoch()?jrc::privacy_scope{session,epoch}:jrc::privacy_scope{};
        const auto intent=jrc::privacy_intents::observe(scope);
        nlohmann::json data = {{"protocol",1},{"displays",jrc::desktop_services::displays()},{"clipboardText",true},
                              {"privacy",{{"authorized",bool(intent.grant)},{"phase",jrc::privacy_report::observe(scope)}}}};
        response->write(data.dump(),headers);
      };
      https_server.resource["^/jrc/clipboard$"]["GET"] = [](resp_https_t response, req_https_t request) {
        if (rtsp_stream::session_count() == 0) {
          response->write(SimpleWeb::StatusCode::client_error_forbidden);
          return;
        }
        const auto arguments = request->parse_query_string();
        std::uint64_t revision = 0, offset = 0;
        const auto rev = arguments.find("revision"), pos = arguments.find("offset");
        if (rev == arguments.end() || pos == arguments.end() ||
            !jrc::desktop_services::number(rev->second,revision) || !jrc::desktop_services::number(pos->second,offset)) {
          response->write(SimpleWeb::StatusCode::client_error_bad_request);
          return;
        }
        SimpleWeb::CaseInsensitiveMultimap headers;
        headers.emplace("Content-Type","application/json");
        headers.emplace("Cache-Control","no-store");
        // Deliberately never call the request logger for clipboard data or metadata.
        response->write(jrc::desktop_services::clipboard(revision,offset).dump(),headers);
      };
    }
'''
    changed = original.replace(include, include + '\n#include "jrc_desktop_services.hpp"\n#include "jrc_privacy_report.hpp"\n#include "jrc_capture_lease.hpp"').replace(anchor, services + anchor)
    header = HEADER.read_text(encoding="utf-8")
    patch = ''.join(difflib.unified_diff(original.splitlines(True), changed.splitlines(True), fromfile="a/src/nvhttp.cpp", tofile="b/src/nvhttp.cpp"))
    patch += ''.join(difflib.unified_diff([], header.splitlines(True), fromfile="/dev/null", tofile="b/src/jrc_desktop_services.hpp"))
    report=HEADER.with_name("jrc_privacy_report.hpp").read_text(encoding="utf-8")
    patch += ''.join(difflib.unified_diff([], report.splitlines(True), fromfile="/dev/null", tofile="b/src/jrc_privacy_report.hpp"))
    # Auto pairing is authorized against the exact certificate carried by the native request.
    for name, before, after in (
        ("nvhttp.h", '    std::string address;  ///< Network address from which the request originated.',
         '    std::string address;  ///< Network address from which the request originated.\n    std::string certificate;  ///< SHA-256 of the exact client PEM for authenticated account pairing.'),
        ("nvhttp.cpp", '        .address = sess->async_insert_pin.address,',
         '        .address = sess->async_insert_pin.address,\n        .certificate = util::hex_vec(crypto::hash(sess->client.cert), true),'),
        ("confighttp.cpp", '        {"address", pairing.address},',
         '        {"address", pairing.address},\n        {"certificate", pairing.certificate},'),
    ):
        path=SOURCE/"src"/name
        baseline=path.read_text(encoding="utf-8")
        updated=changed if name=="nvhttp.cpp" else baseline
        assert updated.count(before)==1
        modified=updated.replace(before,after)
        if name=="confighttp.cpp":
            route=HEADER.with_name("privacy-route.cpp.txt").read_text(encoding="utf-8").rstrip("\n")+"\n\n"
            modified=modified.replace('#include "jrc_privacy_intent.hpp"','#include "jrc_privacy_intent.hpp"\n#include "jrc_privacy_report.hpp"')
            assert modified.count('  void jrcPrivacyAuthorization(')==1
            modified=modified.replace('  void jrcPrivacyAuthorization(',route+'  void jrcPrivacyAuthorization(')
            needle='    server.resource["^/api/jrc/privacy-authorization$"]["POST"] = jrcPrivacyAuthorization;'
            assert modified.count(needle)==1
            modified=modified.replace(needle,needle+'\n    server.resource["^/api/jrc/privacy-state$"]["POST"] = jrcPrivacyReport;')
        if name=="nvhttp.cpp":
            # Replace the earlier nvhttp.cpp diff with its complete final content.
            first=''.join(difflib.unified_diff(original.splitlines(True),changed.splitlines(True),fromfile="a/src/nvhttp.cpp",tofile="b/src/nvhttp.cpp"))
            patch=patch.replace(first,'',1)
        patch+=''.join(difflib.unified_diff(baseline.splitlines(True),modified.splitlines(True),fromfile="a/src/"+name,tofile="b/src/"+name))
    PATCH.write_text(patch, encoding="utf-8", newline="\n")
    print("PATCH_SHA256=" + hashlib.sha256(patch.encode()).hexdigest())
    subprocess.run(["git", "-C", str(SOURCE), "apply", "--check", str(PATCH)], check=True)
    subprocess.run(["git", "-C", str(SOURCE), "apply", str(PATCH)], check=True)


if __name__ == "__main__":
    main()
