#!/usr/bin/env bash
# Apply ChaOS branding to a synced GrapheneOS tree. Safe to run more than once.
# Usage: brand.sh <tree> <os_name> <update_url>
set -euo pipefail
TREE=$1 OS_NAME=$2 UPDATE_URL=$3
cd "$TREE"

# 1) Rename GrapheneOS -> ChaOS in user-visible string resources only.
#    Only text between tags is touched, so resource names, package names
#    (app.grapheneos.*) and URLs (grapheneos.org) stay as they are.
SEARCH_DIRS=(packages/apps frameworks/base/core/res/res frameworks/base/packages)
FILES=()
while IFS= read -r f; do FILES+=("$f"); done < <(
  grep -rl --include='*.xml' 'GrapheneOS' "${SEARCH_DIRS[@]}" 2>/dev/null \
    | grep -E '/res/values[^/]*/[^/]+\.xml$' || true
)
echo "brand: ${#FILES[@]} resource files mention GrapheneOS"
if (( ${#FILES[@]} )); then
  OS_NAME="$OS_NAME" perl -pi -e \
    's{>([^<]*)}{ my $t = $1; $t =~ s/GrapheneOS/$ENV{OS_NAME}/g; ">$t" }ge' "${FILES[@]}"
fi
left=$(grep -rl --include='*.xml' '>[^<]*GrapheneOS' "${SEARCH_DIRS[@]}" 2>/dev/null \
         | grep -cE '/res/values[^/]*/' || true)
echo "brand: resource files still showing GrapheneOS in text: $left"

# 2) Point the Updater at our server instead of releases.grapheneos.org.
UPD=packages/apps/Updater
if [[ -d $UPD ]]; then
  UFILES=()
  while IFS= read -r f; do UFILES+=("$f"); done < <(
    grep -rlE 'https?://releases\.grapheneos\.org' "$UPD" --include='*.xml' --include='*.java' --include='*.kt' || true)
  if (( ${#UFILES[@]} == 0 )) && grep -rqF "$UPDATE_URL" "$UPD"; then
    echo "brand: updater URL already set"
  elif (( ${#UFILES[@]} == 0 )); then
    echo "brand: WARNING no releases.grapheneos.org reference found in $UPD; check the update URL by hand" >&2
  else
    for f in "${UFILES[@]}"; do
      perl -pi -e "s#https?://releases\.grapheneos\.org/?#${UPDATE_URL}#g" "$f"
      echo "brand: updater URL set in $f"
    done
  fi
else
  echo "brand: WARNING $UPD not found" >&2
fi

# 3) Boot animation: GrapheneOS ships branding/bootanimation/<canvas>.zip through the
#    bootanimation_zip module (picked by the device's canvas_size). Replace every size.
ANIM=vendor/chaos/media/bootanimation.zip
if [[ -d branding/bootanimation && -f $ANIM ]]; then
  for z in branding/bootanimation/*.zip; do cp -f "$ANIM" "$z"; done
  echo "brand: boot animation replaced in $(ls branding/bootanimation/*.zip | wc -l) GrapheneOS canvas sizes"
elif [[ ! -f $ANIM ]]; then
  echo "brand: WARNING $ANIM missing" >&2
else
  echo "brand: no branding/bootanimation module; chaos.mk installs the animation"
fi

# 4) Drop GrapheneOS's Auditor and Info apps (added in handheld_product.mk).
HP=build/make/target/product/handheld_product.mk
if [[ -f $HP ]]; then
  perl -ni -e 'print unless /^\s*(Auditor|InfoApp)\s*\\\s*$/' "$HP"
  if grep -qE '^\s*(Auditor|InfoApp)\b' "$HP"; then
    echo "brand: ERROR could not remove Auditor/InfoApp from $HP" >&2; exit 1
  fi
  echo "brand: Auditor and InfoApp removed from $HP"
else
  echo "brand: WARNING $HP not found; Auditor and InfoApp may still be built" >&2
fi
left=$(grep -rlE --include='*.mk' '^\s*PRODUCT_PACKAGES.*\b(Auditor|InfoApp)\b|^\s+(Auditor|InfoApp)\s*\\' \
         build/make/target device vendor/google_devices 2>/dev/null || true)
[[ -z $left ]] || echo "brand: WARNING Auditor/InfoApp still listed in: $left" >&2

# 5) Record what changed, for the build log.
repo status 2>/dev/null | grep -E '^project ' || true
