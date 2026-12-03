"""Fake Apple TV for testing: uses pyatv's server-side HAP pairing (independent implementation)."""
import socket, threading, plistlib, sys
from pyatv.protocols.airplay.server_auth import BaseAirPlayServerAuth
from pyatv.auth.hap_session import HAPSession
from pyatv.auth.hap_srp import hkdf_expand
from pyatv.auth.hap_tlv8 import read_tlv

class Srv(BaseAirPlayServerAuth):
    def __init__(self): super().__init__("Fake", pin=1234); self.sess=None
    def enable_encryption(self, o, i): self.pending=(o,i)

def read_msg(recv):
    buf=b""
    while b"\r\n\r\n" not in buf:
        d=recv()
        if not d: return None, b""
        buf+=d
    head,rest=buf.split(b"\r\n\r\n",1)
    lines=head.decode().split("\r\n"); hdr={}
    for l in lines[1:]:
        k,v=l.split(":",1); hdr[k.strip().lower()]=v.strip()
    n=int(hdr.get("content-length","0"))
    while len(rest)<n:
        rest+=recv()
    return (lines[0],hdr,rest[:n]), rest[n:]

def handle(c):
    s=Srv(); sess=HAPSession(); pend=b""; dec=b""
    def recv():
        d=c.recv(65536)
        if not d: return d
        return sess.decrypt(d)
    leftover=b""
    def nxt():
        nonlocal leftover
        if leftover: d=leftover; leftover=b""; return d
        return recv()
    events=None; state={}
    while True:
        m,leftover=read_msg(nxt)
        if m is None: print("conn closed"); return
        first,h,body=m; method,uri,proto=first.split(" ")
        print("REQ",first, {k:v for k,v in h.items() if k in("x-apple-hkp","content-type","cseq")}, len(body)); sys.stdout.flush()
        rb=b""; ct="application/octet-stream"
        if uri=="/pair-pin-start": pass
        elif uri in("/pair-setup","/pair-verify"):
            t=read_tlv(body)
            seq=t[6][0]
            if uri=="/pair-setup": assert h.get("x-apple-hkp")=="3"; rb=getattr(s,f"_m{seq}_setup")(t,transient=False)
            else: rb=getattr(s,f"_m{seq}_verify")(t)
            if uri=="/pair-setup" and seq==3: print("M4:", read_tlv(rb).keys())
        elif method=="SETUP" and "streams" in plistlib.loads(body):
            print("SETUP streams:", plistlib.loads(body)); ct="application/x-apple-binary-plist"
            rb=plistlib.dumps({"streams":[{"streamID":4711,"type":130}]},fmt=plistlib.FMT_BINARY)
        elif uri=="/command":
            outer=plistlib.loads(body); inner=plistlib.loads(outer["params"]["data"])
            print("COMMAND", h.get("x-apple-streamid"), inner)
            def push(ev):
                es_=state.get("ev")
                if es_: es_[0].sendall(es_[1].encrypt(("POST /command RTSP/1.0\r\nCSeq: 9\r\nContent-Type: application/x-apple-binary-plist\r\n").encode()+ (lambda b: f"Content-Length: {len(b)}\r\n\r\n".encode()+b)(plistlib.dumps({"params":{"data":plistlib.dumps(ev,fmt=plistlib.FMT_BINARY)}},fmt=plistlib.FMT_BINARY))))
            if inner["type"]=="setRate": threading.Timer(0.3,push,args=({"type":"playbackState","name":"playing" if inner["rate"]>0 else "paused"},)).start()
            if inner["type"]=="playbackInfo": threading.Timer(0.2,push,args=({"kind":"response","messageID":inner["messageID"],"info":{"playbackState":"playing","position":{"value":5000,"timescale":1000,"flags":1,"epoch":0}}},)).start()
        elif method=="SETUP":
            print("SETUP body:", plistlib.loads(body)); ct="application/x-apple-binary-plist"
            es=socket.socket(); es.bind(("127.0.0.1",0)); es.listen(1)
            port=es.getsockname()[1]
            def ev():
                ec,_=es.accept(); hs=HAPSession(); state["ev"]=(ec,hs)
                hs.enable(hkdf_expand("Events-Salt","Events-Write-Encryption-Key",s.shared_key), hkdf_expand("Events-Salt","Events-Read-Encryption-Key",s.shared_key))
                ec.sendall(hs.encrypt(b"POST /command RTSP/1.0\r\nCSeq: 5\r\nContent-Length: 0\r\n\r\n"))
                while True:
                    d=ec.recv(4096)
                    if not d: break
                    print("EVENT reply:", hs.decrypt(d)); sys.stdout.flush()
            threading.Thread(target=ev,daemon=True).start()
            rb=plistlib.dumps({"eventPort":port,"timingPort":0},fmt=plistlib.FMT_BINARY)
        elif uri=="/play":
            print("PLAY body:", plistlib.loads(body))
        elif uri.startswith("/setProperty"):
            print("PROP", uri, plistlib.loads(body))
        elif uri=="/playback-info":
            rb=plistlib.dumps({"duration":10.0,"position":1.0},fmt=plistlib.FMT_BINARY)
        resp=f"{proto} 200 OK\r\nContent-Length: {len(rb)}\r\nContent-Type: {ct}\r\n"+(f"CSeq: {h['cseq']}\r\n" if 'cseq' in h else "")+"\r\n"
        c.sendall(sess.encrypt(resp.encode()+rb))
        if getattr(s,"pending",None):
            sess.enable(*s.pending); s.pending=None; print("encryption on")

srv=socket.socket(); srv.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1); srv.bind(("127.0.0.1",int(sys.argv[1]))); srv.listen(5)
print("listening"); sys.stdout.flush()
while True:
    c,_=srv.accept(); threading.Thread(target=handle,args=(c,),daemon=True).start()
