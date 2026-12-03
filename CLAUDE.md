# tvOS Launcher — villas de location

Launcher Android TV pour les villas de location de Davy (Saint-Barthélemy). Il remplace l'accueil
Google TV : accueil au nom des clients, Wi-Fi en QR code, messages, applis de streaming, et
déconnexion automatique des comptes au départ. Chaque villa se règle depuis une page web sur
`sbh-host.fr/villas-tv/<code>/`.

Fork à l'origine de `techgenius1/tvOS-Launcher`, **détaché le 22/11/2026** : dépôt autonome
`azertyuipo1/tvOS-Launcher`. **Le dépôt est public** : jamais de mot de passe, de jeton ni de clé
dans un commit.

## Façon de travailler

- Tout en français : interface, messages, commentaires, messages de commit.
- Interfaces claires et simples, sans alourdir, sans style qui « fait IA ».
- Changements minimaux et précis. Pour une grosse fonctionnalité ou un texte affiché, proposer
  le texte et le faire valider avant de l'appliquer.
- Sur la page de la villa, n'afficher que les messages utiles (les alertes ✗), pas les « tout va
  bien ».
- Davy dépose lui-même les fichiers sur le serveur : ne jamais manipuler d'identifiants FTP.

## Le launcher (Android, sans Gradle)

- Code Java dans `src/com/techgenius/tvoslauncher/`, ressources dans `res/`, `AndroidManifest.xml`.
- `build.sh` compile et signe avec les outils du SDK (JDK 17, build-tools 34.0.0, platform
  android-34). En local, il signe avec une clé de debug : l'APK obtenu ne peut pas mettre à jour
  une box installée, il sert seulement à vérifier que tout compile.
- **Un push sur `main` déclenche `.github/workflows/build.yml`** : compilation, signature avec la
  vraie clé, puis publication d'une release **de test** (pre-release) `v3.X.YY`.
  Numérotation : `3.<run/100>.<run%100>`, VERSION_CODE = 1000 + numéro du run.
- **Mise en production** : écrire la version dans `version-stable.txt` (ex. `3.2.11`) et pousser.
  `promote.yml` la passe en « latest ». Un bouton du tableau de bord `setup` fait la même chose.
- **Deux canaux** : les TV du dossier `tst` (« canal: test ») installent les pre-releases ; toutes
  les autres villas n'installent que la version « latest ». Toujours passer par `tst`, sauf demande
  explicite de Davy de publier directement en production.

### Clé de signature

Secrets GitHub `KEYSTORE_B64` et `KEYSTORE_PASS`, alias `tvos-release`, empreinte SHA-256
`26:02:62:21:3E:C8:C5:ED:93:5B:AD:8D:FC:D0:31:6A:B9:7A:C7:66:31:12:D3:9C:FF:50:61:D7:AE:FD:19:DA`.
Davy en a une copie hors du dépôt. Sans cette clé, plus aucune box installée ne peut se mettre à jour.

## Le serveur (`sbh-host.fr/villas-tv/`)

Les fichiers du serveur sont dans `serveur/villas-tv/`, **hors du dépôt** (voir `.gitignore`), parce
qu'ils contiennent des mots de passe.

- `reglages.php` : la page de chaque villa, commune à toutes. Elle sert aussi la page de
  présentation (villa `demo`) et la procédure d'installation pas à pas.
- `<code>/index.php` : une ligne par villa (mot de passe, puis `require '../reglages.php'`). Créé par
  le tableau de bord. Villas : `clo`, `ads`, `azu`, `demo`, et `tst` (dossier de test qui reprend les
  réglages de `clo` via `const MIROIR_DE = 'clo'`).
- `<code>/config.txt` : réglages de la villa, lus par les TV. Photo : `background.jpg`.
- `setup/index.php` : tableau de bord (création des villas, versions, bouton « Mettre en
  production » via un jeton GitHub rangé dans `setup/.jeton-github.php`, jamais versionné).

### Échange TV ↔ page

La TV envoie `POST action=config` avec : id, modele, nom_appareil, version, installation,
applis_manquantes, usage, usage_total, heures, sejours, calendrier, calendrier_ok, telecommande,
maj_essai, maj_resultat, reveil, reveil_reseau, reveil_prevu, reveil_exact, maj_systeme,
porte_derobee (+ lectures, lectures_acces, désormais ignorés par la page). La réponse est le
texte du `config.txt`.

## Fonctionnement actuel (décembre 2026)

- **Réveil discret** toutes les 3 h à la demie (2h30, 5h30, 8h30, 11h30, 14h30, 17h30, 20h30,
  23h30, fuseau forcé `America/La_Paz`) : relecture de la configuration, mise à jour du launcher si
  personne ne regarde la TV, traitement des départs.
- **Départ des clients** : `pm clear` par l'ADB sur les 8 applis de streaming de `RentalReset`
  (jamais `NEXT` / `com.itvstream`).
- **Verrou invité** (`GuestLock` + service d'accessibilité `PowerService`) : paramètres Android et
  écran de mise à jour système fermés pour les clients ; mode admin en maintenant OK.
- **Une fois par installation, par l'ADB** : contrôle du volume HDMI-CEC activé ; volume interne
  du boîtier mis au maximum (c'est la TV qui règle le son).
- **Mecool uniquement** (appli `com.sdt.ota` présente) : `com.sdt.ota` et `com.sdt.upgrade`
  désactivées et `ota_disable_automatic_update=1`, après la mise à jour du 29/11/2026 qui a remis
  à zéro les trois box de CLO. Les TV Sony et autres gardent leurs mises à jour.
- **Sécurité Mecool** : la page signale la porte dérobée XCPE (Videostrong, révélée par Google le
  02/11/2026) si `x.cpe`, `com.oemservice` ou `com.abc.nexus` sont présents.
- Le `SHORT_HOST` reste encodé en base64 dans le code.

### Retiré, à ne pas réintroduire sans demande

- La musique d'accueil (lecture, alarme de midi, téléchargement des morceaux).
- Le pilotage du volume par la box : trop variable d'une TV à l'autre (CEC, barre de son).
- Les tarifs sur la page de présentation.

## En cours / à faire

- Remplacer les Mecool : une **Homatics Box R 4K Plus** à tester une semaine sur `tst` (touche
  Home, réveils, mises à jour, départs, CEC) avant de généraliser. Les étapes « Mecool » de la
  procédure seront à adapter à ses menus.
- Retirer le reste du code des « lectures détectées » (`MediaWatchService.debug/rapport`, ligne du
  Débogage, champs `lectures` envoyés par `VillaFolder`) à la prochaine version.
- Play Protect est désactivé sur les box réinstallées : il bloquait l'installation du launcher.
