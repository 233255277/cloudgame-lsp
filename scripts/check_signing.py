"""Offline signing hygiene check; report locations only, never matched values."""
import argparse
import re
import stat
import subprocess
import sys
import zipfile
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[1]
KEY_SUFFIXES = {'.jks', '.keystore', '.p12', '.pfx', '.key'}
TEXT = {'.md', '.txt', '.gradle', '.properties', '.sh', '.bat', '.ps1', '.xml',
        '.java', '.kt', '.kts', '.json', '.yml', '.yaml', '.pem', '.env', '.example'}
MAX_TEXT = 8 * 1024 * 1024
RULES = {
    'password argument': re.compile(r'(?i)(?<!\w)-(?:key|store)pass\s+\S'),
    'password literal': re.compile(
        r'''(?ix)(?<!-)\b(?:store|key)[_-]?pass(?:word)?\b["'`]?\s*'''
        r'''(?:[=:]\s*|\|\s*|\s+(?=["']))["'`]*[ \t]*(?![$<\s`"'|#])\S'''),
    'password fallback': re.compile(
        r'''(?i)getProperty\(\s*["'](?:store|key)Password["']\s*,\s*["'][^"']+'''),
    'private key': re.compile(r'-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----'),
}


def sensitive(name):
    p = PurePosixPath(name.replace('\\', '/').lower())
    return (p.name in {'keystore.properties', 'local.properties', '.env', '.git'}
            or p.suffix in KEY_SUFFIXES or 'keystore' in p.parts or '.git' in p.parts)


def inspect_file(name, size, read_bytes):
    if sensitive(name):
        yield name, 0, 'private path'
        return
    if PurePosixPath(name.lower()).suffix not in TEXT:
        return
    if size > MAX_TEXT:
        yield name, 0, 'oversize text, review manually'
        return
    try:
        text = read_bytes().decode('utf-8-sig')
    except UnicodeDecodeError:
        yield name, 0, 'unsupported encoding'
        return
    for number, line in enumerate(text.splitlines(), 1):
        for kind, rule in RULES.items():
            if rule.search(line):
                yield name, number, kind


def archive(path):
    with zipfile.ZipFile(path) as z:
        seen = set()
        for item in z.infolist():
            name = item.filename.replace('\\', '/')
            key = name.casefold()
            if (key in seen or '..' in PurePosixPath(name).parts or name.startswith('/')
                    or ':' in name or stat.S_ISLNK(item.external_attr >> 16)):
                yield name, 0, 'ambiguous or unsafe path'
                continue
            seen.add(key)
            if not item.is_dir():
                yield from inspect_file(name, item.file_size, lambda: z.read(item))


def git_paths(root, *args):
    raw = subprocess.check_output(['git', '-C', str(root), *args], stderr=subprocess.DEVNULL)
    return {item.decode('utf-8') for item in raw.split(b'\0') if item}


def history(root):
    for name in sorted(git_paths(root, 'log', '--all', '--format=', '--name-only', '-z', '--no-renames')):
        if sensitive(name):
            yield name, 0, 'private path in reachable history'


def worktree(root):
    for name in sorted(git_paths(root, 'ls-files', '-z', '--cached', '--others', '--exclude-standard')):
        path = root / name
        if path.is_symlink() or not path.resolve().is_relative_to(root):
            yield name, 0, 'external or symbolic path'
        elif path.is_file():
            yield from inspect_file(name, path.stat().st_size, path.read_bytes)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--zip', type=Path, help='inspect a source ZIP without extraction')
    mode.add_argument('--history', action='store_true', help='check reachable Git path names only')
    args = parser.parse_args()
    issues = archive(args.zip) if args.zip else history(ROOT) if args.history else worktree(ROOT)
    count = 0
    try:
        for name, line, kind in issues:
            print(f'{name!r}:{line}: {kind}')
            count += 1
    except (OSError, subprocess.CalledProcessError, zipfile.BadZipFile, RuntimeError, UnicodeError) as exc:
        print('Incomplete check:', type(exc).__name__, file=sys.stderr)
        return 2
    print('Signing check findings:', count)
    return int(count != 0)


if __name__ == '__main__':
    sys.exit(main())
