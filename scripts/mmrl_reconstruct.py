#!/usr/bin/env python3
"""Author and verify a hybrid fork patch stack in an isolated Git index.

The patches/ directory is control metadata. All other paths are either the
pristine upstream, an ordered modification to upstream, or retained new source.
The complete checked-out tree is additionally verified by importing controls.
"""
import argparse
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tarfile
import tempfile

LOCK = "patches/upstream.lock.json"
OID = re.compile(r"[0-9a-f]{40}\Z")
MODES = {"100644", "100755"}
GROUPS = ("01-identity-build", "02-hosted-controls", "03-source-integration")

class Invalid(ValueError):
    pass

def require(condition, message):
    if not condition:
        raise Invalid(message)

def git(root, *args, data=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(GIT_NO_REPLACE_OBJECTS="1", GIT_CONFIG_NOSYSTEM="1",
               GIT_CONFIG_GLOBAL=os.devnull, LC_ALL="C")
    p = subprocess.run(["git", "-C", str(root), *args], input=data,
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
    require(p.returncode == 0, "git " + args[0] + ": " + p.stderr.decode(errors="replace").strip())
    return p.stdout

def sha(data):
    return hashlib.sha256(data).hexdigest()

def text(root, *args):
    return git(root, *args).decode().strip()

def safe_path(path):
    parts = PurePosixPath(path).parts
    require(parts and not path.startswith("/") and not any(x in ("", ".", "..", ".git") for x in path.split("/"))
            and "\\" not in path and all(ord(x) >= 32 for x in path), "unsafe path: " + repr(path))
    return path

def rows(root, tree):
    require(bool(OID.fullmatch(tree)), "invalid Git object identity")
    out = {}
    for row in git(root, "ls-tree", "-rz", tree).split(b"\0"):
        if not row:
            continue
        meta, path = row.split(b"\t", 1)
        mode, kind, oid = meta.decode().split()
        name = safe_path(path.decode("utf-8"))
        require(kind == "blob" and mode in MODES and name not in out, "unsupported entry: " + name)
        out[name] = (mode, oid)
    return out

def unique(pairs):
    out = {}
    for k, v in pairs:
        require(k not in out, "duplicate JSON key: " + k)
        out[k] = v
    return out

def object_json(raw):
    return json.loads(raw, object_pairs_hook=unique)

def blob(root, oid):
    require(bool(OID.fullmatch(oid)), "invalid blob identity")
    return git(root, "cat-file", "blob", oid)

def row_blob(root, entries, name):
    require(name in entries, "missing path: " + name)
    return blob(root, entries[name][1])

def import_rows(root, entries):
    payload = b"".join(f"{m} {o}\t{safe_path(p)}\0".encode() for p,(m,o) in sorted(entries.items()))
    if payload:
        git(root, "update-index", "-z", "--index-info", data=payload)

@contextlib.contextmanager
def scratch(root):
    with tempfile.TemporaryDirectory(prefix="mmrl-reconstruct-") as tmp:
        repo = Path(tmp)
        git(repo, "init", "--bare", "--object-format=sha1", "-q")
        objects = Path(text(root, "rev-parse", "--path-format=absolute", "--git-common-dir")) / "objects"
        require(objects.is_dir(), "object store not found")
        (repo/"objects/info/alternates").write_text(str(objects)+"\n")
        yield repo

def select_tree(root, index):
    require(text(root,"rev-parse","--show-object-format")=="sha1", "unsupported Git object format")
    require(text(root,"rev-parse","--is-shallow-repository")=="false", "shallow history refused")
    require(not git(root,"replace","-l").strip(), "replacement history refused")
    common=Path(text(root,"rev-parse","--path-format=absolute","--git-common-dir"))
    require(not (common/"info/grafts").exists(), "grafted history refused")
    require(not git(root,"ls-files","-u"), "unmerged index")
    git(root,"diff","--quiet","--ignore-submodules=none")
    require(not git(root,"ls-files","--others","--exclude-standard","-z"), "untracked source present; stage reviewed source first")
    if index:
        return text(root,"write-tree")
    git(root,"diff","--cached","--quiet")
    return text(root,"rev-parse","HEAD^{tree}")

def product(entries):
    return {p:r for p,r in entries.items() if not p.startswith("patches/")}

def group(path):
    if path.startswith(".github/"):
        return GROUPS[1]
    if path in {"app/build.gradle.kts","settings.gradle.kts","gradle/libs.versions.toml",
                "app/src/main/AndroidManifest.xml",
                "app/src/main/kotlin/com/dergoogler/mmrl/app/Const.kt"}:
        return GROUPS[0]
    return GROUPS[2]

def authority(root, entries):
    identities=object_json(row_blob(root,entries,"docs/reconstruction/source-identities.json"))
    u=identities["upstream"]
    require(bool(OID.fullmatch(u["commit"])) and bool(OID.fullmatch(u["tree"])), "invalid upstream identity")
    require(text(root,"rev-parse",u["commit"]+"^{tree}")==u["tree"], "upstream tree differs")
    git(root,"merge-base","--is-ancestor",u["commit"],"HEAD")
    return u

def record(root, entries):
    return [{"path":p,"mode":mode,"oid":oid,"sha256":sha(blob(root,oid))}
            for p,(mode,oid) in sorted(entries.items())]

def generate(root, tree):
    entries=rows(root,tree)
    u=authority(root, entries)
    original=rows(root,u["tree"])
    target=product(entries)
    require(not any(p.startswith("patches/") for p in original), "upstream owns control directory")
    changed=[p for p in original if original[p]!=target.get(p)]
    additions={p:v for p,v in target.items() if p not in original}
    with scratch(root) as tmp:
        git(tmp,"read-tree",u["tree"])
        previous=None
        roster=[]
        control={}
        for key in GROUPS:
            paths=sorted(p for p in changed if group(p)==key)
            if not paths:
                continue
            before=text(tmp,"write-tree")
            patch=git(root,"diff","--binary","--full-index","--no-renames","--no-ext-diff","--no-textconv",u["tree"],tree,"--",*paths)
            require(bool(patch),"empty patch")
            git(tmp,"apply","--cached","--check","--binary","-",data=patch)
            git(tmp,"apply","--cached","--binary","-",data=patch)
            after=text(tmp,"write-tree")
            b,a=rows(tmp,before),rows(tmp,after)
            require({p for p in b.keys()|a.keys() if b.get(p)!=a.get(p)}==set(paths), "patch path mismatch")
            filename="patches/"+key+".patch"
            roster.append({"id":key,"file":filename,"requires":[previous] if previous else [],
                           "paths":paths,"sha256":sha(patch),"bytes":len(patch),
                           "pre_tree":before,"post_tree":after})
            control[filename]=patch
            previous=key
        patch_tree=text(tmp,"write-tree")
        import_rows(tmp,additions)
        projection=text(tmp,"write-tree")
        require(rows(tmp,projection)==target,"generated projection differs")
        git(tmp,"diff","--check",u["tree"],projection)
    lock={"schema":1,"upstream":u,"patches":roster,"patch_only_tree":patch_tree,
          "retained":record(root,additions),"projection_tree":projection}
    control[LOCK]=(json.dumps(lock,indent=2,sort_keys=True)+"\n").encode()
    return control

def verify(root, tree, reverse=False, export=None):
    entries=rows(root,tree)
    u=authority(root,entries)
    original=rows(root,u["tree"])
    lock=object_json(row_blob(root,entries,LOCK))
    require(lock["schema"]==1 and lock["upstream"]==u,"wrong lock authority")
    target=product(entries)
    changed={p for p in original if original[p]!=target.get(p)}
    new={p:v for p,v in target.items() if p not in original}
    require(lock["retained"]==record(root,new),"retained source drift")
    require(not any(p.startswith("patches/") for p in original),"upstream control collision")
    with scratch(root) as tmp:
        git(tmp,"read-tree",u["tree"])
        prev=None
        seen=set()
        controls={LOCK}
        patches=[]
        order=[]
        for item in lock["patches"]:
            key=item["id"]
            require(key in GROUPS and key not in order and item["requires"]==([prev] if prev else []),"invalid patch order")
            require(not order or GROUPS.index(key)>GROUPS.index(order[-1]),"noncanonical patch order")
            filename="patches/"+key+".patch"
            require(item["file"]==filename and filename not in controls,"invalid patch path")
            paths=item["paths"]
            require(paths==sorted(set(paths)) and paths and all(group(p)==key for p in paths)
                    and not seen.intersection(paths) and set(paths)<=changed,"invalid patch ownership")
            require(entries[filename][0]=="100644","invalid patch mode")
            patch=row_blob(root,entries,filename)
            require(sha(patch)==item["sha256"] and len(patch)==item["bytes"],"patch checksum differs")
            before=text(tmp,"write-tree")
            require(before==item["pre_tree"],"wrong patch predecessor")
            before_rows=rows(tmp,before)
            git(tmp,"apply","--cached","--check","--binary","-",data=patch)
            git(tmp,"apply","--cached","--binary","-",data=patch)
            after=text(tmp,"write-tree")
            after_rows=rows(tmp,after)
            actual={p for p in before_rows.keys()|after_rows.keys() if before_rows.get(p)!=after_rows.get(p)}
            require(after==item["post_tree"] and actual==set(paths),"patch postimage or ownership differs")
            patches.append((item,patch))
            controls.add(filename);seen.update(paths);order.append(key);prev=key
        require(seen==changed,"incomplete upstream path coverage")
        require(controls==set(entries)-set(target),"extra or missing patch controls")
        require(text(tmp,"write-tree")==lock["patch_only_tree"],"patch-only tree differs")
        if reverse:
            for item,patch in reversed(patches):
                git(tmp,"apply","--cached","--reverse","--check","--binary","-",data=patch)
                git(tmp,"apply","--cached","--reverse","--binary","-",data=patch)
                require(text(tmp,"write-tree")==item["pre_tree"],"reverse predecessor differs")
            require(text(tmp,"write-tree")==u["tree"],"reverse did not restore upstream")
            for item,patch in patches:
                git(tmp,"apply","--cached","--binary","-",data=patch)
                require(text(tmp,"write-tree")==item["post_tree"],"replay differs")
        import_rows(tmp,new)
        projection=text(tmp,"write-tree")
        require(projection==lock["projection_tree"] and rows(tmp,projection)==target,"projection differs")
        git(tmp,"diff","--check",u["tree"],projection)
        import_rows(tmp,{p:entries[p] for p in controls})
        require(text(tmp,"write-tree")==tree,"full checkout tree differs")
        if export:
            export_tar(tmp,tree,export)
    return {"upstream_tree":u["tree"],"projection_tree":projection,"checkout_tree":tree,
            "patches":len(patches),"retained":len(new),"reverse_verified":reverse}

def export_tar(root,tree,destination):
    destination=Path(destination).absolute()
    require(not destination.exists(),"export destination exists")
    # Exclusive publication on ordinary POSIX filesystems; no partial final archive.
    require(destination.parent.is_dir(),"export parent absent")
    fd,temp=tempfile.mkstemp(prefix=".mmrl-export-",dir=destination.parent)
    try:
        with os.fdopen(fd,"wb") as sink:
            with tarfile.open(fileobj=sink,mode="w",format=tarfile.PAX_FORMAT) as archive:
                for p,(mode,oid) in sorted(rows(root,tree).items()):
                    data=blob(root,oid)
                    info=tarfile.TarInfo(p);info.size=len(data);info.mode=int(mode[-3:],8);info.mtime=0
                    archive.addfile(info,io.BytesIO(data))
            sink.flush();os.fsync(sink.fileno())
        os.link(temp,destination)
    finally:
        os.unlink(temp)

def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo",type=Path,default=Path.cwd())
    ap.add_argument("--index",action="store_true",help="verify staged work instead of the committed checkout")
    ap.add_argument("--refresh-lock",action="store_true",help="explicit authoring only: regenerate patch controls from staged source")
    ap.add_argument("--verify-reversal",action="store_true")
    ap.add_argument("--export",type=Path)
    args=ap.parse_args()
    try:
        root=Path(text(args.repo,"rev-parse","--show-toplevel"))
        tree=select_tree(root,args.index)
        if args.refresh_lock:
            require(args.index and not args.export,"refresh requires --index and no export")
            files=generate(root,tree)
            folder=root/"patches"
            require(not folder.is_symlink(),"symlink control directory")
            folder.mkdir(exist_ok=True)
            existing={str(p.relative_to(root)) for p in folder.iterdir()}
            require(existing<=set(files),"stale or unknown patch controls; inspect before replacing")
            for name,raw in files.items():
                path=root/name
                require(not path.is_symlink(),"symlink control file")
                with tempfile.NamedTemporaryFile(dir=folder,delete=False) as temp:
                    temp.write(raw);tmp=temp.name
                os.chmod(tmp,0o644);os.replace(tmp,path)
            print("Patch controls generated. Review and stage them before verification.")
        else:
            if args.export:
                require(not args.export.resolve().is_relative_to(root.resolve()),"export outside checkout")
            print(json.dumps(verify(root,tree,args.verify_reversal,args.export),sort_keys=True))
    except (Invalid,OSError,KeyError,TypeError,ValueError) as error:
        ap.exit(1,f"Refused: {error}\n")

if __name__=="__main__":
    main()
