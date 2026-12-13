#pragma once
#include <stdbool.h>
#include <stdint.h>

// One foreground file. Every transition requires a signed acknowledgement.
// Never send speculative chunks, resume an older offset or reuse a job ID.
typedef enum {
    JRFileStart, JRFileBegin, JRFileData,
    JRFileFinish, JRFilePublish, JRFileDone
} JRFileStep;

typedef struct {
    JRFileStep step;
    uint64_t total, sent;
    unsigned limit;
    double next;
} JRFileFlow;

static inline JRFileFlow JRFileInitial(uint64_t total, double now) {
    return (JRFileFlow){JRFileStart, total, 0, 0, now};
}

static inline bool JRFileLimit(uint64_t value) {
    return !value || (value >= 3072 && value <= 1536u * 1024);
}

static inline unsigned JRFileChunk(JRFileFlow flow) {
    if (flow.step != JRFileData || flow.sent >= flow.total) return 0;
    unsigned n = flow.limit ? flow.limit / 32 : 1024 * 1024;
    if (n < 512) n = 512;
    return flow.total - flow.sent < n ? (unsigned)(flow.total - flow.sent) : n;
}

static inline bool JRFileAdvance(JRFileFlow *flow, uint64_t bytes, uint64_t offset,
                                 uint64_t limit, double sentAt, double now) {
    if (flow->step >= JRFileDone ||
        sentAt < flow->next || now < sentAt || !JRFileLimit(limit) ||
        bytes != JRFileChunk(*flow) || offset != 0) return false;
    if (flow->step == JRFileData && !bytes) return false;
    // Take the stricter budget at a transition. Subtract network time and
    // discard any excess idle credit to avoid a burst after a stall.
    unsigned cap = (unsigned)limit;
    if (flow->limit && (!cap || flow->limit < cap)) cap = flow->limit;
    double due = sentAt;
    if (cap) {
        double spacing = (bytes + 1024.0) / cap;
        due += spacing > 0.5 ? 0.5 : spacing;
    }
    flow->next = now > due ? now : due;
    flow->limit = (unsigned)limit;
    flow->sent += bytes;
    switch (flow->step) {
        case JRFileStart: flow->step = JRFileBegin; break;
        case JRFileBegin:
        case JRFileData: flow->step = flow->sent == flow->total ? JRFileFinish : JRFileData; break;
        case JRFileFinish: flow->step = JRFilePublish; break;
        case JRFilePublish: flow->step = JRFileDone; break;
        default: return false;
    }
    return true;
}

enum { JRFilePullMaximum = 42 * 1024 };

typedef struct {
    uint64_t total, offset;
    unsigned limit;
    double next;
    bool eof;
} JRFilePullFlow;

// Only an empty file can have a zero-byte final chunk. Never accept gaps,
// overlaps, arithmetic wraparound, a premature EOF or data after EOF.
static inline bool JRFilePulled(JRFilePullFlow *flow, uint64_t bytes, uint64_t offset, bool eof,
                                uint64_t limit, double sentAt, double now) {
    if (flow->eof || offset != flow->offset || offset > flow->total ||
        !JRFileLimit(flow->limit) || !JRFileLimit(limit) || sentAt < flow->next || now < sentAt ||
        bytes > JRFilePullMaximum || (!bytes && flow->total) || bytes > flow->total - offset ||
        eof != (bytes == flow->total - offset)) return false;
    unsigned cap = (unsigned)limit;
    if (flow->limit && (!cap || flow->limit < cap)) cap = flow->limit;
    // The response travels as Base64. Charge both the wire bytes and the
    // request overhead to the lower budget, less actual network time.
    double due = sentAt;
    if (cap) due += (((bytes + 2) / 3) * 4 + 1024.0) / cap;
    flow->next = now > due ? now : due;
    flow->limit = (unsigned)limit;
    flow->offset += bytes;
    flow->eof = eof;
    return true;
}
