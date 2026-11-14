# Recovering a private build

Installing the signed APK does not require recovery, the Android build toolchain or any secret key. Recovery is for maintainers who need to rebuild or restore the historical workspace.

## Normal rebuild inputs

You need the private repository, the separately saved **HaloPlay-Recovery-Key.txt** identity file, and the [age tool](https://github.com/FiloSottile/age). The archive uses an age X25519 recipient. The recipient recorded in the repository is public; it cannot decrypt anything by itself. The secret identity file is never uploaded to GitHub.

The small archive is `recovery/private-build.tar.age`. To verify its checksum, decrypt it and restore only its expected files:

```sh
sh tools/recover.sh \
  --key /absolute/private/HaloPlay-Recovery-Key.txt \
  --destination /absolute/private/haloplay-inputs
```

Install `age` first or pass `--age /absolute/path/to/age`. Use a destination that does not exist and is outside the checkout. The tool refuses overwrite, unsafe archive paths, links, unexpected members, missing files and oversized inputs. It never prints the decrypted material. The result is:

```text
haloplay-inputs/
  runtime-assets/offline-mfi/identity.pk8
  runtime-assets/offline-mfi/certificate.p7b
  signing/drive-glass-development.jks
  signing/signing-password.txt
```

The signing alias remains `driveglass-development` for compatible updates. Its historical name does not change the app’s HaloPlay package or visible branding. Use this directory as `--private-dir` for `tools/build.sh`; the signing password is read only into the build process environment.

For an independent manual decryption, the core age command is:

```sh
age --decrypt --identity /absolute/private/HaloPlay-Recovery-Key.txt \
  --output /absolute/private/private-build.tar \
  recovery/private-build.tar.age
```

The output TAR is plaintext and sensitive. The recovery helper is preferred because it verifies the checksum, validates members and uses restricted temporary files. Do not put the decrypted TAR or extracted inputs into Git.

## Full historical workspace

`recovery/workspace/` contains the larger encrypted project snapshot as numbered parts, alongside an ordered manifest and hashes. It is intended for complete historical recovery, including generated builds, Gradle caches, QA and private inputs; it is not needed for ordinary builds or installation.

Restore the complete snapshot with its verified ordered manifest:

```sh
python3 tools/restore_workspace.py \
  --key /absolute/private/HaloPlay-Recovery-Key.txt \
  --destination /absolute/private/haloplay-historical-workspace \
  --age /absolute/path/to/age
```

The destination must not exist and must be outside the repository. This helper verifies every encrypted part, authenticates decryption, rejects unsafe archive paths and links, and checks every restored file against the encrypted inventory. It never overwrites the working source tree.

For manual recovery, use the exact ordered part list and instructions stored with that snapshot. Verify every part’s hash before concatenating, then verify the complete encrypted stream hash if the manifest supplies one. Decrypt with the same external age identity and restore into a new private directory outside the checkout. Never rely on an unspecified filesystem listing order or extract over the working source tree.

Recovered caches and historical scripts may contain paths to the original Mac. They are preserved evidence and recovery material, not a guarantee of a portable preconfigured development machine. Use the current `tools/bootstrap.sh` and `tools/build.sh` for a new host.

Keep the key file and recovery copies separate from the repository. Encryption cannot help recover a lost key, and ordinary file deletion does not guarantee removal from backups or storage media.
