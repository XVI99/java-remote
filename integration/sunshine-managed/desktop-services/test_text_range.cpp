#define JRC_DESKTOP_TEXT_ONLY
#include "jrc_desktop_services.hpp"
#include <cassert>
#include <cstring>
#include <iostream>
#include <vector>

int main() {
  using namespace jrc::desktop_services;
  std::u16string text;
  for (int i = 0; i < 400000; ++i) text += u"\u4e2d\u6587\U0001f680\r\nplain text\t";
  const auto bytes = text.size() * sizeof(char16_t);
  const auto *source = reinterpret_cast<const unsigned char*>(text.data());
  std::vector<unsigned char> received;
  std::uint64_t offset = 0;
  int chunks = 0;
  do {
    const auto part = text_range(source,bytes,77,77,offset);
    assert(part.at("ok") == true);
    assert(part.at("bytes") == std::to_string(bytes));
    const auto encoded = part.at("data").get<std::string>();
    assert(encoded.size() <= 65536);
    const auto nibble = [](char value) { return value <= '9' ? value - '0' : value - 'a' + 10; };
    for (std::size_t i = 0; i < encoded.size(); i += 2) received.push_back((nibble(encoded[i]) << 4) | nibble(encoded[i + 1]));
    offset = received.size();
    ++chunks;
  } while (offset < bytes);
  assert(received.size() == bytes && std::memcmp(source,received.data(),bytes) == 0);
  assert(!text_range(source,bytes,78,77,0).at("ok").get<bool>());
  assert(!text_range(source,bytes,77,77,1).at("ok").get<bool>());
  assert(!text_range(source,bytes,77,77,bytes + 2).at("ok").get<bool>());
  const auto empty = text_range(source,0,77,0,0);
  assert(empty.at("ok") == true && empty.at("data") == "");
  std::uint64_t value = 0;
  assert(number("18446744073709551615",value));
  for (const auto invalid : {"", "-1", "1x", "18446744073709551616", " 1"}) assert(!number(invalid,value));
  std::cout << "PASS " << bytes << " bytes of Unicode/newline/plain text across " << chunks
            << " chunks; exact reconstruction and revision/bounds checks\n";
}
