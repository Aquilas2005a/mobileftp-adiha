# MobileFTP — édition française

Serveur et client FTP pour Android, adapté pour le projet d’ADIHA Aquilas Angelo.

**Développé par ADIHA Aquilas Angelo**

## Dossier de présentation

- [Rapport technique du projet](output/pdf/rapport-technique-mobileftp.pdf)
- [Cahier des charges du projet](output/pdf/cahier-des-charges-mobileftp.pdf)
- [Guide de présentation sur Google Meet](output/pdf/guide-presentation-google-meet.pdf)
- [Diaporama PowerPoint](output/pptx/presentation-mobileftp-projet.pptx)

## État de cette adaptation — Android 1.4.2 et compagnon 1.8.7

- Le dépôt Android d’origine est écrit en Kotlin avec Jetpack Compose. L’écran **Appareils** est l’écran d’accueil et l’interface est configurée en français par défaut.
- Le serveur Android expose le dossier racine choisi (par défaut le stockage partagé). En lecture seule, les originaux sont consultables sans modification ; si la lecture seule est désactivée, les modifications et suppressions FTP touchent directement les originaux. Android exige l’autorisation « Gérer tous les fichiers » pour accéder largement au stockage et masque toujours certains dossiers privés d’applications.
- Les fichiers de l’espace de travail Android âgés de plus de 30 jours sont purgés par une tâche périodique locale.
- La purge locale est vérifiée chaque jour par WorkManager : la suppression peut donc avoir lieu après le seuil de 30 jours, au prochain passage de la tâche.
- Le serveur Android peut maintenant être configuré en FTPS explicite. Il crée un certificat local que le compagnon découvre automatiquement au premier appairage ; l’utilisateur compare son empreinte à celle affichée dans Android.
- Le compagnon v1.8.7 Windows/Linux est inclus dans `pc-companion`. Après une demande d’arrêt, il libère tout de suite les commandes pour préparer une nouvelle sélection ou une reprise; le prochain transfert attend que le transfert annulé ait fermé sa connexion. Sous Windows, son serveur FTPS expose les disques en lecture seule (`/C`, `/D`, etc.) et une zone de dépôt Android modifiable (`/MobileFTP-Copies`) purgée après 30 jours. Le listage Android apparaît dans un onglet dédié et ignore les sous-dossiers protégés, signalés dans le journal.
- L’application Android propose l’envoi de fichiers depuis Client FTP vers le dossier distant courant. Pour le PC, utilise `/MobileFTP-Copies`; les originaux des lecteurs restent en lecture seule par défaut.
- Les transferts FTP Android utilisent un seul flux de données pour mieux fonctionner avec les serveurs FTP/FTPS standards. Dans le compagnon, la synchronisation parcourt les chemins sélectionnés, affiche sa progression et évite de retélécharger les fichiers distants dont taille et date n’ont pas changé.
- L’appairage MobileFTP par QR configure automatiquement les deux accès FTPS : Android ouvre le PC dans l’onglet **Appareils** et le compagnon reçoit l’adresse du téléphone pour le parcourir. Les échanges réseau restent deux canaux distincts, mais l’utilisateur n’a pas à créer un deuxième profil ni à refaire un appairage.
- Le compagnon purge les fichiers âgés de plus de 30 jours lorsqu’il est ouvert, puis chaque jour tant qu’il reste ouvert. Les fichiers synchronisés sur Android sont purgés par la tâche périodique Android.
- L’APK Android v1.4.2 est compilé. Les téléchargements utilisent le dossier partagé `Download/MobileFTP` quand Android l’autorise, sinon un dossier privé de l’application. Le compagnon Windows v1.8.7 est fourni sous forme `.exe` ; sous Linux, le compagnon reste fourni en source Python. La connexion réciproque et l’arrêt/reprise doivent encore être validés sur des appareils réels.
- Le projet amont n’intégrait pas de transfert FTP via Bluetooth ; le partage par point d’accès Wi-Fi passe par le réseau Wi-Fi du téléphone.

## Compiler l’application Android

Prérequis : JDK 17 et Android SDK (API 34).

```powershell
$env:JAVA_HOME = 'chemin\vers\jdk-17'
$env:ANDROID_HOME = 'chemin\vers\Android\Sdk'
.\gradlew.bat assembleDebug
```

APK debug généré dans `app/build/outputs/apk/debug/app-debug.apk`.

## Licence et attribution

Le dépôt MobileFTP amont contient une licence Apache 2.0. Conservez le fichier `LICENSE` et les avis de droits d’auteur applicables lors de la redistribution. L’ajout du crédit développeur ci-dessus ne remplace pas ces avis.
