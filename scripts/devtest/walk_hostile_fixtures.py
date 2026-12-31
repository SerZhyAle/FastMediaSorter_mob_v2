#!/usr/bin/env python3
"""Generate the opt-in hostile fixture set of a device walk (scripts/devtest/walk.ps1 begin -Hostile).

Usage:
    python walk_hostile_fixtures.py --out <dir> [--ffmpeg <path>] [--only broken,video,images,docs,names]

Writes under <dir>:
    hostile/{broken,video,images,docs}/   files to push as they are
    device/names.sh, device/seed/         hostile file names, created on the device because the
                                          Windows host cannot hold several of them
    hostile.json                          manifest: every file (name, dir, bytes, md5) and every
                                          fixture that could not be produced, with the reason

A fixture that needs a missing tool is reported under "skipped" and does not fail the run.

Exit codes:
    0 - done (some fixtures may be listed as skipped).
    1 - bad invocation: unknown category or missing --out.
    2 - could not proceed: Pillow is not installed, or the output folder cannot be written.
"""

import argparse
import hashlib
import io
import json
import random
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "utils"))
from filedo_cli import delete_folder, which  # noqa: E402

try:
    from PIL import Image, ImageDraw, ImageFont, ImageOps
except ImportError:
    print("walk_hostile_fixtures: Pillow is not installed (python -m pip install pillow)", file=sys.stderr)
    sys.exit(2)

CATEGORIES = ("broken", "video", "images", "docs", "names")
HUGE_SIDE = 20000
PDF_PAGES = 3000
PDF_PASSWORD = b"walk"
PDF_PADDING = bytes.fromhex("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A")

# (seed id, name on the device). Two 255-byte names: one ASCII, one two-bytes-per-character.
HOSTILE_NAMES = (
    ("emoji", "emoji_\U0001F4F7\U0001F389.jpg"),
    ("long_ascii", "L" * 251 + ".jpg"),
    ("long_cyrillic", "я" * 125 + "x.jpg"),
    ("hash", "hash#tag.jpg"),
    ("percent", "percent%20and%name.jpg"),
    ("question", "question?mark.jpg"),
    ("leading_dot", ".leading_dot.jpg"),
    ("no_extension", "no_extension"),
    ("rtl", "rtl_שלום_مرحبا.jpg"),
    ("rtl_override", "rlo_‮gpj.exe.jpg"),
    ("case_upper", "CaseTwin.jpg"),
    ("case_lower", "casetwin.jpg"),
    ("quote", "quote's file.jpg"),
    ("spaces", "double  spaces .jpg"),
    ("punctuation", "amp&plus+semi;.jpg"),
)


class Corpus:
    def __init__(self, root: Path, ffmpeg):
        self.root = root
        self.ffmpeg = ffmpeg
        self.files = []
        self.skipped = []

    def make(self, folder: str, name: str, producer):
        """Run producer(path); record the file, or the reason it could not be made."""
        target = self.root / "hostile" / folder / name
        target.parent.mkdir(parents=True, exist_ok=True)
        try:
            producer(target)
        except Exception as error:  # one missing codec must not cost the rest of the corpus
            target.unlink(missing_ok=True)
            self.skipped.append({"name": name, "reason": f"{type(error).__name__}: {error}"[:300]})
            return
        self.record(f"hostile/{folder}", name, target.read_bytes())

    def record(self, folder: str, name: str, data: bytes):
        self.files.append({"name": name, "dir": folder, "bytes": len(data), "md5": hashlib.md5(data).hexdigest()})

    def run_ffmpeg(self, target: Path, *args):
        if not self.ffmpeg:
            raise RuntimeError("ffmpeg not found")
        result = subprocess.run(
            [self.ffmpeg, "-y", "-hide_banner", "-loglevel", "error", *args, str(target)],
            capture_output=True, text=True, errors="replace", timeout=600, check=False,
        )
        if result.returncode != 0:
            lines = result.stderr.strip().splitlines()
            raise RuntimeError(lines[-1] if lines else f"ffmpeg exit {result.returncode}")


def picture(width: int, height: int, label: str) -> Image.Image:
    """Same convention as the base fixture: red TL, green TR, blue BL, yellow BR, the name in the middle."""
    image = Image.new("RGB", (width, height), (70, 90, 120))
    draw = ImageDraw.Draw(image)
    mark = min(width, height) // 8
    draw.rectangle([0, 0, mark, mark], fill=(255, 0, 0))
    draw.rectangle([width - mark, 0, width, mark], fill=(0, 255, 0))
    draw.rectangle([0, height - mark, mark, height], fill=(0, 0, 255))
    draw.rectangle([width - mark, height - mark, width, height], fill=(255, 255, 0))
    font = ImageFont.load_default(size=max(14, min(width, height) // 10))
    draw.text((width // 2, height // 2), label, fill=(255, 255, 255), font=font, anchor="mm")
    return image


def jpeg_bytes(image: Image.Image, **options) -> bytes:
    buffer = io.BytesIO()
    image.save(buffer, "JPEG", **options)
    return buffer.getvalue()


# ---- video ------------------------------------------------------------------------------------------

def source(seconds=4, size="640x360", rate=30):
    return ("-f", "lavfi", "-i", f"testsrc2=duration={seconds}:size={size}:rate={rate}")


def tone(frequency=440, seconds=4):
    return ("-f", "lavfi", "-i", f"sine=frequency={frequency}:duration={seconds}")


H264 = ("-c:v", "libx264", "-preset", "ultrafast", "-b:v", "1500k", "-pix_fmt", "yuv420p")
AAC = ("-c:a", "aac", "-shortest")


def make_video(corpus: Corpus):
    run = corpus.run_ffmpeg
    work = corpus.root / "work"
    work.mkdir(parents=True, exist_ok=True)
    corpus.make("video", "hevc_10bit.mp4", lambda t: run(
        t, *source(), *tone(), "-c:v", "libx265", "-preset", "ultrafast", "-b:v", "1500k",
        "-pix_fmt", "yuv420p10le", "-tag:v", "hvc1", *AAC))
    corpus.make("video", "av1.mp4", lambda t: run(
        t, *source(), *tone(), "-c:v", "libsvtav1", "-preset", "12", "-b:v", "1500k", "-pix_fmt", "yuv420p", *AAC))
    corpus.make("video", "vp9_opus.webm", lambda t: run(
        t, *source(), *tone(), "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        "-b:v", "1500k", "-c:a", "libopus", "-shortest"))

    srt = work / "subs.srt"
    srt.write_text("1\n00:00:00,000 --> 00:00:02,000\nFirst subtitle line\n\n"
                   "2\n00:00:02,000 --> 00:00:04,000\nВторая строка\n",
                   encoding="utf-8")
    for name, codec in (("subs_srt.mkv", "srt"), ("subs_ass.mkv", "ass")):
        corpus.make("video", name, lambda t, codec=codec: run(
            t, *source(), *tone(), "-i", str(srt), "-map", "0:v", "-map", "1:a", "-map", "2:s",
            *H264, "-c:a", "aac", "-c:s", codec))

    corpus.make("video", "two_audio_tracks.mkv", lambda t: run(
        t, *source(), *tone(440), *tone(880), "-map", "0:v", "-map", "1:a", "-map", "2:a", *H264,
        "-c:a", "aac", "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=rus"))

    def rotated(target):
        upright = work / "upright.mp4"
        run(upright, *source(), *tone(), *H264, *AAC)
        run(target, "-display_rotation", "90", "-i", str(upright), "-c", "copy")

    corpus.make("video", "rotated_90.mp4", rotated)
    # 2 s at 30 fps, then the rest at 8 fps: a real variable frame rate, not a relabelled constant one.
    corpus.make("video", "variable_frame_rate.mp4", lambda t: run(
        t, *source(), "-vf", "setpts='if(lt(N,60),N/30,2+(N-60)/8)/TB'", "-fps_mode", "vfr", *H264))
    corpus.make("video", "audio_only.mp4", lambda t: run(
        t, "-f", "lavfi", "-i", "anoisesrc=duration=8:sample_rate=44100:amplitude=0.3", "-c:a", "aac", "-b:a", "192k"))
    corpus.make("video", "uhd_8k.mp4", lambda t: run(
        t, *source(seconds=1, size="7680x4320", rate=10), *H264))


# ---- broken -----------------------------------------------------------------------------------------

def cut_before_moov(data: bytes) -> bytes:
    offset = 0
    while offset + 8 <= len(data):
        size = struct.unpack(">I", data[offset:offset + 4])[0]
        if data[offset + 4:offset + 8] == b"moov":
            return data[:offset]
        if size == 1:
            size = struct.unpack(">Q", data[offset + 8:offset + 16])[0]
        if size < 8:
            break
        offset += size
    raise RuntimeError("no moov atom found in the source clip")


def make_broken(corpus: Corpus):
    work = corpus.root / "work"
    work.mkdir(parents=True, exist_ok=True)
    noise = Image.frombytes("RGB", (1200, 900), random.Random(5374).randbytes(1200 * 900 * 3))
    large_jpeg = jpeg_bytes(noise, quality=90)

    for name in ("zero_byte.jpg", "zero_byte.mp4", "zero_byte.pdf"):
        corpus.make("broken", name, lambda t: t.write_bytes(b""))
    corpus.make("broken", "truncated.jpg", lambda t: t.write_bytes(large_jpeg[: len(large_jpeg) * 3 // 10]))
    corpus.make("broken", "jpeg_named_as.mp4", lambda t: t.write_bytes(large_jpeg))
    corpus.make("broken", "png_named_as.jpg", lambda t: picture(640, 480, "PNG inside .jpg").save(t, "PNG"))
    corpus.make("broken", "text_named_as.jpg", lambda t: t.write_bytes(b"This is plain text, not a picture.\n" * 4000))
    corpus.make("broken", "random_bytes.mp4", lambda t: t.write_bytes(random.Random(1).randbytes(300_000)))

    def truncated_clip(target):
        whole = work / "faststart.mp4"
        corpus.run_ffmpeg(whole, *source(), *tone(), *H264, *AAC, "-movflags", "+faststart")
        data = whole.read_bytes()
        target.write_bytes(data[: len(data) // 2])

    def no_moov(target):
        whole = work / "moov_last.mp4"
        corpus.run_ffmpeg(whole, *source(), *tone(), *H264, *AAC)
        target.write_bytes(cut_before_moov(whole.read_bytes()))

    corpus.make("broken", "truncated.mp4", truncated_clip)
    corpus.make("broken", "no_moov_atom.mp4", no_moov)


# ---- images -----------------------------------------------------------------------------------------

# Stored pixels are pre-transformed by the inverse of the tag, so a correct viewer shows all eight upright.
ORIENTATION_INVERSE = {
    1: None,
    2: Image.Transpose.FLIP_LEFT_RIGHT,
    3: Image.Transpose.ROTATE_180,
    4: Image.Transpose.FLIP_TOP_BOTTOM,
    5: Image.Transpose.TRANSPOSE,
    6: Image.Transpose.ROTATE_90,
    7: Image.Transpose.TRANSVERSE,
    8: Image.Transpose.ROTATE_270,
}


def oriented(target: Path, orientation: int):
    upright = picture(640, 480, f"EXIF {orientation} upright")
    inverse = ORIENTATION_INVERSE[orientation]
    stored = upright if inverse is None else upright.transpose(inverse)
    exif = Image.Exif()
    exif[0x0112] = orientation
    stored.save(target, "JPEG", exif=exif, quality=92)
    with Image.open(target) as written:
        if ImageOps.exif_transpose(written).size != upright.size:
            raise RuntimeError("the orientation tag does not restore the upright size")


def huge(target: Path):
    image = Image.new("L", (HUGE_SIDE, HUGE_SIDE), 150)
    draw = ImageDraw.Draw(image)
    mark = HUGE_SIDE // 8
    draw.rectangle([0, 0, mark, mark], fill=0)
    draw.rectangle([HUGE_SIDE - mark, HUGE_SIDE - mark, HUGE_SIDE, HUGE_SIDE], fill=255)
    image.save(target, "JPEG", quality=70)


def png_16bit(target: Path):
    width, height = 1024, 768
    row = b"".join(struct.pack("<H", x * 65535 // (width - 1)) for x in range(width))
    Image.frombytes("I;16", (width, height), row * height).save(target, "PNG")


def heic(target: Path):
    try:
        import pillow_heif
    except ImportError as error:
        raise RuntimeError("no HEIC encoder (python -m pip install pillow-heif)") from error
    pillow_heif.register_heif_opener()
    picture(640, 480, "HEIC").save(target, "HEIF")


def make_images(corpus: Corpus):
    for orientation in range(1, 9):
        corpus.make("images", f"exif_orientation_{orientation}.jpg", lambda t, o=orientation: oriented(t, o))
    corpus.make("images", "huge_20000x20000.jpg", huge)
    corpus.make("images", "progressive.jpg", lambda t: picture(1600, 1200, "PROGRESSIVE").save(t, "JPEG", progressive=True))
    corpus.make("images", "cmyk.jpg", lambda t: picture(800, 600, "CMYK").convert("CMYK").save(t, "JPEG"))
    corpus.make("images", "depth_16bit.png", png_16bit)
    corpus.make("images", "still.avif", lambda t: picture(640, 480, "AVIF").save(t, "AVIF"))
    corpus.make("images", "still.heic", heic)
    frames = [picture(480, 360, f"WEBP frame {i}") for i in range(10)]
    corpus.make("images", "animated.webp", lambda t: frames[0].save(
        t, "WEBP", save_all=True, append_images=frames[1:], duration=250, loop=0))
    corpus.make("images", "large_animation.gif", lambda t: corpus.run_ffmpeg(t, *source(size="1280x720", rate=10)))


# ---- documents --------------------------------------------------------------------------------------

def rc4(key: bytes, data: bytes) -> bytes:
    state = list(range(256))
    j = 0
    for i in range(256):
        j = (j + state[i] + key[i % len(key)]) % 256
        state[i], state[j] = state[j], state[i]
    i = j = 0
    out = bytearray()
    for byte in data:
        i = (i + 1) % 256
        j = (j + state[i]) % 256
        state[i], state[j] = state[j], state[i]
        out.append(byte ^ state[(state[i] + state[j]) % 256])
    return bytes(out)


def build_pdf(page_count: int, label: str, password: bytes = b"") -> bytes:
    """A minimal PDF; with a password it uses the standard security handler, revision 2 (40-bit RC4)."""
    file_id = hashlib.md5(label.encode()).digest()
    file_key = None
    encrypt_dict = None
    if password:
        padded = (password + PDF_PADDING)[:32]
        owner = rc4(hashlib.md5(padded).digest()[:5], padded)
        permissions = -4
        file_key = hashlib.md5(padded + owner + struct.pack("<i", permissions) + file_id).digest()[:5]
        user = rc4(file_key, PDF_PADDING)
        encrypt_dict = (f"<< /Filter /Standard /V 1 /R 2 /P {permissions} "
                        f"/O <{owner.hex()}> /U <{user.hex()}> >>").encode()

    kids = " ".join(f"{4 + 2 * i} 0 R" for i in range(page_count))
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        f"<< /Type /Pages /Count {page_count} /Kids [{kids}] >>".encode(),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    for page in range(page_count):
        content_number = 5 + 2 * page
        objects.append((f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
                        f"/Resources << /Font << /F1 3 0 R >> >> /Contents {content_number} 0 R >>").encode())
        stream = f"BT /F1 32 Tf 60 760 Td ({label} page {page + 1} of {page_count}) Tj ET".encode()
        if file_key:
            salt = content_number.to_bytes(3, "little") + b"\x00\x00"
            stream = rc4(hashlib.md5(file_key + salt).digest()[:10], stream)
        objects.append(f"<< /Length {len(stream)} >>\nstream\n".encode() + stream + b"\nendstream")
    if encrypt_dict:
        objects.append(encrypt_dict)

    out = io.BytesIO()
    out.write(b"%PDF-1.4\n")
    offsets = []
    for number, body in enumerate(objects, start=1):
        offsets.append(out.tell())
        out.write(f"{number} 0 obj\n".encode() + body + b"\nendobj\n")
    xref = out.tell()
    out.write(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode())
    for offset in offsets:
        out.write(f"{offset:010d} 00000 n \n".encode())
    trailer = f"<< /Size {len(objects) + 1} /Root 1 0 R /ID [<{file_id.hex()}> <{file_id.hex()}>]"
    if encrypt_dict:
        trailer += f" /Encrypt {len(objects)} 0 R"
    out.write(f"trailer\n{trailer} >>\nstartxref\n{xref}\n%%EOF\n".encode())
    return out.getvalue()


def build_epub(with_container: bool) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as book:
        book.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        if with_container:
            book.writestr("META-INF/container.xml",
                          '<?xml version="1.0"?><container version="1.0" '
                          'xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>'
                          '<rootfile full-path="content.opf" media-type="application/oebps-package+xml"/>'
                          "</rootfiles></container>")
        book.writestr("content.opf",
                      '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0" '
                      'unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
                      '<dc:identifier id="id">walk-hostile</dc:identifier><dc:title>Walk book</dc:title>'
                      '<dc:language>en</dc:language></metadata><manifest><item id="c1" href="chapter.xhtml" '
                      'media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>')
        paragraphs = "".join(f"<p>Walk book paragraph {i}.</p>" for i in range(1, 200))
        book.writestr("chapter.xhtml",
                      '<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>One</title>'
                      f"</head><body><h1>Chapter one</h1>{paragraphs}</body></html>")
    return buffer.getvalue()


def make_docs(corpus: Corpus):
    corpus.make("docs", "control.pdf", lambda t: t.write_bytes(build_pdf(2, "CONTROL")))
    corpus.make("docs", "encrypted_password_walk.pdf",
                lambda t: t.write_bytes(build_pdf(2, "ENCRYPTED", PDF_PASSWORD)))
    corpus.make("docs", "pages_3000.pdf", lambda t: t.write_bytes(build_pdf(PDF_PAGES, "LARGE")))
    book = build_epub(with_container=True)
    corpus.make("docs", "control.epub", lambda t: t.write_bytes(book))
    corpus.make("docs", "broken_zip.epub", lambda t: t.write_bytes(book[: len(book) * 6 // 10]))
    corpus.make("docs", "no_container.epub", lambda t: t.write_bytes(build_epub(with_container=False)))


# ---- hostile names ----------------------------------------------------------------------------------

def shell_quote(value: str) -> str:
    return "'" + value.replace("'", "'\\''") + "'"


def make_names(corpus: Corpus):
    device = corpus.root / "device"
    seeds = device / "seed"
    seeds.mkdir(parents=True, exist_ok=True)
    script = [
        "# usage: sh names.sh <target dir> <seed dir>",
        'dir="$1"',
        'seed="$2"',
        'mkdir -p "$dir"',
        "put() {",
        # Shared storage folds case: overwriting the first twin would make `fs` report altered bytes.
        '  if [ -e "$dir/$2" ]; then echo "COLLIDES $1"; return 0; fi',
        '  if cp "$seed/$1.jpg" "$dir/$2" 2>/dev/null; then echo "MADE $1"; else echo "REFUSED $1"; fi',
        "}",
    ]
    for seed_id, name in HOSTILE_NAMES:
        data = jpeg_bytes(picture(640, 480, seed_id), quality=92)
        (seeds / f"{seed_id}.jpg").write_bytes(data)
        script.append(f"put {seed_id} {shell_quote(name)}")
        corpus.record("hostile/names", name, data)
    (device / "names.sh").write_bytes(("\n".join(script) + "\n").encode("utf-8"))


MAKERS = {"broken": make_broken, "video": make_video, "images": make_images, "docs": make_docs, "names": make_names}


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate the hostile walk fixtures.")
    parser.add_argument("--out", required=True)
    parser.add_argument("--ffmpeg")
    parser.add_argument("--only", default=",".join(CATEGORIES))
    try:
        args = parser.parse_args()
    except SystemExit as stop:
        return 0 if stop.code == 0 else 1
    wanted = [c.strip() for c in args.only.split(",") if c.strip()]
    unknown = [c for c in wanted if c not in CATEGORIES]
    if unknown or not wanted:
        print(f"walk_hostile_fixtures: unknown category {unknown}; known: {', '.join(CATEGORIES)}", file=sys.stderr)
        return 1

    root = Path(args.out).resolve()
    try:
        (root / "hostile").mkdir(parents=True, exist_ok=True)
        corpus = Corpus(root, args.ffmpeg or which("ffmpeg"))
        for category in wanted:
            MAKERS[category](corpus)
        try:
            delete_folder(str(root / "work"))
        except OSError:
            pass  # a work folder that will not go is rebuilt over on the next run
        manifest = {"files": corpus.files, "skipped": corpus.skipped}
        (root / "hostile.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=True), encoding="utf-8")
    except OSError as error:
        print(f"walk_hostile_fixtures: cannot write {root}: {error}", file=sys.stderr)
        return 2
    print(f"hostile fixtures: {len(corpus.files)} file(s), {len(corpus.skipped)} skipped -> {root}")
    for item in corpus.skipped:
        print(f"  skipped {item['name']}: {item['reason']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
