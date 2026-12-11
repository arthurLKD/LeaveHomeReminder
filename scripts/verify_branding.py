#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail closed for Lingxing branding/version; optional compiled APK check."""
import argparse
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANDROID = '{http://schemas.android.com/apk/res/android}'
EXPECTED_PACKAGE = 'com.openminis.leavehome'
EXPECTED_NAME = '临行'
EXPECTED_VERSION = '0.1.1'
EXPECTED_CODE = '2'


def check_source():
    res = ROOT / 'app/src/main/res'
    strings = {e.get('name'): e.text for e in ET.parse(res/'values/strings.xml').getroot()}
    assert strings['app_name'] == EXPECTED_NAME, 'app_name differs'
    assert strings['monitor_running'] == '临行正在运行', 'service title differs'
    config = (ROOT/'app/build.gradle.kts').read_text()
    for key, value in [('applicationId', EXPECTED_PACKAGE), ('versionName', EXPECTED_VERSION)]:
        assert re.search(rf'{key}\s*=\s*"{re.escape(value)}"', config), f'{key} differs'
    assert re.search(r'versionCode\s*=\s*2\b', config), 'versionCode differs'
    source = (ROOT/'app/src/main/kotlin/com/openminis/leavehome/ui/main/MainScreen.kt').read_text()
    assert source.count('stringResource(R.string.app_name)') == 2, 'screen titles must share app_name'
    notification = (ROOT/'app/src/main/kotlin/com/openminis/leavehome/monitor/NotificationHelper.kt').read_text()
    assert notification.count('.setSmallIcon(R.drawable.ic_notification)') == 3, 'notification icon differs'
    assert 'context.getString(R.string.monitor_running)' in notification
    for version in ('v26', 'v33'):
        for name in ('ic_launcher.xml', 'ic_launcher_round.xml'):
            xml = ET.parse(res/f'mipmap-anydpi-{version}'/name).getroot()
            for tag in ('background', 'foreground'):
                ref = xml.find(tag).get(ANDROID+'drawable')
                assert (res/'drawable'/f'{ref.split("/")[1]}.xml').is_file(), ref
            if version == 'v33':
                assert xml.find('monochrome').get(ANDROID+'drawable') == '@drawable/ic_launcher_monochrome'
    print('PASS: source name, versionCode=2, versionName=0.1.1, shared titles, icons')


def check_apk(apk, tools):
    out = subprocess.check_output([str(tools/'aapt'), 'dump', 'badging', str(apk)], text=True)
    checks = {
        'package': f"package: name='{EXPECTED_PACKAGE}'",
        'versionName': f"versionName='{EXPECTED_VERSION}'",
        'versionCode': f"versionCode='{EXPECTED_CODE}'",
        'label': f"application-label:'{EXPECTED_NAME}'",
        'minSdk': "sdkVersion:'24'",
        'targetSdk': "targetSdkVersion:'36'",
    }
    for key, fragment in checks.items():
        assert fragment in out, f'compiled {key} mismatch'
    # Exercise the compiled launcher XML, not just filenames in source.
    for folder in ('mipmap-anydpi-v26', 'mipmap-anydpi-v33'):
        for name in ('ic_launcher.xml', 'ic_launcher_round.xml'):
            xml = subprocess.check_output([str(tools/'aapt'), 'dump', 'xmltree', str(apk), f'res/{folder}/{name}'], text=True)
            assert 'adaptive-icon' in xml and 'foreground' in xml and 'background' in xml
            if folder.endswith('v33'): assert 'monochrome' in xml
    print('PASS: compiled label=临行, version=0.1.1(2), package/SDK/adaptive/monochrome')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--build-tools', type=Path)
    args = parser.parse_args()
    check_source()
    if args.apk:
        assert args.build_tools and (args.build_tools/'aapt').is_file(), 'build-tools/aapt required'
        check_apk(args.apk.resolve(), args.build_tools.resolve())


if __name__ == '__main__':
    main()
