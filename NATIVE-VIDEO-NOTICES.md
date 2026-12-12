# Native synthetic video — third-party notices

This personal-use Windows preview includes Release AMD64 builds of the components below. The original licenses and notices from the exact vcpkg install are in `licenses/` next to this file. The sender uses Windows Media Foundation from Windows; it does not include a separate H.264 encoder or codec DLL.

| Component | Version | Corresponding source |
| --- | --- | --- |
| libdatachannel | 0.24.6, media/SRTP enabled, WebSocket disabled | [upstream v0.24.6](https://github.com/paullouisageneau/libdatachannel/tree/v0.24.6), [pinned vcpkg patches and build recipe](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports/libdatachannel) |
| libjuice | 1.7.4 | [upstream v1.7.4](https://github.com/paullouisageneau/libjuice/tree/v1.7.4), [pinned vcpkg patches and build recipe](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports/libjuice) |
| libSRTP | 2.8.1 | [upstream v2.8.1](https://github.com/cisco/libsrtp/tree/v2.8.1), [pinned vcpkg recipe](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports/libsrtp) |
| OpenSSL | 3.6.5 | [upstream 3.6.5](https://github.com/openssl/openssl/tree/openssl-3.6.5), [pinned vcpkg recipe](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports/openssl) |
| usrsctp | 0.9.5.0 | [upstream 0.9.5.0](https://github.com/sctplab/usrsctp/tree/0.9.5.0), [pinned vcpkg recipe](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports/usrsctp) |
| plog and nlohmann/json | 1.1.11 and 3.12.0 | [plog](https://github.com/SergiusTheBest/plog/tree/1.1.11), [json](https://github.com/nlohmann/json/tree/v3.12.0), [pinned vcpkg ports tree](https://github.com/microsoft/vcpkg/tree/9eec002df1cd109f8f104cd966a763daf9751489/ports) |

The Microsoft Visual C++ Release CRT DLLs come from the official Build Tools x64 redistributable directory. Their use/distribution is subject to Microsoft's applicable license terms. No build toolchain, debug CRT, network service, proprietary remote-desktop component, or driver is shipped. This notice makes no claim of public redistribution or codec patent clearance.
