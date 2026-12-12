#include "jrc_privacy_report.hpp"
#include <cassert>
#include <iostream>
#include <thread>
int main(){
    const jrc::privacy_scope scope{123,456};
    const auto grant=jrc::privacy_intents::authorize(scope);
    jrc::privacy_intents::request(scope,true);
    const auto request=jrc::privacy_intents::observe(scope).request;
    assert(jrc::privacy_report::observe(scope)=="unknown");
    assert(!jrc::privacy_report::apply(scope,grant+1,request,"on"));
    assert(!jrc::privacy_report::apply(scope,grant,request+1,"on"));
    assert(!jrc::privacy_report::apply(scope,grant,request,"invalid"));
    assert(jrc::privacy_report::apply(scope,grant,request,"starting"));
    assert(jrc::privacy_report::observe(scope)=="starting");
    assert(jrc::privacy_report::apply(scope,grant,request,"on"));
    assert(jrc::privacy_report::observe(scope)=="on");
    std::this_thread::sleep_for(std::chrono::milliseconds(3100));
    assert(jrc::privacy_report::observe(scope)=="unknown");
    jrc::privacy_intents::revoke(scope,grant);
    assert(!jrc::privacy_report::apply(scope,grant,request,"on"));
    assert(jrc::privacy_report::observe(scope)=="unknown");
    std::cout<<"PASS actual privacy acknowledgement, request/grant binding, stale heartbeat and revocation checks\n";
}
