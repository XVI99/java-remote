#pragma once

#include <QJsonObject>
#include <QString>

// On the GUI thread only. A new grant always starts with a baseline so an
// existing remote clipboard can never overwrite a local copy on sign-in.
class TextSyncPolicy {
public:
    enum class Action { Idle, Baseline, Download };
    void reset() { scope.clear(); revision.clear(); scoped = false; }
    void accept(const QString& value) { if (!value.isEmpty()) revision = value; }
    const QString& currentScope() const { return scope; }
    const QString& previous() const { return revision; }

    Action observe(const QJsonObject& report, bool control) {
        if (!control) { reset(); return Action::Idle; }
        if (!report.contains("sessionAccess")) {
            // Never fall back to an unscoped request after seeing a scoped host.
            if (scoped) { invalidate(); return Action::Idle; }
            return revision.isEmpty() ? Action::Baseline : Action::Download;
        }
        scoped = true;
        const auto grant = report.value("textScope").toString();
        const auto latest = report.value("clipboardRevision").toString();
        bool ok = false;
        const auto id = grant.toULongLong(&ok);
        if (!report.value("sessionAccess").toBool() || !ok || !id || grant != QString::number(id) ||
            latest != QString::number(latest.toUInt(&ok)) || !ok) {
            invalidate();
            return Action::Idle;
        }
        if (scope != grant || revision.isEmpty()) {
            scope = grant;
            revision = latest;
            return Action::Idle;
        }
        return revision == latest ? Action::Idle : Action::Download;
    }
private:
    void invalidate() { scope.clear(); revision.clear(); }
    QString scope, revision;
    bool scoped = false;
};

// A local revision is a clipboard value, not evidence that the peer has it.
// Only an explicit paste may retry a skipped revision or use a pre-session copy.
class PasteGuard {
public:
    enum class Action { Forward, Wait };
    void reset(quint32 baseline) {
        observed = baseline;
        remoteFirst = retry = requested = false;
    }
    void begin(quint32 baseline) { reset(baseline); retry = baseline != 0; }
    void skipped(quint32 value) { reset(value); retry = true; }
    bool changed(quint32 value) const { return value != observed; }
    void remoteCopy(quint32 value) { reset(value); remoteFirst = true; }
    bool preferRemote(quint32 value) const { return remoteFirst && !changed(value); }
    bool pending(quint32 value) const { return requested && target == value; }
    Action request(quint32 value) {
        if (!changed(value) && !retry) return Action::Forward;
        requested = true;
        target = value;
        return Action::Wait;
    }
    void cancel(quint32 value) { if (pending(value)) requested = false; }
    bool upload(quint32 value) const { return changed(value) || pending(value); }
private:
    quint32 observed = 0, target = 0;
    bool retry = false, remoteFirst = false, requested = false;
};
