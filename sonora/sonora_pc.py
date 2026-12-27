#!/usr/bin/env python3
"""Lets the Sonora fork of YouTube Music change the volume of Sonora on this PC.

Run it while Sonora is open:  python sonora_pc.py
It prints a key. Type that into YouTube Music under Morphe > Sonora > PC helper key.
The phone finds this PC by itself when both are on the same network.

Only volume and mute can be changed through it.
"""
import argparse
import hmac
import os
import secrets
import shutil
import socket
import socketserver
import subprocess
import sys
import threading
import time
from pathlib import Path

PORT = 8377
DISCOVER = b"sonora-pc?"
ANSWER = b"sonora-pc"
TRIES = 10
LOCKOUT = 60


class Failed(Exception):
    pass


def find_sonora(given):
    if given:
        return given
    found = shutil.which("sonora")
    if found:
        return found
    for base, parts in (("LOCALAPPDATA", ("Programs", "Sonora")),
                        ("ProgramFiles", ("Sonora",))):
        if os.environ.get(base):
            path = Path(os.environ[base], *parts, "sonora.exe")
            if path.is_file():
                return str(path)
    return None


class Sonora:
    def __init__(self, program):
        self.program = program
        self.lock = threading.Lock()

    def run(self, *args):
        try:
            done = subprocess.run([self.program, *args], capture_output=True, text=True,
                                  encoding="utf-8", errors="replace", timeout=5)
        except (OSError, subprocess.TimeoutExpired) as error:
            raise Failed(f"could not run sonora: {error}") from error
        if done.returncode != 0:
            message = done.stderr.strip().removeprefix("sonora: ")
            raise Failed(message or f"sonora exited with {done.returncode}")
        return done.stdout.strip()

    def state(self):
        level = self.run("volume")
        if not level.isdigit():
            raise Failed("sonora did not say what the volume is")
        return int(level), self.run("mute")

    def command(self, words):
        """Runs one request of the phone and returns (volume, "on" or "off")."""
        with self.lock:
            match words:
                case ["get"]:
                    pass
                case ["set", value] if value.isdigit() and int(value) <= 100:
                    self.run("volume", str(int(value)))
                case ["step", value] if value.lstrip("+-").isdigit() and abs(int(value)) <= 100:
                    self.run("volume", f"{int(value):+d}")
                case ["mute", ("on" | "off" | "toggle") as switch]:
                    self.run("mute", switch)
                case _:
                    raise Failed("unknown command")
            return self.state()


class Guard:
    """Stops one address from guessing the key."""

    def __init__(self, key):
        self.key = key.encode()
        self.wrong = {}
        self.lock = threading.Lock()

    def check(self, address, key):
        with self.lock:
            count, since = self.wrong.get(address, (0, 0))
            if count >= TRIES and time.monotonic() - since < LOCKOUT:
                raise Failed("too many wrong keys, wait a minute")
            if hmac.compare_digest(key.encode(), self.key):
                self.wrong.pop(address, None)
                return
            self.wrong[address] = (1 if count >= TRIES else count + 1, time.monotonic())
            raise Failed("wrong key")


class Handler(socketserver.StreamRequestHandler):
    timeout = 10

    def handle(self):
        try:
            words = self.rfile.readline(200).decode("utf-8", "replace").split()
            if not words:
                return
            self.server.guard.check(self.client_address[0], words[0])
            level, muted = self.server.sonora.command(words[1:])
            reply = f"ok {level} {muted}"
        except Failed as error:
            reply = f"error {error}"
        except OSError:
            return
        try:
            self.wfile.write((" ".join(reply.split()) + "\n").encode())
        except OSError:
            pass


class Server(socketserver.ThreadingTCPServer):
    daemon_threads = True
    # On Windows this option would let another program take over the port.
    allow_reuse_address = os.name != "nt"


def answer_searches(port):
    """Tells a phone that looks for this helper where it is."""
    listener = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    listener.bind(("", port))
    while True:
        try:
            data, sender = listener.recvfrom(64)
            if data == DISCOVER:
                listener.sendto(ANSWER, sender)
        except OSError:
            time.sleep(1)


def load_key():
    path = Path.home() / ".sonora_pc_key"
    try:
        key = path.read_text().strip()
        if key:
            return key
    except OSError:
        pass
    # no letters and digits that look alike
    key = "".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(8))
    path.write_text(key + "\n")
    return key


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--sonora", help="path to the sonora program, if it is not found")
    parser.add_argument("--port", type=int, default=PORT)
    args = parser.parse_args()

    program = find_sonora(args.sonora)
    if not program:
        sys.exit('Could not find Sonora. Run again with --sonora "C:\\path\\to\\sonora.exe"')

    server = Server(("", args.port), Handler)
    server.sonora = Sonora(program)
    server.guard = Guard(load_key())
    threading.Thread(target=answer_searches, args=(args.port,), daemon=True).start()

    print(f"Using {program}")
    try:
        level, _ = server.sonora.command(["get"])
        print(f"Sonora answers, volume {level}%")
    except Failed as error:
        print(f"Sonora does not answer yet: {error}")
    addresses = sorted({info[4][0] for info in socket.getaddrinfo(
        socket.gethostname(), None, socket.AF_INET)} - {"127.0.0.1"})
    print(f"\nKey:       {server.guard.key.decode()}")
    print(f"Addresses: {', '.join(addresses) or 'none found'} (only needed if the phone "
          "does not find this PC)")
    print("\nLeave this window open. Ctrl+C stops it.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
