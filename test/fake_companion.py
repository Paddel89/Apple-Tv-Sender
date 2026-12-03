"""Fake Apple TV Companion server (pyatv server auth) for testing RemoteClient."""
import socket, sys, threading
from pyatv.protocols.companion.server_auth import CompanionServerAuth
from pyatv.protocols.companion.connection import FrameType
from pyatv.support import opack, chacha20

class Conn(CompanionServerAuth):
    def __init__(self, s):
        super().__init__("Fake ATV", pin=1111)
        self.s = s; self.chacha = None
    def send_to_client(self, ft, data): self.send(ft.value, opack.pack(data))
    def enable_encryption(self, out_key, in_key):
        self.chacha = chacha20.Chacha20Cipher(out_key, in_key, nonce_length=12); print("ENCRYPTION ON", flush=True)
    def send(self, t, payload):
        ln = len(payload) + (16 if self.chacha and payload else 0)
        hdr = bytes([t]) + ln.to_bytes(3, "big")
        if self.chacha and payload: payload = self.chacha.encrypt(payload, aad=hdr)
        self.s.sendall(hdr + payload)
    def run(self):
        buf = b""
        while True:
            d = self.s.recv(65536)
            if not d: break
            buf += d
            while len(buf) >= 4:
                n = int.from_bytes(buf[1:4], "big")
                if len(buf) < 4 + n: break
                hdr, p, buf = buf[:4], buf[4:4+n], buf[4+n:]
                if self.chacha and p: p = self.chacha.decrypt(p, aad=hdr)
                ft = FrameType(hdr[0]); msg, _ = opack.unpack(p)
                if ft in (FrameType.PS_Start, FrameType.PS_Next, FrameType.PV_Start, FrameType.PV_Next):
                    print("AUTH", ft.name, flush=True); self.handle_auth_frame(ft, msg)
                else:
                    print("MSG", msg.get("_i"), msg.get("_c"), flush=True)
                    if msg.get("_t") == 2:
                        c = {}
                        if msg["_i"] == "_sessionStart": c = {"_sid": 1234}
                        if msg["_i"] == "FetchLaunchableApplicationsEvent": c = {"com.google.ios.youtube": "YouTube", "com.netflix.Netflix": "Netflix"}
                        self.send(8, opack.pack({"_t": 3, "_x": msg["_x"], "_c": c}))
        print("conn closed", flush=True)

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", int(sys.argv[1]))); srv.listen(5)
while True:
    s, _ = srv.accept(); threading.Thread(target=Conn(s).run, daemon=True).start()
