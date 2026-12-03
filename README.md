# jRtspToStorage

Démon Java (Spring Boot) qui **enregistre en continu, 24 h/24**, les flux RTSP de caméras **EZVIZ C6N** et
envoie les vidéos vers des stockages **situés dans la maison** (NAS en SFTP, MinIO, ou disque local), sans passer par le cloud
EZVIZ. Il tourne sur un **Raspberry Pi 3** caché, lancé par systemd.

- Segments **MKV** de 1 min (configurable), sans ré-encodage (`ffmpeg -c copy`).
- Arborescence distante : `<camera>/AAAA/MM/JJ/<camera>_AAAAMMJJ_HHmmss.mkv` (heure de Paris).
- Plusieurs stockages par caméra, **rétention de N jours** par stockage.
- Tampon en **RAM** (tmpfs 200 Mo) : aucune écriture sur la carte SD en fonctionnement normal ;
  bascule sur un **spool disque** si un stockage est injoignable.
- **Alertes e-mail** : caméra hors ligne, stockage injoignable, spool presque plein, redémarrage du démon…

La spécification complète est dans [`SPECIFICATIONS.md`](SPECIFICATIONS.md) ; les mesures de la vraie caméra
dans [`docs/camera-c6n-ffprobe.md`](docs/camera-c6n-ffprobe.md).

## Sommaire

1. [Architecture](#architecture)
2. [Prérequis](#prérequis)
3. [Préparer la caméra EZVIZ C6N](#préparer-la-caméra-ezviz-c6n)
4. [Préparer les stockages](#préparer-les-stockages)
5. [Construire](#construire)
6. [Installer](#installer)
7. [Configurer](#configurer)
8. [Exploitation](#exploitation)
9. [Dimensionnement](#dimensionnement)
10. [Spool sur disque USB (fortement recommandé)](#spool-sur-disque-usb-fortement-recommandé)
11. [Taille du tampon en RAM](#taille-du-tampon-en-ram)
12. [Heure système](#heure-système)
13. [Lire les vidéos](#lire-les-vidéos)
14. [Test manuel sur la caméra](#test-manuel-sur-la-caméra)
15. [Coupures de courant](#coupures-de-courant)
16. [Dépannage](#dépannage)

## Architecture

```
Caméra RTSP ──► ffmpeg -c copy -f segment (1 par caméra, relancé automatiquement)
                   │ écrit les segments dans le tampon RAM  /var/lib/jrtsp/buffer (tmpfs)
                   │   └─ stockages SSH : le segment en cours est envoyé au fil de l'eau (.live)
                   ▼
              segment terminé ──► envoi vers CHAQUE stockage de la caméra (avec nouvelles tentatives)
                   │                 └─ supprimé localement quand tous les stockages ont confirmé
                   └─ stockage injoignable / tampon trop plein ──► spool disque /var/lib/jrtsp/spool
Tâches de fond : rétention (03:30), réparation des .live orphelins, alertes e-mail.
```

Fichiers installés :

| Chemin | Rôle |
|---|---|
| `/opt/jrtsp/jrtsp-to-storage.jar` | le programme |
| `/etc/jrtsp/application.yml` | configuration (caméras, stockages, alertes) — `root:jrtsp 640` |
| `/etc/jrtsp/jrtsp.env` | secrets (mots de passe) — `root:root 600` |
| `/etc/jrtsp/id_ed25519`, `/etc/jrtsp/known_hosts` | clé SSH du NAS (`jrtsp 600`) et clés d'hôte connues |
| `/var/lib/jrtsp/buffer` | tampon en RAM (tmpfs monté par `var-lib-jrtsp-buffer.mount`) |
| `/var/lib/jrtsp/spool` | spool disque de secours |
| `/etc/systemd/system/jrtsp.service` | service systemd (utilisateur `jrtsp`) |

## Prérequis

### Matériel et système

- Raspberry Pi 3 (1 Go de RAM) en Ethernet, avec **Raspberry Pi OS Lite 64 bits** (aarch64, sans interface
  graphique). Un OS 32 bits ne convient pas.
- Réduire la mémoire réservée au GPU (inutile ici) dans `/boot/firmware/config.txt` :

  ```ini
  gpu_mem=16
  ```

- Fuseau horaire : `sudo timedatectl set-timezone Europe/Paris`.

### Logiciels

```bash
sudo apt update
sudo apt install openjdk-21-jre-headless ffmpeg
java -version     # doit afficher 21
```

Si `openjdk-21-jre-headless` n'est pas disponible dans votre version de l'OS, installer
**Eclipse Temurin 21** (aarch64) depuis le dépôt apt d'Adoptium (paquet `temurin-21-jre`) : il fournit
`/usr/bin/java`, chemin utilisé par le service.

Budget mémoire indicatif : OS ~150 Mo + JVM ~250–300 Mo + 2 ffmpeg ~80 Mo + tmpfs jusqu'à 200 Mo
≈ 700–750 Mo sur 1 Go.

## Préparer la caméra EZVIZ C6N

1. Dans l'application EZVIZ : *Paramètres de la caméra → Paramètres réseau local (LAN)* (ou
   *Fonctions avancées*) : **activer RTSP / le protocole local**. Selon la version du firmware, l'option
   s'appelle « RTSP », « Local Live View » ou « Accès LAN ».
2. Donner à la caméra une **adresse IP fixe** (réservation DHCP sur la box).
3. Identifiants RTSP :
   - utilisateur : `admin` ;
   - mot de passe : le **code de vérification** de la caméra (6 lettres majuscules imprimées sur
     l'étiquette sous la caméra, à côté du numéro de série).
4. **Audio** : il est désactivé par défaut. Pour l'enregistrer, l'activer dans les réglages de la caméra
   (application EZVIZ, réglages audio / micro). Sans cela, les vidéos sont muettes (ce n'est pas une erreur).
5. URL du flux principal : `rtsp://<ip>:554/h264/ch1/main/av_stream`.
   **Malgré `/h264/` dans l'URL, le flux est en HEVC (H.265)**, 2880×1620, 15 images/s, ~1 Mbit/s,
   audio AAC 16 kHz mono s'il est activé. Il est enregistré tel quel (pas de ré-encodage).

Vérifier ensuite la caméra avec le [test manuel](#test-manuel-sur-la-caméra).

## Préparer les stockages

### NAS en SSH / SFTP

L'authentification se fait **uniquement par clé**, et la clé d'hôte du NAS doit être connue à l'avance
(aucune acceptation automatique).

Sur le Raspberry Pi (après `install.sh`, qui crée `/etc/jrtsp` et l'utilisateur `jrtsp`) :

```bash
# 1. Clé dédiée au démon (passphrase facultative : si vous en mettez une, la renseigner dans SSH_KEY_PASSPHRASE)
sudo ssh-keygen -t ed25519 -f /etc/jrtsp/id_ed25519 -C jrtsp@raspberrypi
sudo chown jrtsp:jrtsp /etc/jrtsp/id_ed25519
sudo chmod 600 /etc/jrtsp/id_ed25519

# 2. Clé d'hôte du NAS (remplacer 192.168.0.10 ; ajouter -p 2222 si le port n'est pas 22)
sudo sh -c 'ssh-keyscan -H 192.168.0.10 >> /etc/jrtsp/known_hosts'
sudo chown root:jrtsp /etc/jrtsp/known_hosts
sudo chmod 640 /etc/jrtsp/known_hosts
```

Comparer l'empreinte obtenue (`ssh-keygen -lf /etc/jrtsp/known_hosts`) avec celle affichée par le NAS
pour éviter d'enregistrer la clé d'un imposteur.

Sur le NAS :

```bash
# Compte dédié propriétaire du dossier des vidéos (base-path dans application.yml)
sudo useradd -m jrtsp
sudo mkdir -p /data/videos && sudo chown jrtsp: /data/videos
# Autoriser la clé publique (contenu de /etc/jrtsp/id_ed25519.pub du Pi)
sudo -u jrtsp mkdir -p ~jrtsp/.ssh
sudo -u jrtsp sh -c 'cat >> ~/.ssh/authorized_keys' < id_ed25519.pub
sudo chmod 700 ~jrtsp/.ssh && sudo chmod 600 ~jrtsp/.ssh/authorized_keys
```

Test depuis le Pi : `sudo -u jrtsp sftp -i /etc/jrtsp/id_ed25519 -o UserKnownHostsFile=/etc/jrtsp/known_hosts jrtsp@192.168.0.10`.

### MinIO

- Créer un utilisateur (ou une *access key*) dédié avec les droits lecture/écriture/suppression sur le bucket
  (la suppression est nécessaire pour la rétention).
- `create-bucket: true` crée le bucket au premier démarrage s'il n'existe pas (l'utilisateur doit alors avoir
  le droit `s3:CreateBucket`) ; sinon le créer à la main (`mc mb local/cameras`).
- Mettre les clés dans `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` de `/etc/jrtsp/jrtsp.env`.
- Ne pas configurer en plus une règle d'expiration (*lifecycle*) MinIO plus courte que `retention-days`.
- Pas d'envoi au fil de l'eau vers MinIO : seuls les segments terminés y sont envoyés.

### Disque local (démon sur le serveur de stockage)

Le démon peut tourner directement sur la machine qui porte le disque (par exemple un Raspberry Pi avec un SSD
en SATA), sans Pi supplémentaire : stockage de type `local`.

```yaml
storages:
  ssd:
    type: local
    base-path: /mnt/ssd/jrtsp      # sous-répertoire du point de montage
    retention-days: 60
```

```bash
# Le disque est monté sur /mnt/ssd (entrée dans /etc/fstab, de préférence avec nofail)
sudo mkdir /mnt/ssd/jrtsp
sudo chown jrtsp:jrtsp /mnt/ssd/jrtsp
# Après avoir déclaré le stockage dans /etc/jrtsp/application.yml :
sudo deploy/install.sh
```

Le service n'a accès en écriture qu'à `/var/lib/jrtsp`. `install.sh` lit les stockages `type: local` de
`application.yml` et génère `/etc/systemd/system/jrtsp.service.d/local-storage.conf`
(`ReadWritePaths=-/mnt/ssd/jrtsp`). **Relancer `install.sh` après tout ajout ou changement de `base-path`.**
Le `-` permet au service de démarrer même si le disque n'est pas monté. Si le disque n'a été monté qu'après
le démarrage du service et que le stockage reste injoignable, un `sudo systemctl restart jrtsp` suffit.
Le `base-path` ne doit contenir ni espace ni caractère spécial (lettres, chiffres, `._/@+-`).
Il ne doit pas être sous `/tmp`, `/var/tmp`, `/home`, `/root` ni `/run/user` : le service a son propre `/tmp`
(`PrivateTmp=true`) et ne voit pas les répertoires personnels (`ProtectHome=true`).

- **Le démon ne crée jamais `base-path`**. Si le disque n'est pas monté, `/mnt/ssd/jrtsp` n'existe pas : le
  stockage est considéré injoignable, les segments vont dans le spool et une alerte est envoyée, au lieu de
  remplir la carte SD. D'où l'importance de pointer un **sous-répertoire** du point de montage, pas
  `/mnt/ssd` lui-même.
- Le tampon reste en RAM (tmpfs) : seuls les segments terminés sont écrits sur le disque (pas de `.live`),
  ce qui limite les écritures.
- Le spool de secours peut rester sur la carte SD (`/var/lib/jrtsp/spool`) : il ne sert que si le disque est
  absent ou défaillant.

## Construire

Sur une machine de développement (ou sur le Pi, plus lentement) avec **JDK 21** et Maven :

```bash
mvn clean verify          # tests unitaires + tests d'intégration (Docker requis pour ces derniers)
# ou, pour ne construire que le jar :
mvn clean package -DskipTests
```

Le jar exécutable est produit dans `target/jrtsp-to-storage.jar`. Le construire sur un PC puis le copier
sur le Pi (`scp`) avec le dossier `deploy/` est le plus simple.

## Installer

Sur le Pi, depuis une copie du dépôt (ou du dossier `deploy/` + le jar) :

```bash
sudo deploy/install.sh                               # utilise target/jrtsp-to-storage.jar
sudo deploy/install.sh /chemin/vers/jrtsp-to-storage.jar
```

Le script (idempotent, à relancer à chaque mise à jour du jar) :

- vérifie Java 21 (`/usr/bin/java`) et ffmpeg ;
- crée l'utilisateur système `jrtsp` (sans shell ni répertoire personnel) ;
- crée `/opt/jrtsp`, `/etc/jrtsp` (`root:jrtsp 750`), `/var/lib/jrtsp/spool` et le point de montage du tampon ;
- installe le jar, `jrtsp.service` et `var-lib-jrtsp-buffer.mount` ;
- copie `application.yml.example` → `/etc/jrtsp/application.yml` et `jrtsp.env.example` → `/etc/jrtsp/jrtsp.env`
  **seulement s'ils n'existent pas** (votre configuration n'est jamais écrasée) ;
- applique les droits (600 sur `jrtsp.env` et sur la clé privée) ;
- active `systemd-time-wait-sync.service`, le tmpfs et le service ;
- démarre (ou redémarre) le service **uniquement si la configuration est complète** ; sinon il affiche les
  étapes restantes (valeurs `A_REMPLACER`, adresse e-mail d'exemple, clé SSH ou `known_hosts` manquants).

## Configurer

### `/etc/jrtsp/application.yml`

Modèle commenté : [`deploy/application.yml.example`](deploy/application.yml.example). L'essentiel :

```yaml
camera:
  flux:
    salon:                                  # nom : minuscules, chiffres, _ ou -
      flux:
        url: rtsp://192.168.0.94:554/h264/ch1/main/av_stream   # SANS identifiants
        user: admin
        password: ${CAM_SALON_PASSWORD}     # valeur dans jrtsp.env
      storages: [nas-cache, minio-local]

storages:
  nas-cache:
    type: ssh
    host: 192.168.0.10
    user: jrtsp
    private-key: /etc/jrtsp/id_ed25519
    known-hosts: /etc/jrtsp/known_hosts
    base-path: /data/videos
    retention-days: 30
  minio-local:
    type: minio
    endpoint: http://192.168.0.11:9000
    bucket: cameras
    access-key: ${MINIO_ACCESS_KEY}
    secret-key: ${MINIO_SECRET_KEY}
    retention-days: 15

alerting:
  to:
    - vous@example.org
```

Toute clé absente garde sa valeur par défaut (celles du modèle). La configuration est validée au démarrage :
en cas d'erreur, le service s'arrête avec un message explicite dans le journal.

### `/etc/jrtsp/jrtsp.env`

Modèle : [`deploy/jrtsp.env.example`](deploy/jrtsp.env.example). Une variable par ligne (`NOM=valeur`) ;
entourer d'apostrophes une valeur contenant des caractères spéciaux. Variables :
`CAM_SALON_PASSWORD`, `CAM_ENTREE_PASSWORD` (une par caméra, nom libre tant qu'il correspond à
`application.yml`), `SSH_KEY_PASSPHRASE` (facultatif), `MINIO_ACCESS_KEY`, `MINIO_SECRET_KEY`, `SMTP_HOST`,
`SMTP_PORT`, `SMTP_SSL`, `SMTP_USERNAME`, `SMTP_PASSWORD`.

SMTP : port 587 → STARTTLS (`SMTP_SSL=false`, défaut) ; port 465 → SSL direct (`SMTP_SSL=true`). Une mauvaise
combinaison donne `Read timed out` à l'envoi des alertes. L'expéditeur (`alerting.from`) doit en général être
une adresse autorisée par le compte SMTP (souvent l'adresse du compte elle-même).

Après toute modification : `sudo systemctl restart jrtsp`.

## Exploitation

```bash
systemctl status jrtsp                    # état
journalctl -u jrtsp -f                    # journal en direct
journalctl -u jrtsp --since "1 hour ago"  # historique
sudo systemctl restart jrtsp              # après un changement de configuration
sudo systemctl stop jrtsp                 # arrêt propre (segment en cours finalisé)
df -h /var/lib/jrtsp/buffer /var/lib/jrtsp/spool   # remplissage du tampon et du spool
```

- Les logs vont dans journald uniquement (pas de fichier sur la carte SD). Les mots de passe n'y apparaissent
  jamais (URL masquées `rtsp://admin:***@…`).
- À l'arrêt, le démon arrête proprement ffmpeg, tente d'envoyer les derniers segments puis déplace ce qui reste
  dans le tampon RAM vers le spool disque (60 s maximum, `TimeoutStopSec`). Ils sont envoyés au redémarrage.
- Un e-mail est envoyé à chaque démarrage du démon : un e-mail inattendu signale une coupure de courant ou
  un redémarrage.
- Mise à jour : reconstruire le jar puis `sudo deploy/install.sh chemin/du/jar` (le service est redémarré).

## Dimensionnement

Mesures sur la C6N (flux principal HEVC, ~1 Mbit/s) :

| Grandeur | Valeur |
|---|---|
| Segment de 1 min | ≈ 7,4 Mo |
| Par jour et par caméra | ≈ 10,6 Go |
| Rétention 30 jours, 1 caméra | ≈ 320 Go |
| Rétention 30 jours, 2 caméras | ≈ 640 Go |
| Tampon tmpfs 200 Mo, 2 caméras | ≈ 13 min de capacité |
| Spool 8 Go (défaut), 2 caméras | ≈ 9 h de coupure d'envoi |

Pendant une panne de stockage, les segments quittent la RAM pour le spool disque dès qu'ils attendent depuis
plus de `buffer.max-wait` (2 min) ou que le tampon dépasse 70 % ; en pratique, le spool prend le relais après
quelques minutes. Au-delà de `spool.max-size`, les segments **les plus anciens** non envoyés sont supprimés
(alerte e-mail). Avec un spool sur disque USB, augmenter `spool.max-size` (ex. `50GB` sur une clé de 64 Go
≈ 56 h pour 2 caméras).

## Spool sur disque USB (fortement recommandé)

Le spool n'est utilisé qu'en secours, mais une longue panne de NAS peut y écrire des gigaoctets : une carte SD
s'use vite et sa saturation bloquerait le système. Placer `/var/lib/jrtsp/spool` sur une **clé ou un disque
USB** :

```bash
sudo mkfs.ext4 -L jrtsp-spool /dev/sda1                 # ATTENTION : efface la clé
sudo systemctl stop jrtsp
sudo blkid /dev/sda1                                     # relever l'UUID
echo 'UUID=xxxx-xxxx  /var/lib/jrtsp/spool  ext4  defaults,noatime,nofail,x-systemd.device-timeout=10s  0  2' \
  | sudo tee -a /etc/fstab
sudo systemctl daemon-reload
sudo mount /var/lib/jrtsp/spool
sudo chown jrtsp:jrtsp /var/lib/jrtsp/spool && sudo chmod 750 /var/lib/jrtsp/spool
sudo systemctl start jrtsp
```

- `nofail` : le Pi démarre même si la clé est absente (le spool retombe alors sur la carte SD : à surveiller
  avec `findmnt /var/lib/jrtsp/spool`). `install.sh` avertit si le spool est sur la carte SD.
- Le monter sous `/var/lib/jrtsp` évite de modifier le service (`ReadWritePaths=/var/lib/jrtsp`). Si vous
  utilisez un autre chemin (ex. `/mnt/usb/spool`), changer `spool.directory` et ajouter ce chemin :
  `sudo systemctl edit jrtsp` puis

  ```ini
  [Service]
  ReadWritePaths=/mnt/usb/spool
  ```

## Taille du tampon en RAM

Le tmpfs est défini par `/etc/systemd/system/var-lib-jrtsp-buffer.mount` (option `size=200M`) et sa taille
doit **toujours** être égale à `buffer.max-size` dans `application.yml` (`200MB`). Pour passer à 300 Mo, par
exemple :

1. Dans `deploy/var-lib-jrtsp-buffer.mount` : `size=300M` (puis relancer `install.sh`), ou
   `sudo systemctl edit --full var-lib-jrtsp-buffer.mount`.
2. Dans `/etc/jrtsp/application.yml` : `buffer.max-size: 300MB`.
3. Appliquer :

   ```bash
   sudo systemctl daemon-reload
   sudo systemctl restart var-lib-jrtsp-buffer.mount   # arrête proprement jrtsp avant (son contenu part dans le spool)
   sudo systemctl start jrtsp
   findmnt /var/lib/jrtsp/buffer                        # vérifier size=
   ```

Sur un Pi 3 (1 Go), ne pas dépasser ~250 Mo.

## Heure système

Le Raspberry Pi n'a **pas d'horloge matérielle** : après une coupure de courant, l'heure est fausse jusqu'à la
synchronisation NTP, ce qui produirait des noms de fichiers erronés. Le service démarre donc après
`time-sync.target`, qui n'attend réellement NTP que si `systemd-time-wait-sync.service` est activé
(`install.sh` le fait). Vérifier :

```bash
timedatectl                                   # « System clock synchronized: yes »
systemctl is-enabled systemd-timesyncd systemd-time-wait-sync
```

Avec `chrony` au lieu de `systemd-timesyncd`, activer `chrony-wait.service` à la place. En complément, le démon
refuse d'enregistrer tant que l'année système est antérieure à 2024. Sans accès Internet, configurer un serveur
NTP local (box, NAS) dans `/etc/systemd/timesyncd.conf`.

## Lire les vidéos

Les fichiers sont des MKV en **HEVC (H.265)** : utiliser **VLC** (ou `ffplay`, `mpv`). Les navigateurs web
et certains lecteurs ne lisent pas le HEVC.

- Les segments se suivent sans trou ; chaque nom donne l'heure réelle de début (les coupures se font sur les
  images clés, toutes les 4 s, d'où des noms comme `salon_20261129_184603.mkv`).
- Pendant l'enregistrement, le segment en cours apparaît sur le NAS sous le nom `….mkv.live` (lisible avec VLC,
  sans index) ; il est remplacé par le `.mkv` final à la fin de la minute.
- Assembler plusieurs segments sans ré-encodage :

  ```bash
  printf "file '%s'\n" salon_20261129_18*.mkv > liste.txt
  ffmpeg -f concat -safe 0 -i liste.txt -c copy salon_18h.mkv
  ```

## Test manuel sur la caméra

`scripts/smoke-test-camera.sh` vérifie une caméra avec la commande ffmpeg du démon : `ffprobe` du flux,
capture de 30 s en segments de 10 s dans un dossier temporaire, puis `ffprobe` de chaque segment (durée,
codecs). Le mot de passe n'est jamais affiché.

```bash
cat > .env <<'EOF'
CAMERA_URL=rtsp://192.168.0.94:554/h264/ch1/main/av_stream
CAMERA_USER=admin
CAMERA_PASSWORD='ABCDEF'
EOF
chmod 600 .env
scripts/smoke-test-camera.sh            # charge ./.env
scripts/smoke-test-camera.sh autre.env  # ou un autre fichier
KEEP_SEGMENTS=1 scripts/smoke-test-camera.sh   # garde les segments pour les ouvrir dans VLC
```

`.env` est ignoré par git : ne jamais le versionner. Résultat attendu : 3 ou 4 segments `hevc` 2880×1620
(+ `aac` 16000 Hz mono si l'audio est activé), d'environ 10 s (±4 s). Code retour non nul en cas d'échec.

## Coupures de courant

Le logiciel encaisse les coupures (reprise du spool, réparation des segments `.live` interrompus, e-mail au
redémarrage), mais chaque coupure perd les images de la panne et du redémarrage, et le contenu du tampon RAM
non encore envoyé. **Un petit onduleur (UPS)** pour le Pi, les caméras, la box et le NAS est recommandé ; il
n'est pas géré par le logiciel. Une alimentation officielle 5 V 2,5 A évite aussi les sous-tensions
(`vcgencmd get_throttled` doit renvoyer `0x0`).

## Dépannage

**Le service ne démarre pas**
`journalctl -u jrtsp -n 100`. Erreur de validation de configuration : le message indique la clé fautive.
`Could not resolve placeholder` : variable manquante dans `/etc/jrtsp/jrtsp.env`. Le service est relancé
toutes les 10 s.

**Caméra injoignable / hors ligne** (alerte `CAMERA_OFFLINE`)
- `ping 192.168.0.94` ; l'IP a-t-elle changé (réservation DHCP) ?
- RTSP toujours activé dans l'application EZVIZ ? (une mise à jour du firmware peut le désactiver)
- Mot de passe = code de vérification de l'étiquette (sensible à la casse).
- La caméra limite le nombre de connexions RTSP simultanées : fermer VLC ou l'application si elle diffuse en
  direct, puis attendre une minute.
- Lancer `scripts/smoke-test-camera.sh` depuis le Pi.

**Clé d'hôte refusée** (stockage SSH injoignable, message sur la clé d'hôte / known_hosts)
La clé du NAS a changé (réinstallation) ou n'est pas dans `/etc/jrtsp/known_hosts`. Vérifier l'empreinte, puis :

```bash
sudo ssh-keygen -f /etc/jrtsp/known_hosts -R 192.168.0.10
sudo sh -c 'ssh-keyscan -H 192.168.0.10 >> /etc/jrtsp/known_hosts'
sudo systemctl restart jrtsp
```

Erreur d'authentification : clé publique absente de `authorized_keys` sur le NAS, ou clé privée illisible par
`jrtsp` (`sudo ls -l /etc/jrtsp/id_ed25519` → `-rw------- jrtsp jrtsp`).

**Tampon RAM plein** (`df -h /var/lib/jrtsp/buffer` à 100 %, « No space left on device »)
Un stockage ne suit pas ou est en panne : le démon bascule sur le spool disque (et relance ffmpeg dessus en
urgence). Vérifier les stockages (`journalctl -u jrtsp | grep -i storage`) et le spool
(`df -h /var/lib/jrtsp/spool`). Si `/var/lib/jrtsp/buffer` n'est pas un tmpfs (`findmnt /var/lib/jrtsp/buffer`),
le journal l'indique au démarrage : `sudo systemctl enable --now var-lib-jrtsp-buffer.mount`.

**Heure fausse / fichiers datés de 1970**
`timedatectl` ; voir [Heure système](#heure-système).

**Mémoire**
`systemctl status jrtsp` affiche la mémoire utilisée (objectif < 300 Mo pour la JVM).
`free -m` ; le tmpfs compte dans `shared`.
