"""Serveur de signalisation MobileFTP : met deux appareils en relation.

Il ne transporte et ne stocke aucun fichier. Variables d'environnement :
  MOBILEFTP_SERVER_KEY  clé exigée pour créer une invitation (recommandée)
  STUN_URL              ex. stun:vps.exemple.com:3478
  TURN_URL              ex. turn:vps.exemple.com:3478
  TURN_SECRET           même valeur que static-auth-secret de coturn
"""
import asyncio
import base64
import hashlib
import hmac
import json
import os
import secrets
import time

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse

INVITE_TTL = 600          # secondes pour rejoindre une invitation
MAX_MESSAGE = 64 * 1024
MAX_SESSIONS = 200
RELAYED = {'proof', 'accept', 'reject', 'offer', 'answer'}

app = FastAPI()
sessions: dict = {}


@app.get('/health')
async def health():
    return JSONResponse({'status': 'ok', 'service': 'MobileFTP signaling'})


def ice_servers() -> list:
    servers = []
    if os.getenv('STUN_URL'):
        servers.append({'urls': os.environ['STUN_URL']})
    if os.getenv('TURN_URL') and os.getenv('TURN_SECRET'):
        # Identifiants temporaires (mécanisme « use-auth-secret » de coturn).
        user = f'{int(time.time()) + 3600}:mobileftp'
        digest = hmac.new(os.environ['TURN_SECRET'].encode(), user.encode(), hashlib.sha1).digest()
        servers.append({'urls': os.environ['TURN_URL'], 'username': user,
                        'credential': base64.b64encode(digest).decode()})
    return servers


async def receive(socket: WebSocket) -> dict:
    text = await socket.receive_text()
    if len(text) > MAX_MESSAGE:
        raise ValueError('message trop long')
    message = json.loads(text)
    if not isinstance(message, dict):
        raise ValueError('message invalide')
    return message


async def relay(source: WebSocket, session: dict, other: str):
    while True:
        message = await receive(source)
        peer = session.get(other)
        if message.get('type') in RELAYED and peer is not None:
            await peer.send_text(json.dumps(message))


@app.websocket('/ws')
async def endpoint(socket: WebSocket):
    await socket.accept()
    session_id = None
    role = None
    try:
        hello = await asyncio.wait_for(receive(socket), 15)
        if hello.get('type') == 'create':
            key = os.getenv('MOBILEFTP_SERVER_KEY', '')
            if key and not hmac.compare_digest(str(hello.get('key', '')).encode(), key.encode()):
                await socket.send_json({'type': 'error', 'message': 'Clé du serveur refusée.'})
                return
            if len(sessions) >= MAX_SESSIONS:
                await socket.send_json({'type': 'error', 'message': 'Serveur occupé.'})
                return
            session_id, role = secrets.token_urlsafe(16), 'host'
            session = sessions[session_id] = {'host': socket, 'guest': None, 'expires': time.time() + INVITE_TTL}
            await socket.send_json({'type': 'created', 'session': session_id, 'ice': ice_servers()})
            await asyncio.wait_for(relay(socket, session, 'guest'), 12 * 3600)
        elif hello.get('type') == 'join':
            session = sessions.get(str(hello.get('session', '')))
            if session is None or session['guest'] is not None or time.time() > session['expires']:
                await socket.send_json({'type': 'error', 'message': 'Invitation expirée, inconnue ou déjà utilisée.'})
                return
            session_id, role = str(hello['session']), 'guest'
            session['guest'] = socket
            await socket.send_json({'type': 'joined', 'ice': ice_servers()})
            await session['host'].send_json({'type': 'request', 'name': str(hello.get('name', ''))[:60],
                                             'proof': str(hello.get('proof', ''))[:128]})
            await asyncio.wait_for(relay(socket, session, 'host'), 12 * 3600)
    except (WebSocketDisconnect, ValueError, KeyError, TypeError, RuntimeError, asyncio.TimeoutError):
        pass
    finally:
        session = sessions.get(session_id) if session_id else None
        if session is not None:
            other = session.get('guest' if role == 'host' else 'host')
            sessions.pop(session_id, None)   # une invitation ne sert qu'une fois
            if other is not None:
                try:
                    await other.send_json({'type': 'peer-left'})
                except Exception:
                    pass
        try:
            await socket.close()
        except Exception:
            pass
