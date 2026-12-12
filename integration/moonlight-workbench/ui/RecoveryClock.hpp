#pragma once
#include <QObject>
#include <QDeadlineTimer>
#include <QTimer>
#include <algorithm>

// A Qt Quick Timer can stop when all windows are in the tray. The event-loop
// timer below also serializes discovery probes and invalidates late responses.
class RecoveryClock : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool active READ active NOTIFY changed)
public:
    explicit RecoveryClock(QObject* parent=nullptr) : QObject(parent) {
        timer.setSingleShot(true);
        connect(&timer,&QTimer::timeout,this,&RecoveryClock::tick);
    }
    bool active() const { return enabled; }
    Q_INVOKABLE void cancel() {
        timer.stop();
        ++generation;
        pending = false;
        if (enabled) { enabled = false; emit changed(); }
    }
    // Keep the original budget when a freshly restarted stream immediately fails.
    Q_INVOKABLE void waitForHost(bool fresh) {
        if (fresh || !enabled) {
            attempts = misses = 0;
            deadline = QDeadlineTimer(10*60*1000);
            if (!enabled) { enabled = true; emit changed(); }
        }
        pending = false;
        ++generation;
        if (eligible()) schedule();
    }
    Q_INVOKABLE void networkAvailable() {
        if (enabled && !pending && timer.isActive() && timer.remainingTime()>150)
            timer.start(150);
    }
    Q_INVOKABLE bool accepts(int token) {
        return pending && token==generation && eligible();
    }
    Q_INVOKABLE void defer(int token) {
        if (!accepts(token)) return;
        pending = false;
        misses = std::min(misses+1,5);
        schedule();
    }
    Q_INVOKABLE bool claim(int token) {
        if (!accepts(token)) return false;
        pending = false;
        timer.stop();
        ++attempts;
        misses = 0;
        return true;
    }
#ifdef JRC_WORKBENCH_VERIFICATION
    void verificationExpire() { deadline=QDeadlineTimer(0); }
    void verificationTick() {
        if (!timer.isActive()) return;
        timer.stop();
        tick();
    }
    int verificationDelay() const { return timer.interval(); }
#endif
signals:
    void changed();
    void probe(int token);
    void expired();
private:
    void tick() {
        if (!eligible()) return;
        if (pending) {
            // The HTTPS probe normally times out after two seconds. A missing
            // callback (e.g. a suspended worker) must not strand the tray UI.
            defer(generation);
            return;
        }
        pending = true;
        // Start before emitting: a synchronous claim or defer owns the timer.
        timer.start(int(std::clamp<qint64>(deadline.remainingTime(),1,8000)));
        emit probe(++generation);
    }
    bool eligible() {
        if (!enabled) return false;
        if (deadline.hasExpired() || attempts>=6) {
            cancel();
            emit expired();
            return false;
        }
        return true;
    }
    void schedule() {
        // Short gaps recover quickly. Longer outages never poll in a tight loop.
        const auto shift=std::min(std::max(misses,attempts),5);
        const auto delay=std::min(10000,500<<shift);
        timer.start(int(std::clamp<qint64>(deadline.remainingTime(),1,delay)));
    }
    QTimer timer;
    QDeadlineTimer deadline;
    int generation=0, attempts=0, misses=0;
    bool pending=false, enabled=false;
};
