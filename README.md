# MobileFTP — partage local de fichiers

**Développé par ADIHA Aquilas Angelo**<br>
Interface et documentation en français.

MobileFTP associe une application Android et un compagnon pour parcourir et transférer des fichiers sur un réseau Wi-Fi ou un point d’accès local. Le compagnon Windows est fourni en EXE ; sa version Python est incluse dans `pc-companion`.

## État publié

- Android : version 1.4.2, APK debug compilé.
- Compagnon : version Windows 1.8.5, EXE compilé ; code source Python également fourni.
- Le compagnon présente les fichiers du téléphone dans un onglet dédié et y redirige après le listage.
- La compilation a réussi. Les connexions et transferts de cette version doivent encore être validés sur des appareils Android réels.

Consultez le [README détaillé en français](README.fr.md) et le [guide de présentation et de tests](docs/guide-presentation-et-tests.md). Le [rapport technique PDF](output/pdf/rapport-technique-mobileftp.pdf) et le [diaporama](output/pptx/presentation-mobileftp.pptx) sont dans `output`.

## Compiler Android

Prérequis : JDK 17 et Android SDK (API 34).

```powershell
$env:JAVA_HOME = 'chemin\vers\jdk-17'
$env:ANDROID_HOME = 'chemin\vers\Android\Sdk'
.\gradlew.bat assembleDebug
```

L’APK debug est créé dans `app/build/outputs/apk/debug/app-debug.apk`.

## Origine et licence

Cette adaptation est basée sur le projet MobileFTP de [Aditya Bhalsod](https://github.com/adityabhalsod/mobile-ftp). Le dépôt est sous licence Apache-2.0 ; voir le fichier [`LICENSE`](LICENSE) et conserver les mentions requises lors des redistributions. Le crédit d’ADIHA Aquilas Angelo identifie l’auteur de cette adaptation et ne remplace pas les attributions amont.
