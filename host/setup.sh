#!/usr/bin/env bash
# Runs as root on the ChaOS host droplet (./chaos host up). Idempotent.
# Serves /srv/chaos/www on 127.0.0.1:80 only; the sole way in from the internet is the
# Cloudflare tunnel (cloudflared dials out, so no inbound port is needed). ufw and the
# DigitalOcean cloud firewall both drop everything inbound except SSH.
# The tunnel token arrives on stdin, so it never appears in argv or shell history.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

token=$(cat)
[[ $token == eyJ* ]] || { echo "setup: no tunnel token on stdin" >&2; exit 1; }
# Optional $1: public base URL of the bucket's ota/ prefix. OTA zips are then not stored here:
# requests for a published one (marker file in /srv/chaos/ota) get a 302 to the bucket, so the
# 2 GB downloads never pass through this droplet. Unpublished names stay 404, which the Updater
# needs when it probes for an incremental OTA that does not exist.
ota_base=${1:-}
[[ -z $ota_base || $ota_base =~ ^https://[A-Za-z0-9./-]+/$ ]] || { echo "setup: bad OTA base URL" >&2; exit 1; }

apt-get update -q
apt-get install -yq nginx ufw unattended-upgrades curl gnupg

# cloudflared from Cloudflare's apt repo
if ! command -v cloudflared >/dev/null; then
  mkdir -p --mode=0755 /usr/share/keyrings
  curl -fsSL https://pkg.cloudflare.com/cloudflare-main.gpg -o /usr/share/keyrings/cloudflare-main.gpg
  echo "deb [signed-by=/usr/share/keyrings/cloudflare-main.gpg] https://pkg.cloudflare.com/cloudflared any main" \
    > /etc/apt/sources.list.d/cloudflared.list
  apt-get update -q
  apt-get install -yq cloudflared
fi

# Tunnel: token in a root-only env file, not on the command line.
install -d -m 700 /etc/cloudflared
umask 077
printf 'TUNNEL_TOKEN=%s\n' "$token" > /etc/cloudflared/token.env
umask 022
cat > /etc/systemd/system/chaos-tunnel.service <<'EOF'
[Unit]
Description=Cloudflare tunnel for the ChaOS host
After=network-online.target nginx.service
Wants=network-online.target

[Service]
EnvironmentFile=/etc/cloudflared/token.env
ExecStart=/usr/bin/cloudflared --no-autoupdate tunnel run
Restart=always
RestartSec=5
DynamicUser=yes
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes

[Install]
WantedBy=multi-user.target
EOF

# Web root
install -d -m 755 /srv/chaos/www /srv/chaos/ota
if [[ -n $ota_base ]]; then
  cat > /etc/nginx/chaos-ota.conf <<EOF
# OTA zips: redirect to the bucket when published (marker in /srv/chaos/ota), else 404.
location ~ ^/([a-z0-9]+-(?:ota_update|incremental)-[0-9-]+\\.zip)\$ {
    set \$ota \$1;
    if (!-f /srv/chaos/ota/\$ota) { return 404; }
    add_header Cache-Control "no-cache" always;
    return 302 ${ota_base}\$ota;
}
EOF
else
  echo "# OTA zips are served from /srv/chaos/www (no bucket configured)" > /etc/nginx/chaos-ota.conf
fi
[[ -f /srv/chaos/www/index.html ]] || echo '<!doctype html><title>ChaOS</title><p>ChaOS: nothing published yet.' \
  > /srv/chaos/www/index.html

cat > /etc/nginx/sites-available/chaos <<'EOF'
# Loopback only: reachable through the Cloudflare tunnel, never directly.
server {
    listen 127.0.0.1:80 default_server;
    server_name _;
    root /srv/chaos/www;
    autoindex off;
    server_tokens off;
    sendfile on;
    tcp_nopush on;

    add_header X-Content-Type-Options nosniff always;
    add_header Referrer-Policy no-referrer always;
    add_header X-Frame-Options DENY always;

    # Updater metadata (<device>-stable/beta/testing) and the flasher's manifest: always fresh.
    location ~ ^/[a-z0-9]+-(stable|beta|testing|alpha)(-security-preview)?$ {
        default_type text/plain;
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
    }
    # Ubuntu's mime.types has no .mjs; with nosniff, browsers refuse a module served as octet-stream.
    location ~ \.mjs$ {
        default_type text/javascript;
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
    }
    location = /releases.json {
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
    }
    # Alert console at /alerts/, if installed (./chaos host alerts; glob: absent is fine).
    include /etc/nginx/chaos-alerts*.conf;
    include /etc/nginx/chaos-ota.conf;
    # Build artifacts never change once published (the build number is in the name).
    location ~ \.zip(\.sig)?$ {
        add_header Cache-Control "public, max-age=31536000, immutable" always;
        add_header X-Content-Type-Options nosniff always;
    }
    location / {
        try_files $uri $uri/ =404;
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
        add_header Referrer-Policy no-referrer always;
        add_header X-Frame-Options DENY always;
    }
}
EOF
rm -f /etc/nginx/sites-enabled/default
ln -sf /etc/nginx/sites-available/chaos /etc/nginx/sites-enabled/chaos
nginx -t
systemctl enable --now nginx
systemctl restart nginx   # restart, not reload: drops the default site's 0.0.0.0:80 socket

# Host firewall: SSH only (the DO cloud firewall additionally limits it to the admin IP).
ufw --force reset >/dev/null
ufw default deny incoming
ufw default allow outgoing
ufw allow 22/tcp
ufw --force enable

systemctl daemon-reload
systemctl enable chaos-tunnel
systemctl restart chaos-tunnel
systemctl enable --now unattended-upgrades

sleep 5
systemctl is-active chaos-tunnel nginx
ss -ltnp | awk 'NR==1 || /:80 |:22 /'
