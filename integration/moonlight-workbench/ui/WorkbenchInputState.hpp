#pragma once
#include "WorkbenchChannel.hpp"
#include <QMap>
#include <functional>

// One consumer owns all held input for the shared session, irrespective of the number of views.
class WorkbenchInputState {
public:
    using Input=WorkbenchChannel::Input;
    explicit WorkbenchInputState(std::function<void(const Input&)> output):output(std::move(output)){}
    void release(){
        for(auto it=keys.cbegin();it!=keys.cend();++it)output({WorkbenchChannel::Key,it.key(),0,it.value(),0});
        keys.clear();
        for(int button=1;button<=5;++button)if(buttons&(1u<<button))output({WorkbenchChannel::Button,button,0});
        buttons=0;
    }
    void accept(const Input& event,bool controlling){
        if(event.type==WorkbenchChannel::ReleaseInput){release();return;}
        if(!controlling)return;
        switch(event.type){
        case WorkbenchChannel::Key:
            if(event.a<1||event.a>255||(event.b!=0&&event.b!=1)||(event.c&~31))return;
            if(event.b)keys.insert(event.a,event.c);else if(!keys.remove(event.a))return;
            break;
        case WorkbenchChannel::Button:
            if(event.a<1||event.a>5||(event.b!=0&&event.b!=1))return;
            if(event.b)buttons|=1u<<event.a;else {if(!(buttons&(1u<<event.a)))return;buttons&=~(1u<<event.a);}
            break;
        case WorkbenchChannel::Pointer:
            if(event.c<1||event.d<1||event.c>32767||event.d>32767||event.a<0||event.b<0||event.a>=event.c||event.b>=event.d)return;
            break;
        case WorkbenchChannel::Wheel:
            if(event.a < -32767||event.a>32767||event.b < -32767||event.b>32767)return;
            break;
        default:return;
        }
        output(event);
    }
private:
    QMap<int,int> keys;
    quint32 buttons=0;
    std::function<void(const Input&)> output;
};
