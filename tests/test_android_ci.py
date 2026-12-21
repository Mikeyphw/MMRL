"""Contract checks for the hosted Android setup; no SDK installation on Termux."""
from pathlib import Path
import unittest

WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/mmrl-ci.yml"

def validate_sdk_order(text):
    setup = text.index("uses: android-actions/setup-android@v3")
    install = text.index("sdkmanager --install")
    build = text.index(":app:assembleOfficialDebug")
    if not setup < install < build:
        raise ValueError("Android SDK setup must precede installation and build")
    if "packages: platform-tools" not in text[setup:install]:
        raise ValueError("setup action must override obsolete default tools package")
    for package in ("platforms;android-36", "build-tools;36.0.0", "platform-tools",
                    "ndk;29.0.14206865", "cmake;3.22.1"):
        if package not in text[install:build]:
            raise ValueError("missing pinned SDK package: " + package)
    for task in (":app:assembleOfficialDebug", ":app:testOfficialDebugUnitTest",
                 ":app:assembleOfficialDebugAndroidTest"):
        if task not in text[build:]:
            raise ValueError("Android build/test gate missing: " + task)

class AndroidCI(unittest.TestCase):
    def test_actual_workflow_provisions_sdk_before_build(self):
        validate_sdk_order(WORKFLOW.read_text())

    def test_removed_setup_is_rejected(self):
        with self.assertRaises(ValueError):
            validate_sdk_order(WORKFLOW.read_text().replace("uses: android-actions/setup-android@v3", "uses: absent"))

    def test_obsolete_default_setup_packages_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "obsolete default tools"):
            validate_sdk_order(WORKFLOW.read_text().replace("packages: platform-tools", "packages: tools platform-tools"))

    def test_missing_sdk_package_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "missing pinned SDK package"):
            validate_sdk_order(WORKFLOW.read_text().replace("'ndk;29.0.14206865'", ""))

    def test_missing_jvm_gate_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "build/test gate missing"):
            validate_sdk_order(WORKFLOW.read_text().replace(":app:testOfficialDebugUnitTest", ""))
