import ssl
import socket
import json
import time
import re
import sys
import os
import random
import hashlib
import base64
import zlib
from Crypto.Cipher import Blowfish

ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
ctx.check_hostname = False
ctx.verify_mode = ssl.CERT_NONE
ctx.set_ciphers('ALL:@SECLEVEL=0')

PRINTER_IP = "192.168.188.48"
PRINTER_PORT = 8043

def make_req(path, method="GET", body=None, timeout=4):
    s = socket.socket()
    s.settimeout(timeout)
    ss = ctx.wrap_socket(s)
    ss.connect((PRINTER_IP, PRINTER_PORT))
    
    headers = f"{method} {path} HTTP/1.1\r\nHost: {PRINTER_IP}:{PRINTER_PORT}\r\nConnection: close\r\n"
    if body is not None:
        body_bytes = body.encode('utf-8')
        headers += f"Content-Type: text/plain;charset=UTF-8\r\nContent-Length: {len(body_bytes)}\r\n"
    headers += "\r\n"
    
    ss.sendall(headers.encode('utf-8'))
    if body is not None:
        ss.sendall(body_bytes)
        
    res = b""
    while True:
        try:
            chunk = ss.recv(4096)
            if not chunk:
                break
            res += chunk
        except Exception:
            break
    ss.close()
    return res.decode('utf-8', errors='ignore')

def bf_encrypt(key_16, plaintext_str):
    data = plaintext_str.encode('utf-8')
    pad_len = (8 - len(data) % 8) % 8
    data += b'\x05' * pad_len
    iv = os.urandom(8)
    cipher = Blowfish.new(key_16, Blowfish.MODE_CBC, iv=iv)
    encrypted = cipher.encrypt(data)
    return base64.b64encode(iv + encrypted).decode('ascii')

def bf_decrypt(key_16, b64_str):
    raw = base64.b64decode(b64_str)
    iv = raw[:8]
    ciphertext = raw[8:]
    cipher = Blowfish.new(key_16, Blowfish.MODE_CBC, iv=iv)
    decrypted = cipher.decrypt(ciphertext)
    return decrypted.rstrip(b'\x05').decode('utf-8', errors='ignore')

# 1. Connect
t = int(time.time() * 1000)
hs = make_req(f"/socket.io/1/?t={t}")
sid = re.search(r'([0-9]{10,}):([0-9]+):([0-9]+):', hs).group(1)
print(f"Session established: {sid}", flush=True)

# 2. Get DH params
poll1 = make_req(f"/socket.io/1/xhr-polling/{sid}?t={t+1}")
packet_line = ""
for line in poll1.splitlines():
    if line.startswith("5:::"):
        packet_line = line
        break

if not packet_line:
    poll1 = make_req(f"/socket.io/1/xhr-polling/{sid}?t={t+2}")
    for line in poll1.splitlines():
        if line.startswith("5:::"):
            packet_line = line
            break

data_json = json.loads(packet_line[4:])
dh_info = data_json["args"][0][1]

p = int(dh_info["prime"], 16)
server_pub = int(dh_info["key"], 16)

# 3. DH Key calculation
b = random.getrandbits(64)
client_pub = pow(2, b, p)
shared_secret = pow(server_pub, b, p)

str_mod_num = f"{shared_secret:x}".lower().zfill(192)
secret_key = hashlib.md5(str_mod_num.encode('ascii')).digest()
client_pub_hex = f"{client_pub:x}".lower().zfill(192)

# 4. Send pubkey
test_data = bf_encrypt(secret_key, "hello")
pubkey_msg = {"name": "message", "args": [["pubkey", {"key": client_pub_hex, "testData": test_data}]]}
make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}", method="POST", body=f"5:::{json.dumps(pubkey_msg)}")

p_auth = make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}")
print("Auth:", [l for l in p_auth.splitlines() if l.startswith("5:::")][0], flush=True)

# 5. Open device
open_msg = {"name": "message", "args": [["open_device", "local_TSE", {"type": "type_storage", "crypto": True, "buffer": False}, 0]]}
make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}", method="POST", body=f"5:::{json.dumps(open_msg)}")

p_open = make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}")
open_line = [l for l in p_open.splitlines() if l.startswith("5:::")][0]
print("Open:", open_line, flush=True)

# 6. Send GetStorageInfo with retry loop for ERROR_DEVICE_BUSY
if '"OK"' in open_line:
    tse_req = {
        "storage": {"type": "TSE", "vendor": "TSE1"},
        "function": "GetStorageInfo",
        "input": {},
        "compress": {"required": True, "type": "zip_deflate"}
    }
    operate_data = {
        "type": "operate",
        "timeout": 10000,
        "requestdata": json.dumps(tse_req)
    }
    
    for attempt in range(1, 6):
        print(f"\n--- Query Attempt {attempt} ---", flush=True)
        enc_payload = bf_encrypt(secret_key, json.dumps(operate_data))
        dev_data_msg = {"name": "message", "args": [["device_data", str(attempt), "local_TSE", enc_payload, 0]]}
        make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}", method="POST", body=f"5:::{json.dumps(dev_data_msg)}")
        
        p_res = make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}", timeout=5)
        got_result = False
        for line in p_res.splitlines():
            if line.startswith("5:::"):
                resp_json = json.loads(line[4:])
                args = resp_json.get("args", [[]])[0]
                if len(args) >= 4 and isinstance(args[3], str):
                    try:
                        decrypted = bf_decrypt(secret_key, args[3])
                        tse_data = json.loads(decrypted)
                        print("TSE Response:", json.dumps(tse_data, indent=2), flush=True)
                        if tse_data.get("code") != "ERROR_DEVICE_BUSY":
                            got_result = True
                            if "resultdata" in tse_data and tse_data["resultdata"]:
                                raw_rd = tse_data["resultdata"]
                                try:
                                    raw_bytes = base64.b64decode(raw_rd)
                                    try:
                                        decomp = zlib.decompress(raw_bytes)
                                    except Exception:
                                        decomp = zlib.decompress(raw_bytes, -15)
                                    decoded = decomp.decode('utf-8', errors='ignore')
                                    print("\n================== DECODED RESULT ==================")
                                    try:
                                        print(json.dumps(json.loads(decoded), indent=2))
                                    except:
                                        print(decoded)
                                except Exception as err:
                                    print("\nResultData:", raw_rd, "err:", err)
                            break
                    except Exception as e:
                        print("Decrypt error:", e)
        if got_result:
            break
        time.sleep(1)

    # Clean close
    close_msg = {"name": "message", "args": [["close_device", "local_TSE", {}, 0]]}
    make_req(f"/socket.io/1/xhr-polling/{sid}?t={int(time.time()*1000)}", method="POST", body=f"5:::{json.dumps(close_msg)}")
