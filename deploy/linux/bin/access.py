"""Access URLs for the native frontends. Backend services always use loopback."""

from dataclasses import dataclass
from ipaddress import ip_address
import re
from urllib.parse import urlsplit


@dataclass(frozen=True)
class Access:
    bind: str
    local_origin: str
    public_origin: str

    @property
    def display_origin(self):
        return self.public_origin or self.local_origin


def frontend_access(port: int, public_url: str = "") -> Access:
    local_origin = f"http://127.0.0.1:{port}"
    if not public_url:
        return Access("127.0.0.1", local_origin, "")

    error = "MERCHVIBE_PUBLIC_URL must be an HTTP(S) origin with an IP address or domain and an optional port."
    try:
        url = urlsplit(public_url)
        host = url.hostname
        public_port = url.port
    except ValueError:
        raise ValueError(error) from None
    if (url.scheme not in {"http", "https"} or not host or url.username is not None
            or url.path not in {"", "/"} or "?" in public_url or "#" in public_url
            or any(character.isspace() or not character.isascii() for character in public_url)
            or (public_port is not None and not 1 <= public_port <= 65535)):
        raise ValueError(error)
    try:
        address = ip_address(host)
    except ValueError:
        labels = host.split(".")
        if len(host) > 253 or not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label) for label in labels):
            raise ValueError(error) from None
        authority = host
    else:
        if "%" in host:
            raise ValueError(error)
        authority = f"[{address.compressed}]" if address.version == 6 else str(address)
    default_port = 443 if url.scheme == "https" else 80
    if public_port is not None and public_port != default_port:
        authority += f":{public_port}"
    public_origin = f"{url.scheme}://{authority}"
    if public_origin == local_origin:
        return Access("127.0.0.1", local_origin, "")
    bind = "127.0.0.1" if url.scheme == "https" else ("::" if authority.startswith("[") else "0.0.0.0")
    return Access(bind, local_origin, public_origin)
