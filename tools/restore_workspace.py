#!/usr/bin/env python3
"""Verify and restore the encrypted historical HaloPlay workspace outside this checkout."""
from pathlib import Path, PurePosixPath
import argparse, hashlib, json, os, re, shutil, subprocess, tarfile, tempfile

ROOT = Path(__file__).resolve().parent.parent

def external(value):
    p = Path(value).expanduser().resolve()
    if p == ROOT or ROOT in p.parents:
        raise ValueError('The key and destination must be outside the repository.')
    return p

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--key', required=True)
    parser.add_argument('--destination', required=True)
    parser.add_argument('--age', default=shutil.which('age'))
    args = parser.parse_args()
    key, dest = external(args.key), external(args.destination)
    if not key.is_file() or dest.exists() or not args.age:
        raise ValueError('Supply an existing external recovery key, age, and a new external destination.')
    folder = ROOT / 'recovery/workspace'
    manifest = json.loads((folder / 'manifest.json').read_text())
    parts = manifest['parts']
    if not parts or len({part['file'] for part in parts}) != len(parts):
        raise ValueError('Invalid or duplicate archive parts.')
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.haloplay-workspace-', dir=dest.parent) as temp:
        temp = Path(temp)
        encrypted = temp / 'workspace.tar.gz.age'
        whole = hashlib.sha256()
        with encrypted.open('wb') as output:
            os.chmod(encrypted, 0o600)
            for part in parts:
                name = part['file']
                if not re.fullmatch(r'workspace\.tar\.gz\.age\.part-\d{4}', name):
                    raise ValueError('Unsafe archive-part filename.')
                p = folder / name
                if p.is_symlink() or not p.is_file() or p.stat().st_size != part['bytes']:
                    raise ValueError('Missing or changed archive part.')
                digest = hashlib.sha256()
                with p.open('rb') as source:
                    for block in iter(lambda: source.read(1024 * 1024), b''):
                        digest.update(block); whole.update(block); output.write(block)
                if digest.hexdigest() != part['sha256']:
                    raise ValueError('Archive part failed checksum verification.')
        if whole.hexdigest() != manifest['archiveSha256']:
            raise ValueError('Complete encrypted archive failed checksum verification.')
        plain = temp / 'workspace.tar.gz'
        subprocess.run([args.age, '-d', '-i', str(key), '-o', str(plain), str(encrypted)], check=True)
        os.chmod(plain, 0o600)
        restored = temp / 'restored'; restored.mkdir(mode=0o700)
        seen = set(); total = 0
        with tarfile.open(plain, 'r:gz') as archive:
            for member in archive:
                rel = PurePosixPath(member.name)
                if rel.is_absolute() or '..' in rel.parts or not rel.parts or rel.parts[0] not in {'work', 'outputs', 'SNAPSHOT-INVENTORY.json'}:
                    raise ValueError('Unsafe path in recovered archive.')
                if member.name in seen or not (member.isfile() or member.isdir()):
                    raise ValueError('Duplicate path or unsupported link in recovered archive.')
                seen.add(member.name)
                total += member.size
                if total > manifest['originalFileBytes'] + 64 * 1024 * 1024:
                    raise ValueError('Recovered archive exceeds its recorded size.')
                path = restored.joinpath(*rel.parts)
                if member.isdir():
                    path.mkdir(mode=0o700, parents=True, exist_ok=True); continue
                path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                with archive.extractfile(member) as source, path.open('xb') as target:
                    shutil.copyfileobj(source, target)
                path.chmod(0o600 | (member.mode & 0o100))
        inventory = json.loads((restored / 'SNAPSHOT-INVENTORY.json').read_text())
        for item in inventory['files']:
            rel = PurePosixPath(item['path'])
            if rel.is_absolute() or '..' in rel.parts:
                raise ValueError('Unsafe inventory path.')
            p = restored.joinpath(*rel.parts)
            digest = hashlib.sha256()
            with p.open('rb') as source:
                for block in iter(lambda: source.read(1024 * 1024), b''): digest.update(block)
            if p.stat().st_size != item['bytes'] or digest.hexdigest() != item['sha256']:
                raise ValueError('Recovered file does not match the snapshot inventory.')
        restored.rename(dest)
    print('Historical workspace restored and every inventoried file verified. Keep this directory private.')

if __name__ == '__main__':
    try: main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error))
