#!/usr/bin/env python
"""Loopback-only SFTP, FTP and SMB servers with injectable faults, for device walks.

An emulator reaches them at 10.0.2.2. Nothing listens on a LAN interface.
User `walk`, password `walkpass`.

Needs pyftpdlib, paramiko and impacket; install them in a venv under temp/:
    python -m venv temp/<ticket>/venv
    temp/<ticket>/venv/Scripts/python.exe -m pip install pyftpdlib paramiko impacket

Usage:
    net-fault-servers.py fixtures --root <dir>      create the served tree
    net-fault-servers.py serve --root <dir> [--only sftp,ftp,smb] [--readonly]
                               [--throttle-kbps N]

Ports: SFTP 2222, FTP 2121 (passive 2130-2149), SMB 4445 (share `walk`).
--throttle-kbps slows SFTP and FTP file transfers so the link can be cut mid-copy.
--readonly refuses every write on all three servers.
A server restart is: stop this process, start it again.

Exit codes: 0 done (serve: stopped by Ctrl+C), 2 bad arguments.
"""

import argparse
import hashlib
import os
import socket
import struct
import sys
import threading
import time
import zlib

USER = "walk"
PASSWORD = "walkpass"
HOST = "127.0.0.1"
EMULATOR_VIEW_OF_HOST = "10.0.2.2"
SFTP_PORT = 2222
FTP_PORT = 2121
SMB_PORT = 4445


def png(width, height, rgb):
    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    row = b"\x00" + bytes(rgb) * width
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(row * height))
            + chunk(b"IEND", b""))


def write(path, data):
    # The app hides images below its minimum size; decoders ignore bytes after IEND.
    if path.endswith(".png"):
        data += bytes(3000)
    with open(path, "wb") as handle:
        handle.write(data)


def fixtures(root):
    basic = os.path.join(root, "basic")
    names = os.path.join(root, "names")
    many = os.path.join(root, "many")
    big = os.path.join(root, "big")
    inbox = os.path.join(root, "inbox")
    for folder in (basic, names, many, big, inbox):
        os.makedirs(folder, exist_ok=True)

    colours = [(200, 40, 40), (40, 160, 40), (40, 60, 200), (220, 190, 30), (150, 40, 170)]
    for index, colour in enumerate(colours, 1):
        write(os.path.join(basic, f"net_{index:02d}.png"), png(640, 480, colour))
    write(os.path.join(basic, "net_notes.txt"), "line one\nвторая строка\nline three\n".encode("utf-8"))

    for index, name in enumerate(["Фото с дачи.png", "ёжик в тумане.png", "party 🎉🎂.png",
                                  "mix Кот 🐈 and spaces.png", "percent %20 #hash.png"]):
        write(os.path.join(names, name), png(320, 240, colours[index]))
    os.makedirs(os.path.join(names, "Папка 📁"), exist_ok=True)
    write(os.path.join(names, "Папка 📁", "внутри.png"), png(320, 240, colours[0]))

    tile = png(64, 48, colours[2])
    for index in range(1, 5001):
        write(os.path.join(many, f"item_{index:05d}.png"), tile)

    # Incompressible, so a throttled transfer takes as long as its size says.
    with open(os.path.join(big, "big_60mb.mp4"), "wb") as handle:
        for _ in range(60):
            handle.write(os.urandom(1024 * 1024))
    with open(os.path.join(big, "big_60mb.mp4"), "rb") as handle:
        digest = hashlib.md5(handle.read()).hexdigest()
    print(f"fixtures in {root}: basic 6, names 5+1 folder, many 5000, big_60mb.mp4 md5 {digest}")


class Throttle:
    def __init__(self, kbps):
        self.kbps = kbps

    def wait(self, count):
        if self.kbps:
            time.sleep(count / (self.kbps * 1024.0))


def log(message):
    print(time.strftime("%H:%M:%S ") + message, flush=True)


def serve_ftp(root, readonly, kbps):
    from pyftpdlib.authorizers import DummyAuthorizer
    from pyftpdlib.handlers import FTPHandler, ThrottledDTPHandler
    from pyftpdlib.servers import ThreadedFTPServer

    authorizer = DummyAuthorizer()
    authorizer.add_user(USER, PASSWORD, root, perm="elr" if readonly else "elradfmwMT")
    attributes = {"authorizer": authorizer, "masquerade_address": EMULATOR_VIEW_OF_HOST,
                  "passive_ports": range(2130, 2150)}
    if kbps:
        attributes["dtp_handler"] = type("Slow", (ThrottledDTPHandler,),
                                         {"read_limit": kbps * 1024, "write_limit": kbps * 1024})
    handler = type("Handler", (FTPHandler,), attributes)
    ThreadedFTPServer((HOST, FTP_PORT), handler).serve_forever()


def serve_sftp(root, readonly, kbps):
    import paramiko

    throttle = Throttle(kbps)
    key_path = os.path.join(os.path.dirname(os.path.abspath(root)), "sftp_host_key")
    # The key survives a restart, or the client would see a changed host, not a restarted one.
    if not os.path.exists(key_path):
        paramiko.RSAKey.generate(2048).write_private_key_file(key_path)
    host_key = paramiko.RSAKey.from_private_key_file(key_path)

    def failed(error):
        return paramiko.SFTPServer.convert_errno(error.errno)

    class Auth(paramiko.ServerInterface):
        def check_auth_password(self, username, password):
            ok = username == USER and password == PASSWORD
            log(f"sftp auth {username!r}: {'ok' if ok else 'refused'}")
            return paramiko.AUTH_SUCCESSFUL if ok else paramiko.AUTH_FAILED

        def get_allowed_auths(self, username):
            return "password"

        def check_channel_request(self, kind, chanid):
            return paramiko.OPEN_SUCCEEDED

    class Handle(paramiko.SFTPHandle):
        def read(self, offset, length):
            throttle.wait(length)
            return super().read(offset, length)

        def write(self, offset, data):
            throttle.wait(len(data))
            return super().write(offset, data)

        def stat(self):
            return paramiko.SFTPAttributes.from_stat(os.fstat(self.readfile.fileno()))

    class Files(paramiko.SFTPServerInterface):
        def local(self, path):
            clean = os.path.normpath("/" + path.replace("\\", "/")).lstrip("\\/")
            return os.path.join(root, clean)

        def canonicalize(self, path):
            clean = os.path.normpath("/" + path).replace("\\", "/")
            return "/" + clean.lstrip("/")

        def list_folder(self, path):
            log(f"sftp list {path}")
            try:
                result = []
                with os.scandir(self.local(path)) as entries:
                    for entry in entries:
                        item = paramiko.SFTPAttributes.from_stat(entry.stat())
                        item.filename = entry.name
                        result.append(item)
                return result
            except OSError as error:
                return failed(error)

        def stat(self, path):
            try:
                return paramiko.SFTPAttributes.from_stat(os.stat(self.local(path)))
            except OSError as error:
                return failed(error)

        lstat = stat

        def open(self, path, flags, attr):
            writing = flags & (os.O_WRONLY | os.O_RDWR | os.O_CREAT)
            log(f"sftp open {path} {'write' if writing else 'read'}")
            if writing and readonly:
                return paramiko.SFTP_PERMISSION_DENIED
            try:
                descriptor = os.open(self.local(path), flags | getattr(os, "O_BINARY", 0), 0o666)
                mode = "r+b" if flags & os.O_RDWR else ("wb" if flags & os.O_WRONLY else "rb")
                stream = os.fdopen(descriptor, mode)
            except OSError as error:
                return failed(error)
            handle = Handle(flags)
            handle.readfile = stream
            handle.writefile = stream
            return handle

        def change(self, action, *paths):
            log(f"sftp {action.__name__} {' '.join(paths)}")
            if readonly:
                return paramiko.SFTP_PERMISSION_DENIED
            try:
                action(*(self.local(p) for p in paths))
                return paramiko.SFTP_OK
            except OSError as error:
                return failed(error)

        def remove(self, path):
            return self.change(os.remove, path)

        def rename(self, old, new):
            return self.change(os.rename, old, new)

        def posix_rename(self, old, new):
            return self.change(os.replace, old, new)

        def mkdir(self, path, attr):
            return self.change(os.mkdir, path)

        def rmdir(self, path):
            return self.change(os.rmdir, path)

        def chattr(self, path, attr):
            return paramiko.SFTP_PERMISSION_DENIED if readonly else paramiko.SFTP_OK

    def session(client):
        transport = paramiko.Transport(client)
        transport.add_server_key(host_key)
        transport.set_subsystem_handler("sftp", paramiko.SFTPServer, Files)
        try:
            transport.start_server(server=Auth())
            channels = []
            while transport.is_active():
                channel = transport.accept(1)
                if channel is not None:
                    channels.append(channel)
        except Exception as error:  # a client that drops mid-handshake is a test case, not a crash
            log(f"sftp session ended: {error!r}")

    listener = socket.socket()
    listener.bind((HOST, SFTP_PORT))
    listener.listen(32)
    while True:
        client, _ = listener.accept()
        threading.Thread(target=session, args=(client,), daemon=True).start()


def serve_smb(root, readonly, kbps):
    from impacket import ntlm
    from impacket.smbserver import SimpleSMBServer

    server = SimpleSMBServer(listenAddress=HOST, listenPort=SMB_PORT)
    server.addShare("WALK", root, "walk fixtures", readOnly="yes" if readonly else "no")
    server.addCredential(USER, 0, ntlm.compute_lmhash(PASSWORD), ntlm.compute_nthash(PASSWORD))
    server.setSMB2Support(True)
    server.start()


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("command", choices=["fixtures", "serve"])
    parser.add_argument("--root", required=True)
    parser.add_argument("--only", default="sftp,ftp,smb")
    parser.add_argument("--readonly", action="store_true")
    parser.add_argument("--throttle-kbps", type=int, default=0)
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.command == "fixtures":
        fixtures(root)
        return 0

    servers = {"sftp": serve_sftp, "ftp": serve_ftp, "smb": serve_smb}
    wanted = [name.strip() for name in args.only.split(",") if name.strip()]
    if not os.path.isdir(root) or any(name not in servers for name in wanted):
        print("need an existing --root and --only out of sftp,ftp,smb", file=sys.stderr)
        return 2
    for name in wanted:
        threading.Thread(target=servers[name], args=(root, args.readonly, args.throttle_kbps),
                         daemon=True).start()
    log(f"serving {root}: {wanted} readonly={args.readonly} throttle={args.throttle_kbps}KB/s")
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
