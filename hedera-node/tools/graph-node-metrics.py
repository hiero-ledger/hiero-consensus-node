#!/usr/bin/env python3
"""Graph the metric CSV files that consensus nodes write during a run as interactive HTML reports.

This is a plain command-line wrapper around the scripts of the hcn-metrics-csv-graphs Claude skill
(.claude/skills/hcn-metrics-csv-graphs/scripts). It produces the same reports, with no AI involved.
"""

import argparse
import difflib
import json
import os
import re
import subprocess
import sys

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SKILL_SCRIPTS = os.path.join(REPO_ROOT, ".claude", "skills", "hcn-metrics-csv-graphs", "scripts")
VENV_DIR = os.path.expanduser("~/.cache/hcn-metrics-graphs/venv")
VENV_PYTHON = os.path.join(VENV_DIR, "bin", "python")
MAX_NAME_GROUPS = 3  # above this many groups, the automatic file name says "<n>groups" instead of listing them

DESCRIPTION = """\
Turn the per-node metric CSV files of a consensus node run (MainNetStats<N>.csv and similar)
into interactive, self-contained HTML reports: one chart per metric, one line per node,
zoom linked across charts. The reports work offline and can be shared as single files.

RUN_DIR is searched recursively, including .gz, .zip and .tar.gz archives. Metric CSVs are
recognized by their content, not their name, and each file's node id comes from its memberID.
RUN_DIR should contain the files of a single run: one file per node."""

EPILOG = """\
time window:
  Times are in UTC, as 'YYYY-MM-DD HH:MM[:SS]' or just 'HH:MM[:SS]' (the date of the run start).
  Give --start, --end, both or neither (neither = the whole run). An --end earlier than a
  time-only --start is taken to be on the next day.

metric groups:
  --groups and --exclude-groups take comma-separated names. Run --list-groups to see them all:
    category      e.g. platform, merkle_db. Covers every metric in that category.
    topic         e.g. gossip-sync, consensus-latency. Defined in
                  .claude/skills/hcn-metrics-csv-graphs/references/topics.md.
                  Use category/topic (e.g. platform/other) if a topic name is in several categories.
    other         metrics that are in no topic yet (new metrics land here).
    named group   defined in .claude/skills/hcn-metrics-csv-graphs/references/metric-groups.md.
  A few key metrics (trans_per_sec, secC2RC, secTransH, PlatformStatus) are always charted first.
  Metrics that are constant in the window are listed at the end of the report, not charted.

output:
  Reports go to --out as <name>-<window>.html, where <window> is "whole-run" or e.g. "1400-1530".
  The folder also holds a parsed copy of the CSVs (.cache, about 1.4x their size) so that
  later runs are fast. Delete it when you are done.

examples:
  # everything: all nodes, all metrics, whole run
  %(prog)s ~/runs/sdpt-1130

  # what is in the run?
  %(prog)s ~/runs/sdpt-1130 --list-nodes
  %(prog)s ~/runs/sdpt-1130 --list-groups

  # two topics for nodes 0 and 1, between 14:00 and 15:30 UTC
  %(prog)s ~/runs/sdpt-1130 --nodes 0,1 --groups gossip-sync,consensus-latency --start 14:00 --end 15:30

  # all platform metrics except the scheduler queues, under a name of your choice
  %(prog)s ~/runs/sdpt-1130 --groups platform --exclude-groups scheduler-queues --name platform-only

exit codes:
  0 success, 1 error (including a window outside the run), 2 wrong usage,
  3 a report would be larger than --max-mb (nothing written)"""


# ---------------------------------------------------------------- setup

def check_python():
    """The skill's scripts need numpy (>= 1.20). Explain how to get it instead of showing an ImportError."""
    try:
        import numpy  # noqa: F401
        return
    except ImportError:
        pass
    hint = ""
    if os.path.exists(VENV_PYTHON) and os.path.realpath(sys.prefix) != os.path.realpath(VENV_DIR):
        hint = ("\nA virtual environment for these scripts already exists; run this script with it:\n"
                "  %s %s ...\n" % (VENV_PYTHON, sys.argv[0]))
    sys.exit("error: this script needs the Python package numpy (1.20 or later), which %s cannot import.\n%s\n"
             "Install it in one of these ways:\n"
             "  - a private virtual environment (then run this script with its python):\n"
             "      python3 -m venv ~/.cache/hcn-metrics-graphs/venv\n"
             "      ~/.cache/hcn-metrics-graphs/venv/bin/pip install numpy\n"
             "      ~/.cache/hcn-metrics-graphs/venv/bin/python %s ...\n"
             "  - for your user:  python3 -m pip install --user numpy"
             % (sys.executable, hint, sys.argv[0]))


def import_skill_modules():
    if not os.path.isdir(SKILL_SCRIPTS):
        sys.exit("error: the graphing scripts were not found at %s.\n"
                 "This script must stay in hedera-node/tools of the repository checkout." % SKILL_SCRIPTS)
    sys.path.insert(0, SKILL_SCRIPTS)
    import catalog
    return catalog


def run_script(name, *args, capture=False):
    """Run one of the skill's scripts with this Python. Returns (exit code, captured stdout)."""
    cmd = [sys.executable, os.path.join(SKILL_SCRIPTS, name)] + list(args)
    if capture:
        p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, universal_newlines=True)
        return p.returncode, p.stdout
    return subprocess.run(cmd).returncode, ""


# ---------------------------------------------------------------- nodes

def discover(run_dir, out):
    """Find the node files. Stops with an explanation if the folder doesn't hold exactly one file per node."""
    code, output = run_script("discover.py", run_dir, "--out", out, capture=True)
    nodes_json = os.path.join(out, "nodes.json")
    if code != 0 or not os.path.exists(nodes_json):
        if "No metric CSVs found" in output:
            sys.exit("error: no metric CSV files found under %s\n"
                     "Point RUN_DIR at the folder that holds the run's MainNetStats<N>.csv files "
                     "(or archives of them)." % run_dir)
        sys.exit("error: searching %s for metric CSV files failed:\n%s" % (run_dir, output))
    with open(nodes_json) as f:
        doc = json.load(f)

    def rel(e):
        return os.path.relpath(e["source"].replace("::", os.sep), run_dir)

    by_node = {}
    for e in doc["nodes"]:
        by_node.setdefault(e["node"], []).append(e)
    dups = {n: es for n, es in by_node.items() if n is not None and len(es) > 1}
    if dups:
        lines = []
        for n in sorted(dups):
            lines.append("  node %s has %d files:" % (n, len(dups[n])))
            lines += ["    %s" % rel(e) for e in dups[n]]
        sys.exit("error: RUN_DIR holds more than one metric file for some nodes, so it probably contains "
                 "several runs:\n%s\nPoint RUN_DIR at the folder of a single run, e.g. the folder that holds "
                 "only the first file listed above." % "\n".join(lines))
    for e in by_node.get(None, []):
        print("warning: skipping %s: it has no memberID and its name has no node number." % rel(e))
    for e in doc["nodes"]:
        if e["member_id"] is not None and e["name_guess"] is not None and e["member_id"] != e["name_guess"]:
            print("warning: %s says memberID %s, but its name says node %s; using %s."
                  % (rel(e), e["member_id"], e["name_guess"], e["member_id"]))
    usable = [e for e in doc["nodes"] if not e.get("ignored")]
    if not usable:
        sys.exit("error: none of the metric files under %s has a node id." % run_dir)
    return doc, usable


def parse_nodes(ap, text, usable):
    available = sorted(e["node"] for e in usable)
    if text is None:
        return None
    try:
        wanted = sorted(set(int(x) for x in text.split(",") if x.strip()))
    except ValueError:
        ap.error("--nodes takes comma-separated node ids, e.g. --nodes 0,3 (got %r)" % text)
    if not wanted:
        ap.error("--nodes is empty")
    unknown = [n for n in wanted if n not in available]
    if unknown:
        ap.error("unknown node id(s) %s; this run has nodes %s"
                 % (",".join(map(str, unknown)), ",".join(map(str, available))))
    return wanted


def print_nodes(doc, usable, run_dir):
    print("Run: %s\n" % run_dir)
    print("%-5s %s" % ("node", "file"))
    for e in sorted(usable, key=lambda e: e["node"]):
        print("%-5s %s" % (e["node"], os.path.relpath(e["source"].replace("::", os.sep), run_dir)))


# ---------------------------------------------------------------- groups

def slug(text):
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


def glob_escape(text):
    """Make text match itself in the catalog's fnmatch-based selectors."""
    return re.sub(r"([*?\[])", r"[\1]", text)


class Groups(object):
    """Every name --groups accepts, each mapped to selectors in the skill's selection-file syntax."""

    def __init__(self, catalog, metrics):
        self.catalog = catalog
        self.metrics = metrics
        self.named = catalog.load_groups()
        self.categories = {}  # lowercase name -> (shown name, count)
        self.topics = {}      # (category, topic) -> count, in display order
        for m in metrics:
            name, count = self.categories.get(m.cat.lower(), (m.cat, 0))
            self.categories[m.cat.lower()] = (name, count + 1)
            self.topics[(m.cat, m.topic)] = self.topics.get((m.cat, m.topic), 0) + 1

    def selectors(self, name):
        """Selectors for one --groups name, or None if the name is unknown."""
        key = name.strip().lower()
        if key == "other":
            return ["topic:%s" % glob_escape(self.catalog.OTHER)]
        if key in self.named:
            return ["group:%s" % key]
        if name.strip() in self.named:
            return ["group:%s" % name.strip()]
        if key in self.categories:
            return ["category:%s" % glob_escape(self.categories[key][0])]
        if "/" in key:
            cat, _, top = key.partition("/")
            hits = [(c, t) for c, t in self.topics if c.lower() == cat.strip() and slug(t) == slug(top)]
        else:
            hits = [(c, t) for c, t in self.topics if slug(t) == slug(key)]
        if hits:
            return ["topic:%s/%s" % (glob_escape(c), glob_escape(t)) for c, t in hits]
        return None

    def all_names(self):
        names = set(self.named) | {"other"} | set(n for n, _ in self.categories.values())
        for c, t in self.topics:
            names.add(slug(t))
            names.add("%s/%s" % (c, slug(t)))
        return sorted(names)

    def print_all(self):
        print("Use these names with --groups and --exclude-groups (comma-separated).\n")
        print("Categories (each covers all its metrics):")
        for name, count in self.categories.values():
            print("  %-34s %4d metrics" % (name, count))
        print("\nTopics, by category (a topic name alone works if it is in only one category):")
        descs = {(c, t): d for c, t, d, _, _ in self.catalog.load_topics()}
        cur = None
        for (c, t), count in self.topics.items():
            if c != cur:
                cur = c
                print("  %s" % c)
            label = "other" if t == self.catalog.OTHER else slug(t)
            desc = "metrics in no topic yet" if t == self.catalog.OTHER else descs.get((c, t), "")
            print("    %-32s %4d  %s" % (label, count, desc))
        print("\nNamed groups (from .claude/skills/hcn-metrics-csv-graphs/references/metric-groups.md):")
        if not self.named:
            print("  none defined yet")
        for g, (d, _) in sorted(self.named.items()):
            print("  %-34s %s" % (g, d))


def build_selection(ap, groups, include, exclude):
    selectors = []
    for option, text, prefix in (("--groups", include, ""), ("--exclude-groups", exclude, "-")):
        for name in [x.strip() for x in (text or "").split(",") if x.strip()]:
            sel = groups.selectors(name)
            if sel is None:
                short = [n for n in groups.all_names() if "/" not in n]
                close = [n for n in short if slug(name) in slug(n)]
                close += [n for n in difflib.get_close_matches(name.lower(), short, n=4) if n not in close]
                ap.error("unknown group %r in %s.%s Run --list-groups to see every group."
                         % (name, option, " Did you mean: %s?" % ", ".join(close[:6]) if close else ""))
            selectors += [prefix + s for s in sel]
    return selectors or ["all"]


def default_name(include, exclude, nodes):
    def part(text):
        names = [slug(x) for x in text.split(",") if x.strip()]
        return "%dgroups" % len(names) if len(names) > MAX_NAME_GROUPS else "+".join(names)

    name = "metrics"
    if include:
        name += "-" + part(include)
    if exclude:
        name += "-excl-" + part(exclude)
    if nodes is not None:
        name += "-nodes" + "-".join(map(str, nodes))
    return name


# ---------------------------------------------------------------- main

def make_parser():
    ap = argparse.ArgumentParser(usage="%(prog)s RUN_DIR [options]   (options may also come before RUN_DIR)",
                                 description=DESCRIPTION, epilog=EPILOG,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("run_dir", metavar="RUN_DIR", help="folder holding the run's metric CSV files")
    ap.add_argument("-o", "--out", metavar="DIR", help="where the reports go (default: RUN_DIR/metrics-graphs)")
    ap.add_argument("--nodes", metavar="IDS", help="comma-separated node ids to graph (default: all)")
    ap.add_argument("--groups", metavar="NAMES", help="metric groups to graph (default: all metrics)")
    ap.add_argument("--exclude-groups", metavar="NAMES", help="metric groups to leave out")
    ap.add_argument("--start", metavar="TIME", help="start of the window, UTC (default: start of the run)")
    ap.add_argument("--end", metavar="TIME", help="end of the window, UTC (default: end of the run)")
    ap.add_argument("--name", metavar="STEM",
                    help="start of the output file name; the time window is added after it "
                         "(default: built from the groups and nodes, e.g. metrics-gossip-sync-nodes0-1)")
    ap.add_argument("--max-mb", metavar="MB", type=float, default=100.0,
                    help="don't write a report estimated to be larger than this (default: 100)")
    ap.add_argument("--force", action="store_true", help="write the report even if it is larger than --max-mb")
    ap.add_argument("--list-nodes", action="store_true", help="show the node -> file table and exit")
    ap.add_argument("--list-groups", action="store_true", help="show every metric group name and exit")
    return ap


def main():
    ap = make_parser()
    args = ap.parse_args()
    run_dir = os.path.abspath(os.path.expanduser(args.run_dir))
    if not os.path.isdir(run_dir):
        ap.error("RUN_DIR %s is not a folder" % args.run_dir)
    if args.name is not None and not re.match(r"^[A-Za-z0-9][A-Za-z0-9._+-]*$", args.name):
        ap.error("--name may contain only letters, digits and . _ + - (got %r)" % args.name)
    out = os.path.abspath(os.path.expanduser(args.out or os.path.join(run_dir, "metrics-graphs")))

    check_python()
    catalog = import_skill_modules()
    import statscsv
    for option, value in (("--start", args.start), ("--end", args.end)):
        if value is not None:
            try:
                statscsv.parse_user_time(value, 0)
            except ValueError:
                ap.error("%s %r is not a time; use 'YYYY-MM-DD HH:MM[:SS]' or 'HH:MM[:SS]', in UTC" % (option, value))

    doc, usable = discover(run_dir, out)
    if args.list_nodes:
        print_nodes(doc, usable, run_dir)
        return 0
    nodes = parse_nodes(ap, args.nodes, usable)
    node_arg = ",".join(map(str, nodes)) if nodes is not None else "all"

    metrics = catalog.load_metrics(out, node_arg)
    groups = Groups(catalog, metrics)
    if args.list_groups:
        groups.print_all()
        return 0
    selectors = build_selection(ap, groups, args.groups, args.exclude_groups)
    chosen = catalog.selected_metrics(selectors, metrics)
    if not chosen:
        ap.error("the chosen groups leave no metrics to graph")
    others = [m.name for m in metrics if m.topic == catalog.OTHER]
    if others:
        print("info: %d metric(s) are in no topic yet (group 'other'): %s" % (len(others), ", ".join(others)))

    name = args.name or default_name(args.groups, args.exclude_groups, nodes)
    selection_file = os.path.join(out, "%s.selection.txt" % name)
    with open(selection_file, "w") as f:
        f.write("# written by %s\n%s\n" % (os.path.basename(sys.argv[0]), "\n".join(selectors)))
    print("%d of %d metrics selected, %s node(s)" % (len(chosen), len(metrics),
                                                     "all %d" % len(usable) if nodes is None else len(nodes)))

    code, _ = run_script("prepare.py", out, "--nodes", node_arg)
    if code != 0:
        return 1
    plot_args = [out, "--nodes", node_arg, "--select", selection_file, "--name", name,
                 "--max-mb", str(args.max_mb)]
    if args.start:
        plot_args += ["--start", args.start]
    if args.end:
        plot_args += ["--end", args.end]
    if args.force:
        plot_args.append("--force")
    code, _ = run_script("plot.py", *plot_args)
    if code == 3:
        print("\nTo make it smaller, choose fewer --groups (see --list-groups), fewer --nodes, or a shorter "
              "--start/--end window. Or pass --force to write it anyway.")
        return 3
    if code != 0:
        return 1
    print("\nOpen the .html file in a browser (macOS: open <file>). To share it, send just that file.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
