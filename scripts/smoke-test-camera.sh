#!/usr/bin/env bash
# Test manuel sur une vraie caméra : ffprobe du flux, capture de 30 s découpée en segments MKV de 10 s
# avec la commande ffmpeg du démon (SPECIFICATIONS.md §6), puis ffprobe de chaque segment.
#
# Usage : scripts/smoke-test-camera.sh [fichier.env]
#   Sans argument, ./.env est chargé s'il existe.
#
# Variables (environnement ou fichier .env) :
#   CAMERA_URL        défaut rtsp://192.168.0.94:554/h264/ch1/main/av_stream (sans identifiants)
#   CAMERA_USER       défaut admin
#   CAMERA_PASSWORD   obligatoire (code de vérification de la caméra)
#   CAPTURE_SECONDS   défaut 30
#   SEGMENT_SECONDS   défaut 10
#   KEEP_SEGMENTS=1   conserve les segments produits (sinon supprimés à la fin)
#
# Le mot de passe n'est jamais affiché : toute sortie de ffmpeg/ffprobe est filtrée.
set -euo pipefail
export LC_NUMERIC=C

env_file=${1:-}
if [[ -n ${env_file} ]]; then
    [[ -f ${env_file} ]] || {
        echo "ERREUR : fichier introuvable : ${env_file}" >&2
        exit 2
    }
elif [[ -f ./.env ]]; then
    env_file=./.env
fi
if [[ -n ${env_file} ]]; then
    set -a
    # shellcheck disable=SC1090
    source "${env_file}"
    set +a
fi

CAMERA_URL=${CAMERA_URL:-rtsp://192.168.0.94:554/h264/ch1/main/av_stream}
CAMERA_USER=${CAMERA_USER:-admin}
CAPTURE_SECONDS=${CAPTURE_SECONDS:-30}
SEGMENT_SECONDS=${SEGMENT_SECONDS:-10}

die() {
    echo "ERREUR : $*" >&2
    exit 1
}

[[ -n ${CAMERA_PASSWORD:-} ]] || die "CAMERA_PASSWORD n'est pas défini (environnement ou fichier .env)."
[[ ${CAMERA_URL} == rtsp://* ]] || die "CAMERA_URL doit commencer par rtsp://"
[[ ${CAMERA_URL#rtsp://} != *@* ]] || die "CAMERA_URL ne doit pas contenir d'identifiants (utiliser CAMERA_USER / CAMERA_PASSWORD)."
for tool in ffmpeg ffprobe; do
    command -v "${tool}" >/dev/null || die "${tool} introuvable (sudo apt install ffmpeg)."
done

# Encodage URL (RFC 3986 : seuls les caractères non réservés restent tels quels).
urlencode() {
    local LC_ALL=C s=$1 out='' c i
    for ((i = 0; i < ${#s}; i++)); do
        c=${s:i:1}
        case ${c} in
            [A-Za-z0-9._~-]) out+=${c} ;;
            *) out+=$(printf '%%%02X' "'${c}") ;;
        esac
    done
    printf '%s' "${out}"
}

enc_user=$(urlencode "${CAMERA_USER}")
enc_password=$(urlencode "${CAMERA_PASSWORD}")
auth_url="rtsp://${enc_user}:${enc_password}@${CAMERA_URL#rtsp://}"

# Masque les identifiants : motif rtsp://user:pass@ et toute occurrence littérale du mot de passe
# (brut ou encodé). Le mot de passe est passé par l'environnement, jamais sur une ligne de commande.
mask() {
    MASK_RAW=${CAMERA_PASSWORD} MASK_ENC=${enc_password} awk '
        function hide(line, secret,    out, p) {
            if (secret == "") return line
            out = ""
            while ((p = index(line, secret)) > 0) {
                out = out substr(line, 1, p - 1) "***"
                line = substr(line, p + length(secret))
            }
            return out line
        }
        {
            gsub(/rtsp:\/\/[^:\/@ \t]+:[^@ \t]*@/, "rtsp://***:***@")
            print hide(hide($0, ENVIRON["MASK_ENC"]), ENVIRON["MASK_RAW"])
            fflush()
        }'
}

work_dir=$(mktemp -d "${TMPDIR:-/tmp}/jrtsp-smoke.XXXXXX")
cleanup() {
    if [[ ${KEEP_SEGMENTS:-0} == 1 ]]; then
        echo "Segments conservés dans ${work_dir}"
    else
        rm -rf -- "${work_dir}"
    fi
}
trap cleanup EXIT

echo "== Caméra : ${CAMERA_URL} (utilisateur ${CAMERA_USER})"
echo
echo "== 1/3 ffprobe du flux"
if ! probe_output=$(ffprobe -hide_banner -rtsp_transport tcp -timeout 10000000 -i "${auth_url}" 2>&1); then
    printf '%s\n' "${probe_output}" | mask >&2
    die "ffprobe a échoué : caméra injoignable, RTSP désactivé ou mauvais mot de passe ?"
fi
printf '%s\n' "${probe_output}" | grep -E 'Input #|Stream #' | mask

echo
echo "== 2/3 Capture de ${CAPTURE_SECONDS} s en segments de ${SEGMENT_SECONDS} s (commande du démon, §6)"
segment_pattern="${work_dir}/smoke_%Y%m%d_%H%M%S.mkv"
# Commande de FfmpegCommandBuilder ; seul -segment_time diffère. Pas de -t : sur ce flux RTSP, il n'arrête pas
# ffmpeg de façon fiable. La capture est interrompue par SIGINT au bout de CAPTURE_SECONDS, ce qui fait
# finaliser proprement le segment en cours par ffmpeg (timeout renvoie alors le code 124, attendu).
status=0
timeout --signal=INT --kill-after=10 "${CAPTURE_SECONDS}" \
    ffmpeg -hide_banner -loglevel warning \
    -rtsp_transport tcp -timeout 10000000 -use_wallclock_as_timestamps 1 \
    -i "${auth_url}" \
    -map 0:v:0 -map '0:a?' -c copy \
    -f segment -segment_time "${SEGMENT_SECONDS}" -segment_atclocktime 1 \
    -segment_format matroska -reset_timestamps 1 -strftime 1 \
    "${segment_pattern}" </dev/null 2>&1 | mask || status=$?
((status == 0 || status == 124)) || die "ffmpeg a échoué (code ${status})."

echo
echo "== 3/3 Vérification des segments"
shopt -s nullglob
segments=("${work_dir}"/smoke_*.mkv)
((${#segments[@]} > 0)) || die "aucun segment produit."

failed=0
printf '%-30s %10s %9s  %s\n' "SEGMENT" "OCTETS" "DURÉE(s)" "PISTES"
for segment in "${segments[@]}"; do
    size=$(stat -c %s "${segment}")
    if ! duration=$(ffprobe -v error -show_entries format=duration -of default=noprint_wrappers=1:nokey=1 "${segment}" 2>&1); then
        printf '%-30s %10s %9s  %s\n' "${segment##*/}" "${size}" "?" "ILLISIBLE"
        failed=1
        continue
    fi
    streams=$(ffprobe -v error -show_entries stream=codec_type,codec_name,width,height,sample_rate,channels \
        -of compact=p=0:nk=1 "${segment}" | paste -sd ' ' -)
    printf '%-30s %10s %9.2f  %s\n' "${segment##*/}" "${size}" "${duration}" "${streams}"
    [[ ${streams} == *video* ]] || failed=1
done

echo
if ((failed)); then
    die "au moins un segment est illisible ou sans piste vidéo."
fi
if ((${#segments[@]} < 2)); then
    die "un seul segment produit : la segmentation ne fonctionne pas comme prévu."
fi
if ! grep -q audio < <(ffprobe -v error -show_entries stream=codec_type -of csv=p=0 "${segments[0]}"); then
    echo "Remarque : pas de piste audio (l'audio doit être activé dans les réglages de la caméra)."
fi
echo "OK : ${#segments[@]} segments lisibles."
