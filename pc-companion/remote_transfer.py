"""Transfert à distance WebRTC (lecture seule côté partageur).

Le partageur (« host ») crée une invitation, voit la demande et l'accepte.
Le secret de l'invitation n'est jamais envoyé au serveur : il signe les
descriptions WebRTC (donc les empreintes DTLS), ce qui empêche un serveur
malveillant de s'intercaler.
"""
import asyncio
import base64
import hashlib
import hmac
import ipaddress
import json
import os
import secrets
import string
from pathlib import Path, PurePosixPath
from urllib.parse import urlparse

import websockets
from aiortc import RTCConfiguration, RTCIceServer, RTCPeerConnection, RTCSessionDescription

CHUNK = 16 * 1024
HIGH_WATER = 1024 * 1024
MAX_LIST = 2000
PREFIX = 'MFTP1.'


class RemoteError(Exception):
    pass


def encode_invite(server: str, session: str, secret: str) -> str:
    raw = json.dumps([server, session, secret], separators=(',', ':')).encode()
    return PREFIX + base64.urlsafe_b64encode(raw).decode().rstrip('=')


def decode_invite(text: str):
    text = ''.join(text.split())
    if not text.startswith(PREFIX):
        raise RemoteError('Ce code n’est pas une invitation MobileFTP.')
    body = text[len(PREFIX):]
    try:
        server, session, secret = json.loads(base64.urlsafe_b64decode(body + '=' * (-len(body) % 4)))
    except (ValueError, TypeError):
        raise RemoteError('Invitation illisible ou incomplète.') from None
    check_server_url(server)
    return server, session, secret


def check_server_url(url: str):
    parsed = urlparse(url.strip())
    host = parsed.hostname or ''
    local = host.lower() == 'localhost'
    if host:
        try:
            local = local or ipaddress.ip_address(host).is_private or ipaddress.ip_address(host).is_loopback
        except ValueError:
            pass
    if parsed.scheme != 'wss' and not (parsed.scheme == 'ws' and local):
        raise RemoteError('Utilise wss:// pour Internet. ws:// est réservé aux essais sur un réseau local.')
    if not host or parsed.path != '/ws':
        raise RemoteError('L’adresse doit contenir un hôte et se terminer par /ws.')


def sign(secret: str, label: str, value: str = '') -> str:
    return hmac.new(secret.encode(), f'{label}\n{value}'.encode(), hashlib.sha256).hexdigest()


def verify(secret: str, label: str, value: str, proof) -> bool:
    return hmac.compare_digest(sign(secret, label, value).encode(), str(proof).encode())


def rtc_config(ice: list) -> RTCConfiguration:
    return RTCConfiguration([RTCIceServer(**item) for item in ice])


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            digest.update(block)
    return digest.hexdigest()


def safe_name(name: str) -> str:
    name = ''.join('_' if c in '<>:"/\\|?*' or ord(c) < 32 else c for c in str(name)).strip(' .')
    stem = name.split('.')[0].upper()
    if stem in {'CON', 'PRN', 'AUX', 'NUL'} or (len(stem) == 4 and stem[:3] in ('COM', 'LPT') and stem[3] in string.digits):
        name = '_' + name
    return name[:180] or 'fichier'


class Share:
    """Ce que le partageur expose : des fichiers choisis, ou (option) des dossiers entiers."""

    def __init__(self, files=(), roots=None, excluded=()):
        self.roots = {name: Path(path).resolve() for name, path in (roots or {}).items()}
        self.excluded = [Path(p).resolve() for p in excluded]
        self.files = {}
        for item in files:
            path = Path(item).resolve()
            name = path.name
            number = 1
            while name in self.files:
                number += 1
                name = f'{path.stem} ({number}){path.suffix}'
            self.files[name] = path

    @property
    def full_access(self) -> bool:
        return bool(self.roots)

    def resolve(self, virtual: str) -> Path:
        if not self.full_access:
            if virtual not in self.files:
                raise RemoteError('Fichier non partagé.')
            return self.files[virtual]
        parts = PurePosixPath(virtual).parts
        if not parts or parts[0] not in self.roots or '..' in parts:
            raise RemoteError('Chemin non partagé.')
        root = self.roots[parts[0]]
        path = root.joinpath(*parts[1:]).resolve()
        if path != root and root not in path.parents:
            raise RemoteError('Chemin hors du dossier partagé.')
        if any(path == e or e in path.parents for e in self.excluded):
            raise RemoteError('Ce dossier est protégé.')
        return path

    def listing(self, virtual: str) -> list:
        if not self.full_access:
            return [{'name': n, 'path': n, 'dir': False, 'size': p.stat().st_size}
                    for n, p in self.files.items() if p.is_file()]
        if not virtual:
            return [{'name': n, 'path': n, 'dir': True, 'size': 0} for n in self.roots]
        entries = []
        with os.scandir(self.resolve(virtual)) as scan:
            for item in scan:
                try:
                    child = f'{virtual}/{item.name}'
                    self.resolve(child)
                    is_dir = item.is_dir()
                    if not is_dir and not item.is_file():
                        continue
                    entries.append({'name': item.name, 'path': child, 'dir': is_dir,
                                    'size': 0 if is_dir else item.stat().st_size})
                except (OSError, RemoteError):
                    continue
                if len(entries) >= MAX_LIST:
                    break
        return sorted(entries, key=lambda e: (not e['dir'], e['name'].casefold()))


class Signal:
    def __init__(self, socket):
        self.socket = socket

    async def send(self, **message):
        await self.socket.send(json.dumps(message))

    async def expect(self, *kinds, timeout=60):
        message = json.loads(await asyncio.wait_for(self.socket.recv(), timeout))
        if message.get('type') == 'error':
            raise RemoteError(message.get('message', 'Erreur du serveur.'))
        if message.get('type') == 'reject':
            raise RemoteError('Demande refusée par l’autre appareil.')
        if message.get('type') == 'peer-left':
            raise RemoteError('L’autre appareil s’est déconnecté.')
        if message.get('type') not in kinds:
            raise RemoteError('Réponse inattendue du serveur.')
        return message


async def drain(channel):
    """Attend que le tampon d'envoi se vide pour ne pas saturer la mémoire."""
    while channel.bufferedAmount > HIGH_WATER:
        if channel.readyState != 'open':
            break
        await asyncio.sleep(0.01)
    if channel.readyState != 'open':
        raise RemoteError('Connexion fermée.')


async def host_session(server: str, share: Share, *, on_invite, approve, log=lambda _t: None,
                       server_key: str = '', duration: int = 1800):
    """Partage jusqu'à la fin de « duration », au départ du destinataire ou à l'annulation."""
    check_server_url(server)
    secret = secrets.token_urlsafe(24)
    async with websockets.connect(server, max_size=1 << 17) as socket:
        signal = Signal(socket)
        await signal.send(type='create', key=server_key)
        created = await signal.expect('created')
        on_invite(encode_invite(server, created['session'], secret))
        request = await signal.expect('request', timeout=610)
        if not verify(secret, 'join', request.get('name', ''), request.get('proof')):
            await signal.send(type='reject')
            raise RemoteError('Demande rejetée : preuve d’invitation invalide.')
        if not await approve(request.get('name') or 'Appareil inconnu'):
            await signal.send(type='reject')
            log('Demande refusée.')
            return
        pc = RTCPeerConnection(rtc_config(created['ice']))
        closed = asyncio.Event()
        requests: asyncio.Queue = asyncio.Queue(maxsize=64)
        channel = pc.createDataChannel('mobileftp')

        @channel.on('message')
        def on_message(text):
            if isinstance(text, str) and len(text) < 8192:
                try:
                    requests.put_nowait(json.loads(text))
                except (ValueError, asyncio.QueueFull):
                    closed.set()

        @channel.on('close')
        def on_close():
            closed.set()

        @pc.on('connectionstatechange')
        def on_state():
            if pc.connectionState in ('failed', 'closed'):
                closed.set()

        try:
            await signal.send(type='accept')
            await pc.setLocalDescription(await pc.createOffer())
            sdp = pc.localDescription.sdp
            await signal.send(type='offer', sdp=sdp, proof=sign(secret, 'offer', sdp))
            answer = await signal.expect('answer')
            if not verify(secret, 'answer', answer['sdp'], answer.get('proof')):
                raise RemoteError('Réponse non authentifiée : connexion abandonnée.')
            await pc.setRemoteDescription(RTCSessionDescription(answer['sdp'], 'answer'))
            log('Destinataire accepté. Connexion en cours…')
            worker = asyncio.ensure_future(serve(channel, share, requests, log))
            stop = asyncio.ensure_future(closed.wait())
            try:
                done, _pending = await asyncio.wait({worker, stop}, timeout=duration,
                                                    return_when=asyncio.FIRST_COMPLETED)
            finally:
                # Aussi lors d'un arrêt demandé : aucune tâche ne doit continuer à envoyer.
                worker.cancel()
                stop.cancel()
                await asyncio.gather(worker, stop, return_exceptions=True)
            if worker in done and not worker.cancelled():
                error = worker.exception()
                if error and not closed.is_set():
                    raise error
            log('Partage terminé.' if done else 'Durée du partage écoulée.')
        finally:
            await pc.close()


async def serve(channel, share: Share, requests, log):
    hashes = {}
    while True:
        request = await requests.get()
        kind, path = request.get('type'), str(request.get('path', ''))
        try:
            if kind == 'bye':
                return
            if kind == 'list':
                entries = share.listing(path)
                # Découpé pour rester sous la taille maximale d'un message WebRTC.
                for start in range(0, max(1, len(entries)), 50):
                    await drain(channel)
                    channel.send(json.dumps({'type': 'entries', 'entries': entries[start:start + 50],
                                             'more': start + 50 < len(entries)}))
                continue
            source = share.resolve(path)
            if not source.is_file():
                raise RemoteError('Fichier introuvable.')
            state = source.stat()
            if kind == 'stat':
                key = (str(source), state.st_size, state.st_mtime_ns)
                if key not in hashes:
                    hashes[key] = await asyncio.to_thread(file_sha256, source)
                channel.send(json.dumps({'type': 'meta', 'size': state.st_size, 'sha256': hashes[key]}))
            elif kind == 'get':
                offset = int(request.get('offset', 0))
                if not 0 <= offset <= state.st_size:
                    raise RemoteError('Point de reprise invalide.')
                log(f'Envoi : {path}')
                with source.open('rb') as stream:
                    stream.seek(offset)
                    while block := stream.read(CHUNK):
                        await drain(channel)
                        channel.send(block)
                channel.send(json.dumps({'type': 'end'}))
        except RemoteError as exc:
            if channel.readyState != 'open':
                return
            channel.send(json.dumps({'type': 'error', 'message': str(exc)}))
        except (OSError, ValueError, TypeError):
            channel.send(json.dumps({'type': 'error', 'message': 'Lecture impossible.'}))


class Guest:
    """Destinataire : « async with Guest(code, nom) as guest: … »."""

    def __init__(self, invite: str, name: str):
        self.server, self.session, self.secret = decode_invite(invite)
        self.name = name[:60]
        self.inbox: asyncio.Queue = asyncio.Queue()
        self.closed = asyncio.Event()
        self.pc = None
        self.socket = None
        self.channel = None

    async def __aenter__(self):
        try:
            await self._connect()
        except BaseException:
            await self._close()
            raise
        return self

    async def _connect(self):
        self.socket = await websockets.connect(self.server, max_size=1 << 17)
        signal = Signal(self.socket)
        await signal.send(type='join', session=self.session, name=self.name,
                          proof=sign(self.secret, 'join', self.name))
        joined = await signal.expect('joined')
        await signal.expect('accept', timeout=300)
        offer = await signal.expect('offer')
        if not verify(self.secret, 'offer', offer['sdp'], offer.get('proof')):
            raise RemoteError('Offre non authentifiée : connexion abandonnée.')
        self.pc = RTCPeerConnection(rtc_config(joined['ice']))
        opened = asyncio.Event()

        @self.pc.on('datachannel')
        def on_channel(channel):
            self.channel = channel
            channel.on('message', self.inbox.put_nowait)
            channel.on('close', self._lost)
            opened.set()

        @self.pc.on('connectionstatechange')
        def on_state():
            if self.pc.connectionState in ('failed', 'closed'):
                self._lost()

        await self.pc.setRemoteDescription(RTCSessionDescription(offer['sdp'], 'offer'))
        await self.pc.setLocalDescription(await self.pc.createAnswer())
        sdp = self.pc.localDescription.sdp
        await signal.send(type='answer', sdp=sdp, proof=sign(self.secret, 'answer', sdp))
        try:
            await asyncio.wait_for(opened.wait(), 45)
        except asyncio.TimeoutError:
            raise RemoteError('Liaison impossible entre les deux réseaux (TURN nécessaire ?).') from None

    def _lost(self):
        self.closed.set()
        self.inbox.put_nowait(None)

    async def next_command(self, commands: asyncio.Queue):
        """Attend un ordre de l'interface, en détectant la fin du partage."""
        command = asyncio.ensure_future(commands.get())
        lost = asyncio.ensure_future(self.closed.wait())
        try:
            done, _pending = await asyncio.wait({command, lost}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            command.cancel()
            lost.cancel()
        if lost in done:
            raise RemoteError('Le partage est terminé ou la connexion est perdue.')
        return command.result()

    async def __aexit__(self, *_exc):
        if self.channel is not None and self.channel.readyState == 'open':
            self.channel.send(json.dumps({'type': 'bye'}))
            await asyncio.sleep(0.2)
        await self._close()

    async def _close(self):
        if self.pc is not None:
            await self.pc.close()
        if self.socket is not None:
            await self.socket.close()

    async def _next(self, timeout=120):
        message = await asyncio.wait_for(self.inbox.get(), timeout)
        if message is None:
            raise RemoteError('Connexion perdue. Demande une nouvelle invitation pour reprendre.')
        if isinstance(message, str):
            message = json.loads(message)
            if message.get('type') == 'error':
                raise RemoteError(message.get('message', 'Erreur distante.'))
        return message

    def _ask(self, **message):
        if self.channel.readyState != 'open':
            raise RemoteError('Connexion fermée.')
        self.channel.send(json.dumps(message))

    async def list(self, path: str = '') -> list:
        self._ask(type='list', path=path)
        entries = []
        while True:
            reply = await self._next()
            entries.extend(reply['entries'])
            if not reply.get('more'):
                return entries

    async def download(self, path: str, folder: Path, progress=lambda _done, _total: None) -> Path:
        folder = Path(folder)
        folder.mkdir(parents=True, exist_ok=True)
        self._ask(type='stat', path=path)
        meta = await self._next(timeout=1800)
        size, expected = int(meta['size']), str(meta['sha256'])
        if len(expected) != 64 or any(c not in string.hexdigits for c in expected):
            raise RemoteError('Empreinte reçue invalide.')
        name = safe_name(PurePosixPath(path).name)
        # Le nom du fichier partiel dépend du contenu : reprise sûre après une coupure.
        part = folder / f'.{expected[:24]}.part'
        done = part.stat().st_size if part.exists() else 0
        if done > size:
            done = 0
        self._ask(type='get', path=path, offset=done)
        with part.open('ab' if done else 'wb') as stream:
            while True:
                message = await self._next()
                if isinstance(message, dict):
                    break
                done += len(message)
                if done > size:
                    raise RemoteError('Le fichier distant a changé pendant le transfert.')
                stream.write(message)
                progress(done, size)
        if done != size or file_sha256(part) != expected:
            part.unlink(missing_ok=True)
            raise RemoteError('Vérification SHA-256 échouée : fichier rejeté.')
        target = folder / name
        number = 1
        while target.exists():
            number += 1
            target = folder / f'{Path(name).stem} ({number}){Path(name).suffix}'
        os.replace(part, target)
        return target
