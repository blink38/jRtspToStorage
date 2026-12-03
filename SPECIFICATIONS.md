# jRtspToStorage — Spécifications et directives de développement

> Ce document est la **source de vérité** du projet. Toutes les décisions ci-dessous ont été validées
> avec le propriétaire du projet. Ne pas les remettre en cause sans lui demander son avis.
> En cas de doute ou de choix important non couvert ici : **demander avant de décider**.

---

## 1. Objectif

Démon Java (Spring Boot) qui capture en continu les flux RTSP de caméras **EZVIZ C6N** et stocke
les vidéos sur un ou plusieurs stockages situés **dans la maison** (pas de cloud EZVIZ).
Le serveur d'enregistrement est caché ; il peut s'agir d'un **Raspberry Pi 3**.

Le démon est lancé par **systemd**, lit un fichier `application.yml`, enregistre 24 h/24,
découpe en segments, envoie les segments vers les stockages, applique une rétention de N jours
et envoie des **alertes par e-mail**.

---

## 2. Décisions validées (récapitulatif)

| # | Sujet | Décision |
|---|-------|----------|
| 1 | Mode d'enregistrement | **Continu 24 h/24**, pas de détection de mouvement |
| 2 | Format / segments | **MKV (Matroska)**, segments de **1 min par défaut, configurable** dans `application.yml` |
| 3 | Configuration | Section `camera.flux` (format du propriétaire) + section `storages` nommée ; secrets via variables d'environnement (`EnvironmentFile` systemd) |
| 4 | Stockages par caméra | **Liste** de stockages par caméra (copie multiple possible) |
| 5 | Rétention | Ne garder que **N jours**, configurable **par stockage** |
| 6 | Arborescence distante | `<camera>/AAAA/MM/JJ/<camera>_AAAAMMJJ_HHmmss.mkv`, heure du serveur (Europe/Paris) |
| 7 | Bibliothèques stockage | SSH/SFTP : **Apache MINA SSHD** (`sshd-core` + `sshd-sftp`), clé privée ; MinIO : **SDK MinIO Java** |
| 8 | Pile | **Java 21**, **Spring Boot 4.2.0**, **Maven**, cible **Raspberry Pi 3** |
| 9 | Volumétrie | **2 caméras** pour l'instant (le code doit gérer N caméras) |
| 10 | Alertes | **E-mail** (SMTP) |
| — | Capture | **Jaffree** (wrapper de la CLI ffmpeg), `-c copy` (aucun ré-encodage) |
| 11 | Tampon avant envoi | **En mémoire** : tmpfs (disque virtuel en RAM) de **200 Mo**, configurable. **Disque local uniquement en secours** (stockage injoignable ou tampon trop rempli) |
| 12 | Envoi en continu | **Pour les stockages SSH** : le segment en cours est envoyé au fil de l'eau (`.live`), puis remplacé par la version finale indexée. MinIO : envoi du segment terminé uniquement |
| 13 | Horodatage | **`-use_wallclock_as_timestamps 1`** (configurable `recording.wallclock-timestamps`, défaut `true`) : la C6N n'envoie pas de RTCP en TCP, audio et vidéo seraient sinon décalés de plusieurs heures. Contrepartie acceptée : lecture légèrement saccadée (images horodatées à la réception) |
| 14 | Stockage local | Type **`local`** : un répertoire du serveur qui exécute le démon (ex. Pi de stockage avec SSD en SATA/USB). Segments **terminés** uniquement (pas de `.live`), écriture atomique. Le démon **ne crée jamais** `base-path` : disque non monté ⇒ stockage injoignable ⇒ spool |

### Décisions par défaut (prises faute de réponse explicite — modifiables)

- **Pas d'Actuator ni de serveur web** (`spring.main.web-application-type: none`) : économie de RAM sur le Pi 3.
  La supervision se fait par journald + alertes e-mail.
- Rétention par défaut : **30 jours** si `retention-days` n'est pas précisé.
- `groupId` Maven : `org.jrtsptostorage`, `artifactId` : `jrtsp-to-storage`, package racine `org.jrtsptostorage`.
- Si la version **Spring Boot 4.2.0** n'est pas disponible sur Maven Central au moment du développement,
  **demander** au propriétaire plutôt que de choisir une autre version.

---

## 3. Contexte matériel et caméra

### Caméra de référence
- Modèle : EZVIZ C6N
- URL flux principal : `rtsp://192.168.0.94:554/h264/ch1/main/av_stream`
- Utilisateur : `admin` — mot de passe : **fourni par le propriétaire, ne jamais l'écrire dans le dépôt**
  (le mettre uniquement dans un fichier `.env` local ignoré par git, ou le demander).
- Vidéo attendue : H.264. Audio : **AAC ou G.711 A-law** selon le réglage de la caméra → le MKV accepte les deux.
- **Première tâche concrète** : lancer `ffprobe` sur la vraie caméra (depuis une machine du réseau
  domestique) pour relever codec vidéo, résolution, fps, GOP, codec audio et débit. Noter le résultat
  dans `docs/camera-c6n-ffprobe.md`. Estimation à confirmer : 1–2 Mbit/s soit 10–20 Go/jour/caméra.

### Raspberry Pi 3 — contraintes à respecter
- **OS 64 bits obligatoire** (Raspberry Pi OS Lite 64 bits / aarch64). Java 21 : `openjdk-21-jre-headless`
  (Debian 13 « Trixie ») ou Eclipse Temurin 21 aarch64.
- **1 Go de RAM** : JVM limitée (`-Xmx192m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`), pas de dépendances lourdes,
  pas de serveur web. Activer les threads virtuels (`spring.threads.virtual.enabled: true`).
- **Tampon en RAM** : les segments sont écrits dans un **tmpfs de 200 Mo** (`/var/lib/jrtsp/buffer`), donc
  aucune écriture sur la carte SD en fonctionnement normal. Le **spool disque** (`/var/lib/jrtsp/spool`) ne sert
  qu'en secours ; la documentation doit recommander de le placer sur un **disque/clé USB**, pas sur la carte SD.
- **Budget mémoire indicatif** (1 Go) : OS Lite sans interface graphique ~150 Mo, JVM ~250–300 Mo RSS,
  2 ffmpeg ~80 Mo, tmpfs jusqu'à 200 Mo → ~700–750 Mo. Recommander `gpu_mem=16` dans `/boot/firmware/config.txt`.
  Ordre de grandeur des segments (à confirmer par ffprobe) : ~15 Mo par minute et par caméra à 2 Mbit/s ;
  un tampon de 200 Mo absorbe ~6 min de retard d'envoi pour 2 caméras.
- **Pas d'horloge matérielle (RTC)** : après une coupure de courant, l'heure est fausse tant que NTP
  n'a pas synchronisé → l'unité systemd doit démarrer **après la synchronisation horaire**
  (`After=time-sync.target`, `Wants=time-sync.target`, et activer `systemd-time-wait-sync.service`).
  En complément, le démon refuse de démarrer l'enregistrement si l'année système < 2024 (log + réessai).
- Réseau Ethernet 100 Mbit/s : largement suffisant pour 2 caméras.
- `ffmpeg` installé via apt (`apt install ffmpeg`). Chemin configurable.

---

## 4. Architecture

```
 Caméra RTSP ──► CameraSupervisor (1 par caméra)
                    └─ StreamRecorder (Jaffree → ffmpeg -c copy -f segment)
                          écrit dans buffer/<camera>/<camera>_AAAAMMJJ_HHmmss.mkv   (tmpfs, RAM)
                                   │
                 LiveSshStreamer : pendant l'écriture, copie au fil de l'eau le segment en cours
                                   vers chaque stockage SSH  →  <nom>.mkv.live
                                   │
                 SegmentScanner : détecte les segments terminés (buffer + spool disque)
                                   ▼
                 UploadService : envoie la version finale (indexée) vers chaque stockage (retries)
                                   puis supprime le .live distant
                                   ▼
                 suppression locale quand TOUS les stockages ont confirmé
                 BufferManager : bascule vers le spool disque si stockage injoignable / tampon trop plein
                 LiveSegmentRecovery : répare les .live orphelins (après coupure) → .mkv indexé
                 RetentionService : supprime sur chaque stockage ce qui a plus de N jours
                 AlertService : e-mails (caméra hors ligne, stockage injoignable, bascule disque…)
```

### Découpage en packages

```
org.jrtsptostorage
├── JRtspToStorageApplication
├── config/        @ConfigurationProperties (records) + validation (@Validated, Bean Validation)
├── recording/     StreamRecorder (interface), JaffreeStreamRecorder, FfmpegCommandBuilder,
│                  CameraSupervisor, RecordingManager (SmartLifecycle), Backoff
├── spool/         BufferManager (tmpfs + bascule disque), SegmentScanner, UploadStateStore (fichiers marqueurs)
├── storage/       VideoStorage (interface), LiveCapableStorage (interface), StorageRegistry,
│                  RemotePathResolver, StorageException
│   ├── ssh/       SftpVideoStorage (MINA SSHD, implémente aussi LiveCapableStorage)
│   ├── minio/     MinioVideoStorage (SDK MinIO)
│   └── local/     LocalVideoStorage (répertoire local, java.nio)
├── upload/        UploadService, LiveSshStreamer
├── recovery/      LiveSegmentRecovery (réparation des .live orphelins)
├── retention/     RetentionService
├── alerting/      AlertService, AlertThrottler, MailAlertNotifier, AlertType
└── util/          RtspUrls (encodage identifiants + masquage), configuration du Clock
```

Toute logique dépendant du temps reçoit un `java.time.Clock` injecté (bean `Clock` en Europe/Paris)
pour être testable.

---

## 5. Configuration (`application.yml`)

Le format `camera.flux` est imposé par le propriétaire. Exemple complet de référence :

```yaml
spring:
  main:
    web-application-type: none
  threads:
    virtual:
      enabled: true
  mail:
    host: ${SMTP_HOST}
    port: ${SMTP_PORT:587}
    username: ${SMTP_USERNAME}
    password: ${SMTP_PASSWORD}
    properties:
      mail.smtp.auth: true
      mail.smtp.starttls.enable: true
      mail.smtp.ssl.enable: ${SMTP_SSL:false}

recording:
  ffmpeg-path: /usr/bin/ffmpeg
  segment-duration: 1m          # durée des segments (configurable, demandé par le propriétaire)
  rtsp-transport: tcp
  socket-timeout: 10s           # option ffmpeg -timeout
  stall-timeout: 30s            # aucun progrès ffmpeg pendant ce délai → redémarrage
  wallclock-timestamps: true    # -use_wallclock_as_timestamps 1 (synchro audio/vidéo, cf. décision 13)
  restart-backoff:
    initial: 2s
    max: 5m
    multiplier: 2.0

buffer:                         # tampon en RAM (tmpfs monté par systemd)
  directory: /var/lib/jrtsp/buffer
  max-size: 200MB               # doit correspondre à la taille du tmpfs
  fallback-threshold: 70        # en % : au-delà, les segments terminés les plus anciens partent sur le spool disque
  emergency-threshold: 90       # en % : au-delà, ffmpeg est relancé en écrivant directement sur le spool disque
  recovery-threshold: 50        # en % : retour à l'écriture en RAM quand l'occupation redescend sous ce seuil
  max-wait: 2m                  # un segment terminé non envoyé partout au bout de ce délai part sur le disque

spool:                          # secours sur disque (clé/disque USB recommandé)
  directory: /var/lib/jrtsp/spool
  max-size: 8GB                 # au-delà : suppression des plus anciens segments non envoyés + alerte
  scan-interval: 5s

upload:
  parallelism: 2
  retry-backoff:
    initial: 10s
    max: 10m
    multiplier: 2.0
  live:
    flush-interval: 2s          # fréquence d'envoi des nouveaux octets du segment en cours (SSH)

recovery:
  live-segments:
    enabled: true
    on-startup: true
    cron: "0 */15 * * * *"      # recherche périodique de .live orphelins
    min-age: 3m                 # un .live plus vieux que ça sans .mkv correspondant est considéré orphelin

retention:
  cron: "0 30 3 * * *"          # tous les jours à 03:30
  default-retention-days: 30

alerting:
  enabled: true
  from: jrtsp@maison.local
  to:
    - proprietaire@example.com
  camera-offline-after: 5m
  storage-unreachable-after: 15m
  spool-usage-warning: 80       # en %
  repeat-interval: 6h           # pas plus d'un e-mail identique par intervalle
  send-recovery: true
  send-startup: true            # e-mail au démarrage du démon (détecte coupures de courant/reboots)

camera:
  flux:
    salon:
      flux:
        url: rtsp://192.168.0.94:554/h264/ch1/main/av_stream
        user: admin
        password: ${CAM_SALON_PASSWORD}
      storages: [nas-cache, minio-local]
    entree:
      flux:
        url: rtsp://192.168.0.95:554/h264/ch1/main/av_stream
        user: admin
        password: ${CAM_ENTREE_PASSWORD}
      storages: [nas-cache]

storages:
  nas-cache:
    type: ssh
    host: 192.168.0.10
    port: 22
    user: jrtsp
    private-key: /etc/jrtsp/id_ed25519
    private-key-passphrase: ${SSH_KEY_PASSPHRASE:}   # optionnel
    known-hosts: /etc/jrtsp/known_hosts
    base-path: /data/videos
    retention-days: 30
    live-streaming: true          # envoi en continu du segment en cours (défaut true pour ssh)
  minio-local:
    type: minio
    endpoint: http://192.168.0.11:9000
    bucket: cameras
    access-key: ${MINIO_ACCESS_KEY}
    secret-key: ${MINIO_SECRET_KEY}
    create-bucket: true
    retention-days: 15
  ssd:
    type: local                   # répertoire du serveur qui exécute le démon
    base-path: /mnt/ssd/jrtsp     # sous-répertoire du point de montage, jamais créé par le démon
    retention-days: 60
```

### Règles de validation (au démarrage, échec explicite si invalide)
- Nom de caméra et nom de stockage : `^[a-z0-9_-]+$`.
- Chaque caméra a au moins un stockage ; chaque stockage référencé existe dans `storages`.
- `type` ∈ {`ssh`, `minio`, `local`} ; champs obligatoires selon le type (`local` : `base-path`, chemin absolu).
- URL commençant par `rtsp://` ; ne doit **pas** contenir d'identifiants (ils sont dans `user`/`password`).
- `segment-duration` entre 10 s et 1 h ; `retention-days` ≥ 1.
- `live-streaming` interdit (erreur de validation) sur un stockage `minio` ou `local`.
- `base-path` d'un stockage `local` absent au démarrage : pas une erreur (disque non monté) ; avertissement, le
  stockage est injoignable et les segments vont au spool.
- Seuils du tampon : `recovery-threshold` < `fallback-threshold` < `emergency-threshold` ≤ 100.
- Le répertoire `buffer.directory` doit exister et être accessible en écriture ; avertissement (log WARN) s'il
  n'est pas un tmpfs (détection via `/proc/mounts`).
- Fichier de clé privée et `known_hosts` lisibles.

### Secrets
- Jamais en clair dans `application.yml` versionné : placeholders `${...}`.
- En production : `/etc/jrtsp/jrtsp.env` (mode 600, root) chargé par `EnvironmentFile=` de systemd.
- Fournir `deploy/jrtsp.env.example` sans valeurs réelles. `.gitignore` doit exclure `*.env` (sauf `.example`).

---

## 6. Capture (Jaffree / ffmpeg)

### Commande ffmpeg cible (construite par `FfmpegCommandBuilder`)

```
ffmpeg -hide_banner -loglevel warning
  -rtsp_transport tcp -timeout 10000000 -use_wallclock_as_timestamps 1
  -i rtsp://admin:<mdp-url-encodé>@192.168.0.94:554/h264/ch1/main/av_stream
  -map 0:v:0 -map 0:a? -c copy
  -f segment -segment_time 60 -segment_atclocktime 1
  -segment_format matroska -reset_timestamps 1 -strftime 1
  /var/lib/jrtsp/buffer/salon/salon_%Y%m%d_%H%M%S.mkv
```

- Sortie normale : le **tampon RAM** (`buffer.directory`). En **mode urgence** (tampon > `emergency-threshold`,
  ou erreur d'écriture « No space left on device »), le superviseur relance ffmpeg avec pour sortie le
  **spool disque**, puis revient au tampon RAM quand l'occupation repasse sous `recovery-threshold`
  (au changement de segment, pour ne pas couper un segment en cours sans raison).
- ffmpeg écrit dans un fichier local seekable : à la fin de chaque segment, il revient au début du fichier pour y
  écrire durée et index (Cues). Le fichier **local** terminé est donc **déjà indexé** ; c'est lui qui est envoyé
  comme version finale.

- `-c copy` : **aucun ré-encodage** (CPU minimal, indispensable sur Pi 3).
- `-map 0:a?` : l'audio est optionnel (pas d'échec si la caméra n'en envoie pas).
- `-segment_atclocktime 1` : segments alignés sur l'horloge (18:45:00, 18:46:00…).
- **Ne pas** passer `-nostdin` : l'arrêt gracieux de Jaffree (`graceStop()`) envoie `q` sur stdin.
- Identifiants **URL-encodés** dans l'URL passée à ffmpeg.
- **Toute URL loggée doit être masquée** : `rtsp://admin:***@192.168.0.94:554/...`. Idem pour les messages d'erreur
  ffmpeg relayés dans les logs et les e-mails.
- Le chemin de l'exécutable ffmpeg vient de `recording.ffmpeg-path`.

### Supervision (`CameraSupervisor`)
- Un superviseur par caméra (thread virtuel), démarré/arrêté par `RecordingManager` (`SmartLifecycle`).
- Si ffmpeg se termine (quelle qu'en soit la raison) → relance avec **backoff exponentiel**
  (`restart-backoff`), remis à zéro après un enregistrement stable de plus de `segment-duration`.
- **Chien de garde** : via le `ProgressListener` de Jaffree, si ni la taille ni le nombre d'images n'avancent
  pendant `stall-timeout` → `forceStop()` puis relance.
- Attention : Jaffree ne lève une exception que sur code retour non nul ; vérifier aussi qu'un segment
  est effectivement produit/grossit.
- Arrêt du démon (SIGTERM) : `graceStop()` de chaque ffmpeg (le segment en cours est finalisé et reste lisible),
  `forceStop()` après 10 s. Puis tentative d'envoi des segments restants dans la limite du `TimeoutStopSec` ;
  les segments du tampon RAM encore non envoyés partout sont **déplacés vers le spool disque** avant l'arrêt
  (le tmpfs ne survit pas à un redémarrage du Pi).
- États exposés à `AlertService` : `RECORDING`, `RECONNECTING`, `OFFLINE` (déclenche l'alerte après `camera-offline-after`).

---

## 7. Spool, envoi, suppression locale

### Détection d'un segment terminé (`SegmentScanner`)
Un fichier `spool/<camera>/*.mkv` est **terminé** si :
- un segment plus récent existe pour la même caméra, **ou**
- aucun ffmpeg n'est en cours pour cette caméra.
Au démarrage, tous les fichiers présents dans le spool sont considérés terminés (reprise après crash/coupure).
Les fichiers vides (0 octet) sont supprimés.

### Envoi (`UploadService`)
- File de travail alimentée par le scanner, `upload.parallelism` envois simultanés.
- Pour chaque segment, envoi vers **chacun** des stockages de la caméra, indépendamment.
- État persistant par stockage via fichiers marqueurs : `salon_20261129_184500.mkv.uploaded-<storage>`
  (survit aux redémarrages ; un segment déjà envoyé vers un stockage n'y est pas renvoyé).
- Échec → nouvelle tentative avec backoff (`upload.retry-backoff`), sans bloquer les autres stockages.
- Le fichier local (et ses marqueurs) est supprimé **uniquement** quand tous ses stockages ont confirmé.
- Clé distante calculée par `RemotePathResolver` à partir du nom de fichier :
  `salon_20261129_184500.mkv` → `salon/2026/11/29/salon_20261129_184500.mkv`.

### Spool plein
- Si la taille du spool dépasse `spool.max-size` : suppression des **plus anciens** segments non envoyés
  (on privilégie les images les plus récentes) + alerte `SEGMENTS_DROPPED`.
- Alerte `SPOOL_NEARLY_FULL` au-delà de `spool-usage-warning` %.

---

## 8. Stockages

### Interface

```java
public interface VideoStorage {
    String name();
    /** Envoi atomique : le fichier n'est visible sous remoteKey qu'une fois complet. */
    void upload(Path localFile, String remoteKey) throws StorageException;
    /** Supprime tout ce dont la date (déduite du chemin) est strictement antérieure à cutoff. Retourne le nombre d'éléments supprimés. */
    int deleteOlderThan(LocalDate cutoff) throws StorageException;
    /** Vérification légère de disponibilité. */
    boolean isReachable();
}
```

`StorageRegistry` instancie les stockages à partir de `storages` (fabrique par `type`).

### SSH / SFTP — `SftpVideoStorage` (Apache MINA SSHD)
- Authentification **uniquement par clé privée** (ed25519 / RSA), passphrase optionnelle.
- **Vérification stricte** de la clé d'hôte via le fichier `known-hosts` (aucune acceptation automatique).
- Création récursive des répertoires `<base-path>/<camera>/AAAA/MM/JJ`.
- Envoi atomique : écrire `<nom>.part` puis renommer ; vérifier la taille après envoi.
- Session réutilisée, reconnexion automatique si fermée.
- Rétention : parcourir `<base-path>/<camera>/AAAA/MM/JJ`, supprimer les jours < cutoff (date tirée du **chemin**,
  pas du mtime), puis supprimer les répertoires mois/année devenus vides.

### MinIO — `MinioVideoStorage` (SDK MinIO Java)
- `create-bucket: true` → création du bucket s'il n'existe pas.
- `putObject` avec `Content-Type: video/x-matroska` (atomique côté S3).
- Rétention : lister par préfixe `<camera>/`, déduire la date de la clé, suppression par lots (`removeObjects`).

### Local — `LocalVideoStorage` (java.nio)
- Pour exécuter le démon directement sur le serveur qui porte les disques (pas de Pi supplémentaire).
- Le tampon reste en tmpfs : ffmpeg n'écrit jamais directement sur le disque de stockage.
- Envoi atomique : copie vers `<nom>.part` dans le répertoire final, `fsync`, vérification de la taille,
  puis renommage atomique (`ATOMIC_MOVE`).
- `base-path` n'est **jamais créé** par le démon (les sous-répertoires `<camera>/AAAA/MM/JJ` le sont) :
  le placer dans un sous-répertoire du point de montage (`/mnt/ssd/jrtsp`, pas `/mnt/ssd`). Disque non monté
  ⇒ répertoire absent ⇒ `isReachable()` faux ⇒ spool + alerte, au lieu de remplir la carte SD.
- Joignable = `base-path` existe, est un répertoire et est accessible en écriture.
- Clés normalisées et confinées sous `base-path` (refus de `..`).
- Rétention : même parcours `<camera>/AAAA/MM/JJ` que SSH, date tirée du chemin, répertoires vides supprimés.
- systemd (`ProtectSystem=strict`) : `install.sh` génère le drop-in `jrtsp.service.d/local-storage.conf`
  avec `ReadWritePaths=-<base-path>` pour chaque stockage `local` (`-` : chemin absent toléré au démarrage).

---

## 9. Rétention (`RetentionService`)
- Tâche planifiée (`retention.cron`, défaut 03:30 chaque jour) + une exécution au démarrage.
- Pour chaque stockage : `cutoff = aujourd'hui - retention-days` (défaut `retention.default-retention-days`).
- Échec → log + alerte `RETENTION_FAILED`.
- Le spool local n'est pas concerné (il est vidé par l'envoi).

---

## 10. Alertes e-mail (`AlertService`)
- `spring-boot-starter-mail`, configuration SMTP standard `spring.mail.*`.
- Types : `DAEMON_STARTED`, `CAMERA_OFFLINE`, `CAMERA_RECOVERED`, `STORAGE_UNREACHABLE`, `STORAGE_RECOVERED`,
  `SPOOL_NEARLY_FULL`, `SEGMENTS_DROPPED`, `RETENTION_FAILED`.
- Anti-spam : une même alerte (type + caméra/stockage) n'est pas renvoyée avant `repeat-interval`.
- Rétablissement : e-mail `*_RECOVERED` si `send-recovery`.
- Contenu : objet clair (`[jRtsp] Caméra salon hors ligne depuis 5 min`), corps texte avec horodatage,
  dernière erreur (**URL masquées**), nom d'hôte.
- Un échec d'envoi d'e-mail est loggé mais ne doit jamais perturber l'enregistrement.
- `alerting.enabled: false` désactive tout (utile en dev).

---

## 11. Logs
- Logback par défaut de Spring Boot vers la sortie standard (récupérée par journald). Pas de fichier de log
  sur la carte SD.
- Niveau INFO : démarrage/arrêt caméra, segment envoyé (nom, taille, durée d'envoi), erreurs.
- Jamais de mot de passe, passphrase, secret key ni URL non masquée.

---

## 12. Packaging et déploiement

Fichiers à fournir dans `deploy/` :
- `jrtsp.service` (unité systemd) :
  - `User=jrtsp`, `Group=jrtsp`
  - `After=network-online.target time-sync.target`, `Wants=network-online.target time-sync.target`
  - `EnvironmentFile=/etc/jrtsp/jrtsp.env`
  - `ExecStart=/usr/bin/java -Xmx192m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m -jar /opt/jrtsp/jrtsp-to-storage.jar --spring.config.additional-location=file:/etc/jrtsp/application.yml`
  - `Restart=always`, `RestartSec=10`, `TimeoutStopSec=60`
  - Durcissement : `NoNewPrivileges=true`, `ProtectSystem=strict`, `ProtectHome=true`, `PrivateTmp=true`,
    `ReadWritePaths=/var/lib/jrtsp` (plus le `base-path` des stockages `local`, drop-in généré par `install.sh`)
- `jrtsp.env.example`
- `application.yml.example` (exemple de la section 5)
- `install.sh` : crée l'utilisateur `jrtsp`, les répertoires (`/opt/jrtsp`, `/etc/jrtsp`, `/var/lib/jrtsp/spool`),
  copie jar et fichiers, droits (600 sur env et clé), active `systemd-time-wait-sync.service` et l'unité ;
  génère le drop-in `ReadWritePaths` des stockages `local` (régénéré à chaque exécution).
- `README.md` à la racine : prérequis (Pi OS 64 bits, Java 21, ffmpeg), activation RTSP sur la C6N
  (code de vérification = mot de passe), génération de la clé SSH + `known_hosts` (`ssh-keyscan`),
  installation, commandes `journalctl -u jrtsp -f`, recommandation spool sur disque USB, lecture des MKV (VLC).

Build : `mvn clean verify` produit le jar exécutable (`spring-boot-maven-plugin`).

---

## 13. Tests

### Outillage
- JUnit 5, AssertJ, Mockito (via `spring-boot-starter-test`).
- **Surefire** : tests unitaires `*Test`. **Failsafe** : tests d'intégration `*IT`. `mvn verify` exécute les deux.
- Testcontainers pour l'intégration (Docker requis sur la machine de dev). ffmpeg/ffprobe requis localement.
- JaCoCo : rapport de couverture ; objectif ≥ 80 % sur `config`, `recording` (hors exécution ffmpeg),
  `spool`, `upload`, `retention`, `alerting`, `util`.

### Tests unitaires (sans réseau, sans ffmpeg réel)
- Liaison et validation de la configuration (cas valides et chaque cas invalide de la section 5).
- `FfmpegCommandBuilder` : arguments exacts, durée de segment, encodage des identifiants (caractères spéciaux `@ : / %`).
- Masquage des URL (`RtspUrls`) y compris dans des messages d'erreur arbitraires.
- `RemotePathResolver` : nom de fichier → clé distante ; noms invalides rejetés.
- `SegmentScanner` : règles de complétude, fichiers vides, reprise au démarrage.
- `UploadService` : multi-stockages, marqueurs, retries, suppression locale seulement après tous les succès, spool plein.
- `RetentionService` : calcul du cutoff (avec `Clock` fixe), changements de mois/année.
- `AlertService` / `AlertThrottler` : seuils, anti-spam, rétablissement, échec SMTP sans propagation.
- `Backoff` et `CameraSupervisor` avec un `StreamRecorder` simulé (arrêts, blocages, relances).

### Tests d'intégration (Testcontainers)
- **Fausse caméra** : conteneur `bluenviron/mediamtx` + publication ffmpeg d'une mire (`testsrc` + `sine`)
  en H.264, avec deux variantes audio : **AAC** et **pcm_alaw** (G.711 A-law), et une variante sans audio.
- **SFTP** : conteneur `atmoz/sftp` configuré avec une clé publique générée pour le test + `known_hosts` généré.
- **MinIO** : module Testcontainers MinIO.
- **SMTP** : GreenMail (conteneur ou embarqué) pour vérifier les e-mails.
- Scénarios (avec `segment-duration` réduit à ~10 s) :
  1. Bout en bout : segments présents sur SFTP **et** MinIO avec la bonne arborescence, lisibles (`ffprobe` OK),
     spool vidé.
  2. Coupure caméra (arrêt du publisher) → reconnexion automatique, e-mail `CAMERA_OFFLINE` puis `CAMERA_RECOVERED`.
  3. Stockage arrêté → accumulation dans le spool → redémarrage du stockage → rattrapage complet, e-mails associés.
  4. Rétention : objets/dossiers datés artificiellement anciens supprimés, récents conservés.
  5. Arrêt gracieux du contexte Spring : dernier segment finalisé et lisible.
  6. Clé d'hôte SSH inconnue → connexion refusée.

### Test manuel sur la vraie caméra
- Script `scripts/smoke-test-camera.sh` : `ffprobe` + capture de 30 s en MKV avec la commande de la section 6,
  identifiants lus depuis l'environnement.

---

## 14. Organisation du travail (agents)

La session principale **coordonne** : elle rédige le squelette, découpe le travail, lance les agents, intègre,
relit et exécute `mvn verify`. Chaque agent a une tâche **précise et indépendante** et un périmètre de fichiers
qui lui est propre (pas de modification hors périmètre ; signaler à la session principale si nécessaire).

**Phase 0 — session principale**
- Vérifier les outils : Java 21, Maven, Docker, ffmpeg/ffprobe.
- `ffprobe` sur la vraie caméra (identifiants demandés au propriétaire ou lus d'un `.env` local) → `docs/camera-c6n-ffprobe.md`.
- Squelette : `pom.xml`, packages, classes de configuration (records), interfaces `StreamRecorder`, `VideoStorage`,
  types d'événements d'alerte, `.gitignore`. Compilation OK. Commit.

**Phase 1 — agents d'implémentation (en parallèle)**
- *Agent capture* : `recording/`, `spool/` (scanner), `util/`.
- *Agent stockages* : `storage/`, `storage/ssh/`, `storage/minio/`, `retention/`.
- *Agent envoi & alertes* : `upload/`, `alerting/`.
- *Agent packaging & docs* : `deploy/`, `scripts/`, `README.md`.

**Phase 2 — agents de test (en parallèle, ne modifient pas le code de production)**
- *Agent tests unitaires* : `src/test/java/**/*Test.java`.
- *Agent tests d'intégration* : `src/test/java/**/*IT.java` + ressources de test (conteneurs, clés de test).
- Ils remontent les anomalies trouvées ; la session principale (ou l'agent d'implémentation concerné) corrige.

**Phase 3 — session principale**
- `mvn clean verify` vert, relecture complète (sécurité : secrets, masquage, known_hosts), smoke test sur la vraie caméra,
  vérification de la RAM consommée (objectif < 300 Mo RSS).

### Règles communes
- Code et commentaires en anglais, documentation utilisateur (README) en français.
- Aucun secret réel dans le dépôt (mot de passe caméra, clés, identifiants SMTP/MinIO).
- Toute décision importante non couverte par ce document → **demander au propriétaire**.
- Commits atomiques et messages explicites.

---

## 15. Hors périmètre (version 1)
- Détection de mouvement, interface web de consultation, ré-encodage, flux secondaire basse résolution,
  chiffrement des vidéos au repos, notifications autres que l'e-mail, onduleur/coupures de courant (recommandé
  dans le README mais non géré par le logiciel).
