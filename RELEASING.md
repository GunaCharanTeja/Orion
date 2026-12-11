# Releasing Orion

A release has two parts that are made on purpose by different hands: the **APK**, signed by CI with the
release key, and the **manifest**, signed by you with the manifest key. A phone trusts the manifest key
(built into the app) to say which APK and which packs are current, so a stolen CI secret cannot push
code to phones.

## One-time set up

1. **Release key (APK).** Make it once, keep two copies somewhere offline, never commit it:

   ```
   keytool -genkeypair -v -keystore orion-release.jks -alias orion -keyalg RSA -keysize 4096 -validity 36500
   ```

   Losing this key means no phone can update to a new APK again (Android refuses a different key).
   Never ship a debug-signed APK to users for the same reason.
   The Orion release key was made on 2026-12-10 (alias `orion`, RSA 4096, valid to 2126). Its public fingerprint, for
   checking an APK with `apksigner verify --print-certs`:
   `SHA-256 DC:7B:43:49:80:1C:A6:45:17:A4:A8:CD:FC:A9:71:51:E2:88:D8:58:22:19:E4:1D:05:1D:84:B2:25:23:0D:7B`
2. **Repository secrets** (Settings, Secrets and variables, Actions):
   `ORION_KEYSTORE_BASE64` (`base64 -w0 orion-release.jks`), `ORION_KEYSTORE_PASSWORD`,
   `ORION_KEY_ALIAS`, `ORION_KEY_PASSWORD`, and for the build to know where to download from:
   `ORION_MANIFEST_URLS` and `ORION_MANIFEST_KEYS` (secrets, the same values as `orionManifestUrls` and
   `orionManifestKeys` in a local `local.properties`), plus `ORION_SGDB_KEY` (the `sgdbKey` SteamGridDB API key).
   Variables: `ORION_MANIFEST_CHANNEL` (default `stable`) and
   `ORION_REPORT_URL` (where crash reports go; leave empty for a build with no such option).
3. **Manifest key.** Made with `python -I tools/manifest/orion_manifest.py keygen <name> <folder>`; its public half goes in the
   app, the private half stays on your machine (a hardware token is better). Keep a second public key in the
   app's list so the first can be rotated.

## A release

1. Raise `versionCode` and `versionName` in `app/build.gradle`, write what changed, commit.
2. `git tag v<versionName>` and push the tag. CI runs the tests, checks that the tag matches `versionName`,
   builds `assembleRelease`, signs it, and attaches `Orion-v<versionName>.apk` and its `.sha256` to a
   **draft** release. Read it, then publish it.
3. Publish the packs and the signed manifest from your machine:

   ```
   python -I tools/manifest/publish.py --channel stable --base-url <https://...> --key <manifest key.pem> --key-name <name> --upload
   ```

   (see the top of `publish.py` for the GitHub and R2 options). Start with a small `rollout` and raise it.
4. To stop a bad release, publish a manifest that withdraws it; phones that have not updated keep what they have.

## What CI does not do

It does not hold the manifest key, publish packs, or bundle the system packs into the APK (the APK is slim; the
packs are downloaded at first start). For an APK that carries them for offline testing, build locally with
`-PbundlePacks`.
