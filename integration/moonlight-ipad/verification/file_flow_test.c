#include "../JavaRemoteFileFlow.h"
#include <assert.h>
#include <stdio.h>

static void accept(JRFileFlow *f, unsigned rate) {
    assert(f->step == JRFileStart && !JRFileChunk(*f));
    assert(!JRFileAdvance(f, 1, 0, rate, f->next, f->next));
    assert(JRFileAdvance(f, 0, 0, rate, f->next, f->next));
    assert(f->step == JRFileBegin && !JRFileChunk(*f));
    assert(!JRFileAdvance(f, 0, 4, rate, f->next, f->next));
    assert(JRFileAdvance(f, 0, 0, rate, f->next, f->next));
}

static void finish(JRFileFlow *f) {
    assert(f->sent == f->total && f->step == JRFileFinish);
    assert(!JRFileChunk(*f));
    assert(JRFileAdvance(f, 0, 0, 0, f->next, f->next));
    assert(f->step == JRFilePublish);
    assert(JRFileAdvance(f, 0, 0, 0, f->next, f->next));
    assert(f->step == JRFileDone);
    assert(!JRFileAdvance(f, 0, 0, 0, f->next, f->next));
}

int main(void) {
    assert(!JRFileLimit(1) && !JRFileLimit(3071) && !JRFileLimit(1572865));
    JRFileFlow zero = JRFileInitial(0, 7);
    accept(&zero, 0);
    finish(&zero);
    JRFileFlow f = JRFileInitial(5ULL*1024*1024*1024 + 7, 1);
    accept(&f, 3072);
    assert(JRFileChunk(f) == 512);
    double start = f.next;
    assert(!JRFileAdvance(&f, 513, 0, 3072, start, start));
    assert(!JRFileAdvance(&f, 512, 0, 3071, start, start));
    assert(JRFileAdvance(&f, 512, 0, 3072, start, start + 0.12));
    assert(f.next == start + 0.5); // networking consumes part of the delay
    assert(!JRFileAdvance(&f, 512, 0, 0, start + 0.2, start + 0.21));
    start = f.next;
    assert(JRFileAdvance(&f, 512, 0, 1572864, start, start + 2));
    assert(f.next == start + 2 && JRFileChunk(f) == 49152);
    assert(JRFileAdvance(&f, 49152, 0, 0, f.next, f.next));
    assert(JRFileChunk(f) == 1048576);
    while (f.step == JRFileData) {
        unsigned n = JRFileChunk(f);
        assert(n && n <= 1048576 && JRFileAdvance(&f, n, 0, 0, f.next, f.next));
    }
    finish(&f);
    JRFilePullFlow empty = {0};
    assert(!JRFilePulled(&empty, 1, 0, true, 0, 2, 2));
    assert(!JRFilePulled(&empty, 0, 0, false, 0, 2, 2));
    assert(JRFilePulled(&empty, 0, 0, true, 0, 2, 2));
    assert(!JRFilePulled(&empty, 0, 0, true, 0, 2, 2));
    JRFilePullFlow pull = {f.total, 0, 3072, 0, false};
    assert(!JRFilePulled(&pull, JRFilePullMaximum + 1, 0, false, 0, 2, 2));
    assert(!JRFilePulled(&pull, 0, 0, false, 0, 2, 2));
    assert(!JRFilePulled(&pull, 1, 0, true, 0, 2, 2));
    assert(!JRFilePulled(&pull, 1, 1, false, 0, 2, 2));
    assert(!JRFilePulled(&pull, 1, 0, false, 3071, 2, 2));
    assert(JRFilePulled(&pull, 384, 0, false, 0, 2, 2.1));
    assert(pull.next == 2.5 && pull.offset == 384);
    assert(!JRFilePulled(&pull, 1, 384, false, 0, 2.3, 2.5));
    assert(!JRFilePulled(&pull, 1, 383, false, 0, 2.5, 2.5));
    while (pull.total - pull.offset > JRFilePullMaximum)
        assert(JRFilePulled(&pull, JRFilePullMaximum, pull.offset, false, 0, pull.next, pull.next + .02));
    assert(!JRFilePulled(&pull, pull.total - pull.offset + 1, pull.offset, true, 0, pull.next, pull.next));
    assert(JRFilePulled(&pull, pull.total - pull.offset, pull.offset, true, 0, pull.next, pull.next));
    assert(pull.eof && pull.offset == f.total);
    puts("PASS iPad bidirectional foreground transfer, exact offsets, 5 GiB counters and pacing");
}
