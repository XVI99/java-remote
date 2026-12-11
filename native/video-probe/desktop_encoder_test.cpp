#include "desktop_encoder.hpp"
#include <charconv>
#include <cstdio>
#include <string_view>

namespace {
void require(bool ok,const char *why){if(!ok)throw std::runtime_error(why);}
void policy() {
    const auto no=[] {return false;};
    bool rejected=false;
    try{probe::DesktopEncoder::physical({1280,720,60,8'000'000},32,0,{60000,1001},no);}
    catch(const probe::UnsupportedPreset&){rejected=true;}
    require(rejected,"fractional physical source refresh must not be rounded up to60");
    rejected=false;
    try{probe::DesktopEncoder::physical({1150,720,60,8'000'000},32,0,{60,1},no);}
    catch(const probe::UnsupportedPreset&){rejected=true;}
    require(rejected,"non16aligned highFPS exactaspect must not use unsupportedhardware or distort");
    rejected=false;
    try{probe::DesktopEncoder::physical({640,480,60,8'000'000},31,0,{60,1},no);}
    catch(const probe::UnsupportedPreset&){rejected=true;}
    require(rejected,"unverified480p hardware must be rejected beforedriveractivation");
    auto baseline=probe::DesktopEncoder::physical({1280,720,30,8'000'000},31,0,{0,0},no);
    require(std::string_view(baseline->engine())=="software-mf","baseline30 unexpectedly activatedhardware");
    auto encoder=probe::DesktopEncoder::software({640,360,30,2'000'000},31);
    require(std::string_view(encoder->engine())=="software-mf","software engine mislabeled");
    std::vector<std::uint8_t> pixels(640*360*3/2,128);
    unsigned output=0;
    for(unsigned i=0;i<4;++i)for(const auto &au:encoder->encodeNv12At(pixels,100+i,1'000'000+i*400'000,i==0)){
        require(au.index==100+output&&au.pts==1'000'000+output*400'000,"facade lost irregularglobalPTS");++output;
    }
    require(output>=2,"software facade produced nooutput");
}
void hardware(std::uint64_t luid) {
    const auto no=[] {return false;};
    for(const auto fps:{60u,90u,144u}) {
        const auto level=fps==30?31u:fps==60?32u:42u;
        const probe::VideoFormat f{1280,720,fps,8'000'000};
        auto encoder=probe::DesktopEncoder::physical(f,level,luid,{fps,1},no);
        require(std::string_view(encoder->engine())=="hardware-mf","explicitknownhardware wrapper didnotselecthardware");
        std::vector<std::uint8_t> pixels(f.nv12Bytes(),128);
        unsigned outputs=0;
        for(unsigned i=0;i<8;++i){
            pixels[i]=static_cast<std::uint8_t>(i*17);
            const auto pts=2'000'000+probe::frameTime(i,fps,probe::kMfTimebase)+std::int64_t(i/3)*100'000;
            for(const auto &au:encoder->encodeNv12At(pixels,400+i,pts,i==0,true)){
                const auto n=au.index-400;
                require(au.pts==2'000'000+probe::frameTime(n,fps,probe::kMfTimebase)+std::int64_t(n/3)*100'000,
                        "hardwarefacade reconstructedPTSfromoutputcount");++outputs;
            }
        }
        require(outputs>=6,"hardware facade output stalled");
        auto changed=f;changed.bitrate=2'000'000;
        auto replacement=encoder->rebuild(changed);
        auto first=replacement->encodeNv12At(pixels,999,20'000'000,true,true);
        require(first.size()==1&&first.front().idr&&first.front().index==999&&first.front().pts==20'000'000,
                "livehardwareRATE firstIDR/outputPTS verification failed");
        std::printf("desktop encoder facade720p%u HW8M->2M exactglobalPTS and realfirstIDR pass; sourceidentity suppliedforoffline testonly\n",fps);
    }
}
}
int main(int argc,char **argv){try{
    probe::MfRuntime mf;policy();
    if(argc==2){std::uint64_t luid=0;const auto end=argv[1]+std::char_traits<char>::length(argv[1]);
        const auto r=std::from_chars(argv[1],end,luid,16);require(r.ec==std::errc{}&&r.ptr==end&&luid,"explicitLUIDhexrequired");hardware(luid);}
    else require(argc==1,"unexpectedargs");
    std::puts("desktopencoder facade policy passed; no physicalcapture/socket");return 0;
}catch(const std::exception &e){std::fprintf(stderr,"desktopencoder: %s\n",e.what());return 1;}}
