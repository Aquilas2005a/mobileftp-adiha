"""Regression test for the Android client's CWD / and copy-area listing."""
from __future__ import annotations

import ftplib
import base64
import ssl
import tempfile
import threading
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.filesystems import AbstractedFS
from pyftpdlib.handlers import TLS_FTPHandler
from pyftpdlib.servers import FTPServer

from mobileftp_companion import (
    available_windows_drives,
    make_all_drives_filesystem,
    make_workspace_scoped_authorizer,
    install_paired_endpoint_command,
    parse_paired_phone,
)


class VirtualRootRegressionTest(unittest.TestCase):
    def test_root_listing_and_writable_copy_folder(self):
        with tempfile.TemporaryDirectory(prefix="mobileftp-root-test-") as temp:
            workspace = Path(temp).resolve()
            (workspace / ".mobileftp-workspace").write_text("test\n", encoding="utf-8")
            key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
            subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "MobileFTP test")])
            now = datetime.now(timezone.utc)
            cert = (
                x509.CertificateBuilder()
                .subject_name(subject)
                .issuer_name(issuer)
                .public_key(key.public_key())
                .serial_number(x509.random_serial_number())
                .not_valid_before(now - timedelta(minutes=1))
                .not_valid_after(now + timedelta(days=1))
                .sign(key, hashes.SHA256())
            )
            cert_path = workspace / "test-server.pem"
            cert_path.write_bytes(
                key.private_bytes(
                    serialization.Encoding.PEM,
                    serialization.PrivateFormat.TraditionalOpenSSL,
                    serialization.NoEncryption(),
                ) + cert.public_bytes(serialization.Encoding.PEM)
            )
            filesystem = make_all_drives_filesystem(AbstractedFS, workspace)
            authorizer = make_workspace_scoped_authorizer(DummyAuthorizer, workspace, False)
            authorizer.add_user("mobile", "test-password", str(Path.home()), perm="elradfmwMT")

            handler = type("RootTestHandler", (TLS_FTPHandler,), {})
            handler.authorizer = authorizer
            handler.abstracted_fs = filesystem
            handler.certfile = str(cert_path)
            handler.tls_control_required = True
            handler.tls_data_required = True
            handler.passive_ports = range(56000, 56021)
            install_paired_endpoint_command(handler, workspace)
            server = FTPServer(("127.0.0.1", 0), handler)
            port = server.socket.getsockname()[1]
            thread = threading.Thread(
                target=server.serve_forever,
                kwargs={"timeout": 0.1, "blocking": True, "handle_exit": False},
                daemon=True,
            )
            thread.start()
            ftp = ftplib.FTP_TLS(context=ssl._create_unverified_context())
            try:
                ftp.connect("127.0.0.1", port, timeout=5)
                ftp.auth()
                ftp.login("mobile", "test-password")
                ftp.prot_p()
                ftp.cwd("/")
                self.assertEqual(ftp.pwd(), "/")
                peer_payload = (
                    '{"version":1,"host":"192.168.1.25","port":2121,'
                    '"username":"mobile","password":"test-secret",'
                    '"fingerprint":"' + "A" * 64 + '","read_only":true}'
                ).encode("utf-8")
                token = base64.urlsafe_b64encode(peer_payload).decode("ascii").rstrip("=")
                self.assertTrue(ftp.sendcmd(f"SITE MOBILEFTP_PAIR {token}").startswith("200"))
                saved_peer = parse_paired_phone((workspace / ".mobileftp-peer.json").read_text("utf-8"))
                self.assertEqual(saved_peer["host"], "192.168.1.25")

                listing_lines: list[str] = []
                self.assertEqual(ftp.retrlines("LIST", listing_lines.append), "226 Transfer complete.")
                self.assertTrue(any("MobileFTP-Copies" in line for line in listing_lines))
                names = {name.casefold() for name, _facts in ftp.mlsd(".")}
                self.assertIn("mobileftp-copies", names)
                drives = {letter.casefold() for letter in available_windows_drives()}
                self.assertTrue(drives.issubset(names))

                ftp.cwd("/MobileFTP-Copies")
                self.assertEqual(ftp.pwd(), "/MobileFTP-Copies")
                with tempfile.TemporaryDirectory(prefix="mobileftp-upload-test-") as source_dir:
                    source = Path(source_dir) / "test.txt"
                    source.write_text("copie reçue", encoding="utf-8")
                    with source.open("rb") as stream:
                        self.assertTrue(ftp.storbinary("STOR test.txt", stream))
                self.assertEqual((workspace / "test.txt").read_text(encoding="utf-8"), "copie reçue")
            finally:
                try:
                    ftp.quit()
                except Exception:
                    ftp.close()
                server.close_all()
                thread.join(timeout=3)

    def test_paired_phone_endpoint_requires_private_host_and_tls_pin(self):
        payload = (
            '{"version":1,"host":"192.168.1.25","port":2121,'
            '"username":"mobile","password":"test-secret",'
            '"fingerprint":"' + "A" * 64 + '","read_only":true}'
        )
        parsed = parse_paired_phone(payload)
        self.assertEqual(parsed["host"], "192.168.1.25")
        self.assertEqual(parsed["port"], 2121)
        self.assertTrue(parsed["read_only"])
        with self.assertRaises(ValueError):
            parse_paired_phone(payload.replace("192.168.1.25", "8.8.8.8"))
        with self.assertRaises(ValueError):
            parse_paired_phone(payload.replace("A" * 64, "bad-fingerprint"))


if __name__ == "__main__":
    unittest.main()
