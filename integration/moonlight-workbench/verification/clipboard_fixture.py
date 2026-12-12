"""Exercise the actual pinned Qt HTTPS clipboard client on disposable loopback TLS identities."""
import argparse
import http.server
import json
import os
from pathlib import Path
import socket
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
    work=Path(tempfile.mkdtemp(prefix="JavaRemote-workbench-qa-clipboard-"))
    (work/"portable.dat").touch()
    subprocess.run([str(args.openssl),"req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                    "-subj","/CN=disposable-loopback-fixture","-keyout",str(work/"server.key"),"-out",str(work/"server.crt")],
                   check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    env=os.environ.copy();env["JRC_WORKBENCH_VERIFY_DIR"]=str(work);env["JRC_WORKBENCH_VERIFY_CLIPBOARD"]="1"
    for key in ("JRC_WORKBENCH_VERIFY_WINDOWS","JRC_WORKBENCH_VERIFY_ENTRY","JRC_WORKBENCH_VERIFY_REAL_HELPER"):
        env.pop(key,None)
    text=("中文🚀\r\nplain text\t"*400000).encode("utf-16le")
    counts={"chunks":0}

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version="HTTP/1.1"

        def setup(self):
            super().setup();self.connection.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)

        def log_message(self,*_):
            pass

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
            encoded=json.dumps(data,separators=(",",":")).encode()
            self.send_response(200);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(encoded)));self.end_headers()
            self.wfile.write(encoded);self.wfile.flush()

    with (work/"stdout.log").open("w",encoding="utf-8") as output,(work/"stderr.log").open("w",encoding="utf-8") as errors:
        process=subprocess.Popen([str(args.executable.resolve())],cwd=work,env=env,stdout=output,stderr=errors,
                                 creationflags=getattr(subprocess,"CREATE_NO_WINDOW",0))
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
                (work/"port.txt").write_text(str(server.server_port),encoding="ascii")
                try:status=process.wait(timeout=90)
                finally:server.shutdown();thread.join(timeout=5)
            output.flush();errors.flush()
            for log in ("stdout.log","stderr.log"):
                for line in (work/log).read_text(encoding="utf8",errors="replace").splitlines():
                    if "Win32" in line and ("PASS" in line or "SKIP" in line): print(line)
            print(f"Native clipboard TLS fixture exit={status}; chunks={counts['chunks']}; evidence={work}")
            if status or counts["chunks"]<418:raise RuntimeError("native TLS reconstruction or malformed-transfer check failed")
        finally:
            if process.poll() is None:process.kill();process.wait(timeout=5)


if __name__=="__main__":
    main()
