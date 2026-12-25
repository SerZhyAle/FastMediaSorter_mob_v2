"""Read the identity an Android App Bundle carries: package, versionCode, versionName and minSdk.

The publisher checks a pair of phone bundles before it opens an edit, and the only trustworthy source is the
bundle itself: a build metadata file describes the last build, not the file about to be uploaded. The bundle
stores its manifest as an aapt2 XmlNode protobuf message, and the four attributes are plain strings in it, so
a field walk reads them without bundletool, aapt2 or a generated protobuf class.
"""
import zipfile

MANIFEST_ENTRY = 'base/manifest/AndroidManifest.xml'

# Field numbers of aapt2's Resources.proto.
NODE_ELEMENT = 1
ELEMENT_NAME, ELEMENT_ATTRIBUTE, ELEMENT_CHILD = 3, 4, 5
ATTRIBUTE_NAME, ATTRIBUTE_VALUE = 2, 3


def _fields(message):
    """Yield (field number, value) for one message; length-delimited values stay bytes."""
    position = 0

    def varint():
        nonlocal position
        value = shift = 0
        while True:
            byte = message[position]
            position += 1
            value |= (byte & 0x7F) << shift
            if not byte & 0x80:
                return value
            shift += 7

    while position < len(message):
        tag = varint()
        number, wire = tag >> 3, tag & 7
        if wire == 0:
            yield number, varint()
        elif wire in (1, 5):
            size = 8 if wire == 1 else 4
            yield number, message[position:position + size]
            position += size
        elif wire == 2:
            size = varint()
            if position + size > len(message):
                raise ValueError('truncated field')
            yield number, message[position:position + size]
            position += size
        else:
            raise ValueError(f'unsupported wire type {wire}')


def _element(node):
    """The name, attributes and child nodes of an XmlNode, or None for a text node."""
    element = dict(_fields(node)).get(NODE_ELEMENT)
    if element is None:
        return None
    name, attributes, children = '', {}, []
    for number, value in _fields(element):
        if number == ELEMENT_NAME:
            name = value.decode('utf-8')
        elif number == ELEMENT_ATTRIBUTE:
            fields = dict(_fields(value))
            attributes[fields.get(ATTRIBUTE_NAME, b'').decode('utf-8')] = fields.get(ATTRIBUTE_VALUE, b'').decode('utf-8')
        elif number == ELEMENT_CHILD:
            children.append(value)
    return name, attributes, children


def read_bundle_identity(path):
    """Return package, versionCode, versionName and minSdk of the bundle, or raise ValueError naming the file."""
    try:
        with zipfile.ZipFile(path) as bundle:
            manifest = _element(bundle.read(MANIFEST_ENTRY))
        name, attributes, children = manifest
        if name != 'manifest':
            raise ValueError(f'root element is {name!r}')
        uses_sdk = next(child[1] for child in map(_element, children) if child and child[0] == 'uses-sdk')
        return {
            'package': attributes['package'],
            'versionCode': int(attributes['versionCode']),
            'versionName': attributes['versionName'],
            'minSdk': int(uses_sdk['minSdkVersion']),
        }
    except (OSError, zipfile.BadZipFile, KeyError, ValueError, TypeError, IndexError, StopIteration,
            UnicodeDecodeError) as exc:
        raise ValueError(f'Cannot read the package, version and minSdk of {path}: {exc!r}') from exc
