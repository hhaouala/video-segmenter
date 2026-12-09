# Travailler sur Coupe Vidéo

- Suivre les demandes et les limites fonctionnelles dans le README. Les décisions d’interface renvoient à la maquette Stitch. Les changements importants et les dépendances partagées sont suivis dans `ctos` avec un identifiant de tâche stable.
- Garder les règles de coupe et l’appel à FFmpeg dans `media.mjs`, le stockage temporaire et les routes locales dans `server.mjs`, et les interactions dans `public/`.
- Vérifier les exports avec de vraies vidéos synthétiques. Comparer les codecs, la durée mesurée et les images décodées, en couvrant les coupes hors image clé, les pistes audio multiples et les assemblages dans un ordre différent de la source. Vérifier les interactions de timeline dans un navigateur avant une livraison qui les modifie.
- Livrer sur `main` après validation. Consigner ce qui a été testé, la révision livrée et les limites observées. Les sources vidéo privées et les fichiers temporaires restent hors de Git.
