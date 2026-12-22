"""MobileFTP companion for Windows and Linux. Uses only Python's standard library."""

from __future__ import annotations
import ftplib
import base64
import hashlib
import json
import os
import queue
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import tkinter as tk
import secrets
import ipaddress
import re
from urllib.parse import parse_qsl, quote, urlencode, urlparse, urlunparse
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath
from tkinter import (filedialog, messagebox, ttk)
APP = 'MobileFTP — Compagnon v1.9.1'
RETENTION_SECONDS = 2592000
STATE_DIR = Path(os.environ.get('APPDATA', Path.home() / '.config')) / 'MobileFTP'
STATE_FILE = STATE_DIR / 'sync-state.json'
KNOWN_SERVERS_FILE = STATE_DIR / 'known-servers.json'
TRANSFER_HISTORY_FILE = STATE_DIR / 'transfer-history.json'
DEFAULT_WORKSPACE = Path.home() / 'Documents' / 'MobileFTP-Workspace'
MANAGED_WORKSPACE = '.mobileftp-sync-workspace'
TRANSFER_HISTORY_LOCK = threading.Lock()

def record_transfer_history(direction: str, path: str, size: int, status: str = 'Terminé', sha256: str = ''):
    '''Append a completed transfer to the local companion history.'''
    try:
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        with TRANSFER_HISTORY_LOCK:
            try:
                history = json.loads(TRANSFER_HISTORY_FILE.read_text('utf-8'))
                if not isinstance(history, list):
                    history = []
            except (OSError, json.JSONDecodeError):
                history = []
            history.append({
                'date': datetime.now().astimezone().isoformat(timespec='seconds'),
                'direction': direction,
                'path': str(path),
                'size': max(0, int(size)),
                'status': status,
                'sha256': sha256,
            })
            temporary = TRANSFER_HISTORY_FILE.with_suffix('.json.part')
            temporary.write_text(json.dumps(history[-1000:], ensure_ascii=False, indent=2), 'utf-8')
            temporary.replace(TRANSFER_HISTORY_FILE)
    except Exception:
        pass

def available_windows_drives() -> 'dict[str, Path]':
    '''Return mounted Windows drive letters as FTP-visible drive roots.'''

    if os.name != 'nt':
        return {}
    import string
    mask = __import__('ctypes').windll.kernel32.GetLogicalDrives()
    drives = {}
    for index, letter in enumerate(string.ascii_uppercase):
        if mask & 1 << index:
            root = Path(f'{letter}:/')
            if root.is_dir():
                drives[letter] = root
    return drives

def make_all_drives_filesystem(base_class, writable_workspace: 'Path'):
    '''Expose Windows volumes read-only plus a private, writable copy area.'''

    class AllDrivesFS(base_class):
        def __init__(self, root, cmd_channel):
            super().__init__(root, cmd_channel)
            self.drives = available_windows_drives()
            self.writable_workspace = writable_workspace.resolve()

        def ftp2fs(self, ftppath):
            virtual = self.ftpnorm(ftppath)
            parts = [part for part in virtual.replace('\\', '/').split('/') if part]
            if not parts:
                return '__mobileftp_virtual_drive_root__'
            if parts[0].casefold() == 'mobileftp-copies':
                candidate = self.writable_workspace.joinpath(*parts[1:])
                try:
                    resolved = candidate.resolve(strict=False)
                    resolved.relative_to(self.writable_workspace)
                except (OSError, ValueError):
                    return '__mobileftp_invalid_drive__'
                return str(resolved)
            letter = parts[0].rstrip(':').upper()
            drive = self.drives.get(letter)
            if drive is None:
                return '__mobileftp_invalid_drive__'
            candidate = drive.joinpath(*parts[1:])
            try:
                resolved = candidate.resolve(strict=False)
                resolved.relative_to(drive.resolve())
            except (OSError, ValueError):
                return '__mobileftp_invalid_drive__'
            return str(resolved)

        def _from_virtual_listing(self, path):
            """Map pyftpdlib's joined listing paths (virtual-root/drive) to real paths."""

            root = '__mobileftp_virtual_drive_root__'
            normalized = str(path).replace('\\', '/')
            if normalized == root:
                return root
            prefix = root + '/'
            if normalized.startswith(prefix):
                parts = normalized[len(prefix):].split('/')
                if parts[0].casefold() == 'mobileftp-copies':
                    candidate = self.writable_workspace.joinpath(*parts[1:])
                    try:
                        resolved = candidate.resolve(strict=False)
                        resolved.relative_to(self.writable_workspace)
                    except (OSError, ValueError):
                        return '__mobileftp_invalid_drive__'
                    return str(resolved)
                letter = parts[0].rstrip(':').upper()
                drive = self.drives.get(letter)
                if drive is None:
                    return '__mobileftp_invalid_drive__'
                return str(drive.joinpath(*parts[1:]))
            return path

        def fs2ftp(self, fspath):
            if str(fspath).replace('\\', '/').rstrip('/') == '__mobileftp_virtual_drive_root__':
                return '/'
            try:
                resolved = Path(fspath).resolve(strict=False)
            except (OSError, TypeError):
                return '/'
            try:
                suffix = resolved.relative_to(self.writable_workspace).as_posix()
                if suffix != '.':
                    return '/MobileFTP-Copies' + f'/{suffix}'
                return '/MobileFTP-Copies'
            except ValueError:
                pass
            try:
                for letter, drive in self.drives.items():
                    try:
                        relative = resolved.relative_to(drive.resolve())
                        suffix = relative.as_posix()
                    except ValueError:
                        continue
                    return f'/{letter}' + (f'/{suffix}' if suffix != '.' else '')
            except (OSError, TypeError):
                pass
            return '/'

        def validpath(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return True
            if path == '__mobileftp_invalid_drive__':
                return False
            try:
                candidate = Path(path).resolve(strict=False)
                if candidate == self.writable_workspace or self.writable_workspace in candidate.parents:
                    return True
                return any(candidate == drive.resolve() or drive.resolve() in candidate.parents for drive in self.drives.values())
            except OSError:
                return False

        def chdir(self, path):
            path = self._from_virtual_listing(path)
            if not (self.validpath(path) and self.isdir(path)):
                raise FileNotFoundError(path)
            if path != '__mobileftp_virtual_drive_root__' and not os.access(path, os.R_OK):
                raise PermissionError(path)
            if path == '__mobileftp_virtual_drive_root__':
                self.cwd = '/'
                return
            self.cwd = self.fs2ftp(path)

        def listdir(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return [*self.drives, 'MobileFTP-Copies']
            names = super().listdir(path)
            try:
                if Path(path).resolve(strict=False) == self.writable_workspace:
                    return [name for name in names if name not in ('.mobileftp-workspace', '.mobileftp-peer.json', '.mobileftp-peer.json.part')]
            except OSError:
                pass
            return names

        def isdir(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return True
            return super().isdir(path)

        def isfile(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return False
            return super().isfile(path)

        def stat(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return os.stat(Path.cwd())
            return super().stat(path)

        def lstat(self, path):
            path = self._from_virtual_listing(path)
            if path == '__mobileftp_virtual_drive_root__':
                return os.stat(Path.cwd())
            return super().lstat(path)


    return AllDrivesFS

def make_workspace_scoped_authorizer(base_authorizer, writable_workspace: 'Path', allow_drive_writes: 'bool'):
    '''Keep reads available everywhere but allow writes only in the copy area by default.'''

    write_operations = frozenset('adfmwMT')
    class WorkspaceScopedAuthorizer(base_authorizer):
        def has_perm(self, username, perm, path=None):
            if perm in write_operations and not allow_drive_writes:
                if path is None:
                    return False
                try:
                    candidate = Path(path).resolve(strict=False)
                    root = writable_workspace.resolve()
                    candidate.relative_to(root)
                except (OSError, ValueError, TypeError):
                    return False
            return super().has_perm(username, perm, path)


    return WorkspaceScopedAuthorizer()

class SyncStopped(Exception):
    pass


class CancellableFTP_TLS(ftplib.FTP_TLS):
    """FTP_TLS that exposes its active data socket so Stop can interrupt I/O."""

    def ntransfercmd(self, cmd, rest=None):
        # FTP_TLS wraps the data socket inside its own ntransfercmd(). Keep the
        # raw socket reference first so cancellation can also interrupt a slow
        # TLS handshake before that method returns.
        connection, size = ftplib.FTP.ntransfercmd(self, cmd, rest)
        self.mobileftp_raw_data_socket = connection
        if self._prot_p:
            connection = self.context.wrap_socket(connection, server_hostname=self.host)
        self.mobileftp_data_socket = connection
        return connection, size

def server_fingerprint(cert_path: 'Path') -> 'str':
    pem = cert_path.read_bytes()
    end_marker = b'-----END CERTIFICATE-----'
    end = pem.find(end_marker)
    if end < 0:
        raise ValueError('Le fichier TLS ne contient pas de certificat PEM valide.')
    certificate_pem = pem[:end + len(end_marker)] + b'\n'
    der = ssl.PEM_cert_to_DER_cert(certificate_pem.decode('ascii'))
    return hashlib.sha256(der).hexdigest().upper()

def parse_paired_phone(payload_text: 'str') -> 'dict[str, object]':
    '''Validate the endpoint sent by Android inside the pinned FTPS session.'''

    payload = json.loads(payload_text)
    if not isinstance(payload, dict) or payload.get('version') != 1:
        raise ValueError('Version de session retour non prise en charge.')
    host = str(payload.get('host', '')).strip()
    address = ipaddress.ip_address(host)
    port = int(payload.get('port', 0))
    username = str(payload.get('username', '')).strip()
    password = str(payload.get('password', ''))
    fingerprint = str(payload.get('fingerprint', '')).replace(':', '').replace(' ', '').upper()
    if not address.is_private or not 1 <= port <= 65535:
        raise ValueError('L’adresse Android doit être locale et le port doit être valide.')
    if not username or not password:
        raise ValueError('Paramètres de retour Android incomplets ou non locaux.')
    if not re.fullmatch('[0-9A-F]{64}', fingerprint):
        raise ValueError('Empreinte FTPS Android invalide.')
    return {'version': 1, 'host': host, 'port': port, 'username': username, 'password': password, 'fingerprint': fingerprint, 'read_only': bool(payload.get('read_only', True))}

def install_paired_endpoint_command(handler_class, inbox: 'Path') -> 'None':
    '''Add a small SITE command that receives endpoint data on the FTPS control channel.'''

    inbox = inbox.resolve()
    inbox.mkdir(parents=True, exist_ok=True)
    def mobileftp_pair(client, argument):
        if not getattr(client, 'authenticated', False) or getattr(client, 'username', '') != 'mobile':
            client.respond('530 Authenticate as the paired MobileFTP user first.')
            return
        token = argument.strip()
        if not token or len(token) > 4096:
            client.respond('501 Invalid MobileFTP pairing payload.')
            return
        try:
            payload_bytes = base64.urlsafe_b64decode(token + '=' * (-len(token) % 4))
            payload = parse_paired_phone(payload_bytes.decode('utf-8'))
            target = inbox / '.mobileftp-peer.json'
            temporary = inbox / '.mobileftp-peer.json.part'
            temporary.write_text(json.dumps(payload, separators=(',', ':')), 'utf-8')
            os.replace(temporary, target)
            client.respond('200 MobileFTP bidirectional session accepted.')
            return
        except Exception:
            client.respond('550 Invalid MobileFTP pairing payload.')

    def mobileftp_capabilities(client, argument):
        if not getattr(client, 'authenticated', False) or getattr(client, 'username', '') != 'mobile':
            client.respond('530 Authenticate as the paired MobileFTP user first.')
            return
        if argument.strip():
            client.respond('501 This capability command takes no arguments.')
            return
        client.respond('200 MOBILEFTP_PAIR=1')

    handler_class.ftp_SITE_MOBILEFTP_PAIR = mobileftp_pair
    handler_class.ftp_SITE_MOBILEFTP_CAPABILITIES = mobileftp_capabilities
    handler_class.mobileftp_inbox = str(inbox)
    handler_class.proto_cmds = dict(handler_class.proto_cmds)
    handler_class.proto_cmds['SITE MOBILEFTP_PAIR'] = {'perm': None, 'auth': True, 'arg': True, 'help': 'Syntax: SITE MOBILEFTP_PAIR <base64url-json>.'}
    handler_class.proto_cmds['SITE MOBILEFTP_CAPABILITIES'] = {'perm': None, 'auth': True, 'arg': False, 'help': 'Reports supported MobileFTP pairing features.'}

def lan_address() -> 'str':
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(('192.0.2.1', 80))
        candidate = probe.getsockname()[0]
    except OSError:
        probe.close()
        return '127.0.0.1'
    finally:
        probe.close()
    return candidate if ipaddress.ip_address(candidate).is_private else '127.0.0.1'

def sha256_file(path: 'Path') -> 'str':
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter((lambda: stream.read(1048576)), b''):
            digest.update(block)
    return digest.hexdigest()

def safe_remote_path(value: 'str') -> 'str':
    path = PurePosixPath(value)
    if not path.is_absolute() and '\x00' not in value:
        if any((part in ('', '.', '..') or any((c in part for c in '\r\n')) for part in path.parts)):
            raise ValueError(f'Chemin distant invalide : {value}')
    return path.as_posix()

def local_component(remote_name: 'str') -> 'str':
    '''Map an Android filename to a reversible Windows-safe filename.'''

    invalid = set('<>:"|?*%\\')
    encoded = ''
    for char in remote_name:
        if char in invalid or ord(char) < 32:
            encoded += ''.join((f'%{byte:02X}' for byte in char.encode('utf-8')))
        else:
            encoded += char
    while encoded.endswith(('.', ' ')):
        char = encoded[-1]
        encoded = encoded[:-1] + ''.join((f'%{byte:02X}' for byte in char.encode('utf-8')))
    device_stem = encoded.split('.', 1)[0].upper()
    if device_stem in {'CON', 'PRN', 'AUX', 'NUL', *(f'COM{i}' for i in range(1, 10)), *(f'LPT{i}' for i in range(1, 10))}:
        encoded = '%' + f'{ord(encoded[0]):02X}' + encoded[1:]
    return encoded

def local_relative_for_remote(remote_path: 'str') -> 'str':
    return '/'.join((local_component(part) for part in PurePosixPath(safe_remote_path(remote_path)).parts))

def remote_files(ftp: 'ftplib.FTP_TLS', selected_paths: 'set[str] | None'=None, check_cancelled=None, on_directory=None, on_inaccessible=None) -> 'dict[str, tuple[int, str]]':
    found = {}
    needed_dirs = None
    if selected_paths is not None:
        needed_dirs = {''}
        for selected in selected_paths:
            parent = PurePosixPath(selected).parent
            while str(parent) not in ('', '.'):
                needed_dirs.add(parent.as_posix())
                parent = parent.parent
    visited = 0

    def list_entries(directory: str):
        """Use MLSD when supported; fall back to ordinary FTP listings on Android servers."""
        try:
            return list(ftp.mlsd(directory or '.'))
        except (ftplib.error_perm, ftplib.error_reply, ftplib.error_proto, AttributeError):
            original = ftp.pwd()
            try:
                ftp.cwd('/' + directory if directory else '/')
                names = ftp.nlst()
            finally:
                ftp.cwd(original)
            entries = []
            for item in names:
                name = PurePosixPath(str(item).rstrip('/')).name
                if not name or name in ('.', '..'):
                    continue
                relative = f'{directory}/{name}' if directory else name
                remote_path = '/' + relative
                current = ftp.pwd()
                try:
                    ftp.cwd(remote_path)
                    facts = {'type': 'dir', 'size': '0', 'modify': ''}
                except ftplib.all_errors:
                    try:
                        size = ftp.size(remote_path) or 0
                    except ftplib.all_errors:
                        size = 0
                    try:
                        modified = ftp.sendcmd(f'MDTM {remote_path}').split()[-1]
                    except ftplib.all_errors:
                        modified = ''
                    facts = {'type': 'file', 'size': str(size), 'modify': modified}
                finally:
                    try:
                        ftp.cwd(current)
                    except ftplib.all_errors:
                        ftp.cwd('/')
                entries.append((name, facts))
            return entries

    def walk(directory: 'str') -> 'None':
        nonlocal visited
        if check_cancelled:
            check_cancelled()
        visited += 1
        if on_directory:
            if visited == 1 or visited % 25 == 0:
                on_directory(visited, directory or '/')
        try:
            for name, facts in list_entries(directory):
                if check_cancelled:
                    check_cancelled()
                kind = facts.get('type', '').lower()
                if name in ('.', '..', '.mobileftp-peer.json', '.mobileftp-peer.json.part') or '\r' in name or '\n' in name:
                    continue
                relative = f'{directory}/{name}' if directory else name
                relative = safe_remote_path(relative)
                if kind == 'dir':
                    if needed_dirs is None or relative in needed_dirs:
                        walk(relative)
                elif kind == 'file' and (selected_paths is None or relative in selected_paths):
                    found[relative] = int(facts.get('size', '0')), facts.get('modify', '')
            return
        except ftplib.error_perm as exc:
            if str(exc).startswith('550') and directory and on_inaccessible:
                on_inaccessible(directory, str(exc).strip())
            else:
                raise

    walk('')
    return found

class SyncEngine:
    def __init__(self, log, cancelled=None, progress=None):
        self.log = log
        self.cancelled = cancelled or threading.Event()
        self.progress = progress or (lambda *_args: None)
        self.progress_context = (0, 0, '', '')
        self.last_progress = None
        self.active_ftp = None
        self.active_ftp_lock = threading.Lock()

    def set_active_ftp(self, ftp):
        with self.active_ftp_lock:
            self.active_ftp = ftp

    def abort(self):
        """Interrupt a blocked FTP control or data read/write from the UI thread."""
        self.cancelled.set()
        with self.active_ftp_lock:
            ftp = self.active_ftp
        if ftp is None:
            return
        for sock in (
            getattr(ftp, 'mobileftp_data_socket', None),
            getattr(ftp, 'mobileftp_raw_data_socket', None),
            getattr(ftp, 'sock', None),
        ):
            if sock is None:
                continue
            sockets = [sock]
            raw_socket = getattr(sock, '_sock', None)
            if raw_socket is not None and raw_socket is not sock:
                sockets.append(raw_socket)
            for active_socket in sockets:
                try:
                    active_socket.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    active_socket.close()
                except OSError:
                    pass

    def report_progress(self, transferred, total, direction=None, path=None):
        index, count, current_path, current_direction = self.progress_context
        shown_path = path or current_path
        shown_direction = current_direction if direction is None else direction
        percent = min(100, int(transferred * 100 / max(1, total)))
        key = (index, shown_path, shown_direction, percent)
        if key != self.last_progress:
            self.last_progress = key
            self.progress(index, count, shown_path, shown_direction, percent)

    def check_cancelled(self):
        if self.cancelled.is_set():
            raise SyncStopped('Synchronisation arrêtée à la demande de l’utilisateur.')

    def hash_file(self, path: Path) -> str:
        digest = hashlib.sha256()
        with path.open('rb') as stream:
            while block := stream.read(1048576):
                self.check_cancelled()
                digest.update(block)
        return digest.hexdigest()

    def copy_file(self, source: Path, target: Path):
        target.parent.mkdir(parents=True, exist_ok=True)
        temporary = target.with_name(target.name + '.mobileftp-part')
        try:
            with source.open('rb') as reader, temporary.open('wb') as writer:
                while block := reader.read(1048576):
                    self.check_cancelled()
                    writer.write(block)
            shutil.copystat(source, temporary)
            self.check_cancelled()
            os.replace(temporary, target)
        except Exception:
            temporary.unlink(missing_ok=True)
            raise

    def connect_for_sync(self, host, port, username, password, fingerprint):
        self.check_cancelled()
        ftp = self.connect(host, port, username, password, fingerprint, self.set_active_ftp)
        try:
            self.check_cancelled()
        except SyncStopped:
            ftp.close()
            raise
        return ftp

    def connect(self, host: 'str', port: 'int', username: 'str', password: 'str', fingerprint: 'str', on_created=None):
        ftp = self._tls_socket(host, port, on_created)
        try:
            cert = ftp.sock.getpeercert(binary_form=True)
            actual = hashlib.sha256(cert).hexdigest().upper()
            expected = fingerprint.replace(':', '').replace(' ', '').upper()
            if len(expected) != 64 or actual != expected:
                raise ssl.SSLError('Le certificat du téléphone a changé. Vérifie l’appareil et réinitialise l’appairage si nécessaire.')
            ftp.login(username, password)
            ftp.prot_p()
            ftp.set_pasv(True)
            return ftp
        except Exception:
            ftp.close()
            raise

    @staticmethod
    def _tls_socket(host: 'str', port: 'int', on_created=None):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        ftp = CancellableFTP_TLS(context=context, timeout=20)
        if on_created:
            on_created(ftp)
        try:
            ftp.connect(host, port)
            ftp.auth()
            return ftp
        except Exception:
            ftp.close()
            raise

    @classmethod
    def discover_fingerprint(cls, host: 'str', port: 'int') -> 'str':
        ftp = cls._tls_socket(host, port)
        try:
            return hashlib.sha256(ftp.sock.getpeercert(binary_form=True)).hexdigest().upper()
        finally:
            ftp.close()

    def scan(self, host, port, username, password, fingerprint, source_folder):
        self.check_cancelled()
        ftp = self.connect(host, port, username, password, fingerprint)
        try:
            self.log('Inventaire distant en cours…')
            remote = remote_files(ftp, on_directory=(lambda n, d: self.log(f'Parcours distant : {n} dossier(s) examinés ({d}).')), on_inaccessible=(lambda d, error: self.log(f'Dossier distant ignoré (accès refusé) : {d} — {error}')))
            self.log(f'Inventaire Android terminé : {len(remote)} fichier(s) accessible(s).')
        finally:
            ftp.close()
        source_folder.mkdir(parents=True, exist_ok=True)
        source = {p.relative_to(source_folder).as_posix() for p in source_folder.rglob('*')
             if p.is_file()
             if p.relative_to(source_folder).parts[0] != MANAGED_WORKSPACE
             if p.name != '.mobileftp-workspace'}
        managed = source_folder / MANAGED_WORKSPACE
        managed_remote = set()
        if managed.exists():
            try:
                state = json.loads(STATE_FILE.read_text('utf-8'))
                path_map = state.get('local_to_remote', {}) if isinstance(state, dict) else {}
            except (OSError, json.JSONDecodeError):
                path_map = {}
            for p in managed.rglob('*'):
                if not p.is_file() or p.name == '.mobileftp-workspace':
                    continue
                local_rel = p.relative_to(managed).as_posix()
                managed_remote.add(path_map.get(local_rel, local_rel))
        return source, managed_remote, set(remote)

    def sync(self, host: 'str', port: 'int', username: 'str', password: 'str', fingerprint: 'str', source_folder: 'Path', read_only: 'bool', selected_paths: 'set[str] | None'=None):
        source_folder.mkdir(parents=True, exist_ok=True)
        workspace = source_folder / MANAGED_WORKSPACE
        workspace.mkdir(parents=True, exist_ok=True)
        marker = workspace / '.mobileftp-workspace'
        if not marker.exists():
            if any(workspace.iterdir()):
                raise ValueError('Le sous-dossier MobileFTP dédié n’est pas vide et ne contient pas son marqueur.')
            marker.write_text('Dossier de travail MobileFTP\n', 'utf-8')
        self.purge_local(workspace)
        imported_conflicts = set()
        if not read_only:
            for source_path in source_folder.rglob('*'):
                self.check_cancelled()
                if not source_path.is_file() or source_path.relative_to(source_folder).parts[0] == MANAGED_WORKSPACE:
                    continue
                rel = source_path.relative_to(source_folder).as_posix()
                if selected_paths is not None:
                    if rel not in selected_paths:
                        continue
                rel = safe_remote_path(rel)
                staged = workspace / PurePosixPath(rel)
                staged.parent.mkdir(parents=True, exist_ok=True)
                if not staged.exists():
                    self.copy_file(source_path, staged)
                    os.utime(staged, None)
                    self.log(f'Copie de travail créée depuis le dossier PC : {rel}')
                    continue
                if self.hash_file(source_path) == self.hash_file(staged):
                    continue
                path = PurePosixPath(rel)
                source_hash = self.hash_file(source_path)
                conflict_rel = (PurePosixPath('MobileFTP-imports') / f'{path.stem}-copie-source-{source_hash[:12]}{path.suffix}').as_posix()
                conflict_path = workspace / PurePosixPath(conflict_rel)
                conflict_path.parent.mkdir(parents=True, exist_ok=True)
                if not conflict_path.exists():
                    self.copy_file(source_path, conflict_path)
                    os.utime(conflict_path, None)
                imported_conflicts.add(conflict_rel)
                self.log(f'La source PC diffère de sa copie ; version séparée conservée : {conflict_rel}')
                continue
        ftp = self.connect_for_sync(host, port, username, password, fingerprint)
        try:
            self.log('Connexion FTPS vérifiée. Lecture des éléments sélectionnés…')
            remote = remote_files(ftp, selected_paths=selected_paths, check_cancelled=self.check_cancelled, on_directory=(lambda n, d: self.log(f'Parcours distant : {n} dossier(s) examinés ({d}).')))
            STATE_DIR.mkdir(parents=True, exist_ok=True)
            try:
                stored_state = json.loads(STATE_FILE.read_text('utf-8'))
            except (OSError, json.JSONDecodeError):
                stored_state = {}
            if isinstance(stored_state, dict) and 'hashes' in stored_state:
                baseline = stored_state.get('hashes', {})
                local_to_remote = stored_state.get('local_to_remote', {})
                baseline_meta = stored_state.get('remote_meta', {})
            else:
                baseline = stored_state if isinstance(stored_state, dict) else {}
                local_to_remote = {}
                baseline_meta = {}
            next_state = dict(baseline) if selected_paths is not None else {}
            next_remote_meta = dict(baseline_meta) if selected_paths is not None else {}
            next_local_to_remote = dict(local_to_remote)
            temp_manager = tempfile.TemporaryDirectory(prefix='mobileftp-')
            temp_dir = Path(temp_manager.name)
            local_by_remote = {}
            for path in (p for p in workspace.rglob('*') if p.is_file() if p != marker):
                self.check_cancelled()
                local_rel = path.relative_to(workspace).as_posix()
                remote_rel = local_to_remote.get(local_rel, local_rel)
                remote_rel = safe_remote_path(remote_rel)
                if remote_rel in local_by_remote:
                    raise ValueError(f'Deux fichiers PC correspondent au même chemin Android : {remote_rel}')
                local_by_remote[remote_rel] = path
            if selected_paths is not None:
                selected = set(selected_paths) | imported_conflicts
                local_by_remote = {rel: path for rel, path in local_by_remote.items() if rel in selected}
                remote = {rel: info for rel, info in remote.items() if rel in selected}
        except Exception:
            # Keep the FTPS control socket open after LIST/MLSD: each selected
            # file is fetched later with RETR on this same session.
            ftp.close()
            raise
        transfer_paths = sorted(set(local_by_remote) | set(remote))
        try:
            for index, rel in enumerate(transfer_paths, start=1):
                self.check_cancelled()
                self.progress_context = (index, len(transfer_paths), rel, 'Vérification')
                local_path = local_by_remote.get(rel)
                remote_info = remote.get(rel)
                remote_temp = temp_dir / 'remote'
                remote_hash = None
                info_meta = {'size': remote_info[0], 'modify': remote_info[1]} if remote_info else None
                metadata_unchanged = bool(remote_info and baseline.get(rel) and baseline_meta.get(rel) == info_meta)
                if remote_info:
                    next_remote_meta[rel] = info_meta
                if remote_info:
                    if metadata_unchanged and local_path is not None:
                        remote_hash = baseline[rel]
                        self.log(f'Fichier distant inchangé, vérification ignorée : {rel}')
                    else:
                        self.log(f'Réception pour vérification : {rel} ({remote_info[0]} octets).')
                        remote_temp.parent.mkdir(parents=True, exist_ok=True)
                        received = remote_temp.stat().st_size if remote_temp.exists() else 0
                        for attempt in range(3):
                            self.check_cancelled()
                            try:
                                mode = 'ab' if received else 'wb'
                                with remote_temp.open(mode) as output:
                                    def receive(block):
                                        nonlocal received
                                        self.check_cancelled()
                                        output.write(block)
                                        received += len(block)
                                        self.report_progress(received, remote_info[0], 'Réception', rel)

                                    ftp.retrbinary(
                                        f'RETR {safe_remote_path(rel)}', receive,
                                        rest=str(received) if received else None
                                    )
                                break
                            except ftplib.error_perm as exc:
                                self.check_cancelled()
                                # Some servers reject REST. Fall back to a fresh full receive once.
                                if received and 'REST' in str(exc).upper() and attempt < 2:
                                    remote_temp.unlink(missing_ok=True)
                                    received = 0
                                    ftp = self.connect_for_sync(host, port, username, password, fingerprint)
                                    self.log(f'Le serveur ne reprend pas ce fichier ; nouvelle réception complète : {rel}')
                                    continue
                                raise
                            except (OSError, EOFError, ssl.SSLError, ftplib.error_temp) as exc:
                                self.check_cancelled()
                                if attempt >= 2:
                                    raise
                                self.log(f'Connexion interrompue pendant {rel} ; reprise {attempt + 1}/2…')
                                if ftp.sock is None or not self._control_alive(ftp):
                                    try:
                                        ftp.close()
                                    except Exception:
                                        pass
                                    ftp = self.connect_for_sync(host, port, username, password, fingerprint)
                        self.report_progress(remote_info[0], remote_info[0], 'Réception', rel)
                        remote_hash = self.hash_file(remote_temp)
                        record_transfer_history('Android → PC', rel, remote_info[0], sha256=remote_hash)
                if local_path is None:
                    if remote_info:
                        self.install_remote(rel, remote_temp, remote_info[1], workspace)
                        local_rel = local_relative_for_remote(rel)
                        if local_rel != rel:
                            next_local_to_remote[local_rel] = rel
                        next_state[rel] = remote_hash
                        self.log(f'Téléchargé : {rel}')
                        continue
                if local_path is not None and remote_info is None:
                    local_hash = self.hash_file(local_path)
                    if not read_only:
                        self.upload(ftp, local_path, rel)
                        local_rel = local_path.relative_to(workspace).as_posix()
                        if local_rel != rel:
                            next_local_to_remote[local_rel] = rel
                        next_state[rel] = local_hash
                        self.log(f'Envoyé : {rel}')
                    else:
                        next_state[rel] = baseline.get(rel, local_hash)
                    continue
                if local_path is not None:
                    if remote_hash is None:
                        continue
                local_hash = self.hash_file(local_path)
                old_hash = baseline.get(rel)
                if local_hash == remote_hash:
                    next_state[rel] = remote_hash
                    continue
                if read_only:
                    if old_hash and local_hash == old_hash:
                        self.install_remote(rel, remote_temp, remote_info[1], workspace)
                        self.log(f'Mise à jour reçue : {rel}')
                        next_state[rel] = remote_hash
                    else:
                        next_state[rel] = old_hash or local_hash
                    continue
                local_changed = old_hash is None or local_hash != old_hash
                remote_changed = old_hash is None or remote_hash != old_hash
                if local_changed and remote_changed:
                    conflict = self.conflict_name(rel)
                    conflict_local_rel = local_relative_for_remote(conflict)
                    conflict_local = workspace / PurePosixPath(conflict_local_rel)
                    conflict_local.parent.mkdir(parents=True, exist_ok=True)
                    self.copy_file(local_path, conflict_local)
                    self.upload(ftp, conflict_local, f'MobileFTP-conflits/{PurePosixPath(conflict).name}')
                    next_local_to_remote[conflict_local_rel] = f'MobileFTP-conflits/{PurePosixPath(conflict).name}'
                    self.install_remote(rel, remote_temp, remote_info[1], workspace)
                    local_rel = local_relative_for_remote(rel)
                    if local_rel != rel:
                        next_local_to_remote[local_rel] = rel
                    next_state[rel] = remote_hash
                    next_state[conflict] = local_hash
                    self.log(f'Conflit conservé des deux côtés : {rel} → {conflict}')
                    continue
                if local_changed:
                    self.upload(ftp, local_path, rel)
                    local_rel = local_path.relative_to(workspace).as_posix()
                    if local_rel != rel:
                        next_local_to_remote[local_rel] = rel
                    next_state[rel] = local_hash
                    self.log(f'Modification envoyée : {rel}')
                    continue
                if remote_changed:
                    self.install_remote(rel, remote_temp, remote_info[1], workspace)
                    local_rel = local_relative_for_remote(rel)
                    if local_rel != rel:
                        next_local_to_remote[local_rel] = rel
                    next_state[rel] = remote_hash
                    self.log(f'Modification reçue : {rel}')
                    continue
                next_state[rel] = old_hash
                continue
            self.check_cancelled()
            STATE_FILE.write_text(json.dumps({'hashes': next_state, 'local_to_remote': next_local_to_remote, 'remote_meta': next_remote_meta}, ensure_ascii=False, indent=2), 'utf-8')
        finally:
            try:
                ftp.close()
            finally:
                self.set_active_ftp(None)
                temp_manager.cleanup()
        self.log('Synchronisation terminée.')

    @staticmethod
    def conflict_name(rel: 'str') -> 'str':
        path = PurePosixPath(rel)
        stamp = datetime.now().strftime('%Y%m%d-%H%M%S-%f')
        return (PurePosixPath('MobileFTP-conflits') / f'{path.stem}-copie-PC-{stamp}{path.suffix}').as_posix()

    @staticmethod
    def ensure_remote_dirs(ftp, rel: 'str'):
        parts = PurePosixPath(rel).parts[:-1]
        current = ''
        for part in parts:
            current = f'{current}/{part}' if current else part
            try:
                ftp.mkd(current)
            except ftplib.error_perm as exc:
                if not str(exc).startswith('550'):
                    raise
                continue

    def upload(self, ftp, path: 'Path', rel: 'str'):
        rel = safe_remote_path(rel)
        self.ensure_remote_dirs(ftp, rel)
        with path.open('rb') as stream:
            sent_bytes = 0
            def sent(_block):
                nonlocal sent_bytes
                self.check_cancelled()
                sent_bytes += len(_block)
                self.report_progress(sent_bytes, path.stat().st_size, 'Envoi', rel)

            ftp.storbinary(f'STOR {rel}', stream, callback=sent)
        self.report_progress(path.stat().st_size, path.stat().st_size, 'Envoi', rel)
        record_transfer_history('PC → Android', rel, path.stat().st_size, sha256=self.hash_file(path))

    @staticmethod
    def _control_alive(ftp):
        try:
            return ftp.voidcmd('NOOP').startswith('200')
        except Exception:
            return False

    def install_remote(self, rel: 'str', source: 'Path', modify: 'str', workspace: 'Path'):
        target = workspace / PurePosixPath(local_relative_for_remote(rel))
        self.copy_file(source, target)
        os.utime(target, None)

    @staticmethod
    def purge_local(workspace: 'Path'):
        cutoff = time.time() - RETENTION_SECONDS
        removed = 0
        for path in workspace.rglob('*'):
            if not path.is_file():
                continue
            if path.name == '.mobileftp-workspace':
                continue
            if path.stat().st_mtime < cutoff:
                path.unlink(missing_ok=True)
                removed += 1
        return removed


class App(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title(APP)
        screen_width = self.winfo_screenwidth()
        screen_height = self.winfo_screenheight()
        initial_width = min(1100, max(760, screen_width - 80))
        initial_height = min(820, max(520, screen_height - 100))
        self.geometry(f'{initial_width}x{initial_height}')
        self.minsize(min(760, initial_width), min(520, initial_height))
        self.messages = queue.Queue()
        self.pair_requests = queue.Queue()
        self.ui_events = queue.Queue()
        self.workspace = tk.StringVar(value=str(DEFAULT_WORKSPACE))
        self.host = tk.StringVar()
        self.port = tk.StringVar(value='2121')
        self.username = tk.StringVar(value='mobile')
        self.password = tk.StringVar()
        self.read_only = tk.BooleanVar(value=True)
        self.selected_files = None
        self.item_to_path = {}
        self.folder_descendants = {}
        self.sync_cancel = threading.Event()
        self.sync_running = False
        self.sync_engine = None
        self.sync_generation = 0
        self._pending_sync_request = None
        self.stopped_selection = set()
        self.ftp_server = None
        self.ftp_server_thread = None
        self.pc_pair_payload = ''
        self.pc_qr_window = None
        self.pc_ftp_port = tk.StringVar(value='2122')
        self.pc_ftp_password = tk.StringVar(value=secrets.token_urlsafe(16))
        self.pc_password_visible = tk.BooleanVar(value=False)
        self.pc_ftp_root = tk.StringVar(value=str(Path.home()))
        self.pc_all_drives = tk.BooleanVar(value=True)
        self.pc_ftp_writable = tk.BooleanVar(value=False)
        self.pc_server_status = tk.StringVar(value='Arrêté')
        self.pc_pair_status = tk.StringVar(value='Le téléphone apparaîtra ici après l’appairage unique.')
        self.pc_session_inbox = None
        self.sync_button = None
        self.stop_button = None
        self.sync_progress = None
        self.sync_progress_status = tk.StringVar(value='Prêt à synchroniser.')
        self.notebook = None
        self.scan_button = None
        self.delete_remote_button = None
        self.scan_status = tk.StringVar(value='Prêt à lister les fichiers Android.')
        self.file_tree = None
        self.library_tree = None
        self.library_status = tk.StringVar(value='Les fichiers reçus apparaîtront ici après synchronisation.')
        self.library_item_paths = {}
        self.history_tree = None
        self.history_status = tk.StringVar(value='Aucun transfert enregistré.')
        self._remote_paths = set()
        self.file_filter = tk.StringVar()
        self.make_ui()
        self.after(150, self.drain_messages)
        self.after(2000, self.run_retention)
        self.after(1500, self.poll_paired_phone)
        self.after(800, self.toggle_pc_server)

    def poll_paired_phone(self):
        '''Consume the phone endpoint sent through the existing pinned PC FTPS session.'''

        try:
            if self.ftp_server:
                inbox = self.pc_session_inbox or Path(self.workspace.get()).expanduser().resolve() / MANAGED_WORKSPACE
                handshake = inbox / '.mobileftp-peer.json'
                if handshake.is_file():
                    payload = parse_paired_phone(handshake.read_text('utf-8'))
                    host = str(payload['host'])
                    port = int(payload['port'])
                    username = str(payload['username'])
                    password = str(payload['password'])
                    fingerprint = str(payload['fingerprint'])
                    key = f'{host}:{port}'
                    known = self.load_known_servers()
                    known[key] = fingerprint
                    STATE_DIR.mkdir(parents=True, exist_ok=True)
                    KNOWN_SERVERS_FILE.write_text(json.dumps(known, indent=2), 'utf-8')
                    self.host.set(host)
                    self.port.set(str(port))
                    self.username.set(username)
                    self.password.set(password)
                    self.read_only.set(bool(payload['read_only']))
                    handshake.unlink(missing_ok=True)
                    (inbox / '.mobileftp-peer.json.part').unlink(missing_ok=True)
                    self.selected_files = None
                    self.pc_pair_status.set(f'Appairage bidirectionnel actif avec le téléphone {host}:{port}. Listage lancé automatiquement.')
                    self.log(f'Session unique appairée : retour FTPS vers le téléphone {host}:{port} établi automatiquement.')
                    args = self.connection_args()
                    threading.Thread(target=self.run_scan, args=(*args, fingerprint), daemon=True).start()
        except Exception as exc:
            self.log(f'Appairage bidirectionnel en attente : {exc}')
        finally:
            self.after(1500, self.poll_paired_phone)

    def new_pc_server_password(self):
        if self.ftp_server:
            messagebox.showinfo('Serveur FTPS', 'Arrête le serveur avant de changer le mot de passe.')
            return
        self.pc_ftp_password.set(secrets.token_urlsafe(16))

    def toggle_pc_password_visibility(self):
        if self.pc_password_visible.get():
            self.pc_password_entry.configure(show='')
            return
        self.pc_password_entry.configure(show='•')

    def open_wifi_settings(self):
        try:
            if sys.platform == 'win32':
                os.startfile('ms-settings:network-wifi')
                return
            if sys.platform == 'darwin':
                subprocess.Popen(['open', '/System/Library/PreferencePanes/Network.prefPane'])
                return
            subprocess.Popen(['nm-connection-editor'])
            return
        except Exception as exc:
            messagebox.showerror('Paramètres Wi-Fi', f'Ouvre les paramètres réseau du système : {exc}')

    def ensure_pc_server_certificate(self) -> 'Path':
        cert_path = STATE_DIR / 'pc-server.pem'
        if cert_path.exists():
            return cert_path
        from datetime import timedelta
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import rsa
        from cryptography.x509.oid import NameOID
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'MobileFTP PC Companion')])
        now = datetime.now(timezone.utc)
        cert = x509.CertificateBuilder().subject_name(subject).issuer_name(subject).public_key(key.public_key()).serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(days=3650)).add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True).sign(key, hashes.SHA256())
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM) + key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption()))
        try:
            if os.name != 'nt':
                cert_path.chmod(384)
        except OSError:
            pass
        return cert_path

    def toggle_pc_server(self):
        if self.ftp_server:
            self.ftp_server.close_all()
            self.ftp_server = None
            self.pc_session_inbox = None
            self.pc_server_button.configure(text='Démarrer le serveur PC')
            self.pc_qr_button.configure(state='disabled')
            self.pc_pair_payload = ''
            if self.pc_qr_window is not None:
                self.pc_qr_window.destroy()
                self.pc_qr_window = None
            self.pc_server_status.set('Arrêté')
            self.pc_pair_status.set('Serveur arrêté. Redémarre-le pour appairer un appareil.')
            self.log('Serveur FTPS PC arrêté.')
            return
        try:
            from pyftpdlib.authorizers import DummyAuthorizer
            from pyftpdlib.filesystems import AbstractedFS
            from pyftpdlib.handlers import TLS_FTPHandler
            from pyftpdlib.servers import FTPServer
            port = int(self.pc_ftp_port.get())
            if not 1 <= port <= 65535:
                raise ValueError('Le port doit être compris entre 1 et 65535.')
            password = self.pc_ftp_password.get()
            if len(password) < 12:
                raise ValueError('Le mot de passe doit contenir au moins 12 caractères.')
            if os.name == 'nt' and self.pc_all_drives.get():
                drives = available_windows_drives()
                if not drives:
                    raise ValueError('Aucun disque Windows accessible n’a été trouvé.')
                shared_root = Path.home().resolve()
                writable_workspace = Path(self.workspace.get()).expanduser().resolve() / MANAGED_WORKSPACE
                writable_workspace.mkdir(parents=True, exist_ok=True)
                marker = writable_workspace / '.mobileftp-workspace'
                if not marker.exists():
                    marker.write_text('Espace temporaire MobileFTP — purge après 30 jours\n', 'utf-8')
                SyncEngine.purge_local(writable_workspace)
                filesystem = make_all_drives_filesystem(AbstractedFS, writable_workspace)
                root_description = 'tous les disques en lecture seule (' + ', '.join((f'/{letter}' for letter in drives)) + ') + /MobileFTP-Copies modifiable'
            elif os.name != 'nt' and self.pc_all_drives.get():
                shared_root = Path('/')
                filesystem = AbstractedFS
                root_description = 'tout le système de fichiers accessible (/)'
            else:
                shared_root = Path(self.pc_ftp_root.get()).expanduser().resolve()
                if not shared_root.is_dir():
                    raise ValueError('Choisis un dossier PC existant à partager.')
                filesystem = AbstractedFS
                root_description = str(shared_root)
            if self.pc_ftp_writable.get() and os.name == 'nt' and self.pc_all_drives.get() and not messagebox.askyesno('Accès complet aux disques', 'Le téléphone pourra modifier et supprimer des fichiers sur tous les disques visibles, y compris des fichiers système. Continuer ?'):
                return
            cert_path = self.ensure_pc_server_certificate()
            if os.name == 'nt' and self.pc_all_drives.get():
                authorizer = make_workspace_scoped_authorizer(DummyAuthorizer, writable_workspace, self.pc_ftp_writable.get())
                permissions = 'elradfmwMT'
            else:
                authorizer = DummyAuthorizer()
                permissions = 'elradfmwMT' if self.pc_ftp_writable.get() else 'elr'
            authorizer.add_user('mobile', password, str(shared_root), perm=permissions)
            handler = type('MobileFTPSHandler', (TLS_FTPHandler,), {})
            handler.authorizer = authorizer
            handler.abstracted_fs = filesystem
            handler.certfile = str(cert_path)
            handler.tls_control_required = True
            handler.tls_data_required = True
            handler.passive_ports = range(52100, 52201)
            handler.timeout = 600
            handler.banner = 'MobileFTP Companion — FTPS'
            session_inbox = Path(self.workspace.get()).expanduser().resolve() / MANAGED_WORKSPACE
            self.pc_session_inbox = session_inbox
            install_paired_endpoint_command(handler, session_inbox)
            handler.on_connect = lambda client: self.log(f'Connexion entrante FTPS depuis {client.remote_ip}.')
            handler.on_login = lambda client, username: self.log(f'Appareil {client.remote_ip} connecté comme {username}.')
            handler.on_login_failed = lambda client, username, password: self.log(f'Échec d’authentification FTPS depuis {client.remote_ip} pour {username}.')
            handler.on_disconnect = lambda client: self.log(f'Session FTPS fermée par {client.remote_ip}.')
            def record_pc_receive(_client, filepath):
                path = Path(filepath)
                try:
                    shown_path = path.relative_to(shared_root).as_posix()
                except (OSError, ValueError):
                    shown_path = path.name
                record_transfer_history('Téléphone → PC', shown_path, path.stat().st_size if path.is_file() else 0, sha256=sha256_file(path) if path.is_file() else '')
                self.ui_events.put(('transfer-history-updated', None))

            def record_pc_send(_client, filepath):
                path = Path(filepath)
                try:
                    shown_path = path.relative_to(shared_root).as_posix()
                except (OSError, ValueError):
                    shown_path = path.name
                record_transfer_history('PC → Téléphone', shown_path, path.stat().st_size if path.is_file() else 0, sha256=sha256_file(path) if path.is_file() else '')
                self.ui_events.put(('transfer-history-updated', None))

            handler.on_file_received = record_pc_receive
            handler.on_file_sent = record_pc_send
            requested_port = port
            last_bind_error = None
            for candidate in range(requested_port, min(65535, requested_port + 100) + 1):
                listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                try:
                    listener.bind(('0.0.0.0', candidate))
                    self.ftp_server = FTPServer(listener, handler)
                    port = candidate
                except OSError as bind_error:
                    listener.close()
                    last_bind_error = bind_error
                    continue
                port
                break
            if self.ftp_server is None:
                upper = min(65535, requested_port + 100)
                raise OSError(f'Aucun port libre trouvé entre {requested_port} et {upper}') from last_bind_error
            self.pc_ftp_port.set(str(port))
            fingerprint = ':'.join((server_fingerprint(cert_path)[i:i + 2] for i in range(0, 64, 2)))
            ip = lan_address()
            port_notice = f' (port demandé {requested_port} occupé)' if port != requested_port else ''
            self.pc_server_status.set(f'Démarré — Hôte {ip} · Port {port}{port_notice} · Accès : {root_description} · Empreinte SHA-256 : {fingerprint} · Passif : 52100–52200')
            self.pc_pair_status.set('En attente de l’appairage Android. Scanne le QR une seule fois depuis MobileFTP.')
            pair_values = {'v': '1', 'name': 'PC MobileFTP', 'host': ip, 'port': str(port), 'username': 'mobile', 'password': password, 'ftps': '1', 'passive': '1', 'fingerprint': server_fingerprint(cert_path), 'writable': '1' if self.pc_ftp_writable.get() or os.name == 'nt' and self.pc_all_drives.get() else '0'}
            self.pc_pair_payload = 'mobileftp://pair?' + urlencode(pair_values, quote_via=quote)
            self.pc_qr_button.configure(state='normal')
            self.pc_server_button.configure(text='Arrêter le serveur PC')
            server = self.ftp_server
            self.ftp_server_thread = threading.Thread(target=self.run_pc_server, args=(server,), daemon=True)
            self.ftp_server_thread.start()
            self.log(f'Serveur FTPS démarré sur {ip}:{port}. Racine exposée : {root_description}.')
        except Exception as exc:
            self.ftp_server = None
            messagebox.showerror('Démarrage du serveur FTPS', str(exc))

    def run_pc_server(self, server):
        try:
            server.serve_forever(timeout=0.5, blocking=True, handle_exit=False)
            return
        except Exception as exc:
            try:
                server.close_all()
            except Exception:
                pass
            self.log(f'Erreur du serveur FTPS PC : {exc}')
            self.ui_events.put(('pc-server-error', str(exc)))
        self.log(f'Erreur du serveur FTPS PC : {exc}')
        self.ui_events.put(('pc-server-error', str(exc)))
        exc = None
        del exc

    def show_pc_pair_qr(self):
        if not self.pc_pair_payload:
            messagebox.showinfo('Appairage', 'Démarre d’abord le serveur PC.')
            return
        try:
            import qrcode
            from PIL import ImageTk
            if self.pc_qr_window is not None and self.pc_qr_window.winfo_exists():
                self.close_pc_qr(self.pc_qr_window)
            uri = urlparse(self.pc_pair_payload)
            values = dict(parse_qsl(uri.query, keep_blank_values=True))
            values['expires'] = str(int(time.time()) + 600)
            self.pc_pair_payload = urlunparse(uri._replace(query=urlencode(values, quote_via=quote)))
            top = tk.Toplevel(self)
            self.pc_qr_window = top
            top.title('Appairer un appareil MobileFTP')
            top.transient(self)
            code = qrcode.QRCode(version=None, error_correction=qrcode.constants.ERROR_CORRECT_M, box_size=4, border=4)
            code.add_data(self.pc_pair_payload)
            code.make(fit=True)
            image = code.make_image(fill_color='black', back_color='white').get_image().convert('RGB')
            photo = ImageTk.PhotoImage(image)
            top.qr_photo = photo
            top.resizable(False, False)
            ttk.Label(top, image=photo).pack(padx=16, pady=12)
            ttk.Label(top, text='Dans MobileFTP, choisis « Scanner un appareil et se connecter ».\nCe QR contient le mot de passe du serveur et expire après 10 minutes. Ne le partage qu’avec ton appareil.', justify='center', wraplength=360).pack(padx=16, pady=(0, 16))
            top.protocol('WM_DELETE_WINDOW', (lambda: self.close_pc_qr(top)))
            return
        except Exception as exc:
            messagebox.showerror('Code QR', str(exc))

    def close_pc_qr(self, window):
        if self.pc_qr_window is window:
            self.pc_qr_window = None
        window.destroy()

    def import_pairing_qr_image(self):
        selected = filedialog.askopenfilename(title='Choisir une image contenant le QR MobileFTP', filetypes=[('Images', '*.png *.jpg *.jpeg *.bmp *.webp'), ('Tous les fichiers', '*.*')])
        if not selected:
            return
        try:
            from PIL import Image
            import zxingcpp
            barcodes = zxingcpp.read_barcodes(Image.open(selected))
            content = next((item.text for item in barcodes if item.text.startswith('mobileftp://pair?')), None)
            if not content:
                raise ValueError('Aucun code QR d’appairage MobileFTP trouvé dans cette image.')
            from urllib.parse import parse_qs, urlparse
            uri = urlparse(content)
            values = parse_qs(uri.query, strict_parsing=True)
            get = lambda key: values.get(key, [''])[0]
            fingerprint = get('fingerprint').replace(':', '').replace(' ', '').upper()
            port = int(get('port'))
            if uri.scheme != 'mobileftp' or uri.netloc != 'pair' or get('v') != '1':
                raise ValueError('Version ou type de QR non reconnu.')
            if get('expires'):
                try:
                    expired = int(get('expires')) <= int(time.time())
                except ValueError:
                    expired = True
                if expired:
                    raise ValueError('Ce code QR a expiré ou sa date est invalide. Régénère-le depuis le compagnon PC.')
            if get('host'):
                if 1 <= port <= 65535:
                    if not (get('username') and get('password')):
                        raise ValueError('Le QR ne contient pas tous les paramètres de connexion.')
            if get('ftps') != '1' or len(fingerprint) != 64:
                raise ValueError('Le QR doit utiliser FTPS et contenir une empreinte SHA-256 valide.')
            self.host.set(get('host'))
            self.port.set(str(port))
            self.username.set(get('username'))
            self.password.set(get('password'))
            self.read_only.set(get('writable') != '1')
            key = f'{get('host')}:{port}'
            known = self.load_known_servers()
            known[key] = fingerprint
            STATE_DIR.mkdir(parents=True, exist_ok=True)
            KNOWN_SERVERS_FILE.write_text(json.dumps(known, indent=2), 'utf-8')
            self.log(f'QR MobileFTP importé : connexion FTPS épinglée à {key}.')
            self.refresh_files()
            return
        except Exception as exc:
            messagebox.showerror('Lecture du QR MobileFTP', str(exc))

    def make_ui(self):
        root = ttk.Frame(self, padding=16)
        root.pack(fill='both', expand=True)
        ttk.Label(root, text='MobileFTP — Compagnon v1.9.1', font=('Segoe UI', 17, 'bold')).pack(anchor='w')
        ttk.Label(root, text='Développé par ADIHA Aquilas Angelo').pack(anchor='w')
        ttk.Label(root, text='Connexion directe et synchronisation FTPS avec le téléphone.').pack(anchor='w', pady=(0, 12))

        notebook = ttk.Notebook(root)
        self.notebook = notebook
        notebook.pack(fill='both', expand=True)
        phone_tab = ttk.Frame(notebook, padding=8)
        remote_tab = ttk.Frame(notebook, padding=8)
        self.remote_tab = remote_tab
        pc_tab = ttk.Frame(notebook, padding=8)
        library_tab = ttk.Frame(notebook, padding=8)
        self.library_tab = library_tab
        history_tab = ttk.Frame(notebook, padding=8)
        notebook.add(phone_tab, text='Connexion Android')
        notebook.add(remote_tab, text='Fichiers du téléphone')
        notebook.add(pc_tab, text='Serveur PC')
        notebook.add(library_tab, text='Fichiers synchronisés')
        notebook.add(history_tab, text='Historique des transferts')
        try:
            from remote_ui import RemoteTab
            notebook.add(RemoteTab(notebook, STATE_DIR, available_windows_drives), text='À distance')
        except ImportError as exc:
            self.log(f'Transfert à distance indisponible (dépendance manquante : {exc.name}).')
        notebook.bind('<<NotebookTabChanged>>', self.on_tab_changed)

        form = ttk.Frame(phone_tab)
        form.pack(fill='x')
        fields = [('Adresse IP de l’appareil distant', self.host), ('Port', self.port), ('Identifiant', self.username), ('Mot de passe', self.password)]
        for row, (label, var) in enumerate(fields):
            ttk.Label(form, text=label).grid(row=row, column=0, sticky='w', pady=4)
            entry = ttk.Entry(form, textvariable=var, width=55, show='•' if label == 'Mot de passe' else '')
            entry.grid(row=row, column=1, sticky='ew', padx=(10, 0), pady=4)
        form.columnconfigure(1, weight=1)
        ws = ttk.Frame(phone_tab)
        ws.pack(fill='x', pady=8)
        ttk.Label(ws, text='Dossier PC à parcourir (les dossiers non vides sont acceptés)').pack(anchor='w')
        ttk.Entry(ws, textvariable=self.workspace).pack(side='left', fill='x', expand=True, pady=4)
        ttk.Button(ws, text='Choisir…', command=self.choose_workspace).pack(side='left', padx=(8, 0))
        ttk.Button(ws, text='Ouvrir les copies', command=self.open_managed_workspace).pack(side='left', padx=(8, 0))
        ttk.Label(phone_tab, text='Après l’appairage unique, utilise l’explorateur séparé pour parcourir le téléphone et synchroniser les fichiers.', wraplength=900).pack(anchor='w', pady=(0, 4))
        ttk.Button(phone_tab, text='Ouvrir les fichiers du téléphone', command=self.open_remote_files).pack(anchor='w', pady=(0, 8))
        pc_server = ttk.LabelFrame(pc_tab, text='Accès Android aux fichiers du PC (FTPS)', padding=8)
        pc_server.pack(fill='x', pady=(2, 8))
        credentials_row = ttk.Frame(pc_server)
        credentials_row.pack(fill='x')
        ttk.Label(credentials_row, text='Port :').pack(side='left')
        ttk.Entry(credentials_row, textvariable=self.pc_ftp_port, width=8).pack(side='left', padx=(4, 12))
        ttk.Label(credentials_row, text='Utilisateur : mobile').pack(side='left', padx=(0, 12))
        ttk.Label(credentials_row, text='Mot de passe :').pack(side='left')
        self.pc_password_entry = ttk.Entry(credentials_row, textvariable=self.pc_ftp_password, width=22, show='•')
        self.pc_password_entry.pack(side='left', padx=4)
        ttk.Checkbutton(credentials_row, text='Afficher', variable=self.pc_password_visible, command=self.toggle_pc_password_visibility).pack(side='left', padx=4)
        server_actions = ttk.Frame(pc_server)
        server_actions.pack(fill='x', pady=(4, 0))
        ttk.Button(server_actions, text='Nouveau mot de passe', command=self.new_pc_server_password).pack(side='left')
        self.pc_server_button = ttk.Button(server_actions, text='Démarrer le serveur PC', command=self.toggle_pc_server)
        self.pc_server_button.pack(side='left', padx=(8, 0))
        ttk.Checkbutton(pc_server, text='Parcourir tous les dossiers et disques du PC (racine /C, /D…)', variable=self.pc_all_drives).pack(anchor='w', pady=(6, 0))
        root_row = ttk.Frame(pc_server)
        root_row.pack(fill='x', pady=(3, 0))
        ttk.Label(root_row, text='Dossier autorisé :').pack(side='left')
        root_entry = ttk.Entry(root_row, textvariable=self.pc_ftp_root)
        root_entry.pack(side='left', fill='x', expand=True, padx=6)
        ttk.Button(root_row, text='Choisir…', command=self.choose_pc_ftp_root).pack(side='right')
        ttk.Checkbutton(pc_server, text='Autoriser aussi l’écriture directe sur les disques PC (risqué, désactivé par défaut)', variable=self.pc_ftp_writable).pack(anchor='w', pady=(5, 0))
        ttk.Label(pc_server, textvariable=self.pc_server_status, wraplength=1100, justify='left').pack(anchor='w', fill='x', pady=(6, 0))
        self.pc_qr_button = ttk.Button(pc_server, text='Afficher le QR d’appairage', command=self.show_pc_pair_qr, state='disabled')
        self.pc_qr_button.pack(anchor='w', pady=(5, 0))
        ttk.Label(pc_server, textvariable=self.pc_pair_status, wraplength=1100, justify='left').pack(anchor='w', fill='x', pady=(3, 0))
        ttk.Label(pc_server, text='En mode tous les disques, /C, /D… sont en lecture seule. Envoie les fichiers du téléphone dans /MobileFTP-Copies : ce dossier est isolé et purgé après 30 jours.', wraplength=1100, justify='left').pack(anchor='w', fill='x', pady=(3, 0))
        device_actions = ttk.Frame(phone_tab)
        device_actions.pack(fill='x', pady=(0, 4))
        ttk.Button(device_actions, text='Importer un QR d’appareil distant', command=self.import_pairing_qr_image).pack(side='left')
        ttk.Button(device_actions, text='Ouvrir les paramètres Wi-Fi', command=self.open_wifi_settings).pack(side='left', padx=6)
        ttk.Checkbutton(phone_tab, text='Le serveur distant est en lecture seule (téléchargement uniquement)', variable=self.read_only).pack(anchor='w', pady=3)
        ttk.Label(phone_tab, text='Les fichiers choisis sont copiés dans un espace MobileFTP séparé. Les originaux restent intacts. Pour synchroniser dans les deux sens, désactive la lecture seule sur Android et ici.', wraplength=900).pack(anchor='w', pady=(2, 6))
        ttk.Label(remote_tab, text='Fichiers accessibles sur le téléphone', font=('Segoe UI', 12, 'bold')).pack(anchor='w', pady=(0, 4))
        actions = ttk.Frame(remote_tab)
        actions.pack(fill='x', pady=3)
        self.scan_button = ttk.Button(actions, text='Lister les fichiers', command=self.refresh_files)
        self.scan_button.pack(side='left')
        ttk.Button(actions, text='Tout sélectionner', command=(lambda: self.select_all(True))).pack(side='left', padx=5)
        ttk.Button(actions, text='Tout désélectionner', command=(lambda: self.select_all(False))).pack(side='left')
        self.delete_remote_button = ttk.Button(actions, text='Supprimer sur Android', command=self.delete_selected_remote, state='disabled')
        self.delete_remote_button.pack(side='left', padx=6)
        ttk.Button(actions, text='Réinitialiser l’appairage TLS', command=self.forget_pairing).pack(side='right')
        filter_row = ttk.Frame(remote_tab)
        filter_row.pack(fill='x', pady=(0, 4))
        ttk.Label(filter_row, text='Rechercher dans la liste :').pack(side='left')
        ttk.Entry(filter_row, textvariable=self.file_filter).pack(side='left', fill='x', expand=True, padx=(8, 0))
        sync_actions = ttk.Frame(remote_tab)
        sync_actions.pack(fill='x', pady=(0, 4))
        self.sync_button = ttk.Button(sync_actions, text='Synchroniser la sélection', command=self.start_sync)
        self.sync_button.pack(side='left')
        self.new_selection_button = ttk.Button(sync_actions, text='Nouvelle sélection', command=self.clear_sync_selection, state='disabled')
        self.new_selection_button.pack(side='left', padx=(8, 0))
        self.stop_button = ttk.Button(sync_actions, text='Arrêter la synchronisation', command=self.stop_sync, state='disabled')
        self.stop_button.pack(side='left', padx=8)
        self.resume_button = ttk.Button(sync_actions, text='Reprendre la synchronisation', command=self.resume_sync, state='disabled')
        self.resume_button.pack(side='left', padx=(0, 8))
        self.sync_progress_frame = ttk.Frame(sync_actions)
        self.sync_progress_frame.pack(side='left', fill='x', expand=True, padx=(8, 0))
        ttk.Label(self.sync_progress_frame, textvariable=self.sync_progress_status).pack(side='left', padx=(0, 8))
        self.sync_progress = ttk.Progressbar(self.sync_progress_frame, mode='indeterminate', maximum=100)
        self.sync_progress.pack(side='left', fill='x', expand=True, pady=(2, 4))
        ttk.Label(remote_tab, text='Journal', font=('Segoe UI', 9, 'bold')).pack(anchor='w', pady=(3, 0))
        ttk.Label(remote_tab, textvariable=self.scan_status, wraplength=1000).pack(anchor='w', pady=(1, 0))
        self.logbox = tk.Text(remote_tab, height=3, state='disabled', wrap='word')
        self.logbox.pack(fill='x', pady=(2, 4))
        tree_frame = ttk.Frame(remote_tab)
        tree_frame.pack(fill='both', expand=True, pady=(4, 4))
        self.file_tree = ttk.Treeview(tree_frame, columns=('choix', 'pc', 'android'), show='tree headings', selectmode='browse')
        self.file_tree.heading('#0', text='Dossier / fichier')
        self.file_tree.heading('choix', text='Synchroniser')
        self.file_tree.heading('pc', text='Sur le PC')
        self.file_tree.heading('android', text='Distant')
        self.file_tree.column('#0', width=460, stretch=True)
        self.file_tree.column('choix', width=100, anchor='center', stretch=False)
        self.file_tree.column('pc', width=100, anchor='center', stretch=False)
        self.file_tree.column('android', width=100, anchor='center', stretch=False)
        scrollbar = ttk.Scrollbar(tree_frame, orient='vertical', command=self.file_tree.yview)
        hscrollbar = ttk.Scrollbar(tree_frame, orient='horizontal', command=self.file_tree.xview)
        self.file_tree.configure(yscrollcommand=scrollbar.set, xscrollcommand=hscrollbar.set)
        self.file_tree.grid(row=0, column=0, sticky='nsew')
        scrollbar.grid(row=0, column=1, sticky='ns')
        hscrollbar.grid(row=1, column=0, sticky='ew')
        tree_frame.rowconfigure(0, weight=1)
        tree_frame.columnconfigure(0, weight=1)
        self.file_tree.bind('<Double-1>', self.open_or_toggle_selection)
        ttk.Label(library_tab, text='Copies synchronisées sur ce PC', font=('Segoe UI', 12, 'bold')).pack(anchor='w')
        ttk.Label(
            library_tab,
            text='Double-clique sur un fichier pour l’ouvrir. Les copies se trouvent dans le dossier MobileFTP dédié.',
            wraplength=900
        ).pack(anchor='w', pady=(2, 6))
        ttk.Label(library_tab, textvariable=self.library_status, wraplength=900).pack(anchor='w', pady=(0, 4))
        library_actions = ttk.Frame(library_tab)
        library_actions.pack(fill='x', pady=(0, 4))
        ttk.Button(library_actions, text='Actualiser', command=self.refresh_library).pack(side='left')
        ttk.Button(library_actions, text='Ouvrir', command=self.open_selected_library_file).pack(side='left', padx=5)
        ttk.Button(library_actions, text='Afficher dans le dossier', command=self.reveal_selected_library_file).pack(side='left')
        ttk.Button(library_actions, text='Supprimer la copie PC', command=self.delete_selected_library_file).pack(side='left', padx=5)
        library_frame = ttk.Frame(library_tab)
        library_frame.pack(fill='both', expand=True)
        self.library_tree = ttk.Treeview(library_frame, columns=('taille', 'date'), show='tree headings', selectmode='browse')
        self.library_tree.heading('#0', text='Fichier synchronisé')
        self.library_tree.heading('taille', text='Taille')
        self.library_tree.heading('date', text='Modifié le')
        self.library_tree.column('#0', width=600, stretch=True)
        self.library_tree.column('taille', width=110, anchor='e', stretch=False)
        self.library_tree.column('date', width=180, anchor='center', stretch=False)
        library_scroll = ttk.Scrollbar(library_frame, orient='vertical', command=self.library_tree.yview)
        library_xscroll = ttk.Scrollbar(library_frame, orient='horizontal', command=self.library_tree.xview)
        self.library_tree.configure(yscrollcommand=library_scroll.set, xscrollcommand=library_xscroll.set)
        self.library_tree.grid(row=0, column=0, sticky='nsew')
        library_scroll.grid(row=0, column=1, sticky='ns')
        library_xscroll.grid(row=1, column=0, sticky='ew')
        library_frame.rowconfigure(0, weight=1)
        library_frame.columnconfigure(0, weight=1)
        self.library_tree.bind('<Double-1>', lambda _event: self.open_selected_library_file())
        ttk.Label(history_tab, text='Historique des transferts', font=('Segoe UI', 12, 'bold')).pack(anchor='w')
        ttk.Label(history_tab, text='Les envois et réceptions terminés sont conservés localement sur ce PC.', wraplength=900).pack(anchor='w', pady=(2, 6))
        ttk.Label(history_tab, textvariable=self.history_status, wraplength=900).pack(anchor='w', pady=(0, 4))
        ttk.Button(history_tab, text='Actualiser', command=self.refresh_transfer_history).pack(anchor='w', pady=(0, 4))
        history_frame = ttk.Frame(history_tab)
        history_frame.pack(fill='both', expand=True)
        self.history_tree = ttk.Treeview(history_frame, columns=('date', 'direction', 'taille', 'status', 'sha256'), show='tree headings', selectmode='browse')
        self.history_tree.heading('#0', text='Fichier')
        self.history_tree.heading('date', text='Date')
        self.history_tree.heading('direction', text='Sens')
        self.history_tree.heading('taille', text='Taille')
        self.history_tree.heading('status', text='Résultat')
        self.history_tree.heading('sha256', text='SHA-256')
        self.history_tree.column('#0', width=430, stretch=True)
        self.history_tree.column('date', width=155, anchor='center', stretch=False)
        self.history_tree.column('direction', width=130, anchor='center', stretch=False)
        self.history_tree.column('taille', width=110, anchor='e', stretch=False)
        self.history_tree.column('status', width=100, anchor='center', stretch=False)
        self.history_tree.column('sha256', width=410, anchor='w', stretch=False)
        history_scroll = ttk.Scrollbar(history_frame, orient='vertical', command=self.history_tree.yview)
        history_xscroll = ttk.Scrollbar(history_frame, orient='horizontal', command=self.history_tree.xview)
        self.history_tree.configure(yscrollcommand=history_scroll.set, xscrollcommand=history_xscroll.set)
        self.history_tree.pack(side='left', fill='both', expand=True)
        history_scroll.pack(side='right', fill='y')
        history_xscroll.pack(side='bottom', fill='x')
        self.file_tree.bind('<Button-1>', self.on_file_tree_click)
        self.file_filter.trace_add('write', lambda *_args: self.apply_file_filter())
        self.read_only.trace_add('write', lambda *_args: self.update_remote_delete_state())

    def choose_workspace(self):
        selected = filedialog.askdirectory(title='Choisir un dossier PC à parcourir')
        if selected:
            self.workspace.set(selected)
            self.selected_files = None
            self.file_tree.delete(*self.file_tree.get_children())

    def open_remote_files(self):
        """Open the dedicated Android explorer and begin listing."""
        self.notebook.select(self.remote_tab)
        self.after_idle(self.refresh_files)

    def choose_pc_ftp_root(self):
        if self.ftp_server:
            messagebox.showinfo('Serveur FTPS', 'Arrête le serveur avant de changer le dossier partagé.')
            return
        selected = filedialog.askdirectory(title='Choisir la racine de fichiers visible sur Android', initialdir=self.pc_ftp_root.get() or str(Path.home()))
        if selected:
            self.pc_ftp_root.set(selected)

    def open_managed_workspace(self):
        path = Path(self.workspace.get()).expanduser().resolve() / MANAGED_WORKSPACE
        path.mkdir(parents=True, exist_ok=True)
        try:
            if sys.platform == 'win32':
                os.startfile(path)
                return
            if sys.platform == 'darwin':
                subprocess.Popen(['open', str(path)])
                return
            subprocess.Popen(['xdg-open', str(path)])
            return
        except Exception as exc:
            messagebox.showerror('Dossier de travail', str(exc))

    def connection_args(self):
        host = self.host.get().strip().strip('[]')
        try:
            port = int(self.port.get().strip())
        except (TypeError, ValueError) as exc:
            raise ValueError('Le port doit être un nombre entre 1 et 65535.') from exc
        if not host or not 1 <= port <= 65535:
            raise ValueError('Saisis une adresse IP et un port valides.')
        try:
            ipaddress.ip_address(host)
        except ValueError as exc:
            raise ValueError('Saisis l’adresse IP locale affichée dans le téléphone.') from exc
        username = self.username.get().strip()
        password = self.password.get()
        if not username or not password or username.casefold() == 'anonymous':
            raise ValueError('Connexion anonyme détectée : connecte d’abord Android au PC une fois pour remplir les identifiants automatiquement, ou saisis les identifiants FTPS du téléphone.')
        source_folder = Path(self.workspace.get()).expanduser().resolve()
        return host, port, username, password, source_folder, self.read_only.get()

    def paired_fingerprint(self, host, port):
        return self.load_known_servers().get(f'{host}:{port}')

    def refresh_files(self):
        if self.scan_button and str(self.scan_button['state']) == 'disabled':
            return
        try:
            args = self.connection_args()
        except Exception as exc:
            self.scan_status.set(f'Listage non démarré : {exc}')
            self.log(f'Listage non démarré : {exc}')
            messagebox.showerror('Paramètres invalides', str(exc))
            return
        self.scan_button.configure(state='disabled')
        self.scan_status.set('Connexion FTPS…')
        self.log('Listage demandé. Connexion FTPS au téléphone…')
        fingerprint = self.paired_fingerprint(args[0], args[1])
        if not fingerprint:
            key = f'{args[0]}:{args[1]}'
            self.log('Premier appairage : découverte FTPS avant l’envoi des identifiants…')
            threading.Thread(target=self.run_pair, args=(key, args, 'scan'), daemon=True).start()
            return
        self.log('Lecture des listes PC et Android…')
        threading.Thread(target=self.run_scan, args=(*args, fingerprint), daemon=True).start()

    def run_scan(self, host, port, username, password, source_folder, read_only, fingerprint):
        self.ui_events.put(('scan-progress', 'Connexion au téléphone, lecture des dossiers…'))
        try:
            source, managed, remote = SyncEngine(self.log).scan(host, port, username, password, fingerprint, source_folder)
            self.ui_events.put(('scan', (source, managed, remote)))
            self.ui_events.put(('scan-finished', f'Listage terminé : {len(remote)} fichier(s) Android.'))
        except Exception as exc:
            self.ui_events.put(('scan-error', str(exc)))
        finally:
            self.ui_events.put(('scan-idle', None))

    def populate_files(self, source, managed, remote):
        self.file_tree.delete(*self.file_tree.get_children())
        self.item_to_path.clear()
        self.folder_descendants.clear()
        self._item_parents = {}
        self._tree_item_order = []
        self._tree_item_paths = {}
        paths = set(source) | set(managed) | set(remote)
        self._remote_paths = set(remote)
        # Require an explicit selection before sync or destructive remote actions.
        self.selected_files = set()
        folders = {'': ''}
        file_iids = {}
        def ensure_folder(path):
            if path in folders:
                return folders[path]
            parent_path = str(PurePosixPath(path).parent)
            if parent_path == '.':
                parent_path = ''
            parent_iid = ensure_folder(parent_path)
            name = PurePosixPath(path).name
            iid = self.file_tree.insert(parent_iid, 'end', text=name, values=('☐', '', ''), open=False)
            folders[path] = iid
            self._item_parents[iid] = parent_iid
            self._tree_item_order.append(iid)
            self._tree_item_paths[iid] = path
            return iid

        for rel in sorted(paths):
            parent_path = str(PurePosixPath(rel).parent)
            if parent_path == '.':
                parent_path = ''
            parent_iid = ensure_folder(parent_path)
            iid = self.file_tree.insert(parent_iid, 'end', text=PurePosixPath(rel).name, values=('☐', 'Source + copie' if rel in source and rel in managed else 'Source' if rel in source else 'Copie' if rel in managed else '—', 'Oui' if rel in remote else '—'), tags=('fichier',))
            file_iids[rel] = iid
            self.item_to_path[iid] = rel
            self._item_parents[iid] = parent_iid
            self._tree_item_order.append(iid)
            self._tree_item_paths[iid] = rel
        for folder_path, folder_iid in folders.items():
            if folder_path:
                self.folder_descendants[folder_iid] = {p for p in paths if p.startswith(folder_path + '/')}
        self._file_iids = file_iids
        self.update_selection_marks()
        self.apply_file_filter()
        self.log(f'{len(source)} fichier(s) source PC, {len(managed)} copie(s) de travail, {len(remote)} fichier(s) Android.')
        self.update_remote_delete_state()

    def apply_file_filter(self):
        if not self.file_tree or not hasattr(self, '_tree_item_order'):
            return
        query = self.file_filter.get().strip().casefold()
        visible = set()
        for relative, iid in getattr(self, '_file_iids', {}).items():
            if not query or query in relative.casefold():
                current = iid
                while current:
                    visible.add(current)
                    current = self.file_tree.parent(current) or self._item_parents.get(current, '')
        # Reattach parent folders before their visible children and keep the original sort.
        for iid in self._tree_item_order:
            if iid in visible:
                parent = self._item_parents.get(iid, '')
                self.file_tree.move(iid, parent, 'end')
            else:
                self.file_tree.detach(iid)

    def toggle_selection(self, event):
        iid = self.file_tree.identify_row(event.y)
        if not iid:
            return
        file_path = self.item_to_path.get(iid)
        targets = {file_path} if file_path else self.folder_descendants.get(iid, set())
        if not targets:
            return
        if targets.issubset(self.selected_files):
            self.selected_files.difference_update(targets)
        else:
            self.selected_files.update(targets)
        self.update_selection_marks()

    def on_file_tree_click(self, event):
        # The Synchroniser column is an actual one-click checkbox.
        if self.file_tree.identify_column(event.x) == '#1' and self.file_tree.identify_row(event.y):
            self.toggle_selection(event)
            return 'break'
        return None

    def open_or_toggle_selection(self, event):
        '''Open a synchronized local copy on double-click; otherwise keep selection behavior.'''

        if self.file_tree.identify_column(event.x) == '#1':
            return
        iid = self.file_tree.identify_row(event.y)
        relative = self.item_to_path.get(iid)
        if not relative:
            self.toggle_selection(event)
            return
        workspace = Path(self.workspace.get()).expanduser().resolve()
        candidates = workspace / MANAGED_WORKSPACE / Path(*PurePosixPath(relative).parts), workspace / Path(*PurePosixPath(relative).parts)
        local_file = next((candidate for candidate in candidates if candidate.is_file()), None)
        if local_file is None:
            self.toggle_selection(event)
            self.scan_status.set(f'{relative} est sélectionné. Clique sur « Synchroniser la sélection » pour créer une copie PC avant de l’ouvrir ou de le modifier.')
            self.log(f'Copie PC absente pour {relative} : synchronise ce fichier avant son ouverture.')
            return
        try:
            if sys.platform == 'win32':
                os.startfile(local_file)
                return
            if sys.platform == 'darwin':
                subprocess.Popen(['open', str(local_file)])
                return
            subprocess.Popen(['xdg-open', str(local_file)])
            return
        except Exception as exc:
            self.log(f'Ouverture impossible ({local_file.name}) : {exc}')

    def update_selection_marks(self):
        for rel, iid in getattr(self, '_file_iids', {}).items():
            values = list(self.file_tree.item(iid, 'values'))
            values[0] = '☑' if rel in self.selected_files else '☐'
            self.file_tree.item(iid, values=values)
        for iid, paths in self.folder_descendants.items():
            values = list(self.file_tree.item(iid, 'values'))
            values[0] = '☑' if paths and paths.issubset(self.selected_files) else '☐'
            self.file_tree.item(iid, values=values)
        self.update_remote_delete_state()

    def update_remote_delete_state(self):
        if not self.delete_remote_button:
            return
        selected = set(self.selected_files or ()) & self._remote_paths
        enabled = bool(selected) and not self.read_only.get()
        self.delete_remote_button.configure(state='normal' if enabled else 'disabled')

    def select_all(self, enabled):
        if self.selected_files is None:
            return
        if enabled:
            self.selected_files = set(getattr(self, '_file_iids', {}))
        else:
            self.selected_files.clear()
        self.update_selection_marks()

    def delete_selected_remote(self):
        try:
            args = self.connection_args()
            if args[-1]:
                raise ValueError('Le serveur distant est en lecture seule. Désactive ce mode sur Android et redémarre le serveur pour autoriser la suppression.')
            selected = set(self.selected_files or ()) & self._remote_paths
            if not selected:
                raise ValueError('Sélectionne d’abord un ou plusieurs fichiers Android dans la liste.')
            fingerprint = self.paired_fingerprint(args[0], args[1])
            if not fingerprint:
                raise ValueError('Appaire d’abord le téléphone, puis reliste les fichiers avant de les supprimer.')
        except Exception as exc:
            messagebox.showerror('Suppression sur Android', str(exc))
            return
        if not self.confirm_remote_delete(sorted(selected)):
            return
        self.delete_remote_button.configure(state='disabled')
        self.scan_status.set(f'Suppression de {len(selected)} fichier(s) sur Android…')
        threading.Thread(target=self.run_remote_delete, args=(*args, fingerprint, selected), daemon=True).start()

    def confirm_remote_delete(self, paths):
        dialog = tk.Toplevel(self)
        dialog.title('Confirmer la suppression sur Android')
        dialog.transient(self)
        dialog.resizable(True, True)
        width = min(760, max(520, self.winfo_screenwidth() - 100))
        height = min(520, max(360, self.winfo_screenheight() - 140))
        x = max(0, (self.winfo_screenwidth() - width) // 2)
        y = max(0, (self.winfo_screenheight() - height) // 2)
        dialog.geometry(f'{width}x{height}+{x}+{y}')
        dialog.minsize(min(500, width), min(340, height))
        result = {'confirmed': False}

        body = ttk.Frame(dialog, padding=14)
        body.pack(fill='both', expand=True)
        ttk.Label(
            body,
            text=f'Supprimer définitivement {len(paths)} fichier(s) du téléphone ? Cette action est irréversible.',
            wraplength=width - 40
        ).pack(anchor='w', pady=(0, 10))
        listing = ttk.Frame(body)
        listing.pack(fill='both', expand=True)
        text = tk.Text(listing, wrap='none', height=12)
        vertical = ttk.Scrollbar(listing, orient='vertical', command=text.yview)
        horizontal = ttk.Scrollbar(listing, orient='horizontal', command=text.xview)
        text.configure(yscrollcommand=vertical.set, xscrollcommand=horizontal.set)
        text.grid(row=0, column=0, sticky='nsew')
        vertical.grid(row=0, column=1, sticky='ns')
        horizontal.grid(row=1, column=0, sticky='ew')
        listing.rowconfigure(0, weight=1)
        listing.columnconfigure(0, weight=1)
        text.insert('1.0', '\n'.join(paths))
        text.configure(state='disabled')

        buttons = ttk.Frame(body)
        buttons.pack(fill='x', pady=(10, 0))
        ttk.Button(buttons, text='Annuler', command=dialog.destroy).pack(side='right')

        def confirm():
            result['confirmed'] = True
            dialog.destroy()

        ttk.Button(buttons, text='Supprimer les fichiers', command=confirm).pack(side='right', padx=(0, 8))
        dialog.protocol('WM_DELETE_WINDOW', dialog.destroy)
        dialog.grab_set()
        dialog.focus_set()
        self.wait_window(dialog)
        return result['confirmed']

    def run_remote_delete(self, host, port, username, password, source_folder, read_only, fingerprint, selected):
        ftp = None
        try:
            ftp = SyncEngine(self.log).connect(host, port, username, password, fingerprint)
            deleted = []
            for relative in sorted(selected):
                ftp.delete(safe_remote_path(relative))
                deleted.append(relative)
                self.log(f'Supprimé sur Android : {relative}')
            self.ui_events.put(('remote-delete-finished', deleted))
        except Exception as exc:
            self.ui_events.put(('remote-delete-error', str(exc)))
        finally:
            if ftp:
                try:
                    ftp.quit()
                except Exception:
                    ftp.close()

    def managed_workspace(self):
        return Path(self.workspace.get()).expanduser().resolve() / MANAGED_WORKSPACE

    def on_tab_changed(self, _event=None):
        try:
            index = self.notebook.index(self.notebook.select())
        except tk.TclError:
            return
        if index == 3:
            self.refresh_library()
        elif index == 4:
            self.refresh_transfer_history()

    def refresh_transfer_history(self):
        if not self.history_tree:
            return
        self.history_tree.delete(*self.history_tree.get_children())
        try:
            records = json.loads(TRANSFER_HISTORY_FILE.read_text('utf-8'))
            if not isinstance(records, list):
                records = []
        except (OSError, json.JSONDecodeError):
            records = []
        records = list(reversed(records[-1000:]))
        for record in records:
            try:
                timestamp = datetime.fromisoformat(record.get('date', '')).astimezone().strftime('%Y-%m-%d %H:%M:%S')
            except (TypeError, ValueError):
                timestamp = 'Date inconnue'
            size = max(0, int(record.get('size', 0)))
            self.history_tree.insert(
                '', 'end', text=str(record.get('path', 'Fichier')),
                values=(timestamp, record.get('direction', '—'), f'{size:,} octets', record.get('status', 'Terminé'), record.get('sha256', ''))
            )
        self.history_status.set(f'{len(records)} transfert(s) récent(s) enregistré(s) sur ce PC.')

    def refresh_library(self):
        if not self.library_tree:
            return
        self.library_tree.delete(*self.library_tree.get_children())
        self.library_item_paths.clear()
        workspace = self.managed_workspace()
        marker = workspace / '.mobileftp-workspace'
        if not marker.is_file():
            self.library_status.set('Aucune copie synchronisée pour le moment.')
            return
        files = sorted((path for path in workspace.rglob('*') if path.is_file() and path != marker), key=lambda item: item.relative_to(workspace).as_posix().casefold())
        for path in files:
            relative = path.relative_to(workspace).as_posix()
            stat = path.stat()
            iid = self.library_tree.insert('', 'end', text=relative, values=(f'{stat.st_size:,} octets', datetime.fromtimestamp(stat.st_mtime).strftime('%Y-%m-%d %H:%M')))
            self.library_item_paths[iid] = path
        self.library_status.set(f'{len(files)} fichier(s) dans {workspace}. Double-clique pour ouvrir ; sélectionne une ligne pour afficher son dossier.')

    def selected_library_file(self):
        if not self.library_tree:
            return None
        selection = self.library_tree.selection()
        return self.library_item_paths.get(selection[0]) if selection else None

    @staticmethod
    def open_local_file(path: Path):
        if sys.platform == 'win32':
            os.startfile(path)
        elif sys.platform == 'darwin':
            subprocess.Popen(['open', str(path)])
        else:
            subprocess.Popen(['xdg-open', str(path)])

    def open_selected_library_file(self):
        path = self.selected_library_file()
        if not path:
            return
        try:
            self.open_local_file(path)
        except Exception as exc:
            messagebox.showerror('Ouverture du fichier', f'Impossible d’ouvrir {path.name} : {exc}')

    def reveal_selected_library_file(self):
        path = self.selected_library_file()
        if not path:
            return
        try:
            if sys.platform == 'win32':
                subprocess.Popen(['explorer.exe', f'/select,{path}'])
            elif sys.platform == 'darwin':
                subprocess.Popen(['open', '-R', str(path)])
            else:
                subprocess.Popen(['xdg-open', str(path.parent)])
        except Exception as exc:
            messagebox.showerror('Dossier du fichier', f'Impossible d’afficher le dossier : {exc}')

    def delete_selected_library_file(self):
        path = self.selected_library_file()
        if not path:
            return
        workspace = self.managed_workspace().resolve()
        try:
            path.resolve().relative_to(workspace)
        except ValueError:
            messagebox.showerror('Supprimer la copie PC', 'Ce fichier ne se trouve pas dans l’espace MobileFTP.')
            return
        if messagebox.askyesno('Supprimer la copie PC', f'Supprimer uniquement cette copie du PC ?\n\n{path.name}\n\nLe fichier source sur Android ne sera pas supprimé.'):
            path.unlink(missing_ok=True)
            self.refresh_library()

    def start_sync(self, selected_override=None):
        try:
            args = self.connection_args()
            host, port = args[0], args[1]
            if self.selected_files is None:
                raise ValueError('Clique d’abord sur « Lister les fichiers », puis choisis les éléments à synchroniser.')
            # A regular row click is an explicit choice too; checkboxes still allow
            # multi-selection and remain checked while the highlighted row is added.
            selected = set(selected_override) if selected_override is not None else set(self.selected_files)
            if selected_override is None:
                for iid in self.file_tree.selection():
                    relative = self.item_to_path.get(iid)
                    if relative:
                        selected.add(relative)
                    else:
                        selected.update(self.folder_descendants.get(iid, set()))
            self.selected_files = selected
            self.update_selection_marks()
            if not self.selected_files:
                raise ValueError('Clique sur un fichier ou coche sa case « Synchroniser » avant de lancer la synchronisation.')
        except Exception as exc:
            self.sync_progress_status.set('En attente : sélectionne un fichier.')
            messagebox.showerror('Paramètres invalides', str(exc))
            return
        known = self.load_known_servers()
        key = f'{host}:{port}'
        if key in known:
            self.log('Empreinte TLS enregistrée : connexion vérifiée.')
            self.launch_sync(args, known[key], selected)
            return
        self.log('Recherche du certificat FTPS… aucun identifiant FTP ne sera envoyé avant l’appairage.')
        threading.Thread(target=self.run_pair, args=(key, args, 'sync', selected), daemon=True).start()

    def resume_sync(self):
        selection = set(self.stopped_selection)
        if not selection:
            selection = set(self.selected_files or ())
        if not selection:
            self.sync_progress_status.set('Aucun fichier à reprendre. Choisis des fichiers puis synchronise la sélection.')
            return
        self.selected_files = set(selection)
        self.update_selection_marks()
        self.start_sync(selected_override=selection)

    def launch_sync(self, args, fingerprint, selected=None):
        selected = set(selected if selected is not None else (self.selected_files or ()))
        if self.sync_running:
            if self.sync_cancel.is_set():
                self._pending_sync_request = (args, fingerprint, selected)
                self.sync_progress_status.set('Prochain transfert en attente de la fin de l’arrêt…')
                # Keep the selection controls active while the interrupted FTP
                # operation closes. The queued selection can be replaced or
                # cleared without waiting for the worker thread to finish.
                self.sync_button.configure(state='normal')
                self.resume_button.configure(state='normal' if self.stopped_selection else 'disabled')
                self.new_selection_button.configure(state='normal')
                self.log(f'Prochaine synchronisation mise en attente : {len(selected)} élément(s).')
                return
            self.log('Une synchronisation est déjà en cours.')
            return
        self.sync_cancel = threading.Event()
        self.sync_running = True
        self.sync_generation += 1
        generation = self.sync_generation
        self.stopped_selection = set(selected)
        self.sync_button.configure(state='disabled')
        self.new_selection_button.configure(state='disabled')
        self.stop_button.configure(state='normal')
        self.resume_button.configure(state='disabled')
        self.sync_progress_status.set('Synchronisation en cours…')
        self.sync_progress.configure(mode='indeterminate', value=0)
        self.sync_progress.start(12)
        cancel_event = self.sync_cancel
        engine = SyncEngine(
            self.log,
            cancel_event,
            lambda index, count, path, direction, percent:
                self.report_sync_progress(generation, index, count, path, direction, percent),
        )
        # Publish the engine before the worker connects. This closes the small
        # race where Stop was clicked before run_sync exposed its FTP socket.
        self.sync_engine = engine
        threading.Thread(
            target=self.run_sync,
            args=(*args, fingerprint, selected, cancel_event, engine, generation),
            daemon=True
        ).start()

    def stop_sync(self):
        if not self.sync_running:
            self.sync_progress_status.set('Aucune synchronisation en cours.')
            return
        self.sync_cancel.set()
        self.stop_button.configure(state='disabled')
        self.sync_progress.stop()
        self.sync_progress.configure(mode='determinate', maximum=100)
        self.sync_button.configure(state='normal')
        self.new_selection_button.configure(state='normal')
        self.resume_button.configure(state='normal' if self.stopped_selection else 'disabled')
        self.sync_progress_status.set('Arrêt demandé. Tu peux choisir une nouvelle sélection ou préparer la reprise.')
        self.log('Arrêt demandé ; les commandes de sélection sont libérées. Une nouvelle synchronisation démarrera après la fermeture du transfert en cours.')
        engine = self.sync_engine
        if engine is not None:
            # Socket shutdown is non-blocking; do it before returning control so
            # the cancelled worker can leave its FTP operation immediately.
            engine.abort()

    def clear_sync_selection(self):
        if self.sync_running and not self.sync_cancel.is_set():
            return
        self.selected_files = set()
        self.stopped_selection = set()
        self._pending_sync_request = None
        self.update_selection_marks()
        if self.file_tree:
            self.file_tree.selection_remove(self.file_tree.selection())
        self.sync_button.configure(state='normal')
        self.resume_button.configure(state='normal' if self.stopped_selection else 'disabled')
        self.sync_progress_status.set('Sélection effacée. Choisis des fichiers puis lance la synchronisation.')

    def run_pair(self, key, args, action, selected=None):
        try:
            fingerprint = SyncEngine.discover_fingerprint(args[0], args[1])
            self.pair_requests.put((key, args, fingerprint, action, selected))
            return
        except Exception as exc:
            self.ui_events.put(('pair-error', (action, str(exc))))

    def run_sync(self, host, port, username, password, folder, read_only, fingerprint, selected, cancel_event, engine=None, generation=None):
        succeeded = False
        cancelled = False
        error = None
        if engine is None:
            engine = SyncEngine(
                self.log,
                cancel_event,
                lambda index, count, path, direction, percent:
                    self.report_sync_progress(generation, index, count, path, direction, percent),
            )
        try:
            engine.sync(
                host, port, username, password, fingerprint, folder, read_only, selected
            )
            succeeded = True
        except SyncStopped as exc:
            cancelled = True
            self.log(str(exc))
        except Exception as exc:
            if cancel_event.is_set():
                # Closing the sockets on Stop can raise any I/O error: not a failure.
                cancelled = True
                self.log('Synchronisation arrêtée à la demande de l’utilisateur.')
            else:
                error = str(exc)
                self.log(f'Échec : {exc}')
        finally:
            self.ui_events.put(('sync-finished', {
                'succeeded': succeeded,
                'cancelled': cancelled or cancel_event.is_set(),
                'error': error,
                'generation': generation,
            }))

    def report_sync_progress(self, generation, index, count, path, direction, percent):
        self.ui_events.put(('sync-progress', (generation, index, count, path, direction, percent)))

    @staticmethod
    def load_known_servers():
        try:
            return json.loads(KNOWN_SERVERS_FILE.read_text('utf-8'))
        except (OSError, json.JSONDecodeError):
            return {}

    def forget_pairing(self):
        try:
            port = int(self.port.get())
            key = f'{self.host.get().strip()}:{port}'
            known = self.load_known_servers()
            known.pop(key, None)
            STATE_DIR.mkdir(parents=True, exist_ok=True)
            KNOWN_SERVERS_FILE.write_text(json.dumps(known, indent=2), 'utf-8')
            self.log(f'Appairage supprimé pour {key}.')
            return
        except Exception as exc:
            messagebox.showerror('Appairage', str(exc))

    def finish_sync(self, result):
        # A delayed completion from an older worker must never reset the controls
        # or progress belonging to a newer selection.
        if result.get('generation') != self.sync_generation:
            return
        # Release the controls before doing any optional UI refresh. A damaged or
        # temporarily unavailable workspace must never leave the app locked.
        self.sync_running = False
        self.sync_engine = None
        try:
            self.sync_progress.stop()
            self.sync_progress.configure(mode='determinate', maximum=100)
            self.sync_button.configure(state='normal')
            self.new_selection_button.configure(state='normal')
            self.stop_button.configure(state='disabled')
            self.resume_button.configure(state='disabled')
        except tk.TclError:
            return
        if result.get('succeeded'):
            self.stopped_selection = set()
            self.sync_progress.configure(value=100)
            self.sync_progress_status.set('Synchronisation terminée.')
            try:
                self.refresh_library()
                count = len(self.library_item_paths)
                self.sync_progress_status.set(f'Terminée : {count} fichier(s) disponible(s).')
                self.library_status.set(f'Synchronisation terminée : {count} fichier(s) disponible(s) dans la liste.')
                self.notebook.select(self.library_tab)
            except Exception as exc:
                self.sync_progress_status.set('Synchronisation terminée ; actualisation de la liste impossible.')
                self.log(f'Synchronisation terminée, mais la liste des copies n’a pas pu être actualisée : {exc}')
        elif result.get('cancelled'):
            self.new_selection_button.configure(state='normal')
            self.resume_button.configure(state='normal')
            self.sync_button.configure(state='normal')
            self.sync_progress_status.set('Synchronisation arrêtée. Tu peux choisir d’autres fichiers ou reprendre cette sélection.')
        else:
            detail = result.get('error')
            self.sync_progress_status.set(f'Échec : {detail}' if detail else 'Échec : consulte le journal.')
            self.new_selection_button.configure(state='normal')
            self.resume_button.configure(state='normal')
            self.sync_button.configure(state='normal')

        pending = self._pending_sync_request
        self._pending_sync_request = None
        if pending:
            args, fingerprint, selected = pending
            self.selected_files = set(selected)
            self.update_selection_marks()
            self.sync_progress_status.set('Arrêt terminé. Démarrage du transfert suivant…')
            self.launch_sync(args, fingerprint, selected)

    def log(self, message):
        self.messages.put(message)

    def run_retention(self):
        try:
            workspace = Path(self.workspace.get()).expanduser() / MANAGED_WORKSPACE
            if workspace.exists() and (workspace / '.mobileftp-workspace').exists():
                removed = SyncEngine.purge_local(workspace)
                if removed:
                    self.log(f'Purge automatique : {removed} fichier(s) inactif(s) depuis plus de 30 jours.')
        except Exception as exc:
            self.log(f'Purge locale impossible : {exc}')
        self.after(86400000, self.run_retention)

    def drain_messages(self):
        try:
            self._drain_messages_once()
        except Exception as exc:
            # A TclError must not end the loop either: without it, no
            # sync-finished event is processed and the buttons stay locked.
            # One malformed UI event should not stop the queue forever; otherwise
            # a sync-finished event can remain unprocessed and the button stays locked.
            try:
                self.logbox.configure(state='normal')
                self.logbox.insert('end', f'Erreur d’interface : {exc}\n')
                self.logbox.see('end')
                self.logbox.configure(state='disabled')
            except tk.TclError:
                return
        try:
            if self.winfo_exists():
                self.after(150, self.drain_messages)
        except tk.TclError:
            pass

    def _drain_messages_once(self):
        while True:
            try:
                message = self.messages.get_nowait()
            except queue.Empty:
                break
            self.logbox.configure(state='normal')
            self.logbox.insert('end', message + '\n')
            self.logbox.see('end')
            self.logbox.configure(state='disabled')
        while True:
            try:
                key, args, fingerprint, action, selected = self.pair_requests.get_nowait()
            except queue.Empty:
                break
            shown = ':'.join((fingerprint[i:i + 2] for i in range(0, len(fingerprint), 2)))
            accepted = messagebox.askyesno('Appairer le téléphone', f'Empreinte FTPS reçue :\n\n{shown}\n\nCompare-la à celle affichée dans MobileFTP sur Android. Les identifiants ne seront envoyés qu’après confirmation. Continuer ?')
            if accepted:
                known = self.load_known_servers()
                known[key] = fingerprint
                STATE_DIR.mkdir(parents=True, exist_ok=True)
                KNOWN_SERVERS_FILE.write_text(json.dumps(known, indent=2), 'utf-8')
                self.log(f'Téléphone appairé : {key}. Empreinte mémorisée.')
                if action == 'sync':
                    self.launch_sync(args, fingerprint, selected)
                else:
                    self.scan_status.set('Empreinte confirmée. Lecture des dossiers Android…')
                    threading.Thread(target=self.run_scan, args=(*args, fingerprint), daemon=True).start()
            else:
                self.log('Appairage annulé ; aucun mot de passe n’a été envoyé.')
                if action == 'scan':
                    self.scan_status.set('Appairage annulé.')
                    if self.scan_button:
                        self.scan_button.configure(state='normal')
        while True:
            try:
                kind, payload = self.ui_events.get_nowait()
            except queue.Empty:
                break
            if kind == 'sync-finished':
                self.finish_sync(payload)
                self.refresh_transfer_history()
            elif kind == 'sync-progress':
                if not self.sync_running or self.sync_cancel.is_set():
                    continue
                generation, index, count, path, direction, percent = payload
                if generation != self.sync_generation:
                    continue
                self.sync_progress.stop()
                self.sync_progress.configure(mode='determinate', maximum=100, value=percent)
                self.sync_progress_status.set(f'{index}/{count} · {direction} · {percent}% · {path}')
            elif kind == 'transfer-history-updated':
                if self.notebook.index(self.notebook.select()) == 4:
                    self.refresh_transfer_history()
            elif kind == 'remote-delete-finished':
                deleted = payload
                self.scan_status.set(f'Suppression terminée : {len(deleted)} fichier(s) supprimé(s) sur Android.')
                self.log(f'Suppression terminée sur Android : {len(deleted)} fichier(s).')
                self.refresh_files()
            elif kind == 'remote-delete-error':
                self.scan_status.set(f'Échec de la suppression distante : {payload}')
                self.log(f'Échec de la suppression distante : {payload}')
                messagebox.showerror('Suppression sur Android', payload)
                self.update_remote_delete_state()
                self.refresh_files()
            elif kind == 'scan':
                self.populate_files(*payload)
            elif kind == 'scan-finished':
                self.notebook.select(self.remote_tab)
                self.scan_status.set(payload)
                self.log(payload)
            elif kind == 'scan-idle':
                if self.scan_button:
                    self.scan_button.configure(state='normal')
            elif kind == 'scan-progress':
                self.scan_status.set(payload)
                self.log(payload)
            elif kind == 'scan-error':
                self.notebook.select(self.remote_tab)
                self.scan_status.set(f'Échec du listage : {payload}')
                self.log(f'Lecture des fichiers impossible : {payload}')
                messagebox.showerror('Listage des fichiers du téléphone', payload)
            elif kind == 'pair-error':
                action, error = payload
                self.log(f'Appairage impossible : {error}')
                if action == 'scan':
                    self.scan_status.set(f'Appairage impossible : {error}')
                    if self.scan_button:
                        self.scan_button.configure(state='normal')
                    messagebox.showerror('Appairage FTPS', error)
            elif kind == 'pc-server-error':
                self.ftp_server = None
                self.pc_server_status.set(f'Erreur du serveur : {payload}')
                self.pc_server_button.configure(text='Démarrer le serveur PC')
                self.pc_qr_button.configure(state='disabled')
if __name__ == '__main__':
    App().mainloop()
# WARNING: Decompyle incomplete
