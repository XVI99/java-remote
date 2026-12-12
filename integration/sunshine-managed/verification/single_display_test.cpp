// Pure layout checks. No display API, privileges, or running host required.
#include "jrc_canvas.h"
#include <cassert>
#include <cstdio>
namespace jrc {
    static std::optional<canvas_layout_t> current;
    std::optional<canvas_layout_t> resolve_canvas_layout() { return current; }
}
int main() {
    using namespace jrc;
    canvas_tile_t a { {}, L"Left", {-2560,0,0,1440}, "sample-left" };
    canvas_tile_t b { {}, L"Right", {0,0,2560,1440}, "sample-right" };
    const canvas_layout_t pair { {a,b}, {-2560,0,2560,1440}, {} };
    const auto ka = screen_key(a), kb = screen_key(b);
    assert(ka && kb && ka != kb);
    assert(!capture_canvas(ka));
    current = pair;
    const auto left = capture_canvas(ka), right = capture_canvas(kb), both = capture_canvas(0);
    assert(left && left->tiles.size()==1 && left->bounds.left==-2560 && left->bounds.right==0);
    assert(right && right->tiles.size()==1 && right->bounds.left==0 && right->bounds.right==2560);
    assert(both && both->tiles.size()==2 && both->bounds.right-both->bounds.left==5120);
    assert(!capture_canvas(ka^1) && current->tiles.size()==2);
    current->tiles[0].bounds.left = -1920;
    assert(!capture_canvas(ka)); // no implicit fallback to a different rectangle
    current = pair;
    current->tiles[0].target_path = "replaced";
    assert(!capture_canvas(ka));
    current = pair;
    current->tiles.push_back(a);
    assert(!capture_canvas(ka)); // reject collisions
    current = pair;
    current->virtual_lease = L"private";
    assert(!capture_canvas(kb));
    current = pair;
    current->tiles.resize(1);
    assert(!capture_canvas(ka));
    std::puts("PASS single-display bounds, identity, hotplug, virtual lease, ambiguity and fallback");
}
