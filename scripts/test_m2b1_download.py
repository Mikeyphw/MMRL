"""Integration contracts supplement JVM/JNI and Android instrumented tests."""
import pathlib
import subprocess
import unittest
ROOT = pathlib.Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/com/dergoogler/mmrl'

class DownloadIntegration(unittest.TestCase):
    def test_native_staged_gitlink(self):
        observed = subprocess.check_output(["git", "-C", str(ROOT), "ls-files", "--stage", "--", "third_party/mmrl-shared"], text=True).strip()
        self.assertEqual(observed, "160000 610ea806b53f9236b7368afd1263193acc6a2c20 0\tthird_party/mmrl-shared")
        self.assertIn("url = https://github.com/Mikeyphw/MMRL-Shared.git", (ROOT / ".gitmodules").read_text())

    def test_verified_service_and_activity(self):
        s = (APP / 'service/DownloadService.kt').read_text()
        for value in ('Semaphore(2)', 'MAX_REQUESTS = 64', 'transfer.receive(',
                      'ModuleDownloadPublisher.publish(', 'control.attach(call::cancel)',
                      'activityHistoryRepository.cancelled(id)', 'activityHistoryRepository.needsReconciliation(id)',
                      'listener.onSuccess(requireNotNull(completed))', 'ContextCompat.startForegroundService('):
            self.assertIn(value, s)
        self.assertNotIn('FileOutputStream(', s)
        self.assertIn('if (task.control.cancel()) task.job?.cancel()', s)
        self.assertLess(s.index('activityHistoryRepository.success(id)'), s.index('listener.onSuccess(requireNotNull(completed))'))

    def test_all_callers_use_verified_file(self):
        for name in ('ModuleViewModel', 'ModulesViewModel', 'BulkInstallViewModel'):
            with self.subTest(name=name):
                source = (APP / 'viewmodel' / (name + '.kt')).read_text()
                self.assertIn('override fun onSuccess(file: File)', source)
                self.assertNotIn('override fun onSuccess()', source)

    def test_publisher_and_native_link(self):
        s = (APP / 'download/ModuleDownloadPublisher.kt').read_text()
        self.assertIn('MediaStore.MediaColumns.IS_PENDING, 1', s)
        self.assertIn('MediaStore.MediaColumns.IS_PENDING, 0', s)
        self.assertIn('stage.verify(resolver.openInputStream(uri)', s)
        self.assertIn('AtomicFilePublication::publish', s)
        self.assertIn('resolver.delete(uri, null, null)', s)
        cmake = (ROOT / 'platform/src/main/jni/CMakeLists.txt').read_text()
        self.assertIn('atomic-publication.cpp', cmake)
        self.assertIn('mmrl-atomic-publication', cmake)
        self.assertIn('AtomicFilePublication', (ROOT / 'platform/consumer-rules.pro').read_text())

    def test_network_fails_closed(self):
        s = (ROOT / 'compat/src/main/kotlin/com/dergoogler/mmrl/compat/NetworkCompat.kt').read_text()
        for v in ('moduleDownloadCall', '.followSslRedirects(false)', '.retryOnConnectionFailure(false)', '.cache(null)', 'Accept-Encoding', 'identity'):
            self.assertIn(v,s)
        self.assertIn('status != 200', (APP / 'download/ResumableModuleTransfer.kt').read_text())
        self.assertIn('TransferResumePolicy.decide', (APP / 'download/ResumableModuleTransfer.kt').read_text())

    def test_hosted_gate_and_device_test_preserved(self):
        self.assertIn('scripts/test_m2b1_download.py', (ROOT / '.github/workflows/next-devtool-native.yml').read_text())
        self.assertTrue((ROOT / 'app/src/androidTest/java/com/dergoogler/mmrl/download/ModulePublicationInstrumentedTest.kt').is_file())
        self.assertTrue((ROOT / 'app/src/test/java/com/dergoogler/mmrl/download/ModuleZipTransferTest.kt').is_file())
