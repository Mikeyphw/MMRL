import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ENGINE=Path(__file__).resolve().parents[1]/"scripts/mmrl_reconstruct.py"
spec=importlib.util.spec_from_file_location("reconstruct", ENGINE)
m=importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

class Reconstruction(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)/"repo"
        self.root.mkdir()
        self.git("init","-q")
        self.put("app/build.gradle.kts","base\n")
        self.put("delete.txt","removed\n")
        self.put("binary.bin",b"\x00\xff\x01")
        self.put("plain.txt","unchanged\n")
        self.git("add",".")
        self.git("commit","-qm","base")
        self.base=self.git("rev-parse","HEAD").strip()
        self.base_tree=self.git("rev-parse","HEAD^{tree}").strip()
        self.put("docs/reconstruction/source-identities.json",json.dumps({"upstream":{
            "commit":self.base,"tree":self.base_tree,"repository":"upstream/project","ref":"master"}}))
        self.put("app/build.gradle.kts","fork\n")
        (self.root/"delete.txt").unlink()
        self.put("binary.bin",b"\x00\x01\x02")
        self.put("feature.py","print('fork')\n")
        self.git("add","-A")
        controls=m.generate(self.root,self.tree())
        for p,raw in controls.items(): self.put(p,raw)
        self.git("add","-A")
    def git(self,*args):
        return subprocess.check_output(["git","-C",str(self.root),"-c","user.name=Fixture",
            "-c","user.email=fixture@example.invalid",*args],text=True)
    def put(self,path,data):
        target=self.root/path
        target.parent.mkdir(parents=True,exist_ok=True)
        target.write_bytes(data if isinstance(data,bytes) else data.encode())
    def tree(self):
        return self.git("write-tree").strip()
    def verify(self):
        return m.verify(self.root,self.tree(),True)
    def test_reconstruction_reverse_and_no_mutation(self):
        old=self.tree(); head=self.git("rev-parse","HEAD")
        result=self.verify()
        self.assertEqual(result["checkout_tree"],old)
        self.assertTrue(result["reverse_verified"])
        self.assertEqual(self.tree(),old)
        self.assertEqual(self.git("rev-parse","HEAD"),head)
    def test_tampered_patch(self):
        f=next((self.root/"patches").glob("*.patch"))
        f.write_bytes(f.read_bytes()+b"\n")
        self.git("add","-A")
        with self.assertRaisesRegex(m.Invalid,"checksum"): self.verify()
    def test_retained_source_drift(self):
        self.put("feature.py","changed\n"); self.git("add","-A")
        with self.assertRaisesRegex(m.Invalid,"retained"): self.verify()
    def test_uncovered_upstream_change(self):
        self.put("plain.txt","changed\n");self.git("add","-A")
        with self.assertRaisesRegex(m.Invalid,"coverage"): self.verify()
    def test_extra_control_refused(self):
        self.put("patches/extra.patch","stray");self.git("add","-A")
        with self.assertRaisesRegex(m.Invalid,"controls"): self.verify()
    def test_reordered_patch_refused(self):
        path=self.root/m.LOCK
        lock=json.loads(path.read_text())
        lock["patches"].reverse()
        self.put(m.LOCK,json.dumps(lock));self.git("add","-A")
        with self.assertRaisesRegex(m.Invalid,"order"):self.verify()
    def test_lock_is_deterministic(self):
        controls=m.generate(self.root,self.tree())
        for path,raw in controls.items():self.assertEqual(raw,(self.root/path).read_bytes())
    @unittest.skipIf("com.termux" in os.environ.get("PREFIX","") or "TERMUX_VERSION" in os.environ,
                     "hardlink-based export publication is hosted-only on Termux")
    def test_deterministic_export_exclusive(self):
        a=Path(self.tmp.name)/"a.tar";b=Path(self.tmp.name)/"b.tar"
        m.verify(self.root,self.tree(),export=a)
        m.verify(self.root,self.tree(),export=b)
        self.assertEqual(hashlib.sha256(a.read_bytes()).digest(),hashlib.sha256(b.read_bytes()).digest())
        with self.assertRaisesRegex(m.Invalid,"exists"):m.verify(self.root,self.tree(),export=a)
    def test_unstaged_changes_refused(self):
        self.put("feature.py","unstaged\n")
        with self.assertRaises(m.Invalid):m.select_tree(self.root,True)
    def test_untracked_refused(self):
        self.put("untracked.txt","unexpected")
        with self.assertRaisesRegex(m.Invalid,"untracked"):m.select_tree(self.root,True)

if __name__=="__main__":unittest.main()
