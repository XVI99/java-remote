package localremote;

/** Host-selected acquisition path; never selected by a remote browser. */
enum CaptureMode {
    DXGI("dxgi"), COMPATIBILITY("compatibility");

    final String id;
    CaptureMode(String id) { this.id = id; }
}
