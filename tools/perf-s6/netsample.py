"""프로세스 하나의 TCP 연결 원격 주소를 /proc에서 읽어 한 줄로 찍는다(ss 없이). 사용: netsample.py <pid>
소켓 inode(/proc/<pid>/fd)와 /proc/<pid>/net/tcp·tcp6의 연결(ESTABLISHED·SYN_SENT)을 맞춘다. 외부 호출 0의 근거 기록용."""
import os, socket, struct, sys

pid = sys.argv[1]
inodes = set()
for fd in os.listdir(f"/proc/{pid}/fd"):
    try:
        target = os.readlink(f"/proc/{pid}/fd/{fd}")
    except OSError:
        continue
    if target.startswith("socket:["):
        inodes.add(target[8:-1])

def addr(hex_addr, v6):
    ip, port = hex_addr.split(":")
    raw = bytes.fromhex(ip)
    if v6:
        raw = b"".join(struct.pack("<I", struct.unpack(">I", raw[i:i + 4])[0]) for i in range(0, 16, 4))
        text = socket.inet_ntop(socket.AF_INET6, raw)
        if text.startswith("::ffff:"):
            text = text[7:]
    else:
        text = socket.inet_ntoa(struct.pack("<I", int(ip, 16)))
    return f"{text}:{int(port, 16)}"

seen = set()
for name, v6 in (("tcp", False), ("tcp6", True)):
    if not os.path.exists(f"/proc/{pid}/net/{name}"):
        continue
    with open(f"/proc/{pid}/net/{name}") as f:
        next(f)
        for line in f:
            parts = line.split()
            state, inode = parts[3], parts[9]
            if inode in inodes and state in ("01", "02"):  # ESTABLISHED, SYN_SENT
                seen.add(f"{addr(parts[1], v6)}>{addr(parts[2], v6)}")
print(" ".join(sorted(seen)))
