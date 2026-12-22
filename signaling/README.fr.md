# Transfert à distance : mise en service

## Essai sur un seul réseau (sans VPS)
    pip install -r signaling/requirements.txt -r pc-companion/requirements.txt
    cd signaling && uvicorn server:app --port 8000
Dans l'onglet « À distance », serveur : `ws://127.0.0.1:8000/ws` (deux fenêtres sur le même PC).
`ws://` sans chiffrement n'est accepté que sur ce PC.

## Entre deux pays (VPS avec un nom de domaine)
1. Installer coturn, partir de `turnserver.conf.example`, ouvrir 3478 (UDP et TCP) et 49152-49999 (UDP).
2. Définir les variables puis lancer le serveur :

       export MOBILEFTP_SERVER_KEY='<clé longue>'
       export STUN_URL='stun:vps.exemple.com:3478'
       export TURN_URL='turn:vps.exemple.com:3478'
       export TURN_SECRET='<même valeur que static-auth-secret>'
       uvicorn server:app --host 127.0.0.1 --port 8000

3. Mettre HTTPS devant (exemple Caddy) : `caddy reverse-proxy --from vps.exemple.com --to 127.0.0.1:8000`
4. Dans l'application : `wss://vps.exemple.com/ws` et la clé du serveur.

## Utilisation
Partageur : choisir les fichiers (ou cocher l'accès complet), créer l'invitation, l'envoyer, accepter la demande.
Destinataire : coller le code ou importer le QR, se connecter, sélectionner, télécharger.
Après une coupure : nouvelle invitation, se connecter, « Reprendre » (l'application doit être restée ouverte ;
sinon, retélécharger le même fichier dans le même dossier reprend aussi).
