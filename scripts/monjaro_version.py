#!/usr/bin/env python3
"""Print the build number of a Monjaro release tag, such as 5 for v0.2.23-monjaro.5.

The upstream part of the tag must be the version in mobile/build.gradle.kts, so a release cannot
carry a version name that differs from its tag.
"""
from pathlib import Path
import re
import sys

GRADLE = Path(__file__).resolve().parents[1] / 'mobile' / 'build.gradle.kts'


def build_number(tag, gradle_text):
    match = re.fullmatch(r'v(\d+\.\d+\.\d+)-monjaro\.([1-9]\d{0,2})', tag)
    if not match:
        raise ValueError(f'{tag!r} does not look like v0.2.23-monjaro.5')
    upstream = re.search(r'^\s*versionName = "([^"]+)"', gradle_text, re.M).group(1)
    if match.group(1) != upstream:
        raise ValueError(f'{tag!r} does not match version {upstream} in mobile/build.gradle.kts')
    return match.group(2)


if __name__ == '__main__':
    try:
        print(build_number(sys.argv[1], GRADLE.read_text()))
    except ValueError as problem:
        raise SystemExit(str(problem))
