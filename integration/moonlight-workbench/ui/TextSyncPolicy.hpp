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
