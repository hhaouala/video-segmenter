# Video Segmenter

Éditeur Android natif de découpe vidéo. Ouvrez un fichier, sélectionnez plusieurs passages et réunissez-les dans un seul montage. L’application fonctionne en local et ne demande ni connexion réseau ni compte.

## Installer et monter

[Télécharger l’APK signé 1.6.0 pour Android ARM64](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.6.0.apk) depuis le réseau Tailscale. Le nom de l’application est **Video Segmenter** et son paquet est `io.github.hhaouala.videosegmenter`. Android 14 ou supérieur est requis.

1. Touchez **Ouvrir** pour choisir un MP4, AVI, WebM, M4V, MOV ou MKV.
2. Tracez un segment en glissant sur la timeline ou touchez **Ajouter** pour le créer depuis le curseur. Sélectionnez un segment sur la timeline ou dans la liste.
3. Déplacez les poignées, saisissez `HH:MM:SS.mmm` ou utilisez **− / +** pour avancer ou reculer de 1 ms. L’aperçu rejoint la borne pendant l’édition. Modifier **Durée** ajuste la fin.
4. Utilisez **Lire le segment** et les flèches de la liste pour contrôler l’ordre. Le total est la somme des sélections.
5. Touchez **Exporter**, choisissez le mode et vérifiez les bornes. Le fichier est enregistré dans `Téléchargements/Video Segmenter`.

L’application garde la source ouverte et les segments du dernier projet. Elle crée une copie locale de travail. L’ouverture d’une nouvelle vidéo remplace ce projet et supprime la copie de l’ancienne source. Les montages déjà exportés restent dans Téléchargements.

## Définir les bornes au curseur

Sous l’aperçu de **Découper**, les boutons permettent d’avancer ou de reculer de 5 s, 10 s ou 1 min. Réglez le curseur, puis touchez **Ajouter** dans la timeline pour créer un segment qui commence à cet instant. Sa fin reste à définir.

Retrouvez le nom du segment sélectionné sous l’aperçu. **Définir le début** et **Définir la fin** remplacent la borne correspondante par la position du curseur. Sélectionner un autre segment garde la position de lecture. **Lire le segment** permet de revoir l’extrait depuis son début. Avant d’exporter, définissez la fin de chaque segment ajouté. [Maquette des sauts et des bornes au curseur](https://stitch.withgoogle.com/projects/5156223322678240138?screen=0736c893cb8a474a9ad64f94c73a6800)

## Découpage automatique

Touchez **Découper en 29 s** pour couvrir toute la vidéo. Si des segments existent, confirmez leur remplacement. Les nouveaux segments restent modifiables. Au moment d’exporter, **Un fichier par segment (29 s max.)** est sélectionné par défaut après une découpe automatique. Chaque fichier commence par un numéro suivi d’un tiret, comme `001-video.mp4`, dans un dossier de lot sous `Téléchargements/Video Segmenter`. Les fichiers sont publiés du dernier au premier pour que le sélecteur qui trie par date décroissante les affiche de `001` au dernier. Les dates d’ajout de deux fichiers successifs sont espacées d’au moins une seconde. Vous pouvez aussi choisir de réunir les segments dans un seul montage.

La découpe automatique privilégie les images clés et réserve une marge pour le conteneur. Si les images clés sont trop espacées, elle passe en mode précis pour les codecs pris en charge. La durée réelle est vérifiée sur chaque fichier avant son enregistrement. Si les bornes ou les codecs empêchent de respecter la limite, l’application indique le problème.

## Fusionner des fichiers du stockage

1. Dans **Fusionner**, touchez **Choisir des vidéos** et sélectionnez au moins deux fichiers. La liste montre l’ordre de fusion, du plus ancien au plus récent.
2. L’application utilise la date de création du fichier si le stockage l’expose. Elle affiche la date d’ajout ou de modification si elle doit s’y référer. Les fichiers sans date sont placés en dernier, par nom. En cas d’égalité, le nom départage les fichiers. Les segments d’un lot exporté par Video Segmenter suivent leurs numéros dans la fusion.
3. Touchez **Fusionner**. Une fois la vidéo assemblée, choisissez **Faible**, **Normal**, **High** ou **Exp** selon la taille finale et le temps actif estimés. Les mesures portent sur la vidéo fusionnée.
4. Touchez **Lancer la compression**. La file commune aux deux onglets permet d’exécuter deux compressions à la fois, en arrière-plan, avec progression, pause, reprise et annulation. Le résultat est enregistré automatiquement dans `Téléchargements/Video Segmenter`.
5. **Comparer** ouvre le résultat enregistré et la vidéo fusionnée avant compression à la même position, avec un aperçu plein écran. Après lecture du résultat, **Confirmer le résultat** rend **Supprimer les sources** disponible. La suppression demande une confirmation distincte. L’application vérifie que la fusion enregistrée est intacte et conserve les fichiers dont le contenu a changé ou dont le fournisseur refuse la suppression.

[Maquette Stitch des profils dans Fusionner](https://stitch.withgoogle.com/projects/5156223322678240138?screen=2c0d7c621eab462cac4dfa0b822fbde1) · [Maquette de la file et de l’aperçu](https://stitch.withgoogle.com/projects/5156223322678240138?screen=9fc23d6f5bf946c5b26be6f48f488d40)

L’application importe et analyse les pistes une seule fois. La fusion directe préserve la qualité, le conteneur et l’extension de la première vidéo. Pour les fichiers hétérogènes, l’application choisit des paramètres communs qui évitent de réencoder les séquences compatibles les plus longues. Elle peut compléter une piste audio manquante par du silence tout en copiant la vidéo. Si un réencodage vidéo s’impose, le moteur produit du H.264 et garde les proportions avec des bandes si nécessaire. L’audio réencodé utilise l’AAC. La boîte de confirmation indique le nombre de vidéos à réencoder, de segments dont seul l’audio change, et de segments copiés.

Jusqu’à deux segments sont préparés en parallèle. Le suivi indique les fichiers analysés, les segments prêts, les conversions terminées, puis l’avancement de l’assemblage. L’ordre de fusion suit la liste. [Maquette du suivi de progression](https://stitch.withgoogle.com/projects/5156223322678240138?screen=78a4addcd3674e88889295814446941b)

## Compresser et comparer

1. Dans **Compresser**, choisissez une vidéo. La mesure sur de courts extraits et la lecture des tailles de paquets affichent une taille et un temps actif estimés pour **Faible**, **Normal**, **High** et **Exp**. Le temps réel varie avec la vidéo et la charge du téléphone. Un profil plus lent peut aboutir à la même taille ou à un fichier plus gros qu’un autre profil.
2. Choisissez un profil, puis touchez **Lancer la compression**. Deux compressions peuvent avancer en parallèle pendant que vous utilisez le téléphone. La file affiche la progression et les tâches suivantes. **Mettre en pause** libère une des deux places. **Reprendre** relance le processus en cours si Android l’a gardé en mémoire. Après l’arrêt du processus par Android, **Reprendre** redémarre la tâche depuis le début. Une notification indique l’avancement des tâches actives.
3. Lorsque la tâche est terminée, touchez **Comparer**. **Original** et **Résultat** permettent de comparer à la même position. Touchez **Confirmer et enregistrer** pour exporter la version plus petite.

[Maquette Stitch des profils et des tâches de compression](https://stitch.withgoogle.com/projects/5156223322678240138?screen=ae4198790765432596af845681fc4e36) · [Maquette de la comparaison](https://stitch.withgoogle.com/projects/5156223322678240138?screen=16b6f2b0300e44f3ac10d179aa9c0c37)

Dans **Fusionner**, le profil sélectionné utilise ce même contrôle avant l’enregistrement automatique. L’application essaie de réécrire le conteneur puis, si possible, de réencoder l’image en mode sans perte. Elle garde un fichier uniquement s’il est plus petit, avec les mêmes images et échantillons audio décodés et les mêmes horodatages. Si aucun candidat ne satisfait ces conditions, elle conserve le fichier de départ de la compression. La taille d’une fusion peut ainsi rester supérieure à celle de la vidéo qui a servi aux découpes.

La compression accepte MP4, AVI et WebM, ainsi que M4V, MOV et MKV. Elle conserve le conteneur et peut changer le codec vidéo quand l’image peut être réencodée sans perte. En fonction du conteneur, elle emploie H.264 sans perte, FFV1 ou VP9 sans perte. L’audio est copié. L’application affiche une fenêtre d’erreur pour un conteneur ou un codec incompatible ou lorsqu’elle détecte un fichier corrompu ou incomplet.

## Qualité et limites

- **Sans réencodage** copie les pistes vidéo et audio dans le même conteneur et conserve l’extension. Le début et la fin sont ajustés aux images clés, avec les bornes affichées avant confirmation.
- **Précis à l’image** conserve les pixels vidéo sans perte en H.264 ou FFV1, ainsi que l’extension et les codecs. Les coupes précises sont aussi disponibles en VP9 si les pistes audio sont compatibles avec le conteneur. Le mode précis est proposé pour les pistes audio AAC, FLAC, ALAC et les codecs PCM pris en charge. L’AAC est réencodé avec perte. Le mode précis est indisponible en HEVC.
- La durée réelle peut différer du total demandé à cause des images clés, des images effectivement présentes et des paquets audio. Un segment en mode précis doit contenir au moins une image. L’encodage vidéo sans perte peut produire un fichier plus gros que l’original.
- Le projet utilise une piste vidéo principale. La limite de 32 segments s’applique aux ajouts manuels et à l’assemblage précis en un seul fichier. La découpe automatique peut préparer davantage de fichiers séparés. Les pistes audio sont conservées. Sous-titres, chapitres, couvertures, pistes de données et métadonnées spécialisées ne sont pas inclus dans le montage. Certains formats d’aperçu nécessitent une copie de lecture H.264/AAC.

## Compiler

Prérequis de compilation sous Linux x86-64 : JDK 17, Gradle 8.11.1, SDK Android 35, NDK Android 28.2.13676358, et outils `curl`, `gpg`, `make`, `pkg-config`.

```bash
export ANDROID_HOME=/chemin/vers/android-sdk
./scripts/build-video-engine.sh
gradle :app:assembleRelease
```

Le moteur vidéo est fourni sous forme de deux exécutables Android ARM64. Les sources exactes, signatures, sommes et options de compilation sont fournies avec la livraison. FFmpeg et x264 sont distribués sous GPL v2 ou ultérieure. libvpx est distribué sous licence BSD. [Sources du moteur associé à l’APK](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.4.0-engine-source.tar.xz) · [Licence FFmpeg](https://ffmpeg.org/legal.html)

Pour vérifier le moteur avec les exécutables FFmpeg et FFprobe du poste, lancez `./scripts/test-video-engine.sh`. Le test compare les images et les codecs des montages MP4 et WebM. Il vérifie aussi la couverture de la source et la durée de chaque fichier issu de la découpe automatique, puis compare les images de la fusion dans l’ordre passé au moteur. La recette couvre aussi la conversion de fichiers aux formats, dimensions et pistes audio différents. Avec un JAR org.json dans `SEGMENTER_JSON_JAR`, elle vérifie les quatre profils de compression sans perte et leurs estimations en MP4, AVI et WebM, ainsi que les erreurs de codec et de fichier corrompu.

L’interface reprend le montage et la feuille d’export de la [maquette Android Google Stitch](https://stitch.withgoogle.com/projects/5156223322678240138) et son [écran de découpage automatique](https://stitch.withgoogle.com/projects/5156223322678240138?screen=f417fc76bbe24c8a95b99bea88b98f66). [Maquette du nouvel onglet Fusionner](https://stitch.withgoogle.com/projects/5156223322678240138?screen=c0e9e80d382f42f4bf966147bda2d3ff). [Maquette du dialogue de conversion](https://stitch.withgoogle.com/projects/5156223322678240138?screen=bf3f794a728c4b9ca5edb80bf42d151a). [Maquette de la compression et du plein écran](https://stitch.withgoogle.com/projects/5156223322678240138?screen=92cb87e4b7e54ed4b41490eae8a4d5de). L’ancienne version navigateur est préservée dans [backup_webapp](https://github.com/hhaouala/video-segmenter/tree/backup_webapp).
