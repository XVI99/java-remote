#pragma once

#include <QSharedMemory>
#include <QUuid>
#include <atomic>
#include <new>

// Local, versioned state for one owned viewer process. No network endpoint or input data.
class WorkbenchChannel {
public:
    struct Input { quint32 type=0; qint32 a=0,b=0,c=0,d=0; };
    enum InputType { Key=1, Pointer=2, Button=3, Wheel=4, ReleaseInput=5, Paste=6 };
    enum Command { None = 0, Control = 1, Watch = 2, Restore = 4, Minimize = 8, Close = 16, PrivacyOn = 32, PrivacyOff = 64 };
    struct State {
        quint32 magic = 0x4a524331;
        quint32 command = None;
        quint32 phase = 0;
        quint32 control = 1;
        quint32 minimized = 0;
        quint32 rendered = 0;
        quint32 interrupted = 0;
        quint32 displaySwitched = 0;
    };

    bool create(bool control) {
        memory.setKey(QStringLiteral("JavaRemote-viewer-") + QUuid::createUuid().toString(QUuid::WithoutBraces));
        if (!memory.create(16384)) return false;
        State initial;
        initial.control = control;
        new (memory.data()) Memory{initial.magic, None, pack(initial), 0, -1, -1, 0, 0};
        return true;
    }
    bool attach() {
        const QString key = qEnvironmentVariable("JRC_WORKBENCH_SESSION_KEY");
        if (!key.startsWith(QStringLiteral("JavaRemote-viewer-")) || key.size() > 80) return false;
        memory.setKey(key);
        return memory.attach() && memory.size() == 16384 && data()->magic == State{}.magic;
    }
    QString key() const { return memory.key(); }
    void setNativeWindow(quint64 value) { if (memory.isAttached()) data()->window.store(value); }
    quint64 nativeWindow() { return memory.isAttached() ? data()->window.load() : 0; }
    void setFrameSpecification(quint64 value) { if(memory.isAttached())data()->frameSpecification.store(value,std::memory_order_release); }
    quint64 frameSpecification(){return memory.isAttached()?data()->frameSpecification.load(std::memory_order_acquire):0;}
    bool input(const Input& event){
        if(!memory.isAttached())return false;
        auto* state=data();
        const auto write=state->inputWrite.load(std::memory_order_relaxed);
        const auto next=(write+1)%512;
        if(next==state->inputRead.load(std::memory_order_acquire)){
            state->releaseInput.store(1,std::memory_order_release);
            return false;
        }
        state->inputs[write]=event;
        state->inputWrite.store(next,std::memory_order_release);
        return true;
    }
    bool takeInput(Input& event){
        if(!memory.isAttached())return false;
        auto* state=data();
        if(state->releaseInput.exchange(0)){
            state->inputRead.store(state->inputWrite.load(std::memory_order_acquire),std::memory_order_release);
            event={ReleaseInput};return true;
        }
        const auto read=state->inputRead.load(std::memory_order_relaxed);
        if(read==state->inputWrite.load(std::memory_order_acquire))return false;
        event=state->inputs[read];
        state->inputRead.store((read+1)%512,std::memory_order_release);
        return true;
    }
    void telemetry(int rtt, int jitter, quint32 packets, quint32 lost, quint32 recovered=0) {
        if (!memory.isAttached()) return;
        data()->rtt.store(rtt);
        data()->jitter.store(jitter);
        data()->packets.store(packets);
        data()->lost.store(lost);
        data()->recovered.store(recovered);
    }
    void rateTelemetry(bool enabled, int loss, int ratio, bool congested=false, int sentAdaptiveRatio=0) {
        if (!memory.isAttached()) return;
        data()->adaptive.store(enabled);
        data()->lossPercent.store(loss);
        data()->ratePermille.store(ratio);
        data()->congested.store(congested);
        data()->sentAdaptiveRate.store(sentAdaptiveRatio);
    }
    void setRateLimit(int kbps) {
        if (memory.isAttached()) data()->rateLimit.store(kbps);
    }
    void allowTextures(bool value) { if(memory.isAttached())data()->textures.store(value); }
    bool permitsTextures(){return memory.isAttached() && data()->textures.load();}
    void setFrameRate(int fps){ if(memory.isAttached())data()->streamFps.store(fps); }
    int frameRate(){ return memory.isAttached() ? data()->streamFps.load() : 0; }
    void setScreen(const QString& key, bool selectable) {
        if (!memory.isAttached()) return;
        data()->activeScreen.store(key.toULongLong());
        data()->selectable.store(selectable);
    }
    QString activeScreen() {
        const auto number = memory.isAttached() ? data()->activeScreen.load() : 0;
        return number ? QString::number(number) : QString();
    }
    bool canSelectScreen() { return memory.isAttached() && data()->selectable.load(); }
    int rateLimit() { return memory.isAttached() ? data()->rateLimit.load() : 0; }
    // Mode and target travel together independently of control, privacy and input.
    bool requestRate(int request) {
        if (!request || !memory.isAttached() || (data()->command.load() & Close)) return false;
        data()->pendingRate.store(request);
        return true;
    }
    int takeRate() { return memory.isAttached() ? data()->pendingRate.exchange(0) : 0; }
    bool adaptive() { return memory.isAttached() && data()->adaptive.load(); }
    int lossPercent() { return memory.isAttached() ? data()->lossPercent.load() : -1; }
    int ratePermille() { return memory.isAttached() ? data()->ratePermille.load() : 1000; }
    int sentAdaptiveRate() { return memory.isAttached() ? data()->sentAdaptiveRate.load() : 0; }
    int rtt() { return memory.isAttached() ? data()->rtt.load() : -1; }
    int jitter() { return memory.isAttached() ? data()->jitter.load() : -1; }
    quint32 packets() { return memory.isAttached() ? data()->packets.load() : 0; }
    quint32 lost() { return memory.isAttached() ? data()->lost.load() : 0; }
    quint32 recovered() { return memory.isAttached() ? data()->recovered.load() : 0; }
    bool congested() { return memory.isAttached() && data()->congested.load(); }
    void detach() { if (memory.isAttached()) memory.detach(); }
    State read() {
        State result;
        if (memory.isAttached()) {
            const quint32 flags = data()->status.load(std::memory_order_acquire);
            result.phase = flags & 3;
            result.control = !!(flags & 4);
            result.minimized = !!(flags & 8);
            result.rendered = !!(flags & 16);
            result.interrupted = !!(flags & 32);
            result.displaySwitched = !!(flags & 64);
        }
        return result;
    }
    bool send(Command command) {
        if (!memory.isAttached()) return false;
        auto& pending = data()->command;
        auto previous = pending.load();
        for (;;) {
            if (previous & Close) return false;
            const quint32 mask = (command == Control || command == Watch) ? Control | Watch :
                                 (command == Restore || command == Minimize) ? Restore | Minimize :
                                 (command == PrivacyOn || command == PrivacyOff) ? PrivacyOn | PrivacyOff : 0;
            const quint32 next = (previous & ~mask) | command;
            if (pending.compare_exchange_weak(previous, next)) return true;
        }
    }
    quint32 take() {
        return memory.isAttached() ? data()->command.exchange(None) : None;
    }
    void publish(bool control, bool minimized, bool rendered, bool interrupted, bool switched, quint32 phase) {
        if (!memory.isAttached()) return;
        State state;
        state.phase = phase;
        state.control = control;
        state.minimized = minimized;
        state.rendered = rendered;
        state.interrupted = interrupted;
        state.displaySwitched = switched;
        data()->status.store(pack(state),std::memory_order_release);
    }
private:
    static_assert(std::atomic<quint32>::is_always_lock_free, "Viewer IPC requires native 32-bit atomics");
    static_assert(std::atomic<quint64>::is_always_lock_free, "Viewer IPC requires native 64-bit atomics");
    struct Memory {
        quint32 magic;
        std::atomic<quint32> command;
        std::atomic<quint32> status;
        std::atomic<quint64> window;
        std::atomic<int> rtt, jitter;
        std::atomic<quint32> packets, lost;
        std::atomic<quint64> frameSpecification{0};
        std::atomic<quint32> inputRead{0},inputWrite{0},releaseInput{0};
        Input inputs[512]{};
        std::atomic<int> adaptive{0}, lossPercent{-1}, ratePermille{1000};
        std::atomic<int> rateLimit{0}, pendingRate{0};
        std::atomic<quint64> activeScreen{0};
        std::atomic<bool> selectable{false};
        std::atomic<int> streamFps{0};
        std::atomic<bool> textures{false}, congested{false};
        std::atomic<quint32> recovered{0};
        std::atomic<int> sentAdaptiveRate{0};
    };
    static_assert(sizeof(Memory)<=16384,"Control state exceeds its owned mapping");
    Memory* data() { return static_cast<Memory*>(memory.data()); }
    static quint32 pack(const State& state) {
        return (state.phase & 3) | (state.control ? 4 : 0) | (state.minimized ? 8 : 0) |
               (state.rendered ? 16 : 0) | (state.interrupted ? 32 : 0) | (state.displaySwitched ? 64 : 0);
    }
    QSharedMemory memory;
};
