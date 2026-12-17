#!/usr/bin/env bash
# Runs as root on the ChaOS host droplet (./chaos host alerts). Idempotent.
# Installs the ChaOS Alert Console (alertd.py, from /root/alertd-src) as a systemd service on
# 127.0.0.1:8765 behind nginx (Cloudflare tunnel):
#   https://$HOST_DOMAIN/alerts/  console + admin API  -> lock with Cloudflare Access
#   https://$HOST_DOMAIN/feeds/   phone feeds only     -> Access bypass (phones can't sign in)
#   $1 = public base URL of the feeds, e.g. https://os.chaos.com.co/feeds
# No app token: the console is locked by Cloudflare Access (Zero Trust) on /alerts.
# /feeds/ exposes only /feeds/{wea,quake}/{ws,alerts,ack}; everything else there is 404.
set -euo pipefail
public=${1:?usage: alertd.sh https://host/feeds}
[[ $public =~ ^https://[A-Za-z0-9.-]+/feeds$ ]] || { echo "alertd: bad public URL $public" >&2; exit 1; }
[[ -f /root/alertd-src/alertd.py ]] || { echo "alertd: /root/alertd-src missing" >&2; exit 1; }
command -v python3 >/dev/null || apt-get install -yq python3

# Code: root-owned, read-only to the service. Data: its own state dir.
install -d -m 755 /opt/chaos-alertd
rsync -a --delete --exclude '__pycache__' --exclude 'tests' --exclude '*.jsonl' --exclude '*.pem' \
  --exclude '.DS_Store' /root/alertd-src/ /opt/chaos-alertd/
chown -R root:root /opt/chaos-alertd; chmod -R go-w /opt/chaos-alertd

rm -rf /etc/chaos-alertd   # old token file

cat > /etc/systemd/system/chaos-alertd.service <<EOF
[Unit]
Description=ChaOS Alert Console (WEA + earthquake feeds)
After=network-online.target
Wants=network-online.target

[Service]
Environment=PYTHONDONTWRITEBYTECODE=1
Environment=ALERTD_DATA=/var/lib/chaos-alertd
ExecStart=/usr/bin/python3 -I /opt/chaos-alertd/alertd.py --host 127.0.0.1 --port 8765 --public-url $public
Restart=always
RestartSec=3
DynamicUser=yes
StateDirectory=chaos-alertd
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
MemoryMax=256M

[Install]
WantedBy=multi-user.target
EOF

# nginx: WebSocket upgrade map (http context) + the /alerts/ location (server context).
cat > /etc/nginx/conf.d/chaos-alerts-map.conf <<'EOF'
map $http_upgrade $chaos_conn_upgrade { default upgrade; '' close; }
EOF
cat > /etc/nginx/chaos-alerts.conf <<'EOF'
# ChaOS Alert Console (alertd on 127.0.0.1:8765).
# Console + admin API at /alerts/ (prefix stripped). Lock with Cloudflare Access.
location = /alerts { absolute_redirect off; return 301 /alerts/; }
location ^~ /alerts/ {
    proxy_pass http://127.0.0.1:8765/;
    # OSM tiles need a Referer (site default is no-referrer). add_header here drops the
    # server-level ones, so repeat them.
    add_header Referrer-Policy strict-origin-when-cross-origin always;
    add_header X-Frame-Options DENY always;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $chaos_conn_upgrade;
    proxy_set_header Host $host;
    # Real client IP from the Cloudflare edge (the tunnel connects from loopback).
    proxy_set_header X-Real-IP $http_cf_connecting_ip;
    proxy_buffering off;
    proxy_read_timeout 1h;
    proxy_send_timeout 1h;
    client_max_body_size 512k;
}
# Phone feeds at /feeds/ (Access bypass): only the feed endpoints, nothing of the console.
location ~ ^/feeds/(?<chaos_feed>(?:wea|quake)/(?:ws|alerts|ack))$ {
    rewrite ^ /$chaos_feed break;
    proxy_pass http://127.0.0.1:8765;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $chaos_conn_upgrade;
    proxy_set_header Host $host;
    # Real client IP from the Cloudflare edge (the tunnel connects from loopback).
    proxy_set_header X-Real-IP $http_cf_connecting_ip;
    proxy_buffering off;
    proxy_read_timeout 1h;
    proxy_send_timeout 1h;
    client_max_body_size 512k;
}
location /feeds/ { return 404; }
EOF
# Older host setups lack the include; add it next to the OTA include.
site=/etc/nginx/sites-available/chaos
grep -q 'chaos-alerts' "$site" \
  || sed -i 's#^\(\s*\)include /etc/nginx/chaos-ota.conf;#\1include /etc/nginx/chaos-alerts*.conf;\n&#' "$site"
grep -q 'chaos-alerts' "$site" || { echo "alertd: could not add the nginx include" >&2; exit 1; }

systemctl daemon-reload
systemctl enable chaos-alertd
systemctl restart chaos-alertd
nginx -t
systemctl reload nginx
sleep 2
systemctl is-active chaos-alertd nginx
ss -ltnp | awk 'NR==1 || /:8765 /'
