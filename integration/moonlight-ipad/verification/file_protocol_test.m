// Foundation-only, synthetic values. No document picker, credentials or I/O.
#import "../JavaRemoteFileProtocol.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
int main(void) {
    @autoreleasepool {
        NSString *token = NSUUID.UUID.UUIDString.lowercaseString;
        NSDictionary *peer = @{@"id":@"peer", @"name":@"workstation", @"address":@"test",
            @"certificate":@"mock", @"port":@1234, @"files":@YES, @"host":@YES};
        NSMutableDictionary *direct = [@{@"self":peer, @"fileInbox":token} mutableCopy];
        assert(!JRFileInbox(direct,peer));
        direct[@"tabletFiles"] = @YES;
        assert(!JRFileInbox(direct,peer));
        direct[@"tabletFiles"] = @1;
        assert([JRFileInbox(direct,peer) isEqual:token]);
        NSMutableDictionary *other = [peer mutableCopy];
        other[@"certificate"] = @"changed";
        assert(!JRFileInbox(direct,other));
        assert(JRFileCanRoute(token,token) && JRFileCanRoute(token,@"default"));
        assert(!JRFileCanRoute(@"default",token) && !JRFileCanRoute(@"unavailable",token));
        assert(JRFileCanRoute(@"unavailable",@"default") && !JRFileCanRoute(nil,@"default"));
        assert(!JRFileToken(@"folder") && !JRFileCanRoute(@"bad",@"default"));
        for (NSString *bad in @[@"", @"..", @"a/b", @"a\\b", @"a:b", @"a.", @"a ", @"a\nb",
                                @"NUL", @"CoM0.txt", @"lpt5", @"CONIN$", @"PRN .doc", @"aux"]) {
            assert(!JRFileSafeName(bad));
        }
        NSString *name = @"文稿 1.pdf";
        assert(JRFileSafeName(name));
        NSDictionary *base = @{@"id":@"job", @"attempt":@"attempt", @"sender":@"tablet", @"source":@"mock",
            @"target":@"peer", @"key":@"opaque", @"inbox":token, @"name":name, @"total":@3, @"modified":@0};
        JRFileFlow f = JRFileInitial(3, 0);
        NSDictionary *start = JRFileHeader(base, f, nil);
        assert([start[@"op"] isEqual:@"start"] && [start[@"inbox"] isEqual:token]);
        assert(!start[@"path"] && !start[@"modified"] && !JRFileBody(start,[NSData dataWithBytes:"abc" length:3]));
        assert(([start[@"count"] isEqual:@1] && [start[@"copy"] isEqual:@""] && [start[@"index"] isEqual:@0]));
        assert((!JRFileAccept(&f, @{@"status":@"ok", @"inbox":@"default", @"offset":@0, @"limit":@0}, token, 0, 0, 0)));
        assert((!JRFileAccept(&f, @{@"status":@"cancelled", @"inbox":token}, token, 0, 0, 0)));
        NSMutableDictionary *reply = [@{@"status":@"ok", @"offset":@0, @"limit":@0} mutableCopy];
        assert(!JRFileAccept(&f, reply, token, 0, 2, 2));
        reply[@"inbox"] = token;
        assert(JRFileAccept(&f, reply, token, 0, 2, 2));
        NSDictionary *begin = JRFileHeader(base, f, nil);
        assert([begin[@"path"] isEqual:name] && [begin[@"dir"] isEqual:@NO]);
        assert([begin[@"size"] isEqual:@3] && [begin[@"modified"] isEqual:@0]);
        reply[@"offset"] = @1;
        assert(!JRFileAccept(&f, reply, token, 0, 2, 2));
        reply[@"offset"] = @0;
        assert(JRFileAccept(&f, reply, token, 0, 2, 2));
        NSDictionary *chunk = JRFileHeader(base, f, nil);
        assert([chunk[@"offset"] isEqual:@0] && !chunk[@"name"] && !chunk[@"inbox"]);
        NSData *data = [NSData dataWithBytes:"\0\nx" length:3];
        NSData *body = JRFileBody(chunk, data);
        assert(body.length > 4 && !memcmp((const uint8_t *)body.bytes + body.length - 4, "\n\0\nx", 4));
        assert(JRFileAccept(&f, reply, token, 3, 2, 2));
        assert(!JRFileHeader(base, f, @"bad"));
        NSString *sha = [@"0" stringByPaddingToLength:64 withString:@"0" startingAtIndex:0];
        assert([JRFileHeader(base, f, sha)[@"sha"] isEqual:sha]);
        assert(JRFileAccept(&f, reply, token, 0, 2, 2));
        assert([JRFileHeader(base, f, nil)[@"index"] isEqual:@1]);
        assert(JRFileAccept(&f, reply, token, 0, 2, 2));
        assert(f.step == JRFileDone && !JRFileHeader(base, f, nil));
        NSDictionary *cancel = JRFileCancelHeader(base);
        assert(cancel.count == 6 && !cancel[@"name"] && !cancel[@"inbox"] && !cancel[@"key"]);
        assert(!JRFileReceiveName(@".hidden") && !JRFileReceiveName((id)@12));
        assert(!JRFileReceiveName([@"例" stringByPaddingToLength:90 withString:@"子" startingAtIndex:0]));
        NSDictionary *identity = @{@"sender":@"tablet", @"source":@"mock", @"target":@"peer", @"name":@"secret"};
        NSMutableDictionary *job = [@{@"status":@"ok", @"id":NSUUID.UUID.UUIDString.lowercaseString,
            @"attempt":NSUUID.UUID.UUIDString.lowercaseString, @"name":name, @"total":@5,
            @"inbox":token, @"limit":@3072} mutableCopy];
        JRFilePullFlow flow;
        assert(JRFilePending(job,token,&flow,0));
        assert(!JRFilePending(job,@"default",&flow,0) && !JRFilePending(job,@"unavailable",&flow,0));
        job[@"inbox"] = @"default";
        assert(JRFilePending(job,token,&flow,0));
        job[@"dir"] = @YES;
        assert(!JRFilePending(job,token,&flow,0));
        [job removeObjectForKey:@"dir"];
        job[@"path"] = @"parent";
        assert(!JRFilePending(job,token,&flow,0));
        [job removeObjectForKey:@"path"];
        job[@"name"] = @"../escape";
        assert(!JRFilePending(job,token,&flow,0));
        job[@"name"] = name;
        job[@"total"] = @YES;
        assert(!JRFilePending(job,token,&flow,0));
        job[@"total"] = @5;
        assert(JRFilePending(job,token,&flow,0));
        NSDictionary *pending = JRFilePullRequest(identity,@"pending",nil,0,nil);
        NSDictionary *pull = JRFilePullRequest(identity,@"pull",job,3,nil);
        NSDictionary *received = JRFilePullRequest(identity,@"received",job,5,sha);
        NSDictionary *stop = JRFilePullRequest(identity,@"cancel",job,0,nil);
        assert(pending.count == 4 && !pending[@"id"] && !pending[@"name"]);
        assert(pull.count == 7 && [pull[@"offset"] isEqual:@3] && [pull[@"id"] isEqual:job[@"id"]]);
        assert(received.count == 7 && [received[@"sha"] isEqual:sha] && !received[@"offset"]);
        assert(stop.count == 6 && [stop[@"attempt"] isEqual:job[@"attempt"]]);
        assert(!JRFilePullRequest(identity,@"received",job,0,@"bad"));
        assert(!JRFilePullRequest(identity,@"pull",nil,0,nil));
        NSMutableDictionary *packet = [@{@"status":@"ok", @"offset":@0, @"limit":@0, @"eof":@NO,
                                           @"data":@"YWJj", @"sha":@""} mutableCopy];
        assert(JRFilePullChunk(packet,&flow,0,.1).length == 3);
        assert(!JRFilePullChunk(packet,&flow,2,2)); // replay
        packet[@"offset"] = @3;
        packet[@"data"] = @"ZA==";
        packet[@"eof"] = @YES;
        packet[@"sha"] = sha;
        assert(!JRFilePullChunk(packet,&flow,2,2)); // short final
        packet[@"data"] = @"%bad";
        assert(!JRFilePullChunk(packet,&flow,2,2));
        packet[@"data"] = @"ZGU=";
        packet[@"eof"] = @1;
        assert(!JRFilePullChunk(packet,&flow,2,2));
        packet[@"eof"] = @YES;
        packet[@"sha"] = @"bad";
        assert(!JRFilePullChunk(packet,&flow,2,2));
        packet[@"sha"] = sha;
        assert(JRFilePullChunk(packet,&flow,2,2).length == 2 && flow.eof && flow.offset == 5);
        job[@"total"] = @0;
        packet[@"offset"] = @0;
        packet[@"data"] = @"";
        assert(JRFilePending(job,token,&flow,0));
        assert(JRFilePullChunk(packet,&flow,0,0) && flow.eof);
        NSString *drive = [@"Q:" stringByAppendingString:@"\\"];
        NSString *folder = [drive stringByAppendingString:@"Sample"];
        NSString *document = [folder stringByAppendingString:@"\\note.txt"];
        assert(JRFileWindowsPath(drive) && JRFileWindowsPath(folder) && JRFileWindowsPath(document));
        assert(!JRFileWindowsPath(@"") && !JRFileWindowsPath(@"\\\\server\\item"));
        assert(!JRFileWindowsPath([folder stringByAppendingString:@"\\..\\note.txt"]));
        assert(!JRFileWindowsPath([document stringByAppendingString:@":data"]));
        NSMutableDictionary *page = [@{@"status":@"ok",@"path":@"",@"parent":@"",@"offset":@0,@"more":@NO,
            @"entries":@[@{@"directory":@YES,@"name":@"Q:",@"path":drive,@"size":@0}]} mutableCopy];
        assert(JRFileWindowsPage(page,@"",0) && !JRFileWindowsPage(page,@"",1));
        page[@"path"] = folder;
        page[@"parent"] = drive;
        NSDictionary *item = @{@"directory":@NO,@"name":@"note.txt",@"path":document,@"size":@10};
        page[@"entries"] = @[item];
        assert(JRFileWindowsPage(page,folder,0));
        page[@"entries"] = @[item,item];
        assert(!JRFileWindowsPage(page,folder,0));
        page[@"entries"] = @[@{@"directory":@NO,@"name":@"wrong.txt",@"path":document,@"size":@10}];
        assert(!JRFileWindowsPage(page,folder,0));
        page[@"entries"] = @[];
        page[@"more"] = @YES;
        assert(!JRFileWindowsPage(page,folder,0));
        assert(JRFileVirtualPath(@"/") && JRFileVirtualPath(@"/中文/note.txt"));
        for (NSString *bad in @[@"", @"./x", @"/..", @"/../x", @"/a//b", @"/tmp/", @"/a\\b",
                                @"/.hidden", @"/A.key", @"/Example.sqlite", @"/private-key", @"/secrets/file"]) {
            assert(!JRFileVirtualPath(bad));
        }
        job[@"destination"] = @"/Sample";
        assert(!JRFilePinnedDirectory(job,token,@"default"));
        job[@"share"] = token;
        assert(JRFilePinnedDirectory(job,token,@"default") && !JRFilePinnedDirectory(job,nil,@"default"));
        assert(!JRFilePinnedDirectory(job,token,token));
        job[@"destination"] = @"/../Sample";
        assert(!JRFilePinnedDirectory(job,token,@"default"));
        NSMutableDictionary *selected = [base mutableCopy];
        selected[@"destination"] = folder;
        f = JRFileInitial(3, 0);
        assert([JRFileHeader(selected,f,nil)[@"destination"] isEqual:folder]);
        assert(JRFileAdvance(&f,0,0,0,0,0) && !JRFileHeader(selected,f,nil)[@"destination"]);
        puts("PASS iPad framing, routes, exact fields, Base64, EOF, SHA, drive pages and share boundaries");
    }
}
