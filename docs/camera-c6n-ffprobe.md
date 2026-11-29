# EZVIZ C6N — relevé ffprobe

Relevé effectué le 2026-11-29 depuis une machine du réseau domestique (ffmpeg/ffprobe 6.1.1),
sur le flux principal `rtsp://admin:***@192.168.0.94:554/h264/ch1/main/av_stream` en transport TCP.

## Flux

| Caractéristique | Valeur relevée | Attendu dans la spec |
|---|---|---|
| Codec vidéo | **H.265 / HEVC**, profil Main, level 5.0 (150) | H.264 |
| Résolution | **2880 × 1620** (codée 2880 × 1632) | — |
| Images/s | **15** (constant) | — |
| GOP | 1 image clé toutes les **~4 s** (60 images), pas de B-frames | — |
| Format pixel | yuvj420p, bt709, pleine plage | — |
| Audio | **désactivé par défaut** sur la caméra. Une fois activé : **AAC LC, 16 kHz, mono** (`mpeg4-generic/16000/1`) | AAC ou G.711 A-law |
| Débit moyen | **~0,98 Mbit/s** sans audio (3,69 Mo pour 30 s). L'audio AAC ajoute quelques dizaines de kbit/s | 1–2 Mbit/s |

> Malgré le chemin `/h264/` de l'URL, la caméra envoie du HEVC. Le MKV le transporte sans difficulté
> en `-c copy` (aucun décodage, donc aucun coût CPU supplémentaire sur le Pi 3). VLC et ffplay le lisent ;
> certains navigateurs non.

## Volumétrie déduite

| Grandeur | Valeur |
|---|---|
| Segment de 1 min | **~7,4 Mo** |
| Par jour et par caméra | **~10,6 Go** |
| Rétention 30 jours, 1 caméra | ~320 Go |
| Tampon tmpfs 200 Mo, 2 caméras | absorbe **~13 min** de retard d'envoi |

## Validation de la commande de segmentation (spec §6)

Commande de la §6 exécutée telle quelle avec `-segment_time 10` pendant 25 s :

```
salon_20261129_202840.mkv  1 424 664 octets  11,93 s
salon_20261129_202851.mkv  1 382 876 octets  12,00 s
salon_20261129_202903.mkv    278 660 octets   1,07 s  (fin de capture)
```

- Les fichiers terminés sont indexés et lisibles par ffprobe.
- **Les coupures se font sur les images clés** : avec un GOP de 4 s, un segment dure la durée demandée
  à ±4 s près, et l'horodatage du nom n'est pas exactement aligné sur la minute (ex. `18:46:03`).
  Le nom reflète l'heure réelle de début du segment, ce qui convient à l'arborescence et à la rétention.
- Avertissements ffmpeg non bloquants au démarrage du flux : `Timestamps are unset in a packet` et
  `Non-monotonic DTS` sur le premier paquet (fréquent avec le RTSP de ces caméras).

## Conséquences pour le projet

- Commande revalidée **avec l'audio activé** : segments `hevc` + `aac` lisibles, décodage complet sans erreur.
- Les tests d'intégration ajoutent deux variantes de fausse caméra qui reproduisent la vraie C6N :
  **HEVC + AAC 16 kHz mono** et **HEVC sans audio**.
- `-map 0:a?` reste indispensable : la piste audio dépend d'un réglage de la caméra.
