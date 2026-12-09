# Video Segmenter

Éditeur Android natif de découpe vidéo. Ouvrez un fichier, sélectionnez plusieurs passages et réunissez-les dans un seul montage. L’application fonctionne en local et ne demande ni connexion réseau ni compte.

## Installer et monter

[Télécharger l’APK signé 1.0.0 pour Android ARM64](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.0.0.apk) depuis le réseau Tailscale. Le nom de l’application est **Video Segmenter** et son paquet est `io.github.hhaouala.videosegmenter`. Android 14 ou supérieur est requis.

1. Touchez **Ouvrir** pour choisir un MP4, M4V, MOV, MKV ou WebM.
2. Tracez un segment en glissant sur la timeline ou touchez **Ajouter** pour le créer depuis le curseur. Sélectionnez un segment sur la timeline ou dans la liste.
3. Déplacez les poignées, saisissez `HH:MM:SS.mmm` ou utilisez **− / +** pour avancer ou reculer de 1 ms. L’aperçu rejoint la borne pendant l’édition. Modifier **Durée** ajuste la fin.
4. Utilisez **Lire le segment** et les flèches de la liste pour contrôler l’ordre. Le total est la somme des sélections.
5. Touchez **Exporter**, choisissez le mode et vérifiez les bornes. Le fichier est enregistré dans `Téléchargements/Video Segmenter`.

L’application garde la source ouverte et les segments du dernier projet. Elle crée une copie locale de travail. L’ouverture d’une nouvelle vidéo remplace ce projet et supprime la copie de l’ancienne source. Les montages déjà exportés restent dans Téléchargements.

## Qualité et limites

- **Sans réencodage** copie les pistes vidéo et audio dans le même conteneur et conserve l’extension. Le début et la fin sont ajustés aux images clés, avec les bornes affichées avant confirmation.
- **Précis à l’image** conserve les pixels vidéo sans perte en H.264 ou FFV1, ainsi que l’extension et les codecs. Il est proposé pour les pistes audio AAC, FLAC, ALAC et les codecs PCM pris en charge. L’AAC est réencodé avec perte. Le mode précis est indisponible en HEVC et VP9.
- La durée réelle peut différer du total demandé à cause des images clés, des images effectivement présentes et des paquets audio. Un segment en mode précis doit contenir au moins une image. L’encodage vidéo sans perte peut produire un fichier plus gros que l’original.
- Le projet utilise une piste vidéo principale et jusqu’à 32 segments. Les pistes audio sont conservées. Sous-titres, chapitres, couvertures, pistes de données et métadonnées spécialisées ne sont pas inclus dans le montage. Certains formats d’aperçu nécessitent une copie de lecture H.264/AAC.

## Compiler

Prérequis de compilation sous Linux x86-64 : JDK 17, Gradle 8.11.1, SDK Android 35, NDK Android 28.2.13676358, et outils `curl`, `gpg`, `make`, `pkg-config`.

```bash
export ANDROID_HOME=/chemin/vers/android-sdk
./scripts/build-video-engine.sh
gradle :app:assembleRelease
```

Le moteur vidéo est fourni sous forme de deux exécutables Android ARM64. Les sources exactes, signatures, sommes et options de compilation sont fournies avec la livraison. FFmpeg et x264 sont distribués sous GPL v2 ou ultérieure. [Sources du moteur associé à l’APK](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.0.0-engine-source.tar.xz) · [Licence FFmpeg](https://ffmpeg.org/legal.html)

Pour vérifier le moteur avec les exécutables FFmpeg et FFprobe du poste, lancez `./scripts/test-video-engine.sh`. Le test compare les images décodées de deux montages et les codecs de leurs trois pistes.

L’interface reprend le montage et la feuille d’export de la [maquette Android Google Stitch](https://stitch.withgoogle.com/projects/5156223322678240138). L’ancienne version navigateur est préservée dans [backup_webapp](https://github.com/hhaouala/video-segmenter/tree/backup_webapp).
