#pragma once
#include "jrc_privacy_intent.hpp"
#include <chrono>
#include <string>

namespace jrc {
  // A request is not proof that Windows has actually installed its privacy curtains.
  class privacy_report {
    using clock=std::chrono::steady_clock;
  public:
    static bool valid(std::string_view phase){return phase=="off"||phase=="starting"||phase=="on"||phase=="stopping"||phase=="failed";}
    static bool apply(privacy_scope scope,uint64_t grant,uint64_t request,std::string phase){
      const auto intent=privacy_intents::observe(scope);
      if(!valid(phase)||!grant||intent.grant!=grant||intent.request!=request)return false;
      std::lock_guard lock{mutex};currentScope=scope;currentGrant=grant;currentRequest=request;currentPhase=std::move(phase);updated=clock::now();return true;
    }
    static std::string observe(privacy_scope scope){
      const auto intent=privacy_intents::observe(scope);
      std::lock_guard lock{mutex};
      if(!scope||!intent.grant||currentScope!=scope||currentGrant!=intent.grant||currentRequest!=intent.request||clock::now()-updated>std::chrono::seconds(3))return "unknown";
      return currentPhase;
    }
  private:
    inline static std::mutex mutex;
    inline static privacy_scope currentScope{};
    inline static uint64_t currentGrant=0,currentRequest=0;
    inline static std::string currentPhase="unknown";
    inline static clock::time_point updated{};
  };
}
