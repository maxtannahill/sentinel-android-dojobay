"""verify --remote: fetch from the onion mirror over Tor and compare bytes.

Only http://<56-char v3 onion>/ URLs are accepted, and only through a
SOCKS5 proxy on a loopback address with remote name resolution, so the
tool never resolves or contacts a clearnet host.
"""

import ipaddress
import re
import socket
import urllib.parse

from . import errors
from .errors import ReleaseError

ONION_HOST = re.compile(r"[a-z2-7]{56}\.onion")
USER_AGENT = "Mozilla/5.0"
TIMEOUT = 120


def parse_onion_url(url):
    parts = urllib.parse.urlsplit(url)
    host = (parts.hostname or "").lower()
    if parts.scheme != "http" or not ONION_HOST.fullmatch(host) or parts.username or parts.password or parts.query or parts.fragment:
        raise ReleaseError(errors.REMOTE, "refusing %r: only http://<v3 onion address>/ is allowed" % url)
    port = parts.port or 80
    path = parts.path.rstrip("/")
    return host, port, path


def parse_socks(value):
    host, _, port = value.rpartition(":")
    try:
        if not ipaddress.ip_address(host.strip("[]")).is_loopback:
            raise ValueError
        return host.strip("[]"), int(port)
    except ValueError:
        raise ReleaseError(errors.REMOTE, "the Tor SOCKS proxy must be a loopback host:port")


def _recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ReleaseError(errors.REMOTE, "SOCKS proxy closed the connection")
        buf += chunk
    return buf


def socks5_connect(proxy, host, port):
    sock = socket.create_connection(proxy, timeout=TIMEOUT)
    try:
        sock.sendall(b"\x05\x01\x00")
        if _recv_exact(sock, 2) != b"\x05\x00":
            raise ReleaseError(errors.REMOTE, "SOCKS proxy refused no-auth")
        name = host.encode("ascii")
        sock.sendall(b"\x05\x01\x00\x03" + bytes([len(name)]) + name + port.to_bytes(2, "big"))
        head = _recv_exact(sock, 4)
        if head[1] != 0:
            raise ReleaseError(errors.REMOTE, "Tor couldn't connect to %s (SOCKS reply %d)" % (host, head[1]))
        atyp = head[3]
        if atyp == 1:
            _recv_exact(sock, 6)
        elif atyp == 4:
            _recv_exact(sock, 18)
        elif atyp == 3:
            _recv_exact(sock, _recv_exact(sock, 1)[0] + 2)
        else:
            raise ReleaseError(errors.REMOTE, "bad SOCKS reply")
        return sock
    except BaseException:
        sock.close()
        raise


def fetch(proxy, host, port, path, cap):
    """GET path; returns bytes, or None on 404. Anything but 200/404 fails."""
    sock = socks5_connect(proxy, host, port)
    try:
        req = "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: %s\r\nAccept: */*\r\nConnection: close\r\n\r\n" % (path, host, USER_AGENT)
        sock.sendall(req.encode("ascii"))
        data = b""
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            data += chunk
            if len(data) > cap + 16384:
                raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
    finally:
        sock.close()
    head, sep, body = data.partition(b"\r\n\r\n")
    if not sep:
        raise ReleaseError(errors.REMOTE, "malformed HTTP response for %s" % path)
    lines = head.decode("latin-1").split("\r\n")
    status = lines[0].split(" ")
    if len(status) < 2 or not status[0].startswith("HTTP/1."):
        raise ReleaseError(errors.REMOTE, "malformed HTTP status for %s" % path)
    headers = {}
    for line in lines[1:]:
        k, _, v = line.partition(":")
        headers[k.strip().lower()] = v.strip()
    if status[1] == "404":
        return None
    if status[1] != "200":
        raise ReleaseError(errors.REMOTE, "%s returned HTTP %s (redirects are not followed)" % (path, status[1]))
    if headers.get("transfer-encoding", "").lower() == "chunked":
        body = _dechunk(body)
    elif "content-length" in headers and int(headers["content-length"]) != len(body):
        raise ReleaseError(errors.REMOTE, "%s was cut short" % path)
    if len(body) > cap:
        raise ReleaseError(errors.REMOTE, "%s is over its size cap" % path)
    return body


def _dechunk(body):
    out = b""
    while True:
        size_line, _, body = body.partition(b"\r\n")
        size = int(size_line.split(b";")[0], 16)
        if size == 0:
            return out
        out += body[:size]
        body = body[size + 2:]


def compare(base_url, proxy, local_files, tag, notice_files, caps):
    """Compare every local release file with the onion copy.

    local_files: name -> bytes (None for a pinned signature file that
    doesn't exist locally, which must also be absent remotely).
    Returns a list of (remote path, status) pairs.
    """
    host, port, root = parse_onion_url(base_url)
    results = []
    targets = [("%s/releases/%s/%s" % (root, tag, name), name) for name in sorted(local_files)]
    targets += [("%s/updates/stable/%s" % (root, name), name) for name in sorted(notice_files)]
    for remote_path, name in targets:
        local = local_files.get(name)
        remote = fetch(proxy, host, port, remote_path, caps.get(name, 64 * 1024))
        if local is None and remote is None:
            results.append((remote_path, "absent"))
        elif local is None or remote is None or remote != local:
            raise ReleaseError(errors.REMOTE_MISMATCH, "%s differs from the local signed file" % remote_path)
        else:
            results.append((remote_path, "match"))
    return results
