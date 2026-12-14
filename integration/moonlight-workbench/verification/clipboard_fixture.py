"""Exercise the actual pinned Qt HTTPS clipboard client on disposable loopback TLS identities."""
import argparse
import http.server
import json
import os
from pathlib import Path
import socket
import struct
import re
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.parse


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("executable",type=Path)
    parser.add_argument("--openssl",required=True,type=Path)
    args=parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="JavaRemote-workbench-qa-clipboard-") as work:
        exercise(args,Path(work))


def exercise(args,work):
    (work/"portable.dat").touch()
    subprocess.run([str(args.openssl),"req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                    "-subj","/CN=disposable-loopback-fixture","-keyout",str(work/"server.key"),"-out",str(work/"server.crt")],
                   check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    env=os.environ.copy();env["JRC_WORKBENCH_VERIFY_DIR"]=str(work);env["JRC_WORKBENCH_VERIFY_CLIPBOARD"]="1"
    for key in ("JRC_WORKBENCH_VERIFY_WINDOWS","JRC_WORKBENCH_VERIFY_ENTRY","JRC_WORKBENCH_VERIFY_REAL_HELPER"):
        env.pop(key,None)
    text=("中文🚀\r\nplain text\t"*400000).encode("utf-16le")
    counts={"chunks":0,"push":0,"pull":0,"commit":0}
    def record(kind,value):return struct.pack("<BQ",kind,len(value))+value
    expected=(record(1,text+b"\0\0")+record(2,b"Version:1.0\r\nStartHTML:-1\r\nEndHTML:-1\r\n<b>Hi</b>\0")+
              record(3,b"{\\rtf1\\ansi {\\b Hi}}\0")+record(4,bytes.fromhex(
                  "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
                  "0000000d49444154789c63606466f90f0001190108783428650000000049454e44ae426082")))
    received=bytearray()
    state={}
    chunk=96*1024

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version="HTTP/1.1"

        def setup(self):
            super().setup();self.connection.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)

        def log_message(self,*_):
            pass

        def do_POST(self):
            assert self.connection.getpeercert() and self.path=="/jrc/clipboard/v2"
            length=int(self.headers["Content-Length"])
            assert 0<length<262144
            body=json.loads(self.rfile.read(length))
            assert body["scope"]=="12345" and re.fullmatch("[a-f0-9]{32}",body["id"])
            op=body["op"]
            counts[op]+=1
            offset=int(body["offset"])
            if op=="pull":
                assert counts["commit"]==1 and body["revision"] in ("42","43")
                # Fail the second chunk of a new download with a changed revision.
                revision="44" if body["revision"]=="43" and offset else body["revision"]
                self.respond({"ok":True,"revision":revision,"total":str(len(received)),
                              "offset":str(offset),"data":received[offset:offset+chunk].hex()})
                return
            assert body["revision"]=="41" and body["id"]==state.setdefault("id",body["id"])
            assert offset==len(received) and int(body["total"])==len(expected)
            if op=="push":
                assert counts["commit"]==0
                part=bytes.fromhex(body["data"])
                assert part==expected[offset:offset+chunk]
                received.extend(part)
                self.respond({"ok":True,"offset":str(len(received))})
            else:
                assert op=="commit" and received==expected and counts["commit"]==1
                self.respond({"ok":True,"revision":"42"})

        def do_GET(self):
            if not self.connection.getpeercert():
                self.send_error(403);return
            parsed=urllib.parse.urlsplit(self.path)
            if parsed.path=="/jrc/desktop":
                data={"protocol":1,"displays":[],"clipboardText":True}
            elif parsed.path=="/jrc/clipboard":
                offset=int(urllib.parse.parse_qs(parsed.query)["offset"][0]);counts["chunks"]+=1
                if counts["chunks"]%100==0:print(f"Received {counts['chunks']} synthetic TLS chunks",flush=True)
                data={"ok":True,"hasText":True,"revision":"42" if (work/"malformed").exists() and offset else "41",
                      "bytes":str(len(text)),"offset":str(offset),"encoding":"utf-16le","data":text[offset:offset+32768].hex()}
            else:
                self.send_error(404);return
            self.respond(data)

        def respond(self,data):
            encoded=json.dumps(data,separators=(",",":")).encode()
            self.send_response(200);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(encoded)));self.end_headers()
            self.wfile.write(encoded);self.wfile.flush()

    with (work/"stdout.log").open("w",encoding="utf-8") as output,(work/"stderr.log").open("w",encoding="utf-8") as errors:
        if os.name=="nt":
            from isolated_player import PrivatePlayer
            process=PrivatePlayer(args.executable.resolve(),work,env,output)
        else:
            process=subprocess.Popen([str(args.executable.resolve())],cwd=work,env=env,stdout=output,stderr=errors)
        try:
            deadline=time.monotonic()+45
            while not (work/"client.crt").exists():
                if process.poll() is not None or time.monotonic()>deadline:raise RuntimeError("native fixture did not initialize")
                time.sleep(.05)
            context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(str(work/"server.crt"),str(work/"server.key"))
            context.verify_mode=ssl.CERT_REQUIRED;context.load_verify_locations(str(work/"client.crt"))
            with http.server.ThreadingHTTPServer(("127.0.0.1",0),Handler) as server:
                server.daemon_threads=True;server.socket=context.wrap_socket(server.socket,server_side=True)
                thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
                # The native timer must never see a partially written endpoint.
                (work/"port.tmp").write_text(str(server.server_port),encoding="ascii")
                (work/"port.tmp").replace(work/"port.txt")
                try:status=process.wait(90)
                finally:server.shutdown();thread.join(timeout=5)
            output.flush();errors.flush()
            for log in ("stdout.log","stderr.log"):
                for line in (work/log).read_text(encoding="utf8",errors="replace").splitlines():
                    if ("Win32" in line or "v2 pinned" in line) and ("PASS" in line or "SKIP" in line): print(line)
            print(f"Native clipboard TLS fixture exit={status}; requests={counts}; mixed bytes={len(received)}")
            assert counts["commit"]==1 and counts["push"]==(len(expected)+chunk-1)//chunk
            assert counts["pull"]==counts["push"]+2 and received==expected
            if status or counts["chunks"]<418:raise RuntimeError("native TLS reconstruction or malformed-transfer check failed")
        finally:
            if process.poll() is None:process.terminate();process.wait(5)


if __name__=="__main__":
    main()
