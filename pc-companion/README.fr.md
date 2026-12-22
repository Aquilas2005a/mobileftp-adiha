# MobileFTP — compagnon v1.9.0

## Transfert à distance (prototype)

L’onglet **À distance** permet de partager des fichiers choisis, ou de donner temporairement un accès en lecture seule à tous les fichiers accessibles au compte courant. Le destinataire doit accepter la demande. Les fichiers sont transmis par WebRTC DataChannel, vérifiés par SHA-256 et reçus dans un dossier local choisi. Une invitation est à usage unique et expire après 10 minutes. Pour reprendre un transfert interrompu, le destinataire rejoint une nouvelle invitation du même partageur et choisit **Reprendre**.

Le serveur de signalisation ne transporte pas le contenu des fichiers. Le client MobileFTP v1.9.1 pointe par défaut vers le service de test `wss://mobileftp-signaling.onrender.com/ws`; les utilisateurs n’ont pas à saisir l’adresse du serveur. Ce service gratuit se met en veille après 15 minutes d’inactivité. Il utilise STUN, sans relais TURN, donc certains réseaux mobiles ou d’entreprise peuvent bloquer la connexion directe. Le partageur expose uniquement les fichiers choisis par défaut. L’accès à tous les fichiers est facultatif, lecture seule, et demande confirmation.

Un code d’invitation unique partage les fichiers dans un sens : du partageur vers le destinataire. Pour transférer dans l’autre sens, créer une invitation depuis l’autre appareil.

Le bouton **Lister les fichiers** affiche désormais un état de progression, le nombre de fichiers trouvés et les erreurs d’appairage/listage dans la fenêtre du compagnon.

La fenêtre s’adapte à la hauteur de l’écran. La configuration est séparée des fichiers : les paramètres de connexion restent dans **Connexion Android**, et la liste apparaît dans **Fichiers du téléphone**. Après un listage déclenché par appairage ou par le bouton dédié, le compagnon ouvre automatiquement cette page.

L’onglet **Fichiers synchronisés** permet d’ouvrir les copies PC avec l’application associée, de les afficher dans l’Explorateur, ou de supprimer uniquement la copie locale. Depuis **Fichiers du téléphone**, la suppression directe des fichiers Android est disponible quand le serveur distant n’est pas en lecture seule. Pour modifier un fichier Android, synchronise d’abord sa copie PC, modifie-la avec l’application de ton choix, puis synchronise-la vers le téléphone.

Compagnon Windows en `.exe`, disponible en source Python pour Linux. Le serveur FTPS PC démarre à l’ouverture. Le parcours recommandé est un seul appairage par QR depuis Android : Android ouvre les fichiers du PC et transmet automatiquement au compagnon le point d’accès FTPS du téléphone. Les deux sens sont ensuite accessibles sans créer un second profil. La connexion manuelle reste un mode de secours.

Le listage continue si Android refuse l’accès à certains sous-dossiers; le journal indique les chemins ignorés et le nombre de fichiers accessibles. Le journal est placé au-dessus de la liste pour rester visible.

La racine virtuelle `/` conserve son chemin FTP après `CWD /`; les lecteurs et `/MobileFTP-Copies` restent accessibles depuis Android.

## Serveur PC vers Android

1. Laisse **Parcourir tous les dossiers et disques du PC** activé. Sous Windows, les lecteurs accessibles apparaissent dans la même connexion FTPS sous `/C`, `/D`, etc. Sous Linux, la racine `/` est utilisée. Sous Windows, `/MobileFTP-Copies` est une zone de dépôt modifiable pour les transferts depuis Android ; les lecteurs restent en lecture seule par défaut.
2. Laisse l’écriture directe désactivée pour protéger les originaux. En lecture seule, le téléphone peut parcourir et télécharger les fichiers. Si tu actives l’écriture, le téléphone peut modifier et supprimer les fichiers accessibles au compte Windows/Linux qui exécute le compagnon; une confirmation supplémentaire est demandée pour tous les disques Windows.
3. Pour limiter l’accès, décoche l’option de tous les disques et choisis un dossier précis.
4. À l’ouverture du compagnon, le serveur PC démarre automatiquement. Dans **Serveur PC**, clique **Afficher le QR d’appairage**.
5. Sur Android, ouvre **Appareils**, touche **Appairer un appareil**, puis scanne le QR. Android ouvre les fichiers PC dans l’application et démarre/configure automatiquement son serveur FTPS pour le retour.
6. Le compagnon reçoit cet accès et lance le listage. Il ouvre l’onglet **Fichiers du téléphone** automatiquement, après succès ou échec, pour afficher la liste ou le journal. L’adresse et les identifiants saisis manuellement restent une solution de dépannage.

## Envoyer des fichiers Android vers le PC

1. Une fois connecté au serveur PC, ouvre **MobileFTP-Copies** dans la racine distante.
2. Touche l’icône d’envoi en haut de l’écran Android et choisis un ou plusieurs fichiers.
3. Suis l’envoi dans l’onglet **Transferts**. Les fichiers arrivent dans le sous-dossier `.mobileftp-sync-workspace` du dossier de travail PC et sont purgés après 30 jours. Les originaux des disques PC restent en lecture seule.

Pour PC↔PC, enregistre le QR distant comme image sur l’autre PC et clique **Importer un QR d’appareil distant** dans le compagnon. Les deux compagnons doivent être ouverts sur le même réseau local ou point d’accès.

Le compagnon limite l’inventaire de synchronisation aux chemins sélectionnés et signale l’avancement dans le journal. Après une première synchronisation, il ne retélécharge pas un fichier distant si sa taille et sa date de modification sont inchangées.

À la fin d’une synchronisation, la barre atteint 100 % en cas de succès et les commandes sont libérées. Dès que tu demandes l’arrêt, **Nouvelle sélection**, **Synchroniser la sélection** et **Reprendre la synchronisation** redeviennent disponibles. Tu peux préparer le prochain transfert pendant la fermeture du transfert arrêté; il démarre dès que l’arrêt est finalisé. **Reprendre la synchronisation** relance la sélection interrompue. **Nouvelle sélection** efface les éléments cochés, puis **Synchroniser la sélection** lance les nouveaux éléments. L’arrêt ferme les sockets TLS et FTP bruts, interrompt les tentatives de reconnexion et vérifie l’annulation pendant le calcul des empreintes et la copie locale. Les opérations sur fichiers partiels sont abandonnées proprement.

Le serveur PC utilise FTPS explicite et les ports passifs 52100–52200. Si le port demandé est occupé, il essaie les 20 suivants et met à jour le port affiché. Le certificat et sa clé locale sont conservés dans `%APPDATA%/MobileFTP`. Le bouton d’arrêt ferme le serveur.

## Synchronisation Android vers PC

Activer FTPS et démarrer le serveur Android. Au premier appairage, comparer l’empreinte affichée sur Android avec celle du téléphone présentée par le compagnon. L’onglet de synchronisation copie et synchronise les ajouts/modifications dans l’espace de travail; les originaux restent intacts.

## Développement

Windows : `py -3 -m pip install -r requirements.txt`, puis `py -3 mobileftp_companion.py`.

Linux : installer Python 3.10+, Tkinter, puis `python3 -m pip install -r requirements.txt` et lancer `python3 mobileftp_companion.py`.

L’exécutable Windows autonome se construit avec PyInstaller et les dépendances ci-dessus. L’espace de travail MobileFTP inactif depuis 30 jours est purgé automatiquement.
