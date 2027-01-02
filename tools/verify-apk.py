#!/usr/bin/env python3
"""Validate signed family or universal APKs without installing on a device."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET


def output(*command):
    return subprocess.check_output(command, text=True)


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--family", choices=("arm", "x86", "universal"), default="universal")
parser.add_argument("apk", type=Path, nargs="?", default=Path("app/build/outputs/apk/debug/app-debug.apk"))
parser.add_argument("--performance", action="store_true", help="require non-debuggable, R8 and Baseline Profile")
previous = parser.add_mutually_exclusive_group()
previous.add_argument("--upgrade-from", type=Path, metavar="OLD.apk", help="verify same signers and package, lower old versionCode")
previous.add_argument("--replace-from", type=Path, metavar="OLD.apk", help="verify same signers, package, versionCode and versionName")
args = parser.parse_args()
apk = args.apk
sdk = Path(os.environ["ANDROID_HOME"])
ndk = Path(os.environ.get("ANDROID_NDK_HOME", sdk / "ndk/29.0.14206865"))
tools = sdk / "build-tools/37.0.0"
root = Path(__file__).resolve().parents[1]


def signers(path):
    # Never forward certificate details (including diagnostics) to the console.
    result = subprocess.run([tools / "apksigner", "verify", "--verbose", "--print-certs", path],
                            capture_output=True, text=True, errors="replace")
    if result.returncode:
        raise SystemExit(f"{path.name}: APK signature verification failed")
    count = re.search(r"^Number of signers: (\d+)$", result.stdout, re.M)
    digests = re.findall(
        r"^(?:V\d+(?:\.\d+)? )?Signer(?: #\d+)?:?"
        r"(?: \(minSdkVersion=\d+(?: \(dev release=true\))?, maxSdkVersion=\d+\))?"
        r" certificate SHA-256 digest: ([0-9a-fA-F]{64})$", result.stdout, re.M)
    if not count or not digests or len(digests) != int(count[1]):
        raise SystemExit(f"{path.name}: could not identify every APK signer")
    return sorted(d.lower() for d in digests)


def identity(badging):
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging, re.M)
    if not package or "versionCodeMajor=" in badging.splitlines()[0]:
        raise ValueError("Expected package name and ordinary versionCode")
    return package[1], int(package[2]), package[3]


current_signers = signers(apk)
subprocess.run([tools / "zipalign", "-c", "-P", "16", "4", apk], check=True)
manifest = output(tools / "aapt2", "dump", "badging", apk)
if args.upgrade_from or args.replace_from:
    old = args.upgrade_from or args.replace_from
    if signers(old) != current_signers:
        raise ValueError("APK signer certificates differ")
    package, version, version_name = identity(manifest)
    old_package, old_version, old_name = identity(output(tools / "aapt2", "dump", "badging", old))
    if package != old_package:
        raise ValueError("APK package names differ")
    if args.replace_from:
        if old_version != version or old_name != version_name:
            raise ValueError("Replacement requires the same versionCode and versionName")
        print(f"Replacement signatures and package OK, versionCode {old_version} -> {version}")
    else:
        if old_version >= version:
            raise ValueError("Upgrade requires a strictly increasing versionCode")
        print(f"Upgrade signatures and package OK, versionCode {old_version} -> {version}")
for field in ("package: name='app.yoshisumi.kakushi'", "versionCode='34'", "versionName='0.9.0-alpha-r1'",
              "application-label:'Kakushi for Android'",
              "minSdkVersion:'24'", "targetSdkVersion:'37'",
              "leanback-launchable-activity: name='app.yoshisumi.kakushi.HomeActivity'",
              "uses-feature-not-required: name='android.hardware.touchscreen'",
              "uses-feature-not-required: name='android.hardware.camera'",
              "uses-feature-not-required: name='android.hardware.camera.any'",
              "uses-feature-not-required: name='android.hardware.camera.autofocus'",
              "uses-feature-not-required: name='android.hardware.camera.flash'",
              "uses-feature-not-required: name='android.software.leanback'",
              "uses-feature-not-required: name='android.hardware.screen.portrait'"):
    if field not in manifest:
        raise ValueError(f"Missing manifest field: {field}")
denied = ("RECORD_AUDIO", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE",
          "ACCESS_BACKGROUND_LOCATION",
          "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_VISUAL_USER_SELECTED", "ACCESS_MEDIA_LOCATION")
permissions = output(tools / "aapt2", "dump", "permissions", apk)
for permission in denied:
    if f"android.permission.{permission}" in permissions:
        raise ValueError(f"Unexpected permission: {permission}")
for permission in ("CAMERA", "ACCESS_WIFI_STATE", "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "FOREGROUND_SERVICE_LOCATION"):
    if f"android.permission.{permission}" not in permissions:
        raise ValueError(f"Missing permission: {permission}")
print("Signature, SDK levels, package, ZIP alignment, optional camera hardware and no audio/gallery/background location permissions OK")
tree = output(tools / "aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
for attr, required in (("enableOnBackInvokedCallback", "true"), ("allowBackup", "false"), ("fullBackupContent", "false"),
                       ("extractNativeLibs", "false")):
    if not re.search(rf":{attr}\([^)]*\)={required}", tree):
        raise ValueError(f"Unexpected {attr} setting")
application = tree.split("E: application ", 1)[1].split("E: ", 1)[0]
if not re.search(r":banner\([^)]*\)=@0x[0-9a-f]+", application) or not re.search(
        r"^application: .*banner='res/[^']+'", manifest, re.M):
    raise ValueError("Missing Android TV launcher banner")
debug = re.search(r":debuggable\([^)]*\)=(\S+)", application)
debuggable = (debug is not None and debug[1] != "false") or "application-debuggable" in manifest
if (args.performance or "performance" in apk.name) and debuggable:
    raise ValueError("Performance APK must not be debuggable")
if not args.performance and not debuggable:
    raise ValueError("Expected a debuggable APK; use --performance for an optimized build")
activities = [body for _, body in re.findall(r"\n( +)E: activity (.*?)(?=\n\1E: |\Z)", tree, re.S)]
if any(f'"app.yoshisumi.kakushi.{name}"' in tree for name in ("GroupsActivity", "DevicesActivity")):
    raise ValueError("Top-level tabs must share HomeActivity")
for name in ("HomeActivity", "SettingsActivity", "GroupActivity", "ProfilesActivity", "QrCaptureActivity",
             "DeviceControlActivity", "RemoteManagementActivity", "PairingActivity", "PairLinkActivity",
             "ComposeProfileActivity", "BackupActivity", "UsageActivity", "SessionUsageActivity",
             "DnsToolsActivity", "ProfileEffectsActivity",
             "AccessActivity", "NetworkActivity", "OverrideActivity", "ResourcesActivity",
             "ToolsActivity", "AutomationActivity", "WifiPolicyActivity", "AutomationVpnActivity", "LauncherActionActivity",
             "AutomationControlActivity", "AutomationImportActivity"):
    entry = next((s for s in activities
                  if f'"app.yoshisumi.kakushi.{name}"' in s), "")
    exported = "true" if name in ("HomeActivity", "AutomationControlActivity", "AutomationImportActivity", "PairLinkActivity") else "false"
    if not re.search(rf":exported\([^)]*\)={exported}", entry):
        raise ValueError(f"Missing or incorrectly exported {name}")
    if name in ("NetworkActivity", "AccessActivity", "AutomationActivity", "WifiPolicyActivity",
                "DeviceControlActivity", "RemoteManagementActivity", "PairingActivity",
                "SettingsActivity", "OverrideActivity", "ResourcesActivity", "ProfileEffectsActivity"):
        if (not re.search(r":windowSoftInputMode\([^)]*\)=0x0*10\b", entry)
                or re.search(r":(?:process|theme|taskAffinity|noHistory|launchMode)\(", entry)):
            raise ValueError(f"Expected a normal in-task, resizeable settings Activity: {name}")
    if name == "AutomationControlActivity" and not re.search(r":enabled\([^)]*\)=false", entry):
        raise ValueError("External control must be opt-in")
    if name == "PairLinkActivity" and not all(re.search(pattern, entry) for pattern in (
        r':scheme\([^)]*\)="kakushi"', r':host\([^)]*\)="pair"', r':path\([^)]*\)="/"',
        r':taskAffinity\([^)]*\)=""', r':excludeFromRecents\([^)]*\)=true')):
        raise ValueError("Missing or improperly routed pairing link")
    if name == "LauncherActionActivity":
        for flag, value in (("taskAffinity", '""'), ("noHistory", "true"), ("excludeFromRecents", "true")):
            if not re.search(rf":{flag}\([^)]*\)={value}(?=\s|$)", entry):
                raise ValueError(f"Shortcuts must run outside the editor task: {flag}")
services = [body for _, body in re.findall(r"\n( +)E: service (.*?)(?=\n\1E: |\Z)", tree, re.S)]
device_service = [s for s in services if '"app.yoshisumi.kakushi.DeviceService"' in s]
if (len(device_service) != 1 or not re.search(r":exported\([^)]*\)=false", device_service[0])
        or ":process(" in device_service[0] or ":foregroundServiceType(" not in device_service[0]):
    raise ValueError("Device listener must be a private foreground service in the UI process")
if ('"app.yoshisumi.kakushi.qr"' in tree or "QrScannerFileProvider" in tree
        or "com.google.mlkit." in tree or '"barcode_ui"' in tree):
    raise ValueError("Obsolete scanner module or capture provider")
for component, permission in (("AutomationTileService", "BIND_QUICK_SETTINGS_TILE"),
                              ("GeoUpdateJob", "BIND_JOB_SERVICE"),
                              ("ProfileUpdateJob", "BIND_JOB_SERVICE"), ("ProxyService", "BIND_VPN_SERVICE")):
    entry = next((s for s in services
                  if f'"app.yoshisumi.kakushi.{component}"' in s), "")
    if f'"android.permission.{permission}"' not in entry:
        raise ValueError(f"Missing or unprotected component: {component}")
    if component == "ProxyService" and (not re.search(r':process\([^)]*\)=":concord"', entry) or
                                       not re.search(r":exported\([^)]*\)=false", entry)):
        raise ValueError("Concord must run in a private service process")
    if component == "ProxyService" and not re.search(r":foregroundServiceType\([^)]*\)=0x40000008\b", entry):
        raise ValueError("ProxyService must declare specialUse and opt-in location")
if '":mihomo"' in tree:
    raise ValueError("Obsolete engine process in manifest")
receivers = re.findall(r"\n( +)E: receiver (.*?)(?=\n\1E: |\Z)", tree, re.S)
stop = [s for _, s in receivers if '"app.yoshisumi.kakushi.NotificationStopReceiver"' in s]
if len(stop) != 1 or not re.search(r":exported\([^)]*\)=false", stop[0]) or ":process(" in stop[0]:
    raise ValueError("Notification stop must be private and run in the UI process")
print("Predictive back, activity visibility, opt-in automation and service permissions OK")
resources = output(tools / "aapt2", "dump", "resources", apk)
if "string/launcher_icon_themed\n" in resources:
    raise ValueError("Unexpected launcher icon setting subtitle")
values = root / "app/src/main/res/values"
locales = {"": "en", "ja-rJP": "ja-JP", "ko-rKR": "ko-KR", "ru": "ru", "vi": "vi", "zh": "zh", "zh-rTW": "zh-TW"}
keys = {f"{e.tag}/{e.attrib['name']}" for path in values.glob("*.xml") for e in ET.parse(path).getroot()
        if e.tag in ("string", "plurals") and e.get("translatable") != "false"}
# aapt2 prints multiline strings with literal blank lines.
texts = dict(re.findall(r"^    resource \S+ ((?:string|plurals)/\S+)\n(.*?)(?=^    resource |^  type |\Z)",
                        resources, re.M | re.S))
for key in sorted(keys):
    translations = dict(re.findall(r"^      \(([^)]*)\) (.*(?:\n        .*)*)", texts.get(key, ""), re.M))
    for locale, tag in locales.items():
        text = translations.get(locale)
        if not text or text == '""':
            raise ValueError(f"Missing {key} translation for {tag}")
        if key.startswith("plurals/"):
            forms = {"en": {"one"}, "ru": {"one", "few", "many"}}.get(tag, set()) | {"other"}
            if not forms.issubset(re.findall(r'^        (\w+)=".+', text, re.M)):
                raise ValueError(f"Missing plural forms for {key} in {tag}")
print(f"All seven locales present for {len(keys)} app text resources (including plurals)")


def resource(name):
    match = re.search(rf"^    resource (0x[0-9a-f]+) {re.escape(name)}\n((?: +\(.*\n)+)", resources, re.M)
    if not match:
        raise ValueError(f"Missing resource {name}")
    return match.groups()


def xml(name, qualifier=""):
    _, detail = resource(name)
    path = re.search(rf"\({re.escape(qualifier)}\) \(file\) (\S+) type=XML", detail)
    if not path:
        raise ValueError(f"Missing {qualifier} XML for {name}")
    return output(tools / "aapt2", "dump", "xmltree", apk, "--file", path[1])


if "xml/qr_capture" in resources:
    raise ValueError("Obsolete photo capture path")
for symbol in ("home", "groups", "devices"):
    for variant in ("", "_filled"):
        if "E: vector " not in xml(f"drawable/tab_{symbol}{variant}"):
            raise ValueError("Missing navigation symbol")


def check_shortcut_layers(name):
    icon = "drawable/quick_" + name
    glyph = icon + "_glyph"
    bg, fg = resource("drawable/launcher_background")[0], resource(glyph)[0]
    for qualifier, container, expected in (
            ("", "layer-list", [("item", bg), ("item", fg)]),
            ("anydpi-v26", "adaptive-icon", [("background", bg), ("foreground", fg), ("monochrome", fg)])):
        # Bind each drawable to its own element, even when two layers share the same ID.
        elements = re.findall(r"^( *)E: (\S+)(.*?)(?=^ *E: |\Z)", xml(icon, qualifier), re.M | re.S)
        if len(elements) != len(expected) + 1 or elements[0][1] != container:
            raise ValueError(f"Incorrect {container} structure for shortcut {name}")
        child_indent = elements[1][0]
        for (indent, tag, body), (layer, ref) in zip(elements[1:], expected, strict=True):
            refs = re.findall(r":drawable\([^)]*\)=(\S+)", body)
            if indent <= elements[0][0] or indent != child_indent or tag != layer or refs != ["@" + ref]:
                raise ValueError(f"Incorrect {container} {layer} for shortcut {name}")
    return glyph


def check_shortcut_gradient(fill, name):
    match = re.search(rf"^    resource {fill} (\S+)", resources, re.M)
    if not match:
        raise ValueError(f"Unresolved gradient for shortcut {name}: {fill}")
    gradient = xml(match[1])
    stops = re.findall(r":(start|end|center)Color\([^)]*\)=(\S+)", gradient)
    if (re.findall(r"^ *E: (\S+)", gradient, re.M) != ["gradient"]
            or not {"start", "end"} <= {key for key, _ in stops}
            or any(not re.fullmatch(r"#ff[0-9a-f]{6}", color, re.I) for _, color in stops)):
        raise ValueError(f"Expected an opaque ribbon gradient for shortcut {name}: {fill}")


for attr, name in (("localeConfig", "locales_config"), ("dataExtractionRules", "data_extraction_rules")):
    if not re.search(rf":{attr}\([^)]*\)=@{resource('xml/' + name)[0]}\b", application):
        raise ValueError(f"Wrong application {attr}")
if sorted(re.findall(r':name\([^)]*\)="([^"]+)"', xml("xml/locales_config"))) != sorted(locales.values()):
    raise ValueError("System locale list does not match the seven app locales")
rules = xml("xml/data_extraction_rules")
domains = {"root", "file", "database", "sharedpref", "external", "device_root", "device_file",
           "device_database", "device_sharedpref"}
for section in ("cloud-backup", "device-transfer"):
    match = re.search(rf"^    E: {section} .*\n((?:        .*\n)+)", rules, re.M)
    entries = match[1].split("E: exclude ")[1:] if match else []
    if (not match or "E: include " in match[1] or len(entries) != len(domains)
            or any('A: path="."' not in entry for entry in entries)
            or set(re.findall(r'A: domain="([^"]+)"', match[1])) != domains):
        raise ValueError(f"Incomplete exclusions in {section}")
print("System locale list and backup/transfer exclusions OK")


_, titles = resource("string/nav_overrides")
if '(zh) "内核设置"' not in titles or '(zh-rTW) "核心設定"' not in titles:
    raise ValueError("Incorrect core settings label")
_, hint = resource("string/kernel_naive_hint")
if ('(zh) "仅 Kakusu 内核支持 NaïveProxy 协议"' not in hint
        or '(zh-rTW) "僅限 Kakusu 核心支援 NaïveProxy 協定"' not in hint):
    raise ValueError("Incorrect kernel capability hint")
for name, simplified, traditional in (("net_title", "网络", "網路"), ("net_routing", "路由", "路由")):
    _, labels = resource("string/" + name)
    if f'(zh) "{simplified}"' not in labels or f'(zh-rTW) "{traditional}"' not in labels:
        raise ValueError(f"Incorrect network label: {name}")
if any(re.search(r'^      \(zh-rTW\) .*代理', texts[key], re.M) for key in keys):
    raise ValueError("Expected Proxy in Traditional Chinese")
wordmark = xml("drawable/kakushi_wordmark")
if wordmark.count("E: path ") != 7 or not re.search(
        rf":pathData\([^)]*\)=@{resource('string/launcher_silhouette')[0]}\b", wordmark):
    raise ValueError("Missing Kakushi wordmark or launcher K")
launcher = "mipmap/ic_launcher"
dynamic = "mipmap/ic_launcher_dynamic"
for attr in ("icon", "roundIcon"):
    if not re.search(rf":{attr}\([^)]*\)=@{resource(launcher)[0]}\b", application):
        raise ValueError(f"Wrong application {attr}")
aliases = re.findall(r"\n( +)E: activity-alias (.*?)(?=\n\1E: |\Z)", tree, re.S)
if len(aliases) != 2:
    raise ValueError("Expected exactly two launcher aliases")
if '"app.yoshisumi.kakushi.HomeActivity"' not in tree.split("E: activity-alias ", 1)[0]:
    raise ValueError("The launcher target must be declared before its aliases")
shortcuts = resource("xml/shortcuts")[0]
launcher_label, short_names = resource("string/launcher_name")
home = next(body for body in tree.split("E: activity ") if '"app.yoshisumi.kakushi.HomeActivity"' in body)
if '() "Kakushi"' not in short_names or not re.search(rf":label\([^)]*\)=@{launcher_label}\b", home.split("E: ")[0]):
    raise ValueError("Expected a short Kakushi label on the TV launcher")
for name, active, icon in (("MainActivity", "true", launcher), ("DynamicLauncher", "false", dynamic)):
    alias = next((body for _, body in aliases if f'"app.yoshisumi.kakushi.{name}"' in body), "")
    for attr, expected in (("enabled", active), ("exported", "true"), ("label", "@" + launcher_label),
                           ("targetActivity", '"app.yoshisumi.kakushi.HomeActivity"'),
                           ("icon", "@" + resource(icon)[0]), ("roundIcon", "@" + resource(icon)[0])):
        if not re.search(rf":{attr}\([^)]*\)={re.escape(expected)}(?=\s|$)", alias):
            raise ValueError(f"Incorrect {name} {attr}")
    for intent in ("action.MAIN", "category.LAUNCHER"):
        if f'"android.intent.{intent}"' not in alias:
            raise ValueError(f"Missing {intent} in {name}")
    if '"android.app.shortcuts"' not in alias or not re.search(rf":resource\([^)]*\)=@{shortcuts}\b", alias):
        raise ValueError(f"Missing static shortcuts in {name}")
if len(re.findall(r':name\([^)]*\)="android.intent.category.LAUNCHER"', tree)) != 2:
    raise ValueError("Duplicate phone launcher entry")
actions = xml("xml/shortcuts").split("E: shortcut ")[1:]
if len(actions) != 3:
    raise ValueError("Expected three static proxy shortcuts")
for action, name in zip(actions, ("toggle", "start", "stop"), strict=True):
    label = "shortcut_toggle" if name == "toggle" else name
    prefix = "app.yoshisumi.kakushi"
    if action.count("E: intent ") != 1:
        raise ValueError(f"Unexpected intent stack for {name}")
    for attr, expected in (("shortcutId", f'"{name}"'), ("targetPackage", f'"{prefix}"'),
                           ("targetClass", f'"{prefix}.LauncherActionActivity"'),
                           ("action", f'"{prefix}.shortcut.{name.upper()}"'),
                           ("shortcutShortLabel", "@" + resource("string/quick_" + name)[0]),
                           ("shortcutLongLabel", "@" + resource("string/" + label)[0]),
                           ("icon", "@" + resource("drawable/quick_" + name)[0])):
        if not re.search(rf":{attr}\([^)]*\)={re.escape(expected)}(?=\s|$)", action):
            raise ValueError(f"Incorrect {attr} for shortcut {name}")
    art = xml(check_shortcut_layers(name))
    fills = re.findall(r":fillColor\([^)]*\)=@(0x[0-9a-f]+)", art)
    if art.count("E: path ") != 3 or len(fills) != 3:
        raise ValueError(f"Expected three ribbon faces for shortcut {name}")
    for fill in fills:
        check_shortcut_gradient(fill, name)
print("Private start, stop and toggle shortcuts, labels, tasks and icons OK")
if "() @mipmap/ic_launcher" not in resource(dynamic)[1]:
    raise ValueError("The disabled dynamic alias needs a pre-31 fallback")
legacy = xml(launcher, "anydpi")
if "E: vector " not in legacy or legacy.count("E: path ") != 4:
    raise ValueError("Missing legacy launcher icon")
paths = ET.parse(values / "launcher_paths.xml").getroot()
for key in ("launcher_stem", "launcher_rise", "launcher_return", "launcher_silhouette"):
    ref, text = resource("string/" + key)
    expected = paths.find(f"string[@name='{key}']").text
    drawing = xml("drawable/launcher_monochrome") if key.endswith("silhouette") else legacy
    if f'() "{expected}"' not in text or not re.search(rf":pathData\([^)]*\)=@{ref}\b", drawing):
        raise ValueError(f"Unresolved launcher path: {key}")
fills = re.findall(r":fillColor\([^)]*\)=@(0x[0-9a-f]+)", legacy)
if len(fills) != 4:
    raise ValueError("Legacy launcher needs four gradient resources")
for fill in fills:
    gradient = xml(re.search(rf"resource {fill} (\S+)", resources)[1], "anydpi")
    if "E: gradient " not in gradient or len(re.findall(r":(?:start|end)Color\([^)]*\)=#ff[0-9a-f]{6}", gradient)) != 2:
        raise ValueError("Legacy launcher must use resolvable opaque gradients")
for icon, version in ((launcher, 26), (launcher, 33), (dynamic, 31), (dynamic, 33)):
    layers = xml(icon, f"anydpi-v{version}")
    foreground = "launcher" if icon == launcher else "launcher_dynamic"
    required = {"background": foreground + "_background", "foreground": foreground}
    if version == 33:
        required["monochrome"] = "launcher_monochrome"
    if "E: adaptive-icon " not in layers:
        raise ValueError("Missing adaptive icon")
    for layer, name in required.items():
        ref = resource("drawable/" + name)[0]
        if not re.search(rf"E: {layer} [^\n]*\n[^\n]*:drawable\([^)]*\)=@{ref}\b", layers):
            raise ValueError(f"Incorrect {icon} v{version} {layer}")
mono = xml("drawable/launcher_monochrome")
if mono.count("E: path ") != 1 or "=#ff000000" not in mono or "fillAlpha" in mono:
    raise ValueError("Expected an unmasked single monochrome silhouette")
background = xml("drawable/launcher_background")
if "M0,0 H108 V108 H0 Z" not in background:
    raise ValueError("Adaptive icon does not cover its viewport")
fill = re.search(r":fillColor\([^)]*\)=@(0x[0-9a-f]+)", background)[1]
gradient = xml(re.search(rf"resource {fill} (\S+)", resources)[1])
colors = re.findall(r":(?:start|end|center)Color\([^)]*\)=#(\w+)", gradient)
if len(colors) != 3 or any(len(c) != 8 or not c.startswith("ff") or c == "ffffffff" for c in colors):
    raise ValueError("Adaptive icon background must be opaque and colored")
for name, count in (("launcher_dynamic", 3), ("launcher_dynamic_background", 1)):
    drawable = xml("drawable/" + name, "v31")
    if count == 1 and "M0,0 H108 V108 H0 Z" not in drawable:
        raise ValueError("Dynamic background does not cover its viewport")
    fills = re.findall(r":fillColor\([^)]*\)=@(0x[0-9a-f]+)", drawable)
    if len(fills) != count:
        raise ValueError(f"Incorrect number of dynamic gradients in {name}")
    for fill in fills:
        gradient = xml(re.search(rf"resource {fill} (\S+)", resources)[1], "v31")
        refs = re.findall(r":(?:start|end|center)Color\([^)]*\)=(\S+)", gradient)
        if len(refs) < 2 or not all(c.startswith("@0x0106") for c in refs):
            raise ValueError(f"Expected system color references for {name}")
        if count == 1 and set(refs) != {"@0x01060041", "@0x01060042", "@0x0106005b"}:
            raise ValueError("Dynamic background must use dark, opaque system accents")
print("Core labels, launcher aliases, legacy, adaptive, round, monochrome and system color layers OK")


def check_dex(archive, directory):
    # Verify the exact ART entry points, not just strings in an R8 mapping.
    prefix = "Lapp/yoshisumi/kakushi/"
    wanted = {
        "HomeActivity": {"<init>": "()V"},
        "GroupActivity": {"<init>": "()V"},
        "DeviceControlActivity": {"<init>": "()V"},
        "RemoteManagementActivity": {"<init>": "()V"},
        "PairingActivity": {"<init>": "()V"},
        "WifiPolicyActivity": {"<init>": "()V"},
        "LauncherActionActivity": {"<init>": "()V"},
        "ProfileBridge": {"call": "([B)[B"},
        "RouteHost": {"main": "([Ljava/lang/String;)V", "listen": "(Ljava/lang/String;I)I",
                      "serve": "(III)Z", "classifier": "(IIII)I"},
        "ConcordNative": {"openSession": f"({prefix}FrameReceiver;)J", "sendFrame": "(J[B)Z",
                          "closeSession": "(J)V", "setPlatformHost": f"({prefix}PlatformHost;)V", "adoptFd": "(I)J"},
        "FrameReceiver": {"onFrame": "([B)Z"},
        "PlatformHost": {"protect": "(I)Z", "resolveUid": "(ILjava/lang/String;Ljava/lang/String;)I",
                         "resolvePackage": "(I)Ljava/lang/String;"},
    }
    # Only compare ACC_NATIVE and ACC_STATIC; callbacks and constructors are ordinary instance methods.
    native, static = 0x0100, 0x0008
    wanted["KakusuNative"] = wanted["ConcordNative"].copy()
    flags = {"ProfileBridge": native, "ConcordNative": native | static, "KakusuNative": native | static,
             "RouteHost": native | static}
    r8 = False
    path = directory / "check.dex"
    for name in archive.namelist():
        if not re.fullmatch(r"classes\d*\.dex", name):
            continue
        data = archive.read(name)
        if any((prefix + old_tab + ";").encode() in data for old_tab in ("GroupsActivity", "DevicesActivity")):
            raise ValueError(f"Obsolete top-level Activity in {name}")
        if re.search(rb"Lapp/yoshisumi/kakushi/[^;\x00]*Mihomo|MIHOMO_REVISION|libmihomo\.so", data, re.I):
            raise ValueError(f"Obsolete engine reference in {name}")
        r8 |= b"~~R8{" in data
        if not any((prefix + c + ";").encode() in data for c, methods in wanted.items() if methods):
            continue
        path.write_bytes(data)
        current = method = signature = None
        with subprocess.Popen([tools / "dexdump", "-n", path], stdout=subprocess.PIPE) as proc:
            for line in proc.stdout:
                if line.startswith(b"  Class descriptor"):
                    descriptor = line.split(b"'")[1].decode(errors="replace")
                    current = descriptor[len(prefix):-1] if descriptor.startswith(prefix) else None
                    method = signature = None
                elif current in wanted:
                    if line.startswith(b"      name "):
                        method = line.split(b"'")[1].decode(errors="replace")
                        signature = None
                    elif line.startswith(b"      type ") and method in wanted[current]:
                        signature = line.split(b"'")[1].decode()
                        if wanted[current][method] != signature:
                            raise ValueError(f"Wrong JNI descriptor {current}.{method}: {signature}")
                    elif line.startswith(b"      access ") and signature is not None:
                        actual = int(line.split()[2], 16) & (native | static)
                        expected = static if current == "RouteHost" and method == "main" else flags.get(current, 0)
                        if actual != expected:
                            raise ValueError(f"Wrong native/static flags {current}.{method}: "
                                             f"expected {expected:#06x}, got {actual:#06x}")
                        del wanted[current][method]
                        signature = None
            if proc.wait():
                raise ValueError(f"Could not inspect {name}")
    if any(wanted.values()):
        raise ValueError(f"Missing launcher, JNI methods or callbacks: {wanted}")
    if not debuggable:
        if not r8:
            raise ValueError("Missing R8 build marker")
        for name, magic in (("prof", b"pro\0"), ("profm", b"prm\0")):
            data = archive.read("assets/dexopt/baseline." + name)
            if not data.startswith(magic) or len(data) < 16:
                raise ValueError("Missing or corrupt Baseline Profile")
    print("DEX JNI methods and callbacks OK" + (", R8 and Baseline Profile OK" if not debuggable else " (debug)"))


def go_notices(meta):
    """Match catalog titles to the linked modules, including Concord's vendored fork."""
    titles = {"SDK · Go " + meta[0].split()[-1]}
    deps = []
    for line in meta[1:]:
        fields = line.split()
        if fields[:1] == ["dep"]:
            deps.append(" ".join(fields[1:3]))
        elif fields[:1] == ["=>"]:
            if fields[1:3] == ["../../../vendor/tailscale", "(devel)"]:
                deps[-1] += " (Concord)"
            else:
                deps[-1] = " ".join(fields[1:3])
    if not deps:
        raise ValueError("Missing Go module metadata")
    return titles | {"Go · " + dep for dep in deps}


targets = {"arm64-v8a": "arm64", "armeabi-v7a": "arm", "x86_64": "amd64", "x86": "386"}
if args.family != "universal":
    targets = {abi: arch for abi, arch in targets.items() if abi.startswith(args.family)}
with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as scratch:
    entries = archive.namelist()
    if len(entries) != len(set(entries)):
        raise ValueError("Duplicate APK entries")
    if any("mihomo" in path.lower() for path in entries):
        raise ValueError("Obsolete engine asset in APK")
    for label, base, name in (("Kakushi", ".", "LICENSE"), ("Kakushi", ".", "NOTICE.md"),
                              ("Kakushi", "docs", "dependency-notices.json"),
                              ("FlClash", "FlClash", "LICENSE"), ("Concord", "FlClash/concord", "LICENSE"),
                              ("Kakusu", "concord-build/kakusu", "LICENSE"),
                              ("Kakusu", "concord-build/kakusu", "THIRD_PARTY_NOTICES.md"),
                              ("Concord", "FlClash/concord", "THIRD_PARTY_NOTICES.md")):
        source = (root / base / name).read_bytes()
        if not source.strip() or archive.read(f"assets/licenses/{label}/{name}") != source:
            raise ValueError(f"Empty or incorrect {label} {name}")
    catalog = json.loads(archive.read("assets/licenses/Kakushi/dependency-notices.json"))
    rows, texts = catalog["entries"], catalog["texts"]
    titles = {row["title"] for row in rows}
    go_titles = {t for t in titles if t.startswith(("Go · ", "SDK · "))}
    if (catalog["schema"] != 1 or len(titles) != len(rows)
            or sum(t.startswith("Android · ") for t in titles) != 67
            or not {"Android · androidx.tv:tv-material 1.1.0",
                    "Android · androidx.profileinstaller:profileinstaller 1.4.1"} <= titles
            or sum(t.startswith("Rust · ") for t in titles) != 358
            or len(titles) != 67 + 358 + len(go_titles)):
        raise ValueError("Unexpected dependency catalog; review the inventory on upgrades")
    if any(not row["files"] or not row["title"].strip() for row in rows) or (
            {ref for row in rows for ref in row["files"].values()} != texts.keys()):
        raise ValueError("Missing or unreferenced dependency notices")
    for sha, data in texts.items():
        if not data.strip() or hashlib.sha256(data.encode()).hexdigest() != sha:
            raise ValueError("Damaged dependency notice text")
    linked = set()
    libraries = ("libconcord.so", "libconcord_tsnet.so", "libcore_jni.so", "libprofile.so", "libroute.so",
                 "libkakusu.so", "libkakusu_jni.so", "libandroidx.graphics.path.so")
    expected_libs = {f"lib/{abi}/{name}" for abi in targets for name in libraries}
    actual_libs = {path for path in entries if path.endswith(".so") or
                   (path.startswith("lib/") and not path.endswith("/"))}
    if actual_libs != expected_libs:
        raise ValueError(f"Missing or unexpected APK libraries: {sorted(actual_libs ^ expected_libs)}")
    check_dex(archive, Path(scratch))
    for abi, arch in targets.items():
        folder = Path(scratch) / abi
        folder.mkdir()
        for name in libraries:
            entry = archive.getinfo(f"lib/{abi}/{name}")
            if entry.compress_type != zipfile.ZIP_STORED:
                raise ValueError(f"{abi}/{name}: compressed native library")
            library = folder / name
            with archive.open(entry) as source, library.open("wb") as dest:
                shutil.copyfileobj(source, dest)
            if name not in ("libprofile.so", "libconcord_tsnet.so"):
                continue
            meta = output("go", "version", "-m", library).splitlines()
            if any("mihomo" in line.lower() for line in meta[1:]):
                raise ValueError(f"{abi}/{name}: obsolete Go dependency")
            linked.update(go_notices(meta))
            profile = name == "libprofile.so"
            module = "app.yoshisumi/kakushi/profile" if profile else "concord/tsnet"
            version = "go1.26.12" if profile else "go1.27.3"
            paths = [parts[1:] for line in meta if (parts := line.split())[:1] == ["path"]]
            if meta[0].split()[-1] != version or paths != [[module]]:
                raise ValueError(f"{abi}/{name}: expected {module} built with {version}")
            expected = ["GOOS=android", f"GOARCH={arch}", "-buildmode=c-shared"]
            for setting in expected:
                if not any(line.endswith("\t" + setting) for line in meta):
                    raise ValueError(f"{abi}/{name}: expected {setting}")
        subprocess.run([sys.executable, root / "concord-build/verify.py", folder, "--with-profile"], check=True,
                       env={**os.environ, "ANDROID_NDK_HOME": str(ndk)})
        print(f"{abi}: JNI, Go targets and API 24 ELF checks OK")
    if linked != go_titles:
        raise ValueError(f"Go notices differ from linked dependencies: {sorted(linked ^ go_titles)}")
    print(f"Bundled licenses, Concord notices and {len(rows)} dependency entries OK")
print(f"{apk.name}: {apk.stat().st_size / 2**20:.2f} MiB")
