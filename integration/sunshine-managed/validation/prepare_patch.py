"""Reproduce only the managed Sunshine source patch; never execute Sunshine.

Reads pinned Git blobs from --upstream and writes only the dedicated source-copy
folder and patch. No checkout, worktree operation, fetch, submodules or build.
"""
from pathlib import Path
import argparse
import difflib
import hashlib
import json
import subprocess

PIN = "3ced505895a5ed9304e46915d419c51670dc403a"
BASE = Path(__file__).resolve().parents[1]
ROOT = BASE.parents[1]
FILES = ["src/config.h", "src/config.cpp", "src/main.cpp", "src/confighttp.cpp",
         "src/entry_handler.cpp", "src/process.cpp", "src/platform/windows/misc.cpp",
         "src/platform/windows/nvprefs/nvprefs_interface.cpp"]


def git(upstream, *args):
    return subprocess.check_output(["git", "-C", str(upstream), *args])


def replace(text, old, new):
    assert text.count(old) == 1, (old[:100], text.count(old))
    return text.replace(old, new, 1)


def transform(name, text):
    if name == "src/config.h":
        text = replace(text, "    std::string locale;  ///< Locale selected for Sunshine UI and log messages.",
                       "    bool jrc_managed_mode;  ///< Opt-in isolated Windows integration; disabled by default.\n"
                       "    std::string locale;  ///< Locale selected for Sunshine UI and log messages.")
    elif name == "src/config.cpp":
        text = replace(text, "#include <iostream>\n", "#include <iostream>\n#include <stdexcept>\n")
        text = replace(text, '  sunshine_t sunshine {\n    "en",',
                       '  sunshine_t sunshine {\n    false,  // jrc_managed_mode: preserve upstream behavior by default\n    "en",')
        anchor = """  /**
   * @brief Apply parsed configuration entries to the global runtime configuration.
   *
   * @param vars Parsed configuration entries; consumed keys are erased.
   */
  void apply_config(config_map_t &&vars) {
    log_config_settings(vars, true);"""
        helper = '''  /**
   * @brief Validate the opt-in Windows profile before any configured path is created.
   * Runtime ownership/ACLs and explicit local start consent remain the caller's responsibility.
   */
  void prepare_jrc_managed_config(config_map_t &vars) {
    auto mode = vars.find("jrc_managed_mode");
    if (mode == vars.end()) {
      return;
    }
    if (mode->second != "enabled" && mode->second != "disabled") {
      throw std::invalid_argument("jrc_managed_mode must be enabled or disabled");
    }
    sunshine.jrc_managed_mode = mode->second == "enabled";
    vars.erase(mode);
    if (!sunshine.jrc_managed_mode) {
      return;
    }
#ifndef _WIN32
    throw std::invalid_argument("jrc_managed_mode protocol 1 requires Windows");
#else
    if (!sunshine.cmd.name.empty()) {
      throw std::invalid_argument("managed mode does not allow legacy commands");
    }
    const auto bind = vars.find("bind_address");
    boost::system::error_code ec;
    const auto address = boost::asio::ip::make_address_v4(bind == vars.end() ? "" : bind->second, ec);
    if (bind == vars.end() || ec || address.to_string() != bind->second ||
        (address.to_uint() != 0x7f000001u && (address.to_uint() & 0xffc00000u) != 0x64400000u)) {
      throw std::invalid_argument("managed bind_address must be literal 127.0.0.1 or 100.64.0.0/10");
    }

    // Windows appdata is exeparent/config, not %ProgramData%. Require it prepared already.
    const auto root = fs::absolute(platf::appdata()).lexically_normal();
    if (!fs::is_directory(root) || fs::canonical(root) != root) {
      throw std::invalid_argument("managed config directory must exist without redirected ancestors");
    }
    const auto owned_path = [&root](const std::string &value) {
      const fs::path path {value};
      if (!path.is_absolute()) {
        throw std::invalid_argument("managed file paths must be absolute");
      }
      const auto relative = path.lexically_normal().lexically_relative(root);
      if (relative.empty() || relative == "." || relative.is_absolute()) {
        throw std::invalid_argument("managed file paths must be inside exeparent/config");
      }
      auto cursor = root;
      for (const auto &part : relative) {
        if (part == ".." || part == "." || part.native().find(L':') != std::wstring::npos) {
          throw std::invalid_argument("managed path traversal or alternate data stream rejected");
        }
        cursor /= part;
        const auto attrs = GetFileAttributesW(cursor.c_str());
        if (attrs != INVALID_FILE_ATTRIBUTES && (attrs & FILE_ATTRIBUTE_REPARSE_POINT)) {
          throw std::invalid_argument("managed file paths cannot contain reparse points");
        }
      }
      if (fs::weakly_canonical(path) != cursor) {
        throw std::invalid_argument("managed file path resolves outside its owned location");
      }
    };
    owned_path(sunshine.config_file);
    if (!fs::is_regular_file(sunshine.config_file)) {
      throw std::invalid_argument("managed config file must be prepared before startup");
    }
    for (const auto *key : {"file_apps", "file_state", "credentials_file", "pkey", "cert", "log_path"}) {
      const auto it = vars.find(key);
      if (it == vars.end()) {
        throw std::invalid_argument("managed profile requires all six explicit file paths");
      }
      owned_path(it->second);
    }
    if (!fs::is_regular_file(vars.at("file_apps"))) {
      throw std::invalid_argument("managed apps file must be prepared; no default applications are copied");
    }
    // Refuse an unauthenticated first-run Web UI. Never print credential values.
    boost::property_tree::ptree credentials;
    boost::property_tree::read_json(vars.at("credentials_file"), credentials);
    for (const auto *key : {"username", "password", "salt"}) {
      if (credentials.get<std::string>(key, "").empty()) {
        throw std::invalid_argument("managed admin credentials must be preseeded");
      }
    }

    // These are enforced, not recommendations that later options may override.
    for (const auto *key : {"stream_audio", "install_steam_audio_drivers", "system_tray", "upnp", "controller"}) {
      vars.insert_or_assign(key, "disabled");
    }
    for (const auto *key : {"dd_configuration_option", "dd_resolution_option", "dd_refresh_rate_option", "dd_hdr_option"}) {
      vars.insert_or_assign(key, "disabled");
    }
    vars.insert_or_assign("address_family", "ipv4");
    vars.insert_or_assign("gamepad_driver", "none");
    vars.insert_or_assign("origin_web_ui_allowed", "pc");
    vars.insert_or_assign("global_prep_cmd", "[]");
#endif
  }

  /**
   * @brief Apply parsed configuration entries to the global runtime configuration.
   * @param vars Parsed configuration entries; consumed keys are erased.
   */
  void apply_config(config_map_t &&vars) {
    prepare_jrc_managed_config(vars);
    log_config_settings(vars, true);'''
        text = replace(text, anchor, helper)
        text = replace(text, "    if (sunshine.min_log_level <= 3) {\n      for (auto &[var, _] : vars) {",
                       "    if (sunshine.jrc_managed_mode) {\n"
                       "      sunshine.flags.reset(flag::UPNP);\n"
                       "      sunshine.flags.reset(flag::FRESH_STATE);  // Do not redirect certificates into shared temp.\n"
                       "      sunshine.flags.reset(flag::CONST_PIN);\n"
                       "      sunshine.prep_cmds.clear();\n"
                       "    }\n\n"
                       "    if (sunshine.min_log_level <= 3) {\n      for (auto &[var, _] : vars) {")
        old = '''      // Create appdata folder if it does not exist
      file_handler::make_directory(platf::appdata().string());

      // Create empty config file if it does not exist
      if (!fs::exists(sunshine.config_file)) {
        std::ofstream {sunshine.config_file};
      }

      // Read config file
      auto vars = parse_config(file_handler::read_file(sunshine.config_file.c_str()));'''
        new = '''      // Read before creating anything: managed preflight must precede configured path writes.
      auto vars = fs::exists(sunshine.config_file) ?
                    parse_config(file_handler::read_file(sunshine.config_file.c_str())) : config_map_t {};'''
        text = replace(text, old, new)
        text = replace(text, "      // Apply the config. Note: This will try to create any paths", '''      const auto managed = vars.find("jrc_managed_mode");
      if (managed == vars.end() || managed->second == "disabled") {
        // Preserve the ordinary upstream creation order when managed mode is off.
        file_handler::make_directory(platf::appdata().string());
        if (!fs::exists(sunshine.config_file)) {
          std::ofstream {sunshine.config_file};
        }
      }

      // Apply the config. Note: This will try to create any paths''')
        old = "      config_loaded = true;\n    } catch (const std::filesystem::filesystem_error &err) {"
        new = '''      config_loaded = true;
    } catch (const std::invalid_argument &err) {
      std::cerr << "Invalid managed profile: " << err.what() << '\\n';
      return -1;
    } catch (const boost::property_tree::ptree_error &) {
      std::cerr << "Invalid managed credentials file\\n";
      return -1;
    } catch (const std::filesystem::filesystem_error &err) {'''
        text = replace(text, old, new)
        text = replace(text, "    if (service_admin_launch) {\n", "    if (sunshine.jrc_managed_mode && (service_admin_launch || shortcut_launch)) {\n"
                       "      return -1;  // Managed integration never starts a service or elevates.\n    }\n"
                       "    if (service_admin_launch) {\n")
    elif name == "src/main.cpp":
        text = replace(text, "int main(int argc, char *argv[]) {\n", '''int main(int argc, char *argv[]) {
  // Deliberately before config, logging, platform setup, workers and listener initialization.
  // C++/DLL static initialization still occurs before main; this is not a sandbox proof.
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "--jrc-capabilities") == 0) {
      if (argc != 2) {
        return 2;
      }
      std::cout << R"({"integrationProtocol":1,"managedMode":true,"isolatedRuntimeRequired":true,"skipsNvidiaPreferences":true,"disablesMdns":true,"separateAdminLoopback":true,"managedShutdownApi":true,"videoOnly":true,"startupProbeMayInitializeCapture":true,"sourceCommit":"3ced505895a5ed9304e46915d419c51670dc403a"})" << '\\n';
      return 0;
    }
  }
''')
        text = replace(text, "  config::select_all_gamepad_drivers_if_licensed(lvh::get_license_status().license.licensed());",
                       "  if (!config::sunshine.jrc_managed_mode) {\n"
                       "    config::select_all_gamepad_drivers_if_licensed(lvh::get_license_status().license.licensed());\n  }")
        old = '''  auto display_device_deinit_guard = display_device::init(platf::appdata() / "display_device.state", config::video);
  if (!display_device_deinit_guard) {
    BOOST_LOG(error) << "Display device session failed to initialize"sv;
  }'''
        new = '''  std::unique_ptr<platf::deinit_t> display_device_deinit_guard;
  if (!config::sunshine.jrc_managed_mode) {
    // Even disabled display configuration can restore stale persistence in init().
    display_device_deinit_guard = display_device::init(platf::appdata() / "display_device.state", config::video);
    if (!display_device_deinit_guard) {
      BOOST_LOG(error) << "Display device session failed to initialize"sv;
    }
  }'''
        text = replace(text, old, new)
        text = replace(text, "  if (nvprefs_instance.load()) {", "  if (!config::sunshine.jrc_managed_mode && nvprefs_instance.load()) {")
        text = replace(text, "  if (nvprefs_instance.owning_undo_file() && nvprefs_instance.load()) {",
                       "  if (!config::sunshine.jrc_managed_mode && nvprefs_instance.owning_undo_file() && nvprefs_instance.load()) {")
        text = replace(text, "    mDNS = platf::publish::start();", "    if (!config::sunshine.jrc_managed_mode) {\n      mDNS = platf::publish::start();\n    }")
        text = replace(text, "    upnp_unmap = upnp::start();", "    if (!config::sunshine.jrc_managed_mode) {\n      upnp_unmap = upnp::start();\n    }")
        text = replace(text, "  std::unique_ptr<platf::deinit_t> mDNS;", '''  if (config::sunshine.jrc_managed_mode &&
      (config::sunshine.username.empty() || config::sunshine.password.empty() || config::sunshine.salt.empty())) {
    BOOST_LOG(fatal) << "Managed admin credentials were not loaded; refusing listeners"sv;
    return -1;
  }

  std::unique_ptr<platf::deinit_t> mDNS;''')
    elif name == "src/confighttp.cpp":
        text = replace(text, "  void print_req(const req_https_t &request) {\n", '''  void print_req(const req_https_t &request) {
    if (config::sunshine.jrc_managed_mode) {
      return;  // Managed admin headers/query strings may contain credentials or CSRF tokens.
    }
''')
        text = replace(text, "  /**\n   * @brief Close the currently running application.", '''  /**
   * @brief Stop only this managed daemon through the normal shutdown path.
   * No request parameters; authentication and the existing CSRF policy still apply.
   */
  void jrcShutdown(const resp_https_t &response, const req_https_t &request) {
    if (!config::sunshine.jrc_managed_mode || config::sunshine.username.empty() ||
        net::addr_to_normalized_string(request->remote_endpoint().address()) != "127.0.0.1") {
      response->write(SimpleWeb::StatusCode::client_error_forbidden);
      return;
    }
    if (!authenticate(response, request)) {
      return;
    }
    const auto client_id = get_client_id(request);
    const auto token = request->header.find("X-CSRF-Token");
    if (token == request->header.end()) {
      bad_request(response, "Managed shutdown requires X-CSRF-Token");
      return;
    }
    if (!validate_csrf_token(response, request, client_id) ||
        !validate_stored_csrf_token(response, request, client_id, token->second)) {
      return;
    }
    if (!request->parse_query_string().empty() || request->content.peek() != std::char_traits<char>::eof()) {
      bad_request(response, "Managed shutdown takes no parameters or body");
      return;
    }
    send_response(response, nlohmann::json {{"status", true}});
    // Stop only after the response has been sent, off the HTTP handler thread.
    response->send([](const auto &ec) {
      if (!ec) {
        task_pool.push([]() { lifetime::exit_sunshine(0, true); });
      }
    });
  }

  /**
   * @brief Close the currently running application.''')
        text = replace(text, '    server.resource["^/api/apps/close$"]["POST"] = closeApp;',
                       '    server.resource["^/api/apps/close$"]["POST"] = closeApp;\n'
                       '    if (config::sunshine.jrc_managed_mode) {\n'
                       '      server.resource["^/api/jrc/shutdown$"]["POST"] = jrcShutdown;\n    }')
        text = replace(text, "    server.config.address = net::get_bind_address(address_family);",
                       '    server.config.address = config::sunshine.jrc_managed_mode ? "127.0.0.1" : net::get_bind_address(address_family);')
        text = replace(text, "    const auto display_addr = net::get_bind_address_url_host();",
                       '    const auto display_addr = config::sunshine.jrc_managed_mode ? "127.0.0.1"s : net::get_bind_address_url_host();')
    elif name == "src/entry_handler.cpp":
        text = replace(text, "net::get_bind_address_url_host(), static_cast<int>(net::map_port(confighttp::PORT_HTTPS))",
                       '(config::sunshine.jrc_managed_mode ? "127.0.0.1" : net::get_bind_address_url_host()), static_cast<int>(net::map_port(confighttp::PORT_HTTPS))')
    elif name == "src/process.cpp":
        text = replace(text, "    _app_id = app_id;\n    _app = *iter;", '''    if (config::sunshine.jrc_managed_mode &&
        (!iter->cmd.empty() || !iter->prep_cmds.empty() || !iter->detached.empty() ||
         (!iter->output.empty() && iter->output != "null"sv))) {
      BOOST_LOG(error) << "Managed mode permits only command-free Desktop applications"sv;
      return 403;
    }

    _app_id = app_id;
    _app = *iter;''')
    elif name == "src/platform/windows/misc.cpp":
        text = replace(text, "    if (nvprefs_instance.load()) {", "    if (!config::sunshine.jrc_managed_mode && nvprefs_instance.load()) {")
        for function in ("streaming_will_start", "streaming_will_stop"):
            text = replace(text, f"  void {function}() {{\n", f"  void {function}() {{\n"
                           "    if (config::sunshine.jrc_managed_mode) {\n"
                           "      return;  // No global DWM/WLAN/Mouse Keys or scheduling tuning in managed mode.\n"
                           "    }\n")
    elif name == "src/platform/windows/nvprefs/nvprefs_interface.cpp":
        text = replace(text, '#include "undo_file.h"', '#include "undo_file.h"\n#include "src/config.h"')
        text = replace(text, "  bool nvprefs_interface::load() {\n", '''  bool nvprefs_interface::load() {
    // Defense in depth for restore commands and streaming/recovery call sites.
    // No load means no owned undo file, so the destructor has nothing to restore.
    if (config::sunshine.jrc_managed_mode) {
      return false;
    }
''')
    return text


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", type=Path, required=True)
    args = parser.parse_args()
    assert git(args.upstream, "rev-parse", "HEAD").decode().strip() == PIN, "wrong upstream HEAD"
    work = ROOT / "tools" / "sunshine-managed-worktree"
    patch = BASE / "patches" / "0001-jrc-managed-mode.patch"
    before, after, hashes = {}, {}, {}
    for name in FILES:
        source = git(args.upstream, "show", f"{PIN}:{name}").decode("utf-8")
        before[name] = source
        after[name] = transform(name, source)
        assert before[name] != after[name], name
    for name, source in after.items():
        target = work / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(source.encode("utf-8"))
        hashes[name] = {"before": hashlib.sha256(before[name].encode()).hexdigest(),
                        "after": hashlib.sha256(source.encode()).hexdigest()}
    content = ""
    for name in FILES:
        content += f"diff --git a/{name} b/{name}\n"
        content += "".join(difflib.unified_diff(before[name].splitlines(keepends=True),
                                             after[name].splitlines(keepends=True),
                                             fromfile=f"a/{name}", tofile=f"b/{name}"))
    patch.parent.mkdir(parents=True, exist_ok=True)
    patch.write_bytes(content.encode("utf-8"))
    (BASE / "validation" / "source-hashes.json").write_text(
        json.dumps({"sourceCommit": PIN, "files": hashes,
                    "patchSha256": hashlib.sha256(content.encode()).hexdigest()}, indent=2) + "\n", encoding="utf-8")
    for name in ("LICENSE", "NOTICE"):
        (BASE / "docs" / f"UPSTREAM-{name}").write_bytes(git(args.upstream, "show", f"{PIN}:{name}"))
    print(f"Generated {len(FILES)}-file source patch; no Sunshine binary executed")


if __name__ == "__main__":
    main()
