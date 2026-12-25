"""A minimal bundle whose manifest carries the four attributes the publisher reads, for offline suites."""
import zipfile

from play_bundle import MANIFEST_ENTRY


def _field(number, payload):
    data = payload.encode('utf-8') if isinstance(payload, str) else payload
    size, length = len(data), bytearray()
    while True:
        length.append((size & 0x7F) | (0x80 if size > 0x7F else 0))
        size >>= 7
        if not size:
            return bytes([number << 3 | 2]) + bytes(length) + data


def _node(name, attributes, children=()):
    element = _field(3, name)
    for key, value in attributes.items():
        element += _field(4, _field(2, key) + _field(3, str(value)))
    for child in children:
        element += _field(5, child)
    return _field(1, element)


def write_bundle(path, version_code, version_name, min_sdk, package='com.sza.fastmediasorter'):
    uses_sdk = _node('uses-sdk', {'minSdkVersion': min_sdk})
    manifest = _node('manifest', {
        'package': package, 'versionCode': version_code, 'versionName': version_name,
    }, [uses_sdk])
    with zipfile.ZipFile(path, 'w') as bundle:
        bundle.writestr(MANIFEST_ENTRY, manifest)
    return path
