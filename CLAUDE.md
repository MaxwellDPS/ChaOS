# CLAUDE.md

ChaOS = GrapheneOS fork (caiman = Pixel 9 Pro, shiba = Pixel 8) built on ephemeral DigitalOcean droplets. See README.md.

- Entry point: `./chaos` (bash). Remote side: `remote/build.sh` runs on the droplet in tmux `build`, status in `/build/STATUS`, `/build/DONE|FAILED`, log `/build/build.log`.
- Cost rule: every droplet is tagged `chaos-build`. After any build attempt, confirm `./chaos status` shows no tagged droplets. Never leave one running unless the user says so.
- Never print, commit, or upload `secrets/keys.tar.gz.enc` contents or `config.env` (it holds the DO deadman token).
- Branding changes go in `remote/brand.sh` (source-tree patches) or `vendor/chaos/` (product overlay). Don't hand-edit the synced tree on the droplet; it is thrown away.
- Boot animation: `./chaos bootanim [--video clip.mp4]` regenerates `vendor/chaos/media/bootanimation.zip`.
