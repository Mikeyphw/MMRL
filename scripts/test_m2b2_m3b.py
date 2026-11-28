"""Source integration guards; behavioral evidence comes from Kotlin/JNI and hosted Android tests."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/com/dergoogler/mmrl'

class ConsolidatedIntegration(unittest.TestCase):
    def test_queue_precedes_dispatch(self):
        service = (APP / 'service/DownloadService.kt').read_text()
        self.assertIn('val row = queue(context).admit', service)
        self.assertLess(service.index('request = reserve('), service.index('ContextCompat.startForegroundService('))
        self.assertIn('Semaphore(2)', service)
        self.assertIn('TransferRetryPolicy(maxAttempts = 3)', service)
        self.assertIn('activityHistoryRepository.beginDownload(previous.activity', service)
        self.assertIn('DownloadState.RECONCILIATION_REQUIRED', service)
        self.assertLess(service.index('row.copy(state = DownloadState.PUBLISHING'), service.index('ModuleDownloadPublisher.publish('))
        self.assertIn('ModuleDownloadPublisher.matchesPublished', service)

    def test_private_snapshot_and_resume(self):
        queue = (APP / 'download/DurableDownloadQueue.kt').read_text()
        self.assertIn('StandardCopyOption.ATOMIC_MOVE', queue)
        self.assertIn('raw.fd.sync()', queue)
        self.assertIn('channel.tryLock()', queue)
        self.assertIn('DownloadState.PUBLISHING -> row.copy(state = DownloadState.RECONCILIATION_REQUIRED)', queue)
        transfer = (APP / 'download/ResumableModuleTransfer.kt').read_text()
        for value in ('TransferResumePolicy.decide', 'If-Range', 'Range', 'ModuleZipTransfer.verifiedStage', 'out.fd.sync()', 'prior.origin'):
            self.assertIn(value, transfer)

    def test_catalog_actual_routes(self):
        client = (APP / 'github/GitHubCatalogClient.kt').read_text()
        for value in ('instanceFollowRedirects = false', 'RepositoryIdentity.bind', 'RepositoryMetadataLimits.readPage', 'ReleaseCandidate.of', 'ActionsCandidate.of', 'run_attempt', 'attempts/${identity.attempt}', 'old.revalidate', 'RepositoryCandidatePolicy.rank'):
            self.assertIn(value, client)
        screen = (APP / 'ui/screens/repositories/RepositoriesScreen.kt').read_text()
        self.assertIn('GitHubSourcesDialog', screen)
        dialog = (APP / 'ui/screens/repositories/GitHubSourcesDialog.kt').read_text()
        self.assertIn('DownloadService.startCandidate', dialog)
        self.assertIn('history.beginOperation(OperationKind.UPDATE_CHECK)', dialog)
        self.assertIn('GitHubCatalogClient(token).revalidate', dialog)
        self.assertNotIn('InstallActivity.start', dialog)
        service = (APP / 'service/DownloadService.kt').read_text()
        self.assertIn('RepositoryRedirectPolicy.attachToken', service)
        self.assertIn('RepositoryRedirectPolicy.allow', service)
        self.assertIn('GitHubRootArchive.materialize', service)
        self.assertIn('catalog.read().any', service)

    def test_hosted_and_queue_accessibility(self):
        self.assertIn('test_m2b2_m3b.py', (ROOT / '.github/workflows/next-devtool-native.yml').read_text())
        self.assertIn('DownloadQueueActivity', (ROOT / 'app/src/main/AndroidManifest.xml').read_text())
        self.assertIn('DownloadQueueActivity', (APP / 'ui/screens/activity/ActivityHistoryScreen.kt').read_text())
        self.assertTrue((ROOT / 'app/src/test/java/com/dergoogler/mmrl/download/DurableDownloadQueueTest.kt').is_file())
        self.assertTrue((ROOT / 'app/src/test/java/com/dergoogler/mmrl/github/GitHubCatalogTest.kt').is_file())
