/**
 * @file jrc_launch_gate_check.cpp
 * @brief Standalone verification of Sunshine's src/jrc_launch_gate.hpp.
 *
 * Compiles and links nothing from Sunshine itself, so it can exercise BOTH halves of the decision - command lines
 * that must be refused and the launcher's command line that must be allowed - without any possibility of starting
 * Sunshine, touching a display, a driver or a listener.
 */
// The header path is supplied by the build script (JRC_GATE_HEADER="..."): adding Sunshine's src/ to the include
// path is not an option because its own process.h would shadow the system <process.h>.
#ifndef JRC_GATE_HEADER
  #error "Compile with -DJRC_GATE_HEADER=\"<path to sunshine>/src/jrc_launch_gate.hpp\""
#endif
#include JRC_GATE_HEADER

// standard includes
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

namespace fs = std::filesystem;

namespace {
  struct FileCase {
    const char *name;  ///< Short description.
    std::string content;  ///< File body; ignored when `exists` is false.
    bool exists;  ///< Whether the file is created at all.
    bool expected;  ///< Expected result of jrc::config_declares_managed_mode().
  };

  int failures = 0;  ///< Number of failed checks.

  /**
   * @brief Record the outcome of one check.
   * @param pass Whether the check passed.
   * @param name Description of the check.
   */
  void record(bool pass, const std::string &name) {
    if (!pass) {
      ++failures;
    }
    std::printf("%s %s\n", pass ? "PASS" : "FAIL", name.c_str());
  }
}  // namespace

int main(int argc, char *argv[]) {
  // With file arguments: judge real config files only (exit code 0 when every one of them would be allowed).
  if (argc > 1) {
    int refused = 0;
    for (int i = 1; i < argc; ++i) {
      const bool allowed = jrc::config_declares_managed_mode(argv[i]);
      if (!allowed) {
        ++refused;
      }
      std::printf("%s %s\n", allowed ? "ALLOWED" : "REFUSED", argv[i]);
    }
    return refused == 0 ? 0 : 1;
  }
  const std::string launcher_template =
      "# JavaRemote owned managed instance; never reuse this file in an installed Sunshine.\n"
      "jrc_managed_mode = enabled\n"
      "sunshine_name = JavaRemote Managed 143ba719\n"
      "bind_address = 127.0.0.1\n"
      "port = 47989\n";
  std::string oversized;
  while (oversized.size() < 1200 * 1024) {
    oversized += "# padding padding padding padding padding padding padding padding padding padding\n";
  }
  oversized += "jrc_managed_mode = enabled\n";

  const std::vector<FileCase> file_cases {
    {"launcher template declares managed mode", launcher_template, true, true},
    {"plain managed line", "jrc_managed_mode = enabled\n", true, true},
    {"no blanks around '='", "jrc_managed_mode=enabled\n", true, true},
    {"tabs, leading blanks, CRLF, trailing blanks", "  jrc_managed_mode \t=\t enabled  \r\n", true, true},
    {"trailing comment", "jrc_managed_mode = enabled # note\n", true, true},
    {"UTF-8 BOM on the first line", std::string("\xEF\xBB\xBF") + "jrc_managed_mode = enabled\n", true, true},
    {"managed line is not the first line", "port = 47989\njrc_managed_mode = enabled\n", true, true},
    {"no newline at end of file", "jrc_managed_mode = enabled", true, true},
    {"earlier line with two '=' signs", "port = a = b\njrc_managed_mode = enabled\n", true, true},
    {"empty file", "", true, false},
    {"only comments", "# jrc_managed_mode = enabled\n", true, false},
    {"commented-out managed line before real settings", "#jrc_managed_mode = enabled\nport = 47989\n", true, false},
    {"explicitly disabled", "jrc_managed_mode = disabled\n", true, false},
    {"value has extra suffix", "jrc_managed_mode = enabledx\n", true, false},
    {"value truncated", "jrc_managed_mode = enable\n", true, false},
    {"value in upper case", "jrc_managed_mode = ENABLED\n", true, false},
    {"different key with same suffix", "xjrc_managed_mode = enabled\n", true, false},
    {"key with extra suffix", "jrc_managed_mode_extra = enabled\n", true, false},
    {"empty value", "jrc_managed_mode =\n", true, false},
    {"value only inside a comment", "jrc_managed_mode = #enabled\n", true, false},
    {"list value", "jrc_managed_mode = [enabled]\n", true, false},
    {"double '=' makes the value '=enabled'", "jrc_managed_mode == enabled\n", true, false},
    {"key indented with '#' right after '='", "jrc_managed_mode =#enabled\n", true, false},
    {"managed line only after the size limit", oversized, true, false},
    {"file does not exist", "", false, false},
  };

  const auto dir = fs::temp_directory_path() / "jrc-gate-check";
  std::error_code ec;
  fs::remove_all(dir, ec);
  fs::create_directories(dir, ec);
  int index = 0;
  for (const auto &file_case : file_cases) {
    const auto path = dir / ("case-" + std::to_string(index++) + ".conf");
    if (file_case.exists) {
      std::ofstream out {path, std::ios::binary | std::ios::trunc};
      out << file_case.content;
    }
    const bool actual = jrc::config_declares_managed_mode(path.string().c_str());
    record(actual == file_case.expected, std::string("config: ") + file_case.name +
        (actual == file_case.expected ? "" : std::string(" (expected ") + (file_case.expected ? "allowed" : "refused") + ")"));
  }
  record(!jrc::config_declares_managed_mode(dir.string().c_str()), "config: a directory instead of a file is refused");

  const auto good = (dir / "good.conf").string();
  { std::ofstream out {good, std::ios::binary | std::ios::trunc}; out << launcher_template; }
  const auto bad = (dir / "bad.conf").string();
  { std::ofstream out {bad, std::ios::binary | std::ios::trunc}; out << "port = 47989\n"; }

  struct ArgCase {
    const char *name;  ///< Short description.
    std::vector<std::string> args;  ///< Arguments after the program name.
    jrc::launch_decision expected;  ///< Expected decision.
  };
  const std::vector<ArgCase> arg_cases {
    {"double-click: no arguments", {}, jrc::launch_decision::no_arguments},
    {"launcher probe", {"--jrc-capabilities"}, jrc::launch_decision::allowed},
    {"--version", {"--version"}, jrc::launch_decision::unsupported_option},
    {"--creds with two values", {"--creds", "u", "p"}, jrc::launch_decision::unsupported_argument_count},
    {"two config paths", {good, "extra.conf"}, jrc::launch_decision::unsupported_argument_count},
    {"single dash option", {"-x"}, jrc::launch_decision::unsupported_option},
    {"launcher start with the managed config", {good}, jrc::launch_decision::allowed},
    {"config without managed mode", {bad}, jrc::launch_decision::config_not_managed},
    {"missing config", {(dir / "missing.conf").string()}, jrc::launch_decision::config_not_managed},
    {"probe with an extra argument is left to main's capabilities block", {"--jrc-capabilities", "extra"}, jrc::launch_decision::allowed},
  };
  for (const auto &arg_case : arg_cases) {
    std::vector<char *> argv;
    std::string program {"sunshine.exe"};
    argv.push_back(program.data());
    std::vector<std::string> args {arg_case.args};  // mutable copies: decide_launch takes char *
    for (auto &arg : args) {
      argv.push_back(arg.data());
    }
    argv.push_back(nullptr);
    const auto actual = jrc::decide_launch(static_cast<int>(argv.size()) - 1, argv.data());
    record(actual == arg_case.expected, std::string("argv: ") + arg_case.name +
        (actual == arg_case.expected ? "" : std::string(" (expected \"") + jrc::describe(arg_case.expected) + "\", got \"" + jrc::describe(actual) + "\")"));
  }

  fs::remove_all(dir, ec);
  std::printf("%s: %d failure(s)\n", failures == 0 ? "PASS launch-gate header logic" : "FAIL launch-gate header logic", failures);
  return failures == 0 ? 0 : 1;
}
