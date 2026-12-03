#!/usr/bin/env bash
# Installation (ou mise à jour) de jRtspToStorage sur un Raspberry Pi OS 64 bits / Debian.
#
# Usage : sudo deploy/install.sh [chemin/vers/jrtsp-to-storage.jar]
#         (par défaut : target/jrtsp-to-storage.jar à la racine du dépôt)
#
# Idempotent : peut être relancé à chaque nouvelle version du jar. La configuration existante
# (/etc/jrtsp/application.yml, /etc/jrtsp/jrtsp.env) n'est jamais écrasée.
set -euo pipefail

readonly SERVICE_USER=jrtsp
readonly SERVICE_GROUP=jrtsp
readonly OPT_DIR=/opt/jrtsp
readonly ETC_DIR=/etc/jrtsp
readonly VAR_DIR=/var/lib/jrtsp
readonly SPOOL_DIR=${VAR_DIR}/spool
readonly BUFFER_DIR=${VAR_DIR}/buffer
readonly UNIT_DIR=/etc/systemd/system
readonly SERVICE_UNIT=jrtsp.service
readonly MOUNT_UNIT=var-lib-jrtsp-buffer.mount
# Drop-in géré par ce script (régénéré à chaque exécution) : ReadWritePaths des stockages de type local.
# Les personnalisations manuelles vont dans override.conf (systemctl edit jrtsp), jamais écrasé.
readonly DROPIN_DIR=${UNIT_DIR}/${SERVICE_UNIT}.d
readonly LOCAL_STORAGE_DROPIN=${DROPIN_DIR}/local-storage.conf
readonly JAVA_BIN=/usr/bin/java
readonly MIN_JAVA_VERSION=21

SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
readonly SCRIPT_DIR
readonly REPO_DIR=${SCRIPT_DIR%/*}
readonly JAR_SOURCE=${1:-${REPO_DIR}/target/jrtsp-to-storage.jar}

info() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mATTENTION :\033[0m %s\n' "$*" >&2; }
die() {
    printf '\033[1;31mERREUR :\033[0m %s\n' "$*" >&2
    exit 1
}

check_prerequisites() {
    [[ ${EUID} -eq 0 ]] || die "ce script doit être lancé en root : sudo $0 $*"
    command -v systemctl >/dev/null || die "systemd est requis."

    [[ -f ${JAR_SOURCE} ]] || die "jar introuvable : ${JAR_SOURCE}
  Construire le projet (mvn clean verify) ou passer le chemin du jar en argument."

    [[ -x ${JAVA_BIN} ]] || die "${JAVA_BIN} introuvable (chemin utilisé par l'unité systemd).
  Installer Java ${MIN_JAVA_VERSION} : sudo apt install openjdk-21-jre-headless
  (ou Eclipse Temurin 21 aarch64 installé via son dépôt apt, qui fournit ${JAVA_BIN})."

    local version_line major
    version_line=$("${JAVA_BIN}" -version 2>&1 | head -n 1)
    major=$(sed -E 's/.*version "([0-9]+).*/\1/' <<<"${version_line}")
    [[ ${major} =~ ^[0-9]+$ ]] || die "impossible de lire la version de Java : ${version_line}"
    ((major >= MIN_JAVA_VERSION)) || die "Java ${MIN_JAVA_VERSION} minimum requis, trouvé : ${version_line}
  sudo apt install openjdk-21-jre-headless puis, si besoin : sudo update-alternatives --config java"

    if ! command -v ffmpeg >/dev/null; then
        die "ffmpeg introuvable. L'installer : sudo apt install ffmpeg"
    fi
    if [[ ! -x /usr/bin/ffmpeg ]]; then
        warn "ffmpeg n'est pas dans /usr/bin/ffmpeg ($(command -v ffmpeg)) : adapter recording.ffmpeg-path dans ${ETC_DIR}/application.yml."
    fi

    if [[ $(uname -m) != aarch64 ]]; then
        warn "architecture $(uname -m) : un OS 64 bits (aarch64) est recommandé sur le Raspberry Pi 3."
    fi
}

create_user() {
    if ! getent group "${SERVICE_GROUP}" >/dev/null; then
        info "Création du groupe système ${SERVICE_GROUP}"
        groupadd --system "${SERVICE_GROUP}"
    fi
    if ! getent passwd "${SERVICE_USER}" >/dev/null; then
        info "Création de l'utilisateur système ${SERVICE_USER}"
        useradd --system --gid "${SERVICE_GROUP}" --no-create-home --home-dir /nonexistent \
            --shell /usr/sbin/nologin --comment "jRtspToStorage" "${SERVICE_USER}"
    fi
}

create_directories() {
    info "Création des répertoires"
    install -d -m 755 -o root -g root "${OPT_DIR}"
    install -d -m 750 -o root -g "${SERVICE_GROUP}" "${ETC_DIR}"
    install -d -m 750 -o "${SERVICE_USER}" -g "${SERVICE_GROUP}" "${VAR_DIR}" "${SPOOL_DIR}"
    # Point de montage du tmpfs : s'il est déjà monté, on ne touche pas à son contenu.
    if ! mountpoint -q "${BUFFER_DIR}"; then
        install -d -m 750 -o "${SERVICE_USER}" -g "${SERVICE_GROUP}" "${BUFFER_DIR}"
    fi
    if [[ $(findmnt -n -o SOURCE --target "${SPOOL_DIR}") == /dev/mmcblk* ]]; then
        warn "${SPOOL_DIR} est sur la carte SD : il est recommandé de le placer sur une clé/un disque USB (voir README)."
    fi
}

install_files() {
    info "Installation du jar dans ${OPT_DIR}"
    install -m 644 -o root -g root "${JAR_SOURCE}" "${OPT_DIR}/jrtsp-to-storage.jar"
    if [[ -f ${REPO_DIR}/README.md ]]; then
        install -m 644 -o root -g root "${REPO_DIR}/README.md" "${OPT_DIR}/README.md"
    fi

    info "Installation des unités systemd"
    install -m 644 -o root -g root "${SCRIPT_DIR}/${SERVICE_UNIT}" "${UNIT_DIR}/${SERVICE_UNIT}"
    # Identifiants numériques dans les options du tmpfs (indépendant de la résolution des noms au montage).
    local uid gid
    uid=$(id -u "${SERVICE_USER}")
    gid=$(getent group "${SERVICE_GROUP}" | cut -d: -f3)
    sed -e "s/uid=${SERVICE_USER}/uid=${uid}/" -e "s/gid=${SERVICE_GROUP}/gid=${gid}/" \
        "${SCRIPT_DIR}/${MOUNT_UNIT}" >"${UNIT_DIR}/${MOUNT_UNIT}"
    chmod 644 "${UNIT_DIR}/${MOUNT_UNIT}"

    if [[ ! -e ${ETC_DIR}/application.yml ]]; then
        info "Création de ${ETC_DIR}/application.yml (exemple à adapter)"
        install -m 640 -o root -g "${SERVICE_GROUP}" "${SCRIPT_DIR}/application.yml.example" "${ETC_DIR}/application.yml"
    else
        info "${ETC_DIR}/application.yml existe déjà : conservé"
    fi
    if [[ ! -e ${ETC_DIR}/jrtsp.env ]]; then
        info "Création de ${ETC_DIR}/jrtsp.env (secrets à renseigner)"
        install -m 600 -o root -g root "${SCRIPT_DIR}/jrtsp.env.example" "${ETC_DIR}/jrtsp.env"
    else
        info "${ETC_DIR}/jrtsp.env existe déjà : conservé"
    fi
}

fix_permissions() {
    info "Vérification des droits"
    # Lu par systemd (root) avant le passage à l'utilisateur jrtsp.
    chown root:root "${ETC_DIR}/jrtsp.env"
    chmod 600 "${ETC_DIR}/jrtsp.env"
    # Lu par le démon (jrtsp).
    chown root:"${SERVICE_GROUP}" "${ETC_DIR}/application.yml"
    chmod 640 "${ETC_DIR}/application.yml"

    local key
    for key in "${ETC_DIR}"/id_*; do
        [[ -f ${key} && ${key} != *.pub ]] || continue
        # Clé privée SSH : lue par le démon, personne d'autre.
        chown "${SERVICE_USER}:${SERVICE_GROUP}" "${key}"
        chmod 600 "${key}"
    done
    if [[ -f ${ETC_DIR}/known_hosts ]]; then
        chown root:"${SERVICE_GROUP}" "${ETC_DIR}/known_hosts"
        chmod 640 "${ETC_DIR}/known_hosts"
    fi
}

# base-path des stockages « type: local » de application.yml, un par ligne. Lit le sous-ensemble YAML
# utilisé par la configuration (section racine « storages: », un bloc indenté par stockage).
local_storage_paths() {
    awk '
        function unquote(v) {
            sub(/^[[:space:]]+/, "", v); sub(/[[:space:]]+$/, "", v)
            if (v ~ /^".*"$/ || v ~ /^\047.*\047$/) v = substr(v, 2, length(v) - 2)
            return v
        }
        function flush() {
            if (in_storage && tolower(type) == "local" && path != "") print path
            in_storage = 0; type = ""; path = ""
        }
        /^[[:space:]]*(#.*)?$/ { next }
        {
            line = $0
            sub(/[[:space:]]+#.*$/, "", line)
            match(line, /^ */); indent = RLENGTH
            if (indent == 0) {
                flush(); in_storages = (line ~ /^storages:[[:space:]]*$/); child = -1; next
            }
            if (!in_storages) next
            if (child < 0) child = indent
            if (indent <= child) { flush(); in_storage = 1; next }
            if (line ~ /^[[:space:]]*type:/) { sub(/^[[:space:]]*type:/, "", line); type = unquote(line) }
            else if (line ~ /^[[:space:]]*(base-path|basePath|base_path):/) {
                sub(/^[[:space:]]*[A-Za-z_-]+:/, "", line); path = unquote(line)
            }
        }
        END { flush() }
    ' "${ETC_DIR}/application.yml"
}

# Le service (ProtectSystem=strict) n'écrit que dans /var/lib/jrtsp : ouvre en écriture le base-path de
# chaque stockage local. Préfixe « - » : un chemin absent au démarrage (disque non monté) est ignoré au lieu
# d'empêcher le service de démarrer ; le stockage est alors injoignable et les segments vont au spool.
configure_local_storages() {
    local paths=() path
    while read -r path; do
        [[ -z ${path} ]] && continue
        if [[ ! ${path} =~ ^/[A-Za-z0-9._/@+-]*$ ]]; then
            warn "stockage local ignoré pour ReadWritePaths : base-path « ${path} » doit être un chemin absolu sans espace ni caractère spécial."
            continue
        fi
        case ${path%/}/ in
            /tmp/* | /var/tmp/* | /home/* | /root/* | /run/user/*)
                # PrivateTmp=true / ProtectHome=true: the service sees an empty private /tmp and no home dirs.
                warn "stockage local ignoré : base-path « ${path} » est invisible pour le service (PrivateTmp/ProtectHome).
  Utiliser un chemin hors de /tmp, /var/tmp, /home, /root et /run/user (ex. /srv/jrtsp ou /mnt/ssd/jrtsp)."
                continue
                ;;
        esac
        paths+=("${path%/}")
    done < <(local_storage_paths)

    if ((${#paths[@]} == 0)); then
        if [[ -e ${LOCAL_STORAGE_DROPIN} ]]; then
            info "Aucun stockage local : suppression de ${LOCAL_STORAGE_DROPIN}"
            rm -f -- "${LOCAL_STORAGE_DROPIN}"
            rmdir --ignore-fail-on-non-empty -- "${DROPIN_DIR}" 2>/dev/null || true
        fi
        return 0
    fi

    info "Stockages locaux : accès en écriture pour ${paths[*]}"
    install -d -m 755 -o root -g root "${DROPIN_DIR}"
    {
        echo "# Généré par deploy/install.sh à partir des stockages « type: local » de ${ETC_DIR}/application.yml."
        echo "# Ne pas modifier : relancer install.sh après un changement de base-path."
        echo "[Service]"
        printf 'ReadWritePaths=-%s\n' "${paths[@]}"
    } >"${LOCAL_STORAGE_DROPIN}"
    chmod 644 "${LOCAL_STORAGE_DROPIN}"

    for path in "${paths[@]}"; do
        if [[ ! -d ${path} ]]; then
            warn "${path} n'existe pas (disque non monté ?). Le démon ne le crée jamais ; une fois le disque monté :
  sudo mkdir ${path} && sudo chown ${SERVICE_USER}:${SERVICE_GROUP} ${path}"
        elif ! runuser -u "${SERVICE_USER}" -- test -w "${path}"; then
            warn "${path} n'est pas accessible en écriture par ${SERVICE_USER} : sudo chown ${SERVICE_USER}:${SERVICE_GROUP} ${path}"
        elif [[ $(findmnt -n -o TARGET --target "${path}") == / ]]; then
            warn "${path} est sur le système racine (carte SD ?) et non sur un disque monté : vérifier base-path."
        fi
    done
}

enable_units() {
    info "Activation des unités systemd"
    systemctl daemon-reload

    if systemctl cat systemd-time-wait-sync.service >/dev/null 2>&1; then
        systemctl enable systemd-time-wait-sync.service
        if ! systemctl is-enabled --quiet systemd-timesyncd.service 2>/dev/null; then
            warn "systemd-timesyncd n'est pas activé : time-sync.target risque de ne pas attendre NTP.
  Avec chrony, activer plutôt : sudo systemctl enable chrony-wait.service"
        fi
    else
        warn "systemd-time-wait-sync.service introuvable : le service pourrait démarrer avant la synchronisation NTP."
    fi

    # Monte le tmpfs immédiatement s'il ne l'est pas (sans effet s'il l'est déjà).
    systemctl enable --now "${MOUNT_UNIT}"
    systemctl enable "${SERVICE_UNIT}"
}

# Affiche les problèmes de configuration restants ; code retour non nul s'il y en a.
check_configuration() {
    local problems=() key
    if grep -Eq '^[[:space:]]*[A-Za-z_][A-Za-z0-9_]*=.*A_REMPLACER' "${ETC_DIR}/jrtsp.env"; then
        problems+=("${ETC_DIR}/jrtsp.env contient encore des valeurs A_REMPLACER")
    fi
    if grep -Eq '^[^#]*@example\.com' "${ETC_DIR}/application.yml"; then
        problems+=("${ETC_DIR}/application.yml : alerting.to contient encore l'adresse d'exemple")
    fi
    while read -r key; do
        [[ -z ${key} ]] && continue
        if [[ ! -f ${key} ]]; then
            problems+=("clé privée SSH absente : ${key} (ssh-keygen -t ed25519 -f ${key} -C jrtsp)")
        elif [[ $(stat -c %U "${key}") != "${SERVICE_USER}" ]]; then
            problems+=("${key} doit appartenir à ${SERVICE_USER} (chown ${SERVICE_USER}:${SERVICE_GROUP} ${key}; chmod 600 ${key})")
        fi
    done < <(sed -nE 's/^[[:space:]]*private-key:[[:space:]]*([^[:space:]#]+).*/\1/p' "${ETC_DIR}/application.yml")
    while read -r key; do
        [[ -z ${key} || -f ${key} ]] && continue
        problems+=("fichier known_hosts absent : ${key} (ssh-keyscan -H <hôte-nas> >> ${key})")
    done < <(sed -nE 's/^[[:space:]]*known-hosts:[[:space:]]*([^[:space:]#]+).*/\1/p' "${ETC_DIR}/application.yml")

    ((${#problems[@]} == 0)) && return 0
    warn "configuration incomplète :"
    printf '  - %s\n' "${problems[@]}" >&2
    return 1
}

main() {
    check_prerequisites "$@"
    create_user
    create_directories
    install_files
    fix_permissions
    configure_local_storages
    enable_units

    if check_configuration; then
        info "Configuration complète : (re)démarrage du service"
        systemctl restart "${SERVICE_UNIT}"
        cat <<EOF

Installation terminée. Le service est démarré.
  État   : systemctl status ${SERVICE_UNIT%.service}
  Journal: journalctl -u ${SERVICE_UNIT%.service} -f
EOF
    else
        cat <<EOF

Installation terminée, mais le service n'a PAS été démarré.
Étapes suivantes :
  1. Éditer ${ETC_DIR}/application.yml (caméras, stockages, destinataires des alertes).
  2. Renseigner les secrets dans ${ETC_DIR}/jrtsp.env.
  3. Clé SSH du NAS : ${ETC_DIR}/id_ed25519 (600, ${SERVICE_USER}) et ${ETC_DIR}/known_hosts (voir README).
  4. Relancer ce script, ou : sudo systemctl start ${SERVICE_UNIT%.service}
  5. Suivre le journal : journalctl -u ${SERVICE_UNIT%.service} -f
EOF
    fi
}

main "$@"
