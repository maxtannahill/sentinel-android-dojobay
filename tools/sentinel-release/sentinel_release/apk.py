"""Read the package name, versionCode and signing certificate from an APK.

This reads the binary AndroidManifest.xml and the APK Signing Block (v3,
falling back to v2). It does not check the APK's signatures
cryptographically; apksigner does that, and verify runs it when it's on
PATH.
"""

import hashlib
import struct
import zipfile

from . import errors
from .errors import ReleaseError

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A
V3_BLOCK_ID = 0xF05368C0

RES_STRING_POOL = 0x0001
RES_XML = 0x0003
RES_XML_START_ELEMENT = 0x0102
RES_XML_RESOURCE_MAP = 0x0180
ATTR_VERSION_CODE = 0x0101021B
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11
UTF8_FLAG = 0x100


class ApkInfo:
    def __init__(self, package, version_code, cert_sha256, scheme, v2_cert_sha256=None):
        self.package = package
        self.version_code = version_code
        self.cert_sha256 = cert_sha256
        self.scheme = scheme
        self.v2_cert_sha256 = v2_cert_sha256


def _fail(msg):
    raise ReleaseError(errors.APK_FORMAT, msg)


def _string_pool(buf, off):
    _, header_size, size = struct.unpack_from("<HHI", buf, off)
    count, _styles, flags, strings_start, _ = struct.unpack_from("<IIIII", buf, off + 8)
    offsets = struct.unpack_from("<%dI" % count, buf, off + header_size)
    base = off + strings_start
    utf8 = bool(flags & UTF8_FLAG)
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            n = buf[p]
            p += 2 if n & 0x80 else 1
            n = buf[p]
            if n & 0x80:
                n = ((n & 0x7F) << 8) | buf[p + 1]
                p += 2
            else:
                p += 1
            out.append(buf[p:p + n].decode("utf-8"))
        else:
            (n,) = struct.unpack_from("<H", buf, p)
            p += 2
            if n & 0x8000:
                (low,) = struct.unpack_from("<H", buf, p)
                n = ((n & 0x7FFF) << 16) | low
                p += 2
            out.append(buf[p:p + 2 * n].decode("utf-16-le"))
    return out


def parse_manifest(buf):
    """Return (package, versionCode) from a binary AndroidManifest.xml."""
    try:
        kind, header_size, total = struct.unpack_from("<HHI", buf, 0)
        if kind != RES_XML:
            _fail("AndroidManifest.xml isn't binary XML")
        strings, res_ids = [], []
        off = header_size
        while off < min(total, len(buf)):
            ctype, chead, csize = struct.unpack_from("<HHI", buf, off)
            if csize < 8:
                _fail("bad chunk size in AndroidManifest.xml")
            if ctype == RES_STRING_POOL:
                strings = _string_pool(buf, off)
            elif ctype == RES_XML_RESOURCE_MAP:
                res_ids = list(struct.unpack_from("<%dI" % ((csize - chead) // 4), buf, off + chead))
            elif ctype == RES_XML_START_ELEMENT:
                ext = off + chead
                _ns, name, attr_start, attr_size, attr_count = struct.unpack_from("<iiHHH", buf, ext)
                if strings[name] == "manifest":
                    package = version_code = None
                    for i in range(attr_count):
                        a = ext + attr_start + i * attr_size
                        ans, aname, raw, _vsize, _res0, dtype, data = struct.unpack_from("<iiiHBBI", buf, a)
                        res_id = res_ids[aname] if 0 <= aname < len(res_ids) else None
                        label = strings[aname] if 0 <= aname < len(strings) else ""
                        if label == "package" and ans == -1:
                            package = strings[raw] if raw >= 0 else (strings[data] if dtype == TYPE_STRING else None)
                        elif res_id == ATTR_VERSION_CODE or (label == "versionCode" and ans != -1):
                            if dtype not in (TYPE_INT_DEC, TYPE_INT_HEX):
                                _fail("versionCode isn't an integer")
                            version_code = data
                    if package is None or version_code is None:
                        _fail("manifest has no package or versionCode")
                    return package, version_code
            off += csize
    except (struct.error, IndexError, UnicodeDecodeError):
        _fail("malformed AndroidManifest.xml")
    _fail("no <manifest> element")


def _lp(buf, off):
    """Length-prefixed (uint32) slice: returns (bytes, next offset)."""
    (n,) = struct.unpack_from("<I", buf, off)
    end = off + 4 + n
    if end > len(buf):
        raise struct.error("length prefix runs past the end")
    return buf[off + 4:end], end


def _seq(buf):
    items, off = [], 0
    while off < len(buf):
        item, off = _lp(buf, off)
        items.append(item)
    return items


def signing_block(data):
    """Return {block id: value} from the APK Signing Block."""
    eocd = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
    if eocd < 0:
        _fail("not a zip file")
    (cd_offset,) = struct.unpack_from("<I", data, eocd + 16)
    if cd_offset < 32 or data[cd_offset - 16:cd_offset] != APK_SIG_BLOCK_MAGIC:
        _fail("no APK Signing Block (v2/v3 signature required)")
    (size,) = struct.unpack_from("<Q", data, cd_offset - 24)
    start = cd_offset - size - 8
    if start < 0 or struct.unpack_from("<Q", data, start)[0] != size:
        _fail("corrupt APK Signing Block")
    pairs, off, end = {}, start + 8, cd_offset - 24
    while off < end:
        (plen,) = struct.unpack_from("<Q", data, off)
        (pid,) = struct.unpack_from("<I", data, off + 8)
        pairs[pid] = data[off + 12:off + 8 + plen]
        off += 8 + plen
    return pairs


def _first_cert(block):
    signers = _seq(_lp(block, 0)[0])
    if len(signers) != 1:
        _fail("APK must have exactly one signer, has %d" % len(signers))
    signed_data, _ = _lp(signers[0], 0)
    _digests, off = _lp(signed_data, 0)
    certs = _seq(_lp(signed_data, off)[0])
    if not certs:
        _fail("APK signer has no certificate")
    return hashlib.sha256(certs[0]).hexdigest()


def read_apk(path):
    with open(path, "rb") as f:
        data = f.read()
    try:
        pairs = signing_block(data)
        v3 = _first_cert(pairs[V3_BLOCK_ID]) if V3_BLOCK_ID in pairs else None
        v2 = _first_cert(pairs[V2_BLOCK_ID]) if V2_BLOCK_ID in pairs else None
    except struct.error:
        _fail("corrupt APK Signing Block")
    if v3 is None and v2 is None:
        _fail("APK has no v2 or v3 signature")
    try:
        with zipfile.ZipFile(path) as z:
            manifest = z.read("AndroidManifest.xml")
    except (zipfile.BadZipFile, KeyError):
        _fail("APK has no AndroidManifest.xml")
    package, version_code = parse_manifest(manifest)
    return ApkInfo(package, version_code, v3 or v2, "v3" if v3 else "v2", v2)
