"""Loaded into the app under attack (Python) through PYTHONPATH.

The app answers on this computer only, whatever it asks for, and cannot reach any other:
no real email, payment, webhook or database can be touched.
"""
import os
import re
import socket
import sys

# SafeBuddy sends nothing until it has seen that this file was loaded.
if os.environ.get("SAFEBUDDY_GUARD_FILE"):
    with open(os.environ["SAFEBUDDY_GUARD_FILE"], "a", encoding="utf-8") as _f:
        _f.write((getattr(sys, "orig_argv", ["python"])[0]) + "\n")

_HERE = re.compile(r"^(?:localhost|127(?:\.\d+){3}|::1|::ffff:127(?:\.\d+){3})$", re.I)
_real = socket.socket
_lookup = socket.getaddrinfo


def _refuse(host):
    raise ConnectionRefusedError("SafeBuddy blocked a connection to %s" % (host,))


# Ports the app may reach here. Others can be a real database; the high ones are the system's own temporary ports.
_PORTS = {int(p) for p in os.environ.get("SAFEBUDDY_PORTS", "").split(",") if p}


def _check(address):
    if not isinstance(address, tuple) or len(address) < 2:
        return
    if (address[0] and not _HERE.match(str(address[0]))) or not (address[1] >= 32768 or address[1] in _PORTS):
        _refuse("%s:%s" % address[:2])


class _Socket(_real):
    def bind(self, address):
        if isinstance(address, tuple) and len(address) >= 2:
            address = ("::1" if self.family == getattr(socket, "AF_INET6", None) else "127.0.0.1",) + tuple(address[1:])
        return super().bind(address)

    def connect(self, address):
        _check(address)
        return super().connect(address)

    def connect_ex(self, address):
        _check(address)
        return super().connect_ex(address)

    def sendto(self, data, *rest):
        _check(rest[-1])
        return super().sendto(data, *rest)


def _getaddrinfo(host, *args, **kwargs):
    name = host.decode() if isinstance(host, bytes) else host
    if name and not _HERE.match(name) and not re.match(r"^[\d.]+$|:", name):
        _refuse(name)
    return _lookup(host, *args, **kwargs)


socket.socket = _Socket
socket.getaddrinfo = _getaddrinfo
