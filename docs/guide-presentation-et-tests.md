# Présenter MobileFTP

## Démonstration en direct (7 minutes)

1. **Préparer** : placer Android et le PC sur le même Wi-Fi ou le hotspot de l’un des deux. Préparer deux fichiers de test non sensibles.
2. **Démarrer** : lancer le compagnon Windows et vérifier que le serveur PC démarre. Sur Android, ouvrir l’écran Serveur.
3. **Appairer** : afficher le QR d’appairage du compagnon puis le scanner depuis Android. Vérifier l’empreinte TLS si elle est demandée.
4. **Lister** : appuyer sur « Lister les fichiers ». Le compagnon doit passer à l’onglet « Fichiers du téléphone » après le résultat.
5. **Android vers PC** : envoyer un fichier vers l’espace MobileFTP-Copies du PC. Suivre la progression et vérifier le fichier reçu.
6. **PC vers Android** : depuis le compagnon, télécharger un fichier vers Android. Ouvrir le fichier puis afficher son emplacement.
7. **Conclure** : montrer l’historique, la lecture seule, la zone de copies et expliquer la purge à 30 jours.

Ne pas annoncer le transfert comme réussi avant de vérifier le fichier à destination et de l’ouvrir. Si une étape échoue, montrer le message affiché et noter le journal.

## Matrice de tests

| Sens | Manipulation | Vérification |
|---|---|---|
| Android → PC | Depuis Client FTP Android, envoyer un petit fichier vers le PC | Progression terminée, copie visible et ouvrable dans le compagnon |
| PC → Android | Depuis le compagnon, télécharger un fichier du PC vers Android | Fichier visible dans Transferts, ouvrable et emplacement accessible |
| Android → Android | Connecter les deux téléphones sur le même réseau, appairer, envoyer un fichier | Fichier reçu et ouvert sur le second téléphone |
| PC → PC | Démarrer les deux compagnons sur le même réseau, connecter l’un à l’autre | Listage et transfert dans les deux sens |

Répéter les transferts avec lecture seule activée et désactivée. Avec l’écriture active, faire uniquement des essais sur une zone de test : une action directe peut modifier les originaux accessibles.

## Présentation en ligne

- Partager les diapositives et une vidéo courte de secours.
- Présenter le besoin, le parcours d’appairage, l’architecture et les limites Android.
- Faire la démonstration, puis montrer la matrice de tests et l’état des builds.
- Préciser que les versions Android 1.4.1 et Windows 1.8.2 ont été compilées, mais doivent encore être validées sur appareil réel.

## Enregistrer une vidéo (4 à 6 minutes)

1. Enregistrer l’écran PC avec OBS Studio et l’écran Android avec la capture intégrée au téléphone.
2. Garder les captures en paysage et en 1080p lorsque possible. Faire un essai audio et réseau.
3. Capturer appairage, listage, transfert, ouverture du fichier et historique.
4. Monter les séquences avec Kdenlive ou Shotcut, ajouter des titres et sous-titres français.
5. Masquer mots de passe, adresses publiques et fichiers personnels. Garder une copie des captures originales.

## Préparer une publication Git

Le dossier de travail est le dépôt local. Le dépôt `origin` configuré actuellement est le dépôt amont du projet, pas le dépôt personnel d’ADIHA. Ne pas y envoyer les modifications. Après avoir choisi l’URL du dépôt personnel, vérifier `git remote -v`, créer une branche de publication, examiner les fichiers à ajouter, puis pousser cette branche.
