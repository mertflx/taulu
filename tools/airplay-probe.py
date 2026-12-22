"""AirPlay mDNS yoklaması: ağdaki AirPlay alıcılarını (HomePod vb.) ve TXT 'flags' değerlerini listeler.
AirPlay 2'de flags içindeki 0x800 biti 'alıcıda oturum açık' (ses çalıyor) anlamına gelir.
Kullanım: python -I tools/airplay-probe.py   (bağımlılık yok)
"""
import socket, struct, time

def query(name, qtype):
    hdr = struct.pack('>HHHHHH', 0, 0, 1, 0, 0, 0)
    qn = b''.join(bytes([len(p)]) + p.encode() for p in name.split('.')) + b'\x00'
    return hdr + qn + struct.pack('>HH', qtype, 0x8001)  # QU: tek noktaya yanıt

def read_name(buf, off):
    labels, jumped, ret = [], False, off
    while True:
        l = buf[off]
        if l == 0:
            off += 1
            break
        if l & 0xC0 == 0xC0:
            p = ((l & 0x3F) << 8) | buf[off + 1]
            if not jumped:
                ret = off + 2
            jumped, off = True, p
            continue
        labels.append(buf[off + 1:off + 1 + l].decode('utf-8', 'replace'))
        off += 1 + l
    return '.'.join(labels), (ret if jumped else off)

def probe(seconds=3.0):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.bind(('', 0))
    s.settimeout(0.5)
    s.sendto(query('_airplay._tcp.local', 12), ('224.0.0.251', 5353))
    end, seen = time.time() + seconds, {}
    while time.time() < end:
        try:
            buf, addr = s.recvfrom(9000)
        except socket.timeout:
            continue
        qd, an, ns, ar = struct.unpack('>HHHH', buf[4:12])
        off = 12
        for _ in range(qd):
            _, off = read_name(buf, off)
            off += 4
        for _ in range(an + ns + ar):
            name, off = read_name(buf, off)
            t, _c, _ttl, l = struct.unpack('>HHIH', buf[off:off + 10])
            off += 10
            rd = buf[off:off + l]
            off += l
            if t == 16 and '_airplay._tcp' in name:
                kv, i = {}, 0
                while i < len(rd):
                    n = rd[i]
                    item = rd[i + 1:i + 1 + n].decode('utf-8', 'replace')
                    if '=' in item:
                        k, v = item.split('=', 1)
                        kv[k] = v
                    i += 1 + n
                seen[name] = (addr[0], kv)
    return seen

if __name__ == '__main__':
    for name, (ip, kv) in probe().items():
        flags = int(kv.get('flags', '0'), 16)
        active = bool(flags & 0x800)
        print(f"{ip:15} {name.split('._')[0]:20} model={kv.get('model','?'):18} flags={hex(flags):10} "
              f"oturum={'AÇIK (çalıyor)' if active else 'kapalı'} gid={kv.get('gid','-')[:8]}")
