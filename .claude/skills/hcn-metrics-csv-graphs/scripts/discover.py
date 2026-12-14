#!/usr/bin/env python3
"""Find consensus node metric CSVs under a folder tree and map them to node ids.

Files are recognised by content (first line starts with 'filename:'), not by name.
Looks inside .gz, .zip, .tar.gz/.tgz/.tar. The node id comes from the memberID column,
falling back to the last number in the file name.

Usage: discover.py ROOT [--out OUT_DIR]      (OUT_DIR defaults to ROOT/metrics-graphs)
Writes OUT_DIR/nodes.json and prints a node -> file table.
hedera-node/tools/graph-node-metrics.py imports find, issues, label and write_nodes.
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import statscsv as sc  # noqa: E402


def candidates(root, out_dir):
    out_abs = os.path.abspath(out_dir)
    for dirpath, dirnames, filenames in os.walk(root):
        here = os.path.abspath(dirpath)
        if here == out_abs or here.startswith(out_abs + os.sep):
            dirnames[:] = []
            continue
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        for fn in sorted(filenames):
            p = os.path.join(dirpath, fn)
            low = fn.lower()
            if low.endswith(".csv") or low.endswith(".csv.gz"):
                yield p
            elif sc.is_archive(p):
                for m in sc.archive_members(p):
                    yield p + sc.ARCHIVE_SEP + m


def find(root, out):
    """nodes.json entries for every metric CSV under root, ordered by node id (files with no id last).

    Files with no node id are marked ignored, and so is every file of a node after its first."""
    found = []
    for src in candidates(root, out):
        if not sc.looks_like_stats(src):
            continue
        member = sc.read_member_id(src)
        guess = sc.guess_node_from_name(src)
        node = member if member is not None else guess
        found.append({"source": src, "node": node, "member_id": member, "name_guess": guess})
    found.sort(key=lambda e: (e["node"] is None, e["node"] or 0))
    duplicates, no_id, _ = issues(found)
    for e in no_id:
        e["ignored"] = True
    for es in duplicates.values():
        for e in es[1:]:
            e["ignored"] = True  # keep the first; the user decides which one to use
    return found


def issues(entries):
    """(duplicates, no_id, mismatched) among entries from find().

    duplicates  {node: [entries]} for nodes with more than one file; usually the folder holds several runs
    no_id       entries with no memberID and no number in the file name
    mismatched  entries whose memberID differs from the number in the file name (memberID is used)"""
    by_node = {}
    for e in entries:
        by_node.setdefault(e["node"], []).append(e)
    duplicates = {n: es for n, es in by_node.items() if n is not None and len(es) > 1}
    mismatched = [e for e in entries if e["member_id"] is not None and e["name_guess"] is not None
                  and e["member_id"] != e["name_guess"]]
    return duplicates, by_node.get(None, []), mismatched


def label(source, root):
    """A source path relative to root, with archive members shown as paths inside the archive."""
    return os.path.relpath(source.replace(sc.ARCHIVE_SEP, os.sep), root)


def write_nodes(root, out, entries):
    """Write OUT/nodes.json, which the other scripts read."""
    os.makedirs(out, exist_ok=True)
    doc = {"root": root, "out": out, "nodes": entries}
    with open(os.path.join(out, "nodes.json"), "w") as f:
        json.dump(doc, f, indent=1)
    return doc


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("root")
    ap.add_argument("--out")
    args = ap.parse_args()
    root = os.path.abspath(os.path.expanduser(args.root))
    out = os.path.abspath(os.path.expanduser(args.out or os.path.join(root, "metrics-graphs")))

    found = find(root, out)
    if not found:
        print("No metric CSVs found under %s" % root)
        sys.exit(1)

    duplicates, no_id, mismatched = issues(found)
    problems = []
    if no_id:
        problems.append("no node id (ignored until one is set in nodes.json): "
                        + ", ".join(label(e["source"], root) for e in no_id))
    for node, es in sorted(duplicates.items()):
        problems.append("node %s has %d files: %s" % (node, len(es), ", ".join(label(e["source"], root) for e in es)))
    if duplicates:
        problems.append("several nodes having more than one file usually means the folder holds several runs; "
                        "if so, re-run discover.py on the folder of one run" if len(duplicates) > 1 else
                        "if these are files of different runs, re-run discover.py on the folder of one run")
    for e in mismatched:
        problems.append("memberID %s differs from file name number %s (memberID is used): %s"
                        % (e["member_id"], e["name_guess"], label(e["source"], root)))

    doc = write_nodes(root, out, found)

    print("root: %s\nout:  %s\n" % (root, out))
    print("%-5s %-8s %s" % ("node", "id-from", "file"))
    for e in doc["nodes"]:
        how = "memberID" if e["member_id"] is not None else ("filename" if e["node"] is not None else "-")
        flag = ""
        if e.get("ignored"):
            flag = "  (ignored - no node id)" if e["node"] is None else "  (ignored - duplicate)"
        print("%-5s %-8s %s%s" % (e["node"], how, label(e["source"], root), flag))
    if problems:
        print("\nCHECK WITH USER:")
        for p in problems:
            print("  - " + p)
        print("Edit 'ignored' (and 'node' where missing) in nodes.json to choose which file is used for a node.")


if __name__ == "__main__":
    main()
