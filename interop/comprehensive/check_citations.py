"""Check a JSON array of catalog citations on stdin against local PDFs with pdftotext."""

import argparse
import json
import re
import subprocess
import sys
from hashlib import sha256
from pathlib import Path

from catalog_sources import DEFAULT, INDEX

FRONT_MATTER = {"base": 21, "amend": 8, "errata": 6}


def check(citation, documents):
    doc, page = citation["doc"], int(citation["page"])
    if doc not in documents:
        return f"no verified PDF for {doc}"

    pages = documents[doc]
    number = page + FRONT_MATTER[doc]
    if int(citation.get("pdfPage", number)) != number:
        return f"link should target PDF page {number}"
    if page < 1 or number > len(pages):
        return "page out of bounds"

    text = pages[number - 1]
    if not re.search(rf"(?m)OPC 30070-1:.* +{page} *$", text):
        return f"printed footer missing on PDF page {number}"

    for kind, start, end in re.findall(
        r"(Table|Figure)s? (\d+)(?:[–-](\d+))?", citation["ref"]
    ):
        if end and int(end) < int(start):
            return f"reversed {kind} range"
        for label in range(int(start), int(end or start) + 1):
            if not re.search(rf"(?m)^ *{kind} {label}:", text):
                return f"missing {kind} {label}"

    if lines := citation.get("lines"):
        match = re.fullmatch(r"(\d+)(?:[–-](\d+))?", str(lines))
        if not match:
            return "malformed line locator"
        start, end = match.groups()
        if not re.search(rf"(?m)^ *{start}\b", text):
            return f"missing starting line {start}"
        # Some line ranges continue onto the following page.
        spread = "\n".join(pages[number - 1 : number + 1])
        if end and (int(end) < int(start) or not re.search(rf"(?m)^ *{end}\b", spread)):
            return f"invalid ending line {end}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--spec-dir", type=Path, default=DEFAULT)
    args = parser.parse_args()
    citations = json.load(sys.stdin)
    if not isinstance(citations, list) or not citations:
        parser.error("expected a nonempty JSON array of citations")

    documents = {}
    command = ["pdftotext", "-layout", "-enc", "UTF-8", "-", "-"]
    hashes = json.loads(INDEX.read_text())["sha256"]
    for name, digest in hashes.items():
        if not name.endswith(".pdf"):
            continue
        if "Amendment" in name:
            key = "amend"
        elif "Errata" in name:
            key = "errata"
        elif name.startswith("OPC 30070-1 "):
            key = "base"
        else:
            continue
        path = args.spec_dir.expanduser() / name
        if not path.is_file():
            continue
        pdf = path.read_bytes()
        if sha256(pdf).hexdigest() != digest:
            parser.error(f"SHA-256 mismatch for {name}")
        try:
            text = subprocess.check_output(command, input=pdf).decode()
        except FileNotFoundError:
            parser.error("install Poppler's pdftotext to check local PDF citations")
        documents[key] = text.rstrip("\f").split("\f")

    errors = set()
    for citation in citations:
        if error := check(citation, documents):
            errors.add(
                f"{citation['doc']} p. {citation['page']} {citation['ref']} — {error}"
            )
    if errors:
        sys.exit("\n".join(sorted(errors)))
    print(f"PDF citations checked: {len(citations)}")


if __name__ == "__main__":
    main()
