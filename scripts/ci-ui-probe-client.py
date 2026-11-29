#!/usr/bin/env python3
"""Authenticated, bounded transport for the isolated CI UI Automator probe."""
import os
import socket
import struct
import sys
import time
import xml.etree.ElementTree as ET

MAX_BYTES = 8 * 1024 * 1024
MAX_ROOT_ATTEMPTS = 3
NO_ACTIVE_ROOT = b"NO_ACTIVE_ROOT"


class MissingActiveRoot(RuntimeError):
    """The active window changed or was absent from this fresh snapshot."""


def read_exact(connection, size):
    result = bytearray()
    while len(result) < size:
        chunk = connection.recv(size - len(result))
        if not chunk:
            raise RuntimeError("UI probe disconnected before a complete response")
        result.extend(chunk)
    return bytes(result)


def active_hierarchy(payload):
    if payload == NO_ACTIVE_ROOT:
        raise MissingActiveRoot("Android returned no active accessibility root")
    package, class_name, xml = payload.split(b"\n", 2)
    root = ET.fromstring(xml)
    if root.tag != "hierarchy":
        raise RuntimeError("Unexpected UI hierarchy root")
    active = [
        node for node in root
        if node.tag == "node"
        and node.get("package") == package.decode("utf-8")
        and node.get("class") == class_name.decode("utf-8")
    ]
    if not active:
        candidates = [(node.get("package"), node.get("class")) for node in root if node.tag == "node"]
        raise MissingActiveRoot(
            f"Missing active root {package.decode('utf-8')}/{class_name.decode('utf-8')}; "
            f"snapshot roots={candidates!r}"
        )
    if len(active) != 1:
        raise RuntimeError(f"Expected exactly one active window root, got {len(active)}")
    for node in list(root):
        if node is not active[0]:
            root.remove(node)
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def request(command):
    token = os.environ["RASCHET_UI_PROBE_TOKEN"].encode("ascii")
    if len(token) != 32:
        raise RuntimeError("Invalid UI probe token length")
    port = int(os.environ["RASCHET_UI_PROBE_PORT"])
    with socket.create_connection(("127.0.0.1", port), timeout=30) as connection:
        connection.sendall(token + command)
        length = struct.unpack(">I", read_exact(connection, 4))[0]
        if not 0 < length <= MAX_BYTES:
            raise RuntimeError("Invalid UI probe response length")
        payload = read_exact(connection, length)
    return payload


def fresh_hierarchy(fetch):
    """Retry only a missing root, with a new authenticated dump on every attempt."""
    for attempt in range(1, MAX_ROOT_ATTEMPTS + 1):
        try:
            return active_hierarchy(fetch(b"D"))
        except MissingActiveRoot as exc:
            print(f"RASCHET_UI_ROOT_MISS attempt={attempt}/{MAX_ROOT_ATTEMPTS}: {exc}", file=sys.stderr)
            if attempt == MAX_ROOT_ATTEMPTS:
                raise
            time.sleep(0.15)


def main():
    command = {"ping": b"P", "dump": b"D", "stop": b"S"}[sys.argv[1]]
    if command == b"D":
        sys.stdout.buffer.write(fresh_hierarchy(request))
    else:
        payload = request(command)
        if command == b"P":
            if payload != b"PONG":
                raise RuntimeError("Unexpected UI probe ping acknowledgement")
        else:
            prefix, count = payload.split(b" ", 1)
            if prefix != b"STOP" or not count.isdigit() or int(count) <= 0:
                raise RuntimeError("UI probe did not execute fresh hierarchy requests")
            print(f"RASCHET_UI_PROBE_PASS dumps={int(count)}")


if __name__ == "__main__":
    main()
