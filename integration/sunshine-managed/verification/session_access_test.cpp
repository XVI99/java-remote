// Compile with the managed Sunshine src directory on the include path.
#include <cassert>
#include <iostream>
#include "jrc_session_access.hpp"

int main() {
    jrc::session_access access;
    auto current = [&]() { return access.scope(8, "owner", "owner", true); };
    assert(!access.controlling() && !current());
    access.set_control(true);
    const auto scope = current();
    assert(access.controlling() && scope != 0);
    assert(!access.scope(8, "owner", "other", true));
    assert(!access.scope(8, "", "", true));
    assert(!access.scope(0, "owner", "owner", true));
    assert(!access.scope(8, "owner", "owner", false));
    assert(access.scope(9, "owner", "owner", true) != scope);
    access.set_control(true);
    assert(current() == scope);
    access.set_control(false);
    assert(!access.controlling() && !current());
    access.set_control(true);
    assert(current() && current() != scope);
    std::cout << "PASS session identity, control gating, revocation and scope renewal\n";
}
