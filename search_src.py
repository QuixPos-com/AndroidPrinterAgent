import os

root_dir = r"c:\src"
keywords = [b"GetStorageInfo", b"GermanyFiscalElement", b"local_TSE", b"type_storage"]

found = []
for dirpath, dirnames, filenames in os.walk(root_dir):
    # skip .git, node_modules, build, bin, obj
    dirnames[:] = [d for d in dirnames if d not in [".git", "node_modules", "build", "bin", "obj", ".gradle", "CMakeFiles"]]
    for f in filenames:
        ext = os.path.splitext(f)[1].lower()
        if ext in [".js", ".ts", ".tsx", ".java", ".kt", ".cs", ".c", ".cpp", ".h", ".py", ".json", ".xml"]:
            filepath = os.path.join(dirpath, f)
            try:
                with open(filepath, "rb") as fp:
                    content = fp.read()
                    for kw in keywords:
                        if kw in content:
                            print(f"FOUND {kw.decode()} in {filepath}")
                            found.append((kw, filepath))
            except Exception:
                pass

print(f"Search complete. Found {len(found)} matches.")

