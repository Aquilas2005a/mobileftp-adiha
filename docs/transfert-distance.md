# Transfert à distance : mise en service

## Essai sur un seul réseau privé (sans VPS)

Installe Python 3 sur le PC qui sert de signalisation, puis depuis la racine du projet :

    pip install -r signaling/requirements.txt -r pc-companion/requirements.txt
    cd signaling
    python -m uvicorn server:app --host 0.0.0.0 --port 8000

Autorise Python sur le **réseau privé** dans le pare-feu Windows. Dans les deux applications, saisis `ws://IP_DU_PC:8000/ws` (par exemple `ws://192.168.1.20:8000/ws`). `ws://` sans chiffrement est accepté uniquement pour localhost ou une adresse privée locale. Ne l’utilise pas sur Internet.

### Android ↔ PC

1. Connecte le PC et Android au même Wi-Fi ou point d’accès.
2. Pour **PC → Android**, dans le compagnon, onglet **À distance**, saisis l’adresse locale, choisis les fichiers et crée une invitation. Scanne son QR depuis **À distance** sur Android; le PC doit accepter la demande. Parcours puis télécharge les fichiers.
3. Pour **Android → PC**, choisis les fichiers sur Android et crée une invitation. Dans le compagnon, importe le QR enregistré comme image ou colle le code, puis connecte-toi. Android doit accepter la demande.

Une invitation ne sert qu’une fois et expire après 10 minutes. Pour transférer dans le sens inverse, crée une invitation depuis l’autre appareil. Le partage complet du PC est facultatif et en lecture seule; privilégie le choix de fichiers.

Cette procédure teste la mise en relation sur le LAN. Pour des appareils sur des réseaux différents, il faut un serveur WSS public et coturn, comme indiqué ci-dessous.

## Service de test Render

Le service MobileFTP de test est déployé sur `wss://mobileftp-signaling.onrender.com/ws`. Il utilise un secret côté service et un serveur STUN public. Le secret n’est pas stocké dans Git; les binaires de test le reçoivent à la compilation depuis la configuration locale Gradle et un module local ignoré par Git. Render Free met le service en veille après 15 minutes sans trafic et ne fournit pas TURN. La liaison directe peut donc échouer selon les opérateurs, NAT ou pare-feu. N’utilise pas ces binaires de test comme distribution de production.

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
