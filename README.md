# Video Segmenter

Éditeur Android natif de découpe vidéo. Ouvrez un fichier, sélectionnez plusieurs passages et réunissez-les dans un seul montage. L’application fonctionne en local et ne demande ni connexion réseau ni compte.

## Installer et monter

[Télécharger l’APK signé 1.9.0 pour Android ARM64](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.9.0.apk) depuis le réseau Tailscale. Le nom de l’application est **Video Segmenter** et son paquet est `io.github.hhaouala.videosegmenter`. Android 14 ou supérieur est requis.

1. Touchez **Ouvrir** pour choisir un MP4, AVI, WebM, M4V, MOV ou MKV.
2. Tracez un segment en glissant sur la timeline ou touchez **Ajouter** pour le créer depuis le curseur. Sélectionnez un segment sur la timeline ou dans la liste.
3. Déplacez les poignées, saisissez `HH:MM:SS.mmm` ou utilisez **− / +** pour avancer ou reculer de 1 ms. L’aperçu rejoint la borne pendant l’édition. Modifier **Durée** ajuste la fin.
4. Utilisez **Lire le segment** et les flèches de la liste pour contrôler l’ordre. Le total est la somme des sélections.
5. Touchez **Exporter**, choisissez le mode, puis **Vérifier les bornes**. Chaque segment occupe une seule fiche. Les bornes demandées et celles de l’export s’affichent ensemble si le mode les ajuste. Après validation, **Lancer l’export** démarre l’enregistrement dans `Téléchargements/Video Segmenter`.

La vérification permet de choisir **Garder**, **Image clé avant** ou **Image clé après** pour chaque début et chaque fin. La fin de la vidéo est également disponible lorsqu’elle est la borne voisine. Les bornes demandées restent sélectionnées jusqu’à un choix manuel. **Appliquer au découpage** inscrit les bornes choisies dans les segments du projet et revient à la liste pour les examiner. Vous relancez ensuite l’export avec ces nouvelles bornes. La vérification quittée en appliquant ou en revenant au découpage est retirée de la file. Seuls les exports lancés sont conservés dans l’historique.

[Maquette Stitch du choix manuel des images clés](https://stitch.withgoogle.com/projects/5156223322678240138?screen=26bd35dd9e644afd85a6ea5e7b2fa19f)

**Exports** ouvre les opérations de découpe. L’analyse et la production affichent leur progression avec **Mettre en pause**, **Reprendre** et **Annuler**. Vous pouvez revenir à l’éditeur ou changer d’onglet pendant le traitement. Après un arrêt du processus Android, la reprise recommence l’étape interrompue ou finalise les fichiers déjà préparés.

[Maquette Stitch des options d’export](https://stitch.withgoogle.com/projects/5156223322678240138?screen=00c5696fd14840c7b9797a8fc7df00bf) · [Maquette des opérations](https://stitch.withgoogle.com/projects/5156223322678240138?screen=6f151ac85a1d450d93c5604e8f2dd793)

L’application garde la source ouverte et les segments du dernier projet. Elle crée une copie locale de travail. L’ouverture d’une nouvelle vidéo remplace ce projet. Une opération d’export garde accès à l’ancienne source tant qu’elle en a besoin. Les montages déjà exportés restent dans Téléchargements.

## Définir les bornes au curseur

Sous l’aperçu de **Découper**, les boutons permettent d’avancer ou de reculer de 5 s, 10 s ou 1 min. Réglez le curseur, puis touchez **Ajouter** dans la timeline pour créer un segment qui commence à cet instant. Sa fin reste à définir.

Retrouvez le nom du segment sélectionné sous l’aperçu. **Définir le début** et **Définir la fin** remplacent la borne correspondante par la position du curseur. Sélectionner un autre segment garde la position de lecture. **Lire le segment** permet de revoir l’extrait depuis son début. Avant d’exporter, définissez la fin de chaque segment ajouté. [Maquette des sauts et des bornes au curseur](https://stitch.withgoogle.com/projects/5156223322678240138?screen=0736c893cb8a474a9ad64f94c73a6800)

## Découpage automatique

Touchez **Découper en 29 s** pour couvrir toute la vidéo. Si des segments existent, confirmez leur remplacement. Les nouveaux segments restent modifiables. Au moment d’exporter, **Un fichier par segment (29 s max.)** est sélectionné par défaut après une découpe automatique. Chaque fichier commence par un numéro suivi d’un tiret, comme `001-video.mp4`, dans un dossier de lot sous `Téléchargements/Video Segmenter`. Les fichiers sont publiés du dernier au premier pour que le sélecteur qui trie par date décroissante les affiche de `001` au dernier. Les dates d’ajout de deux fichiers successifs sont espacées d’au moins une seconde. Vous pouvez aussi choisir de réunir les segments dans un seul montage.

La découpe automatique privilégie les images clés et réserve une marge pour le conteneur. Si les images clés sont trop espacées, elle prépare des bornes précises. L’export sans réencodage reste présélectionné. Si l’ajustement dépasse 29 s, choisissez un autre mode ou raccourcissez les segments. La durée réelle est vérifiée sur chaque fichier avant son enregistrement. Si les bornes ou les codecs empêchent de respecter la limite, l’application indique le problème.

## Fusionner des fichiers du stockage

1. Dans **Fusionner**, touchez **Nouvelle fusion** et sélectionnez au moins deux vidéos. La fusion rejoint **Opérations** sous le bouton. Chaque fiche affiche le nombre de segments et l’avancement des deux étapes. **Voir l’opération** ouvre son détail et la liste des segments, dans l’ordre de fusion.
2. **Fusion** analyse les pistes, prépare les segments en parallèle et les assemble. Les fichiers externes suivent leur date de création, ou à défaut leur date d’ajout ou de modification. Les segments d’un lot exporté par Video Segmenter suivent leurs numéros. Si une conversion est nécessaire, la fiche indique les pistes concernées et attend votre confirmation.
3. **Compression** mesure séparément les profils **Faible**, **Medium** et **High** sur la vidéo assemblée. Chaque profil indique sa taille finale et son temps actif estimés. Dès l’assemblage, **Enregistrer sans compression** affiche la taille exacte et enregistre directement la fusion. Les résultats se trouvent dans `Téléchargements/Video Segmenter`.
4. Un traitement actif peut être mis en pause, repris ou annulé depuis son étape. Les onglets restent accessibles pour lancer une autre fusion, une découpe ou une compression. Après l’arrêt du processus par Android, **Reprendre** redémarre la fusion ou la mesure en cours. La compression utilise la file commune à l’onglet **Compresser**, avec deux compressions simultanées.
5. **Aperçu et comparaison** ouvre le résultat enregistré, avec les commandes de lecture et de plein écran. Après lecture, **Confirmer le résultat** rend **Supprimer les sources** disponible. L’application vérifie la fusion et les fichiers sources avant la suppression.

La fusion directe préserve le conteneur, l’extension et les pistes de la première vidéo. Pour les fichiers hétérogènes, l’application choisit des paramètres communs pour limiter le réencodage. La conversion vidéo emploie H.264 et garde les proportions avec des bandes si nécessaire. L’audio réencodé utilise AAC.

[Maquette Stitch des opérations](https://stitch.withgoogle.com/projects/5156223322678240138?screen=994fb132691b4e2a95e3f94333d6ef67) · [Détail d’une opération](https://stitch.withgoogle.com/projects/5156223322678240138?screen=21a2b0d6aaec41b3b0af3826716aea2a)

## Compresser et comparer

1. Dans **Compresser**, choisissez une vidéo. La mesure sur de courts extraits affiche une taille et un temps actif estimés pour **Faible**, **Medium** et **High**. La taille et le temps réels varient selon le contenu et la charge du téléphone.
2. Choisissez un profil, puis touchez **Lancer la compression**. Deux compressions peuvent avancer en parallèle pendant que vous utilisez le téléphone. La file affiche la progression et les tâches suivantes. **Mettre en pause** libère une des deux places. **Reprendre** relance le processus en cours si Android l’a gardé en mémoire. Après l’arrêt du processus par Android, **Reprendre** redémarre la tâche depuis le début. Une notification indique l’avancement des tâches actives.
3. Lorsque la tâche est terminée, touchez **Comparer**. **Original** et **Résultat** permettent de comparer à la même position. Touchez **Confirmer et enregistrer** pour exporter la version plus petite.

[Maquette Stitch des profils et des tâches de compression](https://stitch.withgoogle.com/projects/5156223322678240138?screen=ae4198790765432596af845681fc4e36) · [Maquette de la comparaison](https://stitch.withgoogle.com/projects/5156223322678240138?screen=16b6f2b0300e44f3ac10d179aa9c0c37)

Les trois profils appliquent une compression avec perte, conservent la résolution et réduisent le débit de chaque piste audio. Les codecs utilisés sont H.264 et AAC pour MP4, M4V, MOV et MKV, VP9 et Opus pour WebM, et MPEG-4 ou H.264 avec AAC pour AVI. Le moteur vérifie que le résultat se décode complètement et conserve la durée, la résolution et ses canaux audio. Si le résultat est plus gros que l’original, l’application garde l’original. Un conteneur ou un codec incompatible, un fichier corrompu ou un résultat incomplet déclenche un message d’erreur.

## Qualité et limites

- **Sans réencodage · Images clés**, le mode par défaut, copie les pistes vidéo et audio et conserve le conteneur et l’extension. Le début est ajusté à l’image clé précédente et la fin à la suivante ou à la fin de la vidéo.
- **Précis à l’image sans réencodage** exige des bornes compatibles avec la copie aux images clés. L’application compare les images décodées de l’export avec celles de la sélection, dans le même ordre. Si les bornes ou les images diffèrent, elle signale le problème. L’audio reste copié par paquets.
- **Précis à l’image avec réencodage** conserve les pixels vidéo sans perte en H.264 ou FFV1, ainsi que l’extension et les codecs. Les coupes précises sont aussi disponibles en VP9 si les pistes audio sont compatibles avec le conteneur. Le mode précis est proposé pour les pistes audio AAC, FLAC, ALAC et les codecs PCM pris en charge. L’AAC est réencodé avec perte. Le mode précis est indisponible en HEVC.
- La durée réelle peut différer du total demandé à cause des images clés, des images effectivement présentes et des paquets audio. Un segment en mode précis doit contenir au moins une image. L’encodage vidéo sans perte peut produire un fichier plus gros que l’original.
- Le projet utilise une piste vidéo principale. La limite de 32 segments s’applique aux ajouts manuels et à l’assemblage précis en un seul fichier. La découpe automatique peut préparer davantage de fichiers séparés. Les pistes audio sont conservées. Sous-titres, chapitres, couvertures, pistes de données et métadonnées spécialisées ne sont pas inclus dans le montage. Certains formats d’aperçu nécessitent une copie de lecture H.264/AAC.

## Compiler

Prérequis de compilation sous Linux x86-64 : JDK 17, Gradle 8.11.1, SDK Android 35, NDK Android 28.2.13676358, et outils `curl`, `gpg`, `make`, `pkg-config`.

```bash
export ANDROID_HOME=/chemin/vers/android-sdk
./scripts/build-video-engine.sh
gradle :app:assembleRelease
```

Le moteur vidéo est fourni sous forme de deux exécutables Android ARM64. Les sources exactes, signatures, sommes et options de compilation sont fournies avec la livraison. FFmpeg et x264 sont distribués sous GPL v2 ou ultérieure. libvpx et Opus sont distribués sous licence BSD. [Sources du moteur associé à l’APK](http://srv1915148-alexa.tail866ac4.ts.net:17884/downloads/video-segmenter-1.7.0-engine-source.tar.xz) · [Licence FFmpeg](https://ffmpeg.org/legal.html)

Pour vérifier le moteur avec les exécutables FFmpeg et FFprobe du poste, lancez `./scripts/test-video-engine.sh`. Le test compare les images et les codecs des montages MP4 et WebM. Il vérifie aussi la couverture de la source et la durée de chaque fichier issu de la découpe automatique, puis compare les images de la fusion dans l’ordre passé au moteur. La recette couvre aussi la conversion de fichiers aux formats, dimensions et pistes audio différents. Avec un JAR org.json dans `SEGMENTER_JSON_JAR`, elle vérifie les trois profils avec perte et leurs estimations en MP4, AVI et WebM. Elle vérifie aussi la lecture des anciennes tâches sans perte, les codecs refusés et les fichiers corrompus.

L’interface reprend le montage et la feuille d’export de la [maquette Android Google Stitch](https://stitch.withgoogle.com/projects/5156223322678240138) et son [écran de découpage automatique](https://stitch.withgoogle.com/projects/5156223322678240138?screen=f417fc76bbe24c8a95b99bea88b98f66). [Maquette du nouvel onglet Fusionner](https://stitch.withgoogle.com/projects/5156223322678240138?screen=c0e9e80d382f42f4bf966147bda2d3ff). [Maquette du dialogue de conversion](https://stitch.withgoogle.com/projects/5156223322678240138?screen=bf3f794a728c4b9ca5edb80bf42d151a). [Maquette de la compression et du plein écran](https://stitch.withgoogle.com/projects/5156223322678240138?screen=92cb87e4b7e54ed4b41490eae8a4d5de). L’ancienne version navigateur est préservée dans [backup_webapp](https://github.com/hhaouala/video-segmenter/tree/backup_webapp).
