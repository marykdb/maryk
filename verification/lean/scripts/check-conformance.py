"""Check that every new model names its theorem, production code and regression."""

import argparse
from functools import lru_cache
import json
from pathlib import Path
import re
import sys
from xml.etree import ElementTree

package = Path(__file__).resolve().parents[1]
repo = package.parents[1]
contracts = json.loads((package / "conformance.json").read_text())
runtime = json.loads((package / "runtime-evidence.json").read_text())
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--reports", choices=("jvmTest", "jsBrowserTest", "wasmJsBrowserTest"), action="append", default=[])
parser.add_argument("--gradle-args", action="store_true", help="Print the registered test selection as JSON.")
parser.add_argument("--require-webkit", action="store_true", help="Require WebKit for IndexedDB browser selections.")
options = parser.parse_args()
browser_targets = {"jsBrowserTest": "js", "wasmJsBrowserTest": "wasmJs"}
if options.require_webkit and not any(task in browser_targets for task in options.reports):
    parser.error("--require-webkit needs a JS or Wasm browser report")

sources = {
    ".".join(path.relative_to(package).with_suffix("").parts): path
    for path in (package / "Maryk").rglob("*.lean")
}
imports = set(re.findall(r"^import[ \t]+(Maryk(?:\.\w+)+)[ \t]*$", (package / "Maryk.lean").read_text(), re.M))


def fail(message):
    sys.exit(message)


def check_symbol(path, kind, symbol):
    escaped = re.escape(symbol)
    declaration = (rf"\bfun\s+[^\n(]*\b{escaped}\s*\(" if kind == "fun"
                   else rf"\btheorem\s+{escaped}\b")
    if not path.is_file() or not re.search(declaration, path.read_text()):
        fail(f"Missing {kind} {symbol} in {path.relative_to(repo)}")


for label, names in (
    ("Unregistered Lean modules", sources.keys() - imports),
    ("Imports without module files", imports - sources.keys()),
    ("Modules without conformance evidence", sources.keys() - contracts.keys()),
    ("Conformance entries without a module", contracts.keys() - sources.keys()),
    ("Contracts without runtime evidence", contracts.keys() - runtime.keys()),
    ("Runtime entries without a contract", runtime.keys() - contracts.keys()),
):
    if names:
        fail(f"{label}: {', '.join(sorted(names))}")

for module, contract in contracts.items():
    for field in ("failure", "assumptions", "command"):
        if not contract.get(field, "").strip():
            fail(f"{module} is missing {field}")
    check_symbol(sources[module], "theorem", contract["theorem"])
    for field in ("kotlin", "test"):
        path, symbol = contract[field]
        check_symbol(repo / path, "fun", symbol)

@lru_cache(maxsize=None)
def cases(project, task):
    directory = repo / project / "build/test-results" / task
    return tuple(case for report in directory.glob("TEST-*.xml")
                 for case in ElementTree.parse(report).iter("testcase"))


def verify_execution(test, class_name, task):
    project, method = (test[key] for key in ("project", "method"))
    matches = [
        case for case in cases(project, task)
        if case.get("classname", "").removeprefix(task + ".") == class_name
        and re.split(r"[\[(]", case.get("name", ""), maxsplit=1)[0] == method
    ]
    label = f"{project}:{task} {class_name}.{method}"
    if not matches:
        fail(f"Required Kotlin test did not run: {label}")
    for case in matches:
        if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
            fail(f"Required Kotlin test did not pass: {label} ({case.get('name')})")
    if task in browser_targets:
        environment = re.compile(rf"\[{browser_targets[task]}, browser, ([^,\]]+)")
        browsers = {
            match[1]
            for case in matches
            if (match := environment.search(case.get("name", "")))
        }
        required = {"Chrome": ("Chrome",), "Firefox": ("Firefox",)}
        if options.require_webkit and project == "store/indexeddb":
            required["WebKit"] = ("Safari", "WebKit", "PlaywrightWebKit")
        for browser, prefixes in required.items():
            if not any(name.startswith(prefixes) for name in browsers):
                fail(f"Required Kotlin test did not run in {browser}: {label}")


selection = {}
checked = set()
for module, tests in runtime.items():
    if not tests:
        fail(f"{module} has an empty runtime evidence list")
    for test in tests:
        path = repo / test["source"]
        project, task = test["project"], test["task"]
        if not path.is_relative_to(repo / project / "src") or task not in ("jvmTest", "jsBrowserTest"):
            fail(f"Invalid runtime evidence path or task for {module}: {test}")
        check_symbol(path, "fun", test["method"])
        package_name = re.search(r"^package (\S+)", path.read_text(), re.M)
        if package_name is None or path.stem != test["class"]:
            fail(f"Missing test class identity in {test['source']}")
        class_name = f"{package_name[1]}.{test['class']}"
        selector = f"{class_name}.{test['method']}"
        report_tasks = [task]
        if task == "jsBrowserTest":
            report_tasks.append("wasmJsBrowserTest")
        for report_task in report_tasks:
            selection.setdefault((project, report_task), set()).add(selector)
            signature = project, report_task, selector
            if report_task in options.reports and signature not in checked:
                verify_execution(test, class_name, report_task)
                checked.add(signature)

if options.gradle_args:
    args = []
    for (project, task), selectors in sorted(selection.items()):
        args.append(f":{project.replace('/', ':')}:{task}")
        for selector in sorted(selectors):
            args.extend(("--tests", selector))
    print(json.dumps(args))
else:
    print(f"Checked {len(sources)} Lean modules, {len(contracts)} explicit Kotlin contracts, "
          f"and {len(checked)} required test selections.")
