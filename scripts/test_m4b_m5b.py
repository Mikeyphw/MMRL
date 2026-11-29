"""Source integration guards. Executable Kotlin fixtures and hosted Android tests are separate gates."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/com/dergoogler/mmrl'

class ReviewBatchIntegration(unittest.TestCase):
    def test_sole_privileged_route(self):
        sources = [p for p in APP.rglob('*.kt') if 'getInstallCommand(' in p.read_text()]
        self.assertEqual(sources, [APP / 'viewmodel/InstallViewModel.kt'])
        vm = sources[0].read_text()
        for a,b in [('review.verifyUnchanged()', 'getModuleInfo(path)'), ('it.beginInstall(', 'installApplying('), ('installApplying(', 'review.consume(approval)'), ('review.consume(approval)', 'emu.newSuperUserPty(')]:
            self.assertLess(vm.index(a),vm.index(b))
        self.assertNotIn('rm -rf',vm)
        self.assertNotIn('deleteBySu',vm)
        self.assertIn('needsReconciliation(pending.activity)',vm)

    def test_mandatory_approval_all_routes(self):
        ui = (APP / 'ui/activity/terminal/install/InstallActivity.kt').read_text()
        self.assertIn('viewModel.prepareReview(uris[index], binding)',ui)
        self.assertIn('acknowledged == review.requiredAcknowledgements',ui)
        self.assertIn('viewModel.installReviewed(current, approval)',ui)
        self.assertIn('if (savedInstanceState != null)',ui)
        self.assertNotIn('getBooleanExtra("confirm"',ui)
        self.assertIn('terminalJob?.cancel()',ui)
        self.assertNotIn('confirm = false',ui)
        self.assertIn('TransferControl { job.ensureActive() }',(APP/'viewmodel/InstallViewModel.kt').read_text())

    def test_verified_durable_batch(self):
        vm=(APP/'viewmodel/BulkInstallViewModel.kt').read_text()
        for text in ('history.beginOperation(OperationKind.BATCH)', 'it.request(batch.id, row.id, url)', 'it.admitted(batch.id, row.id, requested.attemptId, id)', 'BatchJournal.sync(context)', 'ModuleDownloadPublisher.matchesPublished', 'InstallActivity.startBatch', 'history.acknowledgeInstallOutcome', 'history.closeBatch'):
            self.assertIn(text,vm)
        self.assertLess(vm.index('it.request(batch.id, row.id, url)'),vm.index('DownloadService.start(activity, task, listener)'))
        service=(APP/'service/DownloadService.kt').read_text()
        self.assertLess(service.index('listener.onAdmitted(request)'),service.index('ContextCompat.startForegroundService('))
        self.assertIn('BatchJournal.retainTransfer(context, id)',service)
        for path in ('ui/screens/moduleView/NewViewScreen.kt','ui/screens/repositories/RepositoriesScreen.kt'):
            screen=(APP/path).read_text();self.assertIn('createBatch(',screen);self.assertNotIn('downloadMultiple(',screen)

    def test_private_review_and_batch_recovery(self):
        review=(APP/'review/ModuleInstallReview.kt').read_text()
        for text in ('ModuleZipTransfer.stage','checkExtra','verifyCentralAttributes','Sha256Digest.calculateBounded','requiredAcknowledgements','approval === issued','verifyUnchanged','MAX_SCRIPT_BYTES','MAX_AGE_MILLIS'):
            self.assertIn(text,review)
        journal=(APP/'review/DurableInstallBatch.kt').read_text()
        for text in ('raw.fd.sync()','StandardCopyOption.ATOMIC_MOVE','channel.tryLock()','BatchItemState.INSTALLING -> item.copy(state = BatchItemState.INSTALL_UNKNOWN)','old.attemptId == attempt','old.digest == digest','old.installActivity == activity','findSelection'):
            self.assertIn(text,journal)
        self.assertNotIn('out.writeUTF(source)',journal)

    def test_ui_and_hosted_gate(self):
        manifest=(ROOT/'app/src/main/AndroidManifest.xml').read_text()
        self.assertIn('BatchInstallActivity',manifest)
        self.assertIn('BatchInstallActivity',(APP/'ui/screens/activity/ActivityHistoryScreen.kt').read_text())
        ui=(APP/'ui/activity/BatchInstallActivity.kt').read_text()
        for text in ('Request cancellation','Retry exact source','Review ZIP','Acknowledge outcome','Close batch; retain files and history'):
            self.assertIn(text,ui)
        self.assertIn('test_m4b_m5b.py',(ROOT/'.github/workflows/next-devtool-native.yml').read_text())
        self.assertTrue((ROOT/'app/src/test/java/com/dergoogler/mmrl/review/InstallReviewBatchTest.kt').is_file())
