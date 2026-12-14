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
        case WorkbenchChannel::Paste: {
            // Preserve an already-held Ctrl. Never synthesize a shortcut
            // after focus has moved or with another key/modifier held.
            for (const auto key : keys.keys()) if (key!=0x11 && key!=0xa2 && key!=0xa3) return;
            if (buttons) return;
            if (keys.isEmpty()) output({WorkbenchChannel::Key,0xa2,1,2});
            output({WorkbenchChannel::Key,0x56,1,2});
            output({WorkbenchChannel::Key,0x56,0,2});
            if (keys.isEmpty()) output({WorkbenchChannel::Key,0xa2,0,0});
            return;
        }
        case WorkbenchChannel::Key:
            if(event.a<1||event.a>255||(event.b!=0&&event.b!=1)||(event.c&~31))return;
            if(event.b && event.a==0x1b && (event.c&15)==3) {
                // Task Manager can switch the foreground before physical key-up.
                // Finish this chord in the same queue turn. Leave all unrelated
                // keys/buttons alone and ignore redundant physical releases.
                if(!ctrlDown()) pressModifier(0xa2,2);
                if(!keys.contains(0x10)&&!keys.contains(0xa0)&&!keys.contains(0xa1)) pressModifier(0xa0,3);
                output(event);
                output({WorkbenchChannel::Key,0x1b,0,3});
                keys.remove(0x1b);
                for(int code:{0x10,0xa0,0xa1,0x11,0xa2,0xa3}) {
                    const int extended=keys.value(code)&16;
                    if(keys.remove(code))output({WorkbenchChannel::Key,code,0,extended});
                }
                return;
            }
            // Qt can deliver just the letter with Ctrl set when the viewer
            // gained focus after Ctrl went down. Bracket that one edit command.
            if(event.b && (event.c&15)==2 && !ctrlDown() && !keys.contains(event.a) &&
               (event.a==0x43 || event.a==0x58 || event.a==0x56)) {
                output({WorkbenchChannel::Key,0xa2,1,2});
                output(event);
                output({WorkbenchChannel::Key,event.a,0,2});
                output({WorkbenchChannel::Key,0xa2,0,0});
                return;
            }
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
    bool ctrlDown() const {return keys.contains(0x11)||keys.contains(0xa2)||keys.contains(0xa3);}
    void pressModifier(int code,int flags) {
        keys.insert(code,flags);
        output({WorkbenchChannel::Key,code,1,flags});
    }
    QMap<int,int> keys;
    quint32 buttons=0;
    std::function<void(const Input&)> output;
};
