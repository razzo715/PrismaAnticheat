"""Every class of the given jars loads on the given Java version. Usage: class_version.py <java> <jar>...

Example: class_version.py 21 build/libs/PrismaAC-*.jar (Paper 1.21.11 runs on Java 21: class files up to 65).
Classes under META-INF/versions/ (multi-release jars) are skipped: the JVM picks them only when it supports them.
"""
import glob
import struct
import sys
import zipfile


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 2
    java = int(argv[1])
    limit = java + 44  # Java 8 = 52, Java 21 = 65, Java 25 = 69
    jars = sorted({path for pattern in argv[2:] for path in glob.glob(pattern)})
    if not jars:
        print('::error::no jar found for ' + ' '.join(argv[2:]))
        return 1
    bad = 0
    for jar in jars:
        checked = 0
        with zipfile.ZipFile(jar) as archive:
            for name in archive.namelist():
                if not name.endswith('.class') or name.startswith('META-INF/versions/'):
                    continue
                header = archive.read(name)[:8]
                if len(header) < 8 or header[:4] != b'\xca\xfe\xba\xbe':
                    continue
                major = struct.unpack('>H', header[6:8])[0]
                checked += 1
                if major > limit:
                    print(f'::error file={jar}::{name} is class file version {major} (Java {major - 44}): '
                          f'it does not load on Java {java}')
                    bad += 1
        print(f'{jar}: {checked} classes, highest allowed version {limit} (Java {java})')
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
