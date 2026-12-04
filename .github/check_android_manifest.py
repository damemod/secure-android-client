"""Enforce the app's component and permission contract after manifest merging."""

import sys
from xml.etree import ElementTree

ANDROID = "{http://schemas.android.com/apk/res/android}"
manifest = ElementTree.parse(sys.argv[1]).getroot()
package = manifest.attrib["package"]
signature_permission = f"{package}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
declared_permissions = {
    node.get(ANDROID + "name"): node.get(ANDROID + "protectionLevel")
    for node in manifest.findall("permission")
}
permissions = {
    node.get(ANDROID + "name")
    for node in manifest
    if node.tag.startswith("uses-permission")
}
allowed_permissions = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    signature_permission,
}

if not permissions <= allowed_permissions:
    sys.exit(f"Unexpected permissions: {sorted(permissions - allowed_permissions)}")
if signature_permission in permissions and declared_permissions.get(signature_permission) != "signature":
    sys.exit("AndroidX receiver guard must use signature protection")

app = manifest.find("application")
if app is None or app.get(ANDROID + "allowBackup") != "false":
    sys.exit("Backups must be disabled")
if app.get(ANDROID + "networkSecurityConfig") != "@xml/network_security_config":
    sys.exit("Network security configuration is missing")

allowed = {
    ("activity", f"{package}.MainActivity"): None,
    ("receiver", "androidx.profileinstaller.ProfileInstallReceiver"): "android.permission.DUMP",
}
for component in app:
    if component.tag not in {"activity", "activity-alias", "service", "provider", "receiver"}:
        continue
    name = component.get(ANDROID + "name")
    if name and name.startswith("."):
        name = package + name
    exported = component.get(ANDROID + "exported")
    if exported == "false":
        continue
    key = (component.tag, name)
    if exported != "true" or key not in allowed or component.get(ANDROID + "permission") != allowed[key]:
        sys.exit(f"Unexpected exported component: {key}")
print("Merged manifest security invariants passed")
