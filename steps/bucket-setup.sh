#!/usr/bin/env bash
# One-time (idempotent): the bucket the build VM hands its output to (2026-12-05).
#   ./steps/bucket-setup.sh
# - bucket gs://$PROJECT-builds in the VM's region (VM → bucket transfer is free),
#   uniform access, public access blocked, no soft delete (deleted objects would
#   otherwise be billed for 7 more days), lifecycle: objects deleted after 14 days
# - service account lineage-uploader: may CREATE and READ objects in that bucket (no
#   overwrite, no delete, nothing else in the project) — the VM runs as it; reading is
#   for the build cache (build 29, vm/cache.sh: .repo + ccache + factory image)
# Cost: ~5.3 GB per build for ≤14 days at $0.02/GB-month (first 5 GB free) → cents.
# Downloads to the build host: Cloud Storage's free tier covers 100 GB/month to North America.
set -uo pipefail
. "$(dirname "$0")/lib.sh"
region=${ZONE%-*}
sa=lineage-uploader
sa_email=$sa@$PROJECT.iam.gserviceaccount.com

gcloud services enable storage.googleapis.com iam.googleapis.com >/dev/null || fail "enable Storage + IAM APIs"
ok "Storage + IAM APIs enabled"

if gcloud storage buckets describe "gs://$BUCKET" >/dev/null 2>&1; then
  ok "bucket gs://$BUCKET exists"
else
  gcloud storage buckets create "gs://$BUCKET" --location "$region" --default-storage-class STANDARD \
    --uniform-bucket-level-access --public-access-prevention --soft-delete-duration 0 >/dev/null \
    || fail "bucket create"
  ok "created gs://$BUCKET ($region)"
fi
lc=$(mktemp); trap 'rm -f "$lc"' EXIT
echo '{"rule":[{"action":{"type":"Delete"},"condition":{"age":14}}]}' > "$lc"
gcloud storage buckets update "gs://$BUCKET" --lifecycle-file "$lc" --soft-delete-duration 0 \
  --public-access-prevention >/dev/null || fail "bucket settings"
ok "lifecycle: delete after 14 days; soft delete off; public access prevented"

if gcloud iam service-accounts describe "$sa_email" >/dev/null 2>&1; then
  ok "service account $sa exists"
else
  gcloud iam service-accounts create "$sa" --display-name "LineageOS build VM: upload to the build bucket only" >/dev/null \
    || fail "service account create"
  ok "created service account $sa (no project roles)"
  sleep 10   # IAM propagation before the binding below
fi
for t in 1 2 3 4 5; do
  gcloud storage buckets add-iam-policy-binding "gs://$BUCKET" --member "serviceAccount:$sa_email" \
    --role roles/storage.objectCreator >/dev/null 2>&1 && break
  [ "$t" = 5 ] && fail "bucket binding for $sa"; sleep 15
done
# build cache: the VM reads (and lists) the previous set
gcloud storage buckets add-iam-policy-binding "gs://$BUCKET" --member "serviceAccount:$sa_email" \
  --role roles/storage.objectViewer >/dev/null 2>&1 && ok "$sa may read the bucket (build cache)" \
  || fail "grant objectViewer to $sa"
ok "$sa may create + read objects in gs://$BUCKET (no overwrite, no delete)"
# the account must have no roles on the project itself
roles=$(gcloud projects get-iam-policy "$PROJECT" --flatten='bindings[].members' \
  --filter="bindings.members:serviceAccount:$sa_email" --format='value(bindings.role)')
[ -z "$roles" ] && ok "no project-level roles for $sa" || fail "$sa has project roles: $roles"
