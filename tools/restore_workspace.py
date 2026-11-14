#!/usr/bin/env python3
"""Verify and restore the encrypted historical HaloPlay workspace outside this checkout."""
from pathlib import Path, PurePosixPath
import argparse, hashlib, json, os, re, shutil, subprocess, tarfile, tempfile

ROOT = Path(__file__).resolve().parent.parent
INVENTORY_NAME = 'SNAPSHOT-INVENTORY.json'
INVENTORY_LIMIT = 64 * 1024 * 1024

def count(value, label):
    if type(value) is not int or value < 0:
        raise ValueError('Invalid recorded ' + label + '.')
    return value

def digest(value):
    if not isinstance(value, str) or not re.fullmatch(r'[0-9a-f]{64}', value):
        raise ValueError('Invalid recorded SHA256.')
    return value

def safe_path(name, inventory=False):
    if not isinstance(name, str) or '\\' in name or '\x00' in name:
        raise ValueError('Unsafe path in recovered archive.')
    rel = PurePosixPath(name)
    if rel.is_absolute() or '..' in rel.parts or not rel.parts or rel.as_posix() != name:
        raise ValueError('Unsafe path in recovered archive.')
    if name == INVENTORY_NAME and not inventory:
        return rel
    if rel.parts[0] not in {'work', 'outputs'} or (inventory and len(rel.parts) < 2):
        raise ValueError('Unsafe inventory or archive path.')
    return rel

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
    if not isinstance(manifest, dict) or type(manifest.get('format')) is not int or manifest['format'] != 1 or manifest.get('archive') != 'workspace.tar.gz.age':
        raise ValueError('Unsupported workspace manifest format.')
    recorded_count = count(manifest.get('originalFileCount'), 'file count')
    recorded_bytes = count(manifest.get('originalFileBytes'), 'file bytes')
    archive_bytes = count(manifest.get('archiveBytes'), 'archive bytes')
    archive_hash = digest(manifest.get('archiveSha256'))
    parts = manifest.get('parts')
    if not isinstance(parts, list) or not parts or any(not isinstance(part, dict) for part in parts):
        raise ValueError('Invalid archive parts.')
    if any(not isinstance(part.get('file'), str) for part in parts) or len({part['file'] for part in parts}) != len(parts):
        raise ValueError('Invalid or duplicate archive parts.')
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.haloplay-workspace-', dir=dest.parent) as temp:
        temp = Path(temp)
        encrypted = temp / 'workspace.tar.gz.age'
        whole = hashlib.sha256()
        with encrypted.open('wb') as output:
            os.chmod(encrypted, 0o600)
            for index, part in enumerate(parts):
                name = part['file']
                if name != f'workspace.tar.gz.age.part-{index:04d}':
                    raise ValueError('Unsafe archive-part filename.')
                part_bytes = count(part.get('bytes'), 'part bytes')
                part_hash = digest(part.get('sha256'))
                p = folder / name
                if p.is_symlink() or not p.is_file() or p.stat().st_size != part_bytes:
                    raise ValueError('Missing or changed archive part.')
                part_digest = hashlib.sha256()
                with p.open('rb') as source:
                    for block in iter(lambda: source.read(1024 * 1024), b''):
                        part_digest.update(block); whole.update(block); output.write(block)
                if part_digest.hexdigest() != part_hash:
                    raise ValueError('Archive part failed checksum verification.')
        if encrypted.stat().st_size != archive_bytes or whole.hexdigest() != archive_hash:
            raise ValueError('Complete encrypted archive failed checksum verification.')
        plain = temp / 'workspace.tar.gz'
        subprocess.run([args.age, '-d', '-i', str(key), '-o', str(plain), str(encrypted)], check=True)
        os.chmod(plain, 0o600)
        restored = temp / 'restored'; restored.mkdir(mode=0o700)
        seen = set(); restored_files = {}; total = 0
        with tarfile.open(plain, 'r:gz') as archive:
            for member in archive:
                rel = safe_path(member.name)
                if member.size < 0:
                    raise ValueError('Invalid recovered file size.')
                if member.name in seen or not (member.isfile() or member.isdir()):
                    raise ValueError('Duplicate path or unsupported link in recovered archive.')
                seen.add(member.name)
                path = restored.joinpath(*rel.parts)
                if member.isdir():
                    if member.name == INVENTORY_NAME or member.size != 0:
                        raise ValueError('Invalid recovered directory.')
                    path.mkdir(mode=0o700, parents=True, exist_ok=True); continue
                if member.name == INVENTORY_NAME:
                    if member.size > INVENTORY_LIMIT:
                        raise ValueError('Recovered inventory is oversized.')
                else:
                    safe_path(member.name, inventory=True)
                    total += member.size
                    if total > recorded_bytes or len(restored_files) >= recorded_count:
                        raise ValueError('Recovered archive exceeds its recorded size or count.')
                    restored_files[member.name] = member.size
                path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                with archive.extractfile(member) as source, path.open('xb') as target:
                    shutil.copyfileobj(source, target)
                path.chmod(0o600 | (member.mode & 0o100))
        inventory = json.loads((restored / INVENTORY_NAME).read_text())
        if not isinstance(inventory, dict) or type(inventory.get('format')) is not int or inventory['format'] != 1 or not isinstance(inventory.get('files'), list):
            raise ValueError('Unsupported workspace inventory format.')
        if len(restored_files) != recorded_count or total != recorded_bytes or len(inventory['files']) != recorded_count:
            raise ValueError('Recovered file count or byte total does not match the manifest.')
        inventoried = set(); inventoried_bytes = 0
        for item in inventory['files']:
            if not isinstance(item, dict):
                raise ValueError('Invalid inventory entry.')
            rel = safe_path(item.get('path'), inventory=True)
            name = rel.as_posix()
            if name in inventoried or name not in restored_files:
                raise ValueError('Duplicate or missing inventory file.')
            inventoried.add(name)
            size = count(item.get('bytes'), 'inventory file bytes'); expected_hash = digest(item.get('sha256'))
            inventoried_bytes += size
            p = restored.joinpath(*rel.parts)
            file_digest = hashlib.sha256()
            with p.open('rb') as source:
                for block in iter(lambda: source.read(1024 * 1024), b''): file_digest.update(block)
            if p.stat().st_size != size or file_digest.hexdigest() != expected_hash:
                raise ValueError('Recovered file does not match the snapshot inventory.')
        if inventoried != set(restored_files) or inventoried_bytes != recorded_bytes:
            raise ValueError('Inventory does not cover every recovered file exactly once.')
        restored.rename(dest)
    print('Historical workspace restored and every inventoried file verified. Keep this directory private.')

if __name__ == '__main__':
    try: main()
    except (ValueError, OSError, tarfile.TarError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error))
