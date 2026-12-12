#include "sender_common.hpp"
#include <cstdio>
#include <memory>

namespace {
using namespace std::chrono_literals;
void require(bool ok,const char*why){if(!ok)throw std::runtime_error(why);}
struct Pipe {
    HANDLE input=nullptr,writer=nullptr,output=nullptr,reader=nullptr;
    std::unique_ptr<probe::Protocol> protocol;
    explicit Pipe(bool v2) {
        require(CreatePipe(&input,&writer,nullptr,8192)&&CreatePipe(&reader,&output,nullptr,8192),"create protocol pipes");
        const auto oldIn=GetStdHandle(STD_INPUT_HANDLE),oldOut=GetStdHandle(STD_OUTPUT_HANDLE);
        SetStdHandle(STD_INPUT_HANDLE,input);SetStdHandle(STD_OUTPUT_HANDLE,output);
        protocol=std::make_unique<probe::Protocol>();protocol->version2(v2);
        SetStdHandle(STD_INPUT_HANDLE,oldIn);SetStdHandle(STD_OUTPUT_HANDLE,oldOut);
    }
    ~Pipe(){protocol.reset();for(auto h:{input,writer,output,reader})if(h)CloseHandle(h);}
    void send(std::string_view bytes){DWORD written=0;require(WriteFile(writer,bytes.data(),static_cast<DWORD>(bytes.size()),&written,nullptr)&&written==bytes.size(),"write control");}
    void offer(std::string_view trailing={}){send("OFFER 3\nv=0"+std::string(trailing));require(protocol->waitOffer(probe::Clock::now()+1s)=="v=0","offer framing");}
};
void controls(){
    {Pipe p(false);p.offer();require(!p.protocol->stopPending(),"v1 premature stop");p.send("K");require(p.protocol->stopPending(),"v1 any byte not stopped");}
    {Pipe p(false);p.offer("RATE 1 2000000\n");require(p.protocol->stopPending(),"v1 trailing control did not cancel");}
    {Pipe p(true);p.offer("KEY");require(!p.protocol->stopPending()&&!p.protocol->takeKeyframe(),"v2 partial command cancelled");
     p.send("FRAME\nRATE 1 2000000\n");require(!p.protocol->stopPending()&&p.protocol->takeKeyframe()&&!p.protocol->takeKeyframe(),"KEYFRAME command");
     auto rate=p.protocol->takeRate();require(rate&&rate->revision==1&&rate->bitrate==2'000'000,"RATE framing");
     p.send("RATE 2 500000000\n");require(!p.protocol->stopPending(),"outofcap RATE must be rejected recoverably by media owner");
     rate=p.protocol->takeRate();require(rate&&rate->revision==2&&rate->bitrate==500'000'000,"RATE silently clamped");
     p.send("STOP\n");require(p.protocol->stopPending(),"STOP command");}
    for(const auto text:{"RATE 0 8000000\n","RATE -1 8000000\n","RATE 1 8M\n","RATE 9007199254740992 2000000\n","UNKNOWN\n"}){
        Pipe p(true);p.offer();p.send(text);require(p.protocol->stopPending(),"malformed v2 command not stopped");}
    {Pipe p(true);p.offer();p.send(std::string(81,'X'));require(p.protocol->stopPending(),"unbounded partial control accepted");}
    {Pipe p(true);p.offer();p.send("RATE 1 8000000\n");require(!p.protocol->stopPending()&&p.protocol->takeRate(),"first revision");
     p.send("RATE 1 2000000\n");require(p.protocol->stopPending(),"duplicate stale revision not stopped");}
    {Pipe p(true);p.offer();CloseHandle(p.writer);p.writer=nullptr;require(p.protocol->stopPending(),"v2 EOF not cancelled");}
}
}
int main(){try{controls();std::puts("v1 compatibility, v2 bounded fragmented controls, revisions, raw unclamped RATE, STOP/EOF passed; no desktop/socket");return 0;}
catch(const std::exception&e){std::fprintf(stderr,"protocol: %s\n",e.what());return 1;}}
