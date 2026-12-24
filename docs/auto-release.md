# Automatic releases

`.github/workflows/auto-release.yml` builds, signs and publishes ChaOS for the Pixel 9 Pro XL
(komodo) and Pixel 8 (shiba) whenever GrapheneOS moves its stable channel. Nobody approves it.
Which devices is `DEVICES` in the workflow. Other devices in `config.env` (comet, caiman) stay
published at their last build: each host sync keeps every device's small release metadata in
`ci/published/` in the bucket, and the job puts it back for the devices it did not build. Build
those by hand with `./chaos build`.

## What it does

Every hour, at minute 23, a GitHub runner runs `./chaos watch`. For each device, it compares
`releases.grapheneos.org/<device>-stable` with the GrapheneOS release that the published ChaOS
build is based on (`"gos"` in `releases.json`). If either is newer, it runs
`ci/auto-release.sh build`:

1. It downloads the encrypted signing keys and the OEM APKs from the bucket's private `ci/` prefix.
2. It runs `./chaos build -y`, one droplet per device, as on your own machine. Each run uploads
   its zips straight to the bucket and deletes its droplet.
3. It opens the host firewall to the runner's IP, runs `./chaos host sync`, then closes the
   firewall again.
4. It always deletes any droplet left from this run, for example after a cancelled or timed-out
   job or a failed download. It also copies the logs to `ci/logs/<run id>/` in the bucket.

The repository is public, so its Actions logs are public too. Build output therefore goes only
to the bucket. The Actions log shows the decision, a few status lines (with IP addresses
removed) and the published build numbers.

## Limits

| Limit | Default | Where |
|---|---|---|
| DigitalOcean spend this month (whole account) | $100: no build starts if this build (~$10) would pass it; a running build is stopped and its droplets deleted once it is over | `MAX_MONTHLY_USD`, `EST_BUILD_USD` in `ci/auto-release.sh` |
| Automatic builds of one GrapheneOS release that did not publish | 2 | `MAX_TRIES` in `ci/auto-release.sh` |
| Automatic builds started per calendar month | 6 | `MAX_PER_MONTH` |
| Job time | 345 min | `timeout-minutes` in the workflow |
| Droplet lifetime | `MAX_HOURS` | `config.env` (the self-destruct timer on each droplet) |

The workflow does not start when any droplet tagged `chaos-build` exists, for example a build
you started yourself. The attempts are recorded in `ci/ledger.tsv` in the bucket.

A build of the two devices costs about $8. GrapheneOS ships 2 to 4 stable releases a month.

To build by hand: Actions, Auto release, Run workflow. Tick `force` to build without a new
release; this ignores both limits.

The spending limit also applies to forced runs. It uses DigitalOcean's month-to-date usage,
which DigitalOcean updates only a few times a day, so a build that just finished may not be
counted yet.

To stop everything now, use the **Kill switch**: Actions, Kill switch, Run workflow, and type
`STOP`. This also works from the GitHub mobile app. It disables Auto release and App release, cancels any run
that is queued or in progress, and deletes every droplet tagged `chaos-build`, including builds
you started by hand. It does not touch the update server or the cache volumes. To turn automatic
releases back on: Actions, Auto release, Enable workflow. On your own machine, `./chaos nuke`
deletes the build droplets.

To only pause it: Actions, Auto release, the three-dot menu, Disable workflow.

GitHub pauses scheduled workflows in a public repository after 60 days without a commit. It
sends an email before that happens, and you re-enable the workflow with one click.

## Backup for builds started by hand

A `./chaos build` on your own machine deletes its droplets when it ends, which it can't do if that
machine is switched off. `.github/workflows/build-deadman.yml` looks every 30 minutes (GitHub often
runs late, by up to a few hours) and deletes any droplet tagged `chaos-build` older than 14 hours.
Keep its `MAX_HOURS` the same as in `config.env`. For a timer on the droplet itself, set
`DO_SELF_DESTRUCT_TOKEN` too.

## App updates

`.github/workflows/app-release.yml` publishes each new Flock-You release over the air, without an
OS build and without a droplet. It looks for one every 15 minutes (GitHub often starts scheduled
runs late) and at once when Flock-You's release workflow starts it. It takes the newest plain
`vX.Y.Z` release that has a `FlockYou-oem-*.apk` and is newer than the live update file; versions
such as `v0.2.0-rc1` are skipped. The release's commit must be on Flock-You's `main`, and the APK
must match the SHA-256 GitHub recorded. Then it runs `./chaos app publish` for komodo and shiba.

A release that asks for a permission the OS image does not grant fails and is tried twice, then
waits for you: publish it with an OS build, or by hand with `--allow-new-permissions`. Attempts are
recorded in `ci/app-ledger.tsv` in the bucket. It uses the same `release` environment, so there is
nothing more to set up here. To hold a release back, disable the workflow before you release.

To start it at once from Flock-You: create a fine-grained GitHub token for this repository only,
with *Actions: read and write*, and store it as `CHAOS_DISPATCH_TOKEN` in Flock-You's secrets.
Without it, updates go out on the schedule.

## Setup

1. Create a DigitalOcean token with custom scopes (API, Generate New Token, Custom Scopes).
   Give it everything `./chaos build` uses, and nothing more:
   - `droplet`: create, read, delete
   - `ssh_key`: create, read, delete
   - `block_storage`: read, update (attaching the build cache volume)
   - `block_storage_action`: create
   - `tag`: create, read
   - `firewall`: read, update (the host's SSH rule)
   - `account`, `regions`, `sizes`, `image`, `snapshot`, `actions`: read
   - `billing`: read (the spending limit; without it no build starts)
2. On your own machine, run `ci/setup.sh` from the repository root. It creates the GitHub
   environment `release` (deployments from `main` only) with the secrets. It asks for the
   DigitalOcean token the first time. It also uploads the encrypted keys and the OEM APKs to `ci/`.
3. Run `ci/setup.sh` again after you change `config.env`, the signing keys, the host or an OEM
   APK. The workflow builds with what was uploaded last.

## Security

With this workflow on, anyone who can change the workflow on `main` or read the `release`
environment's secrets can sign an OTA or an app update that your phones install. That means your GitHub account
and any token with admin or `workflow` rights on this repository. Protect `main`, use 2FA, and
do not give other people write access. To put a person back in the loop, add yourself as a
required reviewer of the `release` environment (Settings, Environments, release). Each build
then waits for your approval, and the secrets stay locked until you give it.

## How phones download OTAs

OTA zips (full and incremental) live in the bucket's public `ota/` prefix. The host only
answers `/<device>-ota_update-<build>.zip` with a 302 redirect to the bucket. It does this only
for published names, so the Updater still gets a 404 when it probes for an incremental that does
not exist. No zip is stored on or sent from a DigitalOcean droplet. The host serves only the
page, `releases.json` and the small Updater metadata files.
