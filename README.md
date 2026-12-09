# Coupe Vidéo

Un éditeur local pour découper plusieurs passages d’une vidéo et les réunir dans un seul fichier, dans l’ordre choisi.

## Démarrer

Installez Node.js 22 ou plus récent et mettez `ffmpeg` et `ffprobe` dans le `PATH`. Depuis le dossier du dépôt, lancez `npm start`, puis ouvrez [Coupe Vidéo dans le navigateur](http://127.0.0.1:5178). Avec `PORT`, vous pouvez choisir un autre port.

L’éditeur accepte les fichiers MP4, M4V, MOV, MKV et WebM avec une piste vidéo principale. Le navigateur envoie la vidéo au service sur le même ordinateur. Le service utilise un dossier temporaire pour le fichier, l’aperçu compatible et les exports. Téléchargez le montage avant d’arrêter le service avec `Ctrl+C`. Les fichiers temporaires sont supprimés à l’arrêt normal. Le projet de découpe reste ouvert le temps de la session.

## Découper et assembler

1. Ouvrez ou déposez la vidéo dans l’aperçu.
2. Tracez un segment en glissant sur la timeline, ou cliquez sur **Ajouter** pour partir du curseur.
3. Sélectionnez un segment sur la timeline ou dans la liste. Ajustez ses poignées, saisissez les bornes `HH:MM:SS.mmm` ou utilisez les boutons **−** et **+** par pas de 1 ms. L’aperçu se place sur la borne modifiée. Saisir la durée du segment ajuste sa fin.
4. Cliquez sur **Lire le segment** pour le contrôler. Utilisez les flèches dans la liste pour régler l’ordre d’assemblage. La durée de sortie affichée est la somme des sélections.
5. Choisissez un mode et lancez **Exporter**. La fenêtre indique les bornes retenues avant confirmation et la durée du fichier produit après traitement.

## Choisir le mode d’export

| Mode | Comportement |
| --- | --- |
| **Sans réencodage** | Copie les pistes audio et vidéo et préserve leur qualité, leurs codecs, leur conteneur et l’extension. Le début recule jusqu’à une image clé, et la fin avance jusqu’à l’image clé suivante ou à la fin de la source. |
| **Précis à l’image** | Conserve les images horodatées dans la sélection et encode leurs pixels sans perte en H.264, HEVC, VP9 ou FFV1, selon le codec d’origine et les encodeurs FFmpeg disponibles. Conserve les codecs audio pris en charge. AAC, MP3, Opus et Vorbis subissent un nouvel encodage avec perte. |

La durée du fichier peut différer de la somme des sélections selon les images clés, la cadence et l’alignement des paquets audio. Un segment précis doit contenir au moins une image. L’encodage vidéo sans perte peut produire un fichier plus volumineux et limiter la compatibilité des lecteurs. Les sous-titres, chapitres, pistes de données, images de couverture et métadonnées spécialisées ne font pas partie de cette version.

L’aperçu utilise le fichier source quand le navigateur le lit directement. Sinon, le service fabrique un aperçu H.264/AAC à résolution réduite. Les exports utilisent toujours la source d’origine.

## Maquette et validation

L’interface reprend les panneaux, la palette graphite et ambre, les timecodes à chasse fixe et les segments colorés de la [maquette Google Stitch](https://stitch.withgoogle.com/projects/11979324186547763576).

`npm test` génère des vidéos de test et vérifie les bornes, l’ordre des extraits, l’identité des images décodées, les codecs et le téléchargement. Il démarre un serveur temporaire sur `127.0.0.1`.

La différence entre la recherche sans réencodage et la coupe précise est documentée dans le [manuel FFmpeg](https://www.ffmpeg.org/ffmpeg.html#Main-options).
